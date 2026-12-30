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
    enum class Item { ENGINE, STAND_IN, MICROPHONE, PHONE, CALL_LOG, CONTACTS, NOTIFICATIONS, LISTENER, ACCESSIBILITY, BATTERY, AUTOSTART, OVERLAY, STORAGE, SPACE }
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
            if (engine && !hasStandIn) add(Check(Item.STAND_IN, Level.PROBLEM))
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

    /** Whether something could take over the microphone if the engine stopped. */
    val hasStandIn get() = accessibilityOn || Graph.prefs.selfHeal.value && has(Manifest.permission.WRITE_SECURE_SETTINGS)

    private fun setAccessibility(on: Boolean) {
        val me = ComponentName(ctx, CallAccessibilityService::class.java)
        val others = Settings.Secure.getString(ctx.contentResolver, "enabled_accessibility_services").orEmpty().split(':').filter { it.isNotBlank() && ComponentName.unflattenFromString(it) != me }
        Settings.Secure.putString(ctx.contentResolver, "enabled_accessibility_services", (if (on) others + me.flattenToString() else others).joinToString(":"))
        if (on || others.isEmpty()) Settings.Secure.putInt(ctx.contentResolver, "accessibility_enabled", if (on) 1 else 0)
    }

    /**
     * Without the engine Android mutes the microphone during calls, for everyone but an accessibility service. So while
     * the engine is away, the app's own service stands in for it. @return whether the microphone can be used now
     */
    fun standIn(): Boolean {
        if (accessibilityOn) return true
        if (Privileged.method == null || !hasStandIn) return false
        return runCatching {
            Graph.prefs.standIn.value = true
            setAccessibility(true)
            Graph.log.add("repair", "The engine is off. The accessibility service stands in until it is back.")
        }.onFailure { Graph.prefs.standIn.value = false }.isSuccess
    }

    /** The engine is back, so the stand-in goes. One that the user switched on stays. */
    fun standDown() {
        if (!Graph.prefs.standIn.value || Graph.recorder.active || Privileged.method != null && !Privileged.ready) return
        Graph.prefs.standIn.value = false
        if (accessibilityOn) runCatching { setAccessibility(false) }
    }

    /** Says why the engine is off and what brings it back. */
    fun reason(): String = ctx.getString(when {
        Privileged.method == Privileged.Method.SHIZUKU && !Privileged.shizukuRunning -> R.string.why_shizuku
        Privileged.method == Privileged.Method.ADB && !Privileged.adb.onWifi -> R.string.why_wifi
        else -> R.string.why_engine
    })

    /** Where a tap leads that can bring the engine back. */
    private fun remedy() = (if (Privileged.method == Privileged.Method.SHIZUKU && !Privileged.shizukuRunning) ctx.packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api") else null)
        ?.let { android.app.PendingIntent.getActivity(ctx, 90, it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE) } ?: Notifications.open(ctx, "health")

    /** Before the next call, not after it: the engine is off and did not come back by itself. */
    fun engineDown() {
        val stands = standIn()
        val text = reason() + " " + ctx.getString(if (stands) R.string.stand_in_text else R.string.engine_down_text)
        Notifications.show(ctx, Notifications.ID_ATTENTION, Notifications.builder(ctx, Notifications.ATTENTION).setContentTitle(ctx.getString(R.string.engine_down)).setContentText(text).setStyle(androidx.core.app.NotificationCompat.BigTextStyle().bigText(text)).setContentIntent(remedy()).setAutoCancel(true).build())
    }

    /** During a call: not a single sound arrives. Nobody should find that out afterwards. */
    fun silentCall(on: Boolean) {
        if (!on) return Notifications.cancel(ctx, Notifications.ID_SILENT)
        val text = if (Privileged.ready) ctx.getString(R.string.silent_with_engine) else reason() + " " + ctx.getString(R.string.silent_without_engine)
        Notifications.show(ctx, Notifications.ID_SILENT, Notifications.builder(ctx, Notifications.SILENT).setContentTitle(ctx.getString(R.string.silent_title)).setContentText(text).setStyle(androidx.core.app.NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(androidx.core.app.NotificationCompat.PRIORITY_HIGH).setCategory(android.app.Notification.CATEGORY_ERROR).setContentIntent(remedy()).setAutoCancel(true).build())
    }

    /** Switches services back on that the system or a cleaner app switched off. The user agreed to this during setup. */
    @SuppressLint("ApplySharedPref")
    fun heal() {
        if (!Graph.prefs.selfHeal.value || !has(Manifest.permission.WRITE_SECURE_SETTINGS)) return
        if (Graph.prefs.hadAccessibility.value && !accessibilityOn) runCatching {
            setAccessibility(true)
            Graph.log.add("repair", "The accessibility service was off. Switched it on again.")
        }
        if (Graph.prefs.hadListener.value && !listenerOn && Privileged.ready) Graph.scope.launch { if (Privileged.prepare(listOf("notification_access")).isEmpty()) Graph.log.add("repair", "Notification access was off. Switched it on again.") }
    }

    suspend fun onDaemonReady() {
        // Needed later, at a moment when the engine is no longer there to ask.
        if (Graph.prefs.selfHeal.value && !has(Manifest.permission.WRITE_SECURE_SETTINGS)) Privileged.prepare(listOf("secure_settings"))
        standDown()
        heal(); check()
        Notifications.cancel(ctx, Notifications.ID_ATTENTION)
    }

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
    fun restartEngine(waitSeconds: Long = 0, keep: Boolean = false) {
        if (Privileged.method == null) return
        // Wireless debugging needs Wi-Fi, but not the internet, and a hotspot of another phone will do.
        val wifi = Privileged.method == Privileged.Method.ADB || Privileged.method == Privileged.Method.SHIZUKU && !Privileged.shizukuRunning && Privileged.adb.paired
        val c = if (!wifi) Constraints() else if (Build.VERSION.SDK_INT >= 28) Constraints.Builder().setRequiredNetworkRequest(NetworkRequest.Builder().removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(), NetworkType.CONNECTED).build() else Constraints(requiredNetworkType = NetworkType.CONNECTED)
        WorkManager.getInstance(ctx).enqueueUniqueWork("engine", if (keep) ExistingWorkPolicy.KEEP else ExistingWorkPolicy.REPLACE, OneTimeWorkRequestBuilder<EngineWorker>().setInitialDelay(waitSeconds, TimeUnit.SECONDS).setConstraints(c).setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS).build())
    }
}

/** Twice a day: storage rules, repairs, and the search for missed calls. */
class CareWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        if (!Graph.prefs.onboarded.value || Graph.recorder.active) return Result.success()
        Graph.keeper.heal()
        if (Privileged.method != null && !Privileged.ready) { Privileged.awaitReady(15_000); if (!Privileged.ready) Graph.keeper.restartEngine(keep = true) }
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
        // The first try after a restart of the phone often comes too early. Half a minute later it is worth telling.
        if (runAttemptCount in 1..2) Graph.keeper.engineDown() else Graph.keeper.standIn()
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
