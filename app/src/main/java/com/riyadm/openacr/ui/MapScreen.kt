package com.riyadm.openacr.ui

import com.riyadm.openacr.R
import androidx.compose.ui.res.stringResource
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Map
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.riyadm.openacr.Graph
import com.riyadm.openacr.data.Kind
import com.riyadm.openacr.data.Place
import com.riyadm.openacr.util.Http
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.Cache
import okhttp3.Request
import java.io.File
import kotlin.math.PI
import kotlin.math.asinh
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.tan

/** Small map of OpenStreetMap tiles. Only opened by the user, and only the visible squares are requested. */
private object Tiles {
    private val mem = LruCache<String, ImageBitmap>(160)
    private val asked = HashSet<String>()
    private val gate = Semaphore(4)
    private val client by lazy { Http.client.newBuilder().cache(Cache(File(Graph.ctx.cacheDir, "map"), 40L shl 20)).build() }

    fun get(z: Int, x: Int, y: Int): ImageBitmap? = mem.get("$z/$x/$y")

    fun load(z: Int, x: Int, y: Int, done: () -> Unit) {
        val k = "$z/$x/$y"
        if (!synchronized(asked) { asked.add(k) }) return
        Graph.scope.launch(Dispatchers.IO) {
            gate.withPermit {
                runCatching { client.newCall(Request.Builder().url("https://tile.openstreetmap.org/$k.png").build()).execute().use { r -> if (r.isSuccessful) BitmapFactory.decodeStream(r.body.byteStream())?.asImageBitmap()?.let { mem.put(k, it); done() } } }
            }
            synchronized(asked) { asked.remove(k) }
        }
    }
}

private fun px(lon: Double) = (lon + 180) / 360
private fun py(lat: Double) = (1 - asinh(tan(lat.coerceIn(-85.0, 85.0) * PI / 180)) / PI) / 2

@Composable
fun MapScreen(back: () -> Unit, open: (Long) -> Unit) {
    val places by remember { Graph.db.recordings().places() }.collectAsStateWithLifecycle(null)
    val ctx = LocalContext.current
    var cx by remember { mutableDoubleStateOf(0.5) }
    var cy by remember { mutableDoubleStateOf(0.4) }
    var zoom by remember { mutableDoubleStateOf(3.0) }
    var size by remember { mutableStateOf(IntSize.Zero) }
    var version by remember { mutableIntStateOf(0) }
    var sheet by remember { mutableStateOf<List<Place>?>(null) }
    val scope = rememberCoroutineScope()
    val text = rememberTextMeasurer()
    val v = voices
    val tile = 256 * (ctx.resources.displayMetrics.density / 2).coerceIn(1f, 2f)
    fun world() = tile * 2.0.pow(zoom)

    LaunchedEffect(places != null, size) {
        val p = places?.ifEmpty { null } ?: return@LaunchedEffect
        if (size == IntSize.Zero) return@LaunchedEffect
        val xs = p.map { px(it.lon) }
        val ys = p.map { py(it.lat) }
        cx = (xs.min() + xs.max()) / 2; cy = (ys.min() + ys.max()) / 2
        val span = max(max((xs.max() - xs.min()) / size.width, (ys.max() - ys.min()) / size.height), 1e-7)
        zoom = (ln(0.75 / span / tile) / ln(2.0)).coerceIn(2.0, 16.0)
    }

    /** Pins that would overlap are shown as one with a number. Worked out once per zoom step, not for every frame. */
    val step = floor(zoom * 2) / 2
    val groups = remember(places, step) {
        val cell = 90 / (tile * 2.0.pow(step))
        places.orEmpty().groupBy { floor(px(it.lon) / cell).toLong() to floor(py(it.lat) / cell).toLong() }.values.map { l -> Triple(l.sumOf { px(it.lon) } / l.size, l.sumOf { py(it.lat) } / l.size, l) }
    }
    fun clusters(): List<Pair<Offset, List<Place>>> {
        val w = world()
        return groups.mapNotNull { (x, y, l) ->
            val o = Offset(((x - cx) * w + size.width / 2).toFloat(), ((y - cy) * w + size.height / 2).toFloat())
            if (o.x < -80 || o.y < -80 || o.x > size.width + 80 || o.y > size.height + 80) null else o to l
        }
    }
    val pins by rememberUpdatedState(::clusters)

    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceContainer)) {
        if (places?.isEmpty() == true) Empty(Icons.Rounded.Map, stringResource(R.string.t_no_places_yet), stringResource(R.string.t_turn_on_places_under_privacy_and), Modifier.align(Alignment.Center))
        else {
            Canvas(
                Modifier.fillMaxSize().clipToBounds().onSizeChanged { size = it }
                    .pointerInput(Unit) {
                        detectTransformGestures { c, pan, z, _ ->
                            val before = world()
                            val ax = cx + (c.x - size.width / 2) / before; val ay = cy + (c.y - size.height / 2) / before
                            zoom = (zoom + ln(z.toDouble()) / ln(2.0)).coerceIn(2.0, 19.0)
                            val after = world()
                            cx = (ax - (c.x - size.width / 2) / after - pan.x / after).coerceIn(0.0, 1.0)
                            cy = (ay - (c.y - size.height / 2) / after - pan.y / after).coerceIn(0.0, 1.0)
                        }
                    }
                    .pointerInput(places) { detectTapGestures(onDoubleTap = { zoom = min(19.0, zoom + 1) }) { t -> pins().minByOrNull { hypot(it.first.x - t.x, it.first.y - t.y) }?.takeIf { hypot(it.first.x - t.x, it.first.y - t.y) < 70 }?.let { sheet = it.second } } },
            ) {
                version.let {}
                val z = floor(zoom + 0.35).toInt().coerceIn(2, 19)
                val n = 1 shl z
                val s = world() / n
                val left = cx * n - this.size.width / 2 / s
                val top = cy * n - this.size.height / 2 / s
                val dim = if (v.dark) ColorFilter.colorMatrix(ColorMatrix(floatArrayOf(-0.75f, 0f, 0f, 0f, 225f, 0f, -0.75f, 0f, 0f, 225f, 0f, 0f, -0.7f, 0f, 225f, 0f, 0f, 0f, 1f, 0f))) else null
                for (x in floor(left).toInt()..floor(left + this.size.width / s).toInt()) for (y in floor(top).toInt()..floor(top + this.size.height / s).toInt()) {
                    if (x !in 0 until n || y !in 0 until n) continue
                    val at = IntOffset(((x - left) * s).toInt(), ((y - top) * s).toInt())
                    val img = Tiles.get(z, x, y)
                    if (img != null) drawImage(img, dstOffset = at, dstSize = IntSize(s.toInt() + 1, s.toInt() + 1), colorFilter = dim) else Tiles.load(z, x, y) { scope.launch { version++ } }
                }
                for ((o, l) in clusters()) {
                    val r = if (l.size == 1) 11.dp.toPx() else 17.dp.toPx()
                    drawCircle(Color.White, r + 3.dp.toPx(), o); drawCircle(v.record, r, o)
                    if (l.size > 1) { val t = text.measure(if (l.size > 99) "99+" else "${l.size}", androidx.compose.ui.text.TextStyle(color = Color.White, fontSize = androidx.compose.ui.unit.TextUnit(13f, androidx.compose.ui.unit.TextUnitType.Sp), fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)); drawText(t, topLeft = Offset(o.x - t.size.width / 2, o.y - t.size.height / 2)) }
                }
            }
            Text("© OpenStreetMap", Modifier.align(Alignment.BottomEnd).navigationBarsPadding().padding(8.dp).background(MaterialTheme.colorScheme.surface.copy(alpha = 0.8f), MaterialTheme.shapes.small).padding(8.dp, 3.dp), style = MaterialTheme.typography.labelSmall)
        }
        IconButton(back, Modifier.statusBarsPadding().padding(10.dp).background(MaterialTheme.colorScheme.surface, CircleShape)) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.t_back)) }
    }
    sheet?.let { l ->
        ModalBottomSheet({ sheet = null }) {
            Column(Modifier.fillMaxWidth().heightIn(max = 480.dp)) {
                l.first().address?.let { Text(it, Modifier.padding(20.dp, 0.dp, 20.dp, 8.dp), style = MaterialTheme.typography.titleLarge) }
                LazyColumn { items(l.size) { i -> val p = l[i]; Item(title(ctx, Kind.PHONE, p.name, p.number, null), dateTime(p.startedAt) + " · " + duration(p.durationMs), onClick = { sheet = null; open(p.id) }) } }
            }
        }
    }
}
