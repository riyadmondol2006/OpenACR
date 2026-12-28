package com.riyadm.openacr.ui

import androidx.compose.ui.res.stringResource
import android.Manifest
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Circle
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.riyadm.openacr.Graph
import com.riyadm.openacr.Keeper
import com.riyadm.openacr.Keeper.Item
import com.riyadm.openacr.R
import com.riyadm.openacr.priv.Privileged
import kotlinx.coroutines.launch

@Composable
fun Onboarding(done: () -> Unit) {
    var page by rememberSaveable { mutableIntStateOf(0) }
    var agreed by rememberSaveable { mutableStateOf(false) }
    val checks by Graph.keeper.checks.collectAsStateWithLifecycle()
    val engine = rememberEngine()
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val ask = rememberPermission()
    val fix = rememberFix { }
    val ready = engine.state is Privileged.State.Ready
    BackHandler(page > 0) { page-- }
    LifecycleResumeEffect(engine.state) { Graph.keeper.check(); onPauseOrDispose {} }
    val basics = listOf(Item.MICROPHONE, Item.PHONE, Item.CALL_LOG, Item.CONTACTS, Item.NOTIFICATIONS)
    val basicsOk = checks.filter { it.item in basics }.all { it.level == Keeper.Level.OK }

    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).safeDrawingPadding(), horizontalAlignment = Alignment.CenterHorizontally) {
        AnimatedContent(page, Modifier.weight(1f).widthIn(max = 560.dp), transitionSpec = { (fadeIn() + slideInHorizontally { if (targetState > initialState) it / 10 else -it / 10 }) togetherWith fadeOut() }, label = "page") { p ->
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(20.dp, 28.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                when (p) {
                    0 -> {
                        item { Image(painterResource(R.drawable.logo), null, Modifier.size(112.dp)) }
                        item { Text(stringResource(R.string.t_every_call_both_sides_only_on), style = MaterialTheme.typography.headlineLarge) }
                        item { Text(stringResource(R.string.t_openacr_records_phone_calls_and_calls), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                        item {
                            Group(stringResource(R.string.t_before_you_start)) {
                                Row(Modifier.fillMaxWidth().toggleable(agreed, role = Role.Checkbox) { agreed = it }.padding(8.dp, 12.dp, 18.dp, 12.dp)) {
                                    Checkbox(agreed, null, Modifier.padding(12.dp, 2.dp))
                                    Text(stringResource(R.string.t_in_many_places_everyone_on_a), style = MaterialTheme.typography.bodyLarge)
                                }
                            }
                        }
                    }
                    1 -> {
                        head { stringResource(R.string.t_what_openacr_needs) to stringResource(R.string.t_android_asks_about_each_one_you) }
                        item { Group { checks.filter { it.item in basics }.forEachIndexed { i, c -> if (i > 0) Divide(); CheckRow(c, fix) } } }
                    }
                    2 -> {
                        head { stringResource(R.string.t_record_both_sides) to stringResource(R.string.t_newer_android_versions_hide_the_other) }
                        if (ready) item { Group { Item(stringResource(R.string.t_the_engine_is_running), stringResource(R.string.t_both_sides_will_be_recorded_in), Icons.Rounded.CheckCircle, voices.good) } }
                        if (ready) item { FinishSetup() }
                        engineSetup(engine.state, Privileged.rootLikely, engine.start, ctx, engine.step, engine.developer, engine.wifi)
                        if (!ready) withoutEngine(Graph.keeper.accessibilityOn, ctx)
                    }
                    3 -> {
                        head { stringResource(R.string.t_stay_awake_for_calls) to stringResource(R.string.t_these_keep_recording_reliable_openacr_uses) }
                        val items = listOf(Item.LISTENER, Item.ACCESSIBILITY, Item.BATTERY, Item.AUTOSTART)
                        item { Group { checks.filter { it.item in items }.forEachIndexed { i, c -> if (i > 0) Divide(); CheckRow(c, fix) } } }
                        if (Build.VERSION.SDK_INT >= 33 && checks.any { (it.item == Item.LISTENER || it.item == Item.ACCESSIBILITY) && it.level == Keeper.Level.PROBLEM }) item {
                            Group(stringResource(R.string.t_greyed_out)) { Item(stringResource(R.string.t_allow_restricted_settings), stringResource(R.string.t_android_blocks_these_switches_for_apps), onClick = { Fix.details(ctx) }) }
                        }
                    }
                    else -> {
                        item { Image(painterResource(R.drawable.logo), null, Modifier.size(96.dp)) }
                        head { stringResource(R.string.t_you_are_set) to if (ready) stringResource(R.string.t_make_a_short_call_to_try) else stringResource(R.string.t_make_a_short_call_to_try_2) }
                        item { Group { Item(stringResource(R.string.t_only_one_call_recorder_at_a), stringResource(R.string.t_turn_off_other_call_recorders_two)) } }
                    }
                }
            }
        }
        Row(Modifier.widthIn(max = 560.dp).fillMaxWidth().padding(20.dp, 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f), Arrangement.spacedBy(7.dp)) { repeat(5) { Box(Modifier.size(if (it == page) 22.dp else 7.dp, 7.dp).background(if (it == page) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant, CircleShape)) } }
            when (page) {
                0 -> Button({ page = 1 }, enabled = agreed) { Text(stringResource(R.string.t_start)) }
                1 -> if (basicsOk) Button({ page = 2 }) { Text(stringResource(R.string.t_next)) } else {
                    TextButton({ page = 2 }) { Text(stringResource(R.string.t_skip)) }
                    Button({ ask((listOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.READ_PHONE_STATE, Manifest.permission.READ_CALL_LOG, Manifest.permission.READ_CONTACTS) + (if (Build.VERSION.SDK_INT >= 33) listOf(Manifest.permission.POST_NOTIFICATIONS) else emptyList()) + (if (Build.VERSION.SDK_INT >= 31) listOf(Manifest.permission.BLUETOOTH_CONNECT) else emptyList()) + (if (Build.VERSION.SDK_INT <= 29) listOf(Manifest.permission.WRITE_EXTERNAL_STORAGE) else emptyList())).toTypedArray()) }) { Text(stringResource(R.string.t_allow)) }
                }
                2 -> if (ready) Button({ page = 3 }) { Text(stringResource(R.string.t_next)) } else TextButton({ page = 3 }) { Text(stringResource(R.string.t_later)) }
                3 -> Button({ page = 4 }) { Text(stringResource(R.string.t_next)) }
                else -> Button(done) { Text(stringResource(R.string.t_open_openacr)) }
            }
        }
    }
}

private fun LazyListScope.head(text: @Composable () -> Pair<String, String>) = item {
    val (a, b) = text()
    Column { Text(a, style = MaterialTheme.typography.headlineMedium); Spacer(Modifier.height(8.dp)); Text(b, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant) }
}
