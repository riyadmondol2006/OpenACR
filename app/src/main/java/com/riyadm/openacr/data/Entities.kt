package com.riyadm.openacr.data

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Fts4
import androidx.room.FtsOptions
import androidx.room.Index
import androidx.room.PrimaryKey

enum class Kind { PHONE, VOIP, MIC }
enum class Direction { UNKNOWN, IN, OUT }

/** What the app found out about a finished recording. */
enum class Health { UNKNOWN, GOOD, ONE_SIDED, SILENT, RECOVERED, MIC_ONLY }

@Entity(
    tableName = "recordings",
    indices = [
        Index("deletedAt", "startedAt"), Index("deletedAt", "sortName"), Index("deletedAt", "sizeBytes"), Index("deletedAt", "durationMs"), Index("deletedAt", "starred", "startedAt"),
        Index("deletedAt", "kind", "startedAt"), Index("deletedAt", "direction", "startedAt"), Index("numberKey", "deletedAt", "startedAt"), Index("startedAt"), Index(value = ["uri"], unique = true),
    ],
)
data class Recording(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val uri: String,
    val fileName: String,
    val kind: Kind,
    val appPackage: String? = null,
    val direction: Direction = Direction.UNKNOWN,
    val number: String? = null,
    /** Last digits of the number, so the same person matches with and without country code. */
    val numberKey: String? = null,
    val name: String? = null,
    val sortName: String = "",
    val startedAt: Long,
    val durationMs: Long,
    val sizeBytes: Long,
    val mime: String,
    val channels: Int = 1,
    val starred: Boolean = false,
    val note: String? = null,
    val sim: String? = null,
    val lat: Double? = null,
    val lon: Double? = null,
    val address: String? = null,
    val method: String? = null,
    val health: Health = Health.UNKNOWN,
    val transcribed: Boolean = false,
    val deletedAt: Long = 0,
)

/** The drawn outline of a recording. Kept apart, because it is larger than everything else about a recording together. */
@Entity(tableName = "outlines", foreignKeys = [ForeignKey(Recording::class, ["id"], ["recordingId"], onDelete = ForeignKey.CASCADE)])
class Outline(@PrimaryKey val recordingId: Long, val channels: Int, @ColumnInfo(typeAffinity = ColumnInfo.BLOB) val data: ByteArray)

/** The columns a list row needs. */
data class RecordingRow(
    val id: Long, val uri: String, val kind: Kind, val appPackage: String?, val direction: Direction, val number: String?, val name: String?, val startedAt: Long,
    val durationMs: Long, val sizeBytes: Long, val starred: Boolean, val note: String?, val health: Health, val transcribed: Boolean, val deletedAt: Long, val address: String?,
)

@Entity(tableName = "marks", foreignKeys = [ForeignKey(Recording::class, ["id"], ["recordingId"], onDelete = ForeignKey.CASCADE)], indices = [Index("recordingId")])
data class Mark(@PrimaryKey(autoGenerate = true) val id: Long = 0, val recordingId: Long, val posMs: Long, val label: String = "")

@Entity(tableName = "lines", foreignKeys = [ForeignKey(Recording::class, ["id"], ["recordingId"], onDelete = ForeignKey.CASCADE)], indices = [Index("recordingId")])
data class Line(@PrimaryKey(autoGenerate = true) @ColumnInfo(name = "rowid") val id: Long = 0, val recordingId: Long, val startMs: Long, val endMs: Long, val side: Int, val text: String)

@Fts4(contentEntity = Line::class, tokenizer = FtsOptions.TOKENIZER_UNICODE61)
@Entity(tableName = "lines_fts")
data class LineFts(val text: String)

/** What should happen with calls of one person. */
@Entity(tableName = "rules")
data class Rule(@PrimaryKey val numberKey: String, val number: String, val name: String?, val record: RuleMode = RuleMode.DEFAULT, val star: Boolean = false)
enum class RuleMode { DEFAULT, ALWAYS, NEVER }

/** Which capture method worked on this phone, per kind of call and audio route. */
@Entity(tableName = "tuning", primaryKeys = ["situation", "rung"])
data class Tuning(val situation: String, val rung: String, val good: Int, val bad: Int, val lastGood: Long)

@Entity(tableName = "events", indices = [Index("at")])
data class Event(@PrimaryKey(autoGenerate = true) val id: Long = 0, val at: Long, val type: String, val text: String, val recordingId: Long? = null)

@Entity(tableName = "targets")
data class Target(
    @PrimaryKey(autoGenerate = true) val id: Long = 0, val type: String, val title: String, val config: String, val enabled: Boolean = true,
    val starredOnly: Boolean = false, val byDate: Boolean = false, val lastRunAt: Long = 0, val lastError: String? = null,
)

@Entity(tableName = "uploads", primaryKeys = ["recordingId", "targetId"], foreignKeys = [ForeignKey(Target::class, ["id"], ["targetId"], onDelete = ForeignKey.CASCADE)], indices = [Index("targetId")])
data class Upload(val recordingId: Long, val targetId: Long, val remote: String, val at: Long)

data class Person(val numberKey: String?, val name: String?, val number: String?, val calls: Int, val lastAt: Long, val totalMs: Long, val appPackage: String?)
data class Usage(val count: Int, val bytes: Long, val durationMs: Long)
data class Spot(val id: Long, val lat: Double, val lon: Double)
data class Place(val id: Long, val lat: Double, val lon: Double, val name: String?, val number: String?, val address: String?, val startedAt: Long, val durationMs: Long)
