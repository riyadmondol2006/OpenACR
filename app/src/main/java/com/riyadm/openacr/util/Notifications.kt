package com.riyadm.openacr.util

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.riyadm.openacr.R
import com.riyadm.openacr.ui.MainActivity

object Notifications {
    const val RECORDING = "recording"
    const val AFTER = "after"
    const val ATTENTION = "attention"
    const val WORK = "work"
    const val UPDATE = "update"
    const val PAIRING = "pairing"
    const val SILENT = "silent"

    const val ID_RECORDING = 1
    const val ID_AFTER = 2
    const val ID_ATTENTION = 3
    const val ID_PAIRING = 4
    const val ID_BACKUP = 5
    const val ID_UPDATE = 6
    const val ID_TRANSCRIBE = 7
    const val ID_BACKUP_TROUBLE = 8
    const val ID_SILENT = 9

    fun createChannels(ctx: Context) {
        fun ch(id: String, name: Int, level: Int) = NotificationChannel(id, ctx.getString(name), level).apply { setShowBadge(false); if (level <= NotificationManager.IMPORTANCE_LOW) setSound(null, null) }
        ctx.getSystemService(NotificationManager::class.java).createNotificationChannels(listOf(
            ch(RECORDING, R.string.channel_recording, NotificationManager.IMPORTANCE_LOW), ch(AFTER, R.string.channel_after, NotificationManager.IMPORTANCE_LOW),
            ch(ATTENTION, R.string.channel_attention, NotificationManager.IMPORTANCE_DEFAULT), ch(WORK, R.string.channel_work, NotificationManager.IMPORTANCE_LOW),
            ch(UPDATE, R.string.channel_update, NotificationManager.IMPORTANCE_LOW), ch(PAIRING, R.string.channel_pairing, NotificationManager.IMPORTANCE_HIGH),
            ch(SILENT, R.string.channel_silent, NotificationManager.IMPORTANCE_HIGH).apply { enableVibration(true); vibrationPattern = longArrayOf(0, 250, 150, 250) },
        ))
    }

    fun builder(ctx: Context, channel: String): NotificationCompat.Builder = NotificationCompat.Builder(ctx, channel).setSmallIcon(R.drawable.ic_stat).setColor(0xFFE5484D.toInt()).setOnlyAlertOnce(true).setContentIntent(open(ctx, null))

    /** Opens the app, optionally on a certain screen. */
    fun open(ctx: Context, route: String?): PendingIntent = PendingIntent.getActivity(
        ctx, (route ?: "").hashCode(), Intent(ctx, MainActivity::class.java).setAction(Intent.ACTION_VIEW).putExtra("route", route).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    /** Starts a voice note. Goes through a door that is closed to other apps. */
    fun dictate(ctx: Context): PendingIntent = PendingIntent.getActivity(ctx, 77, Intent(Intent.ACTION_VIEW).setClassName(ctx, "com.riyadm.openacr.ui.Dictate").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    fun allowed(ctx: Context) = Build.VERSION.SDK_INT < 33 || ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    fun show(ctx: Context, id: Int, n: Notification) { if (allowed(ctx)) runCatching { NotificationManagerCompat.from(ctx).notify(id, n) } }
    fun cancel(ctx: Context, id: Int) = NotificationManagerCompat.from(ctx).cancel(id)
}
