package com.riyadm.openacr.record

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.util.Base64
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Turns PCM into packets of the chosen format and hands them to [sink]. */
class Encoder(private val format: Format, val rate: Int, val channels: Int, private val sink: Sink) {
    interface Sink {
        fun onFormat(json: JSONObject)
        fun onPacket(ptsUs: Long, data: ByteBuffer, length: Int)
    }

    private var codec: MediaCodec? = null
    private val info = MediaCodec.BufferInfo()
    private var framesIn = 0L
    private var formatSent = false
    private var pcm = ByteBuffer.allocate(0)

    /** Continue timestamps after already written audio. */
    var basePtsUs = 0L

    init {
        if (format.codec == Format.PCM) {
            sink.onFormat(JSONObject().put("mime", Format.PCM).put("rate", rate).put("channels", channels))
            formatSent = true
        } else {
            val f = MediaFormat.createAudioFormat(format.codec, rate, channels)
            f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 32 * 1024)
            f.setInteger(MediaFormat.KEY_PCM_ENCODING, 2)
            when (format.codec) {
                MediaFormat.MIMETYPE_AUDIO_FLAC -> { f.setInteger(MediaFormat.KEY_FLAC_COMPRESSION_LEVEL, 5); f.setInteger(MediaFormat.KEY_BIT_RATE, rate * channels * 16) }
                else -> f.setInteger(MediaFormat.KEY_BIT_RATE, bitrate(format, rate) * channels)
            }
            if (format.codec == MediaFormat.MIMETYPE_AUDIO_AAC) f.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            val c = MediaCodec.createEncoderByType(format.codec)
            try {
                c.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                c.start()
            } catch (t: Throwable) { c.release(); throw t }
            codec = c
        }
    }

    val positionUs get() = basePtsUs + framesIn * 1_000_000L / rate

    fun feed(samples: ShortArray, frames: Int) {
        val bytes = frames * channels * 2
        if (pcm.capacity() < bytes) pcm = ByteBuffer.allocate(bytes).order(ByteOrder.LITTLE_ENDIAN)
        pcm.clear()
        pcm.asShortBuffer().put(samples, 0, frames * channels)
        pcm.limit(bytes)
        val c = codec
        if (c == null) {
            sink.onPacket(positionUs, pcm, bytes)
            framesIn += frames
            return
        }
        var stalled = 0
        while (pcm.hasRemaining()) {
            val i = c.dequeueInputBuffer(20_000)
            if (i >= 0) {
                val b = c.getInputBuffer(i)!!
                b.clear()
                val n = minOf(b.remaining() / (2 * channels) * (2 * channels), pcm.remaining())
                b.put(pcm.duplicate().apply { limit(position() + n) })
                pcm.position(pcm.position() + n)
                c.queueInputBuffer(i, 0, n, positionUs, 0)
                framesIn += n / (2 * channels)
                stalled = 0
            } else check(++stalled < 100) { "encoder stalled" }
            drain(false)
        }
    }

    private fun drain(end: Boolean) {
        val c = codec ?: return
        var idle = 0
        while (true) {
            val o = c.dequeueOutputBuffer(info, if (end) 20_000 else 0)
            when {
                o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> sendFormat(c.outputFormat)
                o >= 0 -> {
                    val b = c.getOutputBuffer(o)!!
                    if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        if (!formatSent) sendFormat(c.outputFormat)
                        b.position(info.offset).limit(info.offset + info.size)
                        sink.onPacket(info.presentationTimeUs, b, info.size)
                    }
                    c.releaseOutputBuffer(o, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                    idle = 0
                }
                o == MediaCodec.INFO_TRY_AGAIN_LATER -> if (!end || ++idle > 50) return
            }
        }
    }

    private fun sendFormat(f: MediaFormat) {
        if (formatSent) return
        formatSent = true
        val j = JSONObject().put("mime", format.codec).put("rate", rate).put("channels", channels)
        for (k in 0..2) f.getByteBuffer("csd-$k")?.let { b ->
            val d = b.duplicate().apply { rewind() }
            j.put("csd-$k", Base64.encodeToString(ByteArray(d.remaining()).also { d.get(it) }, Base64.NO_WRAP))
        }
        sink.onFormat(j)
    }

    fun finish() {
        val c = codec ?: return
        codec = null
        try {
            var tries = 0
            while (tries++ < 50) {
                val i = c.dequeueInputBuffer(20_000)
                if (i >= 0) { c.queueInputBuffer(i, 0, 0, positionUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM); break }
                codec = c; drain(false); codec = null
            }
            codec = c; drain(true)
        } finally {
            codec = null
            runCatching { c.stop() }
            c.release()
        }
    }

    companion object {
        fun bitrate(f: Format, rate: Int) = if (f.bitratePerChannel > 0) f.bitratePerChannel else if (rate >= 32000) 48000 else 32000
    }
}
