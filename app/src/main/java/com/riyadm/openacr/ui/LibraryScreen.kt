package com.riyadm.openacr.ui

import com.riyadm.openacr.R
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.MediaStore
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.CallMade
import androidx.compose.material.icons.automirrored.rounded.CallReceived
import androidx.compose.material.icons.automirrored.rounded.Notes
import androidx.compose.material.icons.automirrored.rounded.Sort
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Map
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.SelectAll
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.StarBorder
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.surfaceColorAtElevation
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.paging.LoadState
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.cachedIn
import androidx.paging.compose.LazyPagingItems
import androidx.paging.compose.collectAsLazyPagingItems
import androidx.paging.compose.itemKey
import androidx.paging.insertSeparators
import androidx.paging.map
import com.riyadm.openacr.Graph
import com.riyadm.openacr.data.Direction
import com.riyadm.openacr.data.Filter
import com.riyadm.openacr.data.Health
import com.riyadm.openacr.data.Kind
import com.riyadm.openacr.data.RecordingRow
import com.riyadm.openacr.detect.VoipApps
import com.riyadm.openacr.priv.Privileged
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed interface Entry { data class Day(val day: Int, val at: Long) : Entry; data class Row(val r: RecordingRow) : Entry }

/** Loads the library in small pages, so ten recordings and a hundred thousand feel the same. */
class LibraryModel : ViewModel() {
    val filter = MutableStateFlow(Filter(sort = Graph.prefs.sort.value, descending = Graph.prefs.sortDescending.value))
    val selected = MutableStateFlow<Set<Long>>(emptySet())
    /** The filter the list was last scrolled to the top for. */
    var shown: Filter = filter.value
    private val settled = filter.debounce { if (it.text.isEmpty()) 0L else 180L }.distinctUntilChanged()

    val rows: Flow<PagingData<Entry>> = settled.flatMapLatest { f ->
        Pager(PagingConfig(pageSize = 60, prefetchDistance = 90, initialLoadSize = 90, maxSize = 600, enablePlaceholders = false)) { Graph.db.recordings().page(f.rows()) }.flow.map { p ->
            val e = p.map<RecordingRow, Entry> { Entry.Row(it) }
            if (f.sort != "date") e else e.insertSeparators { a: Entry?, b: Entry? ->
                val y = (b as? Entry.Row)?.r ?: return@insertSeparators null
                val x = (a as? Entry.Row)?.r
                val day = dayOf(y.startedAt)
                if (x == null || dayOf(x.startedAt) != day) Entry.Day(day, y.startedAt) else null
            }
        }
    }.cachedIn(viewModelScope)
    val count = settled.flatMapLatest { Graph.db.recordings().count(it.count()) }

    fun sort(by: String) = filter.update {
        val d = if (it.sort == by) !it.descending else true
        Graph.prefs.sort.value = by; Graph.prefs.sortDescending.value = d
        it.copy(sort = by, descending = d)
    }
    fun toggle(id: Long) = selected.update { if (id in it) it - id else it + id }
    fun all() { viewModelScope.launch { selected.value = Graph.db.recordings().ids(filter.value.ids()).toSet() } }
}

@Composable
fun LibraryScreen(open: (Long) -> Unit, go: (String) -> Unit, picked: Long, model: LibraryModel = viewModel()) {
    val filter by model.filter.collectAsStateWithLifecycle()
    val selected by model.selected.collectAsStateWithLifecycle()
    val rows = model.rows.collectAsLazyPagingItems()
    val count by model.count.collectAsStateWithLifecycle(-1)
    val list = rememberLazyListState()
    val live by Graph.recorder.live.collectAsStateWithLifecycle()
    val actions = rememberRowActions()
    val lifted by remember { derivedStateOf { list.firstVisibleItemIndex > 0 || list.firstVisibleItemScrollOffset > 8 } }
    BackHandler(selected.isNotEmpty()) { model.selected.value = emptySet() }
    BackHandler(selected.isEmpty() && filter.text.isNotEmpty()) { model.filter.update { it.copy(text = "") } }
    LaunchedEffect(filter) { if (model.shown != filter) { model.shown = filter; list.scrollToItem(0) } }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = WindowInsets.safeDrawing,
        snackbarHost = { SnackbarHost(LocalSnack.current) },
        bottomBar = { MiniPlayer(open) },
        floatingActionButton = {
            if (selected.isEmpty()) FloatingActionButton({ if (live == null) Graph.director.dictate() else Graph.director.toggle() }, containerColor = if (live == null) MaterialTheme.colorScheme.primary else voices.record, contentColor = if (live == null) MaterialTheme.colorScheme.onPrimary else Color.White) {
                Icon(if (live == null) Icons.Rounded.Mic else Icons.Rounded.Stop, if (live == null) stringResource(R.string.t_record_a_voice_note) else stringResource(R.string.t_stop_recording))
            }
        },
    ) { pad ->
        Column(Modifier.fillMaxSize().padding(pad)) {
            Surface(color = if (lifted) MaterialTheme.colorScheme.surfaceContainerLow else MaterialTheme.colorScheme.background) {
                Column {
                    if (selected.isEmpty()) TopSearch(filter, model, go) else SelectBar(selected, model, actions)
                    Chips(filter, model)
                }
            }
            LiveCard()
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), list, contentPadding = PaddingValues(bottom = 96.dp)) {
                item(key = "status") { if (!filter.narrowed && selected.isEmpty()) StatusLine(go) }
                items(rows.itemCount, key = rows.itemKey { when (it) { is Entry.Day -> "d${it.day}"; is Entry.Row -> it.r.id } }, contentType = { rows.peek(it)?.javaClass }) { i ->
                    when (val e = rows[i]) {
                        is Entry.Day -> DayHeader(e.at)
                        is Entry.Row -> LibraryRow(e.r, e.r.id in selected, picked == e.r.id, selected.isNotEmpty(), model, actions, open)
                        null -> Spacer(Modifier.height(72.dp))
                    }
                }
                if (rows.loadState.append is LoadState.Loading) item { Box(Modifier.fillMaxWidth().padding(20.dp), Alignment.Center) { CircularProgressIndicator(Modifier.size(24.dp)) } }
                if (rows.itemCount == 0 && rows.loadState.refresh is LoadState.NotLoading && count == 0) item {
                    if (filter.narrowed) Empty(Icons.Rounded.Search, stringResource(R.string.t_no_matches), stringResource(R.string.t_try_fewer_filters_or_another_word))
                    else Empty(Icons.Rounded.GraphicEq, stringResource(R.string.t_no_recordings_yet), stringResource(R.string.t_make_or_take_a_call_and))
                }
            }
        }
    }
}

@Composable
private fun TopSearch(f: Filter, model: LibraryModel, go: (String) -> Unit) {
    var menu by remember { mutableStateOf(false) }
    var sort by remember { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    Row(Modifier.fillMaxWidth().padding(16.dp, 10.dp, 8.dp, 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).heightIn(min = 50.dp).clip(RoundedCornerShape(25.dp)).background(MaterialTheme.colorScheme.surfaceContainerHigh).padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.Search, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.width(12.dp))
            Box(Modifier.weight(1f)) {
                if (f.text.isEmpty()) Text(stringResource(R.string.t_search_calls_notes_and_transcripts), color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge)
                val label = stringResource(R.string.t_search)
                BasicTextField(f.text, { t -> model.filter.update { it.copy(text = t) } }, Modifier.fillMaxWidth().semantics { contentDescription = label }, singleLine = true, textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface), cursorBrush = SolidColor(MaterialTheme.colorScheme.primary))
            }
            if (f.text.isNotEmpty()) IconButton({ model.filter.update { it.copy(text = "") }; focus.clearFocus() }) { Icon(Icons.Rounded.Close, stringResource(R.string.t_clear_search)) }
        }
        Box {
            IconButton({ sort = true }) { Icon(Icons.AutoMirrored.Rounded.Sort, stringResource(R.string.t_sort)) }
            DropdownMenu(sort, { sort = false }) {
                for ((k, label) in listOf("date" to stringResource(R.string.t_date), "name" to stringResource(R.string.t_name), "length" to stringResource(R.string.t_length), "size" to stringResource(R.string.t_size), "type" to stringResource(R.string.t_app), "direction" to stringResource(R.string.t_direction)))
                    DropdownMenuItem({ Text(label, fontWeight = if (f.sort == k) FontWeight.Bold else FontWeight.Medium) }, { model.sort(k); sort = false }, trailingIcon = { if (f.sort == k) Text(if (f.descending) "↓" else "↑") })
            }
        }
        Box {
            IconButton({ menu = true }) { Icon(Icons.Rounded.MoreVert, stringResource(R.string.t_more)) }
            DropdownMenu(menu, { menu = false }) {
                DropdownMenuItem({ Text(stringResource(R.string.t_map)) }, { menu = false; go("map") }, leadingIcon = { Icon(Icons.Rounded.Map, null) })
                DropdownMenuItem({ Text(stringResource(R.string.t_trash)) }, { menu = false; go("trash") }, leadingIcon = { Icon(Icons.Rounded.Delete, null) })
                DropdownMenuItem({ Text(stringResource(R.string.t_select_all)) }, { menu = false; model.all() }, leadingIcon = { Icon(Icons.Rounded.SelectAll, null) })
            }
        }
    }
}

@Composable
private fun Chips(f: Filter, model: LibraryModel) {
    fun set(n: (Filter) -> Filter) = model.filter.update(n)
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(f.direction == Direction.IN, { set { it.copy(direction = if (it.direction == Direction.IN) null else Direction.IN) } }, { Text(stringResource(R.string.t_incoming)) })
        FilterChip(f.direction == Direction.OUT, { set { it.copy(direction = if (it.direction == Direction.OUT) null else Direction.OUT) } }, { Text(stringResource(R.string.t_outgoing)) })
        FilterChip(f.starred, { set { it.copy(starred = !it.starred) } }, { Text(stringResource(R.string.t_starred)) })
        for ((k, label) in listOf(Kind.PHONE to stringResource(R.string.t_phone), Kind.VOIP to stringResource(R.string.t_apps), Kind.MIC to stringResource(R.string.t_voice_notes)))
            FilterChip(k in f.kinds, { set { it.copy(kinds = if (k in it.kinds) it.kinds - k else it.kinds + k) } }, { Text(label) })
        FilterChip(f.noted, { set { it.copy(noted = !it.noted) } }, { Text(stringResource(R.string.t_with_notes_or_marks)) })
    }
}

/** One line that says whether calls will be recorded, and how well. */
@Composable
private fun StatusLine(go: (String) -> Unit) {
    val state by Privileged.state.collectAsStateWithLifecycle()
    val checks by Graph.keeper.checks.collectAsStateWithLifecycle()
    val auto by Graph.prefs.autoRecord.state()
    val bad = checks.count { it.level == com.riyadm.openacr.Keeper.Level.PROBLEM }
    val v = voices
    val (color, text) = when {
        bad > 0 -> v.record to if (bad == 1) stringResource(R.string.t_one_thing_keeps_calls_from_being) else stringResource(R.string.t_x_things_keep_calls_from_being, bad)
        auto == "off" -> v.warn to stringResource(R.string.t_automatic_recording_is_off)
        state is Privileged.State.Ready -> v.good to stringResource(R.string.t_ready_both_sides_are_recorded)
        state is Privileged.State.Connecting -> v.warn to stringResource(R.string.t_starting_the_recording_engine)
        else -> v.warn to stringResource(R.string.t_ready_but_the_other_side_may)
    }
    Row(Modifier.fillMaxWidth().clickable { go(if (auto == "off" && bad == 0) "s/recording" else "health") }.padding(20.dp, 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Dot(color); Spacer(Modifier.width(10.dp)); Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun DayHeader(at: Long) {
    val ctx = LocalContext.current
    Text(remember(at) { dayLabel(ctx, at) }, Modifier.fillMaxWidth().padding(20.dp, 18.dp, 20.dp, 6.dp).semantics { heading() }, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun LibraryRow(r: RecordingRow, selected: Boolean, current: Boolean, selecting: Boolean, model: LibraryModel, actions: RowActions, open: (Long) -> Unit) = SwipeRow(
    Icons.Rounded.Delete, MaterialTheme.colorScheme.error, { actions.trash(listOf(r.id)) }, if (r.starred) Icons.Rounded.StarBorder else Icons.Rounded.Star, Color(0xFFE2A300), { actions.star(listOf(r.id), !r.starred) }, !selecting,
) { RecordingItem(r, selected, current, { if (selecting) model.toggle(r.id) else open(r.id) }, { model.toggle(r.id) }, if (selecting) null else ({ actions.play(r.id) })) }

@Composable
fun RecordingItem(r: RecordingRow, selected: Boolean, current: Boolean, click: () -> Unit, long: () -> Unit, play: (() -> Unit)?) {
    val ctx = LocalContext.current
    val c = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().background(if (selected || current) c.secondaryContainer.copy(alpha = 0.55f) else Color.Transparent).combinedClickable(onLongClick = long, onClick = click).padding(start = 16.dp, end = 6.dp).heightIn(min = 72.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Avatar(r.name, r.number, r.kind, selected = selected)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f).padding(vertical = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(remember(r) { title(ctx, r.kind, r.name, r.number, r.appPackage) }, Modifier.weight(1f, false), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
                if (r.starred) Icon(Icons.Rounded.Star, stringResource(R.string.t_starred), Modifier.padding(start = 6.dp).size(16.dp), Color(0xFFE2A300))
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                when (r.direction) {
                    Direction.IN -> Icon(Icons.AutoMirrored.Rounded.CallReceived, stringResource(R.string.t_incoming), Modifier.size(15.dp), voices.them)
                    Direction.OUT -> Icon(Icons.AutoMirrored.Rounded.CallMade, stringResource(R.string.t_outgoing), Modifier.size(15.dp), voices.you)
                    else -> {}
                }
                if (r.direction != Direction.UNKNOWN) Spacer(Modifier.width(5.dp))
                val app = if (r.kind == Kind.VOIP) remember(r.appPackage) { VoipApps.label(ctx, r.appPackage) }?.let { "$it · " }.orEmpty() else ""
                Text(app + remember(r.startedAt) { time(r.startedAt) } + " · " + duration(r.durationMs), Modifier.weight(1f, false), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium.mono, color = c.onSurfaceVariant)
                if (r.transcribed || !r.note.isNullOrEmpty()) Icon(Icons.AutoMirrored.Rounded.Notes, stringResource(R.string.t_has_a_note_or_transcript), Modifier.padding(start = 6.dp).size(15.dp), c.onSurfaceVariant)
                if (r.health == Health.SILENT || r.health == Health.ONE_SIDED) Icon(Icons.Rounded.Warning, stringResource(R.string.t_sound_may_be_missing), Modifier.padding(start = 6.dp).size(15.dp), voices.warn)
            }
        }
        if (play != null) {
            // Only the row that is played may react to the running position.
            val on by remember(r.id) { Graph.player.state.map { it.id == r.id && it.playing }.distinctUntilChanged() }.collectAsStateWithLifecycle(false)
            IconButton(play) { Icon(if (on) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, if (on) stringResource(R.string.t_pause) else stringResource(R.string.t_play), tint = c.onSurfaceVariant) }
        }
    }
}

@Composable
private fun SelectBar(sel: Set<Long>, model: LibraryModel, actions: RowActions) = Row(Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
    val ids = sel.toList()
    fun done() { model.selected.value = emptySet() }
    IconButton(::done) { Icon(Icons.Rounded.Close, stringResource(R.string.t_end_selection)) }
    Text("${sel.size}", Modifier.weight(1f).padding(start = 8.dp), maxLines = 1, style = MaterialTheme.typography.titleLarge.mono)
    IconButton({ model.all() }) { Icon(Icons.Rounded.SelectAll, stringResource(R.string.t_select_all)) }
    IconButton({ actions.star(ids, true); done() }) { Icon(Icons.Rounded.Star, stringResource(R.string.t_star)) }
    if (Graph.transcriber.current != null) IconButton({ Graph.transcriber.enqueue(ids); done() }) { Icon(Icons.AutoMirrored.Rounded.Notes, stringResource(R.string.t_write_down)) }
    IconButton({ actions.share(ids); done() }) { Icon(Icons.Rounded.Share, stringResource(R.string.t_share)) }
    IconButton({ actions.trash(ids); done() }) { Icon(Icons.Rounded.Delete, stringResource(R.string.t_delete)) }
}

/** What can be done with recordings from any list. */
class RowActions(private val ctx: Context, private val scope: kotlinx.coroutines.CoroutineScope, private val snack: androidx.compose.material3.SnackbarHostState, private val deleted: (Int) -> String, private val undo: String, private val tooMany: String) {
    fun star(ids: List<Long>, on: Boolean) { Graph.scope.launch { ids.chunked(500).forEach { Graph.db.recordings().star(it, on) } } }
    fun trash(ids: List<Long>) {
        scope.launch {
            if (Graph.player.state.value.id in ids) Graph.player.close()
            withContext(NonCancellable) { Graph.library.trash(ids) }
            snack.currentSnackbarData?.dismiss()
            if (snack.showSnackbar(deleted(ids.size), undo, duration = SnackbarDuration.Short) == SnackbarResult.ActionPerformed) Graph.library.restore(ids)
        }
    }
    fun play(id: Long) { scope.launch { val s = Graph.player.state.value; if (s.id == id) Graph.player.toggle() else Graph.db.recordings().get(id)?.let { Graph.player.load(it, true) } } }
    fun share(ids: List<Long>) { scope.launch { if (ids.size > 100) snack.showSnackbar(tooMany) else shareFiles(ctx, Graph.db.recordings().getAll(ids).map { Graph.library.store.share(it.uri) }, "audio/*") } }
}

@Composable
fun rememberRowActions(): RowActions {
    val ctx = LocalContext.current
    val scope = LocalMainScope.current
    val snack = LocalSnack.current
    val one = stringResource(R.string.t_moved_to_trash)
    val many = stringResource(R.string.t_x_moved_to_trash)
    val undo = stringResource(R.string.t_undo)
    val much = stringResource(R.string.t_choose_up_to_100_recordings_to)
    return remember(snack) { RowActions(ctx, scope, snack, { if (it == 1) one else many.format(it) }, undo, much) }
}

fun shareFiles(ctx: Context, uris: List<android.net.Uri>, mime: String) {
    if (uris.isEmpty()) return
    val i = if (uris.size == 1) Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0]) else Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
    i.setType(mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    i.clipData = android.content.ClipData.newRawUri("", uris[0]).apply { uris.drop(1).forEach { addItem(android.content.ClipData.Item(it)) } }
    ctx.startActivity(Intent.createChooser(i, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}

/** Shown on top of the list while something is being recorded. */
@Composable
private fun LiveCard() {
    val live by Graph.recorder.live.collectAsStateWithLifecycle()
    val call by Graph.director.call.collectAsStateWithLifecycle()
    AnimatedVisibility(live != null || call != null, enter = expandVertically(), exit = shrinkVertically()) {
        val ctx = LocalContext.current
        val info = live?.info ?: call
        Surface(Modifier.fillMaxWidth().padding(16.dp, 10.dp), shape = MaterialTheme.shapes.extraLarge, color = Color(0xFF1B1D25), contentColor = Color(0xFFF6F4EF)) {
            Row(Modifier.padding(20.dp, 16.dp, 12.dp, 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (live != null) { Dot(Color(0xFFFF6464), 9.dp); Spacer(Modifier.width(8.dp)) }
                        Text(info?.let { title(ctx, it.kind, it.name, it.number, it.appPackage) }.orEmpty(), style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Spacer(Modifier.height(10.dp))
                    if (live?.silent == true) Text(stringResource(R.string.notif_silent), style = MaterialTheme.typography.bodyMedium, color = Color(0xFFFFB95C))
                    else if (live != null) LiveLevels(Modifier.fillMaxWidth(0.92f).height(16.dp), info?.kind != Kind.MIC) else Text(stringResource(R.string.t_this_call_is_not_being_recorded), style = MaterialTheme.typography.bodyMedium, color = Color(0xFFA6A8B2))
                }
                live?.let { l ->
                    val t by produceState(0L, l.since) { while (true) { value = android.os.SystemClock.elapsedRealtime() - l.since; delay(500) } }
                    Text(duration(t), style = MaterialTheme.typography.titleLarge.mono, modifier = Modifier.padding(horizontal = 6.dp))
                }
                IconButton({ Graph.director.toggle() }) { Icon(if (live != null) Icons.Rounded.Stop else Icons.Rounded.Call, if (live != null) stringResource(R.string.t_stop_recording) else stringResource(R.string.t_record_this_call), tint = Color(0xFFFF6464)) }
            }
        }
    }
}

@Composable
private fun MiniPlayer(open: (Long) -> Unit) {
    val s by Graph.player.state.collectAsStateWithLifecycle()
    AnimatedVisibility(s.id > 0, enter = expandVertically(), exit = shrinkVertically()) {
        val ctx = LocalContext.current
        val r by produceState<com.riyadm.openacr.data.Recording?>(null, s.id) { value = Graph.db.recordings().get(s.id) }
        Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh) {
            Column(Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal))) {
                LinearProgressIndicator({ if (s.duration > 0) (s.position.toFloat() / s.duration).coerceIn(0f, 1f) else 0f }, Modifier.fillMaxWidth().height(2.dp), color = voices.them, trackColor = Color.Transparent, drawStopIndicator = {})
                Row(Modifier.fillMaxWidth().clickable { open(s.id) }.padding(16.dp, 4.dp, 4.dp, 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(r?.let { title(ctx, it.kind, it.name, it.number, it.appPackage) }.orEmpty(), style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(if (s.error) stringResource(R.string.t_this_file_cannot_be_played) else "${duration(s.position)} / ${duration(s.duration)}", style = MaterialTheme.typography.bodySmall.mono, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    IconButton({ Graph.player.toggle() }) { Icon(if (s.playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, if (s.playing) stringResource(R.string.t_pause) else stringResource(R.string.t_play)) }
                    IconButton({ Graph.player.close() }) { Icon(Icons.Rounded.Close, stringResource(R.string.t_close_player)) }
                }
            }
        }
    }
}

@Composable
fun TrashScreen(back: () -> Unit, open: (Long) -> Unit) {
    val rows = remember { Pager(PagingConfig(60, enablePlaceholders = false)) { Graph.db.recordings().page(Filter(trash = true).rows()) }.flow }.collectAsLazyPagingItems()
    val usage by remember { Graph.db.recordings().trashUsage() }.collectAsStateWithLifecycle(null)
    val scope = LocalMainScope.current
    val snack = LocalSnack.current
    val ctx = LocalContext.current
    var empty by remember { mutableStateOf(false) }
    var one by remember { mutableStateOf<RecordingRow?>(null) }
    var stuck by remember { mutableStateOf<List<Long>>(emptyList()) }
    val failed = stringResource(R.string.t_some_files_could_not_be_deleted)
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { r -> if (r.resultCode == android.app.Activity.RESULT_OK) scope.launch { Graph.library.erase(stuck) } }
    fun erase(ids: suspend () -> List<Long>) {
        scope.launch {
            val left = Graph.library.erase(ids()).ifEmpty { return@launch }
            stuck = left
            val media = if (Build.VERSION.SDK_INT >= 30) Graph.library.mediaUris(left) else emptyList()
            if (media.isEmpty() || Build.VERSION.SDK_INT < 30) snack.showSnackbar(failed)
            else runCatching { ask.launch(IntentSenderRequest.Builder(MediaStore.createDeleteRequest(ctx.contentResolver, media.take(2000))).build()) }.onFailure { snack.showSnackbar(failed) }
        }
    }
    Page(stringResource(R.string.t_trash), back, { if ((usage?.count ?: 0) > 0) androidx.compose.material3.TextButton({ empty = true }) { Text(stringResource(R.string.t_empty)) } }) {
        item { Text(stringResource(R.string.t_recordings_stay_here_for_x_days, Graph.prefs.trashDays.value), color = MaterialTheme.colorScheme.onSurfaceVariant) }
        items(rows.itemCount, key = rows.itemKey { it.id }) { i -> rows[i]?.let { r -> Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerLow) { RecordingItem(r, false, false, { one = r }, { one = r }, null) } } }
        if (usage?.count == 0) item { Empty(Icons.Rounded.CheckCircle, stringResource(R.string.t_the_trash_is_empty), stringResource(R.string.t_deleted_recordings_are_kept_here_for)) }
    }
    if (empty) Ask(stringResource(R.string.t_delete_everything_in_the_trash), pluralStringResource(R.plurals.x_recordings_x_this_cannot_be, usage?.count ?: 0, usage?.count ?: 0, size(ctx, usage?.bytes ?: 0)), stringResource(R.string.t_delete), { empty = false }, danger = true) { empty = false; erase { Graph.db.recordings().ids(Filter(trash = true).ids()) } }
    one?.let { r -> Ask(title(ctx, r.kind, r.name, r.number, r.appPackage), dateTime(r.startedAt) + " · " + duration(r.durationMs), stringResource(R.string.t_restore), { one = null }, extra = {
        androidx.compose.material3.TextButton({ one = null; erase { listOf(r.id) } }) { Text(stringResource(R.string.t_delete_for_good), color = MaterialTheme.colorScheme.error) }
    }) { one = null; scope.launch { Graph.library.restore(listOf(r.id)) } } }
}
