package com.riyadm.openacr.backup

import android.app.Notification
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import android.webkit.MimeTypeMap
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
import com.riyadm.openacr.data.Recording
import com.riyadm.openacr.data.Target
import com.riyadm.openacr.data.Upload
import com.riyadm.openacr.util.Http
import com.riyadm.openacr.util.Notifications
import com.riyadm.openacr.util.Secrets
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

class Backups(private val ctx: Context) {
    class Progress(val target: String, val done: Int, val total: Int)
    val progress = MutableStateFlow<Progress?>(null)
    private val one = Mutex()

    suspend fun save(t: Target, config: JSONObject): Long = Graph.db.misc().save(t.copy(config = Secrets.seal(config.toString()))).let { if (it > 0) it else t.id }
    fun config(t: Target): JSONObject = runCatching { JSONObject(Secrets.open(t.config)) }.getOrDefault(JSONObject())

    private fun open(t: Target): Provider = provider(ctx, Type.of(t.type), config(t)) { c -> kotlinx.coroutines.runBlocking { Graph.db.misc().target(t.id)?.let { save(it, c) } } }

    suspend fun test(type: Type, config: JSONObject): JSONObject = withContext(Dispatchers.IO) { var c = config; provider(ctx, type, config) { c = it }.use { it.test() }; c }

    /** Copies new recordings soon, as soon as the network the user allows is there. */
    fun enqueue(now: Boolean = false, changed: Boolean = false) {
        val net = when { now -> NetworkType.CONNECTED; Graph.prefs.backupCellular.value -> NetworkType.CONNECTED; else -> NetworkType.UNMETERED }
        val r = OneTimeWorkRequestBuilder<BackupWorker>().setConstraints(Constraints(requiredNetworkType = net, requiresBatteryNotLow = !now)).setInitialDelay(if (now) 0 else 20, TimeUnit.SECONDS).build()
        WorkManager.getInstance(ctx).enqueueUniqueWork("backup", if (now || changed) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.APPEND_OR_REPLACE, r)
    }

    fun cancel() { WorkManager.getInstance(ctx).cancelUniqueWork("backup") }

    private fun remoteName(r: Recording) = remoteName(r.fileName, r.startedAt)

    private fun remoteName(file: String, at: Long): String {
        if (!Graph.prefs.backupDateFirst.value) return file
        val stamp = SimpleDateFormat("yyyy-MM-dd HH-mm-ss", Locale.ROOT).format(Date(at))
        return if (file.startsWith(stamp.take(10))) file else "$stamp $file"
    }

    /** [again] is false when all that went wrong were single files that would fail next time too. */
    private class Report(val error: String?, val again: Boolean = false)

    /** @return false when some target failed and should be tried again */
    suspend fun run(onStep: suspend (Progress) -> Unit): Boolean = one.withLock {
        withContext(Dispatchers.IO) {
            val dao = Graph.db.misc()
            val targets = dao.activeTargets()
            val copied = HashSet<Long>()
            var ok = true
            try {
                val pass = if (!Graph.prefs.backupEncrypt.value) null else runCatching { Secrets.open(Graph.prefs.backupPassphrase.value) }.getOrNull()?.ifEmpty { null }
                    // Never falls back to plain files: after moving to a new phone the switch is on, but the passphrase is gone.
                    ?: run { targets.forEach { dao.ran(it.id, System.currentTimeMillis(), ctx.getString(R.string.need_passphrase_backup)) }; return@withContext true }
                for (t in targets) {
                    val r = copy(t, pass, copied, onStep)
                    if (r.again) ok = false
                    if (r.error != null) { Graph.log.add("backup", "${t.title}: ${r.error}") }
                    dao.ran(t.id, System.currentTimeMillis(), r.error)
                }
            } finally {
                progress.value = null
                // Also when the Wi-Fi went away half way.
                if (Graph.prefs.backupDeleteLocal.value && copied.isNotEmpty()) withContext(NonCancellable) { dropLocal(targets, copied) }
            }
            ok
        }
    }

    private suspend fun copy(t: Target, pass: String?, copied: MutableSet<Long>, onStep: suspend (Progress) -> Unit): Report {
        val dao = Graph.db.misc()
        var done = 0
        val total = dao.pendingCount(t.id, t.starredOnly)
        var trouble: String? = null
        var failed = 0
        var refused = 0
        try {
            stoppable(open(t)) { p ->
                var at = 0L
                var id = 0L
                while (true) {
                    val batch = dao.pending(t.id, t.starredOnly, at, id).ifEmpty { break }
                    for (r in batch) {
                        coroutineContext.ensureActive()
                        at = r.startedAt; id = r.id
                        Progress(t.title, done + failed, maxOf(total, done + failed + 1)).let { progress.value = it; onStep(it) }
                        // A missing or refused file must not hold up all the others.
                        try { dao.save(Upload(r.id, t.id, send(p, r, t, pass), System.currentTimeMillis())); copied += r.id; done++ } catch (e: FileProblem) { trouble = e.message; failed++; if (e.byServer) refused++ }
                    }
                }
            }
        } catch (e: CancellationException) { throw e } catch (e: Exception) { coroutineContext.ensureActive(); return Report(e.message ?: e.javaClass.simpleName, true) }
        // A place that takes nothing at all is out of order, whatever it says about each file.
        return Report(trouble?.let { if (failed > 1) "$it (+${failed - 1})" else it }, refused >= 3 && done == 0)
    }

    private fun send(p: Provider, r: Recording, t: Target, pass: String?): String {
        val temp = File(ctx.cacheDir, "up-${r.id}-${System.nanoTime()}")
        try {
            try {
                Graph.library.store.open(r.uri).use { i -> temp.outputStream().use { o -> if (pass != null) Secrets.encrypt(i, o, pass) else i.copyTo(o) } }
            } catch (_: java.io.FileNotFoundException) { throw FileProblem(ctx.getString(R.string.file_missing, r.fileName)) } catch (e: SecurityException) { throw FileProblem("${r.fileName}: ${e.message}") }
            val folder = if (t.byDate) SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).format(Date(r.startedAt)) else null
            return try { p.upload(temp, remoteName(r) + if (pass != null) ".enc" else "", if (pass != null) "application/octet-stream" else r.mime, folder) }
            catch (e: Http.Failed) { if (e.code == 400 || e.code == 413 || e.code == 415 || e.code == 422) throw FileProblem("${r.fileName}: ${e.message}", true) else throw e }
        } finally { temp.delete() }
    }

    /** Network calls block their thread. When the work is stopped, the connection is cut so it ends at once. */
    private suspend fun <T> stoppable(p: Provider, block: suspend (Provider) -> T): T {
        var done = false
        return coroutineScope {
            val guard = launch(start = CoroutineStart.UNDISPATCHED) { try { awaitCancellation() } finally { if (!done) { Http.transfer.dispatcher.cancelAll(); runCatching { p.close() } } } }
            try { withContext(Dispatchers.IO) { p.use { block(it) } } } finally { done = coroutineContext.isActive; guard.cancel() }
        }
    }

    /** Removes files that just reached every place that keeps full copies. They wait in the trash, so there is time to change one's mind. */
    private suspend fun dropLocal(targets: List<Target>, copied: Set<Long>) {
        // A mail that was accepted can still bounce, so a mailbox does not count as a safe copy.
        val need = targets.filter { !it.starredOnly && it.type != Type.EMAIL.id }.map { it.id }.ifEmpty { return }
        // What was brought back from a backup is wanted on the phone.
        val gone = copied.filter { id -> need.all { t -> Graph.db.misc().isCopied(id, t) } && !Graph.db.misc().isRestored(id) }
        Graph.library.trash(gone)
    }

    /** Brings back recordings that are at the target but no longer on the phone. */
    suspend fun restore(t: Target, onStep: (Int, Int) -> Unit): Int = one.withLock {
        withContext(Dispatchers.IO) {
            val have = Graph.db.misc().remotes(t.id).toHashSet()
            val names = HashSet<String>()
            Graph.db.query("SELECT fileName, startedAt FROM recordings", null).use { while (it.moveToNext()) names += remoteName(it.getString(0), it.getLong(1)) }
            val pass = runCatching { Secrets.open(Graph.prefs.backupPassphrase.value) }.getOrNull()?.ifEmpty { null }
            var n = 0
            var failed = 0
            var trouble = ""
            val since = Graph.db.recordings().newestId()
            stoppable(open(t)) { p ->
                val list = p.list().filter { r -> val plain = r.name.removeSuffix(".enc"); r.id !in have && plain !in names && plain.substringAfterLast('.').lowercase() in SOUND }
                if (pass == null && list.isNotEmpty() && list.all { it.name.endsWith(".enc") }) throw IOException(ctx.getString(R.string.need_passphrase))
                list.forEachIndexed { i, r ->
                    coroutineContext.ensureActive()
                    onStep(i, list.size)
                    // One damaged file, or one with an older passphrase, is skipped.
                    try { bring(p, r, t, pass); n++ } catch (e: CancellationException) { throw e } catch (e: Exception) { coroutineContext.ensureActive(); failed++; trouble = "${r.name}: ${e.message}" }
                }
            }
            if (n > 0) knownElsewhere(t, since)
            if (failed > 0) Graph.log.add("backup", "${t.title}: $failed files could not be restored. $trouble")
            if (n == 0 && failed > 0) throw IOException(trouble)
            n
        }
    }

    private suspend fun bring(p: Provider, r: Remote, t: Target, pass: String?) {
        val raw = File.createTempFile("down", null, ctx.cacheDir)
        val plain = File.createTempFile("down", null, ctx.cacheDir)
        try {
            p.download(r, raw)
            val enc = r.name.endsWith(".enc")
            if (enc) raw.inputStream().buffered().use { a -> plain.outputStream().use { Secrets.decrypt(a, it, pass ?: throw IOException(ctx.getString(R.string.need_passphrase))) } }
            val name = r.name.removeSuffix(".enc")
            val ext = name.substringAfterLast('.')
            val s = Graph.library.store.save(if (enc) plain else raw, name.substringBeforeLast('.'), ext, MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext.lowercase()) ?: "audio/$ext")
            val id = Graph.db.recordings().insert(Graph.library.describe(s))
            if (id > 0) Graph.db.misc().save(Upload(id, t.id, r.id, RESTORED))
        } finally { raw.delete(); plain.delete() }
    }

    /** Restored recordings are usually at the other backups too. Without this they would be copied there a second time. */
    private suspend fun knownElsewhere(from: Target, since: Long) {
        val back = ArrayList<Pair<Long, String>>()
        Graph.db.query("SELECT id, fileName, startedAt FROM recordings WHERE id > $since", null).use { while (it.moveToNext()) back += it.getLong(0) to remoteName(it.getString(1), it.getLong(2)) }
        for (t in Graph.db.misc().activeTargets()) if (t.id != from.id && t.type != Type.EMAIL.id) runCatching {
            val there = stoppable(open(t)) { p -> p.list().associate { it.name.removeSuffix(".enc") to it.id } }
            for ((id, name) in back) there[name]?.let { Graph.db.misc().save(Upload(id, t.id, it, RESTORED)) }
        }.onFailure { coroutineContext.ensureActive(); android.util.Log.w("OpenACR", "list ${t.title}", it) }
    }

    /** Changes the address or the sign-in. Another server or account has none of the copies yet. */
    suspend fun change(t: Target, config: JSONObject) {
        // A run that is still copying to the old place would write down its copies as if they were at the new one.
        cancel()
        one.withLock { replace(t, config) }
    }

    private suspend fun replace(t: Target, config: JSONObject) {
        val old = config(t)
        if (listOf("url", "host", "port", "user", "path", "to", "account").any { old.optString(it) != config.optString(it) }) Graph.db.misc().forgetUploads(t.id)
        save(t.copy(lastError = null), config)
    }

    private companion object { /** Stands where the time of the upload would be. */ const val RESTORED = 0L; val SOUND = setOf("m4a", "ogg", "amr", "wav", "flac", "mp3", "mp4", "3gp", "aac", "opus") }
}

class BackupWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        if (Graph.db.misc().activeTargets().isEmpty()) return Result.success()
        val ok = Graph.backups.run { p -> runCatching { setForeground(info(p)) } }
        if (ok) { Notifications.cancel(applicationContext, Notifications.ID_BACKUP_TROUBLE); return Result.success() }
        if (runAttemptCount < 5) return Result.retry()
        // Sign-ins expire and passwords change. Nobody looks at the backup page to find that out.
        val bad = Graph.db.misc().activeTargets().filter { it.lastError != null }
        if (bad.isNotEmpty()) Notifications.show(applicationContext, Notifications.ID_BACKUP_TROUBLE, Notifications.builder(applicationContext, Notifications.ATTENTION).setContentTitle(applicationContext.getString(R.string.backup_paused, bad.joinToString { it.title })).setContentText(bad.first().lastError).setAutoCancel(true).setContentIntent(Notifications.open(applicationContext, "s/backup")).build())
        return Result.failure()
    }

    private fun info(p: Backups.Progress): ForegroundInfo {
        val n: Notification = Notifications.builder(applicationContext, Notifications.WORK).setContentTitle(applicationContext.getString(R.string.backing_up, p.target)).setProgress(p.total, p.done, false).setOngoing(true).setSilent(true)
            .addAction(NotificationCompat.Action(R.drawable.ic_stop, applicationContext.getString(R.string.cancel), WorkManager.getInstance(applicationContext).createCancelPendingIntent(id))).build()
        return if (Build.VERSION.SDK_INT >= 29) ForegroundInfo(Notifications.ID_BACKUP, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) else ForegroundInfo(Notifications.ID_BACKUP, n)
    }
}
