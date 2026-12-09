package com.obdiitools.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Map
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import com.google.android.gms.maps.CameraUpdateFactory
import com.google.android.gms.maps.model.LatLng
import com.google.android.gms.maps.model.LatLngBounds
import com.google.maps.android.compose.Circle
import com.google.maps.android.compose.GoogleMap
import com.google.maps.android.compose.Marker
import com.google.maps.android.compose.MarkerState
import com.google.maps.android.compose.Polyline
import com.google.maps.android.compose.rememberCameraPositionState
import com.obdiitools.data.SessionDataPoint
import com.obdiitools.data.SpeedUnit
import com.obdiitools.data.UserPreferences
import com.obdiitools.ui.components.GlassCard
import com.obdiitools.ui.theme.BackgroundDeep
import com.obdiitools.ui.theme.NeonCyan
import com.obdiitools.ui.theme.NeonOrange
import com.obdiitools.ui.theme.TextPrimary
import com.obdiitools.ui.theme.TextSecondary
import com.obdiitools.util.UnitConverter
import com.obdiitools.viewmodel.SessionViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SessionMapScreen(sessionId: Long, onBack: () -> Unit) {
    val viewModel: SessionViewModel = hiltViewModel()
    val gpsPoints by viewModel.gpsPoints.collectAsState()
    val prefs by viewModel.userPreferences.collectAsState()
    var selectedPoint by remember { mutableStateOf<SessionDataPoint?>(null) }

    // Cumulative fuel (litres) at each GPS index
    val cumulativeFuel = remember(gpsPoints) {
        val result = FloatArray(gpsPoints.size)
        var total = 0f
        for (i in 1 until gpsPoints.size) {
            val prev = gpsPoints[i - 1]
            val curr = gpsPoints[i]
            val maf = prev.mafGramsPerSec
            if (maf != null && maf > 0f) {
                val elapsedHours = (curr.timestampMs - prev.timestampMs) / 3_600_000f
                total += UnitConverter.fuelFlowLph(maf) * elapsedHours
            }
            result[i] = total
        }
        result.toList()
    }

    // Cumulative distance (metres) at each GPS index
    val cumulativeDistancesM = remember(gpsPoints) {
        val result = FloatArray(gpsPoints.size)
        for (i in 1 until gpsPoints.size) {
            val prev = gpsPoints[i - 1]
            val curr = gpsPoints[i]
            result[i] = result[i - 1] + if (
                prev.latitude != null && prev.longitude != null &&
                curr.latitude != null && curr.longitude != null
            ) {
                haversineMetres(prev.latitude, prev.longitude, curr.latitude, curr.longitude).toFloat()
            } else 0f
        }
        result.toList()
    }
    val totalDistanceM = cumulativeDistancesM.lastOrNull() ?: 0f

    val costAtPoint = remember(selectedPoint, cumulativeFuel, prefs) {
        selectedPoint?.let { pt ->
            val idx = gpsPoints.indexOfFirst { it.id == pt.id }
            if (idx >= 0) UnitConverter.fuelCost(cumulativeFuel.getOrElse(idx) { 0f }, prefs)
            else null
        }
    }

    val distanceInfoM: Pair<Float, Float>? = remember(selectedPoint, cumulativeDistancesM) {
        selectedPoint?.let { pt ->
            val idx = gpsPoints.indexOfFirst { it.id == pt.id }
            if (idx >= 0) {
                val soFar = cumulativeDistancesM.getOrElse(idx) { 0f }
                soFar to (totalDistanceM - soFar)
            } else null
        }
    }

    // Speed limit fetched on-demand from OSM Overpass when a point is selected
    var speedLimitKph by remember { mutableStateOf<Float?>(null) }
    var speedLimitLoading by remember { mutableStateOf(false) }
    LaunchedEffect(selectedPoint) {
        val pt = selectedPoint
        if (pt?.latitude != null && pt.longitude != null) {
            speedLimitLoading = true
            speedLimitKph = null
            speedLimitKph = fetchSpeedLimitKph(pt.latitude, pt.longitude)
            speedLimitLoading = false
        } else {
            speedLimitKph = null
            speedLimitLoading = false
        }
    }

    LaunchedEffect(sessionId) { viewModel.loadGpsTrail(sessionId) }

    val startMarkerState = remember(gpsPoints) {
        gpsPoints.firstOrNull()?.let { MarkerState(position = it.latLng()) }
    }
    val endMarkerState = remember(gpsPoints) {
        gpsPoints.lastOrNull()?.let { MarkerState(position = it.latLng()) }
    }
    val cameraPositionState = rememberCameraPositionState()
    LaunchedEffect(gpsPoints) {
        if (gpsPoints.size >= 2) {
            val bounds = LatLngBounds.builder().apply {
                gpsPoints.forEach { include(it.latLng()) }
            }.build()
            cameraPositionState.animate(CameraUpdateFactory.newLatLngBounds(bounds, 80))
        }
    }

    Box(Modifier.fillMaxSize()) {
        if (gpsPoints.isEmpty()) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(BackgroundDeep),
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(
                        Icons.Default.Map,
                        contentDescription = null,
                        tint = TextSecondary.copy(alpha = 0.4f),
                        modifier = Modifier.size(64.dp),
                    )
                    Spacer(Modifier.height(16.dp))
                    Text(
                        "No GPS data recorded",
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 16.sp,
                        color = TextSecondary,
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "Grant location permission before connecting",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        color = TextSecondary.copy(alpha = 0.6f),
                    )
                }
            }
        } else {
            GoogleMap(
                modifier = Modifier.fillMaxSize(),
                cameraPositionState = cameraPositionState,
                onMapClick = { tapped ->
                    selectedPoint = gpsPoints
                        .filter { it.latitude != null && it.longitude != null }
                        .minByOrNull { pt ->
                            haversineMetres(tapped.latitude, tapped.longitude, pt.latitude!!, pt.longitude!!)
                        }
                },
            ) {
                Polyline(
                    points = gpsPoints.map { it.latLng() },
                    color  = NeonCyan,
                    width  = 8f,
                )
                startMarkerState?.let { markerState ->
                    Marker(state = markerState, title = "Start")
                }
                endMarkerState?.let { markerState ->
                    Marker(state = markerState, title = "End")
                }
                selectedPoint?.let { pt ->
                    Circle(
                        center      = pt.latLng(),
                        radius      = 20.0,
                        fillColor   = NeonOrange.copy(alpha = 0.5f),
                        strokeColor = NeonOrange,
                        strokeWidth = 4f,
                    )
                }
            }
        }

        TopAppBar(
        windowInsets = WindowInsets(0, 0, 0, 0),
            title = {
                Column {
                    Text(
                        "GPS TRAIL",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp,
                        color = NeonCyan,
                        letterSpacing = 2.sp,
                    )
                    Text(
                        "Session Map",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 18.sp,
                        color = TextPrimary,
                    )
                }
            },
            navigationIcon = {
                IconButton(onClick = onBack) {
                    Icon(Icons.Default.Close, contentDescription = "Close map", tint = TextPrimary)
                }
            },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = BackgroundDeep.copy(alpha = 0.85f)),
        )

        AnimatedVisibility(
            visible = selectedPoint != null,
            modifier = Modifier.align(Alignment.BottomCenter),
            enter = slideInVertically { it },
            exit  = slideOutVertically { it },
        ) {
            selectedPoint?.let { pt ->
                OBDPointCard(
                    point = pt,
                    prefs = prefs,
                    sessionStartMs = gpsPoints.firstOrNull()?.timestampMs ?: pt.timestampMs,
                    costSoFar = costAtPoint,
                    speedLimitKph = speedLimitKph,
                    speedLimitLoading = speedLimitLoading,
                    distanceInfoM = distanceInfoM,
                    onDismiss = { selectedPoint = null },
                )
            }
        }
    }
}

@Composable
private fun OBDPointCard(
    point: SessionDataPoint,
    prefs: UserPreferences,
    sessionStartMs: Long,
    costSoFar: Float?,
    speedLimitKph: Float?,
    speedLimitLoading: Boolean,
    distanceInfoM: Pair<Float, Float>?,
    onDismiss: () -> Unit,
) {
    val totalSec = (point.timestampMs - sessionStartMs) / 1000
    val timeLabel = "%d:%02d into session".format(totalSec / 60, totalSec % 60)

    val distLabel: String? = distanceInfoM?.let { (soFarM, remainingM) ->
        val (soFar, remaining) = when (prefs.speedUnit) {
            SpeedUnit.MPH -> soFarM / 1609.34f to remainingM / 1609.34f
            SpeedUnit.KMH -> soFarM / 1000f to remainingM / 1000f
        }
        val unit = if (prefs.speedUnit == SpeedUnit.MPH) "mi" else "km"
        "${"%.1f".format(soFar)} / -${"%.1f".format(remaining)} $unit"
    }

    val headerLine = if (distLabel != null) "$timeLabel  ·  $distLabel" else timeLabel

    GlassCard(
        modifier = Modifier
            .fillMaxWidth()
            .padding(12.dp),
        accentColor = NeonOrange,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    headerLine,
                    modifier = Modifier.weight(1f),
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 11.sp,
                    color = NeonOrange,
                )
                IconButton(onClick = onDismiss, modifier = Modifier.size(20.dp)) {
                    Icon(Icons.Default.Close, contentDescription = "Dismiss", tint = TextSecondary)
                }
            }
            val limitStr = when {
                speedLimitLoading -> "?"
                speedLimitKph != null -> UnitConverter.formatSpeed(speedLimitKph.toInt(), prefs.speedUnit)
                else -> "--"
            }
            val stats = buildList {
                point.speedKph?.let { add("Speed / Limit" to "${UnitConverter.formatSpeed(it, prefs.speedUnit)} / $limitStr ${prefs.speedUnit.symbol}") }
                point.rpm?.let { add("RPM" to "$it") }
                point.coolantTempC?.let { add("Coolant" to "${UnitConverter.formatTemp(it, prefs.temperatureUnit)} ${prefs.temperatureUnit.symbol}") }
                point.throttlePercent?.let { add("Throttle" to "${"%.0f".format(it)}%") }
                point.engineLoadPercent?.let { add("Load" to "${"%.0f".format(it)}%") }
                costSoFar?.let { add("Est. Cost" to "$${"%.2f".format(it)}") }
            }
            stats.chunked(3).forEach { row ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceAround,
                ) {
                    row.forEach { (label, value) -> OBDPointStat(label, value) }
                }
            }
        }
    }
}

@Composable
private fun OBDPointStat(label: String, value: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            value,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold,
            fontSize = 13.sp,
            color = TextPrimary,
        )
        Text(
            label,
            fontFamily = FontFamily.Monospace,
            fontSize = 9.sp,
            color = TextSecondary,
        )
    }
}

private val OVERPASS_ENDPOINTS = listOf(
    "https://overpass-api.de/api/interpreter",
    "https://overpass.kumi.systems/api/interpreter",
    "https://maps.mail.ru/osm/tools/overpass/api/interpreter",
)

private suspend fun fetchSpeedLimitKph(lat: Double, lon: Double): Float? = withContext(Dispatchers.IO) {
    val query = "[out:json][timeout:20];way(around:50,$lat,$lon)[highway];out tags;"
    val encoded = URLEncoder.encode(query, "UTF-8")

    coroutineScope {
        val connectionRefs = OVERPASS_ENDPOINTS.map {
            java.util.concurrent.atomic.AtomicReference<HttpURLConnection?>(null)
        }
        val completedResults = Channel<Float?>(OVERPASS_ENDPOINTS.size)
        val jobs = OVERPASS_ENDPOINTS.mapIndexed { index, endpoint ->
            async {
                var conn: HttpURLConnection? = null
                val result = try {
                    val opened = URL("$endpoint?data=$encoded").openConnection() as HttpURLConnection
                    conn = opened
                    connectionRefs[index].set(opened)
                    opened.connectTimeout = 20_000
                    opened.readTimeout = 25_000
                    opened.setRequestProperty("User-Agent", "OBDIITools/1.0")
                    val code = opened.responseCode
                    if (code != 200) {
                        android.util.Log.w("SpeedLimit", "$endpoint HTTP $code")
                        null
                    } else {
                        val json = opened.inputStream.bufferedReader().use { it.readText() }
                        val elements = JSONObject(json).getJSONArray("elements")
                        android.util.Log.d("SpeedLimit", "$endpoint -> ${elements.length()} way(s)")
                        var speed: Float? = null
                        for (i in 0 until elements.length()) {
                            val tags = elements.getJSONObject(i).optJSONObject("tags") ?: continue
                            val raw = tags.optString("maxspeed", "").takeIf { it.isNotEmpty() }
                                ?: tags.optString("maxspeed:advisory", "").takeIf { it.isNotEmpty() }
                                ?: continue
                            speed = parseMaxspeedKph(raw)
                            if (speed != null) break
                        }
                        speed
                    }
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    android.util.Log.e("SpeedLimit", "Fetch failed ($endpoint): ${error.message}")
                    null
                } finally {
                    conn?.let { opened ->
                        opened.disconnect()
                        connectionRefs[index].compareAndSet(opened, null)
                    }
                }
                completedResults.send(result)
            }
        }

        try {
            repeat(jobs.size) {
                val result = completedResults.receive()
                if (result != null) return@coroutineScope result
            }
            null
        } finally {
            jobs.forEach { it.cancel() }
            completedResults.cancel()
            // Abort outstanding blocking reads as soon as a mirror wins or the
            // caller leaves the map screen.
            connectionRefs.forEach { it.getAndSet(null)?.disconnect() }
        }
    }
}

private fun parseMaxspeedKph(value: String): Float? {
    val s = value.trim().lowercase()
    if (s in setOf("none", "signals", "national", "rural", "urban", "living_street", "walk")) return null
    val mphMatch = Regex("""^(\d+(?:\.\d+)?)\s*mph$""").find(s)
    if (mphMatch != null) return mphMatch.groupValues[1].toFloat() * 1.60934f
    return s.replace(Regex("""\s*km[/h]*$"""), "").toFloatOrNull()
}

private fun haversineMetres(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
    val r = 6_371_000.0
    val dLat = Math.toRadians(lat2 - lat1)
    val dLon = Math.toRadians(lon2 - lon1)
    val a = sin(dLat / 2).let { it * it } +
            cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLon / 2).let { it * it }
    return 2 * r * asin(sqrt(a))
}

private fun SessionDataPoint.latLng() = LatLng(latitude!!, longitude!!)
