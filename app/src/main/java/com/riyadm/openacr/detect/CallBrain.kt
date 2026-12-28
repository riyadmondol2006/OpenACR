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
    /** Newest call log entry when the call began. The entry of this call comes after it. */
    val logAfter: Long = 0,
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
        /** What the phone says right now, for signals that may have been missed. Null when the app may not ask. */
        fun phoneNow(): Phone?
        /** Whether the running call belongs to the phone itself. Calling apps can report theirs to the system too. */
        fun phoneCallNow(): Boolean?
        fun audioModeNow(): Int
        /** True while OpenACR itself changed the audio mode to hear better. */
        fun ownMode(): Boolean
        /** True while another app uses the microphone. */
        fun othersRecord(): Boolean
        /** True when [pkg] is an app that makes calls, or one the user added. */
        fun isCallApp(pkg: String): Boolean
        fun splitCalls(): Boolean
        /** Whether the call that was waiting since [since] was turned down. */
        suspend fun waitingDeclined(since: Long): Boolean
    }

    var current: CallInfo? = null
        private set
    private var phone = Phone.IDLE
    private var ringingNumber: String? = null
    private var waitingNumber: String? = null
    private var waitingSince = 0L
    private var mode = NORMAL
    private var modeApp: String? = null
    private var foreground: String? = null
    private var pendingStart: Job? = null
    private var pendingEnd: Job? = null
    private var pendingPhone: Job? = null
    private var pendingSplit: Job? = null
    private var watch: Job? = null
    /** The call was found by its notification alone, because the app never changes the audio mode. */
    private var byNotice = false

    private class Note(val pkg: String, val name: String?, val incoming: Boolean, val at: Long)
    private val notes = LinkedHashMap<String, Note>()

    // Phone calls

    fun onPhone(state: Phone, number: String?, sim: String? = null) {
        val num = number?.takeIf { it.isNotBlank() }
        when (state) {
            Phone.RINGING -> if (phone == Phone.OFFHOOK) { waitingNumber = num ?: waitingNumber.orEmpty(); waitingSince = now() } else {
                if (num == null && out.phoneCallNow() == false) return // an app announces its own call; its audio will tell
                if (num != null) ringingNumber = num
                if (phone != Phone.RINGING || num != null) out.ringing(CallInfo(Kind.PHONE, now(), Direction.IN, ringingNumber, sim = sim))
                phone = Phone.RINGING
            }
            Phone.OFFHOOK -> {
                if (phone != Phone.OFFHOOK && num == null && out.phoneCallNow() == false && out.audioModeNow() != IN_CALL) return makeSure(sim)
                offHook(num, sim)
            }
            Phone.IDLE -> {
                pendingPhone?.cancel(); pendingSplit?.cancel()
                phone = Phone.IDLE
                ringingNumber = null
                waitingNumber = null
                if (current?.kind == Kind.PHONE) end()
                reconsider()
            }
        }
    }

    private fun offHook(num: String?, sim: String?) {
        pendingPhone?.cancel()
        val was = phone
        phone = Phone.OFFHOOK
        val cur = current
        if (cur?.kind != Kind.PHONE) {
            if (cur != null) end() // the phone call takes over from an internet call
            val incoming = was == Phone.RINGING
            return begin(CallInfo(Kind.PHONE, now(), if (incoming) Direction.IN else Direction.OUT, num ?: ringingNumber.takeIf { incoming }, sim = sim))
        }
        val second = waitingNumber
        if (second == null) { if (num != null && cur.number == null) change(cur.copy(number = num)); return }
        waitingNumber = null
        if (!out.splitCalls()) return
        // Taking and turning down a waiting call look the same here. The call log knows a moment later.
        val since = waitingSince
        pendingSplit?.cancel()
        pendingSplit = scope.launch {
            delay(2500)
            if (current?.kind != Kind.PHONE || out.waitingDeclined(since) || current?.kind != Kind.PHONE) return@launch
            end()
            begin(CallInfo(Kind.PHONE, now(), Direction.IN, second.ifEmpty { null }, sim = sim))
        }
    }

    /** The system reports a call that is not the phone's own. Wait for the audio mode to tell, and record when in doubt. */
    private fun makeSure(sim: String?) {
        pendingPhone?.cancel()
        pendingPhone = scope.launch {
            repeat(5) {
                delay(600)
                when (out.audioModeNow()) { IN_CALL -> return@launch offHook(null, sim); IN_COMMUNICATION -> return@launch }
                if (out.phoneCallNow() == true) return@launch offHook(null, sim)
            }
            if (out.phoneNow() == Phone.OFFHOOK && current == null && out.audioModeNow() != IN_COMMUNICATION) offHook(null, sim)
        }
    }

    // Internet calls

    fun onAudioMode(newMode: Int, app: String?, @Suppress("UNUSED_PARAMETER") via: Via) {
        if (newMode == IN_COMMUNICATION && current?.kind != Kind.VOIP && out.ownMode()) return
        if (newMode == IN_COMMUNICATION && current?.kind == Kind.PHONE) {
            // Not a call of the phone itself after all, or one that ended on top of an internet call.
            if (out.phoneCallNow() == false) { pendingPhone?.cancel(); pendingSplit?.cancel(); phone = Phone.IDLE; ringingNumber = null; waitingNumber = null; end() }
        }
        if (app != null) modeApp = app
        else if (newMode != mode && newMode != IN_COMMUNICATION) modeApp = null
        mode = newMode
        if (newMode == IN_CALL && phone != Phone.OFFHOOK || newMode == NORMAL && phone != Phone.IDLE) {
            // Catches phones that withhold the call broadcast from apps.
            pendingPhone?.cancel()
            pendingPhone = scope.launch {
                delay(900)
                val real = out.phoneNow() ?: when (out.audioModeNow()) { IN_CALL -> Phone.OFFHOOK; NORMAL -> Phone.IDLE; else -> return@launch }
                if (real == phone || real == Phone.RINGING) return@launch
                if (real == Phone.OFFHOOK) offHook(null, null) else onPhone(real, null)
            }
        }
        reconsider()
        val cur = current
        // Another recorder or an assistant may have been taken for the caller at first.
        if (cur?.kind == Kind.VOIP && app != null && app != cur.appPackage && (cur.appPackage == null || out.isCallApp(app) && !out.isCallApp(cur.appPackage))) change(cur.copy(appPackage = app))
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

    fun onForeground(pkg: String) { foreground = pkg }

    /** A name read off the call screen, for apps that show no call notification. */
    fun onScreenName(pkg: String, name: String) {
        val cur = current ?: return
        if (cur.kind == Kind.VOIP && cur.name == null && (cur.appPackage == null || cur.appPackage == pkg)) change(cur.copy(name = name, appPackage = pkg))
    }

    /** Someone started or stopped using the microphone. */
    fun onMicrophone() = reconsider()

    private fun callingApp(): String? = modeApp ?: notes.values.lastOrNull { !it.incoming }?.pkg ?: notes.values.lastOrNull()?.pkg ?: foreground?.takeIf { out.isCallApp(it) }

    /** A running call that is only visible by its notification: some apps never tell the audio system. */
    private fun noticed() = notes.values.any { !it.incoming && out.isCallApp(it.pkg) } && (byNotice || out.othersRecord())

    /** Starts or ends an internet call if the signals say so, after giving short flickers time to settle. */
    private fun reconsider() {
        val free = phone == Phone.IDLE && mode != IN_CALL
        val talking = free && (mode == IN_COMMUNICATION || noticed())
        val cur = current
        if (talking) {
            pendingEnd?.cancel(); pendingEnd = null
            if (cur == null && pendingStart?.isActive != true) pendingStart = scope.launch {
                val quiet = mode != IN_COMMUNICATION
                delay(if (quiet) 1500 else 350)
                if (current != null || phone != Phone.IDLE || mode == IN_CALL || mode != IN_COMMUNICATION && !noticed()) return@launch
                byNotice = mode != IN_COMMUNICATION
                val app = callingApp()
                val note = notes.values.lastOrNull { app == null || it.pkg == app }
                val incoming = notes.values.any { it.incoming && it.pkg == app }
                begin(CallInfo(Kind.VOIP, now(), if (incoming) Direction.IN else Direction.UNKNOWN, name = note?.name, appPackage = app))
            }
        } else {
            pendingStart?.cancel(); pendingStart = null
            // While the phone rings, the internet call goes on.
            if (cur?.kind == Kind.VOIP && pendingEnd?.isActive != true) pendingEnd = scope.launch {
                delay(1500)
                // Some apps drop the mode for a moment while switching to a headset.
                mode = out.audioModeNow()
                if (current?.kind == Kind.VOIP && phone != Phone.RINGING && mode != IN_COMMUNICATION && (phone != Phone.IDLE || !noticed())) end()
            }
        }
    }

    /** Called when the app's process starts, to pick up a call that is already running. */
    fun resync() {
        if (out.phoneNow() == Phone.OFFHOOK && phone != Phone.OFFHOOK) onPhone(Phone.OFFHOOK, null)
        val m = out.audioModeNow()
        if (m != mode) onAudioMode(m, null, Via.SYSTEM)
    }

    private fun begin(info: CallInfo) {
        pendingStart?.cancel(); pendingStart = null
        current = info
        out.callStarted(info)
        // Older versions do not report every change of the mode. During an app call a look every few seconds is cheap.
        watch?.cancel()
        if (info.kind == Kind.VOIP) watch = scope.launch { while (current?.kind == Kind.VOIP) { delay(3000); val m = out.audioModeNow(); if (m != mode) onAudioMode(m, null, Via.SYSTEM) } }
    }

    private fun change(info: CallInfo) { current = info; out.callChanged(info) }

    private fun end() {
        val c = current ?: return
        pendingEnd?.cancel(); pendingEnd = null
        watch?.cancel(); watch = null
        byNotice = false
        current = null
        out.callEnded(c)
    }

    companion object {
        const val NORMAL = 0
        const val IN_CALL = 2
        const val IN_COMMUNICATION = 3
    }
}
