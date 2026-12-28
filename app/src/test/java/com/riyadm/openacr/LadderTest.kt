package com.riyadm.openacr

import com.riyadm.openacr.dsp.Block
import com.riyadm.openacr.record.Ladder
import com.riyadm.openacr.record.Rung
import com.riyadm.openacr.record.Rung.APP_AND_MIC
import com.riyadm.openacr.record.Rung.APP_WIDE_AND_MIC
import com.riyadm.openacr.record.Rung.LINE_AND_MIC
import com.riyadm.openacr.record.Rung.LINE_MIX
import com.riyadm.openacr.record.Rung.LINE_SPLIT
import com.riyadm.openacr.record.Rung.LINE_STEREO
import com.riyadm.openacr.record.Rung.SHELL_MIC
import com.riyadm.openacr.record.Rung.VOICE_COMMUNICATION
import com.riyadm.openacr.record.Rung.VOICE_RECOGNITION
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LadderTest {
    private val zero = Block(0f, 0)
    private val voice = Block(2000f, 6000)
    private val hiss = Block(12f, 40)

    /** A phone where each method yields what [sound] says at a given second. */
    private class Sim(val l: Ladder, val sound: (Rung, Int) -> Pair<Block, Block>) {
        val path = arrayListOf(l.current)
        var t = 0
        val themMs = HashMap<Rung, Int>()
        fun run(seconds: Int, muted: Boolean = false, silenced: (Rung) -> Boolean = { false }): Sim {
            repeat(seconds * 10) {
                val (me, them) = sound(l.current, t / 10)
                if (them.peak > 2 && l.current.hearsThem) themMs.merge(l.current, 100, Int::plus)
                t++
                l.observe(me, them, 100, silenced(l.current), muted)?.let { path += it }
            }
            return this
        }
        val heard get() = themMs.values.sum() / 1000
    }

    private fun phone(vararg r: Rung = arrayOf(LINE_SPLIT, LINE_AND_MIC, LINE_STEREO, LINE_MIX, SHELL_MIC, VOICE_RECOGNITION)) = Ladder(r.toList(), true)
    private fun app() = Ladder(listOf(APP_AND_MIC, APP_WIDE_AND_MIC, SHELL_MIC, VOICE_RECOGNITION), false)

    @Test fun staysWhenBothSidesAreHeard() = assertEquals(listOf(LINE_SPLIT), Sim(phone()) { _, _ -> voice to voice }.run(600).path)

    @Test fun quietPeopleAreNotADeadLine() = assertEquals(listOf(LINE_SPLIT), Sim(phone()) { _, _ -> hiss to hiss }.run(600).path)

    @Test fun longRingingEndsWithBothSides() {
        // Nothing on the line until the call is answered after 45 seconds, whichever method listens.
        val s = Sim(phone()) { r, t -> (if (r == LINE_AND_MIC || t >= 45) voice else zero) to (if (t >= 45 && r.hearsThem) voice else zero) }.run(200)
        assertTrue("heard ${s.heard} s, ${s.path}", s.heard >= 150)
        assertTrue(s.l.current.hearsThem)
    }

    @Test fun phoneWhereOnlyStereoWorks() {
        // As reported for some Qualcomm phones: two streams give the own side only, mono gives nothing.
        val s = Sim(phone()) { r, _ -> when (r) { LINE_SPLIT -> voice to zero; LINE_STEREO -> voice to voice; LINE_AND_MIC -> voice to zero; LINE_MIX -> zero to zero; else -> voice to voice } }.run(120)
        assertEquals(LINE_STEREO, s.l.current)
        assertTrue("heard ${s.heard}", s.heard >= 95)
        assertEquals(true, Ladder.verdicts(s.l.scores, false)[LINE_STEREO])
    }

    @Test fun phoneThatNeedsAnotherSampleRate() {
        val l = phone()
        val s = Sim(l) { r, _ -> (if (r == LINE_AND_MIC) voice else zero) to (if (r == LINE_MIX && l.nativeRate == 48000) voice else zero) }.run(200)
        assertEquals(LINE_MIX, s.l.current)
        assertTrue("heard ${s.heard}", s.heard >= 120)
    }

    @Test fun phoneWithoutAnyLineKeepsTheMicrophone() {
        val s = Sim(phone()) { r, _ -> (if (r == LINE_AND_MIC || r == SHELL_MIC) voice else zero) to (if (r == SHELL_MIC) voice else zero) }.run(600)
        val waiting = s.l.scores[LINE_AND_MIC]!!.ms
        assertTrue("own voice for $waiting ms", waiting > 450_000)
    }

    @Test fun holdDoesNotCostTheMethod() {
        val s = Sim(phone()) { r, t -> if (t in 30..100 && r != LINE_AND_MIC && !(!r.hearsThem)) zero to zero else voice to voice }.run(200)
        assertEquals(setOf(LINE_SPLIT), s.path.toSet())
    }

    @Test fun lineThatDiesForOneSideIsNoticed() {
        // After a minute the sound moves to a headset, and from then on only the microphone method hears the other person.
        val s = Sim(phone()) { r, t -> voice to (if (r.hearsThem && (t < 60 || r == LINE_AND_MIC)) voice else zero) }.run(600)
        assertEquals(LINE_AND_MIC, s.l.current)
        assertTrue("heard ${s.heard}", s.heard >= 450)
    }

    @Test fun oldPhoneWithADeafLineRecordsTheMicrophone() {
        val s = Sim(Ladder(listOf(Rung.VOICE_CALL, VOICE_RECOGNITION, VOICE_COMMUNICATION), true)) { r, _ -> if (r == Rung.VOICE_CALL) zero to zero else voice to voice }.run(600)
        assertTrue("microphone for ${s.l.scores[VOICE_RECOGNITION]?.ms}", s.l.scores[VOICE_RECOGNITION]!!.ms > 560_000)
        assertEquals(false, Ladder.verdicts(s.l.scores, true)[Rung.VOICE_CALL])
        val o = Ladder.order(true, true, true, false, 28)
        assertEquals("known to be deaf, so it waits", VOICE_RECOGNITION, Ladder.learned(o, emptyMap(), mapOf("call" to 2))[0])
        assertTrue(Rung.VOICE_CALL in Ladder.learned(o, emptyMap(), mapOf("call" to 2)))
        assertFalse(Rung.VOICE_CALL in Ladder.learned(o, emptyMap(), mapOf("call" to 9)))
    }

    @Test fun deafLineWhoseMicrophoneMethodFailsStillRecordsYou() {
        val l = phone()
        val s = Sim(l) { r, _ -> (if (r == SHELL_MIC) voice else zero) to (if (r == SHELL_MIC) voice else zero) }
        repeat(6000) { if (l.current == LINE_AND_MIC) l.failed("refused") else s.run(1) }
        assertTrue("microphone for ${l.scores[SHELL_MIC]?.ms}", (l.scores[SHELL_MIC]?.ms ?: 0) > 5_000_000)
    }

    @Test fun lineRefusedBetweenCallsIsTriedDuringOne() {
        val o = Ladder.learned(Ladder.order(true, false, true, true, 35), emptyMap(), emptyMap())
        assertEquals(SHELL_MIC, o[0])
        val s = Sim(Ladder(o, true)) { r, _ -> voice to (if (r == LINE_SPLIT || !r.hearsThem) voice else zero) }.run(120)
        assertEquals(LINE_SPLIT, s.l.current)
    }

    @Test fun mutedPersonDoesNotTearHolesIntoYourVoice() {
        // The app plays nothing at all while the other person is muted for 14 minutes.
        val s = Sim(app()) { r, t -> (if (t % 10 < 8) voice else zero) to (if (r.hearsThem && t !in 60..900) voice else zero) }.run(1000)
        assertTrue("${s.path.size} changes", s.path.size <= 12)
        assertTrue("heard ${s.heard}", s.heard >= 130)
    }

    @Test fun oldPhoneComesBackToItsLineAfterAHold() {
        val s = Sim(Ladder(listOf(Rung.VOICE_CALL, VOICE_RECOGNITION), true)) { r, t -> if (r == Rung.VOICE_CALL) (if (t in 60..300) zero to zero else voice to voice) else voice to voice }.run(600)
        assertTrue("heard ${s.heard} of 360", s.heard >= 300)
    }

    @Test fun unlikelyMethodsGetOneChanceEach() {
        val l = Ladder(Ladder.order(true, false, true, true, 35), true)
        val s = Sim(l) { r, _ -> voice to (if (r.hearsThem) zero else voice) }.run(24)
        var opens = 0
        while (l.current.hearsThem && opens < 20) { l.failed("refused"); opens++ }
        assertEquals(4, opens); assertEquals(SHELL_MIC, l.current)
        s.run(300); assertEquals(SHELL_MIC, l.current)
    }

    @Test fun deadOwnSideMovesToTheMicrophone() {
        val s = Sim(phone()) { r, _ -> (if (r == LINE_SPLIT) zero else voice) to voice }.run(30)
        assertEquals(listOf(LINE_SPLIT, LINE_AND_MIC), s.path)
        assertEquals("muting oneself is not a fault", listOf(LINE_SPLIT), Sim(phone()) { _, _ -> zero to voice }.run(60, muted = true).path)
    }

    @Test fun appThatPlaysVoiceAsMedia() = assertEquals(APP_WIDE_AND_MIC, Sim(app()) { r, _ -> voice to (if (r == APP_WIDE_AND_MIC) voice else zero) }.run(60).l.current)

    @Test fun otherPersonMutedForLongInAnApp() {
        val s = Sim(app()) { r, t -> voice to (if (t >= 100 && r.hearsThem) voice else zero) }.run(300)
        assertTrue("heard ${s.heard}", s.heard >= 190)
    }

    @Test fun systemMutingMovesOnWithoutTheEngine() = assertEquals(VOICE_COMMUNICATION, Sim(Ladder(listOf(VOICE_RECOGNITION, VOICE_COMMUNICATION), true)) { r, _ -> if (r == VOICE_RECOGNITION) zero to zero else hiss to hiss }.run(5, silenced = { it == VOICE_RECOGNITION }).l.current)

    @Test fun mutedMicrophoneDoesNotCostTheOtherSide() = assertEquals(listOf(APP_AND_MIC), Sim(app()) { _, _ -> zero to voice }.run(120, silenced = { true }).path)

    @Test fun everyMethodFailingToOpenStillLeavesOne() {
        val l = phone()
        val seen = HashSet<Rung>()
        repeat(40) { val before = l.current; assertTrue("moves on", l.failed("no") != before); seen += l.current }
        assertEquals("every method got a chance", 6, seen.size)
    }

    @Test fun oldAndroidWithoutTheLineFallsBackToTheMicrophone() {
        val l = Ladder(listOf(Rung.VOICE_CALL, VOICE_RECOGNITION, VOICE_COMMUNICATION), true)
        assertEquals(VOICE_RECOGNITION, l.failed("no such source"))
        assertTrue("the other microphone gets its turn too", (1..3).map { l.failed("no") }.contains(VOICE_COMMUNICATION))
    }

    // Learning

    @Test fun microphoneNeverOvertakesALine() {
        val o = Ladder.order(true, true, true, true, 35)
        assertEquals(LINE_SPLIT, o[0]); assertTrue(APP_AND_MIC !in o)
        val l = Ladder.learned(o, mapOf("vr" to 20, "shell_mic" to 20, "line_mix" to 2), mapOf("line_split" to 9))
        assertEquals(LINE_MIX, l[0]); assertEquals(LINE_SPLIT, l[3]); assertEquals(SHELL_MIC, l[4])
        assertEquals(o, Ladder.learned(o, emptyMap(), emptyMap()))
        assertEquals(APP_AND_MIC, Ladder.order(false, true, true, true, 35)[0])
        assertTrue(Ladder.order(true, true, true, false, 35).none { it.shell }); assertEquals(Rung.VOICE_CALL, Ladder.order(true, false, false, false, 27)[0])
    }

    @Test fun onlyRealEvidenceIsRemembered() {
        fun s(them: Long = 0, deaf: Long = 0, broken: String? = null) = Ladder.Score().apply { ms = 60_000; themSpeech = them; heardThem = them > 0; deafMs = deaf; this.broken = broken; meSpeech = 9000 }
        assertEquals(mapOf(LINE_MIX to true, LINE_SPLIT to false), Ladder.verdicts(mapOf(LINE_SPLIT to s(deaf = 8000), LINE_MIX to s(5000)), false))
        assertEquals("ringing proves nothing", mapOf(LINE_MIX to true), Ladder.verdicts(mapOf(LINE_SPLIT to s(deaf = 8000), LINE_MIX to s(5000)), true))
        assertTrue("nobody heard, nobody blamed", Ladder.verdicts(mapOf(LINE_SPLIT to s(deaf = 60_000), SHELL_MIC to s(9000)), false).isEmpty())
        assertFalse("losing the engine is not the method's fault", LINE_SPLIT in Ladder.verdicts(mapOf(LINE_SPLIT to s(broken = Ladder.GONE)), false))
        assertEquals(mapOf(LINE_SPLIT to false), Ladder.verdicts(mapOf(LINE_SPLIT to s(broken = "refused")), false))
    }
}
