package com.riyadm.openacr.priv

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Process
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

/** One audio input with its own reader thread, feeding [mixer] at the session's rate. */
internal class Input(val name: String, private val record: AudioRecord, private val outRate: Int, private val mixer: TimelineMixer, private val lanes: IntArray, private val onClose: () -> Unit) {
    @Volatile private var running = true
    @Volatile var dead = false
        private set
    private val thread = Thread({ loop() }, "in-$name")

    fun start() { record.startRecording(); check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "$name refused" }; thread.start() }

    val silenced get() = Build.VERSION.SDK_INT >= 29 && runCatching { record.activeRecordingConfiguration?.isClientSilenced }.getOrNull() == true

    private fun loop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val rs = Resampler(record.sampleRate, outRate)
        val buf = ShortArray(record.sampleRate / 20)
        var errors = 0
        while (running) {
            val n = record.read(buf, 0, buf.size)
            if (n > 0) {
                errors = 0
                val pcm = rs.process(buf, n)
                val t = System.nanoTime()
                for (l in lanes) mixer.write(l, pcm, pcm.size, t)
            } else if (n < 0 || ++errors > 20) { dead = running; break } else Thread.sleep(20)
        }
    }

    fun stop() {
        running = false
        runCatching { record.stop() }
        thread.join(500)
        runCatching { record.release() }
        runCatching { onClose() }
    }
}

/** Opens the audio sources behind each [Rung]. Runs inside the shell process. */
@SuppressLint("MissingPermission", "PrivateApi")
class Sources(private val ctx: Context) {
    private val shell = Process.myUid() == 2000

    fun record(source: Int, rate: Int): AudioRecord {
        val fmt = AudioFormat.Builder().setSampleRate(rate).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_IN_MONO).build()
        val size = maxOf(AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT), rate) // half a second
        val r = try {
            AudioRecord.Builder().apply { if (Build.VERSION.SDK_INT >= 31) setContext(ctx) }.setAudioSource(source).setAudioFormat(fmt).setBufferSizeInBytes(size).build()
        } catch (t: Exception) {
            // Some manufacturers' builders fail outside a normal app process; the old constructor still works there.
            @Suppress("DEPRECATION") AudioRecord(source, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, size)
        }
        if (r.state != AudioRecord.STATE_INITIALIZED) { r.release(); throw IOException("source $source not available") }
        return r
    }

    /** What the calling app plays to the user, i.e. the other person's voice. It keeps playing normally. */
    fun appPlayback(): Pair<AudioRecord, () -> Unit> {
        if (Build.VERSION.SDK_INT < 30) throw IOException("needs Android 11")
        val pkg = "android.media.audiopolicy"
        val ruleB = Class.forName("$pkg.AudioMixingRule\$Builder")
        val rule = ruleB.getConstructor().newInstance().let { b ->
            val usage = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).build()
            ruleB.getMethod("addRule", AudioAttributes::class.java, Int::class.javaPrimitiveType).invoke(b, usage, 1)
            ruleB.getMethod("voiceCommunicationCaptureAllowed", Boolean::class.javaPrimitiveType).invoke(b, true)
            ruleB.getMethod("build").invoke(b)!!
        }
        val mixB = Class.forName("$pkg.AudioMix\$Builder")
        val mix = mixB.getConstructor(rule.javaClass).newInstance(rule).let { b ->
            val f = AudioFormat.Builder().setSampleRate(48000).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build()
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
            val r = policy.javaClass.getMethod("createAudioRecordSink", mix.javaClass).invoke(policy, mix) as AudioRecord
            if (r.state != AudioRecord.STATE_INITIALIZED) { r.release(); throw IOException("playback sink not available") }
            r to close
        } catch (t: Throwable) { runCatching(close); throw t }
    }

    private fun input(name: String, source: Int, rate: Int, mixer: TimelineMixer, vararg lanes: Int) = Input(name, record(source, rate), rate, mixer, lanes) {}

    private fun playback(rate: Int, mixer: TimelineMixer): Input {
        val (r, close) = appPlayback()
        return Input("app", r, rate, mixer, intArrayOf(1), close)
    }

    private fun open(rung: Rung, rate: Int, mixer: TimelineMixer): List<Input> = when (rung) {
        Rung.LINE_SPLIT -> pair({ input("uplink", MediaRecorder.AudioSource.VOICE_UPLINK, rate, mixer, 0) }, { input("downlink", MediaRecorder.AudioSource.VOICE_DOWNLINK, rate, mixer, 1) })
        Rung.LINE_AND_MIC -> pair({ input("downlink", MediaRecorder.AudioSource.VOICE_DOWNLINK, rate, mixer, 1) }, { input("mic", MediaRecorder.AudioSource.VOICE_RECOGNITION, rate, mixer, 0) })
        Rung.LINE_MIX -> listOf(input("call", MediaRecorder.AudioSource.VOICE_CALL, rate, mixer, 0, 1))
        Rung.APP_AND_MIC -> pair({ playback(rate, mixer) }, { input("mic", MediaRecorder.AudioSource.VOICE_RECOGNITION, rate, mixer, 0) })
        Rung.APP_AND_RAW_MIC -> pair({ playback(rate, mixer) }, { input("rawmic", MediaRecorder.AudioSource.MIC, rate, mixer, 0) })
        else -> listOf(input("mic", MediaRecorder.AudioSource.VOICE_RECOGNITION, rate, mixer, 0, 1))
    }

    private fun pair(a: () -> Input, b: () -> Input): List<Input> {
        val first = a()
        return try { listOf(first, b()) } catch (t: Throwable) { first.stop(); throw t }
    }

    /** Opens and starts everything a rung needs, or throws with nothing left open. */
    internal fun start(rung: Rung, rate: Int, mixer: TimelineMixer): Running {
        val foreground = shell && Build.VERSION.SDK_INT == 30
        if (foreground) holdForeground()
        try {
            val inputs = open(rung, rate, mixer)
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
        fun info(): String = JSONObject().put("rung", rung.id).put("split", rung.split)
            .put("inputs", inputs.joinToString("+") { it.name }).put("silenced", inputs.any { it.silenced }).toString()
        fun stop() = inputs.forEach { it.stop() }
    }
}

/**
 * A running capture. Audio goes into the pipe the app reads. Should the app go away, it goes into a file instead,
 * which the app collects when it is back.
 */
class Capture(private val sources: Sources, val session: String, first: Rung, private val rate: Int, private var out: OutputStream?, private val spoolDir: File, private val onEnd: (Capture) -> Unit) {
    private val start = System.nanoTime()
    private val mixer = TimelineMixer(rate, 2, start)
    private val queue = ArrayBlockingQueue<ByteArray>(400)
    @Volatile private var running = true
    @Volatile private var active: Sources.Running? = null
    @Volatile var orphaned = false
        private set
    private var spool: OutputStream? = null
    private var spooled = 0L

    init {
        active = sources.start(first, rate, mixer)
        Thread({ pump() }, "mix").start()
        Thread({ drain() }, "out").start()
    }

    @Synchronized
    fun switch(rung: Rung) {
        if (!running) return
        active?.stop()
        active = null
        active = sources.start(rung, rate, mixer)
        offer(Wire.pack(Wire.INFO, active!!.info().toByteArray()))
    }

    private fun offer(frame: ByteArray) {
        // A reader that has been stuck for half a minute is as good as gone.
        if (!queue.offer(frame)) { orphaned = true; runCatching { out?.close() }; queue.offer(frame, 200, TimeUnit.MILLISECONDS) }
    }

    private fun pump() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        active?.let { offer(Wire.pack(Wire.INFO, it.info().toByteArray())) }
        var lastInfo = System.nanoTime()
        while (running) {
            Thread.sleep(100)
            while (true) offer(Wire.pack(mixer.read(System.nanoTime(), rate / 5) ?: break))
            val now = System.nanoTime()
            if (now - lastInfo > 2_000_000_000L) {
                lastInfo = now
                active?.let { offer(Wire.pack(Wire.INFO, JSONObject(it.info()).put("dead", it.dead).toString().toByteArray())) }
            }
        }
        queue.offer(END, 1, TimeUnit.SECONDS)
    }

    private fun drain() {
        while (true) {
            val f = queue.poll(5, TimeUnit.SECONDS) ?: if (running) continue else break
            if (f === END) break
            val o = out
            if (o != null && !orphaned) try { o.write(f); continue } catch (_: IOException) { orphaned = true; Log.w(ShellEnv.TAG, "app went away, keeping $session here") }
            toSpool(f)
        }
        runCatching { out?.close() }
        runCatching { spool?.close() }
        onEnd(this)
    }

    private fun toSpool(f: ByteArray) = runCatching {
        if (spooled > MAX_SPOOL || spoolDir.usableSpace < 300L shl 20) return@runCatching
        val s = spool ?: File(spoolDir, "$session-${System.currentTimeMillis()}.spool").outputStream().buffered(64 * 1024).also {
            spool = it
            it.write(Wire.pack(Wire.INFO, JSONObject().put("session", session).put("rate", rate).put("atMs", (System.nanoTime() - start) / 1_000_000).toString().toByteArray()))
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
