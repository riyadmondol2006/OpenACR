package com.riyadm.openacr.detect

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.MediaRecorder
import android.speech.tts.TextToSpeech
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import com.riyadm.openacr.Graph
import com.riyadm.openacr.R
import com.riyadm.openacr.audioManager
import com.riyadm.openacr.data.Kind
import com.riyadm.openacr.data.Names
import com.riyadm.openacr.data.RuleMode
import com.riyadm.openacr.record.RecordingService
import com.riyadm.openacr.telephony
import com.riyadm.openacr.ui.overlay.Overlay
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** Acts on what [CallBrain] found out: starts and stops recordings and shows the controls. */
class CallDirector(private val ctx: Context) : CallBrain.Out {
    private val main = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val prefs get() = Graph.prefs
    private val _call = MutableStateFlow<CallInfo?>(null)
    /** The running call, recorded or not. */
    val call: StateFlow<CallInfo?> = _call
    /** Set while the app itself plays call-like sound for a test. */
    @Volatile var testing = false
    private var voice: Announcer? = null

    override fun callStarted(info: CallInfo) {
        if (testing || !prefs.onboarded.value) return
        voice?.stop(); voice = null
        _call.value = info
        Graph.geo.capture()
        // The rules only need two quick lookups, so recording begins within a few milliseconds.
        main.launch {
            val why = policy().decide(info, facts(info))
            val mark = if (info.kind == Kind.PHONE) Graph.contacts.newestLogId() else 0
            if (_call.value?.startedAt != info.startedAt) return@launch
            _call.value = _call.value?.copy(logAfter = mark)
            if (why == Policy.Why.YES) record(info.copy(logAfter = mark), ((if (info.kind == Kind.PHONE) prefs.phoneDelay else prefs.voipDelay).value * 1000).toLong())
            else { android.util.Log.i("OpenACR", "not recording: $why"); if (why != Policy.Why.OTHER_APP) showControls() }
        }
        main.launch { Graph.contacts.find(info.number)?.name?.let { n -> Graph.brain.current?.takeIf { it.startedAt == info.startedAt }?.let { callChanged(it.copy(name = n)) } } }
    }

    override fun callChanged(info: CallInfo) {
        val before = _call.value ?: return
        val named = info.copy(name = info.name ?: before.name, logAfter = before.logAfter)
        _call.value = named
        Graph.recorder.update(named)
        if (info.number != null && before.number == null || info.appPackage != before.appPackage) main.launch {
            Graph.contacts.find(info.number)?.name?.let { n -> _call.value?.let { c -> _call.value = c.copy(name = n); Graph.recorder.update(c.copy(name = n)) } }
            // The number can arrive after recording began. A caller who must not be recorded is dropped then.
            val c = _call.value ?: return@launch
            val why = policy().decide(c, facts(c))
            if (Graph.recorder.active && Graph.recorder.live.value?.info?.manual != true && (why == Policy.Why.RULE_NEVER || why == Policy.Why.APP_OFF || why == Policy.Why.OTHER_APP)) Graph.recorder.discard()
            else if (!Graph.recorder.active && why == Policy.Why.YES) record(c, 0)
        }
    }

    override fun callEnded(info: CallInfo) {
        _call.value = null
        // A voice note has nothing to do with the call.
        if (Graph.recorder.live.value?.info?.kind != Kind.MIC) Graph.recorder.stop()
        Overlay.hideControls()
        RecordingService.refresh(ctx)
    }

    override fun ringing(info: CallInfo) {
        if (testing || !prefs.onboarded.value || !prefs.announce.value) return
        val a = voice ?: Announcer(ctx).also { voice = it }
        main.launch { a.say(Graph.contacts.find(info.number)?.name ?: info.name ?: info.number ?: return@launch) }
    }

    private val mayAsk get() = ctx.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED

    override fun phoneNow(): CallBrain.Phone? {
        if (!mayAsk) return null
        @Suppress("DEPRECATION") @SuppressLint("MissingPermission")
        return when (runCatching { ctx.telephony.callState }.getOrDefault(0)) { TelephonyManager.CALL_STATE_OFFHOOK -> CallBrain.Phone.OFFHOOK; TelephonyManager.CALL_STATE_RINGING -> CallBrain.Phone.RINGING; else -> CallBrain.Phone.IDLE }
    }

    @SuppressLint("MissingPermission")
    override fun phoneCallNow(): Boolean? = if (!mayAsk) null else runCatching { ctx.getSystemService(TelecomManager::class.java).isInManagedCall }.getOrNull()

    override fun othersRecord() = ctx.audioManager.activeRecordingConfigurations.any { it.clientAudioSource == MediaRecorder.AudioSource.VOICE_COMMUNICATION || it.clientAudioSource == MediaRecorder.AudioSource.MIC } && !Graph.recorder.active

    override suspend fun waitingDeclined(since: Long) = Graph.contacts.declined(since, _call.value?.logAfter ?: 0)

    override fun audioModeNow() = ctx.audioManager.mode
    override fun ownMode() = Graph.recorder.holdsMode
    override fun isCallApp(pkg: String) = VoipApps.isCallApp(pkg)
    override fun splitCalls() = prefs.splitCalls.value

    fun stopAnnouncing() { voice?.stop(); voice = null }

    private fun policy() = Policy(
        prefs.autoRecord.value, prefs.recordIncoming.value, prefs.recordOutgoing.value, prefs.recordVoip.value, prefs.unknownNumbers.value,
        prefs.skipHeadset.value, prefs.skipSims.value, prefs.voipOff.value, prefs.otherApps.value,
    )

    private suspend fun facts(i: CallInfo): Policy.Facts {
        val rule = Names.key(i.number)?.let { Graph.db.misc().rule(it)?.record } ?: RuleMode.DEFAULT
        val known = i.number == null || !Graph.contacts.allowed || Graph.contacts.find(i.number) != null
        val notified = CallNotificationListener.showsCall(i.appPackage)
        return Policy.Facts(rule, known, prefs.skipHeadset.value && Graph.recorder.onHeadset, i.appPackage == null || isCallApp(i.appPackage) || notified)
    }

    private fun record(info: CallInfo, delayMs: Long) {
        // A call is worth more than a voice note that is still running. The note is saved.
        if (Graph.recorder.live.value?.info?.kind == Kind.MIC) Graph.recorder.stop()
        if (!Graph.recorder.start(info, delayMs)) return
        RecordingService.raise(ctx)
        showControls()
    }

    private fun showControls() {
        if (prefs.hideControls.value) return
        if (prefs.controls.value == "overlay") Overlay.showControls(ctx)
        RecordingService.raise(ctx)
    }

    // Buttons

    fun toggle() {
        if (Graph.recorder.active) { Graph.recorder.stop(); if (_call.value == null) Overlay.hideControls() }
        else {
            val info = _call.value?.copy(manual = true, startedAt = System.currentTimeMillis()) ?: CallInfo(Kind.MIC, System.currentTimeMillis(), manual = true)
            if (Graph.recorder.start(info)) RecordingService.raise(ctx)
        }
        RecordingService.refresh(ctx)
    }

    fun dictate() { if (!Graph.recorder.active) { Graph.geo.capture(); if (Graph.recorder.start(CallInfo(Kind.MIC, System.currentTimeMillis(), manual = true))) RecordingService.raise(ctx) } }

    fun mark(): Boolean = Graph.recorder.mark().also { if (it) RecordingService.refresh(ctx) }
}

/** Speaks the caller's name while the phone rings. */
private class Announcer(private val ctx: Context) {
    private var tts: TextToSpeech? = null
    private var ready = false
    private var next: String? = null
    private var said: String? = null

    fun say(who: String) {
        if (who == said) return
        said = who
        next = ctx.getString(R.string.announce_incoming, if (who.any(Char::isLetter)) who else who.toCharArray().joinToString(" "))
        if (tts == null) tts = TextToSpeech(ctx) { s ->
            ready = s == TextToSpeech.SUCCESS
            tts?.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            speak()
        } else speak()
    }

    private fun speak() {
        val t = next ?: return
        // Someone who silenced the phone does not want names read out loud.
        if (!ready || ctx.audioManager.ringerMode != android.media.AudioManager.RINGER_MODE_NORMAL) return
        next = null
        tts?.speak(t, TextToSpeech.QUEUE_FLUSH, null, "a")
        tts?.playSilentUtterance(1500, TextToSpeech.QUEUE_ADD, "s")
        tts?.speak(t, TextToSpeech.QUEUE_ADD, null, "b")
    }

    fun stop() { next = null; runCatching { tts?.stop(); tts?.shutdown() }; tts = null; ready = false }
}
