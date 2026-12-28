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

    @Test fun holdCostsNothing() {
        // Looking around on hold interrupts nothing with the engine, so it may. What counts is that the voice is there again at once.
        val s = Sim(phone()) { r, t -> if (t in 30..100) zero to zero else voice to (if (r.hearsThem) voice else zero) }.run(200)
        assertTrue("heard ${s.heard} of 129", s.heard >= 127)
        val app = Sim(app()) { _, t -> if (t in 30..70) voice to zero else voice to voice }.run(200)
        assertEquals("a calling app is left alone", listOf(APP_AND_MIC), app.path.distinct())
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
        assertEquals("app sound hears calls over Wi-Fi, so it comes first", listOf(APP_AND_MIC, APP_WIDE_AND_MIC, SHELL_MIC), o.take(3))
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
        val s = Sim(l) { r, _ -> voice to (if (r.hearsThem) zero else voice) }
        val opens = HashMap<Rung, Int>()
        while (l.current.hearsThem && opens.values.sum() < 40) { opens.merge(l.current, 1, Int::plus); l.failed("refused") }
        assertEquals(SHELL_MIC, l.current)
        assertTrue("$opens", opens.filterKeys { it.line }.values.all { it == 1 })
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
        assertEquals(LINE_SPLIT, o[0]); assertTrue("a phone call can run over Wi-Fi", APP_AND_MIC in o)
        val l = Ladder.learned(o, mapOf("vr" to 20, "shell_mic" to 20, "line_mix" to 2), mapOf("line_split" to 9))
        assertEquals(LINE_MIX, l[0]); assertTrue(l.indexOf(LINE_SPLIT) < l.indexOf(SHELL_MIC)); assertEquals(l.count { it.hearsThem }, l.indexOf(SHELL_MIC))
        assertEquals(o, Ladder.learned(o, emptyMap(), emptyMap()))
        assertEquals(APP_AND_MIC, Ladder.order(false, true, true, true, 35)[0]); assertTrue(Ladder.order(false, true, true, true, 35).none { it.line })
        assertTrue(Ladder.order(true, true, true, false, 35).none { it.shell }); assertEquals(Rung.VOICE_CALL, Ladder.order(true, false, false, false, 27)[0])
    }

    @Test fun diallingDoesNotCostTheBestMethod() {
        // As on the Pixel 6: nothing on the line for seven seconds, whichever way it is opened. Afterwards every way works.
        val l = Ladder(Ladder.order(true, true, true, true, 37), true)
        val s = Sim(l) { r, t -> hiss to (if (t >= 7 && r.hearsThem) voice else zero) }.run(60)
        assertEquals(LINE_SPLIT, l.current); assertTrue("heard ${s.heard}", s.heard >= 52)
        // On a phone where only the stereo way works, the second look costs little, and is remembered.
        val p = Ladder(Ladder.order(true, true, true, true, 37), true)
        val q = Sim(p) { r, t -> hiss to (if (t >= 7 && r == LINE_STEREO) voice else zero) }.run(60)
        assertEquals(LINE_STEREO, p.current); assertTrue("heard ${q.heard}, ${q.path}", q.heard >= 37)
        assertEquals(mapOf(LINE_STEREO to true, LINE_SPLIT to false), Ladder.verdicts(p.scores, true).filterKeys { it == LINE_STEREO || it == LINE_SPLIT })
        assertEquals(LINE_STEREO, Ladder.learned(Ladder.order(true, true, true, true, 37), mapOf("line_stereo" to 1), mapOf("line_split" to 1))[0])
    }

    @Test fun aSilentLineNeverCostsTheMicrophoneTwice() {
        // The line opens but has nothing, for ten minutes of talking. The microphone may be closed once, for a moment, and never again.
        val l = Ladder(Ladder.order(true, true, true, true, 35), true)
        var closed = 0; var t = 0
        repeat(6000) { if (!l.current.smooth) closed++; l.observe(if (t++ % 20 < 14) voice else hiss, zero, 100, false, false, true) }
        assertTrue("closed for $closed tenths", closed in 1..40)
        assertEquals(false, Ladder.verdicts(l.scores, true)[Rung.LINE_ALONE])
        assertFalse(Rung.LINE_ALONE in Ladder.learned(Ladder.order(true, true, true, true, 35), emptyMap(), mapOf("line_alone" to 2)))
    }

    @Test fun provenMethodIsGivenTimeToDial() {
        val o = Ladder.order(true, true, true, true, 37)
        val s = Sim(Ladder(o, true, trusted = setOf(LINE_SPLIT))) { r, t -> hiss to (if (t >= 12 && r.hearsThem) voice else zero) }.run(60)
        assertEquals("never left", listOf(LINE_SPLIT), s.path); assertEquals(48, s.heard)
        // After an update of the phone it no longer works. That is found out too.
        assertEquals(LINE_AND_MIC, Sim(Ladder(o, true, trusted = setOf(LINE_SPLIT))) { r, _ -> hiss to (if (r == LINE_AND_MIC) voice else zero) }.run(40).l.current)
    }

    @Test fun secondLookWaitsForAPause() {
        // The person speaks for four seconds at a time. While a word is spoken nothing is tried out.
        val l = Ladder(Ladder.order(true, true, true, true, 37), true)
        repeat(700) { t -> val talks = t >= 70 && t % 50 < 40; val before = l.current; val to = l.observe(hiss, if (t < 70) zero else if (talks) voice else hiss, 100, false, false); if (to != null && t > 70) assertFalse("$before to $to in the middle of a word", talks) }
        assertEquals(LINE_SPLIT, l.current)
    }

    @Test fun twoInputsWithOneSoundAreGivenUp() {
        val l = Ladder(Ladder.order(true, true, true, true, 35), true)
        repeat(50) { l.observe(voice, voice, 100, false, false, false, l.current == LINE_SPLIT && it > 20) }
        assertEquals(LINE_AND_MIC, l.current); assertEquals(false, Ladder.verdicts(l.scores, true)[LINE_SPLIT] ?: false)
    }

    @Test fun ringingToneBesideASilentLineProvesNothing() {
        // The phone plays the ringing tone itself for 15 seconds. Only the line opened in stereo has the call afterwards.
        val l = Ladder(Ladder.order(true, true, true, true, 35), true)
        var heard = 0; var t = 0; val used = HashSet<Rung>()
        repeat(600) {
            val line = l.current == LINE_STEREO && t >= 150
            if (line) heard++; used += l.current
            l.observe(voice, if (line || t < 150 && l.current.smooth) voice else zero, 100, false, false, !line)
            t++
        }
        assertEquals(LINE_STEREO, l.current); assertTrue("heard ${heard / 10} of 45", heard >= 330)
        assertEquals(true, Ladder.verdicts(l.scores, true)[LINE_STEREO]); assertTrue(Ladder.verdicts(l.scores, true)[LINE_SPLIT] != true)
    }

    @Test fun callOverWifiKeepsMicrophoneAndAppSoundOpen() {
        // Rings for a minute and a half without a sound anywhere. Whoever answers must be heard from the first word.
        val l = Ladder(Ladder.order(true, true, true, true, 35), true).apply { overNet = true }
        repeat(900) { l.observe(hiss, zero, 100, false, false, true); assertTrue("${l.current}", l.current.smooth) }
        val refused = Ladder(Ladder.order(true, true, true, true, 35), true)
        repeat(900) { refused.observe(hiss, zero, 100, false, false, true); while (refused.current.line) refused.failed("refused"); assertTrue("${refused.current}", refused.current.smooth) }
    }

    @Test fun lateFirstWordInAnAppStaysWithTheBetterSound() = assertEquals(listOf(APP_AND_MIC), Sim(app()) { _, t -> voice to (if (t >= 9) voice else zero) }.run(60).path)

    @Test fun phoneThatShowsEveryChangeIsLeftInPeace() {
        val s = Sim(Ladder(Ladder.order(true, true, false, true, 30), true, slow = true)) { _, t -> hiss to (if (t >= 40) voice else zero) }.run(120)
        assertTrue("${s.path.size - 1} changes", s.path.size <= 5)
    }

    @Test fun shortCallsFindTheirMethodInSeconds() {
        // Whichever way of opening the line works, a call of 25 seconds has most of it, and your own voice all the way.
        for (works in listOf(LINE_SPLIT, LINE_STEREO, LINE_AND_MIC, LINE_MIX)) {
            val s = Sim(Ladder(Ladder.order(true, true, true, true, 35), true)) { r, _ -> voice to (if (r == works) voice else zero) }.run(18)
            assertEquals(works, s.l.current); assertTrue("$works after ${18 - s.heard} s", s.heard >= 7)
        }
        val net = Ladder(Ladder.order(true, true, true, true, 35), true).apply { overNet = true }
        assertEquals("over the internet app sound goes before other ways to open the line", APP_WIDE_AND_MIC, Sim(net) { r, _ -> voice to (if (r == APP_WIDE_AND_MIC) voice else zero) }.run(12).l.current)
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
