package com.riyadm.openacr

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.riyadm.openacr.data.Direction
import com.riyadm.openacr.data.Kind
import com.riyadm.openacr.detect.CallAccessibilityService
import com.riyadm.openacr.detect.CallNotificationListener
import com.riyadm.openacr.priv.Privileged
import com.riyadm.openacr.util.Notifications
import com.riyadm.openacr.util.Oem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit

/** Makes sure recording keeps working: checks, repairs what it may, and says what it cannot repair. */
class Keeper(private val ctx: Context) {
    enum class Item { ENGINE, MICROPHONE, PHONE, CALL_LOG, CONTACTS, NOTIFICATIONS, LISTENER, ACCESSIBILITY, BATTERY, AUTOSTART, OVERLAY, STORAGE, SPACE }
    enum class Level { OK, TIP, PROBLEM }
    data class Check(val item: Item, val level: Level)

    private val _checks = MutableStateFlow<List<Check>>(emptyList())
    val checks: StateFlow<List<Check>> = _checks

    fun has(p: String) = ctx.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    val accessibilityOn get() = enabled("enabled_accessibility_services", CallAccessibilityService::class.java)
    val listenerOn get() = enabled("enabled_notification_listeners", CallNotificationListener::class.java)
    val unrestricted get() = ctx.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(ctx.packageName)
    val overlayOn get() = Settings.canDrawOverlays(ctx)

    private fun enabled(key: String, cls: Class<*>): Boolean = runCatching {
        Settings.Secure.getString(ctx.contentResolver, key).orEmpty().split(':').any { ComponentName.unflattenFromString(it) == ComponentName(ctx, cls) }
    }.getOrDefault(false)

    /** Looks at everything again. The folder may be on a slow card or in a cloud, so never on the main thread. */
    fun check() { Graph.scope.launch(Dispatchers.IO) { look() } }

    private fun look() {
        val engine = Privileged.ready
        val wants = Privileged.method != null
        val p = Graph.prefs
        val list = buildList {
            fun put(i: Item, ok: Boolean, bad: Level = Level.PROBLEM) = add(Check(i, if (ok) Level.OK else bad))
            put(Item.ENGINE, engine, if (wants) Level.PROBLEM else Level.TIP)
            if (!engine) { put(Item.MICROPHONE, has(Manifest.permission.RECORD_AUDIO)); put(Item.ACCESSIBILITY, accessibilityOn) } else put(Item.MICROPHONE, has(Manifest.permission.RECORD_AUDIO), Level.TIP)
            put(Item.PHONE, has(Manifest.permission.READ_PHONE_STATE))
            put(Item.CALL_LOG, has(Manifest.permission.READ_CALL_LOG), Level.TIP)
            put(Item.CONTACTS, has(Manifest.permission.READ_CONTACTS), Level.TIP)
            put(Item.NOTIFICATIONS, Notifications.allowed(ctx), Level.TIP)
            if (p.recordVoip.value) put(Item.LISTENER, listenerOn, if (engine || accessibilityOn) Level.TIP else Level.PROBLEM)
            put(Item.BATTERY, unrestricted)
            if (Oem.autostart(ctx) != null) add(Check(Item.AUTOSTART, Level.TIP))
            if (p.controls.value == "overlay" || p.afterCall.value == "overlay") put(Item.OVERLAY, overlayOn)
            put(Item.STORAGE, Graph.library.store.pickedWorks)
            put(Item.SPACE, Graph.library.store.freeBytes > 300_000_000)
        }
        _checks.value = list
    }

    val problems get() = _checks.value.filter { it.level == Level.PROBLEM }

    /** Switches services back on that the system or a cleaner app switched off. The user agreed to this during setup. */
    @SuppressLint("ApplySharedPref")
    fun heal() {
        if (!Graph.prefs.selfHeal.value || !has(Manifest.permission.WRITE_SECURE_SETTINGS)) return
        if (Graph.prefs.hadAccessibility.value && !accessibilityOn) runCatching {
            val me = ComponentName(ctx, CallAccessibilityService::class.java).flattenToString()
            val all = Settings.Secure.getString(ctx.contentResolver, "enabled_accessibility_services").orEmpty().split(':').filter { it.isNotBlank() }
            Settings.Secure.putString(ctx.contentResolver, "enabled_accessibility_services", (all + me).joinToString(":"))
            Settings.Secure.putInt(ctx.contentResolver, "accessibility_enabled", 1)
            Graph.log.add("repair", "The accessibility service was off. Switched it on again.")
        }
        if (Graph.prefs.hadListener.value && !listenerOn && Privileged.ready) Graph.scope.launch { if (Privileged.prepare(listOf("notification_access")).isEmpty()) Graph.log.add("repair", "Notification access was off. Switched it on again.") }
    }

    fun onDaemonReady() { heal(); check(); Notifications.cancel(ctx, Notifications.ID_ATTENTION) }

    /** Compares the phone's call log with the library, so a missed call never goes unnoticed. */
    suspend fun audit() {
        val now = System.currentTimeMillis()
        val from = Graph.prefs.auditedUntil.value.takeIf { it > 0 } ?: run { Graph.prefs.auditedUntil.value = now; return }
        if (Graph.prefs.autoRecord.value != "all" || !has(Manifest.permission.READ_CALL_LOG)) { Graph.prefs.auditedUntil.value = now; return }
        val missed = Graph.contacts.calls(from, now - 60_000).filter { c ->
            c.seconds >= 5 && (c.direction == Direction.IN && Graph.prefs.recordIncoming.value || c.direction == Direction.OUT && Graph.prefs.recordOutgoing.value) &&
                Graph.db.recordings().countBetween(c.at - 20_000, c.at + c.seconds * 1000 + 90_000) == 0 &&
                com.riyadm.openacr.data.Names.key(c.number)?.let { Graph.db.misc().rule(it)?.record } != com.riyadm.openacr.data.RuleMode.NEVER
        }
        Graph.prefs.auditedUntil.value = now - 60_000
        if (missed.isEmpty() || Graph.prefs.unknownNumbers.value == "never" || Graph.prefs.skipHeadset.value || Graph.prefs.skipSims.value.isNotEmpty()) return
        missed.forEach { Graph.log.add("missed", "A call with ${it.name ?: it.number ?: "an unknown number"} was not recorded") }
        Notifications.show(ctx, Notifications.ID_ATTENTION, Notifications.builder(ctx, Notifications.ATTENTION).setContentTitle(ctx.resources.getQuantityString(R.plurals.missed_calls, missed.size, missed.size)).setContentText(ctx.getString(R.string.missed_text)).setAutoCancel(true).setContentIntent(Notifications.open(ctx, "health")).build())
    }

    fun schedule() {
        val wm = WorkManager.getInstance(ctx)
        wm.enqueueUniquePeriodicWork("care", ExistingPeriodicWorkPolicy.KEEP, PeriodicWorkRequestBuilder<CareWorker>(12, TimeUnit.HOURS).build())
        Graph.updater.schedule()
    }

    /** Brings the engine back once the phone is on Wi-Fi, which pairing needs for a moment after a restart. */
    fun restartEngine(waitSeconds: Long = 0) {
        if (Privileged.method == null) return
        // Wireless debugging needs Wi-Fi, but not the internet, and a hotspot of another phone will do.
        val c = if (Privileged.method != Privileged.Method.ADB) Constraints() else if (Build.VERSION.SDK_INT >= 28) Constraints.Builder().setRequiredNetworkRequest(NetworkRequest.Builder().removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(), NetworkType.CONNECTED).build() else Constraints(requiredNetworkType = NetworkType.CONNECTED)
        WorkManager.getInstance(ctx).enqueueUniqueWork("engine", ExistingWorkPolicy.REPLACE, OneTimeWorkRequestBuilder<EngineWorker>().setInitialDelay(waitSeconds, TimeUnit.SECONDS).setConstraints(c).setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS).build())
    }
}

/** Twice a day: storage rules, repairs, and the search for missed calls. */
class CareWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        if (!Graph.prefs.onboarded.value || Graph.recorder.active) return Result.success()
        Graph.keeper.heal()
        if (Privileged.method != null && !Privileged.ready) Privileged.awaitReady(15_000)
        Graph.recorder.collect()
        Graph.backups.enqueue()
        Graph.library.cleanup()
        Graph.library.refreshNames()
        Graph.keeper.audit()
        Graph.keeper.check()
        return Result.success()
    }
}

class EngineWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val m = Privileged.method ?: return Result.success()
        if (Privileged.ready || Privileged.connect(m)) return Result.success()
        if (runAttemptCount == 5) Notifications.show(applicationContext, Notifications.ID_ATTENTION, Notifications.builder(applicationContext, Notifications.ATTENTION).setContentTitle(applicationContext.getString(R.string.engine_down)).setContentText(applicationContext.getString(R.string.engine_down_text)).setContentIntent(Notifications.open(applicationContext, "health")).setAutoCancel(true).build())
        // Never gives up; the pauses grow up to five hours.
        return Result.retry()
    }
}

/** After a restart or an update everything is put back in place. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        if (!Graph.prefs.onboarded.value) return
        val pending = goAsync()
        Graph.scope.launch {
            try { delay(500); Graph.keeper.heal(); Graph.keeper.restartEngine(); Graph.keeper.schedule() } finally { pending.finish() }
        }
    }
}
