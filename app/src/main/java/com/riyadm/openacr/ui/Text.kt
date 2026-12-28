package com.riyadm.openacr.ui

import android.content.Context
import android.text.BidiFormatter
import android.text.TextDirectionHeuristics
import android.text.format.DateUtils
import android.text.format.Formatter
import com.riyadm.openacr.R
import com.riyadm.openacr.data.Kind
import com.riyadm.openacr.detect.VoipApps
import java.text.DateFormat
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

fun duration(ms: Long): String {
    val s = (ms + 500) / 1000
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
}

fun title(ctx: Context, kind: Kind, name: String?, number: String?, app: String?): String = when {
    !name.isNullOrBlank() -> name
    !number.isNullOrBlank() -> plainNumber(number)
    kind == Kind.MIC -> ctx.getString(R.string.voice_note)
    kind == Kind.VOIP && app != null -> VoipApps.label(ctx, app) ?: app
    else -> ctx.getString(R.string.unknown_caller)
}

/** Keeps the plus sign in front where text runs from right to left. */
fun plainNumber(n: String): String = BidiFormatter.getInstance().unicodeWrap(n, TextDirectionHeuristics.LTR)

fun size(ctx: Context, bytes: Long): String = Formatter.formatShortFileSize(ctx, bytes)
fun time(at: Long): String = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(at))
fun dateTime(at: Long): String = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(at))

/** A number that is the same for everything on one calendar day. */
fun dayOf(at: Long): Int = Calendar.getInstance().run { timeInMillis = at; get(Calendar.YEAR) * 1000 + get(Calendar.DAY_OF_YEAR) }

fun dayLabel(ctx: Context, at: Long): String {
    val now = System.currentTimeMillis()
    return if (DateUtils.isToday(at) || DateUtils.isToday(at + 86_400_000)) DateUtils.getRelativeTimeSpanString(at, now, DateUtils.DAY_IN_MILLIS).toString()
    else SimpleDateFormat(android.text.format.DateFormat.getBestDateTimePattern(Locale.getDefault(), if (dayOf(at) / 1000 == dayOf(now) / 1000) "EEEE d MMMM" else "d MMMM yyyy"), Locale.getDefault()).format(Date(at))
}

fun ago(ctx: Context, at: Long): String = if (System.currentTimeMillis() - at < 60_000) DateUtils.getRelativeTimeSpanString(at, at, DateUtils.MINUTE_IN_MILLIS).toString() else DateUtils.getRelativeTimeSpanString(at).toString()
