package com.riyadm.openacr.data

import android.content.ContentUris
import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaScannerConnection
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.util.JsonReader
import android.util.JsonWriter
import androidx.core.net.toUri
import androidx.room.withTransaction
import com.riyadm.openacr.Graph
import com.riyadm.openacr.detect.CallInfo
import com.riyadm.openacr.detect.VoipApps
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/** Everything that happens to recordings after they exist. */
class Library(private val ctx: Context) {
    val store = Store(ctx)
    private val dao get() = Graph.db.recordings()
    private val misc get() = Graph.db.misc()
    private val prefs get() = Graph.prefs

    /** Fills in what only becomes known after a call: the number, the name, the direction and the SIM card. */
    suspend fun complete(info: CallInfo, durationMs: Long): CallInfo {
        var i = info
        if (i.kind == Kind.PHONE) {
            var log = Graph.contacts.logged(i.startedAt, i.logAfter)
            // The phone writes its call log a moment after hanging up.
            if (log == null && System.currentTimeMillis() - i.startedAt - durationMs < 15_000) repeat(4) { if (log == null) { delay(700); log = Graph.contacts.logged(i.startedAt, i.logAfter) } }
            log?.let { l ->
                val same = i.number == null || Names.key(i.number) == Names.key(l.number)
                if (same) i = i.copy(number = i.number ?: l.number, name = i.name ?: l.name, direction = if (l.direction != Direction.UNKNOWN) l.direction else i.direction, sim = i.sim ?: l.sim)
            }
        }
        Graph.contacts.find(i.number)?.name?.let { i = i.copy(name = it) }
        return i
    }

    suspend fun publish(file: File, draft: Recording, ext: String, marksMs: List<Long>, recovered: Boolean, outline: Pair<ByteArray, Int>? = null): Recording = withContext(Dispatchers.IO) {
        val saved = store.save(file, Names.file(prefs.nameTemplate.value, draft, VoipApps.label(ctx, draft.appPackage)), ext, draft.mime)
        val rule = draft.numberKey?.let { misc.rule(it) }
        val place = if (draft.kind != Kind.MIC || prefs.geotag.value) Graph.geo.take(draft.startedAt) else null
        val tooShort = !recovered && draft.kind != Kind.MIC && prefs.minSeconds.value > 0 && draft.durationMs < prefs.minSeconds.value * 1000L
        val r = draft.copy(
            uri = saved.uri, fileName = saved.name, sizeBytes = saved.size, starred = rule?.star == true, lat = place?.lat, lon = place?.lon, address = place?.address,
            deletedAt = if (tooShort) System.currentTimeMillis() else 0,
        )
        val id = dao.insert(r)
        if (id > 0 && outline != null) dao.save(Outline(id, outline.second, outline.first))
        if (marksMs.isNotEmpty()) dao.marks(marksMs.map { Mark(recordingId = id, posMs = it) })
        r.copy(id = id)
    }

    suspend fun trash(ids: List<Long>) = ids.chunked(500).forEach { dao.trash(it, System.currentTimeMillis()) }
    suspend fun restore(ids: List<Long>) = ids.chunked(500).forEach { dao.trash(it, 0) }

    /** Deletes files for good. Entries whose file could not be removed stay, so nothing gets lost from view. */
    suspend fun erase(ids: List<Long>): List<Long> = withContext(Dispatchers.IO) {
        val stuck = ArrayList<Long>()
        for (part in ids.chunked(200)) {
            val (gone, left) = dao.getAll(part).partition { store.delete(it.uri) }
            dao.delete(gone.map { it.id })
            stuck += left.map { it.id }
        }
        stuck
    }

    /** Files of an earlier installation belong to nobody. Android deletes them after asking the user, given these addresses. */
    suspend fun mediaUris(ids: List<Long>): List<Uri> = withContext(Dispatchers.IO) {
        val out = ArrayList<Uri>()
        for (r in ids.chunked(200).flatMap { dao.getAll(it) }) {
            val path = r.uri.toUri().takeIf { it.scheme == "file" }?.path ?: continue
            val media = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
            @Suppress("DEPRECATION")
            runCatching { ctx.contentResolver.query(media, arrayOf(MediaStore.Audio.Media._ID), "${MediaStore.Audio.Media.DATA} = ?", arrayOf(path), null)?.use { if (it.moveToFirst()) out += ContentUris.withAppendedId(media, it.getLong(0)) } }
        }
        out
    }

    // Long jobs go on when their screen is left.

    class Job(val done: Int, val total: Int)
    val job = MutableStateFlow<Job?>(null)

    /** Runs one long job at a time and passes its result, or the error, to [say]. */
    fun work(say: (String) -> Unit, block: suspend ((Int, Int) -> Unit) -> String) {
        if (!job.compareAndSet(null, Job(0, 0))) return say(ctx.getString(com.riyadm.openacr.R.string.busy))
        Graph.scope.launch { val m = try { block { a, b -> job.value = Job(a, b) } } catch (e: Exception) { e.message ?: e.javaClass.simpleName } catch (_: OutOfMemoryError) { ctx.getString(com.riyadm.openacr.R.string.no_space) } finally { job.value = null }; say(m) }
    }

    /** Applies the storage rules the user set: trash, age and total size. Starred recordings are never touched. */
    suspend fun cleanup() = withContext(Dispatchers.IO) {
        val day = 86_400_000L
        val now = System.currentTimeMillis()
        // With a backup set up, only what was already copied may go. Otherwise a week without Wi-Fi would cost recordings.
        val safe: Set<Long>? = if (misc.activeTargets().any { !it.starredOnly && it.type != "email" }) misc.copied().toHashSet() else null
        fun ok(id: Long) = safe == null || id in safe
        prefs.cleanupDays.value.takeIf { it > 0 }?.let { trash(dao.olderThan(now - it * day).filter(::ok)) }
        val max = prefs.maxSizeMb.value * 1_000_000L
        if (max > 0) {
            var over = Graph.db.query("SELECT COALESCE(SUM(sizeBytes),0) FROM recordings WHERE deletedAt = 0", null).use { it.moveToFirst(); it.getLong(0) } - max
            var at = 0L
            while (over > 0) {
                val old = dao.oldest(at).ifEmpty { break }
                val pick = ArrayList<Long>()
                for (r in old) { if (over <= 0) break; at = r.startedAt; if (ok(r.id)) { pick += r.id; over -= r.sizeBytes } }
                trash(pick)
            }
        }
        erase(dao.trashedBefore(now - prefs.trashDays.value.coerceAtLeast(0) * day))
    }

    suspend fun setCaller(id: Long, number: String?, name: String?) {
        val n = number?.ifBlank { null }
        val real = name?.ifBlank { null } ?: Graph.contacts.find(n)?.name
        dao.caller(id, n, Names.key(n), real, (real ?: n.orEmpty()).lowercase())
    }

    // Finding recordings that are not in the library yet

    data class Found(val uri: String, val name: String, val size: Long, val modified: Long)

    private val audio = setOf("m4a", "mp4", "aac", "amr", "3gp", "ogg", "opus", "wav", "flac", "mp3")

    private fun walk(tree: Uri, docId: String, out: MutableList<Found>, notes: MutableMap<String, Uri>, depth: Int) {
        if (depth > 5) return
        val dirs = ArrayList<String>()
        ctx.contentResolver.query(
            DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId),
            arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_SIZE, DocumentsContract.Document.COLUMN_LAST_MODIFIED), null, null, null,
        )?.use { c ->
            while (c.moveToNext()) {
                val id = c.getString(0)
                val name = c.getString(1) ?: continue
                val uri = DocumentsContract.buildDocumentUriUsingTree(tree, id)
                if (c.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR) dirs += id
                else if (name.endsWith(".json")) notes[name.removeSuffix(".json")] = uri
                else if (name.substringAfterLast('.', "").lowercase() in audio) out += Found(uri.toString(), name, c.getLong(3), c.getLong(4))
            }
        }
        dirs.forEach { walk(tree, it, out, notes, depth + 1) }
    }

    /** Adds the recordings of a folder, including a Cube ACR one with its stars, notes and marks. Files stay where they are. */
    suspend fun importFolder(tree: Uri, progress: (Int, Int) -> Unit): Int = withContext(Dispatchers.IO) {
        val found = ArrayList<Found>()
        val notes = HashMap<String, Uri>()
        walk(tree, DocumentsContract.getTreeDocumentId(tree), found, notes, 0)
        add(found, progress) { base -> notes[base]?.let { u -> runCatching { JSONObject(ctx.contentResolver.openInputStream(u)!!.use { it.readBytes().decodeToString() }) }.getOrNull() } }
    }

    /** Looks for recordings of an earlier installation in the standard folder. */
    suspend fun rescan(progress: (Int, Int) -> Unit = { _, _ -> }): Int = withContext(Dispatchers.IO) {
        // Android only shows an app the files it has catalogued. Some that were copied here by a computer are not yet.
        val listed = CompletableDeferred<Unit>()
        MediaScannerConnection.scanFile(ctx, arrayOf(store.standard.path), null) { _, _ -> listed.complete(Unit) }
        withTimeoutOrNull(15_000) { listed.await() }
        val files = store.standard.listFiles { f -> f.isFile && f.extension.lowercase() in audio }.orEmpty()
        add(files.map { Found(it.toUri().toString(), it.name, it.length(), it.lastModified()) }, progress) { null }
    }

    private suspend fun add(found: List<Found>, progress: (Int, Int) -> Unit, extra: (String) -> JSONObject?): Int {
        val known = dao.uris().toHashSet()
        // The same file has another address when it is reached through another folder.
        Graph.db.query("SELECT fileName, sizeBytes FROM recordings", null).use { while (it.moveToNext()) known += "${it.getString(0)}|${it.getLong(1)}" }
        val fresh = found.filter { it.uri !in known && "${it.name}|${it.size}" !in known && it.size > 0 }
        var done = 0
        var added = 0
        for (part in fresh.chunked(50)) {
            val rows = part.map { f -> describe(f, extra(f.name.substringBeforeLast('.'))) }
            Graph.db.withTransaction {
                val ids = dao.insertAll(rows.map { it.first })
                ids.forEachIndexed { i, id -> if (id > 0) { added++; if (rows[i].second.isNotEmpty()) dao.marks(rows[i].second.map { Mark(recordingId = id, posMs = it) }) } }
            }
            done += part.size
            progress(done, fresh.size)
        }
        return added
    }

    /** Makes an entry for a file that came back from a backup, from its name and content. */
    suspend fun describe(s: Store.Saved): Recording = describe(Found(s.uri, s.name, s.size, System.currentTimeMillis()), null).first

    private suspend fun describe(f: Found, cube: JSONObject?): Pair<Recording, List<Long>> {
        val base = f.name.substringBeforeLast('.')
        val p = Names.parse(base)
        val who = cube?.optString("callee")?.ifBlank { null } ?: p.who
        val (n, num) = Names.nameAndNumber(who)
        val name = Graph.contacts.find(num)?.name ?: n
        var length = 0L
        var mime: String? = null
        var channels = 1
        // Two channels only mean two sides in files this app wrote.
        if (cube == null && p.at != null && !base.contains('_')) runCatching { val x = MediaExtractor(); try { store.descriptor(f.uri).use { x.setDataSource(it.fileDescriptor) }; channels = x.getTrackFormat(0).getInteger(MediaFormat.KEY_CHANNEL_COUNT) } finally { x.release() } }
        val m = MediaMetadataRetriever()
        runCatching {
            store.descriptor(f.uri).use { m.setDataSource(it.fileDescriptor) }
            length = m.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0
            mime = m.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE)
        }
        runCatching { m.release() }
        val marks = cube?.opt("tlm")?.toString().orEmpty().let { t -> Regex("\\d+").findAll(t).mapNotNull { it.value.toLongOrNull() }.toList() }
        val loc = cube?.optString("loc").orEmpty().split(',', ';').mapNotNull { it.trim().toDoubleOrNull() }
        val r = Recording(
            uri = f.uri, fileName = f.name, kind = p.kind, appPackage = p.app,
            direction = when (cube?.optString("direction")?.lowercase()) { "in", "incoming" -> Direction.IN; "out", "outgoing" -> Direction.OUT; else -> p.direction },
            number = num, numberKey = Names.key(num), name = name, sortName = (name ?: num.orEmpty()).lowercase(), startedAt = p.at?.takeIf { it > 0 } ?: f.modified, durationMs = length, sizeBytes = f.size, channels = channels,
            mime = mime ?: "audio/*", starred = cube?.optString("starred") == "true", note = cube?.optString("comment")?.ifBlank { null }, address = cube?.optString("addr")?.ifBlank { null },
            lat = loc.getOrNull(0)?.takeIf { loc.size == 2 }, lon = loc.getOrNull(1)?.takeIf { loc.size == 2 },
        )
        return r to marks
    }

    // Moving to another phone

    /** Settings, caller rules and everything known about each recording, without the audio. Written piece by piece, whatever the size. */
    suspend fun exportData(to: Uri, progress: (Int, Int) -> Unit) = withContext(Dispatchers.IO) {
        val ids = dao.ids(Filter().ids())
        val out = ctx.contentResolver.openOutputStream(to, "wt") ?: throw IOException("Cannot write there")
        JsonWriter(GZIPOutputStream(out).bufferedWriter()).use { w ->
            fun JsonWriter.maybe(k: String, v: String?) { if (v != null) name(k).value(v) }
            w.beginObject().name("openacr").value(1)
            w.name("settings").value(prefs.export().toString())
            w.name("rules").beginArray()
            for (r in misc.allRules()) { w.beginObject().name("number").value(r.number); w.maybe("name", r.name); w.name("record").value(r.record.name).name("star").value(r.star).endObject() }
            w.endArray().name("recordings").beginArray()
            var n = 0
            for (part in ids.chunked(200)) {
                for (r in dao.getAll(part)) {
                    w.beginObject().name("file").value(r.fileName).name("at").value(r.startedAt).name("kind").value(r.kind.name).name("dir").value(r.direction.name).name("star").value(r.starred).name("ch").value(r.channels.toLong())
                    w.maybe("app", r.appPackage); w.maybe("number", r.number); w.maybe("name", r.name); w.maybe("note", r.note); w.maybe("sim", r.sim); w.maybe("address", r.address)
                    if (r.lat != null && r.lon != null) w.name("lat").value(r.lat).name("lon").value(r.lon)
                    w.name("marks").beginArray()
                    for (m in dao.marksOf(r.id)) w.beginArray().value(m.posMs).value(m.label).endArray()
                    w.endArray()
                    if (r.transcribed) { w.name("lines").beginArray(); for (l in dao.linesOf(r.id)) w.beginArray().value(l.startMs).value(l.endMs).value(l.side.toLong()).value(l.text).endArray(); w.endArray() }
                    w.endObject()
                }
                n += part.size
                progress(n, ids.size)
            }
            w.endArray().endObject()
        }
    }

    suspend fun importData(from: Uri, progress: (Int, Int) -> Unit): Int = withContext(Dispatchers.IO) {
        val byFile = HashMap<String, Long>()
        Graph.db.query("SELECT fileName, id FROM recordings", null).use { while (it.moveToNext()) byFile[it.getString(0)] = it.getLong(1) }
        val input = ctx.contentResolver.openInputStream(from) ?: throw IOException("Cannot read this file")
        var n = 0
        val reader = try { JsonReader(GZIPInputStream(input).bufferedReader()) } catch (_: IOException) { throw IOException(ctx.getString(com.riyadm.openacr.R.string.not_our_file)) }
        reader.use { j ->
            var ours = false
            j.beginObject()
            while (j.hasNext()) when (j.nextName()) {
                "openacr" -> ours = j.nextInt() == 1
                "settings" -> { if (!ours) throw IOException(ctx.getString(com.riyadm.openacr.R.string.not_our_file)); prefs.import(JSONObject(j.nextString())) }
                "rules" -> { j.beginArray(); while (j.hasNext()) readRule(j)?.let { misc.save(it) }; j.endArray() }
                "recordings" -> { j.beginArray(); while (j.hasNext()) if (readRecording(j, byFile)) { n++; if (n % 100 == 0) progress(n, byFile.size) }; j.endArray() }
                else -> j.skipValue()
            }
            j.endObject()
        }
        n
    }

    private fun readRule(j: JsonReader): Rule? {
        var number = ""; var name: String? = null; var mode = RuleMode.DEFAULT; var star = false
        j.beginObject()
        while (j.hasNext()) when (j.nextName()) { "number" -> number = j.nextString(); "name" -> name = j.nextString(); "record" -> { val m = j.nextString(); mode = RuleMode.entries.firstOrNull { it.name == m } ?: RuleMode.DEFAULT }; "star" -> star = j.nextBoolean(); else -> j.skipValue() }
        j.endObject()
        return Names.key(number)?.let { Rule(it, number, name, mode, star) }
    }

    private suspend fun readRecording(j: JsonReader, byFile: Map<String, Long>): Boolean {
        val s = HashMap<String, String>()
        var at = 0L; var star = false; var ch = 1; var lat: Double? = null; var lon: Double? = null
        val marks = ArrayList<Pair<Long, String>>()
        var lines: ArrayList<Line>? = null
        j.beginObject()
        while (j.hasNext()) when (val k = j.nextName()) {
            "at" -> at = j.nextLong(); "star" -> star = j.nextBoolean(); "ch" -> ch = j.nextInt(); "lat" -> lat = j.nextDouble(); "lon" -> lon = j.nextDouble()
            "marks" -> { j.beginArray(); while (j.hasNext()) { j.beginArray(); marks += j.nextLong() to j.nextString(); j.endArray() }; j.endArray() }
            "lines" -> { val l = ArrayList<Line>(); j.beginArray(); while (j.hasNext()) { j.beginArray(); l += Line(recordingId = 0, startMs = j.nextLong(), endMs = j.nextLong(), side = j.nextInt(), text = j.nextString()); j.endArray() }; j.endArray(); lines = l }
            "file", "kind", "dir", "app", "number", "name", "note", "sim", "address" -> s[k] = j.nextString()
            else -> j.skipValue()
        }
        j.endObject()
        val r = dao.get(byFile[s["file"]] ?: return false) ?: return false
        dao.update(r.copy(
            startedAt = at.takeIf { it > 0 } ?: r.startedAt, kind = Kind.entries.firstOrNull { it.name == s["kind"] } ?: r.kind, direction = Direction.entries.firstOrNull { it.name == s["dir"] } ?: r.direction, appPackage = s["app"],
            number = s["number"], numberKey = Names.key(s["number"]), name = s["name"], sortName = (s["name"] ?: s["number"].orEmpty()).lowercase(), starred = star, note = s["note"], sim = s["sim"], address = s["address"], lat = lat, lon = lon, channels = ch.coerceIn(1, 2),
        ))
        if (marks.isNotEmpty() && dao.marksOf(r.id).isEmpty()) dao.marks(marks.map { Mark(recordingId = r.id, posMs = it.first, label = it.second) })
        lines?.let { l -> dao.transcript(r.id, l.map { it.copy(recordingId = r.id) }) }
        return true
    }

    /** Keeps names in step with the address book. */
    suspend fun refreshNames() = withContext(Dispatchers.IO) {
        if (!Graph.contacts.allowed) return@withContext
        Graph.contacts.forget()
        Graph.db.query("SELECT DISTINCT numberKey, number FROM recordings WHERE numberKey IS NOT NULL", null).use { c ->
            while (c.moveToNext()) { val key = c.getString(0); val name = Graph.contacts.find(c.getString(1))?.name ?: continue; dao.rename(key, name, name.lowercase()) }
        }
    }

    /** Moves every recording to the folder chosen now. A file is only removed after its copy was checked. */
    suspend fun moveAll(progress: (Int, Int) -> Unit): Int = withContext(Dispatchers.IO) {
        val ids = dao.ids(Filter().ids())
        var moved = 0
        ids.forEachIndexed { i, id ->
            val r = dao.get(id) ?: return@forEachIndexed
            if (!isAtTarget(r.uri)) runCatching {
                val temp = File(ctx.cacheDir, "move-$id")
                try {
                    store.open(r.uri).use { a -> temp.outputStream().use { a.copyTo(it) } }
                    val s = store.save(temp, r.fileName.substringBeforeLast('.'), r.fileName.substringAfterLast('.', "m4a"), r.mime, onlyThere = true)
                    dao.update(r.copy(uri = s.uri, fileName = s.name, sizeBytes = s.size))
                    store.delete(r.uri)
                    moved++
                } finally { temp.delete() }
            }.onFailure { Graph.log.add("storage", "Could not move ${r.fileName}: ${it.message}", id) }
            progress(i + 1, ids.size)
        }
        moved
    }

    private fun isAtTarget(uri: String): Boolean {
        val f = prefs.folder.value
        return if (f.isEmpty()) uri.startsWith(store.standard.toUri().toString()) else uri.startsWith("content://") && runCatching { DocumentsContract.getTreeDocumentId(uri.toUri()) == DocumentsContract.getTreeDocumentId(f.toUri()) }.getOrDefault(false)
    }
}
