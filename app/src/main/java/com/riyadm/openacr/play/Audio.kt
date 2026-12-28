package com.riyadm.openacr.play

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import com.riyadm.openacr.Graph
import com.riyadm.openacr.dsp.Peaks
import com.riyadm.openacr.dsp.Resampler
import com.riyadm.openacr.record.Encoder
import com.riyadm.openacr.record.Finalizer
import com.riyadm.openacr.record.Format
import com.riyadm.openacr.record.JournalWriter
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Reads finished audio files: for outlines, transcripts and exports. */
object Audio {
    fun durationMs(ctx: Context, uri: String): Long {
        val m = MediaMetadataRetriever()
        return try { Graph.library.store.descriptor(uri).use { m.setDataSource(it.fileDescriptor) }; m.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0 } catch (_: Exception) { 0 } finally { runCatching { m.release() } }
    }

    /** Decodes a file piece by piece. [each] gets interleaved samples, their rate, channels and position, and returns false to stop. */
    fun decode(uri: String, fromMs: Long = 0, each: (ShortArray, Int, Int, Long) -> Boolean) {
        val ex = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            Graph.library.store.descriptor(uri).use { ex.setDataSource(it.fileDescriptor) }
            val track = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true } ?: throw IOException("No audio in this file")
            ex.selectTrack(track)
            val f = ex.getTrackFormat(track)
            if (fromMs > 0) ex.seekTo(fromMs * 1000, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val c = MediaCodec.createDecoderByType(f.getString(MediaFormat.KEY_MIME)!!).also { codec = it }
            c.configure(f, null, null, 0)
            c.start()
            var rate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var ch = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            val info = MediaCodec.BufferInfo()
            var fed = false
            var idle = 0
            while (idle < 500) {
                if (!fed) {
                    val i = c.dequeueInputBuffer(5000)
                    if (i >= 0) {
                        val n = ex.readSampleData(c.getInputBuffer(i)!!, 0)
                        if (n < 0) { c.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); fed = true } else { c.queueInputBuffer(i, 0, n, ex.sampleTime, 0); ex.advance() }
                    }
                }
                val o = c.dequeueOutputBuffer(info, 5000)
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) { rate = c.outputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE); ch = c.outputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT) }
                if (o < 0) { idle++; continue }
                idle = 0
                if (info.size > 0) {
                    val b = c.getOutputBuffer(o)!!.apply { position(info.offset); limit(info.offset + info.size) }
                    val s = ShortArray(info.size / 2)
                    b.order(ByteOrder.nativeOrder()).asShortBuffer().get(s)
                    if (!each(s, rate, ch, info.presentationTimeUs / 1000)) return
                }
                c.releaseOutputBuffer(o, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
            }
            throw IOException("The file could not be read to its end")
        } finally { codec?.let { runCatching { it.stop() }; it.release() }; ex.release() }
    }

    /** Works out the outline of a recording that came without one, such as an imported file. */
    fun outline(uri: String, wanted: () -> Boolean = { true }): Pair<ByteArray, Int> {
        var p: Peaks? = null
        var chans = 1
        var peak = IntArray(2)
        var n = 0
        decode(uri) { s, rate, ch, _ ->
            val pk = p ?: Peaks(ch.coerceAtMost(2)).also { p = it; chans = ch.coerceAtMost(2) }
            for (i in s.indices step ch) {
                for (k in 0 until chans) { val a = Math.abs(s[i + k].toInt()); if (a > peak[k]) peak[k] = a }
                if (++n >= rate / 10) { for (k in 0 until chans) pk.add(peak[k]); peak = IntArray(2); n = 0 }
            }
            wanted()
        }
        return (p?.toByteArray() ?: ByteArray(0)) to chans
    }

    class ExportOptions(val format: Format, val fromMs: Long = 0, val toMs: Long = Long.MAX_VALUE, val mono: Boolean = false, val gainMe: Float = 1f, val gainThem: Float = 1f)

    /** Writes a changed copy: cut, converted, mixed to one channel, or with one side louder. */
    fun export(ctx: Context, uri: String, o: ExportOptions, target: File, progress: (Long) -> Unit = {}) {
        val journal = File(ctx.cacheDir, "export-${System.nanoTime()}.oaj")
        var enc: Encoder? = null
        var j: JournalWriter? = null
        var rs: List<Resampler>? = null
        try {
            decode(uri, o.fromMs) { s, rate, ch, at ->
                val outCh = if (o.mono || !o.format.stereo) 1 else ch.coerceAtMost(2)
                val outRate = if (o.format == Format.AMR) 8000 else if (o.format == Format.OPUS) listOf(8000, 12000, 16000, 24000, 48000).firstOrNull { it >= rate } ?: 48000 else rate
                val e = enc ?: run {
                    val w = JournalWriter(journal, JSONObject().put("format", o.format.id)).also { j = it }
                    rs = List(outCh) { Resampler(rate, outRate) }
                    Encoder(o.format, outRate, outCh, object : Encoder.Sink { override fun onFormat(json: JSONObject) = w.csd(json); override fun onPacket(ptsUs: Long, data: ByteBuffer, length: Int) = w.packet(ptsUs, data, length) }).also { enc = it }
                }
                val frames = s.size / ch
                val from = ((o.fromMs - at) * rate / 1000).coerceIn(0, frames.toLong()).toInt()
                val to = if (o.toMs == Long.MAX_VALUE) frames else ((o.toMs - at) * rate / 1000).coerceIn(from.toLong(), frames.toLong()).toInt()
                if (to > from) {
                    val lanes = Array(outCh) { k -> ShortArray(to - from) { i -> val b = (from + i) * ch; when { ch == 1 -> s[b]; outCh == 1 -> clip(s[b] * o.gainMe + s[b + 1] * o.gainThem); else -> clip(s[b + k] * if (k == 0) o.gainMe else o.gainThem) } } }
                    val res = lanes.mapIndexed { k, l -> rs!![k].process(l) }
                    val n = res.minOf { it.size }
                    e.feed(if (outCh == 1) res[0] else ShortArray(n * 2) { res[it % 2][it / 2] }, n)
                }
                progress(at)
                at + frames * 1000L / rate < o.toMs
            }
            (enc ?: throw IOException("Nothing to export")).finish()
            enc = null
            j!!.close()
            if (Finalizer.build(journal, o.format, target).packets == 0) throw IOException("Nothing to export")
        } finally { runCatching { enc?.finish() }; runCatching { j?.close() }; journal.delete() }
    }

    private fun clip(v: Float) = v.toInt().coerceIn(-32768, 32767).toShort()
}
