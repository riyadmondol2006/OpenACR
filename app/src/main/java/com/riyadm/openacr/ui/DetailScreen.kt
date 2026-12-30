package com.riyadm.openacr.ui

import com.riyadm.openacr.R
import androidx.compose.ui.res.stringResource
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.ContactsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Bluetooth
import androidx.compose.material.icons.rounded.Bookmark
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Forward10
import androidx.compose.material.icons.rounded.Headphones
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PhoneInTalk
import androidx.compose.material.icons.rounded.Place
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Replay10
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material.icons.rounded.Speaker
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.StarBorder
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.RangeSlider
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.toClipEntry
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.riyadm.openacr.Graph
import com.riyadm.openacr.data.Direction
import com.riyadm.openacr.data.Health
import com.riyadm.openacr.data.Kind
import com.riyadm.openacr.data.Line
import com.riyadm.openacr.data.Mark
import com.riyadm.openacr.data.Outline
import com.riyadm.openacr.data.Recording
import com.riyadm.openacr.data.RuleMode
import com.riyadm.openacr.data.Rule
import com.riyadm.openacr.detect.VoipApps
import com.riyadm.openacr.play.Audio
import com.riyadm.openacr.play.Output
import com.riyadm.openacr.record.Format
import com.riyadm.openacr.record.Rung
import com.riyadm.openacr.record.setRule
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.coroutineContext

private val outlining = Mutex()

@Composable
fun DetailScreen(id: Long, back: (() -> Unit)?, go: (String) -> Unit, gone: () -> Unit) {
    val dao = Graph.db.recordings()
    val rec by remember(id) { dao.watch(id) }.collectAsStateWithLifecycle(null)
    val marks by remember(id) { dao.marks(id) }.collectAsStateWithLifecycle(emptyList())
    val lines by remember(id) { dao.lines(id) }.collectAsStateWithLifecycle(emptyList())
    val outline by remember(id) { dao.outline(id) }.collectAsStateWithLifecycle(null)
    val play by Graph.player.state.collectAsStateWithLifecycle()
    val ctx = LocalContext.current
    // Lives on when this screen is closed, so nothing that was asked for gets lost.
    val scope = LocalMainScope.current
    val actions = rememberRowActions()
    var sheet by rememberSaveable { mutableStateOf<String?>(null) }
    var menu by remember { mutableStateOf(false) }
    var editMark by remember { mutableStateOf<Mark?>(null) }
    val r = rec

    LaunchedEffect(r?.id) {
        if (r == null) return@LaunchedEffect
        if (Graph.player.state.value.id != r.id) Graph.player.load(r, false)
        if (!dao.hasOutline(r.id)) withContext(Dispatchers.IO) {
            // One at a time: leafing through imported recordings must not start a decoder for each.
            val job = coroutineContext.job
            outlining.withLock { runCatching { Audio.outline(r.uri) { job.isActive } } }.onSuccess { (p, ch) -> if (job.isActive) { dao.save(Outline(r.id, ch, p)); if (ch < r.channels) dao.channels(r.id, ch) } }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar({}, navigationIcon = { IconButton({ (back ?: gone)() }) { Icon(if (back != null) Icons.AutoMirrored.Rounded.ArrowBack else Icons.Rounded.Close, stringResource(R.string.t_back)) } }, colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background), actions = {
                if (r != null) {
                    IconButton({ actions.star(listOf(r.id), !r.starred) }) { Icon(if (r.starred) Icons.Rounded.Star else Icons.Rounded.StarBorder, if (r.starred) stringResource(R.string.t_remove_star) else stringResource(R.string.t_star), tint = if (r.starred) Color(0xFFE2A300) else MaterialTheme.colorScheme.onSurface) }
                    IconButton({ sheet = "share" }) { Icon(Icons.Rounded.Share, stringResource(R.string.t_share)) }
                    Box {
                        IconButton({ menu = true }) { Icon(Icons.Rounded.MoreVert, stringResource(R.string.t_more)) }
                        DropdownMenu(menu, { menu = false }) {
                            @Composable fun M(label: String, act: () -> Unit) = DropdownMenuItem({ Text(label) }, { menu = false; act() })
                            if (r.kind != Kind.MIC) M(stringResource(R.string.t_change_caller)) { sheet = "caller" }
                            M(stringResource(R.string.t_cut_or_convert)) { sheet = "export" }
                            if (Graph.transcriber.current != null) M(if (r.transcribed) stringResource(R.string.t_write_down_again) else stringResource(R.string.t_write_down)) { scope.launch { dao.dropLines(r.id); dao.transcribed(r.id, false); Graph.transcriber.enqueue(listOf(r.id)) } }
                            else M(stringResource(R.string.t_set_up_transcripts)) { go("s/speech") }
                            M(stringResource(R.string.t_open_with_another_app)) { runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(Graph.library.store.share(r.uri), "audio/*").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)) } }
                            M(stringResource(R.string.t_delete)) { actions.trash(listOf(r.id)); gone() }
                        }
                    }
                }
            })
        },
        // Next to the list there is one already.
        snackbarHost = { if (back != null) SnackbarHost(LocalSnack.current) }, containerColor = MaterialTheme.colorScheme.background,
    ) { pad ->
        if (r == null) return@Scaffold
        Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)), Alignment.TopCenter) {
            LazyColumn(Modifier.widthIn(max = ReadableWidth).fillMaxSize(), contentPadding = PaddingValues(16.dp, pad.calculateTopPadding(), 16.dp, pad.calculateBottomPadding() + 32.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                item { Header(r, go) }
                if (r.health == Health.SILENT || r.health == Health.ONE_SIDED) item {
                    Surface(color = voices.warn.copy(alpha = 0.13f), shape = MaterialTheme.shapes.large, onClick = { go("health") }) {
                        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) { Icon(Icons.Rounded.Warning, null, tint = voices.warn); Spacer(Modifier.width(12.dp)); Text(if (r.health == Health.SILENT && Rung.of(r.method)?.shell == false) stringResource(R.string.t_the_recording_engine_was_off_during) else if (r.health == Health.SILENT) stringResource(R.string.t_no_voices_were_found_in_this) else stringResource(R.string.t_only_one_side_was_captured_see), style = MaterialTheme.typography.bodyMedium) }
                    }
                }
                item { CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) { PlayerBlock(r, outline, marks, play) { sheet = it } } }
                item { NoteBlock(r) { sheet = "note" } }
                if (marks.isNotEmpty()) item {
                    Group(stringResource(R.string.t_marks)) { marks.forEachIndexed { i, m -> if (i > 0) Divide(); Item(m.label.ifEmpty { stringResource(R.string.t_mark_x, i + 1) }, null, Icons.Rounded.Bookmark, voices.record, onClick = { Graph.player.load(r, true, m.posMs.coerceAtLeast(1)) }, end = { Row(verticalAlignment = Alignment.CenterVertically) { Text(duration(m.posMs), style = MaterialTheme.typography.labelLarge.mono); IconButton({ editMark = m }) { Icon(Icons.Rounded.MoreVert, stringResource(R.string.t_edit_mark)) } } }) } }
                }
                transcript(r, lines, play.position, go)
                if (r.lat != null) item { Group(stringResource(R.string.t_place)) { Item(r.address ?: "%.4f, %.4f".format(r.lat, r.lon), null, Icons.Rounded.Place, onClick = { runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("geo:${r.lat},${r.lon}?q=${r.lat},${r.lon}"))) } }) } }
                item { Facts(r) }
            }
        }
    }

    if (r != null) when (sheet) {
        "note" -> AskText(stringResource(R.string.t_note), r.note.orEmpty(), stringResource(R.string.t_what_was_this_call_about), lines = 4, dismiss = { sheet = null }) { t -> scope.launch { dao.note(r.id, t.trim().ifEmpty { null }) } }
        "caller" -> CallerDialog(r) { sheet = null }
        "share", "export" -> ExportSheet(r, sheet == "share") { sheet = null }
        "sides" -> SidesSheet(r) { sheet = null }
    }
    editMark?.let { m ->
        var text by remember { mutableStateOf(m.label) }
        Ask(stringResource(R.string.t_mark_at_x, duration(m.posMs)), null, stringResource(R.string.t_save), { editMark = null }, extra = {
            androidx.compose.material3.OutlinedTextField(text, { text = it }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.t_name)) }, singleLine = true)
            TextButton({ scope.launch { dao.unmark(m.id) }; editMark = null }) { Text(stringResource(R.string.t_delete_mark), color = MaterialTheme.colorScheme.error) }
        }) { scope.launch { dao.mark(m.copy(label = text.trim())) }; editMark = null }
    }
}

@Composable
private fun Header(r: Recording, go: (String) -> Unit) {
    val ctx = LocalContext.current
    val who = title(ctx, r.kind, r.name, r.number, r.appPackage)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Avatar(r.name, r.number, r.kind, 60.dp)
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f).clickable(r.kind != Kind.MIC) { go(personRoute(r.numberKey, r.name)) }) {
            Text(who, style = MaterialTheme.typography.headlineSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            val app = VoipApps.label(ctx, r.appPackage).takeIf { r.kind == Kind.VOIP }
            val way = when (r.direction) { Direction.IN -> stringResource(R.string.t_incoming); Direction.OUT -> stringResource(R.string.t_outgoing); else -> null }
            Text(listOfNotNull(way, app, dateTime(r.startedAt)).joinToString(" · "), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
        }
        if (r.number != null) IconButton({ dial(ctx, r.number) }) { Icon(Icons.Rounded.Call, stringResource(R.string.t_call_again)) }
    }
}

fun dial(ctx: Context, number: String) { runCatching { ctx.startActivity(Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", number, null)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } }
/** With neither a number nor a name it leads to everyone unknown. */
fun personRoute(key: String?, name: String?) = "person?" + listOfNotNull(key?.let { "key=${Uri.encode(it)}" }, name?.let { "name=${Uri.encode(it)}" }).joinToString("&")

@Composable
private fun PlayerBlock(r: Recording, outline: Outline?, marks: List<Mark>, s: com.riyadm.openacr.play.PlayState, sheet: (String) -> Unit) {
    val p = Graph.player
    val scope = rememberCoroutineScope()
    val mine = s.id == r.id
    val pos = if (mine) s.position else 0
    val len = (if (mine && s.duration > 0) s.duration else r.durationMs).coerceAtLeast(1)
    Surface(shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.padding(18.dp)) {
            if (r.channels == 2) Row(Modifier.fillMaxWidth()) {
                Dot(voices.you); Spacer(Modifier.width(6.dp)); Text(stringResource(R.string.t_you), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.width(16.dp)); Dot(voices.them); Spacer(Modifier.width(6.dp)); Text(stringResource(R.string.t_them), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Waveform(outline?.data, outline?.channels ?: 1, r.channels == 2, (pos.toFloat() / len).coerceIn(0f, 1f), marks.map { (it.posMs.toFloat() / len).coerceIn(0f, 1f) }, Modifier.fillMaxWidth().height(132.dp).padding(vertical = 10.dp)) { p.load(r, false); p.seek((it * len).toLong()) }
            Row { Text(duration(pos), Modifier.weight(1f), style = MaterialTheme.typography.labelLarge.mono); Text(duration(len), style = MaterialTheme.typography.labelLarge.mono, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            Spacer(Modifier.height(6.dp))
            Row(Modifier.fillMaxWidth(), Arrangement.SpaceEvenly, Alignment.CenterVertically) {
                IconButton({ marks.lastOrNull { it.posMs < pos - 1500 }.let { p.seek(it?.posMs ?: 0) } }) { Icon(Icons.Rounded.SkipPrevious, stringResource(R.string.t_previous_mark)) }
                IconButton({ p.skip(-10_000) }) { Icon(Icons.Rounded.Replay10, stringResource(R.string.t_back_10_seconds), Modifier.size(28.dp)) }
                FilledIconButton({ if (!mine) p.load(r, true) else p.toggle() }, Modifier.size(68.dp)) { Icon(if (mine && s.playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, if (mine && s.playing) stringResource(R.string.t_pause) else stringResource(R.string.t_play), Modifier.size(34.dp)) }
                IconButton({ p.skip(10_000) }) { Icon(Icons.Rounded.Forward10, stringResource(R.string.t_forward_10_seconds), Modifier.size(28.dp)) }
                IconButton({ marks.firstOrNull { it.posMs > pos + 200 }?.let { p.seek(it.posMs) } }, enabled = marks.any { it.posMs > pos + 200 }) { Icon(Icons.Rounded.SkipNext, stringResource(R.string.t_next_mark)) }
            }
            if (mine && s.error) Text(stringResource(R.string.t_this_file_cannot_be_played_it), Modifier.padding(top = 8.dp), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(top = 10.dp), Arrangement.spacedBy(8.dp)) {
                SpeedChip(s.speed)
                OutputChip()
                if (r.channels == 2) AssistChip({ sheet("sides") }, { Text(stringResource(R.string.t_voices)) }, leadingIcon = { Icon(Icons.Rounded.Tune, null, Modifier.size(18.dp)) })
                val skip by Graph.prefs.skipSilence.state()
                FilterChip(skip, { p.skipSilence(!skip) }, { Text(stringResource(R.string.t_skip_silence)) })
                AssistChip({ scope.launch { Graph.db.recordings().mark(Mark(recordingId = r.id, posMs = pos)) } }, { Text(stringResource(R.string.t_add_mark)) }, leadingIcon = { Icon(Icons.Rounded.Add, null, Modifier.size(18.dp)) })
            }
        }
    }
}

@Composable
private fun SpeedChip(speed: Float) {
    var open by remember { mutableStateOf(false) }
    Box {
        FilterChip(speed != 1f, { open = true }, { Text("${if (speed % 1f == 0f) speed.toInt().toString() else speed.toString()}×") })
        DropdownMenu(open, { open = false }) { for (v in listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f, 3f)) DropdownMenuItem({ Text("${if (v % 1f == 0f) v.toInt().toString() else v.toString()}×") }, { Graph.player.speed(v); open = false }) }
    }
}

@Composable
private fun OutputChip() {
    val o by Graph.player.output.collectAsStateWithLifecycle()
    var open by remember { mutableStateOf(false) }
    @Composable fun name(x: Output) = when (x) { Output.AUTO -> stringResource(R.string.t_automatic); Output.SPEAKER -> stringResource(R.string.t_speaker); Output.EARPIECE -> stringResource(R.string.t_earpiece); Output.HEADSET -> stringResource(R.string.t_headset); Output.BLUETOOTH -> stringResource(R.string.t_bluetooth) }
    fun icon(x: Output): ImageVector = when (x) { Output.EARPIECE -> Icons.Rounded.PhoneInTalk; Output.HEADSET -> Icons.Rounded.Headphones; Output.BLUETOOTH -> Icons.Rounded.Bluetooth; Output.SPEAKER -> Icons.Rounded.Speaker; else -> Icons.AutoMirrored.Rounded.VolumeUp }
    Box {
        AssistChip({ open = true }, { Text(name(o)) }, leadingIcon = { Icon(icon(o), null, Modifier.size(18.dp)) })
        DropdownMenu(open, { open = false }) { for (x in Graph.player.outputs()) DropdownMenuItem({ Text(name(x)) }, { Graph.player.output(x); open = false }, leadingIcon = { Icon(icon(x), null) }) }
    }
}

@Composable
private fun SidesSheet(r: Recording, close: () -> Unit) = ModalBottomSheet(close) {
    val m = Graph.player.mixer
    var me by remember { mutableFloatStateOf(m.me) }
    var them by remember { mutableFloatStateOf(m.them) }
    var sep by remember { mutableStateOf(m.separate) }
    Column(Modifier.padding(24.dp, 0.dp, 24.dp, 24.dp).navigationBarsPadding()) {
        Text(stringResource(R.string.t_voices), style = MaterialTheme.typography.titleLarge)
        Text(stringResource(R.string.t_set_how_loud_each_side_is), color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(16.dp))
        for ((label, v, set) in listOf(Triple(stringResource(R.string.t_you), me) { x: Float -> me = x; m.me = x }, Triple(stringResource(R.string.t_them), them) { x: Float -> them = x; m.them = x })) {
            Row { Text(label, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium); Text("${(v * 100).toInt()} %", style = MaterialTheme.typography.labelLarge.mono) }
            Slider(v, set, Modifier.systemGestureExclusion(), valueRange = 0f..4f)
        }
        Toggle(stringResource(R.string.t_one_voice_per_ear), stringResource(R.string.t_with_headphones_you_on_the_left), sep) { sep = it; m.separate = it }
    }
}

@Composable
private fun NoteBlock(r: Recording, edit: () -> Unit) = Group(stringResource(R.string.t_note)) { if (r.note.isNullOrEmpty()) Item(stringResource(R.string.t_add_a_note), null, Icons.Rounded.Add, onClick = edit) else Column(Modifier.fillMaxWidth().clickable(onClick = edit).padding(18.dp)) { Text(r.note, style = MaterialTheme.typography.bodyLarge) } }

private fun androidx.compose.foundation.lazy.LazyListScope.transcript(r: Recording, lines: List<Line>, pos: Long, go: (String) -> Unit) {
    item(key = "transcript-head") {
        val work by Graph.transcriber.working.collectAsStateWithLifecycle()
        val clip = LocalClipboard.current
        val scope = rememberCoroutineScope()
        val ready = Graph.transcriber.current != null
        val w = work?.takeIf { it.first == r.id }
        val you = stringResource(R.string.t_you); val them = stringResource(R.string.t_them)
        Group(stringResource(R.string.t_transcript)) {
            when {
                w != null -> Column(Modifier.padding(18.dp)) { Text(stringResource(R.string.t_writing_it_down_on_your_phone), style = MaterialTheme.typography.titleMedium); Spacer(Modifier.height(10.dp)); LinearProgressIndicator({ w.second }, Modifier.fillMaxWidth()) }
                r.transcribed && lines.isEmpty() -> Item(stringResource(R.string.t_no_words_were_understood), stringResource(R.string.t_another_speech_model_or_language_may), onClick = { go("s/speech") })
                r.transcribed -> Item(stringResource(R.string.t_copy_the_text), onClick = { scope.launch { clip.setClipEntry(android.content.ClipData.newPlainText("", lines.joinToString("\n") { l -> "[${duration(l.startMs)}] " + (when (l.side) { 0 -> "$you: "; 1 -> "$them: "; else -> "" }) + l.text }).toClipEntry()) } })
                ready -> Item(stringResource(R.string.t_write_this_call_down), stringResource(R.string.t_runs_on_your_phone_nothing_is), Icons.Rounded.Add, onClick = { Graph.transcriber.enqueue(listOf(r.id)) })
                else -> Item(stringResource(R.string.t_set_up_transcripts), stringResource(R.string.t_choose_a_speech_model_once_it), Icons.Rounded.Add, onClick = { go("s/speech") })
            }
        }
    }
    items(lines.size, key = { "line-${lines[it].id}" }) { i ->
        val l = lines[i]
        val now = pos in l.startMs..l.endMs && pos > 0
        val mine = l.side == 0
        Box(Modifier.fillMaxWidth(), if (mine) Alignment.CenterEnd else Alignment.CenterStart) {
            val tint = if (mine) voices.you else voices.them
            Surface(modifier = Modifier.widthIn(max = 480.dp).fillMaxWidth(0.88f), shape = RoundedCornerShape(if (mine) 18.dp else 4.dp, if (mine) 4.dp else 18.dp, 18.dp, 18.dp), color = tint.copy(alpha = if (now) 0.26f else 0.11f), onClick = { Graph.player.load(r, true, l.startMs.coerceAtLeast(1)) }) {
                Column(Modifier.padding(14.dp, 9.dp)) {
                    Text(duration(l.startMs), style = MaterialTheme.typography.labelSmall.mono, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(l.text, style = MaterialTheme.typography.bodyLarge)
                }
            }
        }
    }
}

@Composable
private fun Facts(r: Recording) {
    val ctx = LocalContext.current
    val method = Rung.of(r.method)?.let { rungName(it) }
    Group(stringResource(R.string.t_details)) {
        SelectionContainer {
            Column(Modifier.padding(18.dp), Arrangement.spacedBy(8.dp)) {
                @Composable fun F(k: String, v: String?) { if (!v.isNullOrBlank()) Row { Text(k, Modifier.width(112.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium); Text(v, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium) } }
                F(stringResource(R.string.t_number), r.number)
                F(stringResource(R.string.t_sim_card), r.sim)
                F(stringResource(R.string.t_file), r.fileName)
                F(stringResource(R.string.t_size), size(ctx, r.sizeBytes) + " · " + r.mime.substringAfter('/').removePrefix("x-"))
                F(stringResource(R.string.t_recorded_by), method)
                F(stringResource(R.string.t_sound), when (r.health) { Health.GOOD -> stringResource(R.string.t_both_voices_found); Health.ONE_SIDED -> stringResource(R.string.t_only_one_voice_found); Health.SILENT -> stringResource(R.string.t_no_voices_found); Health.RECOVERED -> stringResource(R.string.t_rescued_after_an_interruption); Health.MIC_ONLY -> stringResource(R.string.t_microphone_only_the_other_side_may); else -> null })
            }
        }
    }
}

@Composable
fun rungName(r: Rung) = when (r) {
    Rung.LINE_SPLIT -> stringResource(R.string.t_phone_line_both_sides_apart); Rung.LINE_AND_MIC -> stringResource(R.string.t_phone_line_and_microphone); Rung.LINE_MIX -> stringResource(R.string.t_phone_line_mixed); Rung.LINE_STEREO -> stringResource(R.string.t_phone_line_opened_in_stereo); Rung.LINE_ALONE -> stringResource(R.string.t_phone_line_alone)
    Rung.APP_AND_MIC -> stringResource(R.string.t_app_sound_and_microphone); Rung.APP_WIDE_AND_MIC -> stringResource(R.string.t_all_app_sound_and_microphone); Rung.SHELL_MIC -> stringResource(R.string.t_microphone_through_the_engine)
    Rung.VOICE_RECOGNITION -> stringResource(R.string.t_microphone_voice_recognition); Rung.VOICE_COMMUNICATION -> stringResource(R.string.t_microphone_voice_communication); Rung.VOICE_CALL -> stringResource(R.string.t_voice_call_source); Rung.MIC -> stringResource(R.string.t_microphone); Rung.UNPROCESSED -> stringResource(R.string.t_microphone_unprocessed)
}

@Composable
private fun CallerDialog(r: Recording, close: () -> Unit) {
    val scope = LocalMainScope.current
    var name by remember { mutableStateOf(r.name.orEmpty()) }
    var number by remember { mutableStateOf(r.number.orEmpty()) }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { res -> res.data?.data?.let { u -> scope.launch { Graph.contacts.numberOf(u)?.let { (n, who) -> number = n; name = who.orEmpty() } } } }
    Ask(stringResource(R.string.t_change_caller), null, stringResource(R.string.t_save), close, extra = {
        androidx.compose.material3.OutlinedTextField(name, { name = it }, label = { Text(stringResource(R.string.t_name)) }, singleLine = true)
        androidx.compose.material3.OutlinedTextField(number, { number = it }, label = { Text(stringResource(R.string.t_number)) }, singleLine = true)
        TextButton({ runCatching { pick.launch(Intent(Intent.ACTION_PICK, ContactsContract.CommonDataKinds.Phone.CONTENT_URI)) } }) { Text(stringResource(R.string.t_choose_from_contacts)) }
    }) { scope.launch { Graph.library.setCaller(r.id, number.trim(), name.trim()) }; close() }
}

@Composable
private fun ExportSheet(r: Recording, share: Boolean, close: () -> Unit) {
    val ctx = LocalContext.current
    val scope = LocalMainScope.current
    val snack = LocalSnack.current
    var range by remember { mutableStateOf(0f..r.durationMs.toFloat()) }
    var format by remember { mutableStateOf<Format?>(null) }
    var mono by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf<Float?>(null) }
    val changed = format != null || mono || range.start > 0f || range.endInclusive < r.durationMs
    val savedText = stringResource(R.string.t_saved_to_the_library)
    fun run(toLibrary: Boolean) {
        busy = 0f
        scope.launch {
            try {
                // Encoding a second time costs quality, so the same format means the best grade of it.
                val f = format ?: when (r.fileName.substringAfterLast('.').lowercase()) { "ogg", "opus" -> Format.OPUS; "wav" -> Format.WAV; "flac" -> Format.FLAC; "amr" -> Format.AMR; else -> Format.M4A_HIGH }.takeIf { it in Format.supported } ?: Format.M4A_HIGH
                val dir = File(ctx.cacheDir, "export").apply { mkdirs(); listFiles()?.forEach { it.delete() } }
                val base = r.fileName.substringBeforeLast('.')
                val out = File(dir, "$base.${f.ext}")
                withContext(Dispatchers.IO) { Audio.export(ctx, r.uri, Audio.ExportOptions(f, range.start.toLong(), if (range.endInclusive >= r.durationMs) Long.MAX_VALUE else range.endInclusive.toLong(), mono), out) { busy = (it.toFloat() / r.durationMs).coerceIn(0f, 1f) } }
                if (toLibrary) {
                    Graph.library.publish(out, r.copy(id = 0, uri = "", durationMs = (range.endInclusive - range.start).toLong(), mime = f.mime, sizeBytes = out.length(), transcribed = false, channels = if (mono) 1 else r.channels), f.ext, emptyList(), true)
                    close(); snack.showSnackbar(savedText)
                } else { shareFiles(ctx, listOf(androidx.core.content.FileProvider.getUriForFile(ctx, ctx.packageName + ".files", out)), f.mime); close() }
            } catch (e: Exception) { busy = null; close(); snack.showSnackbar(e.message ?: "Error") }
        }
    }
    ModalBottomSheet(close, sheetState = rememberModalBottomSheetState(true)) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(24.dp, 0.dp, 24.dp, 24.dp).navigationBarsPadding(), Arrangement.spacedBy(12.dp)) {
            Text(if (share) stringResource(R.string.t_share) else stringResource(R.string.t_cut_or_convert), style = MaterialTheme.typography.titleLarge)
            Row { Text(duration(range.start.toLong()), Modifier.weight(1f), style = MaterialTheme.typography.labelLarge.mono); Text(duration(range.endInclusive.toLong()), style = MaterialTheme.typography.labelLarge.mono) }
            RangeSlider(range, { range = it }, Modifier.systemGestureExclusion(), valueRange = 0f..r.durationMs.toFloat().coerceAtLeast(1f))
            Row(Modifier.horizontalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) {
                FilterChip(format == null, { format = null }, { Text(stringResource(R.string.t_same_format)) })
                for (f in listOf(Format.M4A, Format.OPUS, Format.WAV, Format.FLAC, Format.AMR).filter { it in Format.supported }) FilterChip(format == f, { format = f }, { Text(f.ext.uppercase()) })
            }
            if (r.channels == 2) Toggle(stringResource(R.string.t_both_voices_in_both_ears), stringResource(R.string.t_better_for_people_listening_with_headphones), mono) { mono = it }
            busy?.let { LinearProgressIndicator({ it }, Modifier.fillMaxWidth()) }
            Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(10.dp)) {
                if (changed) androidx.compose.material3.OutlinedButton({ run(true) }, Modifier.weight(1f), enabled = busy == null) { Text(stringResource(R.string.t_save_a_copy), textAlign = TextAlign.Center) }
                Button({ if (changed) run(false) else { shareFiles(ctx, listOf(Graph.library.store.share(r.uri)), r.mime); close() } }, Modifier.weight(1f), enabled = busy == null) { Text(stringResource(R.string.t_share)) }
            }
        }
    }
}
