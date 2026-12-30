package com.riyadm.openacr.ui

import com.riyadm.openacr.R
import androidx.compose.ui.res.stringResource
import android.Manifest
import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AccessibilityNew
import androidx.compose.material.icons.rounded.AutoFixHigh
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Error
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.Tag
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.riyadm.openacr.Graph
import com.riyadm.openacr.Keeper
import com.riyadm.openacr.Keeper.Item
import com.riyadm.openacr.Keeper.Level
import com.riyadm.openacr.detect.CallAccessibilityService
import com.riyadm.openacr.detect.CallNotificationListener
import com.riyadm.openacr.priv.PairingService
import com.riyadm.openacr.priv.Privileged
import com.riyadm.openacr.record.SelfTest
import com.riyadm.openacr.util.Notifications
import com.riyadm.openacr.util.Oem
import kotlinx.coroutines.launch

/** Opens the system screen where something can be switched on, as close to the switch as the phone allows. */
@SuppressLint("BatteryLife")
object Fix {
    private fun Context.go(vararg options: Intent) { for (i in options) if (runCatching { startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess) return }

    fun accessibility(ctx: Context) {
        val me = ComponentName(ctx, CallAccessibilityService::class.java).flattenToString()
        val extra = android.os.Bundle().apply { putString(":settings:fragment_args_key", me) }
        ctx.go(Intent("android.settings.ACCESSIBILITY_DETAILS_SETTINGS").putExtra(Intent.EXTRA_COMPONENT_NAME, me), Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).putExtra(":settings:fragment_args_key", me).putExtra(":settings:show_fragment_args", extra))
    }
    fun listener(ctx: Context) {
        val me = ComponentName(ctx, CallNotificationListener::class.java).flattenToString()
        ctx.go(*listOfNotNull(if (Build.VERSION.SDK_INT >= 30) Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS).putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, me) else null, Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)).toTypedArray())
    }
    fun battery(ctx: Context) = ctx.go(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${ctx.packageName}")), Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS), Oem.appDetails(ctx))
    fun overlay(ctx: Context) = ctx.go(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${ctx.packageName}")), Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION))
    fun details(ctx: Context) = ctx.go(Oem.appDetails(ctx))
    fun autostart(ctx: Context) = ctx.go(*listOfNotNull(Oem.autostart(ctx), Oem.appDetails(ctx)).toTypedArray())
    fun developer(ctx: Context) = ctx.go(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).putExtra(":settings:fragment_args_key", "toggle_adb_wireless"), Intent(Settings.ACTION_SETTINGS))
    fun about(ctx: Context) = ctx.go(Intent(Settings.ACTION_DEVICE_INFO_SETTINGS), Intent(Settings.ACTION_SETTINGS))
    fun wifi(ctx: Context) = ctx.go(Intent(Settings.ACTION_WIFI_SETTINGS))
}

@Composable
private fun name(i: Item) = when (i) {
    Item.ENGINE -> stringResource(R.string.t_recording_engine); Item.STAND_IN -> stringResource(R.string.t_stand_in_for_the_engine); Item.MICROPHONE -> stringResource(R.string.t_microphone); Item.PHONE -> stringResource(R.string.t_phone_state); Item.CALL_LOG -> stringResource(R.string.t_call_log); Item.CONTACTS -> stringResource(R.string.t_contacts)
    Item.NOTIFICATIONS -> stringResource(R.string.t_notifications); Item.LISTENER -> stringResource(R.string.t_notification_access); Item.ACCESSIBILITY -> stringResource(R.string.t_accessibility_service); Item.BATTERY -> stringResource(R.string.t_runs_without_battery_limits)
    Item.AUTOSTART -> stringResource(R.string.t_start_by_itself); Item.OVERLAY -> stringResource(R.string.t_show_over_other_apps); Item.STORAGE -> stringResource(R.string.t_recording_folder); Item.SPACE -> stringResource(R.string.t_free_space)
}

@Composable
private fun why(i: Item, ok: Boolean) = when (i) {
    Item.ENGINE -> if (ok) stringResource(R.string.t_running_records_both_sides_of_calls) else stringResource(R.string.t_off_without_it_the_other_side)
    Item.STAND_IN -> stringResource(R.string.t_if_the_engine_stops_nothing_could)
    Item.MICROPHONE -> stringResource(R.string.t_records_your_voice)
    Item.PHONE -> stringResource(R.string.t_tells_openacr_when_a_call_starts)
    Item.CALL_LOG -> stringResource(R.string.t_shows_the_number_and_finds_calls)
    Item.CONTACTS -> stringResource(R.string.t_shows_names_instead_of_numbers)
    Item.NOTIFICATIONS -> stringResource(R.string.t_shows_the_recording_controls_during_a)
    Item.LISTENER -> stringResource(R.string.t_notices_calls_in_whatsapp_telegram_and)
    Item.ACCESSIBILITY -> stringResource(R.string.t_lets_openacr_hear_calls_when_the)
    Item.BATTERY -> stringResource(R.string.t_keeps_the_phone_from_closing_openacr)
    Item.AUTOSTART -> stringResource(R.string.t_x_phones_have_an_extra_switch, Oem.maker)
    Item.OVERLAY -> stringResource(R.string.t_needed_for_the_floating_controls_you)
    Item.STORAGE -> if (ok) Graph.library.store.label else stringResource(R.string.t_the_folder_you_chose_cannot_be)
    Item.SPACE -> if (ok) stringResource(R.string.t_enough_room_for_many_calls) else stringResource(R.string.t_almost_full_recordings_may_fail)
}

@Composable
fun rememberPermission(done: () -> Unit = {}): (Array<String>) -> Unit {
    val ctx = LocalContext.current
    val act = androidx.activity.compose.LocalActivity.current
    val l = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { r ->
        // After two refusals Android stops asking, so the only way left is the app's settings page.
        if (r.isNotEmpty() && r.values.none { it } && act != null && r.keys.none { act.shouldShowRequestPermissionRationale(it) }) Fix.details(ctx)
        Graph.keeper.check(); done()
    }
    return { l.launch(it) }
}

@Composable
fun rememberFix(go: (String) -> Unit): (Item) -> Unit {
    val ctx = LocalContext.current
    val ask = rememberPermission()
    return { i ->
        when (i) {
            Item.ENGINE, Item.STAND_IN -> go("engine")
            Item.MICROPHONE -> ask(arrayOf(Manifest.permission.RECORD_AUDIO)); Item.PHONE -> ask(arrayOf(Manifest.permission.READ_PHONE_STATE)); Item.CALL_LOG -> ask(arrayOf(Manifest.permission.READ_CALL_LOG)); Item.CONTACTS -> ask(arrayOf(Manifest.permission.READ_CONTACTS))
            Item.NOTIFICATIONS -> if (Build.VERSION.SDK_INT >= 33) ask(arrayOf(Manifest.permission.POST_NOTIFICATIONS)) else Fix.details(ctx)
            Item.LISTENER -> Fix.listener(ctx); Item.ACCESSIBILITY -> Fix.accessibility(ctx); Item.BATTERY -> Fix.battery(ctx); Item.AUTOSTART -> Fix.autostart(ctx); Item.OVERLAY -> Fix.overlay(ctx)
            Item.STORAGE, Item.SPACE -> go("s/storage")
        }
    }
}

@Composable
fun CheckRow(c: Keeper.Check, fix: (Item) -> Unit) = Item(
    name(c.item), why(c.item, c.level == Level.OK), when (c.level) { Level.OK -> Icons.Rounded.CheckCircle; Level.TIP -> Icons.Rounded.Info; Level.PROBLEM -> Icons.Rounded.Error },
    when (c.level) { Level.OK -> voices.good; Level.TIP -> voices.warn; Level.PROBLEM -> voices.record }, onClick = if (c.level == Level.OK && c.item != Item.ENGINE) null else ({ fix(c.item) }),
    end = if (c.level == Level.OK) null else ({ TextButton({ fix(c.item) }) { Text(if (c.level == Level.TIP) stringResource(R.string.t_open) else stringResource(R.string.t_fix)) } }),
)

@Composable
fun HealthScreen(go: (String) -> Unit) {
    val checks by Graph.keeper.checks.collectAsStateWithLifecycle()
    val state by Privileged.state.collectAsStateWithLifecycle()
    val events by remember { Graph.db.misc().events() }.collectAsStateWithLifecycle(emptyList())
    val fix = rememberFix(go)
    val scope = rememberCoroutineScope()
    val ctx = LocalContext.current
    var test by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    LifecycleResumeEffect(state) { Graph.keeper.check(); onPauseOrDispose {} }
    val bad = checks.filter { it.level == Level.PROBLEM }
    val okText = stringResource(R.string.t_the_engine_hears_both_sides_of)
    val themText = stringResource(R.string.t_the_engine_could_not_hear_app)
    val micText = stringResource(R.string.t_the_microphone_stayed_silent_another_app)
    Page(stringResource(R.string.t_health), null) {
        item {
            Surface(Modifier.fillMaxWidth(), MaterialTheme.shapes.extraLarge, if (bad.isEmpty()) voices.good.copy(alpha = 0.13f) else voices.record.copy(alpha = 0.13f)) {
                Column(Modifier.padding(22.dp)) {
                    Text(if (bad.isEmpty()) stringResource(R.string.t_calls_will_be_recorded) else stringResource(R.string.t_calls_may_be_missed), style = MaterialTheme.typography.headlineSmall)
                    Spacer(Modifier.height(4.dp))
                    Text(when { bad.isNotEmpty() -> stringResource(R.string.t_fix_what_is_marked_red_below); state is Privileged.State.Ready -> stringResource(R.string.t_both_sides_straight_from_the_source); else -> stringResource(R.string.t_turn_on_the_engine_to_get) }, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (state is Privileged.State.Ready) {
                        Spacer(Modifier.height(14.dp))
                        val engineCan = setOf(Item.MICROPHONE, Item.PHONE, Item.CALL_LOG, Item.CONTACTS, Item.NOTIFICATIONS, Item.LISTENER, Item.BATTERY, Item.OVERLAY)
                        if (checks.any { it.item in engineCan && it.level != Level.OK }) { Button({ busy = true; scope.launch { finishSetup(); busy = false } }, enabled = !busy) { Text(stringResource(R.string.t_fix_all)) }; Spacer(Modifier.height(4.dp)) }
                        FilledTonalButton({ busy = true; scope.launch { val r = SelfTest.run(); test = when { r == null || !r.them -> themText; !r.mic -> micText; else -> okText }; busy = false } }, enabled = !busy) { if (busy) { CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp); Spacer(Modifier.width(10.dp)) }; Text(stringResource(R.string.t_test_the_sound)) }
                        test?.let { Spacer(Modifier.height(8.dp)); Text(it, style = MaterialTheme.typography.bodyMedium) }
                    }
                }
            }
        }
        item { Group { checks.sortedBy { -it.level.ordinal }.forEachIndexed { i, c -> if (i > 0) Divide(); CheckRow(c, fix) } } }
        if (events.isNotEmpty()) {
            item { Row(verticalAlignment = Alignment.CenterVertically) { Text(stringResource(R.string.t_what_happened_lately), Modifier.weight(1f).padding(start = 4.dp), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant); TextButton({ scope.launch { Graph.db.misc().clearEvents() } }) { Text(stringResource(R.string.t_clear)) } } }
            items(events.size, key = { events[it].id }) { i ->
                val e = events[i]
                Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), Arrangement.spacedBy(12.dp)) {
                    Dot(when (e.type) { "missed", "error" -> voices.record; "warning", "backup", "storage" -> voices.warn; else -> voices.good }, 8.dp)
                    Column { Text(e.text, style = MaterialTheme.typography.bodyMedium); Text(ago(ctx, e.at), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                }
            }
        }
    }
}

/** Setting up the engine. Used from onboarding and from the health screen. */
fun LazyListScope.engineSetup(state: Privileged.State, rooted: Boolean, start: (Privileged.Method) -> Unit, ctx: Context, step: PairingService.Step, developer: Boolean, onWifi: Boolean) {
    val ready = state is Privileged.State.Ready
    if (state is Privileged.State.Failed) item { Surface(color = MaterialTheme.colorScheme.errorContainer, shape = MaterialTheme.shapes.large) { Text(state.reason, Modifier.fillMaxWidth().padding(16.dp), color = MaterialTheme.colorScheme.onErrorContainer) } }
    if (state is Privileged.State.Connecting) item { Row(verticalAlignment = Alignment.CenterVertically) { CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp); Spacer(Modifier.width(12.dp)); Text(stringResource(R.string.t_starting_the_recording_engine)) } }
    // Shizuku ends with every restart of the phone. A second way that needs nobody keeps calls from getting lost.
    val second = state is Privileged.State.Ready && state.method == Privileged.Method.SHIZUKU && Build.VERSION.SDK_INT >= 30 && !Privileged.adb.paired
    if (ready && !second) return
    if (!ready && rooted) item { Group(stringResource(R.string.t_your_phone_is_rooted)) { Item(stringResource(R.string.t_use_root), stringResource(R.string.t_works_after_every_restart_without_doing), Icons.Rounded.Tag); ButtonLine(stringResource(R.string.t_allow_root)) { start(Privileged.Method.ROOT) } } }
    if (!ready && Privileged.shizukuInstalled) item { Group(stringResource(R.string.t_shizuku_is_installed)) { Item(stringResource(R.string.t_use_shizuku), if (Privileged.shizukuRunning) stringResource(R.string.t_it_is_running_openacr_only_needs) else stringResource(R.string.t_start_shizuku_first_then_come_back), Icons.Rounded.Terminal); ButtonLine(stringResource(R.string.t_connect), Privileged.shizukuRunning) { start(Privileged.Method.SHIZUKU) } } }
    if (Build.VERSION.SDK_INT >= 30) item {
        Group(if (second) stringResource(R.string.t_a_second_way_to_start_the) else stringResource(R.string.t_pair_with_your_phone)) {
            if (second) Item(stringResource(R.string.t_recommended_with_shizuku), stringResource(R.string.t_shizuku_has_to_be_started_again), Icons.Rounded.AutoFixHigh)
            else Item(stringResource(R.string.t_no_root_and_no_computer_needed), stringResource(R.string.t_uses_androids_own_wireless_debugging_once), Icons.Rounded.AutoFixHigh)
            Divide()
            Step(1, stringResource(R.string.t_connect_to_wi_fi), onWifi, stringResource(R.string.t_any_network_will_do_nothing_is)) { if (!onWifi) FilledTonalButton({ Fix.wifi(ctx) }) { Text(stringResource(R.string.t_open_wi_fi)) } }
            Step(2, stringResource(R.string.t_unlock_developer_options), developer, stringResource(R.string.t_in_about_phone_tap_build_number)) { if (!developer) FilledTonalButton({ Fix.about(ctx) }) { Text(stringResource(R.string.t_open_about_phone)) } }
            Step(3, stringResource(R.string.t_pair), step == PairingService.Step.DONE, stringResource(R.string.t_turn_on_wireless_debugging_and_tap)) {
                // The code is typed into a notification, so pairing cannot work without them.
                val begin = rememberPermission { if (Notifications.allowed(ctx)) { PairingService.start(ctx); Fix.developer(ctx) } }
                Button({ if (Notifications.allowed(ctx)) { PairingService.start(ctx); Fix.developer(ctx) } else begin(arrayOf(Manifest.permission.POST_NOTIFICATIONS)) }, enabled = onWifi) { Text(if (step == PairingService.Step.IDLE || step == PairingService.Step.DONE) stringResource(R.string.t_start_pairing) else stringResource(R.string.t_open_settings_again)) }
                when (step) {
                    PairingService.Step.FOUND -> Text(stringResource(R.string.t_found_it_type_the_code_into), style = MaterialTheme.typography.bodyMedium)
                    PairingService.Step.FAILED -> Text(stringResource(R.string.t_that_did_not_work_check_the), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                    PairingService.Step.PAIRING -> CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    else -> {}
                }
            }
            if (Privileged.adb.paired) ButtonLine(stringResource(R.string.t_already_paired_start_the_engine)) { start(Privileged.Method.ADB) }
        }
    }
}

@Composable
private fun ButtonLine(label: String, enabled: Boolean = true, click: () -> Unit) = Row(Modifier.fillMaxWidth().padding(18.dp, 0.dp, 18.dp, 16.dp)) { FilledTonalButton(click, enabled = enabled) { Text(label) } }

@Composable
private fun Step(n: Int, title: String, done: Boolean, text: String, action: @Composable () -> Unit) = Row(Modifier.fillMaxWidth().padding(18.dp, 12.dp)) {
    if (done) Icon(Icons.Rounded.CheckCircle, stringResource(R.string.t_done), Modifier.size(24.dp), voices.good) else Text("$n", Modifier.width(24.dp), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    Spacer(Modifier.width(14.dp))
    Column(Modifier.weight(1f), Arrangement.spacedBy(6.dp)) { Text(title, style = MaterialTheme.typography.titleMedium); if (!done) Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant); if (!done) action() }
}

/** For those who do not want to set anything up. */
fun LazyListScope.withoutEngine(on: Boolean, ctx: Context) = item {
    Group(stringResource(R.string.t_or_keep_it_simple)) {
        Item(stringResource(R.string.t_only_the_accessibility_service), stringResource(R.string.t_nothing_to_pair_and_nothing_else), Icons.Rounded.AccessibilityNew)
        if (on) Item(stringResource(R.string.t_it_is_on), stringResource(R.string.t_it_also_takes_over_by_itself), Icons.Rounded.CheckCircle, voices.good)
        else ButtonLine(stringResource(R.string.t_turn_it_on)) { Fix.accessibility(ctx) }
    }
}

/** State shared by both places that set up the engine. */
class EngineState(val state: Privileged.State, val step: PairingService.Step, val developer: Boolean, val wifi: Boolean, val start: (Privileged.Method) -> Unit)

@Composable
fun rememberEngine(): EngineState {
    val state by Privileged.state.collectAsStateWithLifecycle()
    val step by PairingService.step.collectAsStateWithLifecycle()
    val ctx = LocalContext.current
    var tick by remember { mutableStateOf(0) }
    LifecycleResumeEffect(Unit) { tick++; onPauseOrDispose {} }
    LaunchedEffect(Unit) { while (true) { kotlinx.coroutines.delay(2000); tick++ } }
    val dev = remember(tick) { Settings.Global.getInt(ctx.contentResolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1 }
    val wifi = remember(tick) { Privileged.adb.onWifi }
    return EngineState(state, step, dev, wifi) { m ->
        Graph.scope.launch {
            if (m == Privileged.Method.SHIZUKU && !Privileged.askShizuku()) return@launch
            if (Privileged.connect(m)) Graph.prefs.engineMethod.value = m.id
        }
    }
}

@Composable
fun EngineScreen(back: () -> Unit) {
    val e = rememberEngine()
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val heal by Graph.prefs.selfHeal.state()
    val checks by Graph.keeper.checks.collectAsStateWithLifecycle()
    LifecycleResumeEffect(Unit) { Graph.keeper.check(); onPauseOrDispose {} }
    val tuning by remember { Graph.db.misc().allTuning() }.collectAsStateWithLifecycle(emptyList())
    Page(stringResource(R.string.t_recording_engine), back) {
        item { Text(stringResource(R.string.t_android_does_not_let_apps_listen), color = MaterialTheme.colorScheme.onSurfaceVariant) }
        (e.state as? Privileged.State.Ready)?.let { r ->
            item {
                Group(stringResource(R.string.t_running)) {
                    val a = r.abilities
                    Item(when (r.method) { Privileged.Method.ROOT -> stringResource(R.string.t_started_with_root); Privileged.Method.SHIZUKU -> stringResource(R.string.t_started_with_shizuku); Privileged.Method.ADB -> stringResource(R.string.t_started_by_pairing) }, null, Icons.Rounded.CheckCircle, voices.good)
                    if (a != null) {
                        Divide(); Item(stringResource(R.string.t_phone_calls), if (a.phoneBothSides) stringResource(R.string.t_both_sides) else stringResource(R.string.t_your_side_only), if (a.phoneBothSides) Icons.Rounded.CheckCircle else Icons.Rounded.Error, if (a.phoneBothSides) voices.good else voices.warn)
                        Divide(); Item(stringResource(R.string.t_calls_in_apps), if (a.voipBothSides) stringResource(R.string.t_both_sides) else stringResource(R.string.t_your_side_only), if (a.voipBothSides) Icons.Rounded.CheckCircle else Icons.Rounded.Error, if (a.voipBothSides) voices.good else voices.warn)
                    }
                }
            }
            item { FinishSetup { Divide(); Toggle(stringResource(R.string.t_repair_itself), stringResource(R.string.t_switches_openacrs_own_services_back_on), heal) { Graph.prefs.selfHeal.value = it } } }
        }
        engineSetup(e.state, Privileged.rootLikely, e.start, ctx, e.step, e.developer, e.wifi)
        withoutEngine(checks.none { it.item == Item.ACCESSIBILITY && it.level != Level.OK } && Graph.keeper.accessibilityOn, ctx)
        if (tuning.isNotEmpty()) item {
            Group(stringResource(R.string.t_what_works_on_this_phone)) {
                tuning.groupBy { it.situation }.entries.forEachIndexed { i, (s, l) ->
                    if (i > 0) Divide()
                    val parts = s.split('/')
                    val who = if (parts[0] == "phone") stringResource(R.string.t_phone_calls) else if (parts[0] == "wifi") stringResource(R.string.t_phone_calls_over_wi_fi) else if (parts[0] == "voip") stringResource(R.string.t_calls_in_apps) else com.riyadm.openacr.detect.VoipApps.label(ctx, parts[0]) ?: parts[0]
                    val best = l.maxBy { it.good - it.bad }
                    val where = when (parts.getOrNull(1)) { "bluetooth" -> "Bluetooth"; "wired" -> stringResource(R.string.t_wired_headset); "speaker" -> stringResource(R.string.t_loudspeaker); else -> stringResource(R.string.t_at_the_ear) }
                    val without = if (parts.getOrNull(2) == "app") " · " + stringResource(R.string.t_without_the_engine_2) else ""
                    Item("$who · $where$without", com.riyadm.openacr.record.Rung.of(best.rung)?.let { rungName(it) })
                }
                TextButton({ scope.launch { Graph.db.misc().clearTuning() } }, Modifier.padding(8.dp, 0.dp)) { Text(stringResource(R.string.t_learn_again)) }
            }
        }
        if (Privileged.method != null) item { TextButton({ scope.launch { Privileged.disable() } }) { Text(stringResource(R.string.t_turn_the_engine_off), color = MaterialTheme.colorScheme.error) } }
    }
}

/** Has the engine grant what the user agreed to. Returns the names of steps that failed. */
suspend fun finishSetup(): List<String> {
    val failed = Privileged.prepare(listOf("restricted", "permissions", "secure_settings", "notification_access", "battery", "overlay"))
    Graph.keeper.check()
    return failed.keys.filter { it != "restricted" && it != "battery" }
}

/** Offers to have the engine grant everything at once, instead of a tour through the system settings. */
@Composable
fun FinishSetup(more: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit = {}) {
    val scope = rememberCoroutineScope()
    var setting by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<String?>(null) }
    val allGood = stringResource(R.string.t_everything_is_set)
    val some = stringResource(R.string.t_some_steps_were_refused_by_this)
    Group(stringResource(R.string.t_let_the_engine_finish_the_setup)) {
        Item(stringResource(R.string.t_grant_everything_in_one_go), stringResource(R.string.t_microphone_phone_call_log_contacts_notifications), Icons.Rounded.AutoFixHigh)
        Row(Modifier.padding(18.dp, 0.dp, 18.dp, 16.dp), Arrangement.spacedBy(14.dp), Alignment.CenterVertically) {
            Button({ setting = true; scope.launch { val bad = finishSetup(); result = if (bad.isEmpty()) allGood else some.format(bad.joinToString()); setting = false } }, enabled = !setting) { Text(stringResource(R.string.t_grant_all)) }
            result?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
        }
        more()
    }
}
