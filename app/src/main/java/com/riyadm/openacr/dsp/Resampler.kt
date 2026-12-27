package com.riyadm.openacr.dsp

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Streaming windowed-sinc sample rate converter for one channel of 16-bit audio.
 * Works for any pair of rates and keeps state between calls, so chunk borders never click.
 */
class Resampler(private val inRate: Int, private val outRate: Int) {
    private val passThrough = inRate == outRate
    private val half = 12
    private val phases = 128
    private val cutoff = min(1.0, outRate.toDouble() / inRate) * 0.94
    private val span = if (passThrough) 0 else Math.ceil(half / cutoff).toInt()
    private val taps = span * 2
    private val table = if (passThrough) FloatArray(0) else buildTable()
    private var hist = ShortArray(taps + 4096)
    private var filled = if (passThrough) 0 else span // leading zeros, so the output is not delayed
    private var pos = span.toDouble()
    private val step = inRate.toDouble() / outRate

    private fun buildTable() = FloatArray((phases + 1) * taps).also { t ->
        for (p in 0..phases) {
            val frac = p.toDouble() / phases
            var sum = 0.0
            for (i in 0 until taps) {
                val x = i - (span - 1) - frac
                val s = if (x == 0.0) cutoff else sin(PI * x * cutoff) / (PI * x)
                val w = if (Math.abs(x) >= span) 0.0 else 0.5 + 0.5 * cos(PI * x / span)
                t[p * taps + i] = (s * w).toFloat()
                sum += s * w
            }
            for (i in 0 until taps) t[p * taps + i] = (t[p * taps + i] / sum).toFloat()
        }
    }

    fun process(input: ShortArray, length: Int = input.size): ShortArray {
        if (passThrough) return input.copyOf(length)
        if (filled + length > hist.size) hist = hist.copyOf(maxOf(hist.size * 2, filled + length))
        input.copyInto(hist, filled, 0, length)
        filled += length
        val out = ShortArray(((filled - span - pos) / step).toInt().coerceAtLeast(0) + 2)
        var n = 0
        while (pos + span < filled) {
            val base = pos.toInt()
            val row = Math.round((pos - base) * phases).toInt() * taps
            var acc = 0f
            val start = base - span + 1
            for (i in 0 until taps) acc += table[row + i] * hist[start + i]
            out[n++] = acc.toInt().coerceIn(-32768, 32767).toShort()
            pos += step
        }
        val drop = (pos.toInt() - span).coerceIn(0, filled)
        if (drop > 0) {
            hist.copyInto(hist, 0, drop, filled)
            filled -= drop
            pos -= drop
        }
        return if (n == out.size) out else out.copyOf(n)
    }
}
