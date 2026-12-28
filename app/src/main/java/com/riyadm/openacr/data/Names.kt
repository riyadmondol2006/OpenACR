package com.riyadm.openacr.data

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Phone numbers and file names. */
object Names {
    /** The last nine digits identify a number well enough, whichever way it was dialled. */
    /** The digits in [s], in whatever script they were typed, as 0 to 9. */
    fun digits(s: String) = buildString { for (c in s) if (c.isDigit()) append(Character.digit(c, 10)) }

    fun key(number: String?): String? {
        val d = digits(number ?: return null)
        return if (d.isEmpty()) null else d.takeLast(9)
    }

    private fun stamp(pattern: String, at: Long) = SimpleDateFormat(pattern, Locale.ROOT).format(Date(at))

    val tokens = listOf("date", "time", "name", "number", "direction", "app", "sim")

    /** Fills a template such as "{date} {time} {name}" and removes everything a file system might refuse. */
    fun file(template: String, r: Recording, appLabel: String?): String {
        val values = mapOf(
            "date" to stamp("yyyy-MM-dd", r.startedAt), "time" to stamp("HH-mm-ss", r.startedAt), "name" to r.name.orEmpty(), "number" to r.number.orEmpty(),
            "direction" to when (r.direction) { Direction.IN -> "in"; Direction.OUT -> "out"; else -> "" }, "app" to (appLabel ?: r.kind.name.lowercase()), "sim" to r.sim.orEmpty(),
        )
        var s = template
        for ((k, v) in values) s = s.replace("{$k}", v)
        s = clean(s)
        if (s.isBlank()) s = values.getValue("date") + " " + values.getValue("time")
        return s
    }

    fun clean(s: String): String {
        val t = s.map { if (it in "\\/:*?\"<>|\u0000" || it.isISOControl()) '_' else it }.joinToString("").replace(Regex("\\s+"), " ").trim(' ', '.')
        var out = t
        while (out.toByteArray().size > 180) out = out.dropLast(1)
        return out.trim()
    }

    class Parsed(val kind: Kind, val app: String?, val at: Long?, val direction: Direction, val who: String?)

    private val ours = Regex("(\\d{4}-\\d{2}-\\d{2})[ _](\\d{2}-\\d{2}-\\d{2})\\s*(in|out)?\\s*(.*)")
    private val cube = Regex("([a-z]+)_(\\d{8}-\\d{6})(?:_(.*))?")

    /** Reads what can be known from a file name, written by this app or by Cube ACR. */
    fun parse(base: String): Parsed {
        cube.matchEntire(base)?.let { m ->
            val (type, time, who) = m.destructured
            val at = runCatching { SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).parse(time)?.time }.getOrNull()
            val kind = when (type) { "phone" -> Kind.PHONE; "mic" -> Kind.MIC; else -> Kind.VOIP }
            return Parsed(kind, CUBE_APPS[type], at, Direction.UNKNOWN, who.ifBlank { null })
        }
        ours.matchEntire(base)?.let { m ->
            val (date, time, dir, who) = m.destructured
            // Backups put the date in front of names that do not begin with it.
            if (dir.isEmpty() && cube.matches(who)) return parse(who)
            val at = runCatching { SimpleDateFormat("yyyy-MM-dd HH-mm-ss", Locale.ROOT).parse("$date $time")?.time }.getOrNull()
            return Parsed(Kind.PHONE, null, at, when (dir) { "in" -> Direction.IN; "out" -> Direction.OUT; else -> Direction.UNKNOWN }, who.ifBlank { null })
        }
        return Parsed(Kind.PHONE, null, null, Direction.UNKNOWN, base.ifBlank { null })
    }

    /** Splits "Anna +49 170 1234567" or "Anna (+491701234567)" into a name and a number. */
    fun nameAndNumber(who: String?): Pair<String?, String?> {
        val w = who?.trim().orEmpty().replace(Regex("\\((\\+?\\d[\\d \\-]{4,})\\)$"), "$1")
        val m = Regex("(?:^|\\s)([+_]?[\\d][\\d ()\\-]{4,})$").find(w) ?: return (w.ifBlank { null }) to null
        return w.substring(0, m.range.first).trim().ifBlank { null } to m.groupValues[1].replace('_', '+').trim()
    }

    val CUBE_APPS = mapOf(
        "whatsapp" to "com.whatsapp", "telegram" to "org.telegram.messenger", "viber" to "com.viber.voip", "signal" to "org.thoughtcrime.securesms", "facebook" to "com.facebook.orca",
        "skype" to "com.skype.raider", "slack" to "com.Slack", "zoom" to "us.zoom.videomeetings", "gmeet" to "com.google.android.apps.tachyon", "line" to "jp.naver.line.android",
        "wechat" to "com.tencent.mm", "kakao" to "com.kakao.talk", "imo" to "com.imo.android.imoim", "zalo" to "com.zing.zalo", "plus" to "org.telegram.plus", "textnow" to "com.enflick.android.TextNow",
        "bip" to "com.turkcell.bip", "botim" to "im.thebot.messenger", "tango" to "com.sgiggle.production", "bbm" to "com.bbm", "hangouts" to "com.google.android.talk", "vonage" to "com.vonage.TimeToCall", "hike" to "com.hike.chat.stickers", "mailru" to "ru.mail",
    )
}
