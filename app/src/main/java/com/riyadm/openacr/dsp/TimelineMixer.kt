package com.riyadm.openacr.dsp

import kotlin.math.abs

/**
 * Places audio from independent sources on one shared clock, without ever throwing a sample away.
 *
 * A source delivers its sound in order, but the moment it arrives says little: a busy phone reads late and then gets a lot
 * at once, some drivers deliver in bursts, and clocks differ a little. What arrives earliest within about a second shows
 * where a source really is. It is kept there by stretching or squeezing by a few percent, which nobody hears. Missing
 * parts come out as silence, so both sides of a call stay aligned and nothing blocks.
 *
 * What comes out is [latencyMs] old. A recording does not mind, and late sound still finds its place.
 */
class TimelineMixer(private val rate: Int, private val sources: Int, private val startNs: Long, private val latencyMs: Int = LATENCY_MS) {
    private inner class Track {
        val ring = ShortArray(cap)
        /** Where the next sample goes. */
        var end = -1L
        /** Samples since the source began. */
        var count = 0L
        var fresh = true
        /** The earliest arrival, now and in the stretch before. */
        var soonest = Long.MAX_VALUE
        var before = Long.MAX_VALUE
        var turned = 0L
        var last = 0L
        /** Chunks in a row that came late without catching up. */
        var behind = 0
    }

    private val latency = latencyMs.toLong() * rate / 1000
    private val cap = rate * 8
    private val tracks = Array(sources) { Track() }
    private var readPos = 0L

    private fun frameAt(ns: Long) = (ns - startNs) / 1000 * rate / 1_000_000

    /** A new input takes over [source]. Its sound has nothing to do with the arrival times of the one before. */
    @Synchronized
    fun begin(source: Int) { tracks[source].run { count = 0; fresh = true; soonest = Long.MAX_VALUE; before = Long.MAX_VALUE; behind = 0 } }

    /** @param endNs when the last sample of [pcm] was handed over */
    @Synchronized
    fun write(source: Int, pcm: ShortArray, length: Int, endNs: Long) {
        if (length <= 0 || length > cap / 2) return
        val t = tracks[source]
        val now = frameAt(endNs)
        if (now - t.turned > rate * 7 / 10) { t.before = t.soonest; t.soonest = Long.MAX_VALUE; t.turned = now }
        t.count += length
        val lag = now - t.count
        t.soonest = minOf(t.soonest, lag)
        // Late sound that was only waiting comes in quickly now. If it does not, a piece is really missing.
        if (lag > minOf(t.soonest, t.before) + rate / 10 && lag > t.last - length / 5) t.behind++ else t.behind = 0
        t.last = lag
        if (t.behind >= 3) { t.soonest = lag; t.before = Long.MAX_VALUE; t.behind = 0 }
        val want = minOf(t.soonest, t.before) + t.count - length
        val next = maxOf(t.end, readPos)
        val off = want - next
        val start: Long
        var size = length
        if (t.fresh || off > rate * 4 / 10) start = maxOf(want, next) // a real gap
        else {
            start = next
            if (abs(want - t.end) > rate * 15 / 1000) size += (want - t.end).coerceIn(-length / 25L, length / 25L).toInt()
        }
        t.fresh = false
        // Silence for whatever was skipped, since the ring still holds old sound there.
        if (t.end >= 0) for (i in maxOf(t.end, start - cap) until start) t.ring[(i % cap).toInt()] = 0
        if (size == length) for (i in 0 until length) t.ring[((start + i) % cap).toInt()] = pcm[i]
        else for (i in 0 until size) {
            val x = i.toFloat() * (length - 1) / (size - 1).coerceAtLeast(1)
            val k = x.toInt().coerceAtMost(length - 1)
            val a = pcm[k]; val b = pcm[minOf(k + 1, length - 1)]
            t.ring[((start + i) % cap).toInt()] = (a + (b - a) * (x - k)).toInt().toShort()
        }
        t.end = start + size
    }

    /** Everything that is due at [nowNs], in blocks of at most [maxFrames]. */
    fun due(nowNs: Long, maxFrames: Int): List<ShortArray> = buildList { while (true) add(read(nowNs, maxFrames) ?: break) }

    /** What is left when no source is running any more. */
    fun rest(nowNs: Long, maxFrames: Int) = due(nowNs + latencyMs * 1_000_000L, maxFrames)

    /** Interleaved frames that are due at [nowNs]; null when nothing is due yet. */
    @Synchronized
    fun read(nowNs: Long, maxFrames: Int): ShortArray? {
        // After a long sleep, go on with the oldest sound the rings still hold.
        val from = maxOf(readPos, tracks.maxOf { it.end } - cap)
        val n = minOf(maxFrames.toLong(), frameAt(nowNs) - latency - from).toInt()
        if (n <= 0) return null
        val out = ShortArray(n * sources)
        for (s in 0 until sources) {
            val t = tracks[s]
            for (i in 0 until n) {
                val p = from + i
                if (p < t.end) {
                    val idx = (p % cap).toInt()
                    out[i * sources + s] = t.ring[idx]
                    t.ring[idx] = 0
                }
            }
        }
        readPos = from + n
        return out
    }

    companion object { const val LATENCY_MS = 800 }
}
