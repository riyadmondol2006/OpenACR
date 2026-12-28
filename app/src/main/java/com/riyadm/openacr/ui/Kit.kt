package com.riyadm.openacr.ui

import com.riyadm.openacr.R
import androidx.compose.material3.TopAppBar
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import android.graphics.BitmapFactory
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberTopAppBarState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.riyadm.openacr.Graph
import com.riyadm.openacr.data.Kind
import com.riyadm.openacr.dsp.Peaks
import com.riyadm.openacr.util.Pref
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

val LocalSnack = compositionLocalOf { SnackbarHostState() }

@Composable
fun <T> Pref<T>.state(): State<T> = flow.collectAsStateWithLifecycle()

/** Widest a column of text or settings gets on tablets and unfolded phones. */
val ReadableWidth = 680.dp

@Composable
fun Page(title: String, back: (() -> Unit)?, actions: @Composable RowScope.() -> Unit = {}, content: LazyListScope.() -> Unit) {
    val bar = TopAppBarDefaults.exitUntilCollapsedScrollBehavior(rememberTopAppBarState())
    Scaffold(
        Modifier.nestedScroll(bar.nestedScrollConnection),
        topBar = {
            val conf = LocalConfiguration.current
            val roomy = conf.screenWidthDp.dp > ReadableWidth
            val ground = MaterialTheme.colorScheme.background
            val name = @Composable { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) }
            val up = @Composable { if (back != null) IconButton(back) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.t_back)) } }
            val colors = TopAppBarDefaults.topAppBarColors(containerColor = ground, scrolledContainerColor = if (roomy) ground else MaterialTheme.colorScheme.surfaceContainer)
            // Above the content also where that is narrower than the screen.
            Box(Modifier.fillMaxWidth().background(ground), Alignment.TopCenter) {
                val within = Modifier.widthIn(max = ReadableWidth)
                // A phone on its side has no room for a large title.
                if (conf.screenHeightDp < 480) TopAppBar(name, within, up, actions, scrollBehavior = bar, colors = colors)
                else LargeTopAppBar(name, within, up, actions, expandedHeight = if (back == null) 116.dp else TopAppBarDefaults.LargeAppBarExpandedHeight, scrollBehavior = bar, colors = colors)
            }
        },
        snackbarHost = { SnackbarHost(LocalSnack.current) }, containerColor = MaterialTheme.colorScheme.background,
    ) { pad ->
        Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)), Alignment.TopCenter) {
            LazyColumn(Modifier.widthIn(max = ReadableWidth).fillMaxSize(), contentPadding = PaddingValues(16.dp, pad.calculateTopPadding(), 16.dp, pad.calculateBottomPadding() + 32.dp), verticalArrangement = Arrangement.spacedBy(14.dp), content = content)
        }
    }
}

/** A titled group of rows. */
@Composable
fun Group(title: String? = null, modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) = Column(modifier.fillMaxWidth()) {
    if (title != null) Text(title, Modifier.padding(start = 4.dp, bottom = 8.dp, top = 6.dp).semantics { heading() }, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.titleSmall)
    Surface(color = MaterialTheme.colorScheme.surfaceContainerLow, shape = MaterialTheme.shapes.large) { Column(Modifier.fillMaxWidth(), content = content) }
}

@Composable
fun Divide() = HorizontalDivider(Modifier.padding(start = 18.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))

@Composable
fun Item(title: String, text: String? = null, icon: ImageVector? = null, tint: Color = MaterialTheme.colorScheme.onSurfaceVariant, modifier: Modifier = Modifier, enabled: Boolean = true, onClick: (() -> Unit)? = null, end: (@Composable () -> Unit)? = null) {
    val fade = if (enabled) 1f else 0.45f
    Row((if (onClick != null) modifier.clickable(enabled, onClick = onClick) else modifier).fillMaxWidth().heightIn(min = 60.dp).padding(18.dp, 11.dp), verticalAlignment = Alignment.CenterVertically) {
        if (icon != null) { Icon(icon, null, Modifier.size(22.dp), tint.copy(alpha = fade)); Spacer(Modifier.width(16.dp)) }
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface.copy(alpha = fade))
            if (!text.isNullOrEmpty()) Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = fade))
        }
        if (end != null) { Spacer(Modifier.width(12.dp)); end() }
    }
}

@Composable
fun Toggle(title: String, text: String? = null, on: Boolean, icon: ImageVector? = null, enabled: Boolean = true, change: (Boolean) -> Unit) =
    Item(title, text, icon, enabled = enabled, modifier = Modifier.toggleable(on, enabled, Role.Switch, onValueChange = change), end = { Switch(on, null, enabled = enabled) })

@Composable
fun Toggle(title: String, text: String? = null, pref: Pref<Boolean>, enabled: Boolean = true, after: (Boolean) -> Unit = {}) {
    val on by pref.state()
    Toggle(title, text, on, enabled = enabled) { pref.value = it; after(it) }
}

@Composable
fun <T> Choose(title: String, value: T, options: List<Pair<T, String>>, text: String? = null, enabled: Boolean = true, pick: (T) -> Unit) {
    var open by rememberSaveable { mutableStateOf(false) }
    Item(title, options.firstOrNull { it.first == value }?.second ?: text, enabled = enabled, onClick = { open = true })
    if (open) AlertDialog(
        onDismissRequest = { open = false }, confirmButton = { TextButton({ open = false }) { Text(stringResource(R.string.t_cancel)) } }, title = { Text(title) },
        text = {
            LazyColumn {
                if (text != null) item { Text(text, Modifier.padding(bottom = 10.dp)) }
                items(options.size) { i ->
                    val (v, label) = options[i]
                    Row(Modifier.fillMaxWidth().clip(MaterialTheme.shapes.medium).selectable(v == value, role = Role.RadioButton) { pick(v); open = false }.heightIn(min = 48.dp).padding(end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(v == value, null, Modifier.padding(12.dp))
                        Text(label, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
                    }
                }
            }
        },
    )
}

@Composable
fun Slide(title: String, value: Float, range: ClosedFloatingPointRange<Float>, steps: Int, label: (Float) -> String, text: String? = null, change: (Float) -> Unit) {
    var v by remember(value) { mutableFloatStateOf(value) }
    Column(Modifier.fillMaxWidth().padding(18.dp, 11.dp)) {
        Row { Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium); Text(label(v), style = MaterialTheme.typography.titleSmall.mono, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        if (text != null) Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Slider(v, { v = it }, Modifier.systemGestureExclusion(), onValueChangeFinished = { change(v) }, valueRange = range, steps = steps)
    }
}

@Composable
fun Ask(title: String, text: String?, yes: String, dismiss: () -> Unit, danger: Boolean = false, extra: (@Composable ColumnScope.() -> Unit)? = null, enabled: Boolean = true, ok: () -> Unit) = AlertDialog(
    onDismissRequest = dismiss, title = { Text(title) },
    text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) { if (text != null) Text(text); extra?.invoke(this) } },
    confirmButton = { TextButton({ ok() }, enabled = enabled) { Text(yes, color = if (danger) MaterialTheme.colorScheme.error else Color.Unspecified) } },
    dismissButton = { TextButton(dismiss) { Text(stringResource(R.string.t_cancel)) } },
)

@Composable
fun AskText(title: String, start: String, label: String, yes: String = stringResource(R.string.t_save), lines: Int = 1, text: String? = null, dismiss: () -> Unit, ok: (String) -> Unit) {
    var v by rememberSaveable { mutableStateOf(start) }
    Ask(title, text, yes, dismiss, extra = { OutlinedTextField(v, { v = it }, Modifier.fillMaxWidth(), label = { Text(label) }, singleLine = lines == 1, minLines = lines, maxLines = max(lines, 8)) }) { ok(v); dismiss() }
}

@Composable
fun Empty(icon: ImageVector, title: String, text: String, modifier: Modifier = Modifier, action: (@Composable () -> Unit)? = null) = Column(modifier.fillMaxWidth().padding(32.dp, 48.dp), horizontalAlignment = Alignment.CenterHorizontally) {
    Box(Modifier.size(72.dp).background(MaterialTheme.colorScheme.surfaceContainerHigh, CircleShape), Alignment.Center) { Icon(icon, null, Modifier.size(32.dp), MaterialTheme.colorScheme.onSurfaceVariant) }
    Spacer(Modifier.height(18.dp))
    Text(title, style = MaterialTheme.typography.titleLarge, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
    Spacer(Modifier.height(6.dp))
    Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyLarge, textAlign = androidx.compose.ui.text.style.TextAlign.Center, modifier = Modifier.widthIn(max = 360.dp))
    if (action != null) { Spacer(Modifier.height(20.dp)); action() }
}

// People

private val photos = android.util.LruCache<String, ImageBitmap>(120)

/** Contact photo if there is one, otherwise the first letter on a colour that stays the same for a person. */
@Composable
fun Avatar(name: String?, number: String?, kind: Kind, size: Dp = 46.dp, selected: Boolean = false) = key(number) {
    val ctx = LocalContext.current
    val photo by produceState(number?.let { photos.get(it) }, number) {
        if (value != null || number == null) return@produceState
        value = withContext(Dispatchers.IO) { Graph.contacts.find(number)?.photo?.let { u -> runCatching { ctx.contentResolver.openInputStream(u)?.use { BitmapFactory.decodeStream(it)?.asImageBitmap() } }.getOrNull() } }?.also { photos.put(number, it) }
    }
    val v = voices
    val hue = abs((name ?: number ?: kind.name).hashCode()) % 6
    val (bg, fg) = when {
        selected -> MaterialTheme.colorScheme.primary to MaterialTheme.colorScheme.onPrimary
        kind == Kind.MIC -> v.record.copy(alpha = 0.16f) to v.record
        else -> listOf(Color(0xFF5B57D6), Color(0xFF0E9E83), Color(0xFFC2410C), Color(0xFF0369A1), Color(0xFFA21C6B), Color(0xFF4D7C0F))[hue].let { it.copy(alpha = if (v.dark) 0.34f else 0.14f) to if (v.dark) androidx.compose.ui.graphics.lerp(it, Color.White, 0.6f) else it }
    }
    Box(Modifier.size(size).clip(CircleShape).background(bg), Alignment.Center) {
        val p = photo
        val letter = name?.firstOrNull { it.isLetterOrDigit() }?.uppercase()
        when {
            selected -> Icon(Icons.Rounded.Check, null, tint = fg)
            p != null -> Image(p, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            kind == Kind.MIC -> Icon(Icons.Rounded.Mic, null, Modifier.size(size * 0.5f), fg)
            letter != null -> Text(letter, color = fg, style = MaterialTheme.typography.titleMedium, fontSize = (size.value * 0.4f).sp)
            else -> Icon(Icons.Rounded.Person, null, Modifier.size(size * 0.55f), fg)
        }
    }
}

// Sound

/** The outline of a recording. With two sides, yours grows upwards and theirs downwards. */
@Composable
fun Waveform(peaks: ByteArray?, channels: Int, split: Boolean, progress: Float, marks: List<Float>, modifier: Modifier = Modifier, onSeek: (Float) -> Unit) {
    val v = voices
    val idle = MaterialTheme.colorScheme.outline.copy(alpha = 0.45f)
    val head = MaterialTheme.colorScheme.onSurface
    val seek by rememberUpdatedState(onSeek)
    var drag by remember { mutableStateOf<Float?>(null) }
    val density = androidx.compose.ui.platform.LocalDensity.current
    androidx.compose.foundation.layout.BoxWithConstraints(
        modifier.pointerInput(Unit) { detectTapGestures { seek((it.x / size.width).coerceIn(0f, 1f)) } }
            .pointerInput(Unit) { detectHorizontalDragGestures(onDragStart = { drag = it.x / size.width }, onDragEnd = { drag?.let(seek); drag = null }, onDragCancel = { drag = null }) { c, _ -> c.consume(); drag = (c.position.x / size.width).coerceIn(0f, 1f) } },
    ) {
        val bars = with(density) { (maxWidth.toPx() / 5.dp.toPx()).toInt().coerceIn(20, 400) }
        val a = remember(peaks, bars) { Peaks.bars(peaks ?: ByteArray(0), channels, 0, bars) }
        val b = remember(peaks, bars) { if (channels == 2) Peaks.bars(peaks ?: ByteArray(0), channels, 1, bars) else a }
        Canvas(Modifier.fillMaxSize()) {
            val step = size.width / bars
            val w = step * 0.62f
            val mid = size.height / 2
            val at = drag ?: progress
            val r = CornerRadius(w / 2)
            for (i in 0 until bars) {
                val x = i * step + (step - w) / 2
                val played = (i + 0.5f) / bars <= at
                val up = max(a[i] * (mid - 6f), w / 2)
                val down = max(b[i] * (mid - 6f), w / 2)
                drawRoundRect(if (played) (if (split) v.you else v.them) else idle, Offset(x, mid - up), Size(w, if (split) up - 1.5f else up), r)
                drawRoundRect(if (played) v.them else idle, Offset(x, if (split) mid + 1.5f else mid), Size(w, down), r)
            }
            for (m in marks) { drawLine(v.record, Offset(m * size.width, 0f), Offset(m * size.width, size.height), 2.dp.toPx()); drawCircle(v.record, 4.dp.toPx(), Offset(m * size.width, 4.dp.toPx())) }
            drawLine(head, Offset(at * size.width, 0f), Offset(at * size.width, size.height), 2.dp.toPx())
        }
    }
}

/** Two bars that move with both voices while recording. */
@Composable
fun LiveLevels(modifier: Modifier = Modifier, both: Boolean = true) {
    val l by Graph.recorder.levels.collectAsStateWithLifecycle()
    val a by animateFloatAsState(l.first, spring(stiffness = 900f), label = "you")
    val b by animateFloatAsState(l.second, spring(stiffness = 900f), label = "them")
    val v = voices
    Canvas(modifier) {
        val h = size.height * 0.32f
        val back = Color.White.copy(alpha = 0.16f)
        for ((i, x) in listOf(a to v.you, b to v.them).take(if (both) 2 else 1).withIndex()) {
            val y = if (both) i * (size.height - h) else (size.height - h) / 2
            drawRoundRect(back, Offset(0f, y), Size(size.width, h), CornerRadius(h / 2))
            drawRoundRect(x.second, Offset(0f, y), Size(max(h, size.width * x.first), h), CornerRadius(h / 2))
        }
    }
}

/** Swiping a row does one of two things and springs back, so nothing disappears by accident. */
@Composable
fun SwipeRow(left: ImageVector, leftTint: Color, onLeft: () -> Unit, right: ImageVector, rightTint: Color, onRight: () -> Unit, enabled: Boolean, content: @Composable () -> Unit) {
    val x = remember { Animatable(0f) }
    val scope = rememberCoroutineScope()
    val doLeft by rememberUpdatedState(onLeft)
    val doRight by rememberUpdatedState(onRight)
    Box(Modifier.fillMaxWidth()) {
        val v = x.value
        if (v != 0f) Box(Modifier.matchParentSize().background((if (v > 0) rightTint else leftTint).copy(alpha = 0.18f)).padding(horizontal = 26.dp), if (v > 0) AbsoluteAlignment.CenterLeft else AbsoluteAlignment.CenterRight) { Icon(if (v > 0) right else left, null, tint = if (v > 0) rightTint else leftTint) }
        Box(
            Modifier.absoluteOffset { IntOffset(x.value.roundToInt(), 0) }.background(MaterialTheme.colorScheme.background).pointerInput(enabled) {
                if (!enabled) return@pointerInput
                val limit = 96.dp.toPx()
                detectHorizontalDragGestures(
                    onDragEnd = { val at = x.value; if (at > limit * 0.8f) doRight() else if (at < -limit * 0.8f) doLeft(); scope.launch { x.animateTo(0f, spring(stiffness = 500f)) } },
                    onDragCancel = { scope.launch { x.animateTo(0f) } },
                ) { c, d -> c.consume(); scope.launch { x.snapTo((x.value + d).coerceIn(-limit * 1.3f, limit * 1.3f)) } }
            },
        ) { content() }
    }
}

@Composable
fun Dot(color: Color, size: Dp = 10.dp) { val c by animateColorAsState(color, label = "dot"); Box(Modifier.size(size).background(c, CircleShape)) }

