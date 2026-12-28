package com.riyadm.openacr.update

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.IntentCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.riyadm.openacr.BuildConfig
import com.riyadm.openacr.Graph
import com.riyadm.openacr.R
import com.riyadm.openacr.util.Http
import com.riyadm.openacr.util.Http.checked
import com.riyadm.openacr.util.Notifications
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/** A release that is newer than this app. */
data class Release(val version: String, val notes: String, val page: String, val asset: String?, val size: Long, val sha256: String?) {
    fun json() = JSONObject().put("version", version).put("notes", notes).put("page", page).putOpt("asset", asset).put("size", size).putOpt("sha256", sha256).toString()
    companion object {
        fun of(s: String) = runCatching { JSONObject(s).let { Release(it.getString("version"), it.optString("notes"), it.getString("page"), it.optString("asset").ifEmpty { null }, it.optLong("size"), it.optString("sha256").ifEmpty { null }) } }.getOrNull()
    }
}

object Versions {
    private fun parts(v: String) = v.trim().removePrefix("v").substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
    fun newer(a: String, than: String): Boolean {
        val x = parts(a)
        val y = parts(than)
        for (i in 0 until maxOf(x.size, y.size)) { val d = x.getOrElse(i) { 0 } - y.getOrElse(i) { 0 }; if (d != 0) return d > 0 }
        return false
    }

    /** Picks the newest suitable release and the file made for this phone's processor. */
    fun pick(list: JSONArray, current: String, beta: Boolean, abis: List<String>): Release? {
        var best: JSONObject? = null
        for (i in 0 until list.length()) {
            val r = list.getJSONObject(i)
            if (r.optBoolean("draft") || r.optBoolean("prerelease") && !beta) continue
            if (newer(r.getString("tag_name"), best?.getString("tag_name") ?: current)) best = r
        }
        val r = best ?: return null
        val files = r.optJSONArray("assets")?.let { a -> (0 until a.length()).map { a.getJSONObject(it) } }.orEmpty().filter { it.getString("name").endsWith(".apk") }
        val file = abis.firstNotNullOfOrNull { abi -> files.firstOrNull { it.getString("name").endsWith("-$abi.apk") } } ?: files.firstOrNull { it.getString("name").contains("universal") } ?: files.singleOrNull()
        return Release(
            r.getString("tag_name").removePrefix("v"), r.optString("body"), r.getString("html_url"), file?.getString("browser_download_url"), file?.optLong("size") ?: 0,
            file?.optString("digest")?.takeIf { it.startsWith("sha256:") }?.removePrefix("sha256:"),
        )
    }
}

class Updater(private val ctx: Context) {
    sealed interface State {
        data object Idle : State
        data object Checking : State
        data object UpToDate : State
        data class Available(val r: Release) : State
        data class Loading(val r: Release, val part: Float) : State
        data class Installing(val r: Release) : State
        data class Failed(val message: String, val r: Release?) : State
    }

    private val _state = MutableStateFlow<State>(Release.of(Graph.prefs.updateFound.value)?.takeIf { Versions.newer(it.version, BuildConfig.VERSION_NAME) }?.let { State.Available(it) } ?: State.Idle)
    val state: StateFlow<State> = _state

    suspend fun check(manual: Boolean): Release? = withContext(Dispatchers.IO) {
        if (_state.value is State.Loading) return@withContext null
        _state.value = State.Checking
        try {
            val list = JSONArray(Http.text(Request.Builder().url("https://api.github.com/repos/${BuildConfig.REPO}/releases?per_page=15").header("Accept", "application/vnd.github+json").build()))
            val r = Versions.pick(list, BuildConfig.VERSION_NAME, Graph.prefs.updateBeta.value, Build.SUPPORTED_ABIS.toList())
            Graph.prefs.updateLast.value = System.currentTimeMillis()
            Graph.prefs.updateFound.value = r?.json().orEmpty()
            _state.value = if (r == null) State.UpToDate else State.Available(r)
            r?.takeIf { manual || it.version != Graph.prefs.updateSkipped.value }
        } catch (e: Exception) {
            _state.value = if (manual) State.Failed(e.message ?: "No connection", null) else State.Idle
            null
        }
    }

    /** Puts away an update the user does not want. A search by hand still finds it. */
    fun dismiss() { Graph.prefs.updateFound.value = ""; _state.value = State.Idle; Notifications.cancel(ctx, Notifications.ID_UPDATE) }

    /** Downloads the release, checks it, and hands it to Android's installer. */
    suspend fun install(r: Release) = withContext(Dispatchers.IO) {
        val file = File(ctx.cacheDir, "update.apk")
        try {
            val url = r.asset ?: throw IOException("This release has no file for this phone")
            if (!url.startsWith("https://github.com/${BuildConfig.REPO}/", true)) throw IOException("Unexpected download address")
            _state.value = State.Loading(r, 0f)
            val sha = MessageDigest.getInstance("SHA-256")
            Http.client.newCall(Request.Builder().url(url).build()).execute().use { res ->
                res.checked()
                val total = res.body.contentLength().takeIf { it > 0 } ?: r.size
                file.outputStream().use { o ->
                    val i = res.body.byteStream()
                    val b = ByteArray(128 * 1024)
                    var n = 0L
                    while (true) { val k = i.read(b); if (k < 0) break; o.write(b, 0, k); sha.update(b, 0, k); n += k; if (total > 0) _state.value = State.Loading(r, (n.toFloat() / total).coerceIn(0f, 1f)) }
                }
            }
            val hash = sha.digest().joinToString("") { "%02x".format(it) }
            if (r.sha256 != null && !r.sha256.equals(hash, true)) throw IOException("The download is damaged")
            verify(file)
            // Installing ends the app, so a running call comes first.
            while (Graph.recorder.active || Graph.recorder.saving) delay(2000)
            _state.value = State.Installing(r)
            commit(file)
        } catch (e: Exception) { _state.value = State.Failed(e.message ?: "Update failed", r) } finally { file.delete() }
    }

    /** Android checks the signature again; doing it here gives a clear message instead of a failed install. */
    private fun verify(file: File) {
        val pm = ctx.packageManager
        // Android 9 and 10 only read the certificates of a file when the old flag is set too.
        @Suppress("DEPRECATION") val flag = if (Build.VERSION.SDK_INT >= 30) PackageManager.GET_SIGNING_CERTIFICATES else if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES else PackageManager.GET_SIGNATURES
        val new = pm.getPackageArchiveInfo(file.path, flag) ?: throw IOException("The download is not an app")
        if (new.packageName != ctx.packageName) throw IOException("The download is another app")
        fun certs(p: android.content.pm.PackageInfo) = (if (Build.VERSION.SDK_INT >= 28) p.signingInfo?.let { if (it.hasMultipleSigners()) it.apkContentsSigners else it.signingCertificateHistory } else @Suppress("DEPRECATION") p.signatures).let { it ?: @Suppress("DEPRECATION") p.signatures }?.map { it.toCharsString() }?.toSet().orEmpty()
        if (certs(new).intersect(certs(pm.getPackageInfo(ctx.packageName, flag))).isEmpty()) throw IOException(ctx.getString(R.string.update_other_key))
    }

    private fun commit(file: File) {
        val pi = ctx.packageManager.packageInstaller
        val p = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply { setAppPackageName(ctx.packageName); setSize(file.length()); if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED) }
        val id = pi.createSession(p)
        try { pi.openSession(id).use { s ->
            s.openWrite("app", 0, file.length()).use { o -> file.inputStream().use { it.copyTo(o) }; s.fsync(o) }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
            s.commit(PendingIntent.getBroadcast(ctx, id, Intent(ctx, InstallReceiver::class.java).setPackage(ctx.packageName), flags).intentSender)
        } } catch (t: Throwable) { runCatching { pi.abandonSession(id) }; throw t }
    }

    fun failed(message: String) { _state.value = State.Failed(message, (_state.value as? State.Installing)?.r) }
    /** The question whether to install is out. The button stays usable in case it gets lost. */
    fun asked() { (_state.value as? State.Installing)?.let { _state.value = State.Available(it.r) } }
    fun reset() { if (_state.value !is State.Loading) _state.value = Release.of(Graph.prefs.updateFound.value)?.let { State.Available(it) } ?: State.Idle }

    fun schedule() {
        val wm = WorkManager.getInstance(ctx)
        if (!Graph.prefs.updateCheck.value) { wm.cancelUniqueWork("update"); return }
        wm.enqueueUniquePeriodicWork("update", ExistingPeriodicWorkPolicy.KEEP, PeriodicWorkRequestBuilder<UpdateWorker>(1, TimeUnit.DAYS).setConstraints(Constraints(requiredNetworkType = NetworkType.CONNECTED, requiresBatteryNotLow = true)).build())
    }
}

class UpdateWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val r = Graph.updater.check(manual = false) ?: return Result.success()
        Notifications.show(applicationContext, Notifications.ID_UPDATE, Notifications.builder(applicationContext, Notifications.UPDATE).setContentTitle(applicationContext.getString(R.string.update_ready, r.version)).setContentText(applicationContext.getString(R.string.update_tap)).setAutoCancel(true).setContentIntent(Notifications.open(applicationContext, "about")).build())
        return Result.success()
    }
}

/** Android's installer reports here, and asks for the user's consent through here. */
class InstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (val s = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java)?.let { ask ->
                // Android ignores this when the app is not in front. The notification is the way back.
                val open = PendingIntent.getActivity(context, 9, ask, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
                Notifications.show(context, Notifications.ID_UPDATE, Notifications.builder(context, Notifications.UPDATE).setContentTitle(context.getString(R.string.update_confirm)).setAutoCancel(true).setContentIntent(open).build())
                runCatching { context.startActivity(ask.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                Graph.updater.asked()
            }
            PackageInstaller.STATUS_SUCCESS -> { Graph.prefs.updateFound.value = ""; Notifications.cancel(context, Notifications.ID_UPDATE) }
            else -> { Notifications.cancel(context, Notifications.ID_UPDATE); Graph.updater.failed(if (s == PackageInstaller.STATUS_FAILURE_ABORTED) context.getString(R.string.update_cancelled) else intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "Error $s") }
        }
    }
}
