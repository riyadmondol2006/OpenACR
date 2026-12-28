package com.riyadm.openacr

import com.riyadm.openacr.backup.DavXml
import com.riyadm.openacr.data.Direction
import com.riyadm.openacr.data.Filter
import com.riyadm.openacr.data.Kind
import com.riyadm.openacr.data.Names
import com.riyadm.openacr.data.Recording
import com.riyadm.openacr.priv.SelfSigned
import com.riyadm.openacr.priv.Wire
import com.riyadm.openacr.record.JournalReader
import com.riyadm.openacr.record.JournalWriter
import com.riyadm.openacr.record.Finalizer
import com.riyadm.openacr.record.Format
import com.riyadm.openacr.record.Parts
import com.riyadm.openacr.update.Versions
import com.riyadm.openacr.util.Http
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

    @Test fun joiningCanBeCutOffAndRepeated() {
        val whole = journal(5).readBytes()
        val f = tmp.newFile()
        fun add(name: String, n: Int, dieAfter: Int = 99) = runCatching { Parts.add(f, name) { w -> repeat(n) { if (it == dieAfter) error("killed"); w.packet(1_000_000L + it, ByteBuffer.wrap(byteArrayOf(7)), 1) } } }
        fun packets() = JournalReader(f).records().count { it.type == JournalWriter.PACKET }
        f.writeBytes(whole.copyOf(whole.size - 50))
        assertEquals(4, packets())
        add("b", 10, dieAfter = 6); assertFalse(Parts.holds(f, "b"))
        f.writeBytes(f.readBytes().let { it.copyOf(it.size - 2) })
        add("b", 10); assertTrue(Parts.holds(f, "b")); assertEquals(14, packets())
        add("b", 10); assertEquals("not twice", 14, packets())
        add("c", 3, dieAfter = 1); add("d", 2); assertEquals("the leftover of another part goes too", 16, packets())
    }

    @Test fun overlappingPartsStayInOrderAndComplete() {
        // Packets of 64 ms. The second part begins 700 ms before the first one ended, and pauses later.
        val a = (0 until 100).map { it * 64_000L }
        val b = (0 until 100).map { 5_700_000L + it * 64_000L + if (it >= 50) 2_000_000 else 0 }
        val l = Finalizer.PacketLine()
        val out = (a + b).map(l::place)
        for (i in 1 until out.size) assertTrue("packet $i after ${out[i] - out[i - 1]}", out[i] - out[i - 1] >= 57_000)
        assertEquals("on time again after the pause", b.last(), out.last()); assertEquals(b.last() + 64_000, l.endUs)
        val even = Finalizer.PacketLine(); assertEquals(a, a.map(even::place))
        // Encoders round their times. That must not add up.
        val round = Finalizer.PacketLine(); val r = (0 until 1000).map { it * 1024L * 1_000_000 / 48000 }; assertEquals(r, r.map(round::place))
    }

    @Test fun plainAacNeedsNoWriterOfAndroid() {
        val j = tmp.newFile()
        JournalWriter(j, JSONObject().put("session", "a").put("format", "auto")).apply { csd(JSONObject().put("mime", "audio/mp4a-latm").put("rate", 16000).put("channels", 2)); repeat(10) { packet(it * 64_000L, ByteBuffer.wrap(ByteArray(300)), 300) }; close() }
        val t = tmp.newFile(); val res = Finalizer.build(j, Format.AUTO, t, plain = true)
        assertEquals(640L, res.durationMs); assertEquals(10 * 307, t.length().toInt())
        val h = t.readBytes().copyOf(7).map { it.toInt() and 0xFF }
        assertEquals(0xFFF, h[0] shl 4 or (h[1] shr 4)); assertEquals("16 kHz", 8, h[2] shr 2 and 15); assertEquals(2, (h[2] and 1 shl 2) or (h[3] shr 6)); assertEquals(307, (h[3] and 3 shl 11) or (h[4] shl 3) or (h[5] shr 5))
    }

    @Test fun partWithoutFormatTakesItFromTheNext() {
        // Killed half a second into the call: only the header made it to the disk.
        val first = tmp.newFile().also { JournalWriter(it, JSONObject().put("session", "a").put("format", "wav")).close() }
        val target = tmp.newFile()
        Parts.add(first, "b") { w -> w.packet(0, ByteBuffer.wrap(ByteArray(3200)), 3200) }
        Finalizer.build(first, Format.WAV, target).let { assertEquals(0, it.packets); assertEquals("noticed, so it is not thrown away", 1, it.unread) }
        Parts.add(first, "c") { w -> w.csd(JSONObject().put("mime", "audio/raw").put("rate", 16000).put("channels", 1)); w.packet(100_000, ByteBuffer.wrap(ByteArray(3200)), 3200) }
        assertEquals(1, Finalizer.build(first, Format.WAV, target).packets)
    }

    @Test fun serverErrorsAreReadable() {
        assertEquals("The sign-in was refused (401): 401 Access not authorized", Http.explain(401, "<html> <head><title>401 Access not authorized</title></head><body>x</body></html>"))
        assertTrue(Http.explain(409, "{\"error_summary\": \"path/insufficient_space/..\", \"error\": {\".tag\": \"path\"}}").contains("insufficient_space"))
        assertEquals("The storage is full (507)", Http.explain(507, "")); assertTrue(Http.explain(400, "{\"error\":{\"code\":400,\"message\":\"Bad file\"}}").endsWith(": Bad file"))
    }

    @Test fun gapsAreFilledWhereFilesHaveNoTimestamps() {
        val a = tmp.newFile(); Finalizer.AmrWriter(a).apply { write(0, ByteArray(64) { if (it % 32 == 0) 0x3C else 1 }); write(2_000_000, ByteArray(32).also { it[0] = 0x3C }); assertEquals(2020L, ms); close() }
        assertEquals(6 + 64 + 98 + 32, a.length().toInt())
        val w = tmp.newFile(); Finalizer.WavWriter(w, 16000, 2).apply { write(0, ByteArray(64_000)); write(3_000_000, ByteArray(64_000)); assertEquals(4000L, ms); close() }
        assertEquals(44 + 4 * 64_000, w.length().toInt())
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

    @Test fun restoredCubeNamesKeepTheirMeaning() = Names.parse("2026-12-25 14-22-33 whatsapp_20261225-142233_Ben").let { assertEquals(Kind.VOIP, it.kind); assertEquals("Ben", it.who); assertEquals("com.whatsapp", it.app) }

    @Test fun namesAndNumbersAreToldApart() {
        assertEquals("Ben" to "+4915112345678", Names.nameAndNumber("Ben (+4915112345678)"))
        assertEquals("Ben" to "+49 151 1234567", Names.nameAndNumber("Ben +49 151 1234567"))
        assertEquals("Ben (work)" to null, Names.nameAndNumber("Ben (work)")); assertEquals(null to "0151 1234567", Names.nameAndNumber("0151 1234567"))
        assertEquals("digits of other scripts", Names.key("0123456789"), Names.key("০১২৩৪৫৬৭৮৯"))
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

    @Test fun flacHeaderHoldsTheLength() {
        val h = Finalizer.head(JSONObject().put("rate", 16000).put("channels", 2))
        assertEquals(42, h.size); assertEquals("fLaC", String(h, 0, 4)); assertEquals(34, h[7].toInt())
        val v = Finalizer.withSamples(ByteBuffer.wrap(h, 18, 8).long, 123_456_789)
        assertEquals(16000L, v ushr 44); assertEquals(1L, v ushr 41 and 7); assertEquals(15L, v ushr 36 and 31); assertEquals(123_456_789L, v and 0xFFFFFFFFFL)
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
