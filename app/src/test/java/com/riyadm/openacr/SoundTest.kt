package com.riyadm.openacr

import com.riyadm.openacr.dsp.Peaks
import com.riyadm.openacr.dsp.Resampler
import com.riyadm.openacr.dsp.SpeechMeter
import com.riyadm.openacr.dsp.TimelineMixer
import com.riyadm.openacr.dsp.TwinDetector
import com.riyadm.openacr.dsp.VoiceLeveler
import com.riyadm.openacr.dsp.measure
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.random.Random

private fun tone(hz: Double, rate: Int, n: Int, amp: Double = 8000.0, from: Int = 0) = ShortArray(n) { (amp * sin(2 * PI * hz * (it + from) / rate)).toInt().toShort() }
private fun ShortArray.rms(from: Int = 0, to: Int = size) = measure(copyOfRange(from, to), to - from, 0, 1).rms

class SoundTest {
    @Test fun resamplerKeepsLengthLoudnessAndPitch() {
        for ((a, b) in listOf(48000 to 16000, 16000 to 48000, 44100 to 16000, 8000 to 16000, 48000 to 44100)) {
            val rs = Resampler(a, b)
            val src = tone(440.0, a, a * 2)
            val out = ArrayList<Short>()
            for (i in src.indices step 777) out += rs.process(src.copyOfRange(i, minOf(i + 777, src.size))).toList()
            val o = out.toShortArray()
            assertTrue("$a>$b length ${o.size}", abs(o.size - b * 2) < 60)
            assertEquals("$a>$b level", src.rms(), o.rms(b / 4, b), 120f)
            var cross = 0
            for (i in b / 4 until b / 4 + b) if (o[i - 1] < 0 && o[i] >= 0) cross++
            assertTrue("$a>$b pitch $cross", abs(cross - 440) <= 1)
        }
    }

    @Test fun resamplerRemovesWhatTheLowerRateCannotHold() {
        val o = Resampler(48000, 16000).process(tone(11000.0, 48000, 48000))
        assertTrue("alias ${o.rms(2000)}", o.rms(2000) < 80)
    }

    private fun drain(m: TimelineMixer, untilMs: Int): ShortArray { val r = ArrayList<Short>(); while (true) r += (m.read(untilMs * 1_000_000L, 1600) ?: break).toList(); return r.toShortArray() }

    @Test fun mixerAlignsBothSidesAndFillsGaps() {
        val m = TimelineMixer(16000, 2, 0, 160)
        // The first source delivers all the time, the second starts late and drops out for half a second.
        for (t in 50..2000 step 50) {
            m.write(0, ShortArray(800) { 100 }, 800, t * 1_000_000L)
            if (t > 500 && t !in 1001..1500) m.write(1, ShortArray(800) { 200 }, 800, t * 1_000_000L)
        }
        val o = drain(m, 2160)
        assertEquals(32000 * 2, o.size)
        fun at(ms: Int, side: Int) = o[ms * 16 * 2 + side].toInt()
        assertEquals(100, at(10, 0)); assertEquals(0, at(300, 1)); assertEquals(200, at(700, 1)); assertEquals(0, at(1250, 1)); assertEquals(200, at(1800, 1)); assertEquals(100, at(1990, 0))
    }

    /** Counts upwards, so every sample that got lost or came twice is noticed. */
    private fun ramp(from: Int, n: Int) = ShortArray(n) { ((from + it) / 8 % 30000 + 1).toShort() }

    /** Feeds one source, whose chunk [i] is handed over at the given time, while the other side reads all along. */
    private fun play(chunks: Int, size: Int, at: (Int) -> Int): ShortArray {
        val m = TimelineMixer(16000, 1, 0)
        val out = ArrayList<Short>()
        var i = 0
        for (t in 0..chunks * size / 16 + 3000 step 10) {
            while (i < chunks && at(i) <= t) { m.write(0, ramp(i * size, size), size, t * 1_000_000L); i++ }
            if (t % 100 == 0) m.due(t * 1_000_000L, 3200).forEach { b -> out += b.toList() }
        }
        return out.toShortArray()
    }

    private fun missing(o: ShortArray, total: Int): Int { val seen = o.toHashSet(); return (0 until total step 8).count { (it / 8 % 30000 + 1).toShort() !in seen } * 8 }

    @Test fun nothingIsLostWhenThePhoneIsBusy() {
        for (stall in listOf(150, 300, 450, 700, 1500)) {
            // The thread that reads is held up once at two seconds, and then gets everything that was waiting.
            val o = play(200, 800) { i -> val due = (i + 1) * 50; if (due in 2000 until 2000 + stall) 2000 + stall else due }
            assertEquals("$stall ms", 0, missing(o, 160_000))
        }
        for (burst in listOf(160, 200, 240, 480)) assertEquals("bursts of $burst ms", 0, missing(play(200, 800) { i -> ((i + 1) * 50 + burst - 1) / burst * burst }, 160_000))
    }

    @Test fun clocksThatDifferLoseNothingAndStayTogether() {
        for (percent in listOf(-3, -1, 1, 3)) {
            val o = play(400, 800) { i -> ((i + 1) * 50 * (100 - percent) / 100.0).toInt() }
            assertTrue("$percent %: ${missing(o, 320_000)}", missing(o, 320_000) <= 320_000 * 4 / 100)
            // The last sample lies where the clock says, not where counting would have put it.
            val end = o.indexOfLast { it.toInt() != 0 } / 16
            assertTrue("$percent % ends at $end", abs(end - 20_000 * (100 - percent) / 100) < 400)
        }
    }

    @Test fun mixerNeverBlocksAndNeverReplaysOldSound() {
        val m = TimelineMixer(16000, 1, 0)
        assertNull(m.read(50_000_000, 1600))
        m.write(0, ShortArray(1600) { 500 }, 1600, 100_000_000)
        val o = drain(m, 20_000)
        assertEquals(1600, o.count { it.toInt() == 500 })
    }

    @Test fun mixerRidesOutJitter() {
        val m = TimelineMixer(16000, 1, 0)
        val rnd = Random(4)
        var n = 0
        for (t in 20..4000 step 20) { m.write(0, tone(300.0, 16000, 320, from = n), 320, (t + rnd.nextInt(0, 40)) * 1_000_000L); n += 320; }
        val o = drain(m, 4840)
        // A single wrong splice in a sine makes a jump far above what 300 Hz can do between two samples.
        val jumps = (1600 until 60000).count { abs(o[it] - o[it - 1]) > 1400 }
        assertEquals(0, jumps)
    }

    @Test fun aNewInputStartsWhereTheClockIs() {
        val m = TimelineMixer(16000, 1, 0, 160)
        m.begin(0); for (t in 50..1000 step 50) m.write(0, ShortArray(800) { 100 }, 800, t * 1_000_000L)
        m.begin(0); for (t in 1350..2000 step 50) m.write(0, ShortArray(800) { 200 }, 800, t * 1_000_000L)
        val o = drain(m, 2160)
        assertEquals(100, o[990 * 16].toInt()); assertEquals(0, o[1150 * 16].toInt()); assertEquals(200, o[1320 * 16].toInt())
        m.write(0, ShortArray(800) { 300 }, 800, 2_050_000_000); assertEquals(800, m.rest(2_050_000_000, 1600).sumOf { b -> b.count { it.toInt() == 300 } })
    }

    @Test fun mixerSurvivesASourceThatRunsTooFast() {
        val m = TimelineMixer(16000, 1, 0)
        for (t in 100..120_000 step 100) { m.write(0, ShortArray(1680) { 1 }, 1680, t * 1_000_000L); while (m.read(t * 1_000_000L, 1600) != null) Unit }
        for (t in 120_100..121_000 step 100) { m.write(0, ShortArray(16000) { 1 }, 16000, t * 1_000_000L); while (m.read((t - 900) * 1_000_000L, 1600) != null) Unit }
    }

    @Test fun oneRoundGivesOneBlock() {
        // Ten seconds in steps of a tenth must be about a hundred blocks, not thousands of splinters.
        for (rate in listOf(16000, 48000)) {
            val m = TimelineMixer(rate, 2, 0)
            val blocks = (1..100).flatMap { m.due(it * 100_000_000L, rate / 5) }
            assertTrue("${blocks.size} blocks", blocks.size in 90..101)
            assertTrue(blocks.drop(1).all { it.size == rate / 10 * 2 })
        }
    }

    @Test fun levelerRaisesQuietSpeechAndNeverClips() {
        val rnd = Random(1)
        val lv = VoiceLeveler(16000, true, 0, 14f)
        var last = 0f
        repeat(100) { i -> val b = if (i % 5 == 0) ShortArray(1600) { rnd.nextInt(-8, 8).toShort() } else tone(300.0, 16000, 1600, 400.0); lv.process(b, 1600, 0, 1); if (i % 5 != 0) last = b.rms() }
        assertTrue("got $last", last > 1500)
        val loud = tone(300.0, 16000, 1600, 32000.0)
        lv.process(loud, 1600, 0, 1)
        assertTrue(loud.maxOf { abs(it.toInt()) } <= 32767 && loud.rms() > 8000)
    }

    @Test fun meterTellsSpeechFromNoise() {
        val rnd = Random(2)
        val m = SpeechMeter()
        repeat(50) { m.add(measure(ShortArray(1600) { rnd.nextInt(-30, 30).toShort() }, 1600, 0, 1), 100) }
        assertTrue("noise ${m.speechMs}", m.speechMs < 500)
        repeat(20) { m.add(measure(tone(200.0, 16000, 1600, 3000.0), 1600, 0, 1), 100) }
        assertTrue("speech ${m.speechMs}", m.speechMs >= 1900)
    }

    @Test fun sameSoundOnBothSidesIsNoticed() {
        val t = TwinDetector(); val u = TwinDetector()
        repeat(20) { k -> val a = tone(300.0, 16000, 1600, from = k * 1600); val b = tone(517.0, 16000, 1600, from = k * 1600)
            t.add(ShortArray(3200) { a[it / 2] }, 1600); u.add(ShortArray(3200) { if (it % 2 == 0) a[it / 2] else b[it / 2] }, 1600) }
        assertTrue(t.twins); assertFalse(u.twins)
    }

    @Test fun barsCoverEverySampleOnce() {
        val p = Peaks(2); repeat(100) { p.add(if (it == 99) 32768 else 0); p.add(8192) }
        val a = Peaks.bars(p.toByteArray(), 2, 0, 10); val b = Peaks.bars(p.toByteArray(), 2, 1, 10)
        assertEquals(1f, a[9], 0.01f); assertEquals(0f, a[8], 0f); assertEquals(0.5f, b[0], 0.01f)
        assertEquals(400, Peaks.bars(p.toByteArray(), 2, 0, 400).size)
        assertEquals(0f, Peaks.bars(ByteArray(0), 1, 0, 5)[0], 0f)
    }
}
