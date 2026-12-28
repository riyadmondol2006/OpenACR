package com.riyadm.openacr.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.RemoteViews
import com.riyadm.openacr.Graph
import com.riyadm.openacr.R
import com.riyadm.openacr.record.RecordingService
import com.riyadm.openacr.ui.title
import com.riyadm.openacr.util.Notifications
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** Home screen widget: automatic recording on or off, a voice note, and the latest recording. */
class HomeWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) = refresh(context)

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        if (intent.action == TOGGLE) { toggleAuto(); refresh(context) }
    }

    companion object {
        private const val TOGGLE = "com.riyadm.openacr.WIDGET_AUTO"

        /** Off, and back to what it was before. */
        fun toggleAuto() = Graph.prefs.run { if (autoRecord.value == "off") autoRecord.value = autoBefore.value else { autoBefore.value = autoRecord.value; autoRecord.value = "off" } }

        fun refresh(ctx: Context) {
            val m = AppWidgetManager.getInstance(ctx) ?: return
            val me = ComponentName(ctx, HomeWidget::class.java)
            if (m.getAppWidgetIds(me).isEmpty()) return
            Graph.scope.launch {
                val last = Graph.db.recordings().latest().first()
                val on = Graph.prefs.autoRecord.value != "off"
                val v = RemoteViews(ctx.packageName, R.layout.widget_home)
                v.setTextViewText(R.id.widget_state, ctx.getString(if (on) R.string.auto_on else R.string.auto_off))
                v.setImageViewResource(R.id.widget_auto, if (on) R.drawable.ic_auto_on else R.drawable.ic_auto_off)
                // Someone who locks the app does not want names on the home screen.
                v.setTextViewText(R.id.widget_last, if (last == null || Graph.prefs.pin.value.isNotEmpty()) ctx.getString(R.string.app_name) else title(ctx, last.kind, last.name, last.number, last.appPackage))
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                v.setOnClickPendingIntent(R.id.widget_auto, PendingIntent.getBroadcast(ctx, 1, Intent(ctx, HomeWidget::class.java).setAction(TOGGLE), flags))
                v.setOnClickPendingIntent(R.id.widget_mic, Notifications.dictate(ctx))
                v.setOnClickPendingIntent(R.id.widget_text, Notifications.open(ctx, null))
                m.updateAppWidget(me, v)
            }
        }
    }
}

/** Quick settings tile. During a call it starts and stops recording, otherwise it switches automatic recording. */
class RecordTile : TileService() {
    override fun onStartListening() = show()

    override fun onClick() {
        if (Graph.recorder.active || Graph.director.call.value != null) Graph.director.toggle() else HomeWidget.toggleAuto()
        show()
        HomeWidget.refresh(this)
    }

    private fun show() {
        val t = qsTile ?: return
        val rec = Graph.recorder.active
        val call = Graph.director.call.value != null
        val on = Graph.prefs.autoRecord.value != "off"
        t.state = if (rec || !call && on) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        t.label = getString(if (rec) R.string.tile_stop else if (call) R.string.tile_start else R.string.tile_auto)
        t.updateTile()
    }
}
