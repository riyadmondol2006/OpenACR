package com.riyadm.openacr.record

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.Process
import android.util.Log
import com.riyadm.openacr.dsp.Resampler
import com.riyadm.openacr.dsp.TimelineMixer
import com.riyadm.openacr.priv.IRecorderDaemon
import com.riyadm.openacr.priv.Wire
import org.json.JSONObject
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.roundToInt

class Chunk(val pcm: ShortArray, val channels: Int) { val frames get() = pcm.size / channels }

/** A stream of audio that never blocks its reader for long. */
abstract class PcmSource {
    protected val queue = ArrayBlockingQueue<Chunk>(300)
    @Volatile var ended = false
        protected set
    @Volatile var silenced = false
        protected set
    /** One of several inputs broke. The rest goes on, but the method has to be opened again. */
    @Volatile var dead = false
        protected set
    /** Whether the two channels are the two sides at the moment. Null when the method alone tells. */
    @Volatile var split: Boolean? = null
        protected set
    /** How long the other person was heard in app sound, and on the phone line. */
    @Volatile var appMs = 0L
        protected set
    @Volatile var lineMs = 0L
        protected set
    /** Their side of the phone line has been exactly silent. */
    @Volatile var lineDeaf = false
        protected set
    /** Both sides of the line turned out to be the same sound. */
    @Volatile var twins = false
        protected set
    /** How old the sound is when it gets here. */
    open val delayMs get() = 0
    fun poll(ms: Long): Chunk? = queue.poll(ms, TimeUnit.MILLISECONDS)
    abstract fun close()
    protected fun put(c: Chunk) { if (!queue.offer(c)) { queue.poll(); queue.offer(c) } }
}

/** Audio captured by the engine that runs with shell rights. Always two channels: you, then them. */
class DaemonSource(private val daemon: IRecorderDaemon, private val session: String, rung: Rung, rate: Int, native: Int = 0) : PcmSource() {
    private val pipe = ParcelFileDescriptor.AutoCloseInputStream(daemon.start(session, rung.id, rate, native))
    @Volatile private var closed = false
    private val thread = Thread({
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        val s = Wire.stream(pipe)
        try {
            while (!closed) {
                val f = Wire.read(s) ?: break
                if (f.type == Wire.PCM) put(Chunk(f.samples(), 2))
                else if (f.type == Wire.INFO) JSONObject(f.text()).let { silenced = it.optBoolean("silenced"); dead = it.optBoolean("dead"); split = it.optBoolean("split", true); appMs = it.optLong("appMs"); lineMs = it.optLong("lineMs"); lineDeaf = it.optLong("lineZero") > 700; twins = it.optBoolean("twins") }
            }
        } catch (e: Exception) { if (!closed) Log.w("OpenACR.recorder", "pipe", e) }
        ended = true
    }, "daemon-pcm").apply { start() }

    override val delayMs get() = TimelineMixer.LATENCY_MS

    fun switch(rung: Rung, native: Int) { dead = false; twins = false; silenced = false; daemon.switchRung(rung.id, native) }

    override fun close() {
        // First the end, then the reader: it still gets everything that was on its way.
        runCatching { daemon.stop(session) }
        thread.join(1000)
        closed = true
        runCatching { pipe.close() }
        thread.join(200)
    }
}

/** Audio captured by the app itself. */
@SuppressLint("MissingPermission")
class MicSource(ctx: Context, rung: Rung, private val rate: Int) : PcmSource() {
    private val record: AudioRecord
    @Volatile private var closed = false
    private val thread: Thread

    init {
        val source = when (rung) {
            Rung.VOICE_COMMUNICATION -> MediaRecorder.AudioSource.VOICE_COMMUNICATION
            Rung.VOICE_CALL -> MediaRecorder.AudioSource.VOICE_CALL
            Rung.MIC -> MediaRecorder.AudioSource.MIC
            Rung.UNPROCESSED -> MediaRecorder.AudioSource.UNPROCESSED
            else -> MediaRecorder.AudioSource.VOICE_RECOGNITION
        }
        val fmt = AudioFormat.Builder().setSampleRate(rate).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_IN_MONO).build()
        val size = maxOf(AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT), rate * 2)
        // Android 8.0 knows this source but forgot it in the list of allowed ones.
        val old = if (rung == Rung.VOICE_CALL && Build.VERSION.SDK_INT < 28) runCatching { withSource(source, fmt, size) }.getOrNull() else null
        val b = AudioRecord.Builder().setAudioSource(if (old != null) MediaRecorder.AudioSource.MIC else source).setAudioFormat(fmt).setBufferSizeInBytes(size)
        if (Build.VERSION.SDK_INT >= 31) b.setContext(ctx)
        if (Build.VERSION.SDK_INT >= 30) b.setPrivacySensitive(false)
        record = old ?: b.build()
        try {
            check(record.state == AudioRecord.STATE_INITIALIZED) { "not available" }
            record.startRecording()
            check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "refused" }
        } catch (t: Throwable) { record.release(); throw t }
        thread = Thread({ loop() }, "mic-pcm").apply { start() }
    }

    @SuppressLint("DiscouragedPrivateApi", "SoonBlockedPrivateApi")
    private fun withSource(source: Int, fmt: AudioFormat, size: Int): AudioRecord {
        val a = AudioAttributes.Builder().build()
        AudioAttributes::class.java.getDeclaredField("mSource").apply { isAccessible = true }.setInt(a, source)
        val int = Int::class.javaPrimitiveType
        return AudioRecord::class.java.getConstructor(AudioAttributes::class.java, AudioFormat::class.java, int, int).newInstance(a, fmt, size, 0)
    }

    private fun loop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val buf = ShortArray(rate / 10)
        var start = 0L
        var total = 0L
        var fix: Resampler? = null
        var lastRatio = 0.0
        var n = 0
        while (!closed) {
            val r = record.read(buf, 0, buf.size)
            if (r < 0) break
            if (r == 0) continue
            // A few phones deliver audio at another speed than they claim, which would make voices slow or shrill.
            // Measured over eight seconds, and believed only when the next eight say the same.
            val now = System.nanoTime()
            if (start == 0L) start = now else if (fix == null) {
                total += r
                if (total > rate * 8L) {
                    val ratio = total * 1e9 / (now - start) / rate
                    if (abs(ratio - 1) > 0.04 && abs(ratio - lastRatio) < 0.01) fix = Resampler((ratio * rate).roundToInt(), rate)
                    lastRatio = ratio
                    total = 0
                    start = now
                }
            }
            if (n++ % 10 == 0 && Build.VERSION.SDK_INT >= 29) silenced = runCatching { record.activeRecordingConfiguration?.isClientSilenced }.getOrNull() == true
            put(Chunk(fix?.process(buf, r) ?: buf.copyOf(r), 1))
        }
        ended = true
    }

    override fun close() {
        closed = true
        runCatching { record.stop() }
        thread.join(500)
        record.release()
    }
}
