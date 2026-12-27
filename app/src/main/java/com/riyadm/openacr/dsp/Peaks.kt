package com.riyadm.openacr.dsp

import java.io.ByteArrayOutputStream

/** Loudness outline of a recording: one byte per channel for every 100 ms. */
class Peaks(val channels: Int) {
    private val out = ByteArrayOutputStream()
    fun add(peak: Int) = out.write((Math.sqrt(peak / 32768.0) * 255).toInt().coerceIn(0, 255))
    fun toByteArray(): ByteArray = out.toByteArray()

    companion object {
        /** Squeezes [data] into [bars] values between 0 and 1 for one channel. */
        fun bars(data: ByteArray, channels: Int, channel: Int, bars: Int): FloatArray {
            val frames = data.size / channels.coerceAtLeast(1)
            val res = FloatArray(bars)
            if (frames == 0 || bars == 0) return res
            for (b in 0 until bars) {
                val from = (b.toLong() * frames / bars).toInt()
                val to = ((b + 1L) * frames / bars).toInt().coerceIn(from + 1, maxOf(frames, from + 1))
                var m = 0
                for (i in from until minOf(to, frames)) m = maxOf(m, data[i * channels + channel].toInt() and 255)
                res[b] = m / 255f
            }
            return res
        }
    }
}
