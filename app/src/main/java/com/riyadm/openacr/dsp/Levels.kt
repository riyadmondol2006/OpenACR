package com.riyadm.openacr.dsp

import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/** What one 100 ms block of one channel sounded like. */
data class Block(val rms: Float, val peak: Int, val allZero: Boolean = peak == 0)

fun measure(pcm: ShortArray, frames: Int, channel: Int, channels: Int): Block {
    var sum = 0.0
    var peak = 0
    var i = channel
    repeat(frames) {
        val v = pcm[i].toInt()
        sum += v * v.toDouble()
        val a = abs(v)
        if (a > peak) peak = a
        i += channels
    }
    return Block(sqrt(sum / max(1, frames)).toFloat(), peak)
}

/** Tells speech from background noise with an adaptive noise floor. */
class SpeechMeter {
    private var floor = 40f
    var speechMs = 0L
        private set
    var totalMs = 0L
        private set
    var speechLevel = 0f
        private set

    fun add(b: Block, ms: Int): Boolean {
        totalMs += ms
        if (b.allZero) return false
        floor = if (b.rms < floor) floor * 0.7f + b.rms * 0.3f else floor * 1.01f + 0.05f
        floor = floor.coerceIn(4f, 600f)
        val speaking = b.rms > max(floor * 3f, 45f)
        if (speaking) {
            speechMs += ms
            speechLevel = if (speechLevel == 0f) b.rms else speechLevel * 0.95f + b.rms * 0.05f
        }
        return speaking
    }
}

/** Cuts rumble, evens out loudness and never clips. One instance per channel. */
class VoiceLeveler(private val rate: Int, private val auto: Boolean, manualDb: Int, private val maxAutoGain: Float) {
    private val meter = SpeechMeter()
    private val manual = 10f.pow(manualDb / 20f)
    private var gain = 1f
    private val a = (1.0 / (1.0 + 2 * Math.PI * 80 / rate)).toFloat()
    private var px = 0f
    private var py = 0f

    fun process(pcm: ShortArray, frames: Int, channel: Int, channels: Int) {
        val b = measure(pcm, frames, channel, channels)
        val speaking = meter.add(b, frames * 1000 / rate)
        val target = if (!auto) manual else {
            val level = meter.speechLevel
            val wanted = if (level < 20f) 1f else (TARGET_RMS / level).coerceIn(0.5f, maxAutoGain)
            (if (speaking) wanted else min(wanted, gain)) * manual
        }
        val from = gain
        // Loud blocks pull the gain down at once, quiet ones let it rise slowly.
        val limit = if (b.peak > 0) 31000f / b.peak else target
        val to = min(if (target < from) target else from + (target - from) * 0.12f, limit)
        gain = to
        var i = channel
        for (n in 0 until frames) {
            val x = pcm[i].toFloat()
            py = a * (py + x - px)
            px = x
            val g = if (to < from) to else from + (to - from) * n / frames
            pcm[i] = softClip(py * g)
            i += channels
        }
    }

    private fun softClip(v: Float): Short {
        val m = abs(v)
        if (m <= 28000f) return v.toInt().toShort()
        val over = (m - 28000f) / 4767f
        val y = 28000f + 4767f * (over / (1f + over))
        return (if (v < 0) -y else y).toInt().toShort()
    }

    companion object { const val TARGET_RMS = 3200f }
}

/**
 * Some phones hand out the same stream for "my side" and "their side". This spots it, so the
 * recording is stored honestly as one channel instead of pretending to be stereo.
 */
class TwinDetector {
    private var same = 0
    private var different = 0

    fun add(pcm: ShortArray, frames: Int) {
        var sxy = 0.0
        var sxx = 0.0
        var syy = 0.0
        for (i in 0 until frames) {
            val x = pcm[i * 2].toDouble()
            val y = pcm[i * 2 + 1].toDouble()
            sxy += x * y; sxx += x * x; syy += y * y
        }
        val floor = 60.0 * 60.0 * frames
        if (sxx < floor || syy < floor) return
        if (sxy / sqrt(sxx * syy) > 0.985) same++ else different++
    }

    val twins get() = same >= 5 && same > different * 9
}

fun db(rms: Float) = if (rms <= 1f) -90f else 20f * log10(rms / 32768f)
