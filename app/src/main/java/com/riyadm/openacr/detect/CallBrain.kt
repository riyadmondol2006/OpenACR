package com.riyadm.openacr.detect

import com.riyadm.openacr.data.Direction
import com.riyadm.openacr.data.Kind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

data class CallInfo(
    val kind: Kind, val startedAt: Long, val direction: Direction = Direction.UNKNOWN, val number: String? = null, val name: String? = null,
    val appPackage: String? = null, val sim: String? = null, val manual: Boolean = false,
)

/**
 * Works out when a call starts and ends.
 *
 * Several independent signals feed it: phone state broadcasts, the audio mode, call notifications, the app on screen
 * and the recording engine. Any one of them is enough, so a signal that a phone maker blocks does not cost a
 * recording. All calls must come from one thread.
 */
class CallBrain(private val scope: CoroutineScope, private val now: () -> Long, private val out: Out) {
    enum class Via { SYSTEM, DAEMON }
    enum class Phone { IDLE, RINGING, OFFHOOK }

    interface Out {
        fun callStarted(info: CallInfo)
        fun callChanged(info: CallInfo)
        fun callEnded(info: CallInfo)
        fun ringing(info: CallInfo)
        /** What the phone says right now, for signals that may have been missed. */
        fun phoneNow(): Phone
        fun audioModeNow(): Int
        /** True when [pkg] is an app that makes calls, or one the user added. */
        fun isCallApp(pkg: String): Boolean
        fun splitCalls(): Boolean
    }

    var current: CallInfo? = null
        private set
    private var phone = Phone.IDLE
    private var ringingNumber: String? = null
    private var waitingNumber: String? = null
    private var mode = NORMAL
    private var modeApp: String? = null
    private var foreground: String? = null
    private var foregroundAt = 0L
    private var pendingStart: Job? = null
    private var pendingEnd: Job? = null
    private var pendingPhone: Job? = null

    private class Note(val pkg: String, val name: String?, val incoming: Boolean, val at: Long)
    private val notes = LinkedHashMap<String, Note>()

    // Phone calls

    fun onPhone(state: Phone, number: String?, sim: String? = null) {
        val num = number?.takeIf { it.isNotBlank() }
        when (state) {
            Phone.RINGING -> if (phone == Phone.OFFHOOK) waitingNumber = num ?: waitingNumber.orEmpty() else {
                if (num != null) ringingNumber = num
                if (phone != Phone.RINGING || num != null) out.ringing(CallInfo(Kind.PHONE, now(), Direction.IN, ringingNumber, sim = sim))
                phone = Phone.RINGING
            }
            Phone.OFFHOOK -> {
                val was = phone
                phone = Phone.OFFHOOK
                val cur = current
                if (cur?.kind == Kind.PHONE) {
                    val second = waitingNumber
                    if (second != null) {
                        waitingNumber = null
                        if (out.splitCalls()) { end(); begin(CallInfo(Kind.PHONE, now(), Direction.IN, second.ifEmpty { null }, sim = sim)) }
                    } else if (num != null && cur.number == null) change(cur.copy(number = num))
                } else {
                    if (cur != null) end() // the phone call takes over from an internet call
                    val incoming = was == Phone.RINGING
                    begin(CallInfo(Kind.PHONE, now(), if (incoming) Direction.IN else Direction.OUT, num ?: ringingNumber.takeIf { incoming }, sim = sim))
                }
            }
            Phone.IDLE -> {
                phone = Phone.IDLE
                ringingNumber = null
                waitingNumber = null
                if (current?.kind == Kind.PHONE) { end(); reconsider() }
            }
        }
    }

    // Internet calls

    fun onAudioMode(newMode: Int, app: String?, via: Via) {
        if (app != null) modeApp = app
        else if (newMode != mode && newMode != IN_COMMUNICATION) modeApp = null
        mode = newMode
        if (newMode == IN_CALL && phone != Phone.OFFHOOK || newMode == NORMAL && phone != Phone.IDLE) {
            // Catches phones that withhold the call broadcast from apps.
            pendingPhone?.cancel()
            pendingPhone = scope.launch {
                delay(900)
                val real = out.phoneNow()
                if (real != phone && real != Phone.RINGING) onPhone(real, null)
            }
        }
        reconsider()
        val cur = current
        if (cur?.kind == Kind.VOIP && cur.appPackage == null && app != null) change(cur.copy(appPackage = app))
    }

    fun onNotification(key: String, pkg: String, name: String?, incoming: Boolean) {
        val first = key !in notes
        notes[key] = Note(pkg, name ?: notes[key]?.name, incoming, now())
        if (incoming && first && current == null) out.ringing(CallInfo(Kind.VOIP, now(), Direction.IN, name = name, appPackage = pkg))
        val cur = current
        if (cur?.kind == Kind.VOIP && (cur.appPackage == null || cur.appPackage == pkg)) {
            if (cur.name == null && name != null || cur.appPackage == null) change(cur.copy(name = cur.name ?: name, appPackage = pkg))
        } else reconsider()
    }

    fun onNotificationGone(key: String) { notes.remove(key); reconsider() }

    fun onForeground(pkg: String) { foreground = pkg; foregroundAt = now() }

    /** A name read off the call screen, for apps that show no call notification. */
    fun onScreenName(pkg: String, name: String) {
        val cur = current ?: return
        if (cur.kind == Kind.VOIP && cur.name == null && (cur.appPackage == null || cur.appPackage == pkg)) change(cur.copy(name = name, appPackage = pkg))
    }

    private fun callingApp(): String? = modeApp ?: notes.values.lastOrNull { !it.incoming }?.pkg ?: notes.values.lastOrNull()?.pkg ?: foreground?.takeIf { out.isCallApp(it) }

    /** Starts or ends an internet call if the signals say so, after giving short flickers time to settle. */
    private fun reconsider() {
        val talking = phone == Phone.IDLE && mode == IN_COMMUNICATION
        val cur = current
        if (talking) {
            pendingEnd?.cancel(); pendingEnd = null
            if (cur == null && pendingStart?.isActive != true) pendingStart = scope.launch {
                delay(350)
                if (current != null || mode != IN_COMMUNICATION || phone != Phone.IDLE) return@launch
                val app = callingApp()
                val note = notes.values.lastOrNull { app == null || it.pkg == app }
                val incoming = notes.values.any { it.incoming && it.pkg == app }
                begin(CallInfo(Kind.VOIP, now(), if (incoming) Direction.IN else Direction.UNKNOWN, name = note?.name, appPackage = app))
            }
        } else {
            pendingStart?.cancel(); pendingStart = null
            if (cur?.kind == Kind.VOIP && pendingEnd?.isActive != true) pendingEnd = scope.launch {
                delay(1500)
                // Some apps drop the mode for a moment while switching to a headset.
                if (current?.kind == Kind.VOIP && out.audioModeNow() != IN_COMMUNICATION) end() else mode = out.audioModeNow()
            }
        }
    }

    /** Called when the app's process starts, to pick up a call that is already running. */
    fun resync() {
        val p = out.phoneNow()
        if (p == Phone.OFFHOOK && phone != Phone.OFFHOOK) onPhone(p, null)
        val m = out.audioModeNow()
        if (m != mode) onAudioMode(m, null, Via.SYSTEM)
    }

    private fun begin(info: CallInfo) { pendingStart?.cancel(); pendingStart = null; current = info; out.callStarted(info) }
    private fun change(info: CallInfo) { current = info; out.callChanged(info) }
    private fun end() { val c = current ?: return; pendingEnd?.cancel(); pendingEnd = null; current = null; out.callEnded(c) }

    companion object {
        const val NORMAL = 0
        const val IN_CALL = 2
        const val IN_COMMUNICATION = 3
    }
}
