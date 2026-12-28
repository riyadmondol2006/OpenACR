package com.riyadm.openacr.dsp

import kotlin.math.abs

/**
 * Places audio from independent sources on one shared clock.
 *
 * Every source delivers chunks stamped with the time their last sample arrived. Chunks are laid end to end while a
 * source is healthy; after a gap, or when its clock drifts too far, the source is put back where it belongs. Missing
 * parts come out as silence, so both sides of a call always stay aligned and nothing ever blocks.
 */
class TimelineMixer(private val rate: Int, private val sources: Int, private val startNs: Long, latencyMs: Int = 160) {
    private val latency = latencyMs.toLong() * rate / 1000
    private val cap = rate * 4
    private val ring = Array(sources) { ShortArray(cap) }
    private val writePos = LongArray(sources) { -1 }
    private var readPos = 0L
    private val resyncAt = rate * 120L / 1000

    private fun frameAt(ns: Long) = (ns - startNs) / 1000 * rate / 1_000_000

    /** @param endNs time of the last sample in [pcm] */
    @Synchronized
    fun write(source: Int, pcm: ShortArray, length: Int, endNs: Long) {
        if (length <= 0 || length > cap) return
        val expected = frameAt(endNs) - length
        val at = writePos[source]
        // Late or early by more than a moment: put the source back where the clock says it belongs.
        val start = if (at < 0 || abs(expected - at) > resyncAt) expected.coerceAtLeast(readPos) else at
        val r = ring[source]
        // Silence for whatever was skipped, since the ring still holds old audio there.
        if (at in 0 until start) for (i in maxOf(at, start - cap) until start) r[(i % cap).toInt()] = 0
        for (i in 0 until length) {
            val p = start + i
            if (p >= readPos) r[(p % cap).toInt()] = pcm[i]
        }
        writePos[source] = start + length
    }

    /** Everything that is due at [nowNs], in blocks of at most [maxFrames]. */
    fun due(nowNs: Long, maxFrames: Int): List<ShortArray> = buildList { while (true) add(read(nowNs, maxFrames) ?: break) }

    /** Interleaved frames that are due at [nowNs]; null when nothing is due yet. */
    @Synchronized
    fun read(nowNs: Long, maxFrames: Int): ShortArray? {
        val due = frameAt(nowNs) - latency - readPos
        if (due <= 0) return null
        // After a long sleep, go on with the oldest sound the rings still hold.
        val from = maxOf(readPos, writePos.max() - cap)
        val n = minOf(maxFrames.toLong(), frameAt(nowNs) - latency - from).toInt()
        if (n <= 0) return null
        val out = ShortArray(n * sources)
        for (s in 0 until sources) {
            val end = writePos[s]
            val r = ring[s]
            for (i in 0 until n) {
                val p = from + i
                if (p < end) {
                    val idx = (p % cap).toInt()
                    out[i * sources + s] = r[idx]
                    r[idx] = 0
                }
            }
        }
        readPos = from + n
        return out
    }
}
