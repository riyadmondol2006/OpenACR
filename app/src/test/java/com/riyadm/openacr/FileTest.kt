package com.riyadm.openacr

import com.riyadm.openacr.backup.DavXml
import com.riyadm.openacr.data.Direction
import com.riyadm.openacr.data.Filter
import com.riyadm.openacr.data.Kind
import com.riyadm.openacr.data.Names
import com.riyadm.openacr.data.Recording
import com.riyadm.openacr.dsp.Block
import com.riyadm.openacr.priv.SelfSigned
import com.riyadm.openacr.priv.Wire
import com.riyadm.openacr.record.JournalReader
import com.riyadm.openacr.record.JournalWriter
import com.riyadm.openacr.record.Ladder
import com.riyadm.openacr.record.Rung
import com.riyadm.openacr.update.Versions
import com.riyadm.openacr.util.Secrets
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.security.KeyPairGenerator
import java.security.cert.CertificateFactory
import kotlin.random.Random

class FileTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun journal(packets: Int) = tmp.newFile().also { f ->
        val w = JournalWriter(f, JSONObject().put("session", "a"))
        w.csd(JSONObject().put("rate", 16000))
        repeat(packets) { w.packet(it * 1000L, ByteBuffer.wrap(ByteArray(40) { b -> (it + b).toByte() }), 40) }
        w.event(5, JSONObject().put("mark", true))
        w.peaks(byteArrayOf(1, 2, 3))
        w.close()
    }

    @Test fun journalComesBackAsWritten() {
        val r = JournalReader(journal(500)).records().toList()
        assertEquals("a", r[0].json().getString("session"))
        assertEquals(500, r.count { it.type == JournalWriter.PACKET })
        assertEquals(499_000L, r.last { it.type == JournalWriter.PACKET }.ptsUs)
        assertArrayEquals(ByteArray(40) { (7 + it).toByte() }, r.filter { it.type == JournalWriter.PACKET }[7].data)
        assertArrayEquals(byteArrayOf(1, 2, 3), r.last().data)
    }

    @Test fun journalSurvivesBeingCutAnywhere() {
        val whole = journal(60).readBytes()
        for (cut in 0..whole.size step 7) {
            val f = tmp.newFile().apply { writeBytes(whole.copyOf(cut)) }
            val reader = JournalReader(f)
            val n = reader.records().count { it.type == JournalWriter.PACKET }
            assertTrue(n <= 60)
            // Writing on after the cut must not be swallowed by the damaged tail.
            if (reader.header() != null) {
                java.io.RandomAccessFile(f, "rw").use { it.setLength(reader.intactLength()) }
                JournalWriter(f, JSONObject(), append = true).apply { packet(99, ByteBuffer.wrap(ByteArray(3)), 3); close() }
                assertEquals(n + 1, JournalReader(f).records().count { it.type == JournalWriter.PACKET })
            }
        }
    }

    @Test fun journalIgnoresGarbage() { val f = tmp.newFile().apply { writeBytes(Random(1).nextBytes(5000)) }; assertEquals(0, JournalReader(f).records().count()); assertNull(JournalReader(f).header()) }

    @Test fun journalTakesPacketsLargerThanItsBuffer() { val f = tmp.newFile(); JournalWriter(f, JSONObject()).apply { packet(1, ByteBuffer.wrap(ByteArray(200_000) { 9 }), 200_000); packet(2, ByteBuffer.wrap(byteArrayOf(1)), 1); close() }; assertEquals(listOf(200_000, 1), JournalReader(f).records().filter { it.type == JournalWriter.PACKET }.map { it.data.size }.toList()) }

    @Test fun wireFramesSurviveTheTrip() {
        val o = ByteArrayOutputStream()
        val pcm = ShortArray(3200) { (it * 7).toShort() }
        o.write(Wire.pack(Wire.INFO, "{}".toByteArray())); o.write(Wire.pack(pcm)); o.write(Wire.pack(pcm).copyOf(100))
        val s = Wire.stream(ByteArrayInputStream(o.toByteArray()))
        assertEquals("{}", Wire.read(s)!!.text()); assertArrayEquals(pcm, Wire.read(s)!!.samples()); assertNull(Wire.read(s))
        assertThrows(IOException::class.java) { Wire.read(Wire.stream(ByteArrayInputStream(byteArrayOf(1, 127, 0, 0, 0)))) }
    }

    // Ladder

    private val zero = Block(0f, 0, true)
    private val voice = Block(2000f, 6000, false)
    private val hiss = Block(12f, 40, false)
    private fun Ladder.run(sec: Int, me: Block, them: Block, muted: Boolean = false, silenced: Boolean = false): Rung? { repeat(sec * 10) { observe(me, them, 100, silenced, muted)?.let { r -> return r } }; return null }

    @Test fun ladderStaysWhenBothSidesAreHeard() { val l = Ladder(listOf(Rung.LINE_SPLIT, Rung.LINE_MIX), true); assertNull(l.run(120, voice, voice)); assertEquals(Rung.LINE_SPLIT, l.current) }
    @Test fun ladderLeavesADeadLine() { val l = Ladder(listOf(Rung.LINE_SPLIT, Rung.LINE_AND_MIC, Rung.LINE_MIX), true); assertEquals(Rung.LINE_AND_MIC, l.run(10, zero, zero)); assertNull(l.run(60, voice, voice)) }
    @Test fun ladderNoticesOneDeadSide() {
        assertEquals(Rung.LINE_MIX, Ladder(listOf(Rung.LINE_AND_MIC, Rung.LINE_MIX), true).run(10, voice, zero))
        assertEquals(Rung.LINE_AND_MIC, Ladder(listOf(Rung.LINE_SPLIT, Rung.LINE_AND_MIC), true).run(10, zero, voice))
        assertNull("muting oneself is not a fault", Ladder(listOf(Rung.LINE_SPLIT, Rung.LINE_AND_MIC), true).run(30, zero, voice, muted = true))
    }
    @Test fun ladderAcceptsQuietPeople() = assertNull(Ladder(listOf(Rung.LINE_SPLIT, Rung.LINE_MIX), true).run(120, hiss, hiss))
    @Test fun ladderReactsToSystemMuting() = assertEquals(Rung.VOICE_COMMUNICATION, Ladder(listOf(Rung.VOICE_RECOGNITION, Rung.VOICE_COMMUNICATION), true).run(3, zero, zero, silenced = true))
    @Test fun ladderReopensAppCaptureOnceThenWaits() { val l = Ladder(listOf(Rung.APP_AND_MIC, Rung.SHELL_MIC), false); assertEquals(Rung.APP_AND_MIC, l.run(20, voice, zero)); assertNull(l.run(60, voice, zero)) }
    @Test fun ladderReturnsToTheBestAndStopsHopping() {
        val l = Ladder(listOf(Rung.LINE_SPLIT, Rung.LINE_MIX, Rung.SHELL_MIC), true)
        repeat(20) { l.observe(voice, zero, 100, false, false) }
        assertEquals(Rung.LINE_MIX, l.failed("x")); assertEquals(Rung.SHELL_MIC, l.failed("y")); assertEquals(Rung.LINE_SPLIT, l.failed("z")); assertTrue(l.settled); assertNull(l.run(60, zero, zero))
    }
    @Test fun ladderLearns() {
        val o = Ladder.order(true, true, true, true, true, true, 35)
        assertEquals(Rung.LINE_SPLIT, o[0]); assertTrue(Rung.APP_AND_MIC !in o)
        assertEquals(Rung.LINE_MIX, Ladder.learned(o, mapOf("line_mix" to 2), mapOf("line_split" to 1))[0])
        assertEquals(o, Ladder.learned(o, emptyMap(), emptyMap()))
        assertEquals(Rung.APP_AND_MIC, Ladder.order(false, true, true, true, true, true, 35)[0])
        assertTrue(Ladder.order(true, true, true, true, true, false, 35).none { it.shell }); assertEquals(Rung.VOICE_CALL, Ladder.order(true, false, false, false, false, false, 27)[0])
    }

    // Names

    private val r = Recording(uri = "", fileName = "", kind = Kind.PHONE, direction = Direction.IN, number = "+49 170 1234567", name = "Änne / Co: <x>", startedAt = 1767225600000, durationMs = 0, sizeBytes = 0, mime = "")

    @Test fun fileNamesAreSafeAndReadable() {
        val n = Names.file("{date} {time} {direction} {name} {number}", r, null)
        assertFalse(n.any { it in "\\/:*?\"<>|" }); assertTrue(n, n.contains("in Änne _ Co_ _x_ +49 170 1234567"))
        assertTrue(Names.file("{name}", r.copy(name = null, number = null), null).matches(Regex("\\d{4}-\\d\\d-\\d\\d \\d\\d-\\d\\d-\\d\\d")))
        assertTrue(Names.file("{name}", r.copy(name = "ক".repeat(300)), null).toByteArray().size <= 180)
        assertEquals("_etc_passwd", Names.clean("../etc/passwd").trimStart('.').ifEmpty { "x" }.let { if (it.startsWith("_")) it else "_$it" })
    }

    @Test fun fileNamesCanBeReadBack() {
        val p = Names.parse(Names.file("{date} {time} {direction} {name} {number}", r.copy(name = "Anna"), null))
        assertEquals(1767225600000, p.at); assertEquals(Direction.IN, p.direction); assertEquals("Anna" to "+49 170 1234567", Names.nameAndNumber(p.who))
    }

    @Test fun cubeNamesAreUnderstood() {
        Names.parse("phone_20240131-235959__49170_1234567").let { assertEquals(Kind.PHONE, it.kind); assertNotNull(it.at) }
        Names.parse("whatsapp_20240131-120000_Anna").let { assertEquals(Kind.VOIP, it.kind); assertEquals("com.whatsapp", it.app); assertEquals("Anna", it.who) }
        assertEquals(Kind.MIC, Names.parse("mic_20240131-120000").kind); assertNull(Names.parse("holiday song").at)
    }

    @Test fun numbersMatchAcrossSpellings() { assertEquals(Names.key("+49 (170) 123-4567"), Names.key("01701234567")); assertNull(Names.key("private")); assertEquals("112", Names.key("112")) }

    @Test fun filterBuildsQueriesWithEveryValueBound() {
        val f = Filter("50% o'neil_", setOf(Kind.PHONE, Kind.VOIP), Direction.OUT, true, true, person = "1", app = "x", from = 5, to = 9)
        for (q in listOf(f.rows(), f.ids(), f.count())) { assertEquals(q.sql, q.sql.count { it == '?' }, q.argCount); assertFalse(q.sql.contains("neil")) }
    }

    // Updates

    @Test fun versionsCompareByNumber() { assertTrue(Versions.newer("v1.0.10", "1.0.9")); assertFalse(Versions.newer("1.0.9", "1.0.10")); assertFalse(Versions.newer("v1.0.0", "1.0")); assertTrue(Versions.newer("2.0", "1.99.99")); assertFalse(Versions.newer("garbage", "1.0")) }

    @Test fun rightFileIsPickedForThePhone() {
        fun asset(n: String) = JSONObject().put("name", n).put("browser_download_url", "u/$n").put("size", 5).put("digest", "sha256:ab")
        fun rel(t: String, pre: Boolean = false) = JSONObject().put("tag_name", t).put("html_url", "p").put("prerelease", pre).put("assets", JSONArray(listOf(asset("a-universal.apk"), asset("a-arm64-v8a.apk"), asset("sums.txt"))))
        val l = JSONArray(listOf(rel("v1.0.5"), rel("v1.1.0", true), rel("v1.0.7")))
        Versions.pick(l, "1.0.4", false, listOf("arm64-v8a"))!!.let { assertEquals("1.0.7", it.version); assertEquals("u/a-arm64-v8a.apk", it.asset); assertEquals("ab", it.sha256) }
        assertEquals("1.1.0", Versions.pick(l, "1.0.4", true, listOf("mips"))!!.version); assertEquals("u/a-universal.apk", Versions.pick(l, "1.0.4", true, listOf("mips"))!!.asset)
        assertNull(Versions.pick(l, "1.0.7", false, listOf("arm64-v8a")))
    }

    // Secrets

    @Test fun encryptedFilesOpenOnlyWithThePassphraseAndUntouched() {
        for (n in listOf(0, 1, 65535, 65536, 65537, 200_000)) {
            val plain = Random(n).nextBytes(n)
            val enc = ByteArrayOutputStream().also { Secrets.encrypt(ByteArrayInputStream(plain), it, "correct horse") }.toByteArray()
            assertArrayEquals(plain, ByteArrayOutputStream().also { Secrets.decrypt(ByteArrayInputStream(enc), it, "correct horse") }.toByteArray())
            assertThrows(IOException::class.java) { Secrets.decrypt(ByteArrayInputStream(enc), ByteArrayOutputStream(), "wrong horse") }
            assertThrows(IOException::class.java) { Secrets.decrypt(ByteArrayInputStream(enc.copyOf(enc.size - 1)), ByteArrayOutputStream(), "correct horse") }
        }
        // Dropping whole blocks at the end must not go unnoticed either.
        val enc = ByteArrayOutputStream().also { Secrets.encrypt(ByteArrayInputStream(ByteArray(131072)), it, "correct horse") }.toByteArray()
        assertThrows(IOException::class.java) { Secrets.decrypt(ByteArrayInputStream(enc.copyOf(20 + 5 + 65536 + 16)), ByteArrayOutputStream(), "correct horse") }
    }

    @Test fun pinIsCheckedAgainstItsHash() { val h = Secrets.hashPin("4711"); assertTrue(Secrets.checkPin("4711", h)); assertFalse(Secrets.checkPin("4712", h)); assertFalse(Secrets.checkPin("4711", "")); assertFalse(h.contains("4711")) }

    @Test fun certificateIsValid() {
        val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val c = CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(SelfSigned.create(pair, "OpenACR"))) as java.security.cert.X509Certificate
        c.verify(pair.public); c.checkValidity(); assertEquals("CN=OpenACR", c.subjectX500Principal.name)
    }

    @Test fun webDavListingsOfDifferentServersAreRead() {
        val x = """<?xml version="1.0"?><d:multistatus xmlns:d="DAV:"><d:response><d:href>/dav/OpenACR/</d:href><d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop></d:propstat></d:response>
            <d:response><d:href>/dav/OpenACR/a%20b&amp;c.m4a</d:href><d:propstat><d:prop><d:getcontentlength>42</d:getcontentlength><d:resourcetype/></d:prop></d:propstat></d:response></d:multistatus>"""
        val l = DavXml.parse(x); assertEquals(2, l.size); assertTrue(l[0].folder); assertEquals("/dav/OpenACR/a%20b&c.m4a", l[1].href); assertEquals(42L, l[1].size)
        assertEquals(1, DavXml.parse("<multistatus xmlns=\"DAV:\"><response><href>/x</href><propstat/></response></multistatus>").size)
    }
}
