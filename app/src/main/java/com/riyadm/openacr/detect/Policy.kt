package com.riyadm.openacr.detect

import com.riyadm.openacr.data.Direction
import com.riyadm.openacr.data.Kind
import com.riyadm.openacr.data.RuleMode

/** Decides whether a call is recorded without being asked. */
data class Policy(
    val auto: String, val incoming: Boolean, val outgoing: Boolean, val voip: Boolean, val unknown: String, val skipHeadset: Boolean,
    val skipSims: Set<String>, val voipOff: Set<String>, val otherApps: Boolean,
) {
    class Facts(val rule: RuleMode, val known: Boolean, val headset: Boolean, val callApp: Boolean)

    enum class Why { YES, RULE_NEVER, AUTO_OFF, NOT_LISTED, UNKNOWN_CALLER, DIRECTION, HEADSET, SIM, VOIP_OFF, APP_OFF, OTHER_APP }

    fun decide(c: CallInfo, f: Facts): Why {
        when (f.rule) { RuleMode.NEVER -> return Why.RULE_NEVER; RuleMode.ALWAYS -> return Why.YES; else -> {} }
        if (auto == "off") return Why.AUTO_OFF
        if (c.kind == Kind.VOIP) {
            if (!voip) return Why.VOIP_OFF
            if (c.appPackage in voipOff) return Why.APP_OFF
            // An app that could not be identified is recorded: a needless file is easier to live with than a missing one.
            if (c.appPackage != null && !f.callApp && !otherApps) return Why.OTHER_APP
        }
        if (c.sim != null && c.sim in skipSims) return Why.SIM
        if (skipHeadset && f.headset) return Why.HEADSET
        if (c.kind == Kind.PHONE && !f.known) when (unknown) { "always" -> return Why.YES; "never" -> return Why.UNKNOWN_CALLER }
        if (auto == "listed") return Why.NOT_LISTED
        if (c.direction == Direction.IN && !incoming || c.direction == Direction.OUT && !outgoing) return Why.DIRECTION
        return Why.YES
    }
}
