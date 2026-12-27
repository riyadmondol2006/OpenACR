package com.riyadm.openacr.record

import com.riyadm.openacr.dsp.Block
import com.riyadm.openacr.dsp.SpeechMeter

/**
 * Watches what a capture method delivers and moves on to the next one when it turns out to be deaf.
 * Real microphones and phone lines always carry some noise, so a long run of exact zeros means nothing is connected.
 */
class Ladder(private val candidates: List<Rung>, private val phone: Boolean) {
    class Score { var ms = 0L; var themSpeech = 0L; var meSpeech = 0L; var heardThem = false; var heardMe = false; var failed: String? = null }

    val scores = LinkedHashMap<Rung, Score>()
    private var index = 0
    val current get() = candidates[index]
    private var meMeter = SpeechMeter()
    private var themMeter = SpeechMeter()
    private var zeroMe = 0L
    private var zeroThem = 0L
    private var silentMs = 0L
    private var reopened = false
    var settled = candidates.size <= 1
        private set

    private fun score() = scores.getOrPut(current) { Score() }

    /** @return the method to use from now on when a change is needed; the same one means "open it again" */
    fun observe(me: Block, them: Block, ms: Int, silenced: Boolean, micMuted: Boolean): Rung? {
        val s = score()
        s.ms += ms
        if (meMeter.add(me, ms)) s.meSpeech += ms
        if (themMeter.add(them, ms)) s.themSpeech += ms
        if (me.allZero) zeroMe += ms else { zeroMe = 0; s.heardMe = true }
        if (them.allZero) zeroThem += ms else { zeroThem = 0; s.heardThem = true }
        silentMs = if (silenced) silentMs + ms else 0
        if (settled) return null
        val split = current.split
        return when {
            silentMs >= 1500 -> next("muted by the system")
            zeroMe >= 4000 && zeroThem >= 4000 && !s.heardThem && !s.heardMe -> next("no signal")
            split && phone && !s.heardThem && zeroThem >= 8000 -> next("other side silent")
            split && phone && !s.heardMe && zeroMe >= 6000 && !micMuted -> next("own side silent")
            split && !phone && !s.heardThem && zeroThem >= 12000 && !reopened -> { reopened = true; reset(); current }
            zeroMe >= 25000 && zeroThem >= 25000 && !micMuted -> next("signal lost")
            else -> null
        }
    }

    /** The current method could not be opened or stopped delivering. */
    fun failed(why: String): Rung? = next(why)

    private fun next(why: String): Rung? {
        score().failed = why
        reset()
        if (index < candidates.lastIndex) { index++; return current }
        if (settled) return null
        settled = true
        // Everything was tried once. Go back to whatever delivered the most.
        val best = candidates.indices.filter { scores[candidates[it]]?.let { s -> s.heardThem || s.heardMe } == true }
            .maxByOrNull { val s = scores.getValue(candidates[it]); s.themSpeech * 2 + s.meSpeech + (if (s.heardThem) 1 else 0) }
        if (best == null || best == index) return null
        index = best
        return current
    }

    private fun reset() { zeroMe = 0; zeroThem = 0; silentMs = 0; meMeter = SpeechMeter(); themMeter = SpeechMeter() }

    companion object {
        /** Methods in the order they are worth trying on this phone. */
        fun order(phone: Boolean, uplink: Boolean, downlink: Boolean, call: Boolean, app: Boolean, daemon: Boolean, sdk: Int): List<Rung> = buildList {
            if (daemon) {
                if (phone) {
                    if (uplink && downlink) add(Rung.LINE_SPLIT)
                    if (downlink) add(Rung.LINE_AND_MIC)
                    if (call) add(Rung.LINE_MIX)
                } else if (app) { add(Rung.APP_AND_MIC); add(Rung.APP_AND_RAW_MIC) }
                add(Rung.SHELL_MIC)
            }
            if (phone && sdk < 29) { add(Rung.VOICE_CALL); add(Rung.VOICE_COMMUNICATION) }
            add(Rung.VOICE_RECOGNITION)
            if (Rung.VOICE_COMMUNICATION !in this) add(Rung.VOICE_COMMUNICATION)
            add(Rung.MIC)
            add(Rung.UNPROCESSED)
        }

        /** Puts methods that proved themselves first and those that failed last. */
        fun learned(order: List<Rung>, good: Map<String, Int>, bad: Map<String, Int>): List<Rung> =
            order.sortedByDescending { r -> val g = good[r.id] ?: 0; val b = bad[r.id] ?: 0; if (g == 0 && b == 0) 0.5 else (g + 1.0) / (g + 2.0 * b + 2.0) }
    }
}
