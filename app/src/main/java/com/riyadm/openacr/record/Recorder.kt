package com.riyadm.openacr.record

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.util.Log
import com.riyadm.openacr.Graph
import com.riyadm.openacr.data.Direction
import com.riyadm.openacr.data.Health
import com.riyadm.openacr.data.Kind
import com.riyadm.openacr.data.Names
import com.riyadm.openacr.data.Recording
import com.riyadm.openacr.data.Tuning
import com.riyadm.openacr.detect.CallInfo
import com.riyadm.openacr.dsp.Block
import com.riyadm.openacr.dsp.Peaks
import com.riyadm.openacr.dsp.TwinDetector
import com.riyadm.openacr.dsp.VoiceLeveler
import com.riyadm.openacr.dsp.measure
import com.riyadm.openacr.priv.IRecorderDaemon
import com.riyadm.openacr.priv.Privileged
import com.riyadm.openacr.priv.Wire
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap

/** What the notification, the bubble and the screens show while recording. */
data class Live(val info: CallInfo, val since: Long, val rung: Rung? = null, val marks: Int = 0, val problem: Boolean = false)

class Recorder(private val ctx: Context) {
    private val audio = ctx.getSystemService(AudioManager::class.java)
    private val power = ctx.getSystemService(PowerManager::class.java)
    private val journalDir = File(ctx.filesDir, "journal").apply { mkdirs() }
    private val workDir = File(ctx.cacheDir, "finish").apply { mkdirs() }
    private val finishing = Mutex()
    /** Recordings that are still being written or saved by their own thread. */
    private val busy = ConcurrentHashMap.newKeySet<String>()

    private val _live = MutableStateFlow<Live?>(null)
    val live: StateFlow<Live?> = _live
    /** Loudness of you and them, 0..1, about ten times a second while someone is looking. */
    val levels = MutableStateFlow(0f to 0f)
    private var session: Session? = null
    val active get() = session != null

    @Synchronized
    fun start(info: CallInfo, delayMs: Long = 0): Boolean {
        if (session != null) return false
        val s = Session(info, delayMs)
        session = s
        _live.value = Live(info, SystemClock.elapsedRealtime())
        s.start()
        return true
    }

    @Synchronized
    fun stop() {
        val s = session ?: return
        session = null
        _live.value = null
        levels.value = 0f to 0f
        s.end()
    }

    /** Ends the recording and throws it away, for a caller who turns out to be on the "never" list. */
    @Synchronized
    fun discard() { session?.unwanted = true; stop() }

    fun update(info: CallInfo) { session?.info = info; _live.value = _live.value?.copy(info = info) }

    fun mark(): Boolean {
        val s = session ?: return false
        s.mark()
        _live.value = _live.value?.let { it.copy(marks = it.marks + 1) }
        return true
    }

    private inner class Session(@Volatile var info: CallInfo, private val delayMs: Long) : Thread("recorder") {
        private val id = "r" + java.lang.Long.toString(System.currentTimeMillis(), 36)
        private val file = File(journalDir, "$id.oaj").also { busy += id }
        @Volatile private var running = true
        @Volatile var unwanted = false
        private var journal: JournalWriter? = null
        private var encoder: Encoder? = null
        private var source: PcmSource? = null
        private val p = Graph.prefs
        private val phone = info.kind == Kind.PHONE
        private var format = Format.of(p.format.value).takeIf { it in Format.supported } ?: Format.AUTO
        private var rate = 16000
        private var outChannels = 1
        private var levelers = emptyList<VoiceLeveler>()
        private var peaks = Peaks(1)
        private val twins = TwinDetector()
        private var splitFrames = 0L
        private var framesOut = 0L
        private var startNs = 0L
        private var restore: (() -> Unit)? = null
        private lateinit var ladder: Ladder
        private lateinit var situation: String

        fun end() { running = false }

        fun mark() { encoder?.let { e -> journal?.event(e.positionUs, JSONObject().put("mark", true)) } }

        @SuppressLint("WakelockTimeout") // released in finally; a call has no known length
        override fun run() {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            val lock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "openacr:recording").apply { setReferenceCounted(false); acquire() }
            try {
                val until = SystemClock.elapsedRealtime() + delayMs
                while (running && SystemClock.elapsedRealtime() < until) sleep(50)
                if (running) record()
            } catch (t: Throwable) {
                Log.e(TAG, "recording failed", t)
                Graph.log.add("error", "Recording stopped: ${t.message}")
                _live.value = _live.value?.copy(problem = true)
            } finally {
                runCatching { source?.close() }
                runCatching { restore?.invoke() }
                runCatching { encoder?.finish() }
                runCatching { if (outChannels > 0 && encoder != null) journal?.peaks(peaks.toByteArray()) }
                runCatching { journal?.close() }
                if (unwanted) { file.delete(); journal = null }
                if (journal != null) writeSide()
                synchronized(this@Recorder) { if (session === this) { session = null; _live.value = null } }
                runCatching { if (journal != null) runBlocking { finish(file, info, summary()) } }.onFailure { Log.e(TAG, "finish", it); Graph.log.add("error", "Saving will be tried again: ${it.message}") }
                busy -= id
                lock.release()
            }
        }

        private fun record() {
            val daemon = Privileged.daemon?.takeIf { Privileged.ready }
            val a = (Privileged.state.value as? Privileged.State.Ready)?.abilities
            situation = listOf(if (phone) "phone" else info.appPackage ?: info.kind.name.lowercase(), route(), if (daemon != null) "engine" else "app").joinToString("/")
            val order = if (info.kind == Kind.MIC) listOf(Rung.MIC, Rung.VOICE_RECOGNITION) else {
                val base = Ladder.order(phone, a?.uplink != false, a?.downlink != false, a?.call != false, a?.app != false, daemon != null, Build.VERSION.SDK_INT)
                val known = runBlocking { Graph.db.misc().tuning(situation) }
                val sorted = Ladder.learned(base, known.associate { it.rung to it.good }, known.associate { it.rung to it.bad })
                val picked = Rung.of(if (phone) p.phoneSource.value else p.voipSource.value)
                // A method picked by hand goes first; the others stay as a safety net.
                if (picked != null && picked in base) listOf(picked) + (sorted - picked) else sorted
            }
            ladder = Ladder(order, phone)
            rate = when { format.rate > 0 -> format.rate; info.kind == Kind.PHONE -> 16000; else -> 48000 }
            startNs = System.nanoTime()
            open(ladder.current)
            outChannels = if (format.stereo && p.stereo.value && (source as? DaemonSource) != null && ladder.current.split) 2 else 1
            prepareOutput()

            var idle = 0
            while (running) {
                val s = source ?: break
                val c = s.poll(500)
                if (c == null) {
                    if (s.ended || ++idle > 5) { idle = 0; change(ladder.failed(if (s.ended) "stopped" else "no data"), force = true) }
                    continue
                }
                idle = 0
                write(c, s)
            }
            // What is still on its way belongs to the call.
            source?.let { s -> s.close(); while (true) write(s.poll(0) ?: break, null) }
            source = null
        }

        private fun open(first: Rung) {
            var rung: Rung? = first
            var last: Throwable? = null
            while (rung != null && running) {
                try { source = make(rung); settle(rung); return } catch (t: Throwable) {
                    Log.w(TAG, "${rung.id} failed: ${t.message}")
                    last = t
                    rung = ladder.failed(t.message ?: "failed")
                }
            }
            throw IllegalStateException(last?.message ?: "No way to capture audio worked")
        }

        private fun make(r: Rung): PcmSource = if (r.shell) DaemonSource(Privileged.daemon ?: error("engine gone"), id, r, rate) else MicSource(ctx, r, rate)

        private fun settle(r: Rung) {
            _live.value = _live.value?.copy(rung = r)
            restore?.invoke()
            restore = if (info.kind == Kind.MIC) null else helpers(r)
        }

        private fun change(to: Rung?, force: Boolean = false) {
            if (to == null && !force) return
            val next = to ?: ladder.current
            val old = source
            Log.i(TAG, "now using ${next.id}")
            if (old is DaemonSource && next.shell && !old.ended) try { old.switch(next); settle(next); return } catch (t: Throwable) { Log.w(TAG, "switch", t) }
            old?.close()
            source = null
            // When every method was already tried, keep trying the best one instead of giving up on the call.
            if (to == null) sleep(1000)
            try { open(next) } catch (t: Throwable) {
                if (!running) return
                sleep(1500)
                source = runCatching { make(ladder.current) }.getOrNull() ?: Idle()
            }
        }

        /** Adjusts the phone's audio for methods that can only hear through the microphone, and undoes it afterwards. */
        @Suppress("DEPRECATION")
        private fun helpers(r: Rung): () -> Unit {
            val undo = ArrayList<() -> Unit>()
            val r0 = route()
            val headset = r0 == "bluetooth" || r0 == "wired"
            if (!r.shell || r == Rung.SHELL_MIC) {
                if ((if (phone) p.speakerPhone else p.speakerVoip).value && !headset && !audio.isSpeakerphoneOn) { audio.isSpeakerphoneOn = true; undo += { audio.isSpeakerphoneOn = false } }
                val m = if (phone && p.forceCommMode.value) AudioManager.MODE_IN_COMMUNICATION else if (!phone && p.forceCallMode.value) AudioManager.MODE_IN_CALL else null
                if (m != null) { val before = audio.mode; runCatching { audio.mode = m }; undo += { runCatching { audio.mode = before } } }
            }
            if (p.maxVolume.value && !headset) {
                val st = AudioManager.STREAM_VOICE_CALL
                val before = audio.getStreamVolume(st)
                runCatching { audio.setStreamVolume(st, audio.getStreamMaxVolume(st), 0) }
                undo += { runCatching { audio.setStreamVolume(st, before, 0) } }
            }
            return { undo.asReversed().forEach { it() } }
        }

        private fun prepareOutput() {
            fun make(f: Format) {
                val j = JournalWriter(file, header())
                try {
                    encoder = Encoder(f, rate, outChannels, object : Encoder.Sink {
                        override fun onFormat(json: JSONObject) = j.csd(json)
                        override fun onPacket(ptsUs: Long, data: ByteBuffer, length: Int) = j.packet(ptsUs, data, length)
                    })
                    journal = j
                } catch (t: Throwable) { j.close(); file.delete(); throw t }
            }
            try { make(format) } catch (t: Throwable) {
                // An encoder that is broken on this phone must not cost the recording.
                Log.w(TAG, "encoder ${format.id}", t)
                format = Format.WAV
                make(format)
            }
            peaks = Peaks(outChannels)
            val boost = if (phone) p.phoneBoost.value else if (info.kind == Kind.VOIP) p.voipBoost.value else 0
            val clean = ladder.current.shell && ladder.current != Rung.SHELL_MIC
            levelers = List(outChannels) { VoiceLeveler(rate, p.autoLevel.value, boost, if (clean) 6f else 14f) }
        }

        private fun header() = JSONObject().put("session", id).put("format", format.id).put("rate", rate).put("channels", outChannels).put("info", info.json())

        private fun write(c: Chunk, from: PcmSource?) {
            val frames = c.frames
            if (frames == 0) return
            val ms = frames * 1000 / rate
            val me = measure(c.pcm, frames, 0, c.channels)
            val them = if (c.channels == 2) measure(c.pcm, frames, 1, 2) else me
            if (from != null) {
                val want = ladder.observe(me, them, ms, from.silenced, audio.isMicrophoneMute)
                if (want != null) change(want)
            }
            val split = c.channels == 2 && ladder.current.split
            if (split) { splitFrames += frames; twins.add(c.pcm, frames) }
            val e = encoder ?: return
            val pcm = arrange(c, frames, split)
            for (ch in 0 until outChannels) levelers[ch].process(pcm, frames, ch, outChannels)
            for (ch in 0 until outChannels) peaks.add(measure(pcm, frames, ch, outChannels).peak)
            if (levels.subscriptionCount.value > 0) levels.value = me.level() to them.level()
            // Switching methods leaves a hole. Fill it, so positions keep matching the clock.
            val due = (System.nanoTime() - startNs) / 1000 * rate / 1_000_000 - framesOut - frames
            if (due > rate * 7L / 10) {
                val hole = ShortArray(rate / 10 * outChannels)
                repeat((due / (rate / 10)).toInt().coerceAtMost(600)) { e.feed(hole, rate / 10); framesOut += rate / 10; for (ch in 0 until outChannels) peaks.add(0) }
            }
            e.feed(pcm, frames)
            framesOut += frames
        }

        private fun arrange(c: Chunk, frames: Int, split: Boolean): ShortArray = when {
            c.channels == outChannels -> c.pcm
            outChannels == 2 -> ShortArray(frames * 2) { c.pcm[it / 2] }
            else -> ShortArray(frames) { i -> val a = c.pcm[i * 2].toInt(); val b = c.pcm[i * 2 + 1].toInt(); (if (split && !twins.twins) a + b else (a + b) / 2).coerceIn(-32768, 32767).toShort() }
        }

        private fun Block.level() = (peak / 20000f).coerceIn(0f, 1f)

        /** Facts the journal cannot carry until the end; lost at worst, never needed to rebuild the audio. */
        private fun writeSide() = runCatching { File(journalDir, "$id.json").writeText(JSONObject().put("info", info.json()).toString()) }

        private fun summary(): Summary {
            if (!::ladder.isInitialized) return Summary(Health.UNKNOWN, null, false)
            val main = ladder.scores.maxByOrNull { it.value.ms } ?: return Summary(Health.UNKNOWN, null, false)
            val (rung, s) = main
            val truly = outChannels == 2 && splitFrames > framesOut / 2 && !twins.twins
            val long = s.ms > 12_000
            val health = when {
                info.kind == Kind.MIC -> Health.UNKNOWN
                !s.heardThem && !s.heardMe -> Health.SILENT
                rung.split && !twins.twins -> if (s.themSpeech >= 800 && s.meSpeech >= 300) Health.GOOD else if (!long) Health.UNKNOWN else if (s.themSpeech < 500 && s.meSpeech > 2000 || s.meSpeech < 200 && s.themSpeech > 2000 && !s.heardMe) Health.ONE_SIDED else Health.UNKNOWN
                rung == Rung.LINE_MIX || rung == Rung.LINE_SPLIT -> if (s.themSpeech > 800) Health.GOOD else Health.UNKNOWN
                long && s.themSpeech < 500 -> Health.SILENT
                else -> Health.UNKNOWN
            }
            if (info.kind != Kind.MIC) runBlocking {
                val old = Graph.db.misc().tuning(situation).associateBy { it.rung }
                for ((r, sc) in ladder.scores) {
                    if (sc.ms < 5000 && sc.failed == null) continue
                    val o = old[r.id] ?: Tuning(situation, r.id, 0, 0, 0)
                    val good = sc.failed == null && (sc.themSpeech >= 800 || r.split && sc.heardThem)
                    val bad = sc.failed != null || r == rung && (health == Health.SILENT || health == Health.ONE_SIDED)
                    // Old results fade, so a system update that breaks a method is noticed quickly.
                    if (good && !bad) Graph.db.misc().save(o.copy(good = minOf(o.good + 1, 20), bad = o.bad / 2, lastGood = System.currentTimeMillis()))
                    else if (bad) Graph.db.misc().save(o.copy(bad = minOf(o.bad + 1, 20), good = o.good / 2))
                }
            }
            return Summary(health, rung.id, truly)
        }

        private inner class Idle : PcmSource() { init { ended = true }; override fun close() {} }
    }

    class Summary(val health: Health, val method: String?, val split: Boolean?)

    private fun route(): String {
        val out = if (Build.VERSION.SDK_INT >= 31) listOfNotNull(audio.communicationDevice) else audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).toList()
        val types = out.map { it.type }
        return when {
            types.any { it == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it == 26 /* BLE headset */ || it == AudioDeviceInfo.TYPE_HEARING_AID } -> "bluetooth"
            types.any { it == AudioDeviceInfo.TYPE_WIRED_HEADSET || it == AudioDeviceInfo.TYPE_WIRED_HEADPHONES || it == AudioDeviceInfo.TYPE_USB_HEADSET } -> "wired"
            @Suppress("DEPRECATION") audio.isSpeakerphoneOn -> "speaker"
            else -> "earpiece"
        }
    }

    val onHeadset get() = route().let { it == "bluetooth" || it == "wired" }

    /** Turns a journal into a finished recording in the library. Safe to call again after a crash at any point. */
    private suspend fun finish(journal: File, fallback: CallInfo?, sum: Summary?) = finishing.withLock {
        withContext(Dispatchers.IO) {
            if (!journal.exists()) return@withContext
            val head = JournalReader(journal).header()
            val side = File(journal.path.removeSuffix(".oaj") + ".json")
            fun drop() { journal.delete(); side.delete() }
            if (head == null) return@withContext drop()
            val format = Format.of(head.optString("format"))
            var info = fallback ?: runCatching { CallInfo(JSONObject(side.readText()).getJSONObject("info")) }.getOrNull() ?: CallInfo(head.getJSONObject("info"))
            val temp = File(workDir, journal.nameWithoutExtension + "." + format.ext)
            val res = Finalizer.build(journal, format, temp)
            if (res.packets == 0 || temp.length() == 0L) {
                temp.delete(); drop()
                if (info.kind != Kind.MIC && fallback != null) Graph.log.add("error", "A call produced no audio at all")
                return@withContext
            }
            info = Graph.library.complete(info, res.durationMs)
            val health = sum?.health ?: Health.RECOVERED
            val draft = Recording(
                uri = "", fileName = "", kind = info.kind, appPackage = info.appPackage, direction = info.direction, number = info.number, numberKey = Names.key(info.number), name = info.name,
                sortName = (info.name ?: info.number.orEmpty()).lowercase(), startedAt = info.startedAt, durationMs = res.durationMs, sizeBytes = temp.length(), mime = format.mime,
                channels = if (sum?.split == false) 1 else res.channels, sim = info.sim, method = sum?.method, health = health, peaks = res.peaks,
            )
            val saved = Graph.library.publish(temp, draft, format.ext, res.events.filter { it.second.optBoolean("mark") }.map { it.first / 1000 }, sum == null)
            temp.delete()
            drop()
            Graph.afterCall.onSaved(saved, live = fallback != null)
        }
    }

    /** Finishes recordings that were cut off by a crash, a killed process or an empty battery. */
    suspend fun recover() {
        for (f in journalDir.listFiles { f -> f.name.endsWith(".oaj") }.orEmpty().sortedBy { it.name }) {
            if (f.nameWithoutExtension in busy) continue
            runCatching { finish(f, null, null) }.onFailure { Log.w(TAG, "recover ${f.name}", it) }
        }
    }

    /** Adds audio the engine kept while the app was gone to the recording it belongs to. */
    suspend fun collectSpools(d: IRecorderDaemon) = withContext(Dispatchers.IO) {
        if (active) return@withContext
        for (name in runCatching { d.spools() }.getOrNull().orEmpty()) runCatching {
            finishing.withLock { ParcelFileDescriptor.AutoCloseInputStream(d.openSpool(name)).use { append(name, it) } }
            d.dropSpool(name)
            Graph.log.add("engine", "Recovered part of a call the phone had interrupted")
        }.onFailure { Log.w(TAG, "spool $name", it); return@withContext }
        recover()
    }

    private fun append(name: String, input: java.io.InputStream) {
        val s = Wire.stream(input)
        val first = Wire.read(s) ?: return
        val meta = JSONObject(first.text())
        val inRate = meta.getInt("rate")
        val id = meta.getString("session")
        val file = File(journalDir, "$id.oaj")
        var base = 0L
        var fmt = Format.AUTO
        var ch = 2
        var csd = false
        val fresh = !file.exists()
        if (!fresh) {
            val keep = JournalReader(file).intactLength()
            java.io.RandomAccessFile(file, "rw").use { it.setLength(keep) }
            JournalReader(file).records().forEach { r ->
                if (r.type == JournalWriter.CSD) csd = true
                if (r.type == JournalWriter.PACKET) base = r.ptsUs + 20_000
            }
            JournalReader(file).header()?.let { fmt = Format.of(it.optString("format")); ch = it.getInt("channels") }
        }
        // The earlier part was finished already, so this becomes a recording of its own.
        val info = CallInfo(Kind.PHONE, Regex("-(\\d+)\\.spool").find(name)?.groupValues?.get(1)?.toLongOrNull() ?: System.currentTimeMillis())
        val j = JournalWriter(file, JSONObject().put("session", id).put("format", fmt.id).put("rate", inRate).put("channels", ch).put("info", info.json()), append = !fresh)
        val enc = Encoder(fmt, inRate, ch, object : Encoder.Sink {
            override fun onFormat(json: JSONObject) { if (!csd) j.csd(json) }
            override fun onPacket(ptsUs: Long, data: ByteBuffer, length: Int) = j.packet(ptsUs, data, length)
        })
        enc.basePtsUs = maxOf(base, if (fresh) 0 else meta.optLong("atMs") * 1000)
        while (true) {
            val f = Wire.read(s) ?: break
            if (f.type != Wire.PCM) continue
            val pcm = f.samples()
            val n = pcm.size / 2
            enc.feed(if (ch == 2) pcm else ShortArray(n) { ((pcm[it * 2] + pcm[it * 2 + 1])).coerceIn(-32768, 32767).toShort() }, n)
        }
        enc.finish()
        j.close()
    }

    companion object { private const val TAG = "OpenACR.recorder" }
}

fun CallInfo.json(): JSONObject = JSONObject().put("kind", kind.name).put("at", startedAt).put("direction", direction.name).putOpt("number", number).putOpt("name", name).putOpt("app", appPackage).putOpt("sim", sim)

fun CallInfo(j: JSONObject) = CallInfo(
    Kind.valueOf(j.getString("kind")), j.getLong("at"), Direction.valueOf(j.optString("direction", "UNKNOWN")),
    j.optString("number").ifEmpty { null }, j.optString("name").ifEmpty { null }, j.optString("app").ifEmpty { null }, j.optString("sim").ifEmpty { null },
)
