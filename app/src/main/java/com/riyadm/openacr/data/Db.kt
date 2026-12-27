package com.riyadm.openacr.data

import android.content.Context
import androidx.paging.PagingSource
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.RawQuery
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.room.Update
import androidx.room.Upsert
import androidx.sqlite.db.SimpleSQLiteQuery
import androidx.sqlite.db.SupportSQLiteQuery
import kotlinx.coroutines.flow.Flow

@Dao
interface RecordingDao {
    @RawQuery(observedEntities = [Recording::class, Line::class]) fun page(q: SupportSQLiteQuery): PagingSource<Int, RecordingRow>
    @RawQuery suspend fun ids(q: SupportSQLiteQuery): List<Long>
    @RawQuery(observedEntities = [Recording::class, Line::class]) fun count(q: SupportSQLiteQuery): Flow<Int>

    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun insert(r: Recording): Long
    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun insertAll(r: List<Recording>): List<Long>
    @Update suspend fun update(r: Recording)
    @Query("SELECT * FROM recordings WHERE id = :id") suspend fun get(id: Long): Recording?
    @Query("SELECT * FROM recordings WHERE id = :id") fun watch(id: Long): Flow<Recording?>
    @Query("SELECT * FROM recordings WHERE id IN (:ids)") suspend fun getAll(ids: List<Long>): List<Recording>
    @Query("SELECT uri FROM recordings") suspend fun uris(): List<String>
    @Query("SELECT EXISTS(SELECT 1 FROM recordings WHERE uri = :uri)") suspend fun hasUri(uri: String): Boolean
    @Query("UPDATE recordings SET starred = :on WHERE id IN (:ids)") suspend fun star(ids: List<Long>, on: Boolean)
    @Query("UPDATE recordings SET note = :note WHERE id = :id") suspend fun note(id: Long, note: String?)
    @Query("UPDATE recordings SET deletedAt = :at WHERE id IN (:ids)") suspend fun trash(ids: List<Long>, at: Long)
    @Query("DELETE FROM recordings WHERE id IN (:ids)") suspend fun delete(ids: List<Long>)
    @Query("UPDATE recordings SET number = :number, numberKey = :key, name = :name, sortName = :sort WHERE id = :id") suspend fun caller(id: Long, number: String?, key: String?, name: String?, sort: String)
    @Query("UPDATE recordings SET name = :name, sortName = :sort WHERE numberKey = :key AND (name IS NULL OR name <> :name)") suspend fun rename(key: String, name: String, sort: String)
    @Query("UPDATE recordings SET address = :address WHERE id = :id") suspend fun address(id: Long, address: String?)
    @Query("UPDATE recordings SET peaks = :peaks WHERE id = :id") suspend fun peaks(id: Long, peaks: ByteArray)
    @Query("UPDATE recordings SET transcribed = :on WHERE id = :id") suspend fun transcribed(id: Long, on: Boolean)
    @Query("SELECT id, uri, kind, appPackage, direction, number, name, startedAt, durationMs, sizeBytes, starred, note, health, transcribed, deletedAt, address FROM recordings WHERE deletedAt = 0 ORDER BY startedAt DESC LIMIT 1") fun latest(): Flow<RecordingRow?>

    @Query("SELECT id FROM recordings WHERE deletedAt = 0 AND starred = 0 AND startedAt < :before") suspend fun olderThan(before: Long): List<Long>
    @Query("SELECT id FROM recordings WHERE deletedAt BETWEEN 1 AND :before") suspend fun trashedBefore(before: Long): List<Long>
    @Query("SELECT id, uri, kind, appPackage, direction, number, name, startedAt, durationMs, sizeBytes, starred, note, health, transcribed, deletedAt, address FROM recordings WHERE deletedAt = 0 AND starred = 0 ORDER BY startedAt LIMIT 500") suspend fun oldest(): List<RecordingRow>
    @Query("SELECT COUNT(*) count, COALESCE(SUM(sizeBytes),0) bytes, COALESCE(SUM(durationMs),0) durationMs FROM recordings WHERE deletedAt = 0") fun usage(): Flow<Usage>
    @Query("SELECT COUNT(*) count, COALESCE(SUM(sizeBytes),0) bytes, COALESCE(SUM(durationMs),0) durationMs FROM recordings WHERE deletedAt > 0") fun trashUsage(): Flow<Usage>
    @Query("SELECT COUNT(*) FROM recordings WHERE startedAt BETWEEN :from AND :to AND kind = 'PHONE'") suspend fun countBetween(from: Long, to: Long): Int

    @Query("""SELECT numberKey, MAX(name) name, MAX(number) number, COUNT(*) calls, MAX(startedAt) lastAt, SUM(durationMs) totalMs, MAX(appPackage) appPackage
        FROM recordings WHERE deletedAt = 0 AND kind <> 'MIC' AND (:q = '' OR name LIKE '%' || :q || '%' OR number LIKE '%' || :q || '%') GROUP BY COALESCE(numberKey, name, '') ORDER BY lastAt DESC""")
    fun people(q: String): PagingSource<Int, Person>

    @Query("SELECT id, lat, lon, name, number, address, startedAt, durationMs FROM recordings WHERE deletedAt = 0 AND lat IS NOT NULL ORDER BY startedAt DESC LIMIT 5000") fun places(): Flow<List<Place>>
    @Query("SELECT * FROM recordings WHERE lat IS NOT NULL AND deletedAt = 0") suspend fun located(): List<Recording>

    @Query("SELECT * FROM marks WHERE recordingId = :id ORDER BY posMs") fun marks(id: Long): Flow<List<Mark>>
    @Query("SELECT * FROM marks WHERE recordingId = :id ORDER BY posMs") suspend fun marksOf(id: Long): List<Mark>
    @Upsert suspend fun mark(m: Mark)
    @Insert suspend fun marks(m: List<Mark>)
    @Query("DELETE FROM marks WHERE id = :id") suspend fun unmark(id: Long)

    @Query("SELECT * FROM lines WHERE recordingId = :id ORDER BY startMs") fun lines(id: Long): Flow<List<Line>>
    @Query("SELECT * FROM lines WHERE recordingId = :id ORDER BY startMs") suspend fun linesOf(id: Long): List<Line>
    @Insert suspend fun addLines(l: List<Line>)
    @Query("DELETE FROM lines WHERE recordingId = :id") suspend fun dropLines(id: Long)
    @Transaction suspend fun transcript(id: Long, l: List<Line>) { dropLines(id); addLines(l); transcribed(id, true) }
}

@Dao
interface MiscDao {
    @Query("SELECT * FROM rules ORDER BY name IS NULL, name COLLATE NOCASE") fun rules(): Flow<List<Rule>>
    @Query("SELECT * FROM rules WHERE numberKey = :key") suspend fun rule(key: String): Rule?
    @Query("SELECT * FROM rules WHERE numberKey = :key") fun watchRule(key: String): Flow<Rule?>
    @Query("SELECT * FROM rules") suspend fun allRules(): List<Rule>
    @Upsert suspend fun save(r: Rule)
    @Query("DELETE FROM rules WHERE numberKey = :key") suspend fun dropRule(key: String)

    @Query("SELECT * FROM tuning WHERE situation = :s") suspend fun tuning(s: String): List<Tuning>
    @Query("SELECT * FROM tuning ORDER BY situation, good DESC") fun allTuning(): Flow<List<Tuning>>
    @Upsert suspend fun save(t: Tuning)
    @Query("DELETE FROM tuning") suspend fun clearTuning()

    @Insert suspend fun add(e: Event)
    @Query("SELECT * FROM events ORDER BY at DESC LIMIT 200") fun events(): Flow<List<Event>>
    @Query("DELETE FROM events WHERE id NOT IN (SELECT id FROM events ORDER BY at DESC LIMIT 400)") suspend fun trimEvents()
    @Query("DELETE FROM events") suspend fun clearEvents()

    @Query("SELECT * FROM targets ORDER BY id") fun targets(): Flow<List<Target>>
    @Query("SELECT * FROM targets WHERE enabled = 1") suspend fun activeTargets(): List<Target>
    @Query("SELECT * FROM targets WHERE id = :id") suspend fun target(id: Long): Target?
    @Upsert suspend fun save(t: Target): Long
    @Query("DELETE FROM targets WHERE id = :id") suspend fun dropTarget(id: Long)
    @Query("UPDATE targets SET lastRunAt = :at, lastError = :error WHERE id = :id") suspend fun ran(id: Long, at: Long, error: String?)
    @Upsert suspend fun save(u: Upload)
    @Query("SELECT COUNT(*) FROM uploads WHERE targetId = :id") fun uploaded(id: Long): Flow<Int>
    @Query("SELECT COUNT(*) FROM uploads WHERE recordingId = :id") suspend fun copies(id: Long): Int
    @Query("SELECT r.* FROM recordings r WHERE r.deletedAt = 0 AND (:starredOnly = 0 OR r.starred = 1) AND NOT EXISTS (SELECT 1 FROM uploads u WHERE u.recordingId = r.id AND u.targetId = :target) ORDER BY r.startedAt LIMIT 50")
    suspend fun pending(target: Long, starredOnly: Boolean): List<Recording>
}

@Database(entities = [Recording::class, Mark::class, Line::class, LineFts::class, Rule::class, Tuning::class, Event::class, Target::class, Upload::class], version = 1)
abstract class Db : RoomDatabase() {
    abstract fun recordings(): RecordingDao
    abstract fun misc(): MiscDao

    companion object {
        fun open(ctx: Context): Db = Room.databaseBuilder(ctx, Db::class.java, "openacr.db").setJournalMode(JournalMode.WRITE_AHEAD_LOGGING).build()
    }
}

/** What the library screen shows. Turned into one indexed query. */
data class Filter(
    val text: String = "", val kinds: Set<Kind> = emptySet(), val direction: Direction? = null, val starred: Boolean = false, val noted: Boolean = false,
    val trash: Boolean = false, val person: String? = null, val personName: String? = null, val app: String? = null, val from: Long = 0, val to: Long = Long.MAX_VALUE,
    val sort: String = "date", val descending: Boolean = true,
) {
    val narrowed get() = text.isNotBlank() || kinds.isNotEmpty() || direction != null || starred || noted || app != null || from > 0 || to < Long.MAX_VALUE

    private fun where(args: MutableList<Any>): String {
        val w = StringBuilder(if (trash) "deletedAt > 0" else "deletedAt = 0")
        if (kinds.isNotEmpty()) { w.append(" AND kind IN (${kinds.joinToString { "?" }})"); kinds.forEach { args += it.name } }
        direction?.let { w.append(" AND direction = ?"); args += it.name }
        if (starred) w.append(" AND starred = 1")
        if (noted) w.append(" AND (note IS NOT NULL OR id IN (SELECT recordingId FROM marks))")
        person?.let { w.append(" AND numberKey = ?"); args += it }
        personName?.let { w.append(" AND numberKey IS NULL AND name = ?"); args += it }
        app?.let { w.append(" AND appPackage = ?"); args += it }
        if (from > 0) { w.append(" AND startedAt >= ?"); args += from }
        if (to < Long.MAX_VALUE) { w.append(" AND startedAt < ?"); args += to }
        val t = text.trim()
        if (t.isNotEmpty()) {
            val like = "%" + t.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"
            w.append(" AND (name LIKE ? ESCAPE '\\' OR number LIKE ? ESCAPE '\\' OR note LIKE ? ESCAPE '\\' OR address LIKE ? ESCAPE '\\'")
            repeat(4) { args += like }
            val digits = t.filter(Char::isDigit)
            if (digits.length >= 3 && digits.length == t.count { !it.isWhitespace() && it !in "+-()" }) { w.append(" OR numberKey LIKE ?"); args += "%${digits.takeLast(9)}%" }
            val words = t.split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }
            if (words.isNotEmpty()) { w.append(" OR id IN (SELECT recordingId FROM lines WHERE rowid IN (SELECT rowid FROM lines_fts WHERE lines_fts MATCH ?))"); args += words.joinToString(" ") { "$it*" } }
            w.append(")")
        }
        return w.toString()
    }

    private fun order(): String {
        val d = if (descending) "DESC" else "ASC"
        return when (sort) {
            "name" -> "sortName ${if (descending) "ASC" else "DESC"}, startedAt DESC"
            "size" -> "sizeBytes $d"
            "length" -> "durationMs $d"
            "type" -> "kind $d, appPackage, startedAt DESC"
            "direction" -> "direction $d, startedAt DESC"
            else -> if (trash) "deletedAt $d" else "startedAt $d"
        }
    }

    fun rows(): SupportSQLiteQuery { val a = ArrayList<Any>(); val w = where(a); return SimpleSQLiteQuery("SELECT $COLUMNS FROM recordings WHERE $w ORDER BY ${order()}", a.toArray()) }
    fun ids(): SupportSQLiteQuery { val a = ArrayList<Any>(); val w = where(a); return SimpleSQLiteQuery("SELECT id FROM recordings WHERE $w ORDER BY ${order()}", a.toArray()) }
    fun count(): SupportSQLiteQuery { val a = ArrayList<Any>(); val w = where(a); return SimpleSQLiteQuery("SELECT COUNT(*) FROM recordings WHERE $w", a.toArray()) }

    companion object { const val COLUMNS = "id, uri, kind, appPackage, direction, number, name, startedAt, durationMs, sizeBytes, starred, note, health, transcribed, deletedAt, address" }
}
