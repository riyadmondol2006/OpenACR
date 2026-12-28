package com.riyadm.openacr

import com.riyadm.openacr.dsp.Chooser
import com.riyadm.openacr.dsp.measure
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

/** Calls as they sound on different phones. Each lane says how loud it is at a given tenth of a second. */
class ChooserTest {
    private val rate = 16000
    private val n = rate / 10
    private fun talk(t: Int, a: Int, b: Int) = t in a until b && t % 10 < 7

    /** What a lane carries: nothing at all, noise of a level, or a voice with a pitch. */
    private class Snd(val level: Int, val hz: Int = 0)
    private val off = Snd(0)
    private val noise = Snd(12)
    private fun me(l: Int = 5000) = Snd(l, 210)
    private fun them(l: Int = 4000) = Snd(l, 330)

    private class Out(val me: List<Int>, val them: List<Int>, val c: Chooser, val meHz: Map<Int, Double>, val themHz: Map<Int, Double>)

    private fun power(pcm: ShortArray, ch: Int, hz: Int): Double { var a = 0.0; var b = 0.0; for (i in 0 until n) { val v = pcm[i * 2 + ch] / 32768.0; a += v * sin(2 * PI * hz * i / rate); b += v * kotlin.math.cos(2 * PI * hz * i / rate) }; return kotlin.math.sqrt(a * a + b * b) / n * 2 * 32768 }

    private fun run(tenths: Int, set: Chooser.(Int) -> Unit = {}, lanes: (Int) -> List<Snd>): Out {
        val c = Chooser(rate); val rnd = Random(3); val m = ArrayList<Int>(); val o = ArrayList<Int>()
        val mh = HashMap<Int, Double>(); val th = HashMap<Int, Double>()
        for (t in 0 until tenths) {
            c.set(t)
            val l = lanes(t)
            val pcm = ShortArray(n * 4) { i -> val s = l[i % 4]; (if (s.level == 0) 0 else if (s.hz == 0) rnd.nextInt(-s.level, s.level + 1) else (s.level * sin(2 * PI * s.hz * (i / 4) / rate)).toInt()).toShort() }
            val out = c.pick(pcm)
            m += measure(out, n, 0, 2).peak; o += measure(out, n, 1, 2).peak
            for (hz in listOf(210, 330)) { mh.merge(hz, power(out, 0, hz), Double::plus); th.merge(hz, power(out, 1, hz), Double::plus) }
        }
        return Out(m, o, c, mh, th)
    }

    /** Every moment in which someone talked must be in the recording. */
    private fun complete(o: Out, tenths: IntRange, side: List<Int>, said: (Int) -> Boolean) = assertEquals("lost moments", emptyList<Int>(), tenths.filter { said(it) && side[it] < 1000 })

    @Test fun phoneCallOverWifiAsOnTheGalaxyS24() {
        // The log of a real one: an open line without a single sound, the voice in app sound after two seconds.
        val o = run(140) { t -> listOf(off, off, if (t < 20) off else if (talk(t, 20, 95)) them() else noise, if (talk(t, 100, 140)) me() else noise) }
        complete(o, 0..139, o.them) { talk(it, 20, 95) }; complete(o, 0..139, o.me) { talk(it, 100, 140) }
        assertTrue(o.c.themAppMs > 4000); assertEquals(0L, o.c.themLineMs); assertTrue(o.c.split)
    }

    @Test fun ordinaryCallOverTheLine() {
        // The microphone hears the other person too, faintly. That must not end up on your side.
        val o = run(300) { t -> val y = talk(t, 20, 140); val h = talk(t, 150, 300); listOf(if (y) me() else noise, if (h) them() else noise, off, if (y) me(9000) else if (h) them(1200) else noise) }
        complete(o, 20..299, o.me) { talk(it, 20, 140) }; complete(o, 0..299, o.them) { talk(it, 150, 300) }
        assertTrue("their voice on your side", o.meHz[330]!! < o.meHz[210]!! / 50)
        assertTrue(o.c.themLineMs > 5000)
    }

    @Test fun changesFromWifiToTheMobileNetworkWhileTalking() {
        val o = run(400) { t -> val h = talk(t, 0, 400); val y = !h; if (t < 200) listOf(off, off, if (h) them() else noise, if (y) me() else noise) else listOf(if (y) me() else noise, if (h) them() else noise, off, if (y) me() else noise) }
        complete(o, 0..399, o.them) { talk(it, 0, 400) }; complete(o, 0..399, o.me) { !talk(it, 0, 400) }
    }

    @Test fun lineThatOnlyHasTheOtherPerson() {
        val o = run(300) { t -> val y = talk(t, 0, 150); listOf(off, if (talk(t, 150, 300)) them() else noise, off, if (y) me() else noise) }
        complete(o, 0..299, o.me) { talk(it, 0, 150) }; complete(o, 0..299, o.them) { talk(it, 150, 300) }
    }

    @Test fun lineWithNoiseInsteadOfYourVoiceIsFoundOut() {
        val o = run(300) { t -> listOf(noise, if (talk(t, 200, 300)) them() else noise, off, if (talk(t, 0, 200)) me() else noise) }
        // It takes a moment to be sure, but not more than a few words.
        complete(o, 35..299, o.me) { talk(it, 0, 200) }
    }

    @Test fun sameVoiceInTwoPlacesIsKeptOnce() {
        val o = run(200) { t -> val h = talk(t, 10, 200); listOf(noise, if (h) them() else noise, if (h) them(3000) else noise, noise) }
        assertTrue("both at once", o.them.drop(60).count { it > 4300 } < 20); complete(o, 10..199, o.them) { talk(it, 10, 200) }
        val net = run(200, { overNet = true }) { t -> val h = talk(t, 10, 200); listOf(noise, if (h) them(300) else noise, if (h) them(3000) else noise, noise) }
        complete(net, 10..199, net.them) { talk(it, 10, 200) }; assertTrue(net.c.themAppMs > net.c.themLineMs)
    }

    @Test fun lineOpenedAsOneChannelWithoutYouTakesTheMicrophone() {
        // Reported for several phones: the mixed line only has the other person. They talk first.
        val o = run(400, { mixedLine = true }) { t -> val h = if (t in 0 until 60 || t in 200 until 300) them() else noise; val y = talk(t, 80, 190) || talk(t, 320, 400); listOf(h, h, off, if (y) me() else if (h.hz > 0) them(900) else noise) }
        complete(o, 0..399, o.me) { talk(it, 80, 190) || talk(it, 320, 400) }; complete(o, 0..399, o.them) { it in 0 until 60 || it in 200 until 300 }
    }

    @Test fun yourSideOfTheLineDiesDuringTheCall() {
        for (left in listOf(off, noise)) {
            val o = run(600) { t -> val y = talk(t, 0, 200) || talk(t, 300, 600); listOf(if (t < 250 && y) me() else if (t < 250) noise else left, if (t in 210..280) them() else noise, off, if (y) me() else noise) }
            assertTrue("lost ${(300 until 600).count { talk(it, 300, 600) && o.me[it] < 1000 }}", (300 until 600).count { talk(it, 300, 600) && o.me[it] < 1000 } <= 11)
        }
    }

    @Test fun twoDifferentVoicesAreNeverTakenForOne() {
        // The line returns your own voice, app sound has the other person, and both talk at the same time.
        val o = run(400) { t -> listOf(off, if (t % 7 < 4) me(3000) else noise, if (t % 10 < 6) them() else noise, if (t % 7 < 4) me() else noise) }
        assertEquals("their voice", emptyList<Int>(), (10 until 400).filter { it % 10 < 6 && o.them[it] < 3500 })
    }

    @Test fun oldSoundOfTheLineDoesNotCoverTheMicrophone() {
        // The line is opened in another way every three seconds, and a last bit of the old one still arrives.
        val o = run(200, { if (it % 30 == 0) lineChanged() }) { t -> listOf(if (t % 30 == 1) noise else off, off, off, if (t % 10 < 7) me() else noise) }
        complete(o, 0..199, o.me) { it % 10 < 7 }
    }

    @Test fun pausesCutToSilenceDoNotLeaveTheLine() {
        // Noise suppression on the line gives exact zeros between words, while the microphone hears the room.
        val o = run(600) { t -> val y = talk(t, 0, 300); listOf(if (y) me() else off, if (talk(t, 300, 600)) them() else off, off, if (y) me() else if (talk(t, 300, 600)) them(2000) else noise) }
        assertTrue("their voice on your side", o.meHz[330]!! < o.meHz[210]!! / 20)
        complete(o, 0..599, o.me) { talk(it, 0, 300) }
    }

    @Test fun aLineOpenedInOneChannelIsNotCalledTwoSides() {
        val o = run(50, { mixedLine = true }) { t -> val b = if (t % 2 == 0) me() else them(); listOf(b, b, off, off) }
        assertFalse(o.c.split)
        val dead = run(50, { mixedLine = true }) { listOf(off, off, them(), me()) }
        assertTrue(dead.c.split); assertTrue(dead.them.min() > 3000)
    }

    @Test fun twoInputsWithTheSameSoundAreNoticedAndYourVoiceStays() {
        // Both have only the other person. You talk while they do, and that must not be lost.
        val o = run(400) { t -> val h = talk(t, 0, 400); listOf(if (h) them() else noise, if (h) them() else noise, off, if (t > 60 && t % 25 < 15) me() else noise) }
        assertTrue(o.c.twins); complete(o, 80..399, o.me) { it % 25 < 15 }
        // An echo of the other person on your side is quieter, and no twin.
        val echo = run(400) { t -> val h = t % 40 < 25; listOf(if (h) them(700) else if (t % 40 in 28..37) me() else noise, if (h) them() else noise, off, noise) }
        assertFalse(echo.c.twins)
    }

    @Test fun deadSideOfTheLineWhileBothTalk() {
        // Your side worked for twenty seconds and is gone. From then on you talk over the other person all the time.
        val o = run(500) { t -> val y = if (t < 200) t % 20 < 12 else t % 10 < 7; val h = if (t < 200) t % 20 > 15 else true; listOf(if (t < 200) (if (y) me() else noise) else off, if (h) them() else noise, off, if (y) me() else if (h) them(900) else noise) }
        assertTrue("lost ${(204 until 500).count { it % 10 < 7 && o.me[it] < 1000 }}", (204 until 500).count { it % 10 < 7 && o.me[it] < 1000 } <= 3)
    }

    @Test fun microphoneAloneFillsBothChannels() { val o = run(30, { micOnly = true }) { listOf(off, off, off, me()) }; assertEquals(o.me, o.them); assertFalse(o.c.split) }
}
