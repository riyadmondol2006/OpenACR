package com.riyadm.openacr.record

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.riyadm.openacr.Graph
import com.riyadm.openacr.R
import com.riyadm.openacr.data.Direction
import com.riyadm.openacr.data.Health
import com.riyadm.openacr.data.Kind
import com.riyadm.openacr.data.Recording
import com.riyadm.openacr.data.Rule
import com.riyadm.openacr.data.RuleMode
import com.riyadm.openacr.priv.Privileged
import com.riyadm.openacr.ui.duration
import com.riyadm.openacr.ui.overlay.Overlay
import com.riyadm.openacr.ui.title
import com.riyadm.openacr.util.Notifications
import com.riyadm.openacr.widget.HomeWidget
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What happens once a recording is saved: quick actions, warnings, backup and transcription. */
class AfterCall(private val ctx: Context) {
    suspend fun onSaved(r: Recording, live: Boolean) {
        HomeWidget.refresh(ctx)
        if (r.deletedAt > 0) return
        if (!live) Graph.log.add("engine", "Finished a recording that had been interrupted", r.id)
        warn(r)
        if (live && r.kind != Kind.MIC) when (Graph.prefs.afterCall.value) {
            "overlay" -> withContext(Dispatchers.Main) { if (!Overlay.showAfterCall(ctx, r)) notify(r) }
            "notification" -> notify(r)
        }
        Graph.backups.enqueue()
        if (Graph.prefs.autoTranscribe.value) Graph.transcriber.enqueue(listOf(r.id), waitForCharger = true)
        Graph.library.cleanup()
    }

    /** Recorded by the app's own microphone although an engine is set up. */
    private fun engineWasOff(r: Recording) = Privileged.method != null && Rung.of(r.method)?.shell == false

    /** Says so at once when a recording is not what it should be, instead of leaving it to be found out weeks later. */
    private fun warn(r: Recording) {
        val text = when (r.health) {
            Health.SILENT -> if (engineWasOff(r)) R.string.warn_engine_off else R.string.warn_silent
            Health.ONE_SIDED -> R.string.warn_one_sided
            // Expected without the engine. With it, something kept it from working.
            Health.MIC_ONLY -> if (Privileged.method != null) R.string.warn_mic_only else return
            else -> return
        }
        Graph.log.add("warning", ctx.getString(text), r.id)
        Notifications.show(ctx, Notifications.ID_ATTENTION, Notifications.builder(ctx, Notifications.ATTENTION).setContentTitle(ctx.getString(R.string.warn_title, title(ctx, r.kind, r.name, r.number, r.appPackage)))
            .setContentText(ctx.getString(text)).setStyle(androidx.core.app.NotificationCompat.BigTextStyle().bigText(ctx.getString(text) + " " + ctx.getString(R.string.warn_next))).setAutoCancel(true).setContentIntent(Notifications.open(ctx, "health")).build())
    }

    private suspend fun notify(r: Recording) {
        val arrow = when (r.direction) { Direction.IN -> ctx.getString(R.string.incoming) + " · "; Direction.OUT -> ctx.getString(R.string.outgoing) + " · "; else -> "" }
        val b = Notifications.builder(ctx, Notifications.AFTER).setContentTitle(title(ctx, r.kind, r.name, r.number, r.appPackage)).setContentText(arrow + ctx.getString(R.string.saved_length, duration(r.durationMs)))
            .setAutoCancel(true).setTimeoutAfter(30 * 60_000L).setContentIntent(Notifications.open(ctx, "recording/${r.id}"))
        b.addAction(R.drawable.ic_star, ctx.getString(R.string.star), QuickActionReceiver.intent(ctx, "star", r.id))
        b.addAction(R.drawable.ic_delete, ctx.getString(R.string.delete), QuickActionReceiver.intent(ctx, "delete", r.id))
        if (r.numberKey != null && Graph.db.misc().rule(r.numberKey)?.record != RuleMode.NEVER) b.addAction(R.drawable.ic_stop, ctx.getString(R.string.never_record), QuickActionReceiver.intent(ctx, "never", r.id))
        Notifications.show(ctx, Notifications.ID_AFTER, b.build())
    }
}

/** Buttons of the notification after a call. */
class QuickActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getLongExtra("id", 0)
        val pending = goAsync()
        Graph.scope.launch {
            try {
                when (intent.action) {
                    "star" -> Graph.db.recordings().star(listOf(id), true)
                    "delete" -> Graph.library.trash(listOf(id))
                    "never" -> Graph.db.recordings().get(id)?.let { r -> r.numberKey?.let { setRule(it, r.number.orEmpty(), r.name, RuleMode.NEVER) } }
                }
                Notifications.cancel(context, Notifications.ID_AFTER)
            } finally { pending.finish() }
        }
    }

    companion object {
        fun intent(ctx: Context, action: String, id: Long): PendingIntent = PendingIntent.getBroadcast(ctx, (action + id).hashCode(), Intent(ctx, QuickActionReceiver::class.java).setAction(action).putExtra("id", id), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }
}

suspend fun setRule(key: String, number: String, name: String?, mode: RuleMode? = null, star: Boolean? = null) {
    val dao = Graph.db.misc()
    val old = dao.rule(key) ?: Rule(key, number, name)
    val new = old.copy(name = name ?: old.name, record = mode ?: old.record, star = star ?: old.star)
    if (new.record == RuleMode.DEFAULT && !new.star) dao.dropRule(key) else dao.save(new)
}
