package com.riyadm.openacr.detect

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Notification
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.AudioRecordingConfiguration
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.telephony.TelephonyManager
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import com.riyadm.openacr.Graph
import com.riyadm.openacr.audioManager
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Wakes the app for every phone call, even when nothing of it is running. */
class PhoneStateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != TelephonyManager.ACTION_PHONE_STATE_CHANGED) return
        val state = when (intent.getStringExtra(TelephonyManager.EXTRA_STATE)) {
            TelephonyManager.EXTRA_STATE_RINGING -> CallBrain.Phone.RINGING
            TelephonyManager.EXTRA_STATE_OFFHOOK -> CallBrain.Phone.OFFHOOK
            TelephonyManager.EXTRA_STATE_IDLE -> CallBrain.Phone.IDLE
            else -> return
        }
        @Suppress("DEPRECATION") val number = intent.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER)
        if (state != CallBrain.Phone.RINGING) Graph.director.stopAnnouncing()
        Graph.brain.onPhone(state, number)
    }
}

/**
 * Notices internet calls by the phone's audio mode. Costs nothing while idle, the system calls when something changes.
 * Runs wherever a part of the app is kept alive by the system.
 */
object AudioModeWatch {
    private val main = Handler(Looper.getMainLooper())
    private var holders = 0
    private var stop: (() -> Unit)? = null

    fun hold(ctx: Context) {
        if (holders++ > 0) return
        val am = ctx.applicationContext.audioManager
        fun report() = Graph.brain.onAudioMode(am.mode, null, CallBrain.Via.SYSTEM)
        // Some versions report the end of a mode only a little after the last sound stopped.
        val later = Runnable { report() }
        fun soon() { report(); Graph.brain.onMicrophone(); main.removeCallbacks(later); main.postDelayed(later, 1000) }
        val r = object : AudioManager.AudioRecordingCallback() { override fun onRecordingConfigChanged(c: MutableList<AudioRecordingConfiguration>?) = soon() }
        am.registerAudioRecordingCallback(r, main)
        if (Build.VERSION.SDK_INT >= 31) {
            val l = AudioManager.OnModeChangedListener { report() }
            am.addOnModeChangedListener({ main.post(it) }, l)
            stop = { am.removeOnModeChangedListener(l); am.unregisterAudioRecordingCallback(r); main.removeCallbacks(later) }
        } else {
            val p = object : AudioManager.AudioPlaybackCallback() { override fun onPlaybackConfigChanged(c: MutableList<AudioPlaybackConfiguration>?) = soon() }
            am.registerAudioPlaybackCallback(p, main)
            stop = { am.unregisterAudioRecordingCallback(r); am.unregisterAudioPlaybackCallback(p); main.removeCallbacks(later) }
        }
        main.post { Graph.brain.resync() }
    }

    fun release() { if (--holders <= 0) { holders = 0; stop?.invoke(); stop = null } }
}

/** Reads who is calling from call notifications. Works with any app that shows one. */
class CallNotificationListener : NotificationListenerService() {
    override fun onListenerConnected() {
        running = true
        Graph.prefs.hadListener.value = true
        AudioModeWatch.hold(this)
        runCatching {
            val all = activeNotifications ?: return
            all.forEach(::look)
            val there = all.map { it.key }
            calls.keys.filter { it !in there }.forEach(::gone)
        }
    }

    override fun onListenerDisconnected() {
        if (!running) return
        running = false
        AudioModeWatch.release()
        // Usually it is connected again in a moment. If not, what it reported last must not count forever.
        main.postDelayed({ if (!running) calls.keys.toList().forEach(::gone) }, 15_000)
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) { sbn?.let(::look) }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) { sbn?.key?.let(::gone) }

    private fun gone(key: String) { if (calls.remove(key) != null) Graph.brain.onNotificationGone(key) }

    private fun look(sbn: StatusBarNotification) {
        if (sbn.packageName == packageName) return
        val n = sbn.notification ?: return
        val style = n.extras.getString(Notification.EXTRA_TEMPLATE).orEmpty().endsWith("CallStyle")
        val isCall = style || n.category == Notification.CATEGORY_CALL && (n.flags and (Notification.FLAG_ONGOING_EVENT or Notification.FLAG_FOREGROUND_SERVICE) != 0 || n.fullScreenIntent != null)
        // The same notification may turn into an ordinary one when the call is over.
        if (!isCall) return gone(sbn.key)
        if (sbn.packageName in DIALERS) return
        if (sbn.packageName !in VoipApps.known && isDialer(sbn.packageName)) return
        val person = if (Build.VERSION.SDK_INT >= 31) @Suppress("DEPRECATION") n.extras.getParcelable<android.app.Person>(Notification.EXTRA_CALL_PERSON)?.name?.toString() else null
        val title = n.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim()
        val app = VoipApps.label(this, sbn.packageName)
        val name = person ?: title?.takeIf { it.isNotEmpty() && !it.equals(app, true) }
        val incoming = n.fullScreenIntent != null || n.extras.getInt(Notification.EXTRA_CALL_TYPE, 0) == Notification.CallStyle.CALL_TYPE_INCOMING
        calls[sbn.key] = sbn.packageName
        Graph.brain.onNotification(sbn.key, sbn.packageName, name, incoming)
    }

    private fun isDialer(pkg: String) = pkg == runCatching { getSystemService(android.telecom.TelecomManager::class.java).defaultDialerPackage }.getOrNull()

    companion object {
        @Volatile var running = false
            private set
        private val main by lazy { Handler(Looper.getMainLooper()) }
        private val calls = HashMap<String, String>()
        private val DIALERS = setOf("com.android.dialer", "com.google.android.dialer", "com.samsung.android.incallui", "com.samsung.android.dialer", "com.android.incallui", "com.android.server.telecom", "com.android.phone")
        fun showsCall(pkg: String?) = pkg != null && calls.containsValue(pkg)
    }
}

/**
 * Lets the app hear calls without shell rights, and keeps it alive. It only receives events of call apps, and only
 * the change of a screen, so it stays silent for everything else the phone does.
 */
class CallAccessibilityService : AccessibilityService() {
    private var watch: Job? = null
    private var lastKey = 0
    private var lastDown = 0L

    override fun onServiceConnected() {
        instance = this
        if (!Graph.prefs.standIn.value) Graph.prefs.hadAccessibility.value = true
        AudioModeWatch.hold(this)
        watch = Graph.scope.launch(kotlinx.coroutines.Dispatchers.Main) { launch { Graph.prefs.voipExtra.flow.collect { configure() } }; launch { Graph.prefs.volumeKeys.flow.collect { configure() } } }
    }

    private fun configure() {
        val i = serviceInfo ?: return
        i.eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        i.packageNames = (VoipApps.known.keys + Graph.prefs.voipExtra.value).toTypedArray()
        val keys = AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
        i.flags = AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or if (Graph.prefs.volumeKeys.value) keys else 0
        serviceInfo = i
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString() ?: return
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        Graph.brain.onForeground(pkg)
        val c = Graph.brain.current ?: return
        if (c.name == null && c.appPackage.let { it == null || it == pkg }) readName(pkg)
    }

    private fun readName(pkg: String) = runCatching {
        val root = rootInActiveWindow ?: return@runCatching
        for (v in VoipApps.nameViews[pkg].orEmpty()) {
            val t = root.findAccessibilityNodeInfosByViewId("$pkg:id/$v").firstNotNullOfOrNull { it.text?.toString()?.trim()?.ifEmpty { null } } ?: continue
            Graph.brain.onScreenName(pkg, t)
            break
        }
    }

    /** Pressing a volume key twice during a call starts or stops recording. The key still changes the volume. */
    override fun onKeyEvent(event: KeyEvent): Boolean {
        val volume = event.keyCode == KeyEvent.KEYCODE_VOLUME_UP || event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
        if (!volume || event.action != KeyEvent.ACTION_DOWN || event.repeatCount > 0 || !Graph.prefs.volumeKeys.value) return false
        if (event.keyCode == lastKey && event.eventTime - lastDown < 450 && Graph.director.call.value != null) { lastKey = 0; Graph.director.toggle() } else { lastKey = event.keyCode; lastDown = event.eventTime }
        return false
    }

    override fun onInterrupt() {}

    override fun onUnbind(intent: Intent?): Boolean { gone(); return super.onUnbind(intent) }
    override fun onDestroy() { gone(); super.onDestroy() }
    private fun gone() { if (instance === this) { instance = null; watch?.cancel(); AudioModeWatch.release() } }

    companion object {
        @Volatile var instance: CallAccessibilityService? = null
            private set
    }
}
