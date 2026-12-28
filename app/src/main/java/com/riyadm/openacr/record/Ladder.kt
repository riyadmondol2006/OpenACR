package com.riyadm.openacr.record

import com.riyadm.openacr.dsp.Block
import com.riyadm.openacr.dsp.SpeechMeter

/**
 * Watches what a capture method delivers and moves on when it turns out to be deaf.
 *
 * Exact zeros mean that nothing is connected, but also that a call is still ringing or on hold. So no verdict is final:
 * after one round the ladder rests on the method that has the microphone *and* listens for the other side, and looks at
 * the others again from time to time until the other person was heard.
 */
class Ladder(private val candidates: List<Rung>, private val phone: Boolean) {
    class Score { var ms = 0L; var themSpeech = 0L; var meSpeech = 0L; var heardThem = false; var heardMe = false; var broken: String? = null; var deafMs = 0L }

    val scores = LinkedHashMap<Rung, Score>()
    private val hearing = candidates.filter { it.hearsThem }
    private val broken = HashMap<Rung, Int>()
    /** Methods that wait behind the microphone, because they are not expected to work. */
    private val late = candidates.dropWhile { it.hearsThem }.filter { it.hearsThem }.toSet()
    /** Where to wait when nobody was heard anywhere: the microphone works there, and the other side may still come. */
    private val home = listOf(Rung.LINE_AND_MIC, Rung.APP_AND_MIC).firstOrNull { it in candidates } ?: candidates.firstOrNull { !it.hearsThem } ?: candidates.first()

    var current: Rung = candidates.first()
        private set
    /** Sample rate to ask the phone for; 0 means the one of the recording. Changes with every round. */
    val nativeRate get() = RATES[round % RATES.size]
    private var round = 0
    private var resting = false
    private val tried = LinkedHashSet<Rung>()
    private var restMs = 20_000L

    private var meMeter = SpeechMeter()
    private var themMeter = SpeechMeter()
    private var here = 0L
    private var zeroMe = 0L
    private var zeroThem = 0L
    private var silentMs = 0L
    private var heardThemHere = false
    private var heardMeHere = false
    private var sinceReopen = 0L
    private var reopened = false
    private var loudAgo = 0L

    private fun score(r: Rung = current) = scores.getOrPut(r) { Score() }
    private fun usable(r: Rung) = (broken[r] ?: 0) < (if (r in late && (scores[r]?.ms ?: 0) == 0L) 1 else 2)
    private val known get() = scores.any { it.value.heardThem && it.key.hearsThem }
    /** Changing the method can cost a syllable, so it waits for a pause in the user's own speech. Not for long while the other person was never heard. */
    private fun due(passed: Long, limit: Long) = passed >= limit && (loudAgo >= 400 || passed >= limit + if (known) 30_000 else 3_000)

    /** @return the method to use from now on when a change is needed; the same one means "open it again" */
    fun observe(me: Block, them: Block, ms: Int, silenced: Boolean, micMuted: Boolean): Rung? {
        val s = score()
        s.ms += ms
        here += ms
        sinceReopen += ms
        loudAgo = if (me.peak >= 1000) 0 else loudAgo + ms
        if (meMeter.add(me, ms)) s.meSpeech += ms
        if (themMeter.add(them, ms)) s.themSpeech += ms
        // Some drivers leave a bit or two of noise on a line that is not connected.
        if (me.peak <= NOTHING) zeroMe += ms else { zeroMe = 0; s.heardMe = true; heardMeHere = true }
        if (them.peak <= NOTHING) { zeroThem += ms; s.deafMs += ms } else { zeroThem = 0; s.heardThem = true; heardThemHere = true; reopened = false }
        silentMs = if (silenced) silentMs + ms else 0
        val both = zeroMe >= 4000 && zeroThem >= 4000

        if (!current.hearsThem) {
            // Microphone only. Good enough when it hears anything, but worth another look at better ways now and then.
            if (silentMs >= 1500 || both && !micMuted) return next()
            return if (hearing.any(::usable) && due(here, restMs)) probeAgain() else null
        }
        if (heardThemHere) {
            if (current != Rung.LINE_AND_MIC && !heardMeHere && zeroMe >= 6000 && !micMuted && Rung.LINE_AND_MIC in candidates && usable(Rung.LINE_AND_MIC) && Rung.LINE_AND_MIC !in tried) return go(Rung.LINE_AND_MIC)
            // Heard before, silent for long: on hold, muted, or a line that died when the sound moved to a headset.
            // Opening the same method again costs nothing. If that does not help, the others are worth a look.
            if (zeroThem < 25_000 || !due(sinceReopen, 60_000)) return null
            sinceReopen = 0
            if (!reopened) { reopened = true; return current }
            reopened = false
            if (home.hearsThem) restMs = maxOf(restMs, 90_000)
            return probeAgain()
        }
        if (resting) return if (due(here, restMs)) probeAgain() else null
        // During a second look nothing is expected at once, so four seconds of nothing are enough.
        // The network often needs a few seconds before anything is on the line.
        return if (zeroThem >= (if (round > 0) 4000 else if (phone) 8000 else 12_000)) next() else null
    }

    /** The current method could not be opened, or stopped delivering. */
    fun failed(why: String): Rung {
        val r = current
        score().broken = why
        broken[r] = (broken[r] ?: 0) + 1
        val to = next() ?: r
        if (to != r) return to
        // Whatever happens, another method gets its turn before the broken one does again.
        val others = candidates.filter { it != r }
        return go(others.filter(::usable).minByOrNull { scores[it]?.broken != null } ?: others.minByOrNull { broken[it] ?: 0 } ?: r)
    }

    private fun next(): Rung? {
        tried += current
        val left = (if (tried.any { it.hearsThem } || hearing.isNotEmpty()) hearing else emptyList()).firstOrNull { it !in tried && usable(it) }
        if (left != null) return go(left)
        if (current.hearsThem || resting) return rest()
        // Microphone-only methods, one after the other, round and round.
        val mics = candidates.filter { !it.hearsThem && usable(it) }.ifEmpty { broken.clear(); candidates.filter { !it.hearsThem } }.ifEmpty { candidates }
        return go(mics.firstOrNull { it !in tried } ?: run { tried.clear(); mics.first() })
    }

    private fun rest(): Rung? {
        val best = scores.entries.filter { it.value.heardThem && usable(it.key) && it.key.hearsThem }.maxByOrNull { it.value.themSpeech * 2 + it.value.meSpeech + 1 }?.key
        val to = best ?: home.takeIf(::usable) ?: candidates.firstOrNull { !it.hearsThem && usable(it) } ?: hearing.firstOrNull(::usable) ?: run { broken.clear(); candidates.first() }
        val same = to == current && !resting
        resting = to.hearsThem
        clear()
        tried.clear()
        if (same) return null
        current = to
        return to
    }

    private fun probeAgain(): Rung? {
        round++
        // Where waiting costs one of the voices, a line that worked before is looked at more often. Otherwise it is left in peace.
        restMs = (restMs * 2).coerceAtMost(if (home.hearsThem) (if (known) 600_000 else 120_000) else if (known) 45_000 else 300_000)
        resting = false
        tried.clear()
        // Where it is now has had its chance.
        if (current.hearsThem) tried += current
        return go(hearing.firstOrNull { it !in tried && usable(it) } ?: home)
    }

    private fun go(r: Rung): Rung { tried += r; current = r; resting = false; clear(); return r }

    private fun clear() { here = 0; zeroMe = 0; zeroThem = 0; silentMs = 0; heardThemHere = false; heardMeHere = false; meMeter = SpeechMeter(); themMeter = SpeechMeter() }

    companion object {
        private const val NOTHING = 2
        private val RATES = intArrayOf(0, 48000, 8000)

        /** Methods in the order they are worth trying on this phone. */
        fun order(phone: Boolean, line: Boolean, app: Boolean, daemon: Boolean, sdk: Int): List<Rung> = buildList {
            if (daemon) {
                val hearing = if (phone) listOf(Rung.LINE_SPLIT, Rung.LINE_AND_MIC, Rung.LINE_STEREO, Rung.LINE_MIX) else listOf(Rung.APP_AND_MIC, Rung.APP_WIDE_AND_MIC)
                // A test between calls that failed is no proof: some phones only open the line during one.
                if (if (phone) line else app) { addAll(hearing); add(Rung.SHELL_MIC) } else { add(Rung.SHELL_MIC); addAll(hearing) }
            }
            if (phone && sdk < 29) add(Rung.VOICE_CALL)
            add(Rung.VOICE_RECOGNITION)
            add(Rung.VOICE_COMMUNICATION)
            add(Rung.MIC)
            add(Rung.UNPROCESSED)
        }

        /** Puts methods that proved themselves first. One that only has the microphone never overtakes one that hears both sides. */
        fun learned(order: List<Rung>, good: Map<String, Int>, bad: Map<String, Int>): List<Rung> {
            val mic = order.indexOfFirst { !it.hearsThem }
            // Doubtful methods wait behind the microphone, and are looked at once it runs. Hopeless ones are left out.
            fun late(r: Rung) = (good[r.id] ?: 0) == 0 && (mic in 0 until order.indexOf(r) || !r.shell && (bad[r.id] ?: 0) >= 2)
            fun hopeless(r: Rung) = (bad[r.id] ?: 0) >= 5
            fun rank(r: Rung): Double { val g = good[r.id] ?: 0; val b = bad[r.id] ?: 0; return if (g == 0 && b == 0) 0.5 else (g + 1.0) / (g + 2.0 * b + 2.0) }
            return order.filter { it.hearsThem && !late(it) }.sortedByDescending(::rank) + order.filter { !it.hearsThem }.sortedByDescending { if (it.shell) 2.0 else rank(it) } + order.filter { it.hearsThem && late(it) && !hopeless(it) }
        }

        /** What a finished call says about the methods it used: true for good, false for bad, nothing when it proves nothing. */
        fun verdicts(scores: Map<Rung, Score>, mayHaveRung: Boolean): Map<Rung, Boolean> {
            val winner = scores.entries.filter { it.key.hearsThem && it.value.themSpeech >= 800 }.maxByOrNull { it.value.themSpeech }?.key
            return buildMap {
                for ((r, s) in scores) when {
                    s.broken == GONE -> {}
                    s.broken != null && s.themSpeech < 800 -> put(r, false)
                    r == winner -> put(r, true)
                    // Silence counts against a method only if another one heard the person, and the call was not just ringing.
                    winner != null && r.hearsThem && !s.heardThem && s.deafMs >= 4000 && !mayHaveRung -> put(r, false)
                    // The app's own line carries both voices. Not even hearing the one that the microphone hears is proof enough.
                    r.hearsThem && !r.shell && !s.heardThem && s.deafMs >= 8000 && scores.any { !it.key.hearsThem && it.value.meSpeech >= 1500 } -> put(r, false)
                    !r.hearsThem && scores.keys.none { it.hearsThem } && s.meSpeech >= 1500 -> put(r, true)
                }
            }
        }

        /** The engine went away. That says nothing about the method. */
        const val GONE = "engine gone"
    }
}
