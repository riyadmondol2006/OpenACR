package com.riyadm.openacr.backup

import android.app.Notification
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.riyadm.openacr.Graph
import com.riyadm.openacr.R
import com.riyadm.openacr.data.Filter
import com.riyadm.openacr.data.Kind
import com.riyadm.openacr.data.Recording
import com.riyadm.openacr.data.Target
import com.riyadm.openacr.data.Upload
import com.riyadm.openacr.util.Notifications
import com.riyadm.openacr.util.Secrets
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

class Backups(private val ctx: Context) {
    class Progress(val target: String, val done: Int, val total: Int)
    val progress = MutableStateFlow<Progress?>(null)

    suspend fun save(t: Target, config: JSONObject): Long = Graph.db.misc().save(t.copy(config = Secrets.seal(config.toString()))).let { if (it > 0) it else t.id }
    fun config(t: Target): JSONObject = runCatching { JSONObject(Secrets.open(t.config)) }.getOrDefault(JSONObject())

    private fun open(t: Target): Provider = provider(ctx, Type.of(t.type), config(t)) { c -> kotlinx.coroutines.runBlocking { Graph.db.misc().target(t.id)?.let { save(it, c) } } }

    suspend fun test(type: Type, config: JSONObject): JSONObject = withContext(Dispatchers.IO) { var c = config; provider(ctx, type, config) { c = it }.use { it.test() }; c }

    /** Copies new recordings soon, as soon as the network the user allows is there. */
    fun enqueue(now: Boolean = false) {
        val net = when { now -> NetworkType.CONNECTED; Graph.prefs.backupCellular.value -> NetworkType.CONNECTED; else -> NetworkType.UNMETERED }
        val r = OneTimeWorkRequestBuilder<BackupWorker>().setConstraints(Constraints(requiredNetworkType = net, requiresBatteryNotLow = !now)).setInitialDelay(if (now) 0 else 20, TimeUnit.SECONDS).build()
        WorkManager.getInstance(ctx).enqueueUniqueWork("backup", if (now) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.APPEND_OR_REPLACE, r)
    }

    fun cancel() { WorkManager.getInstance(ctx).cancelUniqueWork("backup") }

    private fun remoteName(r: Recording): String {
        if (!Graph.prefs.backupDateFirst.value) return r.fileName
        val stamp = SimpleDateFormat("yyyy-MM-dd HH-mm-ss", Locale.ROOT).format(Date(r.startedAt))
        return if (r.fileName.startsWith(stamp.take(10))) r.fileName else "$stamp ${r.fileName}"
    }

    /** @return false when some target failed and should be tried again */
    suspend fun run(onStep: suspend (Progress) -> Unit): Boolean = withContext(Dispatchers.IO) {
        val dao = Graph.db.misc()
        val targets = dao.activeTargets()
        val pass = Graph.prefs.backupPassphrase.value.takeIf { Graph.prefs.backupEncrypt.value && it.isNotEmpty() }?.let { Secrets.open(it) }
        var ok = true
        for (t in targets) {
            var error: String? = null
            try {
                open(t).use { p ->
                    var done = 0
                    val skipped = HashSet<Long>()
                    while (true) {
                        val batch = dao.pending(t.id, t.starredOnly).filter { it.id !in skipped }.ifEmpty { break }
                        for (r in batch) {
                            coroutineContext.ensureActive()
                            Progress(t.title, done, done + batch.size).let { progress.value = it; onStep(it) }
                            if (!Graph.library.store.exists(r.uri)) { skipped += r.id; continue }
                            val temp = File(ctx.cacheDir, "up-${r.id}")
                            try {
                                Graph.library.store.open(r.uri).use { i -> temp.outputStream().use { o -> if (pass != null) Secrets.encrypt(i, o, pass) else i.copyTo(o) } }
                                val folder = if (t.byDate) SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).format(Date(r.startedAt)) else null
                                val remote = p.upload(temp, remoteName(r) + if (pass != null) ".enc" else "", if (pass != null) "application/octet-stream" else r.mime, folder)
                                dao.save(Upload(r.id, t.id, remote, System.currentTimeMillis()))
                                done++
                            } finally { temp.delete() }
                        }
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) {
                error = e.message ?: e.javaClass.simpleName
                ok = false
                Graph.log.add("backup", "${t.title}: $error")
            }
            dao.ran(t.id, System.currentTimeMillis(), error)
        }
        progress.value = null
        if (ok && targets.isNotEmpty() && Graph.prefs.backupDeleteLocal.value) dropLocal(targets)
        ok
    }

    /** Removes files that every active target has. The entries go to the trash, so there is time to change one's mind. */
    private suspend fun dropLocal(targets: List<Target>) {
        val need = targets.filter { !it.starredOnly }.ifEmpty { return }
        val ids = Graph.db.recordings().ids(Filter().ids())
        val gone = ArrayList<Long>()
        for (id in ids) {
            val c = Graph.db.query("SELECT COUNT(*) FROM uploads WHERE recordingId = $id AND targetId IN (${need.joinToString(",") { it.id.toString() }})", null).use { it.moveToFirst(); it.getInt(0) }
            if (c >= need.size) gone += id
        }
        Graph.library.trash(gone)
    }

    /** Brings back recordings that are at the target but no longer on the phone. */
    suspend fun restore(t: Target, onStep: (Int, Int) -> Unit): Int = withContext(Dispatchers.IO) {
        val have = HashSet<String>()
        Graph.db.query("SELECT fileName FROM recordings", null).use { while (it.moveToNext()) have += it.getString(0) }
        val pass = Graph.prefs.backupPassphrase.value.takeIf { it.isNotEmpty() }?.let { Secrets.open(it) }
        var n = 0
        open(t).use { p ->
            val list = p.list().filter { r -> val plain = r.name.removeSuffix(".enc"); plain !in have && plain.drop(20) !in have && plain.substringAfterLast('.').lowercase() in setOf("m4a", "ogg", "amr", "wav", "flac", "mp3", "mp4", "3gp", "aac", "opus") }
            list.forEachIndexed { i, r ->
                coroutineContext.ensureActive()
                onStep(i, list.size)
                val raw = File(ctx.cacheDir, "down-raw")
                val plain = File(ctx.cacheDir, "down-plain")
                try {
                    p.download(r, raw)
                    val enc = r.name.endsWith(".enc")
                    if (enc) raw.inputStream().use { a -> plain.outputStream().use { Secrets.decrypt(a, it, pass ?: throw java.io.IOException(ctx.getString(R.string.need_passphrase))) } }
                    val name = r.name.removeSuffix(".enc")
                    val ext = name.substringAfterLast('.')
                    Graph.library.store.save(if (enc) plain else raw, name.substringBeforeLast('.'), ext, android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext.lowercase()) ?: "audio/$ext").let { s ->
                        val at = com.riyadm.openacr.data.Names.parse(name.substringBeforeLast('.'))
                        val (who, number) = com.riyadm.openacr.data.Names.nameAndNumber(at.who)
                        val len = com.riyadm.openacr.play.Audio.durationMs(ctx, s.uri)
                        Graph.db.recordings().insert(Recording(uri = s.uri, fileName = s.name, kind = at.kind.takeIf { at.at != null } ?: Kind.PHONE, appPackage = at.app, direction = at.direction, number = number, numberKey = com.riyadm.openacr.data.Names.key(number), name = who, sortName = (who ?: number.orEmpty()).lowercase(), startedAt = at.at ?: System.currentTimeMillis(), durationMs = len, sizeBytes = s.size, mime = "audio/*"))
                            .let { id -> if (id > 0) Graph.db.misc().save(Upload(id, t.id, r.id, System.currentTimeMillis())) }
                    }
                    n++
                } finally { raw.delete(); plain.delete() }
            }
        }
        n
    }
}

class BackupWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        if (Graph.db.misc().activeTargets().isEmpty()) return Result.success()
        val ok = Graph.backups.run { p -> runCatching { setForeground(info(p)) } }
        return if (ok) Result.success() else if (runAttemptCount < 5) Result.retry() else Result.failure()
    }

    private fun info(p: Backups.Progress): ForegroundInfo {
        val n: Notification = Notifications.builder(applicationContext, Notifications.WORK).setContentTitle(applicationContext.getString(R.string.backing_up, p.target)).setProgress(p.total, p.done, false).setOngoing(true).setSilent(true)
            .addAction(NotificationCompat.Action(R.drawable.ic_stop, applicationContext.getString(R.string.cancel), WorkManager.getInstance(applicationContext).createCancelPendingIntent(id))).build()
        return if (Build.VERSION.SDK_INT >= 29) ForegroundInfo(Notifications.ID_BACKUP, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) else ForegroundInfo(Notifications.ID_BACKUP, n)
    }
}
