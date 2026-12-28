package com.riyadm.openacr

import com.riyadm.openacr.data.Direction
import com.riyadm.openacr.data.Kind
import com.riyadm.openacr.data.RuleMode
import com.riyadm.openacr.detect.CallBrain
import com.riyadm.openacr.detect.CallBrain.Phone
import com.riyadm.openacr.detect.CallBrain.Via
import com.riyadm.openacr.detect.CallInfo
import com.riyadm.openacr.detect.Policy
import com.riyadm.openacr.record.sameCall
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CallTest {
    private class Rec(var split: Boolean = false) : CallBrain.Out {
        val log = ArrayList<String>()
        var last: CallInfo? = null
        var phone: Phone? = Phone.IDLE
        var mode = 0
        var own: Boolean? = true
        var micBusy = false
        var declined = false
        var selfMode = false
        override fun ownMode() = selfMode
        override fun callStarted(info: CallInfo) { last = info; log += "start ${info.kind} ${info.direction} ${info.number ?: info.name ?: info.appPackage}" }
        override fun callChanged(info: CallInfo) { last = info; log += "change" }
        override fun callEnded(info: CallInfo) { log += "end" }
        override fun ringing(info: CallInfo) { log += "ring ${info.number ?: info.name}" }
        override fun phoneNow() = phone
        override fun audioModeNow() = mode
        override fun phoneCallNow() = own
        override fun othersRecord() = micBusy
        override suspend fun waitingDeclined(since: Long) = declined
        override fun isCallApp(pkg: String) = pkg == "com.whatsapp"
        override fun splitCalls() = split
    }

    private fun play(r: Rec = Rec(), block: TestScope.(CallBrain, Rec) -> Unit) = runTest { block(CallBrain(backgroundScope, { currentTime }, r), r) }
    private fun Rec.starts() = log.count { it.startsWith("start") }
    private fun Rec.ends() = log.count { it == "end" }

    @Test fun incomingCallGetsNumberWhicheverBroadcastHasIt() = play { b, r ->
        b.onPhone(Phone.RINGING, null); b.onPhone(Phone.RINGING, "+49170"); b.onPhone(Phone.OFFHOOK, null); b.onPhone(Phone.IDLE, null)
        assertEquals(listOf("ring null", "ring +49170", "start PHONE IN +49170", "end"), r.log)
    }

    @Test fun outgoingCallNumberMayComeLate() = play { b, r ->
        b.onPhone(Phone.OFFHOOK, null); b.onPhone(Phone.OFFHOOK, "123456")
        assertEquals(1, r.starts()); assertEquals(Direction.OUT, r.last!!.direction); assertEquals("123456", r.last!!.number)
    }

    @Test fun missedCallRecordsNothing() = play { b, r -> b.onPhone(Phone.RINGING, "1"); b.onPhone(Phone.IDLE, "1"); assertEquals(0, r.starts()) }

    @Test fun secondCallIsSplitOnlyWhenWanted() {
        play(Rec(true)) { b, r -> b.onPhone(Phone.OFFHOOK, "111"); b.onPhone(Phone.RINGING, "222"); b.onPhone(Phone.OFFHOOK, null); advanceTimeBy(3000); b.onPhone(Phone.IDLE, null); assertEquals(2, r.starts()); assertEquals(2, r.ends()); assertEquals("222", r.last!!.number) }
        play(Rec(true)) { b, r -> r.declined = true; b.onPhone(Phone.OFFHOOK, "111"); b.onPhone(Phone.RINGING, "222"); b.onPhone(Phone.OFFHOOK, null); advanceTimeBy(9000); b.onPhone(Phone.IDLE, null); assertEquals("a declined call splits nothing", 1, r.starts()); assertEquals("111", r.last!!.number) }
        play(Rec(false)) { b, r -> b.onPhone(Phone.OFFHOOK, "111"); b.onPhone(Phone.RINGING, "222"); b.onPhone(Phone.OFFHOOK, null); b.onPhone(Phone.IDLE, null); assertEquals(1, r.starts()); assertEquals(1, r.ends()) }
    }

    @Test fun appCallStartsAndEndsWithTheAudioMode() = play { b, r ->
        r.mode = 3; b.onAudioMode(3, "com.whatsapp", Via.DAEMON); advanceTimeBy(400)
        assertEquals(1, r.starts()); assertEquals("com.whatsapp", r.last!!.appPackage)
        r.mode = 0; b.onAudioMode(0, null, Via.DAEMON); advanceTimeBy(1600); assertEquals(1, r.ends())
    }

    @Test fun shortFlickersDoNotCutACall() = play { b, r ->
        r.mode = 3; b.onAudioMode(3, null, Via.SYSTEM); advanceTimeBy(400)
        r.mode = 0; b.onAudioMode(0, null, Via.SYSTEM); advanceTimeBy(700)
        r.mode = 3; b.onAudioMode(3, null, Via.SYSTEM); advanceTimeBy(5000)
        assertEquals(1, r.starts()); assertEquals(0, r.ends())
    }

    @Test fun appCallGoesOnWhileThePhoneRings() = play { b, r ->
        r.mode = 3; b.onAudioMode(3, "com.whatsapp", Via.DAEMON); advanceTimeBy(400)
        r.mode = 1; b.onAudioMode(1, null, Via.DAEMON); b.onPhone(Phone.RINGING, "111"); advanceTimeBy(25_000); assertEquals(0, r.ends())
        b.onPhone(Phone.IDLE, null); r.mode = 3; b.onAudioMode(3, "com.whatsapp", Via.DAEMON); advanceTimeBy(9000)
        assertEquals(1, r.starts()); assertEquals(0, r.ends())
        r.mode = 0; b.onAudioMode(0, null, Via.DAEMON); advanceTimeBy(2000); assertEquals(1, r.ends())
    }

    @Test fun appCallTakenForAPhoneCallIsPutRight() = play { b, r ->
        r.own = false; r.phone = Phone.OFFHOOK
        b.onPhone(Phone.OFFHOOK, null); advanceTimeBy(5000); assertEquals(Kind.PHONE, r.last!!.kind)
        r.mode = 3; b.onAudioMode(3, "com.whatsapp", Via.DAEMON); advanceTimeBy(1000)
        assertEquals(Kind.VOIP, r.last!!.kind); assertEquals("com.whatsapp", r.last!!.appPackage); assertEquals(1, r.ends())
    }

    @Test fun ownChangeOfTheModeIsNoCall() = play { b, r ->
        r.phone = Phone.OFFHOOK; r.mode = 2; b.onPhone(Phone.OFFHOOK, "1"); b.onAudioMode(2, null, Via.SYSTEM)
        r.selfMode = true; r.mode = 3; b.onAudioMode(3, null, Via.SYSTEM); advanceTimeBy(5000)
        r.phone = Phone.IDLE; b.onPhone(Phone.IDLE, null); advanceTimeBy(600)
        r.selfMode = false; r.mode = 0; b.onAudioMode(0, null, Via.SYSTEM); advanceTimeBy(5000)
        assertEquals(1, r.starts()); assertEquals(1, r.ends())
    }

    @Test fun realCallerReplacesAWrongGuess() = play { b, r ->
        r.mode = 3; b.onAudioMode(3, "com.other.recorder", Via.DAEMON); advanceTimeBy(400)
        b.onAudioMode(3, "com.whatsapp", Via.DAEMON); assertEquals("com.whatsapp", r.last!!.appPackage)
        b.onAudioMode(3, "com.other.recorder", Via.DAEMON); assertEquals("com.whatsapp", r.last!!.appPackage)
    }

    @Test fun onlyPiecesOfOneCallAreJoined() {
        val a = CallInfo(Kind.PHONE, 1, number = "+4917012345678", logAfter = 7)
        assertEquals(true, a.sameCall(a.copy(startedAt = 9, number = null)))
        assertEquals("another entry in the call log since", false, a.sameCall(a.copy(logAfter = 8)))
        assertEquals(false, a.sameCall(a.copy(number = "+4917099999999")))
        val v = CallInfo(Kind.VOIP, 1, appPackage = "com.whatsapp", name = "Ana")
        assertEquals(true, v.sameCall(v.copy(name = null))); assertEquals(false, v.sameCall(v.copy(name = "Ben"))); assertEquals(false, v.sameCall(a))
    }

    @Test fun leavingTheCallScreenKeepsRecording() = play { b, r ->
        b.onForeground("com.whatsapp"); r.mode = 3; b.onAudioMode(3, null, Via.SYSTEM); advanceTimeBy(400)
        assertEquals("com.whatsapp", r.last!!.appPackage)
        b.onForeground("com.android.chrome"); advanceTimeBy(60_000); assertEquals(0, r.ends())
    }

    @Test fun nameComesFromTheNotificationBeforeOrAfter() {
        play { b, r -> b.onNotification("k", "com.whatsapp", "Anna", true); r.mode = 3; b.onAudioMode(3, null, Via.SYSTEM); advanceTimeBy(400); assertEquals("Anna", r.last!!.name); assertEquals(Direction.IN, r.last!!.direction); assertEquals("ring Anna", r.log[0]) }
        play { b, r -> r.mode = 3; b.onAudioMode(3, null, Via.SYSTEM); advanceTimeBy(400); assertNull(r.last!!.name); b.onNotification("k", "com.whatsapp", "Ben", false); assertEquals("Ben", r.last!!.name); assertEquals(1, r.starts()) }
    }

    @Test fun phoneCallTakesOverFromAppCallAndBack() = play { b, r ->
        r.mode = 3; b.onAudioMode(3, "com.whatsapp", Via.SYSTEM); advanceTimeBy(400)
        r.phone = Phone.OFFHOOK; r.mode = 2; b.onPhone(Phone.OFFHOOK, "5"); b.onAudioMode(2, null, Via.SYSTEM); advanceTimeBy(3000)
        assertEquals(Kind.PHONE, r.last!!.kind); assertEquals(1, r.ends())
        r.phone = Phone.IDLE; b.onPhone(Phone.IDLE, null); r.mode = 3; b.onAudioMode(3, "com.whatsapp", Via.SYSTEM); advanceTimeBy(1000)
        assertEquals(3, r.starts()); assertEquals(Kind.VOIP, r.last!!.kind)
    }

    @Test fun phoneCallIsFoundWithoutABroadcast() = play { b, r ->
        r.phone = Phone.OFFHOOK; r.mode = 2; b.onAudioMode(2, null, Via.DAEMON); advanceTimeBy(1000)
        assertEquals(1, r.starts()); assertEquals(Kind.PHONE, r.last!!.kind)
        r.phone = Phone.IDLE; r.mode = 0; b.onAudioMode(0, null, Via.DAEMON); advanceTimeBy(1000); assertEquals(1, r.ends())
    }

    @Test fun runningCallIsPickedUpAfterARestart() {
        play { b, r -> r.phone = Phone.OFFHOOK; r.mode = 2; b.resync(); advanceTimeBy(2000); assertEquals(1, r.starts()) }
        play { b, r -> r.mode = 3; b.resync(); advanceTimeBy(2000); assertEquals(1, r.starts()); assertEquals(Kind.VOIP, r.last!!.kind) }
    }

    @Test fun everySignalTwiceStillGivesOneRecording() = play { b, r ->
        r.mode = 3; repeat(4) { b.onAudioMode(3, "com.whatsapp", if (it % 2 == 0) Via.SYSTEM else Via.DAEMON); b.onNotification("k", "com.whatsapp", "A", false) }
        advanceTimeBy(1000); r.mode = 0; repeat(4) { b.onAudioMode(0, null, Via.SYSTEM) }; b.onNotificationGone("k"); advanceTimeBy(5000)
        assertEquals(1, r.starts()); assertEquals(1, r.ends())
    }

    @Test fun appCallsReportedAsPhoneCallsStayAppCalls() = play { b, r ->
        // WhatsApp and others may register their calls with the system, which then says "off hook".
        r.own = false; r.phone = Phone.OFFHOOK; b.onPhone(Phone.RINGING, null); b.onPhone(Phone.OFFHOOK, null); advanceTimeBy(300)
        r.mode = 3; b.onAudioMode(3, "com.whatsapp", Via.SYSTEM); advanceTimeBy(5000)
        assertEquals(1, r.starts()); assertEquals(Kind.VOIP, r.last!!.kind)
        r.phone = Phone.IDLE; r.mode = 0; b.onPhone(Phone.IDLE, null); b.onAudioMode(0, null, Via.SYSTEM); advanceTimeBy(3000); assertEquals(1, r.ends())
    }

    @Test fun phoneCallIsRecordedEvenIfTheSystemDeniesIt() {
        play { b, r -> r.own = false; r.phone = Phone.OFFHOOK; b.onPhone(Phone.OFFHOOK, null); r.mode = 2; advanceTimeBy(1000); assertEquals(Kind.PHONE, r.last!!.kind) }
        play { b, r -> r.own = false; r.phone = Phone.OFFHOOK; b.onPhone(Phone.OFFHOOK, null); advanceTimeBy(5000); assertEquals("in doubt it is recorded", 1, r.starts()) }
    }

    @Test fun declinedPhoneCallDoesNotEndTheAppCall() = play { b, r ->
        r.mode = 3; b.onAudioMode(3, "com.whatsapp", Via.SYSTEM); advanceTimeBy(400)
        r.phone = Phone.RINGING; b.onPhone(Phone.RINGING, "5"); r.mode = 1; b.onAudioMode(1, null, Via.SYSTEM); advanceTimeBy(4000)
        r.mode = 3; b.onAudioMode(3, "com.whatsapp", Via.SYSTEM); r.phone = Phone.IDLE; b.onPhone(Phone.IDLE, null); advanceTimeBy(1000)
        assertEquals("com.whatsapp", b.current?.appPackage); assertEquals(Kind.VOIP, b.current?.kind)
    }

    @Test fun phoneCallIsFoundWithoutThePhonePermission() = play { b, r ->
        r.phone = null; r.own = null; r.mode = 2; b.onAudioMode(2, null, Via.DAEMON); advanceTimeBy(1000); assertEquals(Kind.PHONE, r.last!!.kind)
        r.mode = 0; b.onAudioMode(0, null, Via.DAEMON); advanceTimeBy(1000); assertEquals(1, r.ends())
    }

    @Test fun appThatNeverChangesTheAudioModeIsNoticedByItsNotification() = play { b, r ->
        b.onNotification("k", "com.whatsapp", "Anna", false); advanceTimeBy(3000); assertEquals("a notification alone is not a call", 0, r.starts())
        r.micBusy = true; b.onMicrophone(); advanceTimeBy(1600); assertEquals(1, r.starts()); assertEquals("Anna", r.last!!.name)
        r.micBusy = false; b.onMicrophone(); advanceTimeBy(20_000); assertEquals("our own recording hides the other microphone", 0, r.ends())
        b.onNotificationGone("k"); advanceTimeBy(1600); assertEquals(1, r.ends())
    }

    @Test fun endOfAppCallIsFoundWithoutASignal() = play { b, r -> r.mode = 3; b.onAudioMode(3, "com.whatsapp", Via.SYSTEM); advanceTimeBy(400); r.mode = 0; advanceTimeBy(6000); assertEquals(1, r.ends()) }

    // Policy

    private val base = Policy("all", true, true, true, "default", false, emptySet(), emptySet(), false)
    private fun facts(rule: RuleMode = RuleMode.DEFAULT, known: Boolean = true, headset: Boolean = false, app: Boolean = true) = Policy.Facts(rule, known, headset, app)
    private fun phone(d: Direction = Direction.IN, sim: String? = null) = CallInfo(Kind.PHONE, 0, d, "1", sim = sim)
    private fun voip(app: String?) = CallInfo(Kind.VOIP, 0, appPackage = app)

    @Test fun rulesBeatEverything() {
        assertEquals(Policy.Why.YES, base.copy(auto = "off").decide(phone(), facts(RuleMode.ALWAYS)))
        assertEquals(Policy.Why.RULE_NEVER, base.decide(phone(), facts(RuleMode.NEVER)))
    }

    @Test fun switchesDoWhatTheySay() {
        assertEquals(Policy.Why.YES, base.decide(phone(), facts()))
        assertEquals(Policy.Why.AUTO_OFF, base.copy(auto = "off").decide(phone(), facts()))
        assertEquals(Policy.Why.NOT_LISTED, base.copy(auto = "listed").decide(phone(), facts()))
        assertEquals(Policy.Why.YES, base.copy(auto = "listed", unknown = "always").decide(phone(), facts(known = false)))
        assertEquals(Policy.Why.UNKNOWN_CALLER, base.copy(unknown = "never").decide(phone(), facts(known = false)))
        assertEquals(Policy.Why.DIRECTION, base.copy(incoming = false).decide(phone(), facts()))
        assertEquals(Policy.Why.YES, base.copy(incoming = false).decide(phone(Direction.OUT), facts()))
        assertEquals(Policy.Why.HEADSET, base.copy(skipHeadset = true).decide(phone(), facts(headset = true)))
        assertEquals(Policy.Why.SIM, base.copy(skipSims = setOf("Work")).decide(phone(sim = "Work"), facts()))
        assertEquals(Policy.Why.VOIP_OFF, base.copy(voip = false).decide(voip("com.whatsapp"), facts()))
        assertEquals(Policy.Why.APP_OFF, base.copy(voipOff = setOf("com.whatsapp")).decide(voip("com.whatsapp"), facts()))
        assertEquals(Policy.Why.OTHER_APP, base.decide(voip("com.game"), facts(app = false)))
        assertEquals("unknown apps are recorded rather than missed", Policy.Why.YES, base.decide(voip(null), facts(app = false)))
    }
}
