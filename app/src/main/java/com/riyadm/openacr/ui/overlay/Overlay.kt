package com.riyadm.openacr.ui.overlay

import com.riyadm.openacr.R
import androidx.compose.ui.res.stringResource
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Block
import androidx.compose.material.icons.rounded.Bookmark
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.FiberManualRecord
import androidx.compose.material.icons.rounded.PersonAdd
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.riyadm.openacr.Graph
import com.riyadm.openacr.data.Names
import com.riyadm.openacr.data.Recording
import com.riyadm.openacr.data.RuleMode
import com.riyadm.openacr.record.setRule
import com.riyadm.openacr.ui.Dot
import com.riyadm.openacr.ui.OpenAcrTheme
import com.riyadm.openacr.ui.duration
import com.riyadm.openacr.ui.mono
import com.riyadm.openacr.ui.title
import com.riyadm.openacr.util.Notifications
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Small windows on top of other apps: the recording button during a call and the card after it. */
@SuppressLint("StaticFieldLeak") // application context, removed when hidden
object Overlay {
    private class Window(val ctx: Context, val params: WindowManager.LayoutParams, content: @Composable (Window) -> Unit) : LifecycleOwner, SavedStateRegistryOwner {
        private val registry = LifecycleRegistry(this)
        private val saved = SavedStateRegistryController.create(this)
        override val lifecycle: Lifecycle get() = registry
        override val savedStateRegistry: SavedStateRegistry get() = saved.savedStateRegistry
        val wm: WindowManager = ctx.getSystemService(WindowManager::class.java)
        val view = ComposeView(ctx)

        init {
            saved.performRestore(null as Bundle?)
            view.setViewTreeLifecycleOwner(this)
            view.setViewTreeSavedStateRegistryOwner(this)
            view.setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
            view.setContent { OpenAcrTheme { content(this) } }
            wm.addView(view, params)
            registry.currentState = Lifecycle.State.RESUMED
        }

        fun move() { runCatching { wm.updateViewLayout(view, params) } }
        fun close() { registry.currentState = Lifecycle.State.DESTROYED; runCatching { wm.removeView(view) } }
    }

    private var controls: Window? = null
    private var card: Window? = null

    private fun params(gravity: Int) = WindowManager.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT).apply { this.gravity = gravity }

    fun showControls(ctx: Context) {
        if (controls != null || !Settings.canDrawOverlays(ctx)) return
        val left = Graph.prefs.overlayLeft.value
        val p = params(Gravity.TOP or if (left) Gravity.LEFT else Gravity.RIGHT).apply { y = ctx.resources.displayMetrics.heightPixels * Graph.prefs.overlayY.value / 100 }
        controls = runCatching { Window(ctx.applicationContext, p) { w -> Bubble(left) { dy -> p.y = (p.y + dy).coerceIn(0, ctx.resources.displayMetrics.heightPixels - 200); w.move(); Graph.prefs.overlayY.value = p.y * 100 / ctx.resources.displayMetrics.heightPixels } } }.getOrNull()
    }

    fun hideControls() { controls?.close(); controls = null }

    /** @return false when windows on top of other apps are not allowed */
    fun showAfterCall(ctx: Context, r: Recording): Boolean {
        if (!Settings.canDrawOverlays(ctx)) return false
        card?.close()
        card = runCatching { Window(ctx.applicationContext, params(Gravity.BOTTOM).apply { width = WindowManager.LayoutParams.MATCH_PARENT; y = 60 }) { Card(ctx, r) { card?.close(); card = null } } }.getOrNull()
        return card != null
    }
}

private val Ink = Color(0xFF1B1D25)
private val Paper = Color(0xFFF6F4EF)

@Composable
private fun Bubble(left: Boolean, drag: (Int) -> Unit) {
    val live by Graph.recorder.live.collectAsStateWithLifecycle()
    val call by Graph.director.call.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var open by remember { mutableStateOf(false) }
    val label = stringResource(R.string.t_recording_controls)
    LaunchedEffect(open, live) { if (open) { delay(6000); open = false } }
    val shape = if (left) RoundedCornerShape(0.dp, 28.dp, 28.dp, 0.dp) else RoundedCornerShape(28.dp, 0.dp, 0.dp, 28.dp)
    Surface(color = Ink.copy(alpha = 0.94f), contentColor = Paper, shape = shape, modifier = Modifier.pointerInput(Unit) { detectDragGestures { c, d -> c.consume(); drag(d.y.toInt()) } }) {
        Column(Modifier.padding(vertical = 4.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Row(Modifier.clickable(onClickLabel = label) { open = !open }.heightIn(min = 48.dp).widthIn(min = 48.dp).padding(14.dp, 12.dp), Arrangement.Center, Alignment.CenterVertically) {
                Dot(if (live != null) Color(0xFFFF6464) else Color(0xFF7E808B), 11.dp)
                live?.let { l -> val t by produceState(0L, l.since) { while (true) { value = android.os.SystemClock.elapsedRealtime() - l.since; delay(1000) } }; Spacer(Modifier.width(8.dp)); Text(duration(t), style = MaterialTheme.typography.labelLarge.mono) }
            }
            AnimatedVisibility(open) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    IconButton({ Graph.director.toggle(); open = false }) { Icon(if (live != null) Icons.Rounded.Stop else Icons.Rounded.FiberManualRecord, if (live != null) stringResource(R.string.t_stop_recording) else stringResource(R.string.t_record_this_call), tint = Color(0xFFFF6464)) }
                    if (live != null) IconButton({ Graph.director.mark() }) { Icon(Icons.Rounded.Bookmark, stringResource(R.string.t_add_mark)) }
                    val c = call
                    val key = Names.key(c?.number)
                    if (key != null) {
                        IconButton({ scope.launch { setRule(key, c?.number.orEmpty(), c?.name, RuleMode.ALWAYS) }; open = false }) { Icon(Icons.Rounded.PersonAdd, stringResource(R.string.t_always_record_this_caller)) }
                        IconButton({ scope.launch { setRule(key, c?.number.orEmpty(), c?.name, RuleMode.NEVER) }; open = false }) { Icon(Icons.Rounded.Block, stringResource(R.string.t_never_record_this_caller)) }
                    }
                }
            }
        }
    }
}

@Composable
private fun Card(ctx: Context, r: Recording, close: () -> Unit) {
    LaunchedEffect(Unit) { delay(12_000); close() }
    fun act(block: suspend () -> Unit) { Graph.scope.launch { block() }; close() }
    Box(Modifier.fillMaxWidth().padding(12.dp), Alignment.Center) {
        Surface(Modifier.widthIn(max = 480.dp).fillMaxWidth(), RoundedCornerShape(28.dp), Ink, Paper, shadowElevation = 10.dp) {
            Column(Modifier.padding(20.dp, 16.dp, 12.dp, 12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(title(ctx, r.kind, r.name, r.number, r.appPackage), style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(stringResource(R.string.t_x_recorded, duration(r.durationMs)), style = MaterialTheme.typography.bodyMedium, color = Color(0xFFA6A8B2))
                    }
                    IconButton(close) { Icon(Icons.Rounded.Close, stringResource(R.string.t_close)) }
                }
                Row(Modifier.fillMaxWidth().padding(top = 8.dp), Arrangement.SpaceBetween) {
                    Quick(Icons.Rounded.PlayArrow, stringResource(R.string.t_listen)) { runCatching { Notifications.open(ctx, "recording/${r.id}").send() }; close() }
                    Quick(Icons.Rounded.Star, stringResource(R.string.t_star)) { act { Graph.db.recordings().star(listOf(r.id), true) } }
                    Quick(Icons.Rounded.Delete, stringResource(R.string.t_delete)) { act { Graph.library.trash(listOf(r.id)) } }
                    if (r.numberKey != null) Quick(Icons.Rounded.Block, stringResource(R.string.t_never)) { act { setRule(r.numberKey, r.number.orEmpty(), r.name, RuleMode.NEVER) } }
                }
            }
        }
    }
}

@Composable
private fun Quick(icon: ImageVector, label: String, click: () -> Unit) = Column(Modifier.clip(RoundedCornerShape(16.dp)).clickable(onClick = click).padding(12.dp, 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
    Box(Modifier.size(42.dp).background(Color(0xFF2E313B), CircleShape), Alignment.Center) { Icon(icon, null, Modifier.size(22.dp)) }
    Text(label, Modifier.padding(top = 5.dp), style = MaterialTheme.typography.labelMedium)
}
