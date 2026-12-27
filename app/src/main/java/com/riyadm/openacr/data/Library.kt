package com.riyadm.openacr.data

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.DocumentsContract
import androidx.core.net.toUri
import androidx.room.withTransaction
import com.riyadm.openacr.Graph
import com.riyadm.openacr.detect.CallInfo
import com.riyadm.openacr.detect.VoipApps
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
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
            var log = Graph.contacts.logged(i.startedAt)
            // The phone writes its call log a moment after hanging up.
            if (log == null && System.currentTimeMillis() - i.startedAt - durationMs < 15_000) repeat(4) { if (log == null) { delay(700); log = Graph.contacts.logged(i.startedAt) } }
            log?.let { l ->
                val same = i.number == null || Names.key(i.number) == Names.key(l.number)
                if (same) i = i.copy(number = i.number ?: l.number, name = i.name ?: l.name, direction = if (l.direction != Direction.UNKNOWN) l.direction else i.direction, sim = i.sim ?: l.sim)
            }
        }
        Graph.contacts.find(i.number)?.name?.let { i = i.copy(name = it) }
        return i
    }

    suspend fun publish(file: File, draft: Recording, ext: String, marksMs: List<Long>, recovered: Boolean): Recording = withContext(Dispatchers.IO) {
        val saved = store.save(file, Names.file(prefs.nameTemplate.value, draft, VoipApps.label(ctx, draft.appPackage)), ext, draft.mime)
        val rule = draft.numberKey?.let { misc.rule(it) }
        val place = if (draft.kind != Kind.MIC || prefs.geotag.value) Graph.geo.take(draft.startedAt) else null
        val tooShort = !recovered && draft.kind != Kind.MIC && prefs.minSeconds.value > 0 && draft.durationMs < prefs.minSeconds.value * 1000L
        val r = draft.copy(
            uri = saved.uri, fileName = saved.name, sizeBytes = saved.size, starred = rule?.star == true, lat = place?.lat, lon = place?.lon, address = place?.address,
            deletedAt = if (tooShort) System.currentTimeMillis() else 0,
        )
        val id = dao.insert(r)
        if (marksMs.isNotEmpty()) dao.marks(marksMs.map { Mark(recordingId = id, posMs = it) })
        r.copy(id = id)
    }

    suspend fun trash(ids: List<Long>) = ids.chunked(500).forEach { dao.trash(it, System.currentTimeMillis()) }
    suspend fun restore(ids: List<Long>) = ids.chunked(500).forEach { dao.trash(it, 0) }

    /** Deletes files for good. Entries whose file could not be removed stay, so nothing gets lost from view. */
    suspend fun erase(ids: List<Long>): Int = withContext(Dispatchers.IO) {
        var failed = 0
        for (part in ids.chunked(200)) {
            val gone = dao.getAll(part).filter { store.delete(it.uri).also { ok -> if (!ok) failed++ } }.map { it.id }
            dao.delete(gone)
        }
        failed
    }

    /** Applies the storage rules the user set: trash, age and total size. Starred recordings are never touched. */
    suspend fun cleanup() = withContext(Dispatchers.IO) {
        val day = 86_400_000L
        val now = System.currentTimeMillis()
        prefs.cleanupDays.value.takeIf { it > 0 }?.let { trash(dao.olderThan(now - it * day)) }
        val max = prefs.maxSizeMb.value * 1_000_000L
        if (max > 0) {
            var over = Graph.db.query("SELECT COALESCE(SUM(sizeBytes),0) FROM recordings WHERE deletedAt = 0", null).use { it.moveToFirst(); it.getLong(0) } - max
            while (over > 0) {
                val old = dao.oldest().ifEmpty { break }
                val pick = ArrayList<Long>()
                for (r in old) { if (over <= 0) break; pick += r.id; over -= r.sizeBytes }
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
        val files = store.standard.listFiles { f -> f.isFile && f.extension.lowercase() in audio }.orEmpty()
        add(files.map { Found(it.toUri().toString(), it.name, it.length(), it.lastModified()) }, progress) { null }
    }

    private suspend fun add(found: List<Found>, progress: (Int, Int) -> Unit, extra: (String) -> JSONObject?): Int {
        val known = dao.uris().toHashSet()
        val fresh = found.filter { it.uri !in known && it.size > 0 }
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

    private suspend fun describe(f: Found, cube: JSONObject?): Pair<Recording, List<Long>> {
        val base = f.name.substringBeforeLast('.')
        val p = Names.parse(base)
        val who = cube?.optString("callee")?.ifBlank { null } ?: p.who
        val (n, num) = Names.nameAndNumber(who)
        val name = Graph.contacts.find(num)?.name ?: n
        var length = 0L
        var mime: String? = null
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
            number = num, numberKey = Names.key(num), name = name, sortName = (name ?: num.orEmpty()).lowercase(), startedAt = p.at?.takeIf { it > 0 } ?: f.modified, durationMs = length, sizeBytes = f.size,
            mime = mime ?: "audio/*", starred = cube?.optString("starred") == "true", note = cube?.optString("comment")?.ifBlank { null }, address = cube?.optString("addr")?.ifBlank { null },
            lat = loc.getOrNull(0)?.takeIf { loc.size == 2 }, lon = loc.getOrNull(1)?.takeIf { loc.size == 2 },
        )
        return r to marks
    }

    // Moving to another phone

    /** Settings, caller rules and everything known about each recording, without the audio. */
    suspend fun exportData(to: Uri) = withContext(Dispatchers.IO) {
        val list = JSONArray()
        for (part in dao.ids(Filter().ids()).chunked(200)) for (r in dao.getAll(part)) list.put(JSONObject().apply {
            put("file", r.fileName); put("at", r.startedAt); put("kind", r.kind.name); put("dir", r.direction.name); putOpt("app", r.appPackage); putOpt("number", r.number); putOpt("name", r.name)
            put("star", r.starred); putOpt("note", r.note); putOpt("sim", r.sim); putOpt("lat", r.lat); putOpt("lon", r.lon); putOpt("address", r.address)
            put("marks", JSONArray(dao.marksOf(r.id).map { JSONObject().put("ms", it.posMs).put("label", it.label) }))
            if (r.transcribed) put("lines", JSONArray(dao.linesOf(r.id).map { JSONArray(listOf(it.startMs, it.endMs, it.side, it.text)) }))
        })
        val rules = JSONArray(misc.allRules().map { JSONObject().put("number", it.number).putOpt("name", it.name).put("record", it.record.name).put("star", it.star) })
        val all = JSONObject().put("openacr", 1).put("settings", prefs.export()).put("rules", rules).put("recordings", list)
        ctx.contentResolver.openOutputStream(to, "wt")!!.use { o -> GZIPOutputStream(o).bufferedWriter().use { it.write(all.toString()) } }
    }

    suspend fun importData(from: Uri): Int = withContext(Dispatchers.IO) {
        val j = JSONObject(ctx.contentResolver.openInputStream(from)!!.use { GZIPInputStream(it).bufferedReader().readText() })
        require(j.optInt("openacr") == 1) { "Not an OpenACR file" }
        prefs.import(j.getJSONObject("settings"))
        j.getJSONArray("rules").objects().forEach { r -> val n = r.getString("number"); Names.key(n)?.let { misc.save(Rule(it, n, r.optString("name").ifEmpty { null }, RuleMode.valueOf(r.getString("record")), r.getBoolean("star"))) } }
        val byFile = HashMap<String, Long>()
        for (part in dao.ids(Filter().ids()).chunked(500)) dao.getAll(part).forEach { byFile[it.fileName] = it.id }
        var n = 0
        for (o in j.getJSONArray("recordings").objects()) {
            val r = dao.get(byFile[o.getString("file")] ?: continue) ?: continue
            fun s(k: String) = o.optString(k).ifEmpty { null }
            dao.update(r.copy(
                startedAt = o.getLong("at"), kind = Kind.valueOf(o.getString("kind")), direction = Direction.valueOf(o.getString("dir")), appPackage = s("app"), number = s("number"), numberKey = Names.key(s("number")), name = s("name"),
                sortName = (s("name") ?: s("number").orEmpty()).lowercase(), starred = o.getBoolean("star"), note = s("note"), sim = s("sim"), address = s("address"),
                lat = if (o.has("lat")) o.getDouble("lat") else null, lon = if (o.has("lon")) o.getDouble("lon") else null,
            ))
            if (dao.marksOf(r.id).isEmpty()) dao.marks(o.getJSONArray("marks").objects().map { Mark(recordingId = r.id, posMs = it.getLong("ms"), label = it.optString("label")) })
            o.optJSONArray("lines")?.let { l -> dao.transcript(r.id, (0 until l.length()).map { k -> l.getJSONArray(k).let { a -> Line(recordingId = r.id, startMs = a.getLong(0), endMs = a.getLong(1), side = a.getInt(2), text = a.getString(3)) } }) }
            n++
        }
        n
    }

    private fun JSONArray.objects() = (0 until length()).map { getJSONObject(it) }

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
                    val s = store.save(temp, r.fileName.substringBeforeLast('.'), r.fileName.substringAfterLast('.', "m4a"), r.mime)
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
