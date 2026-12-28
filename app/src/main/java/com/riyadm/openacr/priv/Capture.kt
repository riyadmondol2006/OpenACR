package com.riyadm.openacr.priv

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Process
import android.system.Os
import android.util.Log
import com.riyadm.openacr.dsp.Chooser
import com.riyadm.openacr.dsp.Resampler
import com.riyadm.openacr.dsp.TimelineMixer
import com.riyadm.openacr.record.Rung
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * One audio input with its own reader thread, feeding [mixer] at the session's rate.
 * [lanes] names the mixer lanes each input channel goes to.
 */
internal class Input(val name: String, private val record: AudioRecord, private val outRate: Int, private val mixer: TimelineMixer, private val lanes: Array<IntArray>, private val onClose: () -> Unit) {
    @Volatile private var running = true
    @Volatile var dead = false
        private set
    private val thread = Thread({ loop() }, "in-$name")

    fun start() { lanes.forEach { l -> l.forEach(mixer::begin) }; record.startRecording(); if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) throw IOException("$name refused"); thread.start() }

    val silenced get() = Build.VERSION.SDK_INT >= 29 && runCatching { record.activeRecordingConfiguration?.isClientSilenced }.getOrNull() == true

    private fun loop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val ch = record.channelCount.coerceAtLeast(1)
        val rs = Array(ch) { Resampler(record.sampleRate, outRate) }
        val buf = ShortArray(record.sampleRate / 20 * ch)
        var errors = 0
        while (running) {
            val n = record.read(buf, 0, buf.size)
            if (n > 0) {
                errors = 0
                val t = System.nanoTime()
                for (c in 0 until minOf(ch, lanes.size)) {
                    val one = if (ch == 1) buf else ShortArray(n / ch) { buf[it * ch + c] }
                    val pcm = rs[c].process(one, n / ch)
                    for (l in lanes[c]) mixer.write(l, pcm, pcm.size, t)
                }
            } else if (n < 0 || ++errors > 50) { if (running) { Log.w(ShellEnv.TAG, "input $name ended: $n after $errors empty reads"); dead = true }; break } else Thread.sleep(20)
        }
    }

    fun stop() {
        running = false
        runCatching { record.stop() }
        if (thread.isAlive) thread.join(500)
        runCatching { record.release() }
        runCatching { onClose() }
    }
}

/** Opens the audio sources behind each [Rung]. Runs inside the shell process. */
@SuppressLint("MissingPermission", "PrivateApi")
class Sources(private val ctx: Context) {
    private val shell = Process.myUid() == 2000

    fun record(source: Int, rate: Int, stereo: Boolean = false): AudioRecord {
        var last: Throwable? = null
        // Not every driver accepts every rate for a phone line. The sound is converted afterwards anyway.
        for (r in listOf(rate, 48000, 16000, 8000).distinct()) try { return open(source, r, stereo) } catch (t: Throwable) { last = t }
        throw IOException("source $source not available", last)
    }

    private fun open(source: Int, rate: Int, stereo: Boolean): AudioRecord {
        val mask = if (stereo) AudioFormat.CHANNEL_IN_STEREO else AudioFormat.CHANNEL_IN_MONO
        val fmt = AudioFormat.Builder().setSampleRate(rate).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(mask).build()
        val size = maxOf(AudioRecord.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT), rate * if (stereo) 8 else 4) // two seconds, for a phone that is busy
        val r = try {
            AudioRecord.Builder().apply { if (Build.VERSION.SDK_INT >= 31) setContext(ctx) }.setAudioSource(source).setAudioFormat(fmt).setBufferSizeInBytes(size).build()
        } catch (_: Exception) {
            // Some manufacturers' builders fail outside a normal app process; the old constructor still works there.
            @Suppress("DEPRECATION") AudioRecord(source, rate, mask, AudioFormat.ENCODING_PCM_16BIT, size)
        }
        if (r.state != AudioRecord.STATE_INITIALIZED) { r.release(); throw IOException("not initialised") }
        return r
    }

    /** What the calling app plays to the user, i.e. the other person's voice. It keeps playing normally. */
    /** @param system also hears what only parts of the system may hear, like a phone call that runs over Wi-Fi */
    fun appPlayback(wide: Boolean, system: Boolean = wide): Pair<AudioRecord, () -> Unit> {
        if (Build.VERSION.SDK_INT < 30) throw IOException("needs Android 11")
        val pkg = "android.media.audiopolicy"
        val ruleB = Class.forName("$pkg.AudioMixingRule\$Builder")
        val rule = ruleB.getConstructor().newInstance().let { b ->
            val usages = if (wide) listOf(AudioAttributes.USAGE_VOICE_COMMUNICATION, AudioAttributes.USAGE_MEDIA, AudioAttributes.USAGE_UNKNOWN, AudioAttributes.USAGE_GAME) else listOf(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            val add = ruleB.getMethod("addRule", AudioAttributes::class.java, Int::class.javaPrimitiveType)
            for (u in usages) add.invoke(b, AudioAttributes.Builder().setUsage(u).build(), 1)
            ruleB.getMethod("voiceCommunicationCaptureAllowed", Boolean::class.javaPrimitiveType).invoke(b, true)
            if (system) runCatching { ruleB.getMethod("allowPrivilegedPlaybackCapture", Boolean::class.javaPrimitiveType).invoke(b, true) }
            ruleB.getMethod("build").invoke(b)!!
        }
        val mixB = Class.forName("$pkg.AudioMix\$Builder")
        val mix = mixB.getConstructor(rule.javaClass).newInstance(rule).let { b ->
            // Android allows such a capture only up to 16 kHz.
            val f = AudioFormat.Builder().setSampleRate(if (system) 16000 else 48000).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build()
            mixB.getMethod("setFormat", AudioFormat::class.java).invoke(b, f)
            mixB.getMethod("setRouteFlags", Int::class.javaPrimitiveType).invoke(b, 3) // loop back and keep rendering
            mixB.getMethod("build").invoke(b)!!
        }
        val polB = Class.forName("$pkg.AudioPolicy\$Builder")
        val policy = polB.getConstructor(Context::class.java).newInstance(ctx).let { b ->
            polB.getMethod("addMix", mix.javaClass).invoke(b, mix)
            polB.getMethod("build").invoke(b)!!
        }
        val am = AudioManager::class.java
        val rc = am.getDeclaredMethod("registerAudioPolicyStatic", policy.javaClass).apply { isAccessible = true }.invoke(null, policy) as Int
        if (rc != 0) throw IOException("audio policy refused ($rc)")
        val close = { am.getDeclaredMethod("unregisterAudioPolicyAsyncStatic", policy.javaClass).apply { isAccessible = true }.invoke(null, policy); Unit }
        return try {
            val r = policy.javaClass.getMethod("createAudioRecordSink", mix.javaClass).invoke(policy, mix) as? AudioRecord ?: throw IOException("playback sink refused")
            if (r.state != AudioRecord.STATE_INITIALIZED) { r.release(); throw IOException("playback sink not available") }
            r to close
        } catch (t: Throwable) { runCatching(close); throw t }
    }

    internal fun line(kind: Line, rate: Int, native: Int, mixer: TimelineMixer): List<Input> {
        val at = if (native > 0) native else rate
        fun one(name: String, source: Int, vararg lanes: Int) = Input(name, record(source, at), rate, mixer, arrayOf(lanes)) {}
        return when (kind) {
            Line.NONE -> emptyList()
            Line.SPLIT -> {
                val first = one("uplink", MediaRecorder.AudioSource.VOICE_UPLINK, Chooser.UP)
                try { listOf(first, one("downlink", MediaRecorder.AudioSource.VOICE_DOWNLINK, Chooser.DOWN)) } catch (t: Throwable) { first.stop(); throw t }
            }
            Line.DOWN -> listOf(one("downlink", MediaRecorder.AudioSource.VOICE_DOWNLINK, Chooser.DOWN))
            Line.STEREO -> listOf(Input("stereo call", record(MediaRecorder.AudioSource.VOICE_CALL, at, true), rate, mixer, arrayOf(intArrayOf(Chooser.UP), intArrayOf(Chooser.DOWN))) {})
            Line.MIXED -> listOf(one("call", MediaRecorder.AudioSource.VOICE_CALL, Chooser.UP, Chooser.DOWN))
        }
    }

    internal fun app(wide: Boolean, system: Boolean, rate: Int, mixer: TimelineMixer): Input {
        val (r, close) = appPlayback(wide, wide || system)
        return Input("app", r, rate, mixer, arrayOf(intArrayOf(Chooser.APP)), close)
    }

    internal fun mic(source: Int, rate: Int, mixer: TimelineMixer) = Input("mic$source", record(source, rate), rate, mixer, arrayOf(intArrayOf(Chooser.MIC))) {}

    /** Runs [block] in a way that lets it open the microphone and the line. */
    internal fun <T> allowed(block: () -> T): T {
        val foreground = shell && Build.VERSION.SDK_INT == 30
        if (foreground) holdForeground()
        try { return block() } finally { if (foreground) releaseForeground() }
    }

    /** Android 11 only lets the shell start listening while one of its screens is visible. */
    private fun holdForeground() = runCatching {
        ProcessBuilder("am", "start", "-n", "${ShellEnv.SHELL}/.HeapDumpActivity", "--activity-no-animation").start().waitFor(2, TimeUnit.SECONDS)
        Thread.sleep(150)
    }

    private fun releaseForeground() = runCatching { ProcessBuilder("am", "force-stop", ShellEnv.SHELL).start().waitFor(2, TimeUnit.SECONDS) }

    /** Ways to open the phone line. */
    internal enum class Line { NONE, SPLIT, DOWN, STEREO, MIXED }
    internal enum class App { NONE, CALLS, ALL }
}

/**
 * Everything that is open for a call. The line, the sound of apps and the microphone are three separate places. Changing
 * one never touches the others, and each is looked after on its own when it breaks.
 */
internal class Bench(private val sources: Sources, private val rate: Int, private val mixer: TimelineMixer, private val chooser: Chooser, private val phoneCall: Boolean, private val muted: () -> Boolean) {
    private class Plan(val line: Sources.Line, val app: Sources.App, val mic: Boolean)

    private fun plan(r: Rung) = when (r) {
        Rung.LINE_SPLIT -> Plan(Sources.Line.SPLIT, Sources.App.CALLS, true)
        Rung.LINE_AND_MIC -> Plan(Sources.Line.DOWN, Sources.App.CALLS, true)
        Rung.LINE_STEREO -> Plan(Sources.Line.STEREO, Sources.App.CALLS, true)
        Rung.LINE_MIX -> Plan(Sources.Line.MIXED, Sources.App.CALLS, true)
        Rung.LINE_ALONE -> Plan(Sources.Line.MIXED, Sources.App.NONE, false)
        Rung.APP_AND_MIC -> Plan(Sources.Line.NONE, Sources.App.CALLS, true)
        Rung.APP_WIDE_AND_MIC -> Plan(Sources.Line.NONE, Sources.App.ALL, true)
        else -> Plan(Sources.Line.NONE, Sources.App.NONE, true)
    }

    var rung: Rung = Rung.SHELL_MIC
        private set
    private var native = 0
    private var plan = Plan(Sources.Line.NONE, Sources.App.NONE, false)
    private var line = emptyList<Input>()
    private var app: Input? = null
    private var mic: Input? = null
    private var micSource = 0
    private var micSince = 0L
    private var micWait = 2000L
    private var appWorked = false
    private var appRetryAt = 0L
    private var micRetryAt = 0L
    private var micRetry = 3000L

    /** Changes to [to]. Throws when the part that makes the difference does not open; the rest keeps running then. */
    @Synchronized
    fun go(to: Rung, nativeRate: Int) = sources.allowed {
        val want = plan(to)
        var trouble: Throwable? = null
        line.forEach { it.stop() }
        line = emptyList()
        // What must not run next to the line is closed before the line opens.
        if (!want.mic) { mic?.stop(); mic = null }
        // Opening the same method again is meant to repair it, so everything the method lives on is opened anew.
        val again = to == rung && nativeRate == native
        if (want.app != plan.app || app?.dead == true || again && (want.line == Sources.Line.NONE || chooser.overNet)) { app?.stop(); app = null }
        if (again && want.line == Sources.Line.NONE) { mic?.stop(); mic = null }
        chooser.lineChanged()
        if (want.line != Sources.Line.NONE) try { openLine(want.line, nativeRate) } catch (t: Throwable) { trouble = t }
        plan = want
        if (app == null && want.app != Sources.App.NONE) try { openApp() } catch (t: Throwable) { if (want.line == Sources.Line.NONE) trouble = t else Log.w(ShellEnv.TAG, "app sound: ${t.message}") }
        if (mic?.dead == true) { mic?.stop(); mic = null }
        if (mic == null && want.mic) try { openMic() } catch (t: Throwable) { if (want.line == Sources.Line.NONE && want.app == Sources.App.NONE || want.line == Sources.Line.DOWN) trouble = trouble ?: t else Log.w(ShellEnv.TAG, "microphone: ${t.message}") }
        rung = to
        native = nativeRate
        chooser.mixedLine = want.line == Sources.Line.MIXED
        chooser.micOnly = want.line == Sources.Line.NONE && want.app == Sources.App.NONE
        trouble?.let { throw it }
        Unit
    }

    private fun started(all: List<Input>): List<Input> { try { all.forEach { it.start() } } catch (t: Throwable) { all.forEach { it.stop() }; throw t }; return all }
    private fun openLine(kind: Sources.Line, nativeRate: Int) { line = started(sources.line(kind, rate, nativeRate, mixer)) }
    // The voice of a phone call over Wi-Fi is played by the system. Hearing it takes the wider permission.
    private fun openApp() { app = started(listOf(sources.app(plan.app == Sources.App.ALL, phoneCall, rate, mixer)))[0]; appWorked = true }

    private fun openMic() {
        var last: Throwable? = null
        repeat(MICS.size) {
            try { mic = started(listOf(sources.mic(MICS[micSource % MICS.size], rate, mixer)))[0]; micSince = System.nanoTime(); micRetry = 3000; return } catch (t: Throwable) { last = t; micSource++ }
        }
        throw last!!
    }

    /** Looks after app sound and microphone, about once a second. The line is up to the app, which knows what it heard. */
    @Synchronized
    fun nurse() {
        val now = System.nanoTime() / 1_000_000
        if (app?.dead == true && plan.line != Sources.Line.NONE) { app?.stop(); app = null }
        // Where the shell may not hear app sound at all, asking again and again changes nothing.
        if (app == null && appWorked && plan.app != Sources.App.NONE && plan.line != Sources.Line.NONE && now >= appRetryAt) { appRetryAt = now + 10_000; runCatching { openApp() } }
        if (mic?.dead == true) { mic?.stop(); mic = null }
        // A microphone that delivers exact silence is switched off for this process. Another kind may not be.
        if (mic != null && chooser.needsMic && chooser.micZeroMs >= micWait && (System.nanoTime() - micSince) / 1_000_000 >= micWait && !muted()) {
            Log.w(ShellEnv.TAG, "microphone ${MICS[micSource % MICS.size]} is silent, trying the next")
            mic?.stop(); mic = null; micSource++
            micWait = (micWait * 3 / 2).coerceAtMost(20_000)
            micRetryAt = 0
        }
        if (mic == null && plan.mic && now >= micRetryAt) { micRetryAt = now + micRetry; micRetry = (micRetry * 2).coerceAtMost(60_000); runCatching { sources.allowed { openMic() } } }
    }

    /** Something broke that only opening the method again can repair. */
    @get:Synchronized
    val dead: Boolean get() = line.any { it.dead } || plan.line == Sources.Line.NONE && plan.app != Sources.App.NONE && app?.dead == true

    @Synchronized
    fun info(): JSONObject {
        val all = line + listOfNotNull(app, mic)
        return JSONObject().put("rung", rung.id).put("inputs", all.joinToString("+") { it.name }).put("silenced", all.isNotEmpty() && all.all { it.silenced }).put("dead", dead)
            .put("split", chooser.split).put("appMs", chooser.themAppMs).put("lineMs", chooser.themLineMs).put("lineZero", chooser.lineZeroMs).put("twins", chooser.twins)
    }

    @Synchronized
    fun stop() { (line + listOfNotNull(app, mic)).forEach { it.stop() }; line = emptyList(); app = null; mic = null; plan = Plan(Sources.Line.NONE, Sources.App.NONE, false) }

    private companion object {
        val MICS = listOf(MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC, MediaRecorder.AudioSource.VOICE_COMMUNICATION, MediaRecorder.AudioSource.UNPROCESSED, MediaRecorder.AudioSource.CAMCORDER)
    }
}

/**
 * A running capture. Audio goes into the pipe the app reads. Should the app go away, it goes into a file instead,
 * which the app collects when it is back.
 */
class Capture(sources: Sources, val session: String, first: Rung, private val rate: Int, private var native: Int, private val phoneCall: Boolean, private val overNet: () -> Boolean, muted: () -> Boolean, private var out: OutputStream?, private val spoolDir: File, private val abandoned: () -> Boolean, private val onEnd: (Capture) -> Unit) {
    private val start = System.nanoTime()
    private val mixer = TimelineMixer(rate, 4, start)
    private val chooser = Chooser(rate)
    private val bench = Bench(sources, rate, mixer, chooser, phoneCall, muted)
    private val queue = ArrayBlockingQueue<ByteArray>(400)
    @Volatile private var running = true
    /** The app no longer reads. */
    @Volatile var orphaned = false
        private set
    private var orphanedAt = 0L
    val orphanedMs get() = if (orphanedAt == 0L) 0 else (System.nanoTime() - orphanedAt) / 1_000_000
    private var spool: OutputStream? = null
    private var spooled = 0L

    init {
        chooser.overNet = overNet()
        try { bench.go(first, native) } catch (t: Throwable) { bench.stop(); throw t }
        Thread({ pump() }, "mix").start()
        Thread({ drain() }, "out").start()
    }

    @Synchronized
    fun switch(rung: Rung, native: Int) {
        if (!running) return
        val before = bench.rung
        try { bench.go(rung, native); this.native = native } catch (t: Throwable) {
            // Better the old method than none while the app looks for another one.
            runCatching { bench.go(before, this.native) }
            throw t
        } finally { report() }
    }

    private fun report() = offer(Wire.pack(Wire.INFO, bench.info().toString().toByteArray()))

    private fun offer(frame: ByteArray) {
        // A reader that has been stuck for half a minute is as good as gone.
        if (!queue.offer(frame)) { orphaned = true; runCatching { out?.close() }; queue.offer(frame, 200, TimeUnit.MILLISECONDS) }
    }

    private fun pump() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        report()
        var tick = 0
        while (running) {
            Thread.sleep(100)
            // One look at the clock per round. Asking again would find a few new samples every time and never end.
            for (block in mixer.due(System.nanoTime(), rate / 5)) offer(Wire.pack(chooser.pick(block)))
            // An input that just died is reported at once, everything else every second.
            if (++tick % 10 == 0 || bench.dead && tick % 5 == 0) report()
            if (tick % 10 == 0) { chooser.overNet = overNet(); bench.nurse() }
            // Without a reader and without a call there is nothing left to record.
            if (tick % 50 == 0 && abandoned()) { Log.i(ShellEnv.TAG, "nobody needs $session any more"); Thread { stop() }.start() }
        }
        for (block in mixer.rest(System.nanoTime(), rate / 5)) offer(Wire.pack(chooser.pick(block)))
        queue.offer(END, 1, TimeUnit.SECONDS)
    }

    private fun drain() {
        while (true) {
            val f = queue.poll(5, TimeUnit.SECONDS) ?: if (running) continue else break
            if (f === END) break
            val o = out
            if (o != null && !orphaned) try { o.write(f); continue } catch (e: IOException) {
                if (!running) break // the app ended this recording and does not want the rest
                orphaned = true
                Log.w(ShellEnv.TAG, "app went away (${e.message}), keeping $session here")
            }
            toSpool(f)
        }
        runCatching { out?.close() }
        runCatching { spool?.close() }
        onEnd(this)
    }

    private fun toSpool(f: ByteArray) = runCatching {
        if (orphanedAt == 0L) orphanedAt = System.nanoTime()
        if (spooled > MAX_SPOOL || spoolDir.usableSpace < 300L shl 20) return@runCatching
        val s = spool ?: File(spoolDir, "$session-${System.currentTimeMillis()}.spool").also { it.createNewFile(); Os.chmod(it.path, 384) /* 0600 */; if (Process.myUid() == 0) Os.chown(it.path, 2000, 2000) }.outputStream().buffered(64 * 1024).also {
            spool = it
            it.write(Wire.pack(Wire.INFO, JSONObject().put("session", session).put("rate", rate).put("voip", !phoneCall).put("atMs", ((System.nanoTime() - start) / 1_000_000 - TimelineMixer.LATENCY_MS).coerceAtLeast(0)).toString().toByteArray()))
        }
        s.write(f)
        spooled += f.size
    }

    @Synchronized
    fun stop() {
        if (!running) return
        running = false
        bench.stop()
    }

    companion object {
        private val END = ByteArray(0)
        private const val MAX_SPOOL = 1500L shl 20
    }
}
