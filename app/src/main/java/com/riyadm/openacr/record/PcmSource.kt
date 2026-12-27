package com.riyadm.openacr.record

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.Process
import com.riyadm.openacr.dsp.Resampler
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
    fun poll(ms: Long): Chunk? = queue.poll(ms, TimeUnit.MILLISECONDS)
    abstract fun close()
    protected fun put(c: Chunk) { if (!queue.offer(c)) { queue.poll(); queue.offer(c) } }
}

/** Audio captured by the engine that runs with shell rights. Always two channels: you, then them. */
class DaemonSource(private val daemon: IRecorderDaemon, private val session: String, rung: Rung, rate: Int) : PcmSource() {
    private val pipe = ParcelFileDescriptor.AutoCloseInputStream(daemon.start(session, rung.id, rate))
    @Volatile private var closed = false
    private val thread = Thread({
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        val s = Wire.stream(pipe)
        try {
            while (!closed) {
                val f = Wire.read(s) ?: break
                if (f.type == Wire.PCM) put(Chunk(f.samples(), 2))
                else if (f.type == Wire.INFO) JSONObject(f.text()).let { silenced = it.optBoolean("silenced"); if (it.optBoolean("dead")) ended = true }
            }
        } catch (_: Exception) {}
        ended = true
    }, "daemon-pcm").apply { start() }

    fun switch(rung: Rung) { daemon.switchRung(rung.id); queue.clear(); ended = false }

    override fun close() {
        closed = true
        runCatching { daemon.stop(session) }
        thread.join(800)
        runCatching { pipe.close() }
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
        val b = AudioRecord.Builder().setAudioSource(source).setAudioFormat(fmt).setBufferSizeInBytes(size)
        if (Build.VERSION.SDK_INT >= 31) b.setContext(ctx)
        if (Build.VERSION.SDK_INT >= 30) b.setPrivacySensitive(false)
        record = b.build()
        try {
            check(record.state == AudioRecord.STATE_INITIALIZED) { "not available" }
            record.startRecording()
            check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "refused" }
        } catch (t: Throwable) { record.release(); throw t }
        thread = Thread({ loop() }, "mic-pcm").apply { start() }
    }

    private fun loop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val buf = ShortArray(rate / 10)
        val start = System.nanoTime()
        var total = 0L
        var fix: Resampler? = null
        var checked = false
        var n = 0
        while (!closed) {
            val r = record.read(buf, 0, buf.size)
            if (r < 0) break
            if (r == 0) continue
            total += r
            // A few phones deliver audio at another speed than they claim, which would make voices slow or shrill.
            if (!checked && total > rate * 8L) {
                checked = true
                val real = total * 1e9 / (System.nanoTime() - start)
                if (abs(real / rate - 1) > 0.04) fix = Resampler(real.roundToInt(), rate)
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
