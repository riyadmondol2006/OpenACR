package com.riyadm.openacr.util

import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

object Http {
    const val AGENT = "OpenACR-Android"
    val client: OkHttpClient by lazy {
        OkHttpClient.Builder().connectTimeout(20, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).writeTimeout(120, TimeUnit.SECONDS)
            .addNetworkInterceptor { c -> c.proceed(c.request().newBuilder().header("User-Agent", AGENT).build()) }.build()
    }

    /** For backups, with a list of its own, so stopping a backup stops nothing else. */
    val transfer: OkHttpClient by lazy { client.newBuilder().dispatcher(Dispatcher()).build() }

    class Failed(val code: Int, message: String) : IOException(message)

    /** Runs a request and returns the body as text, or throws with what the server said. */
    fun text(r: Request, with: OkHttpClient = client, ok: (Int) -> Boolean = { it in 200..299 }): String = with.newCall(r).execute().use { it.checked(ok).body.string() }

    /** One readable line out of whatever a server sends along with an error. */
    fun explain(code: Int, body: String): String {
        val said = if (body.trimStart().startsWith("{")) runCatching {
            val j = JSONObject(body)
            (j.optJSONObject("error")?.optString("message")?.ifEmpty { null } ?: j.optString("error_description").ifEmpty { j.optString("error_summary").ifEmpty { j.optString("message") } })
        }.getOrDefault("") else Regex("<title>(.*?)</title>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)).find(body)?.groupValues?.get(1) ?: body.takeIf { '<' !in it }.orEmpty()
        val known = when (code) { 401 -> "The sign-in was refused"; 403 -> "Access is not allowed"; 404 -> "Nothing was found at this address"; 413 -> "The file is too large for this server"; 429 -> "Too many requests at the moment"; 507 -> "The storage is full"; in 500..599 -> "The server has a problem"; else -> "The server answered with an error" }
        return "$known ($code)" + said.replace(Regex("\\s+"), " ").trim().take(160).let { if (it.isEmpty()) "" else ": $it" }
    }

    fun Response.checked(ok: (Int) -> Boolean = { it in 200..299 }): Response {
        if (!ok(code)) throw Failed(code, explain(code, body.string()))
        return this
    }
}
