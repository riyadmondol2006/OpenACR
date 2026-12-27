package com.riyadm.openacr.record

import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer

/**
 * The file a call is written to while it is running.
 *
 * It is a plain log of encoded audio packets. Whatever happens to the app or the phone, everything up to the last
 * half second is on disk and can be turned into a normal audio file later. MP4 files written directly would be lost,
 * because they only become playable when they are closed properly.
 */
class JournalWriter(val file: File, header: JSONObject, append: Boolean = false) {
    private val out = FileOutputStream(file, append)
    private val buf = ByteBuffer.allocate(64 * 1024)
    private var lastFlush = System.nanoTime()
    private var lastSync = lastFlush
    var bytes = if (append) file.length() else 0L
        private set

    init {
        if (!append) {
            out.write(MAGIC)
            write(HEADER, 0, header.toString().toByteArray())
            flush(true)
        }
    }

    fun csd(json: JSONObject) = write(CSD, 0, json.toString().toByteArray())
    fun packet(ptsUs: Long, data: ByteBuffer, length: Int) = write(PACKET, ptsUs, data, length)
    fun event(ptsUs: Long, json: JSONObject) { write(EVENT, ptsUs, json.toString().toByteArray()); flush(false) }
    fun peaks(data: ByteArray) = write(PEAKS, 0, data)

    private fun write(type: Byte, pts: Long, data: ByteArray) = write(type, pts, ByteBuffer.wrap(data), data.size)

    @Synchronized
    private fun write(type: Byte, pts: Long, data: ByteBuffer, length: Int) {
        if (buf.remaining() < 13 + length) drain()
        val head = if (13 + length > buf.capacity()) ByteBuffer.allocate(13 + length) else buf
        head.put(type).putInt(length).putLong(pts)
        head.put(data.duplicate().apply { limit(position() + length) })
        if (head !== buf) out.write(head.array(), 0, head.position())
        bytes += 13 + length
        val now = System.nanoTime()
        if (now - lastFlush > 500_000_000L) flush(now - lastSync > 15_000_000_000L)
    }

    private fun drain() {
        out.write(buf.array(), 0, buf.position())
        buf.clear()
    }

    @Synchronized
    fun flush(sync: Boolean) {
        drain()
        lastFlush = System.nanoTime()
        if (sync) { runCatching { out.fd.sync() }; lastSync = lastFlush }
    }

    @Synchronized
    fun close() { flush(true); out.close() }

    companion object {
        val MAGIC = "OAJ1".toByteArray()
        const val HEADER: Byte = 0
        const val CSD: Byte = 1
        const val PACKET: Byte = 2
        const val EVENT: Byte = 3
        const val PEAKS: Byte = 4
        const val MAX_RECORD = 4 * 1024 * 1024
    }
}

class JournalRecord(val type: Byte, val ptsUs: Long, val data: ByteArray) {
    fun json() = JSONObject(String(data))
}

/** Reads a journal. A cut-off or damaged tail simply ends the sequence. */
class JournalReader(private val file: File) {
    fun records(): Sequence<JournalRecord> = sequence {
        DataInputStream(BufferedInputStream(file.inputStream(), 128 * 1024)).use { s ->
            val magic = ByteArray(4)
            try { s.readFully(magic) } catch (_: EOFException) { return@sequence }
            if (!magic.contentEquals(JournalWriter.MAGIC)) return@sequence
            while (true) {
                val r = try {
                    val type = s.readByte()
                    val len = s.readInt()
                    val pts = s.readLong()
                    if (type !in 0..4 || len < 0 || len > JournalWriter.MAX_RECORD) null
                    else JournalRecord(type, pts, ByteArray(len).also { s.readFully(it) })
                } catch (_: EOFException) { null }
                yield(r ?: return@sequence)
            }
        }
    }

    fun header(): JSONObject? = runCatching { records().firstOrNull()?.takeIf { it.type == JournalWriter.HEADER }?.json() }.getOrNull()

    /** Byte length of the part that is intact, so a new writer can continue right after it. */
    fun intactLength(): Long {
        var n = 4L
        for (r in records()) n += 13 + r.data.size
        return n
    }
}
