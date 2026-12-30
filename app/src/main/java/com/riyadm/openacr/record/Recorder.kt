package com.riyadm.openacr.record

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaFormat
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.core.net.toUri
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
import com.riyadm.openacr.dsp.TimelineMixer
import com.riyadm.openacr.dsp.TwinDetector
import com.riyadm.openacr.dsp.VoiceLeveler
import com.riyadm.openacr.dsp.measure
import com.riyadm.openacr.play.Audio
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
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap

/** What the notification, the bubble and the screens show while recording. */
data class Live(val info: CallInfo, val since: Long, val rung: Rung? = null, val marks: Int = 0, val problem: Boolean = false, val silent: Boolean = false)

class Recorder(private val ctx: Context) {
    private val audio = ctx.getSystemService(AudioManager::class.java)
    private val power = ctx.getSystemService(PowerManager::class.java)
    private val journalDir = File(ctx.filesDir, "journal").apply { mkdirs() }
    private val workDir = File(ctx.cacheDir, "finish").apply { mkdirs() }
    private val finishing = Mutex()
    private val collecting = Mutex()
    /** Recordings that are still being written or saved by their own thread. */
    private val busy = ConcurrentHashMap.newKeySet<String>()
    /** True until everything recorded so far is safely in the library. */
    val saving get() = busy.isNotEmpty()
    private var failures = 0
    /** The chosen encoder broke down right after it started, so this process uses the one that cannot. */
    @Volatile private var plain = false
    /** True while the audio mode is one that OpenACR set itself. */
    @Volatile var holdsMode = false
        private set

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
        failures = 0
        _live.value = null
        levels.value = 0f to 0f
        s.end()
    }

    /** Ends the recording and throws it away, for a caller who turns out to be on the "never" list. */
    @Synchronized
    fun discard() { session?.unwanted = true; stop() }

    /** Takes over new facts about the caller. What began the recording stays as it was. */
    fun update(info: CallInfo) {
        val s = session ?: return
        s.info = info.copy(manual = s.info.manual, startedAt = s.info.startedAt, logAfter = s.info.logAfter)
        _live.value = _live.value?.copy(info = s.info)
    }

    fun mark(): Boolean {
        val s = session ?: return false
        Graph.scope.launch(Dispatchers.IO) { runCatching { s.mark() } }
        _live.value = _live.value?.let { it.copy(marks = it.marks + 1) }
        return true
    }

    /** The engine has (re)connected. A recording that had to do without it changes over. */
    fun engineArrived() { session?.upgrade = true }

    /** A recording that broke down during a call is replaced by a new one, after a pause that grows if it keeps happening. */
    private fun again(info: CallInfo, lastedMs: Long) {
        failures = if (lastedMs > 30_000) 0 else failures + 1
        val wait = (500L shl failures.coerceAtMost(6)).coerceAtMost(30_000)
        val call = Graph.director.call.value?.startedAt ?: return
        Graph.scope.launch(Dispatchers.Main) {
            delay(wait)
            if (Graph.director.call.value?.startedAt == call && !active && start(info.copy(startedAt = System.currentTimeMillis()))) RecordingService.raise(ctx)
        }
    }

    private inner class Session(@Volatile var info: CallInfo, private val delayMs: Long) : Thread("recorder") {
        private val id = "r" + java.lang.Long.toString(System.currentTimeMillis(), 36)
        private val file = File(journalDir, "$id.oaj").also { busy += id }
        /** The recording of the same call that a crash cut off a moment ago. Both become one in the end. */
        private val continues = if (info.manual || !(if (plain) Format.WAV else Format.of(Graph.prefs.format.value)).joins) null else journalDir.listFiles { f -> f.name.endsWith(".oaj") && f.nameWithoutExtension !in busy && System.currentTimeMillis() - f.lastModified() < 90_000 }?.maxByOrNull { it.lastModified() }?.nameWithoutExtension
            ?.takeIf { p -> JournalReader(File(journalDir, "$p.oaj")).header()?.optJSONObject("info")?.let { runCatching { CallInfo(it) }.getOrNull() }?.sameCall(info) == true }?.also { busy += it }
        @Volatile private var running = true
        @Volatile var unwanted = false
        @Volatile var upgrade = false
        private var journal: JournalWriter? = null
        private var encoder: Encoder? = null
        private var source: PcmSource? = null
        private val p = Graph.prefs
        private val phone = info.kind == Kind.PHONE
        private var format = if (plain) Format.WAV else Format.of(p.format.value).takeIf { it in Format.supported } ?: Format.AUTO
        private var rate = 16000
        private var outChannels = 1
        private var levelers = emptyList<VoiceLeveler>()
        private var peaks = Peaks(1)
        private val twins = TwinDetector()
        private var splitFrames = 0L
        /** Whether the last sound came as two separate sides. */
        private var apart = true
        /** Where the other person was heard, over the whole call. */
        private val seen = HashMap<PcmSource, Pair<Long, Long>>()
        private var modeAt = 0L
        private var netMs = 0L
        private var lineModeMs = 0L
        /** For how long there has not been a single sound, on either side. */
        private var nothingMs = 0L
        private var warned = false
        private var rescuing = false
        private var framesOut = 0L
        private var startNs = 0L
        private var restore: (() -> Unit)? = null
        private lateinit var ladder: Ladder
        private lateinit var situation: String
        /** Everything tried in this call: with the engine, without it, and with it again. */
        private val ladders = ArrayList<Pair<String, Ladder>>()
        private val reopened = HashMap<Rung, Long>()
        private var usesShell: Boolean? = null

        fun end() { running = false }

        fun mark() { val e = encoder ?: return; journal?.event(e.positionUs, JSONObject().put("mark", true)) }

        @SuppressLint("WakelockTimeout") // released in finally; a call has no known length
        override fun run() {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            val until0 = SystemClock.elapsedRealtime()
            val lock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "openacr:recording").apply { setReferenceCounted(false); acquire() }
            try {
                val until = until0 + delayMs
                while (running && SystemClock.elapsedRealtime() < until) sleep(50)
                if (running) record()
            } catch (t: Throwable) {
                Log.e(TAG, "recording failed", t)
                if (t is EncoderFailed && SystemClock.elapsedRealtime() - until0 - delayMs < 30_000) plain = true
                Graph.log.add("error", "Recording stopped: ${t.message}")
                _live.value = _live.value?.copy(problem = true)
            } finally {
                val broke = running && !unwanted
                val lasted = SystemClock.elapsedRealtime() - until0
                runCatching { source?.close() }
                runCatching { restore?.invoke() }
                runCatching { encoder?.finish() }
                runCatching { if (encoder != null) journal?.peaks(peaks.toByteArray()) }
                runCatching { journal?.close() }
                if (unwanted) { file.delete(); journal = null }
                if (journal != null) writeSide()
                synchronized(this@Recorder) { if (session === this) { session = null; _live.value = null } }
                if (warned) Graph.keeper.silentCall(false)
                if (broke && info.kind != Kind.MIC) again(info, lasted)
                Graph.scope.launch(Dispatchers.Main) { RecordingService.refresh(ctx) }
                runCatching { if (journal != null) runBlocking { val sum = summary(); val whole = join(file); finish(whole, if (whole == file) info else null, sum, true) } }.onFailure { Log.e(TAG, "finish", it); Graph.log.add("error", "Saving will be tried again: ${it.message}") }
                busy -= id
                continues?.let { busy -= it }
                Graph.scope.launch(Dispatchers.Main) { RecordingService.refresh(ctx) }
                Graph.scope.launch { Graph.keeper.standDown(); collect() }
                lock.release()
            }
        }

        private fun climb(daemon: IRecorderDaemon?): Ladder {
            val a = (Privileged.state.value as? Privileged.State.Ready)?.abilities
            situation = listOf(if (phone) (if (audio.mode == AudioManager.MODE_IN_COMMUNICATION) "wifi" else "phone") else info.appPackage ?: info.kind.name.lowercase(), route(), if (daemon != null) "engine" else "app").joinToString("/")
            var trusted = emptySet<Rung>()
            val order = if (info.kind == Kind.MIC) listOf(Rung.MIC, Rung.VOICE_RECOGNITION) else {
                val base = Ladder.order(phone, a == null || a.phoneBothSides || a.uplink, a?.app != false, daemon != null, Build.VERSION.SDK_INT)
                val known = runBlocking { Graph.db.misc().tuning(situation) }
                trusted = known.filter { it.good > it.bad }.mapNotNull { Rung.of(it.rung) }.toSet()
                val sorted = Ladder.learned(base, known.associate { it.rung to it.good }, known.associate { it.rung to it.bad })
                val picked = Rung.of(if (phone) p.phoneSource.value else p.voipSource.value)
                // A method picked by hand goes first; the others stay as a safety net.
                if (picked != null && picked in base) listOf(picked) + (sorted - picked) else sorted
            }
            // Android 11 only lets the shell listen after one of its screens flashed up.
            val slow = Build.VERSION.SDK_INT == 30 && a?.uid == 2000
            return Ladder(order, phone, slow, trusted).also { ladder = it; ladders += situation to it; reopened.clear() }
        }

        private fun record() {
            val wanted = info.kind != Kind.MIC
            // A phone may have put the app to sleep, or restarted it for this very call. The engine is worth a short wait.
            if (wanted && Privileged.method != null && !Privileged.ready) runBlocking { Privileged.awaitReady(1500) }
            upgrade = false
            climb(Privileged.daemon?.takeIf { wanted && Privileged.ready })
            rate = when { format.rate > 0 -> format.rate; info.kind == Kind.PHONE -> 16000; else -> 24000 }
            startNs = System.nanoTime()
            open(ladder.current)
            // With an engine on its way, room for both sides is kept.
            outChannels = if (format.stereo && p.stereo.value && wanted && (ladder.current.split || Privileged.method != null)) 2 else 1
            prepareOutput()

            var idle = 0
            while (running) {
                if (upgrade) { upgrade = false; if (wanted && Privileged.ready && source !is DaemonSource) { Log.i(TAG, "engine is back"); climb(Privileged.daemon); change(ladder.current, true) } }
                val s = source ?: break
                val c = s.poll(500)
                if (c != null) { idle = 0; write(c, s) }
                if (source !== s) continue
                val now = SystemClock.elapsedRealtime()
                if (phone && now - modeAt > 1000) { modeAt = now; val net = audio.mode == AudioManager.MODE_IN_COMMUNICATION; if (net) netMs += 1000 else lineModeMs += 1000; ladder.overNet = net }
                if (wanted) watch(s)
                when {
                    s.ended && c == null -> lost(s, "stopped")
                    s.dead -> lost(s, "input stopped")
                    c == null && ++idle > 5 -> { idle = 0; lost(s, "no data") }
                }
            }
            // What is still on its way belongs to the call.
            source?.let { s -> s.close(); while (true) write(s.poll(0) ?: break, null) }
            source = null
        }

        /** Gets help when the engine is missing, and says so while it still matters when nothing at all is heard. */
        private fun watch(s: PcmSource) {
            if (s !is DaemonSource && Privileged.method != null && !rescuing) { rescuing = true; rescue() }
            val silent = nothingMs >= if (s is DaemonSource) 20_000 else 6_000
            if (silent == warned) return
            // One word after a long silence is enough to take the warning back.
            if (!silent && nothingMs > 0) return
            warned = silent
            _live.value = _live.value?.copy(silent = silent)
            Graph.scope.launch(Dispatchers.Main) { Graph.keeper.silentCall(silent); RecordingService.refresh(ctx) }
            if (silent) Graph.log.add("error", if (s is DaemonSource) "No sound at all with ${ladder.current.id}" else "No sound at all: the engine is off and Android mutes the microphone")
        }

        /** The engine is away. The stand-in unmutes the microphone, and the engine is started again until it works. */
        private fun rescue() = Graph.scope.launch {
            Graph.keeper.standIn()
            var pause = 3000L
            while (running && !Privileged.ready) {
                Privileged.method?.let { Privileged.connect(it) }
                delay(pause)
                pause = (pause * 3 / 2).coerceAtMost(20_000)
            }
            rescuing = false
        }

        private fun lost(s: PcmSource, why: String) {
            Log.w(TAG, "${ladder.current.id}: $why")
            if (s is DaemonSource && !Privileged.ready) {
                // Go on with the app's own microphone and change back as soon as the engine is there again.
                ladder.failed(Ladder.GONE)
                climb(null)
                return change(ladder.current, true)
            }
            val r = ladder.current
            val now = SystemClock.elapsedRealtime()
            val first = now - (reopened[r] ?: -60_000L) > 30_000
            reopened[r] = now
            change(if (first) r else ladder.failed(why), true)
        }

        private fun open(first: Rung) {
            var rung = first
            var last: Throwable? = null
            repeat(Rung.entries.size * 2) {
                if (!running) return
                try { source = make(rung); settle(rung); return } catch (t: Throwable) {
                    Log.w(TAG, "${rung.id} failed: ${t.message}")
                    last = t
                    rung = ladder.failed(t.message ?: "failed")
                }
            }
            throw IllegalStateException(last?.message ?: "No way to capture audio worked")
        }

        private fun make(r: Rung): PcmSource = if (r.shell) DaemonSource(Privileged.daemon ?: error(Ladder.GONE), id, r, rate, ladder.nativeRate) else MicSource(ctx, r, rate)

        private fun settle(r: Rung) {
            _live.value = _live.value?.copy(rung = r)
            // Listening with the app's own microphone needs another kind of foreground service than the engine does.
            if (usesShell != null && usesShell != r.shell) Graph.scope.launch(Dispatchers.Main) { RecordingService.raise(ctx) }
            usesShell = r.shell
            restore?.invoke()
            restore = if (info.kind == Kind.MIC) null else helpers(r)
        }

        private fun change(to: Rung?, force: Boolean = false) {
            if (to == null && !force) return
            var next = to ?: ladder.current
            val old = source
            Log.i(TAG, "now using ${next.id}${ladder.nativeRate.let { if (it > 0) " at $it" else "" }}")
            // The engine goes on with the old method until a new one opened, so nothing is lost meanwhile.
            if (old is DaemonSource) repeat(Rung.entries.size) {
                if (!next.shell || old.ended || !Privileged.ready || !running) return@repeat
                try { old.switch(next, ladder.nativeRate); settle(next); return } catch (t: Throwable) { Log.w(TAG, "switch to ${next.id}: ${t.message}"); next = ladder.failed(t.message ?: "failed") }
            }
            old?.close()
            source = null
            try { open(next) } catch (_: Throwable) {
                if (!running) return
                // Nothing opens at the moment. Keep trying instead of giving up on the call.
                sleep(1500)
                source = Idle()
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
                // The normal mode only takes back this app's own wish. What the phone or another app asked for stays.
                if (m != null) { holdsMode = true; runCatching { audio.mode = m }; undo += { runCatching { audio.mode = AudioManager.MODE_NORMAL }; holdsMode = false } }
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

        private fun header() = JSONObject().put("session", id).put("t0", System.currentTimeMillis() - (System.nanoTime() - startNs) / 1_000_000).putOpt("continues", continues).put("format", format.id).put("rate", rate).put("channels", outChannels).put("info", info.json())

        private fun write(c: Chunk, from: PcmSource?) {
            val frames = c.frames
            if (frames == 0) return
            val ms = frames * 1000 / rate
            val me = measure(c.pcm, frames, 0, c.channels)
            val them = if (c.channels == 2) measure(c.pcm, frames, 1, 2) else me
            if (from != null) {
                nothingMs = if (me.peak <= 2 && them.peak <= 2 && !audio.isMicrophoneMute) nothingMs + ms else 0
                val want = ladder.observe(me, them, ms, from.silenced, audio.isMicrophoneMute, from.lineDeaf, from.twins)
                if (want != null) change(want)
            }
            if (from != null) { apart = from.split ?: ladder.current.split; if (from.appMs > 0 || from.lineMs > 0) seen[from] = from.appMs to from.lineMs }
            val split = c.channels == 2 && apart
            if (split) { splitFrames += frames; if (from != null) twins.add(c.pcm, frames) }
            val e = encoder ?: return
            val pcm = arrange(c, frames, split)
            for (ch in 0 until outChannels) levelers[ch].process(pcm, frames, ch, outChannels)
            for (ch in 0 until outChannels) peaks.add(measure(pcm, frames, ch, outChannels).peak)
            if (levels.subscriptionCount.value > 0) levels.value = me.level() to them.level()
            // Switching methods leaves a hole. Fill it, so positions keep matching the clock.
            val due = (System.nanoTime() - startNs) / 1000 * rate / 1_000_000 - framesOut - frames
            if (due > rate * (700L + (from?.delayMs ?: TimelineMixer.LATENCY_MS)) / 1000) {
                val hole = ShortArray(rate / 10 * outChannels)
                repeat((due / (rate / 10)).toInt().coerceAtMost(600)) { e.put(hole, rate / 10); framesOut += rate / 10; for (ch in 0 until outChannels) peaks.add(0) }
            }
            e.put(pcm, frames)
            framesOut += frames
        }

        private fun Encoder.put(pcm: ShortArray, frames: Int) = try { feed(pcm, frames) } catch (e: IOException) { throw e } catch (t: Exception) { throw EncoderFailed(t) }

        private fun arrange(c: Chunk, frames: Int, split: Boolean): ShortArray = when {
            c.channels == outChannels -> c.pcm
            outChannels == 2 -> ShortArray(frames * 2) { c.pcm[it / 2] }
            else -> ShortArray(frames) { i -> val a = c.pcm[i * 2].toInt(); val b = c.pcm[i * 2 + 1].toInt(); (if (split && !twins.twins) a + b else (a + b) / 2).coerceIn(-32768, 32767).toShort() }
        }

        private fun Block.level() = (peak / 20000f).coerceIn(0f, 1f)

        /** Facts the journal cannot carry until the end; lost at worst, never needed to rebuild the audio. */
        private fun writeSide() = runCatching { File(journalDir, "$id.json").writeText(JSONObject().put("info", info.json()).toString()) }

        private fun summary(): Summary {
            val scores = ladders.flatMap { it.second.scores.entries }
            val main = scores.maxByOrNull { it.value.ms } ?: return Summary(Health.UNKNOWN, null, false)
            val rung = main.key
            val truly = outChannels == 2 && splitFrames > framesOut / 2 && !twins.twins
            val hearing = scores.filter { it.key.hearsThem }
            val them = hearing.sumOf { it.value.themSpeech }
            val me = scores.sumOf { it.value.meSpeech }
            val total = scores.sumOf { it.value.ms }
            val health = when {
                info.kind == Kind.MIC -> Health.UNKNOWN
                scores.none { it.value.heardThem || it.value.heardMe } -> Health.SILENT
                hearing.sumOf { it.value.ms } < total / 2 -> Health.MIC_ONLY
                rung.split && !twins.twins -> if (them >= 800 && me >= 300) Health.GOOD else if (total <= 12_000) Health.UNKNOWN else if (them < 500 && me > 2000 || me < 200 && them > 2000 && hearing.none { it.value.heardMe }) Health.ONE_SIDED else Health.UNKNOWN
                them > 800 -> Health.GOOD
                total > 12_000 && them < 500 -> Health.SILENT
                else -> Health.UNKNOWN
            }
            if (info.kind != Kind.MIC) runBlocking {
                for ((at, l) in ladders) {
                    // What works over Wi-Fi says nothing about the line, and the other way round.
                    val where = if (phone && netMs > lineModeMs) at.replaceFirst("phone/", "wifi/") else at
                    val old = Graph.db.misc().tuning(where).associateBy { it.rung }
                    for ((r, good) in Ladder.verdicts(l.scores, info.direction != Direction.IN)) {
                        val o = old[r.id] ?: Tuning(where, r.id, 0, 0, 0)
                        // Old results fade, so a system update that breaks a method is noticed quickly.
                        Graph.db.misc().save(if (good) o.copy(good = minOf(o.good + 1, 20), bad = o.bad / 2, lastGood = System.currentTimeMillis()) else o.copy(bad = minOf(o.bad + 1, 20), good = o.good / 2))
                    }
                }
            }
            // A phone call over Wi-Fi is heard in app sound, whichever way the line was opened next to it.
            val byApp = seen.values.sumOf { it.first }
            val byLine = seen.values.sumOf { it.second }
            return Summary(health, if (rung.line && byApp > byLine) Rung.APP_AND_MIC.id else rung.id, truly)
        }

        private inner class Idle : PcmSource() { init { ended = true }; override fun close() {} }
    }

    private class EncoderFailed(cause: Throwable) : IllegalStateException("The encoder failed: ${cause.message}", cause)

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
    private suspend fun finish(journal: File, fallback: CallInfo?, sum: Summary?, live: Boolean) = finishing.withLock {
        withContext(Dispatchers.IO) {
            if (!journal.exists()) return@withContext
            val head = JournalReader(journal).header()
            val side = File(journal.path.removeSuffix(".oaj") + ".json")
            val facts = runCatching { JSONObject(side.readText()) }.getOrNull() ?: JSONObject()
            // A file that keeps failing the last check is better in the library than nowhere. Its source is kept for a while.
            val tries = facts.optInt("tries")
            fun drop() { if (tries < 3 || !journal.renameTo(File(journal.path + ".kept"))) journal.delete(); side.delete() }
            if (head == null) return@withContext drop()
            val format = Format.of(head.optString("format"))
            var info = fallback ?: runCatching { CallInfo(facts.getJSONObject("info")) }.getOrNull() ?: CallInfo(head.getJSONObject("info"))
            workDir.mkdirs()
            // Should Android's file writer refuse twice, the same sound goes into a simpler kind of file.
            val plain = tries >= 2 && format.codec == MediaFormat.MIMETYPE_AUDIO_AAC
            val ext = if (plain) "aac" else format.ext
            val temp = File(workDir, journal.nameWithoutExtension + "." + ext)
            if (workDir.usableSpace < journal.length() + 10_000_000) throw IOException("the phone is full")
            val res = try { Finalizer.build(journal, format, temp, plain).also { if (tries < 3) { if (it.packets == 0 && it.unread > 0) throw IOException("the sound format is unknown"); verify(temp, format, it) } } } catch (t: Throwable) {
                temp.delete()
                if (fallback != null && !facts.has("info")) facts.put("info", fallback.json())
                runCatching { side.writeText(facts.put("tries", tries + 1).toString()) }
                throw t
            }
            if (res.packets == 0 || temp.length() == 0L) {
                temp.delete(); drop()
                if (info.kind != Kind.MIC && live) Graph.log.add("error", "A call produced no audio at all")
                return@withContext
            }
            info = Graph.library.complete(info, res.durationMs)
            val health = sum?.health ?: Health.RECOVERED
            val draft = Recording(
                uri = "", fileName = "", kind = info.kind, appPackage = info.appPackage, direction = info.direction, number = info.number, numberKey = Names.key(info.number), name = info.name,
                sortName = (info.name ?: info.number.orEmpty()).lowercase(), startedAt = info.startedAt, durationMs = res.durationMs, sizeBytes = temp.length(), mime = if (plain) "audio/aac" else format.mime,
                channels = if (sum?.split == false) 1 else res.channels, sim = info.sim, method = sum?.method, health = health,
            )
            val saved = try { Graph.library.publish(temp, draft, ext, res.events.filter { it.second.optBoolean("mark") }.map { it.first / 1000 }, sum == null, res.peaks?.let { p -> p to res.channels }) } finally { temp.delete() }
            drop()
            Graph.afterCall.onSaved(saved, live)
        }
    }

    /** Puts a recording and the one it continues into one journal, at the right distance from each other. */
    private suspend fun join(later: File): File = withContext(Dispatchers.IO) {
        val h = JournalReader(later).header() ?: return@withContext later
        val before = h.optString("continues").ifEmpty { return@withContext later }
        // The part before may itself have been joined to an even earlier one already.
        var first = File(journalDir, "$before.oaj").takeIf { it.exists() } ?: journalDir.listFiles { f -> f.name.endsWith(".oaj") && f != later }.orEmpty().firstOrNull { Parts.holds(it, before) } ?: return@withContext later
        Privileged.daemon?.takeIf { Privileged.ready }?.let { collectSpools(it, before) }
        first = join(first)
        val g = JournalReader(first).header() ?: return@withContext later
        if (listOf("format", "rate", "channels").any { g.opt(it) != h.opt(it) }) return@withContext later
        val shift = (h.optLong("t0") - g.optLong("t0")).coerceAtLeast(0) * 1000
        Parts.add(first, later.nameWithoutExtension) { w ->
            for (r in JournalReader(later).records()) when (r.type) {
                // The first part may have ended before its encoder said a word.
                JournalWriter.CSD -> w.csd(r.json())
                JournalWriter.PACKET -> w.packet(r.ptsUs + shift, ByteBuffer.wrap(r.data), r.data.size)
                JournalWriter.EVENT -> r.json().let { if (!Parts.isEdge(it)) w.event(r.ptsUs + shift, it) }
            }
        }
        // What became known about the caller later is worth more than what the first part knew.
        val side = File(later.path.removeSuffix(".oaj") + ".json")
        runCatching {
            val a = CallInfo(g.getJSONObject("info"))
            val b = CallInfo(JSONObject(side.readText()).getJSONObject("info"))
            File(first.path.removeSuffix(".oaj") + ".json").writeText(JSONObject().put("info", b.copy(startedAt = a.startedAt, number = b.number ?: a.number, name = b.name ?: a.name, appPackage = b.appPackage ?: a.appPackage, direction = if (a.direction != Direction.UNKNOWN) a.direction else b.direction, logAfter = a.logAfter).json()).toString())
        }
        later.delete(); side.delete()
        first
    }

    /** The journal is the only other copy, so it goes only after the finished file proved to hold the whole call. */
    private fun verify(file: File, format: Format, r: Finalizer.Result) {
        if (r.packets == 0 || format.codec == Format.PCM) return
        val ms = Audio.durationMs(ctx, file.toUri().toString())
        val mustKnow = format.ext == "m4a" || format.ext == "ogg"
        if (ms == 0L && mustKnow && r.durationMs > 500 || ms > 0 && r.durationMs - ms > maxOf(3000, r.durationMs / 20)) throw IOException("the finished file is incomplete ($ms of ${r.durationMs} ms)")
    }

    /** Brings home everything that is still outside the library: sound kept by the engine, and unfinished journals. */
    suspend fun collect() {
        // While a call goes on, its earlier part is still needed.
        val talking = audio.mode.let { it == AudioManager.MODE_IN_CALL || it == AudioManager.MODE_IN_COMMUNICATION }
        if (active || talking || Graph.director.call.value != null) return
        collecting.withLock {
            Privileged.daemon?.takeIf { Privileged.ready }?.let { collectSpools(it) }
            // Parts that could not be joined are finished on their own in the second round.
            val tried = HashSet<String>()
            repeat(2) { recover(tried) }
            journalDir.listFiles { f -> f.name.endsWith(".kept") && System.currentTimeMillis() - f.lastModified() > 30 * 86_400_000L }?.forEach { it.delete() }
        }
    }

    /** Finishes recordings that were cut off by a crash, a killed process or an empty battery. */
    private suspend fun recover(tried: MutableSet<String>) {
        val files = journalDir.listFiles { f -> f.name.endsWith(".oaj") && f.nameWithoutExtension !in busy && f.name !in tried }.orEmpty().sortedBy { it.name }
        val continued = files.mapNotNull { JournalReader(it).header()?.optString("continues")?.ifEmpty { null } }.map { id -> if (files.any { it.nameWithoutExtension == id }) id else files.firstOrNull { Parts.holds(it, id) }?.nameWithoutExtension }.toSet()
        for (f in files) if (f.nameWithoutExtension !in continued) runCatching { tried += f.name; finish(join(f), null, null, false) }.onFailure { Log.w(TAG, "recover ${f.name}", it) }
    }

    /** Adds audio the engine kept while the app was gone to the recording it belongs to. */
    private suspend fun collectSpools(d: IRecorderDaemon, only: String? = null) = withContext(Dispatchers.IO) {
        for (name in runCatching { d.spools() }.getOrNull().orEmpty()) runCatching {
            val id = name.substringBefore('-')
            if (if (only != null) id != only else id in busy) return@runCatching
            finishing.withLock { ParcelFileDescriptor.AutoCloseInputStream(d.openSpool(name)).use { append(name, it) }; d.dropSpool(name) }
            Graph.log.add("engine", "Recovered part of a call the phone had interrupted")
        }.onFailure { Log.w(TAG, "spool $name", it) }
    }

    private fun append(name: String, input: java.io.InputStream) {
        val s = Wire.stream(input)
        val first = Wire.read(s) ?: return
        val meta = JSONObject(first.text())
        val inRate = meta.getInt("rate")
        val id = meta.getString("session")
        var file = File(journalDir, "$id.oaj")
        // Sound of some formats cannot be added to later. It becomes a recording of its own then.
        if (JournalReader(file).header()?.let { !Format.of(it.optString("format")).joins } == true) file = File(journalDir, "${id}x.oaj")
        var base = 0L
        var fmt = Format.AUTO
        var ch = 2
        var csd = false
        if (JournalReader(file).header() == null) {
            // The earlier part was finished already, so this becomes a recording of its own.
            val info = CallInfo(if (meta.optBoolean("voip")) Kind.VOIP else Kind.PHONE, Regex("-(\\d+)\\.spool").find(name)?.groupValues?.get(1)?.toLongOrNull() ?: System.currentTimeMillis())
            JournalWriter(file, JSONObject().put("session", id).put("format", fmt.id).put("rate", inRate).put("channels", ch).put("offset", meta.optLong("atMs")).put("info", info.json())).close()
        }
        val head = JournalReader(file).header() ?: throw IOException("damaged journal")
        fmt = Format.of(head.optString("format")); ch = head.getInt("channels")
        Parts.add(file, name) { j ->
            JournalReader(file).records().forEach { r ->
                if (r.type == JournalWriter.CSD) csd = true
                if (r.type == JournalWriter.PACKET) base = r.ptsUs + 20_000
            }
            val enc = Encoder(fmt, inRate, ch, object : Encoder.Sink {
                override fun onFormat(json: JSONObject) { if (!csd) j.csd(json) }
                override fun onPacket(ptsUs: Long, data: ByteBuffer, length: Int) = j.packet(ptsUs, data, length)
            })
            enc.basePtsUs = maxOf(base, (meta.optLong("atMs") - head.optLong("offset")) * 1000)
            while (true) {
                val f = Wire.read(s) ?: break
                if (f.type != Wire.PCM) continue
                val pcm = f.samples()
                val n = pcm.size / 2
                enc.feed(if (ch == 2) pcm else ShortArray(n) { ((pcm[it * 2] + pcm[it * 2 + 1])).coerceIn(-32768, 32767).toShort() }, n)
            }
            enc.finish()
        }
    }

    companion object { private const val TAG = "OpenACR.recorder" }
}

/** Whether two recordings a moment apart belong to one call that was interrupted, and not to two calls in a row. */
fun CallInfo.sameCall(o: CallInfo): Boolean {
    fun differ(a: Any?, b: Any?) = a != null && b != null && a != b
    return kind == o.kind && !differ(Names.key(number), Names.key(o.number)) && !differ(appPackage, o.appPackage) && !differ(sim, o.sim) &&
        (kind == Kind.PHONE && logAfter == o.logAfter || kind != Kind.PHONE && !differ(name, o.name))
}

fun CallInfo.json(): JSONObject = JSONObject().put("kind", kind.name).put("at", startedAt).put("direction", direction.name).putOpt("number", number).putOpt("name", name).putOpt("app", appPackage).putOpt("sim", sim).put("logAfter", logAfter)

fun CallInfo(j: JSONObject) = CallInfo(
    Kind.valueOf(j.getString("kind")), j.getLong("at"), Direction.valueOf(j.optString("direction", "UNKNOWN")),
    j.optString("number").ifEmpty { null }, j.optString("name").ifEmpty { null }, j.optString("app").ifEmpty { null }, j.optString("sim").ifEmpty { null }, logAfter = j.optLong("logAfter"),
)
