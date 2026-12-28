package com.riyadm.openacr.ui

import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.CloudUpload
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Notes
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.RadioButtonChecked
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.riyadm.openacr.BuildConfig
import com.riyadm.openacr.Graph
import com.riyadm.openacr.R
import com.riyadm.openacr.data.Direction
import com.riyadm.openacr.data.Kind
import com.riyadm.openacr.data.Names
import com.riyadm.openacr.data.Recording
import com.riyadm.openacr.detect.VoipApps
import com.riyadm.openacr.priv.Privileged
import com.riyadm.openacr.record.Format
import com.riyadm.openacr.record.Ladder
import com.riyadm.openacr.record.RecordingService
import com.riyadm.openacr.transcribe.Model
import com.riyadm.openacr.update.Updater
import com.riyadm.openacr.util.Pref
import com.riyadm.openacr.widget.HomeWidget
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun SettingsScreen(go: (String) -> Unit) = Page(stringResource(R.string.t_settings), null) {
    item {
        Group {
            Item(stringResource(R.string.t_what_to_record), stringResource(R.string.t_automatic_recording_rules_short_calls), Icons.Rounded.RadioButtonChecked, voices.record, onClick = { go("s/recording") }); Divide()
            Item(stringResource(R.string.t_sound), stringResource(R.string.t_file_format_loudness_recording_method), Icons.Rounded.GraphicEq, voices.them, onClick = { go("s/sound") }); Divide()
            Item(stringResource(R.string.t_calling_apps), stringResource(R.string.t_choose_which_apps_are_recorded), Icons.Rounded.Apps, voices.you, onClick = { go("s/apps") }); Divide()
            Item(stringResource(R.string.t_during_and_after_calls), stringResource(R.string.t_controls_marks_quick_actions), Icons.Rounded.TouchApp, onClick = { go("s/controls") })
        }
    }
    item {
        Group {
            Item(stringResource(R.string.t_storage), stringResource(R.string.t_folder_file_names_automatic_cleanup), Icons.Rounded.Folder, onClick = { go("s/storage") }); Divide()
            Item(stringResource(R.string.t_backup), stringResource(R.string.t_your_own_cloud_server_email_or), Icons.Rounded.CloudUpload, onClick = { go("s/backup") }); Divide()
            Item(stringResource(R.string.t_transcripts), stringResource(R.string.t_turn_calls_into_text_on_your), Icons.Rounded.Notes, onClick = { go("s/speech") })
        }
    }
    item {
        Group {
            Item(stringResource(R.string.t_privacy_and_lock), stringResource(R.string.t_pin_fingerprint_location), Icons.Rounded.Lock, onClick = { go("s/privacy") }); Divide()
            Item(stringResource(R.string.t_look_and_playback), null, Icons.Rounded.Palette, onClick = { go("s/look") }); Divide()
            Item(stringResource(R.string.t_recording_engine), null, Icons.Rounded.Terminal, onClick = { go("engine") }); Divide()
            Item(stringResource(R.string.t_about_and_updates), stringResource(R.string.t_version_x, BuildConfig.VERSION_NAME), Icons.Rounded.Info, onClick = { go("about") })
        }
    }
}

@Composable
fun RecordingSettings(back: () -> Unit, go: (String) -> Unit) {
    val p = Graph.prefs
    val ctx = LocalContext.current
    val auto by p.autoRecord.state()
    val min by p.minSeconds.state()
    val skip by p.skipSims.state()
    val sims = remember { Graph.contacts.simNames() }
    Page(stringResource(R.string.t_what_to_record), back) {
        item {
            Group {
                Choose(stringResource(R.string.t_record_automatically), auto, listOf("all" to stringResource(R.string.t_all_calls), "listed" to stringResource(R.string.t_only_people_with_the_rule_always), "off" to stringResource(R.string.t_nothing_i_start_it_myself))) { p.autoRecord.value = it; HomeWidget.refresh(ctx) }
                Divide(); Item(stringResource(R.string.t_rules_for_callers), stringResource(R.string.t_always_or_never_person_by_person), onClick = { go("rules") })
            }
        }
        item {
            Group(stringResource(R.string.t_phone_calls)) {
                Toggle(stringResource(R.string.t_incoming_calls), null, p.recordIncoming); Divide()
                Toggle(stringResource(R.string.t_outgoing_calls), null, p.recordOutgoing)
                for (s in sims) { Divide(); Toggle(s, null, s !in skip) { on -> p.skipSims.value = if (on) skip - s else skip + s } }
                Divide(); Toggle(stringResource(R.string.t_new_file_for_a_second_call), stringResource(R.string.t_when_you_take_another_call_in), p.splitCalls)
            }
        }
        item {
            Group(stringResource(R.string.t_calls_in_apps)) {
                Toggle(stringResource(R.string.t_record_calls_in_apps), null, p.recordVoip); Divide()
                Item(stringResource(R.string.t_choose_apps), null, onClick = { go("s/apps") })
            }
        }
        item {
            Group(stringResource(R.string.t_exceptions)) {
                Toggle(stringResource(R.string.t_skip_calls_with_a_headset), stringResource(R.string.t_wired_or_bluetooth), p.skipHeadset); Divide()
                Choose(stringResource(R.string.t_short_calls), min, listOf(0 to stringResource(R.string.t_keep_all), 5 to stringResource(R.string.t_drop_under_5_seconds), 15 to stringResource(R.string.t_drop_under_15_seconds), 30 to stringResource(R.string.t_drop_under_30_seconds), 60 to stringResource(R.string.t_drop_under_1_minute))) { p.minSeconds.value = it }
            }
        }
        item {
            Group(stringResource(R.string.t_start_later)) {
                Delay(stringResource(R.string.t_phone_calls), p.phoneDelay); Divide(); Delay(stringResource(R.string.t_calls_in_apps), p.voipDelay)
            }
        }
    }
}

@Composable
private fun Delay(title: String, p: Pref<Float>) { val v by p.state(); val now = stringResource(R.string.t_at_once); val s = stringResource(R.string.t_x_s_later); Slide(title, v, 0f..5f, 9, { if (it == 0f) now else s.format(it.toString()) }) { p.value = (it * 2).toInt() / 2f } }

@Composable
private fun formatName(f: Format) = when (f) {
    Format.AUTO -> stringResource(R.string.t_automatic_m4a_best_for_the_call); Format.M4A_SMALL -> stringResource(R.string.t_m4a_small_files); Format.M4A -> stringResource(R.string.t_m4a_good_quality); Format.M4A_HIGH -> stringResource(R.string.t_m4a_best_quality); Format.OPUS -> stringResource(R.string.t_opus_ogg_smallest)
    Format.AMR -> stringResource(R.string.t_amr_for_old_devices); Format.FLAC -> stringResource(R.string.t_flac_lossless); Format.WAV -> stringResource(R.string.t_wav_lossless_and_large)
}

@Composable
fun SoundSettings(back: () -> Unit) {
    val p = Graph.prefs
    val format by p.format.state()
    val leveled by p.autoLevel.state()
    val state by Privileged.state.collectAsStateWithLifecycle()
    val a = (state as? Privileged.State.Ready)?.abilities
    val engine = state is Privileged.State.Ready
    Page(stringResource(R.string.t_sound), back) {
        item {
            Group(stringResource(R.string.t_file)) {
                Choose(stringResource(R.string.t_format), format, Format.supported.map { it.id to formatName(it) }) { p.format.value = it }; Divide()
                Toggle(stringResource(R.string.t_keep_both_sides_apart), stringResource(R.string.t_you_on_the_left_them_on), p.stereo, enabled = Format.of(format).stereo)
            }
        }
        item {
            Group(stringResource(R.string.t_loudness)) {
                Toggle(stringResource(R.string.t_even_out_loudness), stringResource(R.string.t_raises_quiet_voices_lowers_loud_ones), leveled) { p.autoLevel.value = it }; Divide()
                Boost(stringResource(R.string.t_boost_phone_calls), p.phoneBoost); Divide(); Boost(stringResource(R.string.t_boost_calls_in_apps), p.voipBoost)
            }
        }
        item {
            val sdk = Build.VERSION.SDK_INT
            Group(stringResource(R.string.t_recording_method)) {
                Item(stringResource(R.string.t_automatic_is_best), stringResource(R.string.t_openacr_tries_what_this_phone_offers))
                for ((phone, pref) in listOf(true to p.phoneSource, false to p.voipSource)) {
                    val v by pref.state()
                    val list = Ladder.order(phone, a == null || a.phoneBothSides || a.uplink, a?.app != false, engine, sdk)
                    Divide(); Choose(if (phone) stringResource(R.string.t_phone_calls) else stringResource(R.string.t_calls_in_apps), v, listOf("auto" to stringResource(R.string.t_automatic)) + list.map { it.id to rungName(it) }) { pref.value = it }
                }
            }
        }
        item {
            Group(stringResource(R.string.t_without_the_engine)) {
                Item(stringResource(R.string.t_help_for_quiet_voices), stringResource(R.string.t_only_used_when_recording_through_the)); Divide()
                Toggle(stringResource(R.string.t_loudspeaker_for_phone_calls), null, p.speakerPhone); Divide()
                Toggle(stringResource(R.string.t_loudspeaker_for_calls_in_apps), null, p.speakerVoip); Divide()
                Toggle(stringResource(R.string.t_communication_mode_for_phone_calls), stringResource(R.string.t_helps_on_some_phones_with_android), p.forceCommMode); Divide()
                Toggle(stringResource(R.string.t_call_mode_for_apps), stringResource(R.string.t_makes_app_calls_behave_like_phone), p.forceCallMode); Divide()
                Toggle(stringResource(R.string.t_full_call_volume), stringResource(R.string.t_not_used_with_headsets), p.maxVolume)
            }
        }
    }
}

@Composable
private fun Boost(title: String, p: Pref<Int>) { val v by p.state(); val off = stringResource(R.string.t_off); Slide(title, v.toFloat(), 0f..18f, 5, { if (it < 1.5f) off else "+${it.toInt()} dB" }) { p.value = it.toInt() } }

@Composable
fun AppsSettings(back: () -> Unit) {
    val p = Graph.prefs
    val ctx = LocalContext.current
    val off by p.voipOff.state()
    val extra by p.voipExtra.state()
    val installed by produceState(emptyList<Pair<String, String>>(), extra) { value = withContext(Dispatchers.IO) { VoipApps.installed(ctx).map { it to (VoipApps.label(ctx, it) ?: it) } } }
    var adding by remember { mutableStateOf(false) }
    Page(stringResource(R.string.t_calling_apps), back) {
        item { Text(stringResource(R.string.t_any_app_that_shows_a_call), color = MaterialTheme.colorScheme.onSurfaceVariant) }
        if (installed.isNotEmpty()) item {
            Group(stringResource(R.string.t_on_this_phone)) { installed.forEachIndexed { i, (pkg, label) -> if (i > 0) Divide(); Toggle(label, if (pkg in extra) stringResource(R.string.t_added_by_you) else null, pkg !in off) { on -> p.voipOff.value = if (on) off - pkg else off + pkg } } }
        }
        item {
            Group {
                Item(stringResource(R.string.t_add_another_app), null, onClick = { adding = true }); Divide()
                Toggle(stringResource(R.string.t_record_any_app_in_call_mode), stringResource(R.string.t_also_games_with_voice_chat_and), p.otherApps)
            }
        }
    }
    if (adding) {
        val all by produceState(emptyList<Pair<String, String>>()) { value = withContext(Dispatchers.IO) { VoipApps.launchable(ctx).filter { it.first !in VoipApps.known } } }
        var pick by remember { mutableStateOf(extra) }
        Ask(stringResource(R.string.t_add_another_app), null, stringResource(R.string.t_save), { adding = false }, extra = {
            androidx.compose.foundation.lazy.LazyColumn(Modifier.height(380.dp)) {
                items(all.size) { i -> val (pkg, label) = all[i]; Item(label, null, onClick = { pick = if (pkg in pick) pick - pkg else pick + pkg }, end = { Checkbox(pkg in pick, null) }) }
            }
        }) { p.voipExtra.value = pick; adding = false }
    }
}

@Composable
fun ControlSettings(back: () -> Unit) {
    val p = Graph.prefs
    val ctx = LocalContext.current
    val controls by p.controls.state()
    val after by p.afterCall.state()
    val shake by p.shake.state()
    val level by p.shakeLevel.state()
    val keys by p.volumeKeys.state()
    var shaken by remember { mutableStateOf(false) }
    fun overlay(v: String) { if (v == "overlay" && !Graph.keeper.overlayOn) Fix.overlay(ctx) }
    Page(stringResource(R.string.t_during_and_after_calls), back) {
        item {
            Group(stringResource(R.string.t_during_a_call)) {
                Choose(stringResource(R.string.t_controls), controls, listOf("notification" to stringResource(R.string.t_in_the_notification), "overlay" to stringResource(R.string.t_floating_button_too))) { p.controls.value = it; overlay(it) }; Divide()
                Toggle(stringResource(R.string.t_button_on_the_left_side), null, p.overlayLeft, enabled = controls == "overlay"); Divide()
                Toggle(stringResource(R.string.t_hide_controls), stringResource(R.string.t_android_still_shows_that_openacr_is), p.hideControls); Divide()
                Toggle(stringResource(R.string.t_volume_buttons), if (Graph.keeper.accessibilityOn) stringResource(R.string.t_press_one_twice_to_start_or) else stringResource(R.string.t_press_one_twice_to_start_or_2), keys) { p.volumeKeys.value = it; if (it && !Graph.keeper.accessibilityOn) Fix.accessibility(ctx) }
            }
        }
        item {
            Group(stringResource(R.string.t_marks)) {
                Toggle(stringResource(R.string.t_shake_to_mark), stringResource(R.string.t_shake_the_phone_to_mark_something), shake) { p.shake.value = it }
                if (shake) {
                    Divide(); Slide(stringResource(R.string.t_how_hard), level.toFloat(), 10f..75f, 12, { "${it.toInt()}" }, if (shaken) stringResource(R.string.t_shake_noticed) else stringResource(R.string.t_try_it_now)) { p.shakeLevel.value = it.toInt(); shaken = false }
                    Divide(); Toggle(stringResource(R.string.t_vibrate), null, p.shakeVibrate)
                    ShakeProbe(level) { shaken = true; if (p.shakeVibrate.value) RecordingService.buzz(ctx) }
                }
            }
        }
        item {
            Group(stringResource(R.string.t_after_a_call)) {
                Choose(stringResource(R.string.t_quick_actions), after, listOf("off" to stringResource(R.string.t_nothing), "notification" to stringResource(R.string.t_a_notification), "overlay" to stringResource(R.string.t_a_card_on_the_screen))) { p.afterCall.value = it; overlay(it) }
            }
        }
        item { Group(stringResource(R.string.t_when_it_rings)) { Toggle(stringResource(R.string.t_say_who_is_calling), stringResource(R.string.t_reads_out_the_name_when_the), p.announce) } }
    }
}

@Composable
private fun ShakeProbe(level: Int, hit: () -> Unit) {
    val ctx = LocalContext.current
    DisposableEffect(level) {
        val sm = ctx.getSystemService(android.hardware.SensorManager::class.java)
        var last = 0L
        val l = object : android.hardware.SensorEventListener {
            override fun onSensorChanged(e: android.hardware.SensorEvent) {
                val g = kotlin.math.sqrt(e.values[0] * e.values[0] + e.values[1] * e.values[1] + e.values[2] * e.values[2]) - android.hardware.SensorManager.GRAVITY_EARTH
                if (g > RecordingService.shakeForce(level) && System.currentTimeMillis() - last > 1200) { last = System.currentTimeMillis(); hit() }
            }
            override fun onAccuracyChanged(s: android.hardware.Sensor?, a: Int) {}
        }
        sm.getDefaultSensor(android.hardware.Sensor.TYPE_ACCELEROMETER)?.let { sm.registerListener(l, it, android.hardware.SensorManager.SENSOR_DELAY_UI) }
        onDispose { sm.unregisterListener(l) }
    }
}

@Composable
fun StorageSettings(back: () -> Unit, go: (String) -> Unit) {
    val p = Graph.prefs
    val ctx = LocalContext.current
    val scope = LocalMainScope.current
    val snack = LocalSnack.current
    val job by Graph.library.job.collectAsStateWithLifecycle()
    val folder by p.folder.state()
    val template by p.nameTemplate.state()
    val clean by p.cleanupDays.state()
    val max by p.maxSizeMb.state()
    val trash by p.trashDays.state()
    val usage by remember { Graph.db.recordings().usage() }.collectAsStateWithLifecycle(null)
    var edit by remember { mutableStateOf(false) }
    var move by remember { mutableStateOf(false) }
    val res = LocalResources.current
    val exported = stringResource(R.string.t_saved)
    val keep = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
    val noPicker = stringResource(R.string.t_this_phone_has_no_app_for)
    fun say(m: String) { scope.launch { snack.showSnackbar(m) } }
    fun work(block: suspend ((Int, Int) -> Unit) -> String) = Graph.library.work(::say, block)
    fun safely(open: () -> Unit) { runCatching(open).onFailure { say(noPicker) } }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { u -> if (u != null) { runCatching { ctx.contentResolver.takePersistableUriPermission(u, keep) }; p.folder.value = u.toString(); if ((usage?.count ?: 0) > 0) move = true } }
    val import = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { u -> if (u != null) { runCatching { ctx.contentResolver.takePersistableUriPermission(u, keep) }; work { val n = Graph.library.importFolder(u, it); res.getQuantityString(R.plurals.x_recordings_added, n, n) } } }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/gzip")) { u -> if (u != null) work { Graph.library.exportData(u, it); exported } }
    val load = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { u -> if (u != null) work { val n = Graph.library.importData(u, it); res.getQuantityString(R.plurals.settings_and_details_of_x_recordings, n, n) } }
    val ask = rememberPermission { work { val n = Graph.library.rescan(it); res.getQuantityString(R.plurals.x_recordings_added, n, n) } }
    Page(stringResource(R.string.t_storage), back) {
        job?.let { j -> item { Column { Text("${j.done} / ${j.total}", style = MaterialTheme.typography.labelLarge.mono); LinearProgressIndicator({ if (j.total > 0) j.done.toFloat() / j.total else 0f }, Modifier.fillMaxWidth()) } } }
        item { Group { Item(pluralStringResource(R.plurals.recordings, usage?.count ?: 0, usage?.count ?: 0), size(ctx, usage?.bytes ?: 0) + " · " + duration(usage?.durationMs ?: 0)); Divide(); Item(stringResource(R.string.t_trash), null, onClick = { go("trash") }) } }
        item {
            Group(stringResource(R.string.t_where_recordings_go)) {
                Item(stringResource(R.string.t_folder), remember(folder) { Graph.library.store.label }, onClick = { safely { pick.launch(null) } })
                if (folder.isNotEmpty()) { Divide(); Item(stringResource(R.string.t_use_the_standard_folder), null, onClick = { p.folder.value = ""; if ((usage?.count ?: 0) > 0) move = true }) }
                Divide(); Item(stringResource(R.string.t_file_names), remember(template) { Names.file(template, Recording(uri = "", fileName = "", kind = Kind.PHONE, direction = Direction.IN, number = "+1 555 0100", name = "Anna", startedAt = 1767225600000, durationMs = 0, sizeBytes = 0, mime = ""), null) }, onClick = { edit = true })
            }
        }
        item {
            Group(stringResource(R.string.t_clean_up_by_itself)) {
                Choose(stringResource(R.string.t_delete_old_recordings), clean, listOf(0 to stringResource(R.string.t_never), 7 to stringResource(R.string.t_after_7_days), 14 to stringResource(R.string.t_after_14_days), 30 to stringResource(R.string.t_after_30_days), 90 to stringResource(R.string.t_after_90_days), 365 to stringResource(R.string.t_after_a_year)), stringResource(R.string.t_starred_recordings_are_always_kept)) { p.cleanupDays.value = it }; Divide()
                Choose(stringResource(R.string.t_largest_total_size), max, listOf(0 to stringResource(R.string.t_no_limit), 500 to "500 MB", 1000 to "1 GB", 2000 to "2 GB", 5000 to "5 GB", 10000 to "10 GB", 50000 to "50 GB"), stringResource(R.string.t_the_oldest_recordings_without_a_star)) { p.maxSizeMb.value = it }; Divide()
                Choose(stringResource(R.string.t_keep_trash_for), trash, listOf(0 to stringResource(R.string.t_not_at_all), 7 to stringResource(R.string.t_7_days), 30 to stringResource(R.string.t_30_days), 90 to stringResource(R.string.t_90_days))) { p.trashDays.value = it }
            }
        }
        item {
            Group(stringResource(R.string.t_bring_in_recordings)) {
                Item(stringResource(R.string.t_import_a_folder), stringResource(R.string.t_also_reads_cube_acr_folders_with), onClick = { safely { import.launch(null) } }); Divide()
                Item(stringResource(R.string.t_find_recordings_of_an_earlier_installation), Graph.library.store.standard.path.substringAfter("/0/"), onClick = { ask(arrayOf(if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO else Manifest.permission.READ_EXTERNAL_STORAGE)) })
            }
        }
        item {
            Group(stringResource(R.string.t_move_to_another_phone)) {
                Item(stringResource(R.string.t_save_settings_and_details), stringResource(R.string.t_rules_names_notes_marks_and_transcripts), onClick = { safely { save.launch("openacr-data.json.gz") } }); Divide()
                Item(stringResource(R.string.t_restore_settings_and_details), stringResource(R.string.t_import_the_recordings_first), onClick = { safely { load.launch(arrayOf("*/*")) } })
            }
        }
    }
    if (edit) AskText(stringResource(R.string.t_file_names), template, stringResource(R.string.t_pattern), text = stringResource(R.string.t_you_can_use) + Names.tokens.joinToString(" ") { "{$it}" }, dismiss = { edit = false }) { p.nameTemplate.value = it.ifBlank { p.nameTemplate.default } }
    if (move) Ask(stringResource(R.string.t_move_your_recordings_too), pluralStringResource(R.plurals.all_x_recordings_can_be_moved, usage?.count ?: 0, usage?.count ?: 0), stringResource(R.string.t_move), { move = false }) { move = false; work { val n = Graph.library.moveAll(it); res.getQuantityString(R.plurals.x_recordings_moved, n, n) } }
}

@Composable
fun SpeechSettings(back: () -> Unit) {
    val p = Graph.prefs
    val t = Graph.transcriber
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val snack = LocalSnack.current
    val model by p.speechModel.state()
    val lang by p.speechLanguage.state()
    val loading by t.loading.collectAsStateWithLifecycle()
    Page(stringResource(R.string.t_transcripts), back) {
        item { Text(stringResource(R.string.t_turns_recordings_into_text_you_can), color = MaterialTheme.colorScheme.onSurfaceVariant) }
        item {
            Group(stringResource(R.string.t_speech_model)) {
                Model.entries.forEachIndexed { i, m ->
                    if (i > 0) Divide()
                    val here = remember(model, loading) { t.installed(m) }
                    val l = loading?.takeIf { it.first == m }
                    Item(androidx.compose.ui.res.stringResource(m.label), size(ctx, m.bytes) + if (model == m.id && here) " · " + stringResource(R.string.t_in_use) else "", onClick = if (here && model != m.id) ({ p.speechModel.value = m.id }) else null, end = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (l != null) Text("${(l.second * 100).toInt()} %", style = MaterialTheme.typography.labelLarge.mono)
                            else if (here) androidx.compose.material3.IconButton({ t.remove(m) }) { androidx.compose.material3.Icon(Icons.Rounded.Delete, stringResource(R.string.t_delete_model)) }
                            else TextButton({ Graph.scope.launch { runCatching { t.download(m) }.onFailure { e -> scope.launch { snack.showSnackbar(e.message ?: "Error") } } } }, enabled = loading == null) { Text(stringResource(R.string.t_download)) }
                        }
                    })
                }
            }
        }
        if (Model.of(model)?.english == false) item {
            val names = listOf("", "ar", "bn", "de", "en", "es", "fa", "fr", "gu", "hi", "id", "it", "ja", "ko", "ml", "mr", "ms", "ne", "nl", "pa", "pl", "pt", "ro", "ru", "sw", "ta", "te", "th", "tl", "tr", "uk", "ur", "vi", "zh")
            val auto = stringResource(R.string.t_recognise_by_itself)
            Group { Choose(stringResource(R.string.t_language), lang, names.map { it to if (it.isEmpty()) auto else java.util.Locale.forLanguageTag(it).run { getDisplayLanguage(this).replaceFirstChar(Char::uppercase) } }) { p.speechLanguage.value = it } }
        }
        item { Group { Toggle(stringResource(R.string.t_write_down_every_new_call), stringResource(R.string.t_done_while_the_phone_is_charging), p.autoTranscribe, enabled = model.isNotEmpty()) } }
    }
}

@Composable
fun LookSettings(back: () -> Unit) {
    val p = Graph.prefs
    val theme by p.theme.state()
    Page(stringResource(R.string.t_look_and_playback), back) {
        item {
            Group(stringResource(R.string.t_look)) {
                Choose(stringResource(R.string.t_theme), theme, listOf("system" to stringResource(R.string.t_like_the_phone), "light" to stringResource(R.string.t_light), "dark" to stringResource(R.string.t_dark), "black" to stringResource(R.string.t_black))) { p.theme.value = it }
                if (Build.VERSION.SDK_INT >= 31) { Divide(); Toggle(stringResource(R.string.t_colours_of_your_wallpaper), null, p.dynamicColor) }
            }
        }
        item {
            Group(stringResource(R.string.t_playback)) {
                Toggle(stringResource(R.string.t_keep_playing_in_the_background), null, p.backgroundPlay); Divide()
                Toggle(stringResource(R.string.t_stay_on_the_speaker), stringResource(R.string.t_do_not_switch_to_the_earpiece), p.proximityOff)
            }
        }
    }
}

@Composable
fun AboutScreen(back: () -> Unit, go: (String) -> Unit) {
    val p = Graph.prefs
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val s by Graph.updater.state.collectAsStateWithLifecycle()
    fun web(u: String) { runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(u))) } }
    fun install(r: com.riyadm.openacr.update.Release) {
        if (!ctx.packageManager.canRequestPackageInstalls()) runCatching { ctx.startActivity(Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}"))) }
        else if (r.asset == null) web(r.page) else Graph.scope.launch { Graph.updater.install(r) }
    }
    Page(stringResource(R.string.t_about_and_updates), back) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Image(painterResource(R.drawable.logo), null, Modifier.size(76.dp)); Spacer(Modifier.width(18.dp))
                Column { Text("OpenACR", style = MaterialTheme.typography.headlineSmall); Text(stringResource(R.string.t_version_x, BuildConfig.VERSION_NAME), color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
        }
        item {
            Group(stringResource(R.string.t_updates)) {
                Column(Modifier.fillMaxWidth().padding(18.dp)) {
                    val r = (s as? Updater.State.Available)?.r ?: (s as? Updater.State.Failed)?.r ?: (s as? Updater.State.Loading)?.r ?: (s as? Updater.State.Installing)?.r
                    Text(when (s) {
                        is Updater.State.Available -> stringResource(R.string.t_version_x_is_available, r!!.version); is Updater.State.Loading -> stringResource(R.string.t_downloading_x, r!!.version); is Updater.State.Installing -> stringResource(R.string.t_installing)
                        is Updater.State.Failed -> stringResource(R.string.t_the_update_did_not_work); Updater.State.Checking -> stringResource(R.string.t_looking_for_updates); Updater.State.UpToDate -> stringResource(R.string.t_you_have_the_newest_version); Updater.State.Idle -> stringResource(R.string.t_updates_come_from_github)
                    }, style = MaterialTheme.typography.titleMedium)
                    (s as? Updater.State.Failed)?.let { Text(it.message, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
                    if (r != null && r.notes.isNotBlank() && s is Updater.State.Available) { Spacer(Modifier.height(8.dp)); Text(r.notes.take(1500), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    (s as? Updater.State.Loading)?.let { l -> Spacer(Modifier.height(10.dp)); LinearProgressIndicator({ l.part }, Modifier.fillMaxWidth()) }
                    Spacer(Modifier.height(12.dp))
                    Row {
                        if (r != null && (s is Updater.State.Available || s is Updater.State.Failed)) { Button({ install(r) }) { Text(stringResource(R.string.t_install)) }; Spacer(Modifier.width(8.dp)); TextButton({ web(r.page) }) { Text(stringResource(R.string.t_details)) }; if (p.updateCheck.value && p.updateSkipped.value != r.version) TextButton({ p.updateSkipped.value = r.version; Graph.updater.dismiss() }) { Text(stringResource(R.string.t_skip)) } }
                        else if (s !is Updater.State.Loading && s !is Updater.State.Installing) Button({ scope.launch { Graph.updater.check(true) } }, enabled = s != Updater.State.Checking) { Text(stringResource(R.string.t_check_now)) }
                    }
                }
                Divide(); Toggle(stringResource(R.string.t_look_for_updates_every_day), null, p.updateCheck) { Graph.updater.schedule() }
                Divide(); Toggle(stringResource(R.string.t_include_test_versions), null, p.updateBeta)
            }
        }
        item {
            Group {
                Item(stringResource(R.string.t_source_code), "github.com/${BuildConfig.REPO}", onClick = { web("https://github.com/${BuildConfig.REPO}") }); Divide()
                Item(stringResource(R.string.t_report_a_problem), stringResource(R.string.t_opens_github_with_facts_about_the), onClick = {
                    scope.launch {
                        // What worked on this phone is the most useful thing to know. It names methods, never people.
                        val tuning = Graph.db.misc().allTuning().first().joinToString("\n") { "${it.situation}: ${it.rung} +${it.good} -${it.bad}" }
                        val chip = if (Build.VERSION.SDK_INT >= 31) "${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}" else Build.HARDWARE
                        val able = (Privileged.state.value as? Privileged.State.Ready)?.abilities
                        web("https://github.com/${BuildConfig.REPO}/issues/new?body=" + Uri.encode("\n\n---\nOpenACR ${BuildConfig.VERSION_NAME}\n${Build.MANUFACTURER} ${Build.MODEL} ($chip), Android ${Build.VERSION.RELEASE}\nEngine: ${Privileged.method?.id ?: "off"} $able\n$tuning".take(3000)))
                    }
                }); Divide()
                Item(stringResource(R.string.t_share_openacr), null, onClick = { runCatching { ctx.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, "https://github.com/${BuildConfig.REPO}"), null)) } }); Divide()
                Item(stringResource(R.string.t_licences), null, onClick = { go("licences") })
            }
        }
        item { Text(stringResource(R.string.t_your_recordings_names_and_numbers_stay), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    }
}

@Composable
fun LicencesScreen(back: () -> Unit) = Page(stringResource(R.string.t_licences), back) {
    val all = listOf(
        "OpenACR" to "GPL-3.0-or-later", "AndroidX, Jetpack Compose, Media3, Room" to "Apache-2.0", "Kotlin, kotlinx.coroutines" to "Apache-2.0", "OkHttp" to "Apache-2.0", "Shizuku API" to "MIT", "libadb-android, spake2-java" to "GPL-3.0-or-later OR Apache-2.0",
        "Conscrypt" to "Apache-2.0", "Bouncy Castle" to "MIT", "JSch (mwiede)" to "BSD-3-Clause", "Apache Commons Net" to "Apache-2.0", "Jakarta Mail for Android" to "EPL-2.0 OR GPL-2.0 with Classpath exception", "sherpa-onnx" to "Apache-2.0", "ONNX Runtime" to "MIT",
        "Silero VAD" to "MIT", "Moonshine (English)" to "MIT", "Whisper" to "MIT", "Manrope" to "OFL-1.1", "OpenStreetMap" to "ODbL, © OpenStreetMap contributors",
    )
    item { Group { all.forEachIndexed { i, (n, l) -> if (i > 0) Divide(); Item(n, l) } } }
}
