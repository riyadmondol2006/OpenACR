package com.riyadm.openacr.priv

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.provider.Settings
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import io.github.muntashirakon.adb.android.AdbMdns
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.Signature
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.concurrent.TimeUnit

/** Talks to this phone's own wireless debugging, once, to start the daemon with shell rights. */
class AdbLink(private val ctx: Context) {
    private val dir = File(ctx.noBackupFilesDir, "adb").apply { mkdirs() }
    private val keyFile = File(dir, "key")
    private val certFile = File(dir, "cert")

    val paired get() = File(dir, "paired").exists()

    fun forget() { dir.listFiles()?.forEach { it.delete() } }

    private inner class Manager : AbsAdbConnectionManager() {
        private val key: PrivateKey
        private val cert: Certificate

        init {
            if (!keyFile.exists() || !certFile.exists()) {
                val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
                keyFile.writeBytes(pair.private.encoded)
                certFile.writeBytes(SelfSigned.create(pair, "OpenACR"))
            }
            key = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(keyFile.readBytes()))
            cert = certFile.inputStream().use { CertificateFactory.getInstance("X.509").generateCertificate(it) }
            setApi(Build.VERSION.SDK_INT)
            setTimeout(12, TimeUnit.SECONDS)
        }

        override fun getPrivateKey() = key
        override fun getCertificate() = cert
        override fun getDeviceName() = "OpenACR"
    }

    /** Waits until wireless debugging announces the given service and returns its port. */
    suspend fun findPort(type: String, timeoutMs: Long): Int? {
        val found = CompletableDeferred<Int>()
        val mdns = AdbMdns(ctx, type) { _, port -> if (port > 0) found.complete(port) }
        return try { mdns.start(); withTimeoutOrNull(timeoutMs) { found.await() } } finally { runCatching { mdns.stop() } }
    }

    suspend fun pair(port: Int, code: String): Boolean = withContext(Dispatchers.IO) {
        withTimeoutOrNull(20_000) { runInterruptible { Manager().use { it.pair(HOST, port, code) } } } == true
    }.also { if (it) File(dir, "paired").createNewFile()
    }

    val onWifi: Boolean get() {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        return cm.allNetworks.any { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }
    }

    private fun global(key: String) = runCatching { Settings.Global.getInt(ctx.contentResolver, key, 0) }.getOrDefault(0) == 1
    /** Only possible after the daemon has given the app the right to change these switches. */
    private fun global(key: String, on: Boolean) = runCatching { Settings.Global.putInt(ctx.contentResolver, key, if (on) 1 else 0) }.getOrDefault(false)

    /** Set while wireless debugging is on because of this app, so it is switched off again even after a crash. */
    private val byUs = File(dir, "switched-on")

    private fun wirelessOn(): Boolean {
        if (global(WIRELESS) || !global(WIRELESS, true)) return false
        byUs.createNewFile()
        return true
    }

    private fun wirelessOff() {
        // Android ends everything that wireless debugging started once no kind of debugging is left. USB debugging
        // keeps the engine alive; if it cannot be on, wireless debugging has to stay on.
        if (!global(USB) && !(global(USB, true) && global(USB))) return
        global(WIRELESS, false)
        byUs.delete()
    }

    /** Puts right what a crash in the middle of [run] left behind. */
    fun tidy() { if (byUs.exists()) wirelessOff() }

    /** Connects, runs [command] and returns what it printed. Never takes longer than [limitMs]. */
    suspend fun run(command: String, limitMs: Long = 45_000): String = withContext(Dispatchers.IO) {
        val switched = wirelessOn()
        if (switched) delay(1200)
        try {
            withTimeout(limitMs) {
                var last: Throwable? = null
                repeat(3) {
                    val port = findPort(AdbMdns.SERVICE_TYPE_TLS_CONNECT, 8000) ?: run { last = IllegalStateException("Wireless debugging was not found"); return@repeat }
                    try { return@withTimeout talk(port, command) } catch (e: CancellationException) { throw e } catch (t: Exception) { last = t; delay(700) }
                }
                throw last ?: IllegalStateException("No connection")
            }
        } catch (_: TimeoutCancellationException) { throw IllegalStateException("Wireless debugging did not answer") } finally { if (switched) withContext(NonCancellable) { wirelessOff() } }
    }

    /** The library can wait forever for a peer that says nothing, so another coroutine pulls the plug in time. */
    private suspend fun talk(port: Int, command: String): String = coroutineScope {
        val m = Manager()
        val guard = launch { delay(13_000); runCatching { m.close() } }
        try {
            runInterruptible {
                check(m.connect(HOST, port)) { "Not connected" }
                m.openStream("shell:$command").use { s ->
                    val out = ByteArrayOutputStream()
                    val buf = ByteArray(1024)
                    val until = System.nanoTime() + 8_000_000_000L
                    while (System.nanoTime() < until && !out.toString().contains("openacr-started")) {
                        val n = try { s.read(buf, 0, buf.size) } catch (_: IOException) { -1 }
                        if (n < 0) break
                        out.write(buf, 0, n)
                    }
                    out.toString()
                }
            }
        } finally { guard.cancel(); runCatching { m.close() } }
    }

    companion object {
        private const val HOST = "127.0.0.1"
        private const val WIRELESS = "adb_wifi_enabled"
        private const val USB = "adb_enabled"
    }
}

/** Builds the small self-signed certificate that wireless debugging identifies a client by. */
object SelfSigned {
    fun create(pair: KeyPair, name: String): ByteArray {
        val alg = seq(oid(42, 134, 72, 134, 247, 13, 1, 1, 11), tlv(5))
        val who = seq(tlv(0x31, seq(oid(85, 4, 3), tlv(12, name.toByteArray()))))
        val valid = seq(tlv(23, "200101000000Z".toByteArray()), tlv(23, "491231235959Z".toByteArray()))
        val serial = tlv(2, BigInteger.valueOf(System.currentTimeMillis()).toByteArray())
        val body = seq(tlv(0xA0, tlv(2, byteArrayOf(2))), serial, alg, who, valid, who, pair.public.encoded)
        val sig = Signature.getInstance("SHA256withRSA").run { initSign(pair.private); update(body); sign() }
        return seq(body, alg, tlv(3, byteArrayOf(0) + sig))
    }

    private fun oid(vararg b: Int) = tlv(6, ByteArray(b.size) { b[it].toByte() })
    private fun seq(vararg parts: ByteArray) = tlv(0x30, *parts)
    private fun tlv(tag: Int, vararg parts: ByteArray): ByteArray {
        val size = parts.sumOf { it.size }
        val out = ByteArrayOutputStream(size + 6)
        out.write(tag)
        when {
            size < 128 -> out.write(size)
            size < 256 -> { out.write(0x81); out.write(size) }
            else -> { out.write(0x82); out.write(size shr 8); out.write(size and 255) }
        }
        parts.forEach { out.write(it) }
        return out.toByteArray()
    }
}
