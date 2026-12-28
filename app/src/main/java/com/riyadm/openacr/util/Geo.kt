package com.riyadm.openacr.util

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Geocoder
import android.location.Location
import android.location.LocationManager
import android.os.CancellationSignal
import androidx.core.location.LocationManagerCompat
import com.riyadm.openacr.Graph
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale

/** Remembers where a call took place. Uses the phone's own location service only. */
@SuppressLint("MissingPermission")
class Geo(private val ctx: Context) {
    class Spot(val lat: Double, val lon: Double, val address: String?)

    private val lm = ctx.getSystemService(LocationManager::class.java)
    @Volatile private var last: Location? = null
    @Volatile private var askedAt = 0L

    val allowed get() = listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION).any { ctx.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    /** Called when a call starts. In passive mode nothing is switched on, the last known place is good enough. */
    fun capture() {
        last = null
        if (!Graph.prefs.geotag.value || !allowed) return
        askedAt = System.currentTimeMillis()
        val providers = runCatching { lm.getProviders(true) }.getOrDefault(emptyList())
        last = providers.mapNotNull { runCatching { lm.getLastKnownLocation(it) }.getOrNull() }.filter { System.currentTimeMillis() - it.time < 6 * 3_600_000 }.maxByOrNull { it.time }
        if (Graph.prefs.geoPassive.value) return
        val p = listOf("fused", LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER).firstOrNull { it in providers } ?: return
        runCatching { LocationManagerCompat.getCurrentLocation(lm, p, null as CancellationSignal?, { it.run() }) { loc -> if (loc != null) last = loc } }
    }

    suspend fun take(startedAt: Long): Spot? {
        val l = last ?: return null
        if (!Graph.prefs.geotag.value || askedAt < startedAt - 20_000) return null
        return Spot(l.latitude, l.longitude, address(l.latitude, l.longitude))
    }

    @Suppress("DEPRECATION") // the replacement needs Android 13 and does the same
    suspend fun address(lat: Double, lon: Double): String? = withContext(Dispatchers.IO) {
        runCatching {
            if (!Geocoder.isPresent()) null
            else Geocoder(ctx, Locale.getDefault()).getFromLocation(lat, lon, 1)?.firstOrNull()?.let { a -> listOfNotNull(a.thoroughfare ?: a.subLocality ?: a.featureName, a.locality ?: a.subAdminArea).distinct().joinToString(", ").ifBlank { a.getAddressLine(0) } }
        }.getOrNull()
    }

    suspend fun refreshAll(): Int {
        var n = 0
        var last = 0L
        while (true) {
            val part = Graph.db.recordings().located(last).ifEmpty { return n }
            for (r in part) { last = r.id; address(r.lat, r.lon)?.let { Graph.db.recordings().address(r.id, it); n++ } }
        }
    }
}
