package com.riyadm.openacr.detect

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import com.riyadm.openacr.Graph

/** Apps known to make internet calls. Any other app works too as soon as it shows a call notification or the user adds it. */
object VoipApps {
    val known: Map<String, String> = linkedMapOf(
        "com.whatsapp" to "WhatsApp", "com.whatsapp.w4b" to "WhatsApp Business", "org.telegram.messenger" to "Telegram", "org.telegram.messenger.web" to "Telegram", "org.thunderdog.challegram" to "Telegram X",
        "org.telegram.plus" to "Plus Messenger", "org.thoughtcrime.securesms" to "Signal", "im.molly.app" to "Molly", "com.facebook.orca" to "Messenger", "com.facebook.mlite" to "Messenger Lite", "com.facebook.katana" to "Facebook",
        "com.instagram.android" to "Instagram", "com.viber.voip" to "Viber", "com.imo.android.imoim" to "imo", "com.imo.android.imoimbeta" to "imo beta", "com.imo.android.imoimhd" to "imo HD", "com.google.android.apps.tachyon" to "Google Meet",
        "com.google.android.apps.meetings" to "Google Meet (classic)", "com.google.android.talk" to "Hangouts", "com.google.android.apps.googlevoice" to "Google Voice", "com.google.android.apps.dynamite" to "Google Chat",
        "com.skype.raider" to "Skype", "com.skype.m2" to "Skype Lite", "com.microsoft.office.lync15" to "Skype for Business", "com.microsoft.teams" to "Microsoft Teams", "us.zoom.videomeetings" to "Zoom",
        "com.cisco.webex.meetings" to "Webex", "com.cisco.wx2.android" to "Webex", "com.Slack" to "Slack", "com.discord" to "Discord", "com.snapchat.android" to "Snapchat", "jp.naver.line.android" to "LINE",
        "com.linecorp.linelite" to "LINE Lite", "com.kakao.talk" to "KakaoTalk", "com.tencent.mm" to "WeChat", "com.tencent.mobileqq" to "QQ", "com.zing.zalo" to "Zalo", "com.bbm" to "BBM", "com.sgiggle.production" to "Tango",
        "com.turkcell.bip" to "BiP", "im.thebot.messenger" to "BOTIM", "com.hike.chat.stickers" to "Hike", "com.enflick.android.TextNow" to "TextNow", "com.vonage.TimeToCall" to "Vonage", "com.talkatone.android" to "Talkatone",
        "me.dingtone.app.im" to "Dingtone", "com.pinger.textfree.call" to "TextFree", "ru.mail" to "Mail.ru", "ru.oneme.app" to "MAX", "com.vkontakte.android" to "VK", "ru.ok.android" to "OK", "ru.yandex.telemost" to "Telemost",
        "com.gbwhatsapp" to "GBWhatsApp", "com.gbwhatsapp3" to "GBWhatsApp 3", "com.twitter.android" to "X", "ch.threema.app" to "Threema", "ch.threema.app.libre" to "Threema Libre", "com.wire" to "Wire", "network.loki.messenger" to "Session",
        "chat.simplex.app" to "SimpleX", "im.vector.app" to "Element", "io.element.android.x" to "Element X", "org.jitsi.meet" to "Jitsi Meet", "com.nextcloud.talk2" to "Nextcloud Talk", "com.beint.zangi" to "Zangi",
        "com.aratai.chat" to "Arattai", "com.jio.rilconferences" to "JioMeet", "org.linphone" to "Linphone", "com.zoiper.android.app" to "Zoiper", "com.tcx.sipphone14" to "3CX", "cz.acrobits.softphone.aliengroundwire" to "Groundwire",
        "com.counterpath.bria" to "Bria", "com.ringcentral.android" to "RingCentral", "com.dialpad.dialpad" to "Dialpad", "com.alibaba.android.rimet" to "DingTalk", "com.larksuite.suite" to "Lark", "com.ss.android.lark" to "Feishu",
        "com.mattermost.rn" to "Mattermost", "chat.rocket.android" to "Rocket.Chat", "io.olvid.messenger" to "Olvid", "com.rebtel.android" to "Rebtel", "com.truecaller" to "Truecaller", "com.yallo.android" to "Yallo", "com.bistalk.bisphoneplus" to "BisPhone Plus",
        "ir.eitaa.messenger" to "Eitaa", "mobi.mmdt.ottplus" to "Soroush", "com.bdjobs.brilliant" to "Brilliant Connect", "com.synesis.voip.alaap" to "Alaap",
    )

    /** View ids that show the other person's name on the call screens of apps without a useful notification. */
    val nameViews = mapOf(
        "com.whatsapp" to listOf("name", "contact_name", "title"), "com.whatsapp.w4b" to listOf("name", "contact_name", "title"), "com.viber.voip" to listOf("phone_caller_name", "name"),
        "com.facebook.orca" to listOf("contact_display_name"), "com.Slack" to listOf("attendee_name", "participant_name"), "com.imo.android.imoim" to listOf("tv_name", "name"), "com.tencent.mm" to listOf("voip_name"),
    )

    private val labels = HashMap<String, String>()

    fun label(ctx: Context, pkg: String?): String? {
        if (pkg == null) return null
        return synchronized(labels) {
            labels.getOrPut(pkg) { runCatching { ctx.packageManager.getApplicationInfo(pkg, 0).let { ctx.packageManager.getApplicationLabel(it).toString() } }.getOrNull() ?: known[pkg] ?: pkg }
        }
    }

    fun isCallApp(pkg: String) = pkg in known || pkg in Graph.prefs.voipExtra.value

    /** Installed call apps, best known first. */
    fun installed(ctx: Context): List<String> = (known.keys + Graph.prefs.voipExtra.value).filter { runCatching { ctx.packageManager.getApplicationInfo(it, 0).enabled }.getOrDefault(false) }

    fun launchable(ctx: Context): List<Pair<String, String>> = ctx.packageManager.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), PackageManager.MATCH_DEFAULT_ONLY)
        .map { it.activityInfo.packageName to it.loadLabel(ctx.packageManager).toString() }.distinctBy { it.first }.filter { it.first != ctx.packageName }.sortedBy { it.second.lowercase() }
}
