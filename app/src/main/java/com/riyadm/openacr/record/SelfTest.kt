package com.riyadm.openacr.record

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import com.riyadm.openacr.dsp.measure
import com.riyadm.openacr.priv.Privileged
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.PI
import kotlin.math.sin

/** Plays a short soft tone the way a calling app would, and checks that the engine hears it. */
object SelfTest {
    class Result(val them: Boolean, val mic: Boolean)

    suspend fun run(): Result? = withContext(Dispatchers.IO) {
        val d = Privileged.daemon?.takeIf { Privileged.ready } ?: return@withContext null
        val rate = 48000
        val source = runCatching { DaemonSource(d, "selftest", Rung.APP_AND_MIC, rate) }.getOrElse { return@withContext Result(false, false) }
        val track = AudioTrack.Builder().setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build()).setBufferSizeInBytes(rate).build()
        var them = false
        var mic = false
        try {
            val tone = Thread { runCatching { track.play(); val b = ShortArray(4800); var n = 0L; repeat(20) { for (i in b.indices) b[i] = (1500 * sin(2 * PI * 440 * n++ / rate)).toInt().toShort(); track.write(b, 0, b.size) } } }.apply { start() }
            val until = System.nanoTime() + 2_600_000_000L
            while (System.nanoTime() < until && !(them && mic)) {
                val c = source.poll(300) ?: continue
                if (measure(c.pcm, c.frames, 1, 2).rms > 200) them = true
                if (!measure(c.pcm, c.frames, 0, 2).allZero) mic = true
            }
            track.pause()
            tone.join(500)
        } finally { source.close(); runCatching { track.stop() }; track.release() }
        Result(them, mic)
    }
}
