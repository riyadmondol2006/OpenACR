package com.riyadm.openacr.record

import android.Manifest
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.riyadm.openacr.Graph
import com.riyadm.openacr.R
import com.riyadm.openacr.data.Kind
import com.riyadm.openacr.detect.AudioModeWatch
import com.riyadm.openacr.detect.CallAccessibilityService
import com.riyadm.openacr.detect.CallBrain
import com.riyadm.openacr.detect.VoipApps
import com.riyadm.openacr.priv.DaemonReceiver
import com.riyadm.openacr.priv.Privileged
import com.riyadm.openacr.priv.RecorderDaemon
import com.riyadm.openacr.util.Notifications
import kotlin.math.sqrt

/**
 * Keeps the app in the foreground while a call is recorded and shows the controls. It only runs during calls; between
 * them there is no service and no notification.
 */
class RecordingService : Service(), SensorEventListener {
    private val main = Handler(Looper.getMainLooper())
    private var lastStart = 0
    // Only stops if nobody asked for the service again in the meantime.
    private val leave = Runnable { if (!needed()) stopSelfResult(lastStart) }
    private var shaking = false
    private var lastShake = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() { super.onCreate(); self = this; AudioModeWatch.hold(this) }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStart = startId
        front()
        intent?.let(DaemonReceiver::take)
        when (intent?.action) {
            RecorderDaemon.ACTION_CALL_AUDIO -> Graph.brain.onAudioMode(intent.getIntExtra("mode", 0), intent.getStringExtra("package"), CallBrain.Via.DAEMON)
            TOGGLE -> Graph.director.toggle()
            MARK -> Graph.director.mark()
            DICTATE -> Graph.director.dictate()
        }
        refresh()
        return START_NOT_STICKY
    }

    private fun needed() = Graph.recorder.active || Graph.recorder.saving || Graph.director.call.value != null

    private fun front() {
        val n = notification()
        val engine = Privileged.ready
        val mic = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val special = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        // The engine records without this app touching the microphone, so the type is only claimed when needed.
        val wanted = if (Build.VERSION.SDK_INT >= 30 && mic && (!engine || Graph.recorder.live.value?.info?.kind == Kind.MIC || Graph.recorder.live.value?.rung?.shell == false)) special or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else special
        for (type in listOf(wanted, special).distinct()) try { ServiceCompat.startForeground(this, Notifications.ID_RECORDING, n, type); return } catch (t: Exception) { Log.w(TAG, "foreground $type", t) }
    }

    fun refresh() {
        main.removeCallbacks(leave)
        val on = needed()
        if (on) Notifications.show(this, Notifications.ID_RECORDING, notification()) else main.postDelayed(leave, 2500)
        listen(Graph.recorder.active && Graph.prefs.shake.value)
    }

    private fun notification(): Notification {
        val live = Graph.recorder.live.value
        val call = Graph.director.call.value
        val info = live?.info ?: call
        val who = when { info == null -> getString(R.string.app_name); info.kind == Kind.MIC -> getString(R.string.voice_note); else -> info.name ?: info.number ?: VoipApps.label(this, info.appPackage) ?: getString(R.string.unknown_caller) }
        val b = Notifications.builder(this, Notifications.RECORDING).setContentTitle(who).setOngoing(true).setCategory(Notification.CATEGORY_SERVICE).setSilent(true)
            .setForegroundServiceBehavior(if (live != null) androidx.core.app.NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE else androidx.core.app.NotificationCompat.FOREGROUND_SERVICE_DEFERRED)
        if (live != null) {
            b.setContentText(getString(if (live.silent) R.string.notif_silent else if (live.problem) R.string.notif_problem else R.string.notif_recording)).setUsesChronometer(true).setWhen(System.currentTimeMillis() - (SystemClock.elapsedRealtime() - live.since)).setShowWhen(true)
            if (!Graph.prefs.hideControls.value || info?.kind == Kind.MIC) {
                b.addAction(R.drawable.ic_stop, getString(R.string.stop), action(this, TOGGLE))
                b.addAction(R.drawable.ic_mark, if (live.marks > 0) getString(R.string.mark_n, live.marks) else getString(R.string.mark), action(this, MARK))
            }
        } else if (call != null) {
            b.setContentText(getString(R.string.notif_not_recording)).setShowWhen(false)
            b.addAction(R.drawable.ic_record, getString(R.string.record), action(this, TOGGLE))
        } else b.setContentText(getString(if (Graph.recorder.saving) R.string.notif_saving else R.string.notif_watching)).setShowWhen(false)
        return b.build()
    }

    // Shake to mark

    private fun listen(on: Boolean) {
        if (on == shaking) return
        shaking = on
        val sm = getSystemService(SensorManager::class.java)
        if (on) sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) } else sm.unregisterListener(this)
    }

    override fun onSensorChanged(e: SensorEvent) {
        val g = sqrt(e.values[0] * e.values[0] + e.values[1] * e.values[1] + e.values[2] * e.values[2]) - SensorManager.GRAVITY_EARTH
        val now = SystemClock.elapsedRealtime()
        if (g < shakeForce(Graph.prefs.shakeLevel.value) || now - lastShake < 1200) return
        lastShake = now
        if (Graph.director.mark() && Graph.prefs.shakeVibrate.value) buzz(this)
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    override fun onDestroy() { self = null; listen(false); main.removeCallbacks(leave); AudioModeWatch.release(); super.onDestroy() }

    companion object {
        private const val TAG = "OpenACR.service"
        const val TOGGLE = "com.riyadm.openacr.TOGGLE"
        const val MARK = "com.riyadm.openacr.MARK"
        const val DICTATE = "com.riyadm.openacr.DICTATE"
        private var self: RecordingService? = null

        fun shakeForce(level: Int) = 4f + level * 0.45f

        fun buzz(ctx: Context) = runCatching { @Suppress("DEPRECATION") ctx.getSystemService(Vibrator::class.java).vibrate(VibrationEffect.createOneShot(60, VibrationEffect.DEFAULT_AMPLITUDE)) }

        fun action(ctx: Context, what: String): PendingIntent = PendingIntent.getForegroundService(ctx, what.hashCode(), Intent(ctx, RecordingService::class.java).setAction(what), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

        /** Puts the app in the foreground, by whichever way the system allows at this moment. */
        fun raise(ctx: Context) {
            self?.let { it.front(); it.refresh(); return }
            try { ContextCompat.startForegroundService(ctx, Intent(ctx, RecordingService::class.java)); return } catch (t: Exception) { Log.w(TAG, "start refused", t) }
            // The accessibility service is kept alive by the system and holds the same rights, so recording goes on without this service.
            if (CallAccessibilityService.instance == null && !Privileged.ready) Graph.log.add("warning", "The system refused the recording service. Turn off battery optimisation for OpenACR.")
        }

        fun refresh(ctx: Context) { self?.refresh() }
    }
}
