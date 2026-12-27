package com.riyadm.openacr.priv

import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Frames that travel from the daemon to the app: one type byte, a length, and the payload. */
object Wire {
    const val PCM: Byte = 1
    const val INFO: Byte = 2
    private const val MAX = 1 shl 20

    class Frame(val type: Byte, val data: ByteArray) {
        fun samples(): ShortArray = ShortArray(data.size / 2).also { ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(it) }
        fun text() = String(data)
    }

    fun pack(type: Byte, payload: ByteArray): ByteArray = ByteBuffer.allocate(5 + payload.size).put(type).putInt(payload.size).put(payload).array()

    fun pack(samples: ShortArray): ByteArray {
        val b = ByteBuffer.allocate(5 + samples.size * 2).put(PCM).putInt(samples.size * 2)
        b.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(samples)
        return b.array()
    }

    fun write(out: OutputStream, frame: ByteArray) = out.write(frame)

    /** Next frame, or null at the end of the stream. A half-written last frame counts as the end. */
    fun read(input: DataInputStream): Frame? = try {
        val type = input.readByte()
        val len = input.readInt()
        if (len !in 0..MAX) throw IOException("bad frame")
        Frame(type, ByteArray(len).also { input.readFully(it) })
    } catch (_: EOFException) { null }

    fun stream(input: InputStream) = DataInputStream(input.buffered(32 * 1024))
}
