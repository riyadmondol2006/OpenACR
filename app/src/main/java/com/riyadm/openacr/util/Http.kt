package com.riyadm.openacr.util

import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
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

    fun Response.checked(ok: (Int) -> Boolean = { it in 200..299 }): Response {
        if (!ok(code)) throw Failed(code, "HTTP $code ${body.string().take(200)}".trim())
        return this
    }
}
