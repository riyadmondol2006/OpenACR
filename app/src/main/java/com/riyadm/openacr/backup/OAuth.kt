package com.riyadm.openacr.backup

import android.net.Uri
import android.util.Base64
import com.riyadm.openacr.BuildConfig
import com.riyadm.openacr.util.Http
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import kotlin.coroutines.coroutineContext

/**
 * Signs in to a cloud with the phone's browser. The answer comes back to a tiny web server that only listens inside
 * the phone and only for the length of the sign-in. Protected with PKCE and a random state.
 */
class OAuth(val clientId: String, val clientSecret: String, private val authUrl: String, val tokenUrl: String, private val scope: String, private val extra: Map<String, String> = emptyMap()) {
    suspend fun signIn(done: String, open: (Uri) -> Unit): JSONObject = withContext(Dispatchers.IO) {
        if (clientId.isBlank()) throw IOException("No client id")
        val verifier = random(48)
        val state = random(16)
        val challenge = Base64.encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()), FLAGS)
        ServerSocket(PORT, 4, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 700
            val b = Uri.parse(authUrl).buildUpon().appendQueryParameter("client_id", clientId).appendQueryParameter("redirect_uri", REDIRECT).appendQueryParameter("response_type", "code")
                .appendQueryParameter("code_challenge", challenge).appendQueryParameter("code_challenge_method", "S256").appendQueryParameter("state", state)
            if (scope.isNotEmpty()) b.appendQueryParameter("scope", scope)
            extra.forEach { (k, v) -> b.appendQueryParameter(k, v) }
            withContext(Dispatchers.Main) { open(b.build()) }
            val job = coroutineContext.job
            val code = waitForCode(server, state, done) { job.isActive }
            val f = FormBody.Builder().add("grant_type", "authorization_code").add("code", code).add("redirect_uri", REDIRECT).add("client_id", clientId).add("code_verifier", verifier)
            if (clientSecret.isNotEmpty()) f.add("client_secret", clientSecret)
            val j = JSONObject(Http.text(Request.Builder().url(tokenUrl).post(f.build()).build()))
            if (j.optString("refresh_token").isEmpty()) throw IOException("The service did not allow lasting access")
            JSONObject().also { store(it, j) }
        }
    }

    private fun waitForCode(server: ServerSocket, state: String, done: String, wanted: () -> Boolean): String {
        val until = System.currentTimeMillis() + 5 * 60_000
        while (System.currentTimeMillis() < until) {
            if (!wanted()) throw CancellationException()
            val s = try { server.accept() } catch (_: SocketTimeoutException) { continue }
            s.use {
                it.soTimeout = 5000
                val line = runCatching { it.getInputStream().bufferedReader().readLine() }.getOrNull() ?: return@use
                val q = line.split(' ').getOrNull(1).orEmpty().substringAfter('?', "").split('&').mapNotNull { p -> p.split('=', limit = 2).takeIf { x -> x.size == 2 }?.let { x -> x[0] to URLDecoder.decode(x[1], "UTF-8") } }.toMap()
                val ours = q["state"] == state
                val page = "<!doctype html><meta name=viewport content='width=device-width'><body style='font:20px sans-serif;text-align:center;padding:20vh 24px'>${if (ours && "code" in q) done else "OpenACR"}</body>"
                runCatching { it.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nConnection: close\r\nContent-Length: ${page.toByteArray().size}\r\n\r\n$page".toByteArray()) }
                if (!ours) return@use
                q["error"]?.let { e -> throw IOException(q["error_description"] ?: e) }
                q["code"]?.let { c -> return c }
            }
        }
        throw IOException("Sign-in took too long")
    }

    private fun random(n: Int) = Base64.encodeToString(ByteArray(n).also { SecureRandom().nextBytes(it) }, FLAGS)

    companion object {
        private const val FLAGS = Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
        const val PORT = 53682
        const val REDIRECT = "http://127.0.0.1:$PORT/"

        private fun id(c: JSONObject, built: String) = c.optString("clientId").ifBlank { built }

        fun google(c: JSONObject) = OAuth(id(c, BuildConfig.GOOGLE_CLIENT_ID), c.optString("clientSecret").ifBlank { BuildConfig.GOOGLE_CLIENT_SECRET }, "https://accounts.google.com/o/oauth2/v2/auth", "https://oauth2.googleapis.com/token", "https://www.googleapis.com/auth/drive.file", mapOf("access_type" to "offline", "prompt" to "consent"))
        fun dropbox(c: JSONObject) = OAuth(id(c, BuildConfig.DROPBOX_APP_KEY), "", "https://www.dropbox.com/oauth2/authorize", "https://api.dropboxapi.com/oauth2/token", "", mapOf("token_access_type" to "offline"))
        fun oneDrive(c: JSONObject) = OAuth(id(c, BuildConfig.ONEDRIVE_CLIENT_ID), "", "https://login.microsoftonline.com/common/oauth2/v2.0/authorize", "https://login.microsoftonline.com/common/oauth2/v2.0/token", "Files.ReadWrite.AppFolder offline_access")
        fun of(t: Type, c: JSONObject) = when (t) { Type.DRIVE -> google(c); Type.DROPBOX -> dropbox(c); Type.ONEDRIVE -> oneDrive(c); else -> null }

        fun store(c: JSONObject, j: JSONObject) {
            c.put("access", j.getString("access_token"))
            c.put("expires", System.currentTimeMillis() + j.optLong("expires_in", 3600) * 1000)
            j.optString("refresh_token").ifEmpty { null }?.let { c.put("refresh", it) }
        }
    }
}
