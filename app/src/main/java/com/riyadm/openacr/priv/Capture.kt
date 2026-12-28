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

    fun start() { record.startRecording(); if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) throw IOException("$name refused"); thread.start() }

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
        val size = maxOf(AudioRecord.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT), rate * if (stereo) 2 else 1) // half a second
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
    fun appPlayback(wide: Boolean): Pair<AudioRecord, () -> Unit> {
        if (Build.VERSION.SDK_INT < 30) throw IOException("needs Android 11")
        val pkg = "android.media.audiopolicy"
        val ruleB = Class.forName("$pkg.AudioMixingRule\$Builder")
        val rule = ruleB.getConstructor().newInstance().let { b ->
            val usages = if (wide) listOf(AudioAttributes.USAGE_VOICE_COMMUNICATION, AudioAttributes.USAGE_MEDIA, AudioAttributes.USAGE_UNKNOWN, AudioAttributes.USAGE_GAME) else listOf(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            val add = ruleB.getMethod("addRule", AudioAttributes::class.java, Int::class.javaPrimitiveType)
            for (u in usages) add.invoke(b, AudioAttributes.Builder().setUsage(u).build(), 1)
            ruleB.getMethod("voiceCommunicationCaptureAllowed", Boolean::class.javaPrimitiveType).invoke(b, true)
            if (wide) runCatching { ruleB.getMethod("allowPrivilegedPlaybackCapture", Boolean::class.javaPrimitiveType).invoke(b, true) }
            ruleB.getMethod("build").invoke(b)!!
        }
        val mixB = Class.forName("$pkg.AudioMix\$Builder")
        val mix = mixB.getConstructor(rule.javaClass).newInstance(rule).let { b ->
            // Android gives media sound to such a capture only at up to 16 kHz.
            val f = AudioFormat.Builder().setSampleRate(if (wide) 16000 else 48000).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build()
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

    private fun input(name: String, source: Int, rate: Int, native: Int, mixer: TimelineMixer, vararg lanes: Int) = Input(name, record(source, if (native > 0) native else rate), rate, mixer, arrayOf(lanes)) {}

    private fun playback(rate: Int, mixer: TimelineMixer, wide: Boolean): Input {
        val (r, close) = appPlayback(wide)
        return Input("app", r, rate, mixer, arrayOf(intArrayOf(1)), close)
    }

    private fun mic(rate: Int, mixer: TimelineMixer): Input = try { input("mic", MediaRecorder.AudioSource.VOICE_RECOGNITION, rate, 0, mixer, 0) } catch (_: IOException) { input("rawmic", MediaRecorder.AudioSource.MIC, rate, 0, mixer, 0) }

    private fun open(rung: Rung, rate: Int, native: Int, mixer: TimelineMixer): List<Input> = when (rung) {
        Rung.LINE_SPLIT -> pair({ input("uplink", MediaRecorder.AudioSource.VOICE_UPLINK, rate, native, mixer, 0) }, { input("downlink", MediaRecorder.AudioSource.VOICE_DOWNLINK, rate, native, mixer, 1) })
        Rung.LINE_AND_MIC -> pair({ input("downlink", MediaRecorder.AudioSource.VOICE_DOWNLINK, rate, native, mixer, 1) }, { mic(rate, mixer) })
        Rung.LINE_STEREO -> listOf(Input("stereo call", record(MediaRecorder.AudioSource.VOICE_CALL, if (native > 0) native else rate, true), rate, mixer, arrayOf(intArrayOf(0), intArrayOf(1))) {})
        Rung.LINE_MIX -> listOf(input("call", MediaRecorder.AudioSource.VOICE_CALL, rate, native, mixer, 0, 1))
        Rung.APP_AND_MIC -> pair({ playback(rate, mixer, false) }, { mic(rate, mixer) })
        Rung.APP_WIDE_AND_MIC -> pair({ playback(rate, mixer, true) }, { mic(rate, mixer) })
        else -> listOf(input("mic", MediaRecorder.AudioSource.VOICE_RECOGNITION, rate, 0, mixer, 0, 1))
    }

    private fun pair(a: () -> Input, b: () -> Input): List<Input> {
        val first = a()
        return try { listOf(first, b()) } catch (t: Throwable) { first.stop(); throw t }
    }

    /** Opens and starts everything a rung needs, or throws with nothing left open. */
    internal fun start(rung: Rung, rate: Int, native: Int, mixer: TimelineMixer): Running {
        val foreground = shell && Build.VERSION.SDK_INT == 30
        if (foreground) holdForeground()
        try {
            val inputs = open(rung, rate, native, mixer)
            try { inputs.forEach { it.start() } } catch (t: Throwable) { inputs.forEach { it.stop() }; throw t }
            return Running(rung, inputs)
        } finally { if (foreground) releaseForeground() }
    }

    /** Android 11 only lets the shell start listening while one of its screens is visible. */
    private fun holdForeground() = runCatching {
        ProcessBuilder("am", "start", "-n", "${ShellEnv.SHELL}/.HeapDumpActivity", "--activity-no-animation").start().waitFor(2, TimeUnit.SECONDS)
        Thread.sleep(150)
    }

    private fun releaseForeground() = runCatching { ProcessBuilder("am", "force-stop", ShellEnv.SHELL).start().waitFor(2, TimeUnit.SECONDS) }

    internal class Running(val rung: Rung, private val inputs: List<Input>) {
        val dead get() = inputs.any { it.dead }
        fun info(): JSONObject = JSONObject().put("rung", rung.id).put("inputs", inputs.joinToString("+") { it.name }).put("silenced", inputs.all { it.silenced }).put("dead", dead)
        fun stop() = inputs.forEach { it.stop() }
    }
}

/**
 * A running capture. Audio goes into the pipe the app reads. Should the app go away, it goes into a file instead,
 * which the app collects when it is back.
 */
class Capture(private val sources: Sources, val session: String, private val first: Rung, private val rate: Int, private var native: Int, private var out: OutputStream?, private val spoolDir: File, private val abandoned: () -> Boolean, private val onEnd: (Capture) -> Unit) {
    private val start = System.nanoTime()
    private val mixer = TimelineMixer(rate, 2, start)
    private val queue = ArrayBlockingQueue<ByteArray>(400)
    @Volatile private var running = true
    @Volatile private var active: Sources.Running? = null
    /** The app no longer reads. */
    @Volatile var orphaned = false
        private set
    private var orphanedAt = 0L
    val orphanedMs get() = if (orphanedAt == 0L) 0 else (System.nanoTime() - orphanedAt) / 1_000_000
    private var spool: OutputStream? = null
    private var spooled = 0L

    init {
        active = sources.start(first, rate, native, mixer)
        Thread({ pump() }, "mix").start()
        Thread({ drain() }, "out").start()
    }

    @Synchronized
    fun switch(rung: Rung, native: Int) {
        if (!running) return
        val before = active?.rung
        active?.stop()
        active = null
        try { active = sources.start(rung, rate, native, mixer); this.native = native } catch (t: Throwable) {
            // Better the old method than none while the app looks for another one.
            if (before != null) runCatching { active = sources.start(before, rate, this.native, mixer) }
            throw t
        } finally { report() }
    }

    private fun report() { active?.let { offer(Wire.pack(Wire.INFO, it.info().toString().toByteArray())) } }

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
            for (block in mixer.due(System.nanoTime(), rate / 5)) offer(Wire.pack(block))
            // An input that just died is reported at once, everything else every two seconds.
            if (++tick % 20 == 0 || active?.dead == true && tick % 5 == 0) report()
            // Without a reader and without a call there is nothing left to record.
            if (tick % 50 == 0 && abandoned()) { Log.i(ShellEnv.TAG, "nobody needs $session any more"); Thread { stop() }.start() }
        }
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
            it.write(Wire.pack(Wire.INFO, JSONObject().put("session", session).put("rate", rate).put("voip", (active?.rung ?: first).let { it.voip && !it.phone }).put("atMs", (System.nanoTime() - start) / 1_000_000).toString().toByteArray()))
        }
        s.write(f)
        spooled += f.size
    }

    @Synchronized
    fun stop() {
        if (!running) return
        running = false
        active?.stop()
        active = null
    }

    companion object {
        private val END = ByteArray(0)
        private const val MAX_SPOOL = 1500L shl 20
    }
}
