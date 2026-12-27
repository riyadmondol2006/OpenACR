package com.riyadm.openacr.util

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** Encrypts passwords and sign-in tokens with a key that never leaves the phone's key store. */
object Secrets {
    private const val ALIAS = "openacr"

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT).setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).build())
        }.generateKey()
    }

    fun seal(text: String): String {
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        return Base64.encodeToString(c.iv + c.doFinal(text.toByteArray()), Base64.NO_WRAP)
    }

    fun open(sealed: String): String {
        val b = Base64.decode(sealed, Base64.NO_WRAP)
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, b, 0, 12)) }
        return String(c.doFinal(b, 12, b.size - 12))
    }

    private fun derive(secret: String, salt: ByteArray, rounds: Int): ByteArray = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(PBEKeySpec(secret.toCharArray(), salt, rounds, 256)).encoded

    fun hashPin(pin: String): String {
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        return "120000:" + java.util.Base64.getEncoder().encodeToString(salt) + ":" + java.util.Base64.getEncoder().encodeToString(derive(pin, salt, 120_000))
    }

    fun checkPin(pin: String, stored: String): Boolean {
        val (rounds, salt, hash) = stored.split(':').takeIf { it.size == 3 } ?: return false
        val d = java.util.Base64.getDecoder()
        return MessageDigest.isEqual(derive(pin, d.decode(salt), rounds.toInt()), d.decode(hash))
    }

    // Encrypted backup files: "OAE1", salt, then blocks of up to 64 KB, each sealed with its own number and an end flag.

    private val MAGIC = "OAE1".toByteArray()
    private const val BLOCK = 64 * 1024

    private fun cipher(mode: Int, key: ByteArray, block: Int, last: Boolean): Cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
        init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, ByteBuffer.allocate(12).putInt(0).putInt(block).putInt(if (last) 1 else 0).array()))
    }

    fun encrypt(input: InputStream, out: OutputStream, passphrase: String) {
        // A fresh salt gives every file its own key, so block numbers are safe to use as nonces.
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val key = derive(passphrase, salt, 210_000)
        out.write(MAGIC); out.write(salt)
        var cur = ByteArray(BLOCK)
        var n = fill(input, cur)
        var i = 0
        while (true) {
            val next = ByteArray(BLOCK)
            val m = if (n == BLOCK) fill(input, next) else 0
            val last = m == 0
            val sealed = cipher(Cipher.ENCRYPT_MODE, key, i++, last).doFinal(cur, 0, n)
            out.write(ByteBuffer.allocate(5).put(if (last) 1 else 0).putInt(sealed.size).array())
            out.write(sealed)
            if (last) return
            cur = next; n = m
        }
    }

    private fun fill(i: InputStream, b: ByteArray): Int { var n = 0; while (n < b.size) { val r = i.read(b, n, b.size - n); if (r < 0) break; n += r }; return n }

    fun decrypt(input: InputStream, out: OutputStream, passphrase: String) {
        val s = DataInputStream(input)
        val magic = ByteArray(4).also { s.readFully(it) }
        if (!magic.contentEquals(MAGIC)) throw IOException("Not an encrypted OpenACR file")
        val key = derive(passphrase, ByteArray(16).also { s.readFully(it) }, 210_000)
        var i = 0
        while (true) {
            val last = try { s.readByte() == 1.toByte() } catch (_: EOFException) { throw IOException("File is cut off") }
            val size = s.readInt()
            if (size !in 16..BLOCK + 16) throw IOException("File is damaged")
            val data = ByteArray(size).also { s.readFully(it) }
            out.write(try { cipher(Cipher.DECRYPT_MODE, key, i++, last).doFinal(data) } catch (_: java.security.GeneralSecurityException) { throw IOException("Wrong passphrase or damaged file") })
            if (last) return
        }
    }
}
