package com.riyadm.openacr.record

import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.util.Base64
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Builds the finished audio file out of a journal, without re-encoding. */
object Finalizer {
    class Result(val durationMs: Long, val packets: Int, /** Packets that could not be used, because nothing says how they are encoded. */ val unread: Int, val peaks: ByteArray?, val events: List<Pair<Long, JSONObject>>, val rate: Int, val channels: Int)

    fun build(journal: File, format: Format, target: File): Result {
        val events = ArrayList<Pair<Long, JSONObject>>()
        var peaks: ByteArray? = null
        var writer: PacketWriter? = null
        var fmt: JSONObject? = null
        var packets = 0
        var unread = 0
        var last = -1L
        var prev = 0L
        try {
            for (r in JournalReader(journal).records()) when (r.type) {
                JournalWriter.CSD -> if (writer == null) { fmt = r.json(); writer = open(format, fmt, target) }
                JournalWriter.PACKET -> if (writer == null) unread++ else writer.let {
                    // Players and the muxer need strictly rising timestamps, also where a call was resumed.
                    val pts = if (r.ptsUs <= last) last + 1 else r.ptsUs
                    it.write(pts, r.data)
                    prev = last; last = pts; packets++
                }
                JournalWriter.EVENT -> r.json().let { if (!Parts.isEdge(it)) events += r.ptsUs to it else peaks = null }
                JournalWriter.PEAKS -> peaks = r.data
            }
        } finally { writer?.close() }
        val rate = fmt?.optInt("rate") ?: 0
        val ch = fmt?.optInt("channels") ?: 1
        val tail = if (last > 0 && prev in 0 until last) last - prev else 0
        val duration = writer?.ms ?: if (last < 0) 0 else (last + tail) / 1000
        return Result(duration, packets, unread, peaks, events, rate, ch)
    }

    private fun open(format: Format, f: JSONObject, target: File): PacketWriter {
        target.delete()
        return when (format.codec) {
            Format.PCM -> WavWriter(target, f.getInt("rate"), f.getInt("channels"))
            MediaFormat.MIMETYPE_AUDIO_AMR_NB -> AmrWriter(target)
            MediaFormat.MIMETYPE_AUDIO_FLAC -> FlacWriter(target, f)
            MediaFormat.MIMETYPE_AUDIO_OPUS -> MuxWriter(target, MediaMuxer.OutputFormat.MUXER_OUTPUT_OGG, f)
            else -> MuxWriter(target, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4, f)
        }
    }


    private const val GAP_MS = 150
    private const val MAX_GAP_MS = 900_000L

    interface PacketWriter {
        fun write(ptsUs: Long, data: ByteArray)
        fun close()
        /** The length of what was written, where it does not follow from the timestamps. */
        val ms: Long? get() = null
    }

    private class MuxWriter(target: File, kind: Int, f: JSONObject) : PacketWriter {
        private val mux = MediaMuxer(target.path, kind)
        private val track: Int
        private val info = MediaCodec.BufferInfo()
        private var written = 0

        init {
            val m = MediaFormat.createAudioFormat(f.getString("mime"), f.getInt("rate"), f.getInt("channels"))
            for (k in 0..2) f.optString("csd-$k").takeIf { it.isNotEmpty() }?.let { m.setByteBuffer("csd-$k", ByteBuffer.wrap(Base64.decode(it, Base64.NO_WRAP))) }
            track = mux.addTrack(m)
            mux.start()
        }

        override fun write(ptsUs: Long, data: ByteArray) {
            info.set(0, data.size, ptsUs, MediaCodec.BUFFER_FLAG_KEY_FRAME)
            mux.writeSampleData(track, ByteBuffer.wrap(data), info)
            written++
        }

        override fun close() { try { if (written > 0) mux.stop() } finally { mux.release() } }
    }

    /** AMR files have no timestamps, so a gap has to be filled for everything after it to stay in its place. */
    class AmrWriter(target: File) : PacketWriter {
        private val out = target.outputStream().buffered(64 * 1024).apply { write("#!AMR\n".toByteArray()) }
        override var ms = 0L
            private set

        override fun write(ptsUs: Long, data: ByteArray) {
            val gap = ptsUs / 1000 - ms
            if (gap > GAP_MS) repeat((minOf(gap, MAX_GAP_MS) / 20).toInt()) { out.write(0x7C); ms += 20 }
            out.write(data)
            var i = 0
            while (i < data.size) { i += 1 + SIZES[data[i].toInt() shr 3 and 15]; ms += 20 }
        }

        override fun close() = out.close()

        private companion object { val SIZES = intArrayOf(12, 13, 15, 17, 19, 20, 26, 31, 5, 0, 0, 0, 0, 0, 0, 0) }
    }

    /** FLAC keeps the length in its header, which is only known at the end. Without it players cannot seek. */
    private class FlacWriter(private val target: File, f: JSONObject) : PacketWriter {
        private val rate = f.getInt("rate")
        private val out = target.outputStream().buffered(64 * 1024).apply { write(head(f)) }
        private var last = 0L
        private var before = 0L
        override fun write(ptsUs: Long, data: ByteArray) { out.write(data); before = last; last = ptsUs }
        override fun close() {
            out.close()
            val samples = (last + (last - before).coerceAtLeast(0)) * rate / 1_000_000
            RandomAccessFile(target, "rw").use { it.seek(18); val v = it.readLong(); it.seek(18); it.writeLong(withSamples(v, samples)) }
        }
    }

    /** The lowest 36 bits of this field are the number of samples. */
    fun withSamples(field: Long, samples: Long) = field and (0xFFFFFFFFFL.inv()) or (samples and 0xFFFFFFFFFL)

    fun head(f: JSONObject): ByteArray {
        val csd = f.optString("csd-0").ifEmpty { null }?.let { Base64.decode(it, Base64.NO_WRAP) } ?: ByteArray(0)
        val marker = "fLaC".toByteArray()
        if (csd.size >= 42 && csd.copyOf(4).contentEquals(marker)) return csd
        if (csd.size >= 38) return marker + csd
        // Some encoders hand out no header at all.
        val b = ByteBuffer.allocate(42).put(marker).put(0x80.toByte()).put(0).putShort(34).putShort(16).putShort(-1).put(ByteArray(6))
        b.putLong(f.getInt("rate").toLong() shl 44 or ((f.getInt("channels") - 1L) shl 41) or (15L shl 36))
        return b.put(ByteArray(16)).array()
    }

    class WavWriter(target: File, private val rate: Int, private val channels: Int) : PacketWriter {
        private val file = RandomAccessFile(target, "rw").apply { setLength(0); write(ByteArray(44)) }
        private var size = 0L
        override val ms get() = size * 1000 / (rate * channels * 2)

        override fun write(ptsUs: Long, data: ByteArray) {
            val gap = ptsUs / 1000 - ms
            if (gap > GAP_MS) { val tenth = ByteArray(rate / 10 * channels * 2); repeat((minOf(gap, MAX_GAP_MS) / 100).toInt()) { file.write(tenth); size += tenth.size } }
            file.write(data)
            size += data.size
        }

        override fun close() {
            val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            h.put("RIFF".toByteArray()).putInt((36 + size).toInt()).put("WAVEfmt ".toByteArray()).putInt(16).putShort(1).putShort(channels.toShort())
            h.putInt(rate).putInt(rate * channels * 2).putShort((channels * 2).toShort()).putShort(16).put("data".toByteArray()).putInt(size.toInt())
            file.seek(0); file.write(h.array()); file.close()
        }
    }
}
