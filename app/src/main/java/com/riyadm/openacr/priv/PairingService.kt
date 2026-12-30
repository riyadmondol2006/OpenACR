package com.riyadm.openacr.priv

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import androidx.core.app.ServiceCompat
import com.riyadm.openacr.Graph
import com.riyadm.openacr.R
import com.riyadm.openacr.util.Notifications
import io.github.muntashirakon.adb.android.AdbMdns
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/**
 * Pairs the app with the phone's own wireless debugging. The code is typed into a notification, because the system's
 * pairing window closes as soon as another app comes to the front.
 */
class PairingService : Service() {
    enum class Step { IDLE, SEARCHING, FOUND, PAIRING, DONE, FAILED }

    private var mdns: AdbMdns? = null
    private var port = 0
    private var timeout: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) { finish(Step.IDLE); return START_NOT_STICKY }
        val type = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        val code = intent?.let { RemoteInput.getResultsFromIntent(it) }?.getCharSequence("code")?.filter(Char::isDigit)?.toString()
        runCatching { ServiceCompat.startForeground(this, Notifications.ID_PAIRING, notification(if (code != null) Step.PAIRING else step.value.takeIf { it == Step.FOUND } ?: Step.SEARCHING), type) }
        if (code != null) pair(code) else search()
        return START_NOT_STICKY
    }

    private fun search() {
        if (mdns != null) return
        step.value = Step.SEARCHING
        mdns = AdbMdns(this, AdbMdns.SERVICE_TYPE_TLS_PAIRING) { _, p ->
            port = p
            val s = if (p > 0) Step.FOUND else Step.SEARCHING
            if (step.value != Step.PAIRING && step.value != s) { step.value = s; show(s) }
        }.also { it.start() }
        timeout?.cancel()
        timeout = Graph.scope.launch { delay(10 * 60_000); finish(Step.IDLE) }
    }

    private fun pair(code: String) {
        step.value = Step.PAIRING
        Graph.scope.launch {
            val ok = runCatching { check(code.length == 6 && port > 0); Privileged.adb.pair(port, code) }.onFailure { android.util.Log.w("OpenACR.engine", "pair", it) }.getOrDefault(false)
            if (!ok) { step.value = Step.FAILED; show(Step.FAILED); return@launch }
            // Next to an engine that runs already, pairing is a second way to start it.
            Graph.prefs.engineKnown.value += Privileged.Method.ADB.id
            if (!Privileged.ready || Privileged.method == null) Graph.prefs.engineMethod.value = Privileged.Method.ADB.id
            val up = Privileged.connect(Privileged.Method.ADB)
            finish(if (up) Step.DONE else Step.FAILED)
        }
    }

    private fun finish(s: Step) {
        step.value = s
        timeout?.cancel()
        runCatching { mdns?.stop() }
        mdns = null
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        if (s == Step.DONE) Notifications.show(this, Notifications.ID_PAIRING, notification(s))
        stopSelf()
    }

    private fun show(s: Step) = Notifications.show(this, Notifications.ID_PAIRING, notification(s))

    private fun notification(s: Step): Notification {
        val b = Notifications.builder(this, Notifications.PAIRING).setOngoing(s != Step.DONE).setAutoCancel(s == Step.DONE).setOnlyAlertOnce(s != Step.FOUND)
        when (s) {
            Step.PAIRING -> b.setContentTitle(getString(R.string.pair_working)).setProgress(0, 0, true)
            Step.DONE -> b.setContentTitle(getString(R.string.pair_done)).setTimeoutAfter(8000)
            Step.FOUND, Step.FAILED -> {
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
                val send = PendingIntent.getForegroundService(this, 1, Intent(this, PairingService::class.java), flags)
                val input = RemoteInput.Builder("code").setLabel(getString(R.string.pair_code)).build()
                b.setContentTitle(getString(if (s == Step.FAILED) R.string.pair_failed else R.string.pair_found)).setContentText(getString(R.string.pair_found_text)).setStyle(NotificationCompat.BigTextStyle().bigText(getString(R.string.pair_found_text)))
                b.addAction(NotificationCompat.Action.Builder(R.drawable.ic_stat, getString(R.string.pair_enter), send).addRemoteInput(input).build())
            }
            else -> b.setContentTitle(getString(R.string.pair_waiting)).setContentText(getString(R.string.pair_waiting_text)).setStyle(NotificationCompat.BigTextStyle().bigText(getString(R.string.pair_waiting_text)))
        }
        if (s != Step.DONE) b.addAction(R.drawable.ic_stop, getString(R.string.cancel), PendingIntent.getService(this, 2, Intent(this, PairingService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE))
        return b.build()
    }

    override fun onDestroy() { runCatching { mdns?.stop() }; mdns = null; timeout?.cancel(); super.onDestroy() }

    companion object {
        private const val STOP = "stop"
        val step = MutableStateFlow(Step.IDLE)
        fun start(ctx: Context) { step.value = Step.SEARCHING; androidx.core.content.ContextCompat.startForegroundService(ctx, Intent(ctx, PairingService::class.java)) }
        fun stop(ctx: Context) { if (step.value != Step.IDLE && step.value != Step.DONE) runCatching { ctx.startService(Intent(ctx, PairingService::class.java).setAction(STOP)) } }
    }
}
