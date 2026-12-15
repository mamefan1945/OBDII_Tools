package com.obdiitools.ui.screens

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTransformGestures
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.FileDownload
import androidx.compose.material.icons.filled.FileUpload
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Map
import androidx.compose.material.icons.filled.Share
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.TextButton
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.Scaffold
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import com.obdiitools.data.FuelEconomyUnit
import com.obdiitools.data.SessionDataPoint
import com.obdiitools.data.SessionEntity
import com.obdiitools.data.SpeedUnit
import com.obdiitools.data.TemperatureUnit
import com.obdiitools.data.UserPreferences
import com.obdiitools.ui.theme.BackgroundDeep
import com.obdiitools.util.SessionExporter
import com.obdiitools.util.SessionShareOptions
import com.obdiitools.util.SessionBackupOptions
import com.obdiitools.util.getSessionTitle
import com.obdiitools.util.UnitConverter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.obdiitools.ui.theme.NeonCyan
import com.obdiitools.ui.theme.NeonGreen
import com.obdiitools.ui.theme.NeonOrange
import com.obdiitools.ui.theme.NeonRed
import com.obdiitools.ui.theme.NeonYellow
import com.obdiitools.ui.theme.SurfaceBorder
import com.obdiitools.ui.theme.SurfaceElevated
import com.obdiitools.ui.theme.TextPrimary
import com.obdiitools.ui.theme.TextSecondary
import com.obdiitools.viewmodel.SessionViewModel
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val dateFormat = SimpleDateFormat("MMM d, HH:mm", Locale.getDefault())

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SessionScreen(
    onBack: () -> Unit,
    onNavigateToMap: (Long) -> Unit = {},
    sessionId: Long? = null,
    viewModel: SessionViewModel = hiltViewModel(),
) {
    val sessions by viewModel.sessions.collectAsState()
    val dataPoints by viewModel.selectedDataPoints.collectAsState()
    val prefs by viewModel.userPreferences.collectAsState()
    var selectedSession by remember { mutableStateOf<SessionEntity?>(null) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var showBackupDialog by remember { mutableStateOf(false) }
    var showShareDialog by remember { mutableStateOf(false) }
    var shareIncludeVehicle by remember { mutableStateOf(true) }
    var shareIncludeStats by remember { mutableStateOf(true) }
    var shareIncludeObd by remember { mutableStateOf(true) }
    var shareIncludeCvt by remember { mutableStateOf(true) }
    var shareIncludeGps by remember { mutableStateOf(true) }
    var shareIncludeMazdaTcm by remember { mutableStateOf(true) }
    var shareIncludeDiagnostics by remember { mutableStateOf(true) }
    var shareIncludeMotion by remember { mutableStateOf(true) }
    var includeVehicle by remember { mutableStateOf(true) }
    var includeStats by remember { mutableStateOf(true) }
    var includeTelemetry by remember { mutableStateOf(true) }
    var includeGps by remember { mutableStateOf(true) }
    val backupOptions = remember { mutableStateOf(SessionBackupOptions()) }
    val saveBackupLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")
    ) { uri ->
        if (uri != null) scope.launch(Dispatchers.IO) {
            try {
                viewModel.writeBackup(context, uri, backupOptions.value)
                withContext(Dispatchers.Main) {
                    android.widget.Toast.makeText(context, "Backup saved", android.widget.Toast.LENGTH_LONG).show()
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    android.widget.Toast.makeText(context, "Backup failed: " + (e.message ?: "Unable to save file"), android.widget.Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch(Dispatchers.IO) {
            try {
                val (imported, skipped) = viewModel.importBackup(context, uri)
                withContext(Dispatchers.Main) {
                    android.widget.Toast.makeText(context, "Restored $imported session(s); skipped $skipped already-existing session(s)", android.widget.Toast.LENGTH_LONG).show()
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    android.widget.Toast.makeText(context, "Import failed: " + (e.message ?: "Invalid file"), android.widget.Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    LaunchedEffect(sessionId, sessions) {
        if (sessionId != null && selectedSession == null) {
            viewModel.loadSession(sessionId)
            viewModel.loadGpsTrail(sessionId)
            selectedSession = sessions.find { it.id == sessionId }
        }
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        containerColor = BackgroundDeep,
        topBar = {
            TopAppBar(
        windowInsets = WindowInsets(0, 0, 0, 0),
            title = {
                Column {
                    Text(
                        "SESSIONS",
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 10.sp,
                        color = NeonGreen,
                        letterSpacing = 3.sp,
                    )
                    Text(
                        if (selectedSession != null) "Session Detail" else "Drive History",
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 18.sp,
                        color = TextPrimary,
                    )
                }
            },
            navigationIcon = {
                IconButton(onClick = {
                    if (selectedSession != null) {
                        selectedSession = null
                    } else {
                        onBack()
                    }
                }) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, null, tint = TextSecondary)
                }
            },
            actions = {
                if (selectedSession == null) {
                    IconButton(onClick = { importLauncher.launch(arrayOf("application/zip", "text/csv", "application/octet-stream")) }) {
                        Icon(Icons.Default.FileUpload, contentDescription = "Import sessions", tint = NeonCyan)
                    }
                    IconButton(onClick = { showBackupDialog = true }) {
                        Icon(Icons.Default.FileDownload, contentDescription = "Export all sessions", tint = NeonGreen)
                    }
                }
                if (selectedSession != null) {
                    IconButton(onClick = { onNavigateToMap(selectedSession?.id ?: return@IconButton) }) {
                        Icon(Icons.Default.Map, contentDescription = "View trail on map", tint = NeonCyan)
                    }
                    IconButton(onClick = { showShareDialog = true }) {
                        Icon(Icons.Default.Share, contentDescription = null, tint = TextSecondary)
                    }
                }
            },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = BackgroundDeep),
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            HorizontalDivider(color = SurfaceBorder, modifier = Modifier.padding(horizontal = 20.dp))
        Spacer(Modifier.height(12.dp))

        if (selectedSession != null) {
            SessionDetailContent(selectedSession!!, dataPoints, prefs)
        } else {
            SessionListContent(
                sessions = sessions,
                prefs = prefs,
                onSelect = { session ->
                    selectedSession = session
                    viewModel.loadSession(session.id)
                    viewModel.loadGpsTrail(session.id)
                },
                onDelete = { viewModel.deleteSession(it.id) },
            )
        }
    }
    }

    if (showShareDialog) {
        AlertDialog(
            onDismissRequest = { showShareDialog = false },
            title = { Text("Share session") },
            text = {
                Column {
                    Text("Choose which fields to include in the CSV. Session start and end times are always included.")
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = shareIncludeVehicle, onCheckedChange = { shareIncludeVehicle = it })
                        Text("Vehicle details and VIN")
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = shareIncludeStats, onCheckedChange = { shareIncludeStats = it })
                        Text("Trip statistics")
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = shareIncludeObd, onCheckedChange = { shareIncludeObd = it })
                        Text("Standard OBD telemetry")
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = shareIncludeCvt, onCheckedChange = { shareIncludeCvt = it })
                        Text("CVT telemetry")
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = shareIncludeGps, onCheckedChange = { shareIncludeGps = it })
                        Text("GPS coordinates and accuracy")
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = shareIncludeMazdaTcm, onCheckedChange = { shareIncludeMazdaTcm = it })
                        Text("Mazda transmission gear and fluid temperature")
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = shareIncludeDiagnostics, onCheckedChange = { shareIncludeDiagnostics = it })
                        Text("Diagnostic events and scan details")
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = shareIncludeMotion, onCheckedChange = { shareIncludeMotion = it })
                        Text("Accelerometer and gyroscope data")
                    }
                    Text("GPS data can reveal travel history and precise locations.")
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    showShareDialog = false
                    val session = selectedSession ?: return@TextButton
                    val options = SessionShareOptions(
                        includeVehicleDetails = shareIncludeVehicle,
                        includeTripStatistics = shareIncludeStats,
                        includeObdTelemetry = shareIncludeObd,
                        includeCvtTelemetry = shareIncludeCvt,
                        includeGps = shareIncludeGps,
                        includeMazdaTcmTelemetry = shareIncludeMazdaTcm,
                        includeDiagnostics = shareIncludeDiagnostics,
                        includeMotionTelemetry = shareIncludeMotion,
                    )
                    scope.launch(Dispatchers.IO) {
                        try {
                            // Fetch from Room at share time. The detail screen's StateFlow is
                            // populated asynchronously and may still be empty immediately after selection.
                            val sessionPoints = viewModel.getSessionDataPoints(session.id)
                            if (sessionPoints.isEmpty()) {
                                withContext(Dispatchers.Main) {
                                    android.widget.Toast.makeText(
                                        context,
                                        "No recorded data points found. CSV was not created.",
                                        android.widget.Toast.LENGTH_LONG,
                                    ).show()
                                }
                                return@launch
                            }
                            val intent = SessionExporter.buildShareIntent(context, session, sessionPoints, options)
                            withContext(Dispatchers.Main) {
                                context.startActivity(android.content.Intent.createChooser(intent, "Share Session"))
                            }
                        } catch (cancelled: kotlinx.coroutines.CancellationException) {
                            throw cancelled
                        } catch (e: Exception) {
                            withContext(Dispatchers.Main) {
                                android.widget.Toast.makeText(
                                    context,
                                    "Share failed: " + (e.message ?: "Unable to export session"),
                                    android.widget.Toast.LENGTH_LONG,
                                ).show()
                            }
                        }
                    }
                }) { Text("Share") }
            },
            dismissButton = { TextButton(onClick = { showShareDialog = false }) { Text("Cancel") } },
        )
    }

    if (showBackupDialog) {
        AlertDialog(
            onDismissRequest = { showBackupDialog = false },
            title = { Text("Backup all sessions") },
            text = {
                Column {
                    Text("Choose what to include in the ZIP backup. Session dates are always included.")
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = includeVehicle, onCheckedChange = { includeVehicle = it })
                        Text("Vehicle details and VIN")
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = includeStats, onCheckedChange = { includeStats = it })
                        Text("Trip statistics")
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = includeTelemetry, onCheckedChange = { includeTelemetry = it })
                        Text("OBD telemetry (RPM, speed, etc.)")
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = includeGps, onCheckedChange = { includeGps = it })
                        Text("GPS coordinates and accuracy")
                    }
                    Text("GPS data can reveal travel history and precise locations.")
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    showBackupDialog = false
                    backupOptions.value = SessionBackupOptions(includeVehicle, includeStats, includeTelemetry, includeGps)
                    val stamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                    saveBackupLauncher.launch("obdiitools_sessions_$stamp.zip")
                }) { Text("Choose save location") }
            },
            dismissButton = { TextButton(onClick = { showBackupDialog = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun SessionListContent(
    sessions: List<SessionEntity>,
    prefs: UserPreferences,
    onSelect: (SessionEntity) -> Unit,
    onDelete: (SessionEntity) -> Unit,
) {
    if (sessions.isEmpty()) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(Icons.Default.History, null, tint = SurfaceBorder, modifier = Modifier.size(64.dp))
                Spacer(Modifier.height(16.dp))
                Text("No sessions recorded", color = TextSecondary, fontFamily = FontFamily.Monospace, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(8.dp))
                Text("Connect to start recording", color = TextSecondary, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
            }
        }
    } else {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(sessions, key = { it.id }) { session ->
                SessionRow(session, prefs, onSelect, onDelete)
            }
            item { Spacer(Modifier.height(80.dp)) }
        }
    }
}

@Composable
private fun SessionRow(
    session: SessionEntity,
    prefs: UserPreferences,
    onSelect: (SessionEntity) -> Unit,
    onDelete: (SessionEntity) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(SurfaceElevated.copy(alpha = 0.5f))
            .clickable { onSelect(session) }
            .padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                getSessionTitle(session.make, session.model, session.deviceName),
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 13.sp,
                color = TextPrimary,
            )
            Text(
                dateFormat.format(Date(session.startTimeMs)),
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                color = TextSecondary,
            )
            if (session.adapterManufacturer.isNotBlank() || session.adapterModel.isNotBlank() ||
            session.adapterAti.isNotBlank() || session.adapterDescription.isNotBlank() ||
            session.adapterManufacturerData.isNotBlank()) {
            Spacer(Modifier.height(8.dp))
            Text("ADAPTER FINGERPRINT", fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold,
                fontSize = 10.sp, color = NeonGreen, letterSpacing = 1.5.sp)
            val adapterIdentity = listOf(session.adapterManufacturer, session.adapterModel)
                .filter { it.isNotBlank() }.joinToString(" ").ifBlank { "Unidentified adapter" }
            Text("$adapterIdentity · ${session.adapterModelConfidence.uppercase()}",
                fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = TextPrimary)
            Text("Transport: ${session.transport} · Bluetooth ID: ${session.deviceAddress.ifBlank { "Unavailable" }}",
                fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = TextSecondary)
            if (session.adapterRssi != null) Text("RSSI: ${session.adapterRssi} dBm", fontSize = 10.sp, color = TextSecondary)
            if (session.adapterServiceUUIDs.isNotBlank()) Text("BLE services: ${session.adapterServiceUUIDs}",
                fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = TextSecondary)
            if (session.adapterIdentificationEvidence.isNotBlank()) {
                Text("Evidence: ${session.adapterIdentificationEvidence}", fontSize = 10.sp, color = TextSecondary)
            }
            if (session.adapterAti.isNotBlank()) Text("ATI: ${session.adapterAti}",
                fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = TextSecondary)
            if (session.adapterDescription.isNotBlank()) Text("AT@1: ${session.adapterDescription}",
                fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = TextSecondary)
            if (session.adapterManufacturerData.isNotBlank()) Text("Manufacturer data: ${session.adapterManufacturerData}",
                fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = TextSecondary)
        }
        session.vin?.takeIf { it.isNotBlank() }?.let { vin ->
                Text(
                    "VIN: $vin",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp,
                    color = TextSecondary,
                )
            }
            val duration = session.endTimeMs?.let { ((it - session.startTimeMs) / 60000).toInt() }
            if (duration != null) {
                Text(
                    buildString {
                        append("${duration}m")
                        session.maxRpm?.let { append(" · ${it} RPM max") }
                        session.distanceKm?.let {
                            if (prefs.speedUnit == SpeedUnit.KMH) append(" · ${"%.1f".format(it)} km")
                            else append(" · ${"%.1f".format(it * 0.621371f)} mi")
                        }
                    },
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp,
                    color = NeonCyan,
                )
            }
            val avgEconomy: String? = run {
                val dist = session.distanceKm?.takeIf { it > 0f } ?: return@run null
                val fuel = session.totalFuelLitres?.takeIf { it > 0f } ?: return@run null
                val l100km = fuel / dist * 100f
                when (prefs.fuelEconomyUnit) {
                    FuelEconomyUnit.L100KM -> "${"%.1f".format(l100km)} L/100km"
                    FuelEconomyUnit.MPG_US -> UnitConverter.l100kmToMpgUs(l100km)?.let { "${"%.1f".format(it)} mpg" }
                }
            }
            val sessionCost = session.totalFuelLitres?.let { UnitConverter.fuelCost(it, prefs) }
            if (avgEconomy != null || sessionCost != null) {
                Text(
                    buildString {
                        avgEconomy?.let { append(it) }
                        if (avgEconomy != null && sessionCost != null) append(" · ")
                        sessionCost?.let { append("$${"%.2f".format(it)}") }
                    },
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp,
                    color = NeonGreen,
                )
            }
        }
        IconButton(onClick = { onDelete(session) }) {
            Icon(Icons.Default.Delete, null, tint = NeonRed.copy(alpha = 0.6f), modifier = Modifier.size(18.dp))
        }
    }
}

private enum class GraphSeries(val label: String, val color: Color) {
    RPM("RPM", NeonCyan),
    SPEED("Speed", NeonOrange),
    COOLANT("Coolant", NeonRed),
    FUEL_ECONOMY("Economy", NeonGreen),
    BATTERY("Battery V", NeonYellow),
    CVT_SPEED("CVT Speed", NeonOrange),
    CVT_RPM("CVT Engine RPM", NeonCyan),
    CVT_SLIP("CVT Slip", NeonRed),
    CVT_TEMP("CVT Fluid Temp", NeonYellow),
    CVT_RATIO("CVT Ratio", NeonGreen),
    CVT_PRIMARY_PRESSURE("Primary Pressure", NeonCyan),
    CVT_SECONDARY_PRESSURE("Secondary Pressure", NeonOrange),
    CVT_TARGET_PRESSURE("Target Secondary", NeonGreen),
    MAZDA_GEAR("Mazda Gear", NeonCyan),
    MAZDA_TEMP("Mazda ATF Temp", NeonYellow),
    MAZDA_FRONT_LEFT("Mazda Front Left", NeonCyan),
    MAZDA_FRONT_RIGHT("Mazda Front Right", NeonOrange),
    MAZDA_REAR_LEFT("Mazda Rear Left", NeonGreen),
    MAZDA_REAR_RIGHT("Mazda Rear Right", NeonYellow),
}

@Composable
private fun SessionDetailContent(session: SessionEntity, points: List<SessionDataPoint>, prefs: UserPreferences) {
    var selected by remember { mutableStateOf(GraphSeries.RPM) }
    val textMeasurer = rememberTextMeasurer()
    var zoomScale by remember(selected, session.id) { mutableStateOf(1f) }
    var panFraction by remember(selected, session.id) { mutableStateOf(0f) }
    val graphWHolder = remember { floatArrayOf(1f) }

    val hasVoltageData = remember(points) { points.any { it.batteryVoltage != null } }

    val avgFuelEconomy: String? = remember(points, prefs.fuelEconomyUnit) {
        // Correct trip average: sum(MAF) / sum(speed) * constant, not average(MAF/speed).
        // Arithmetic mean of instantaneous L/100km over-weights low-speed high-consumption
        // moments (acceleration) because each sample represents unequal distance traveled.
        var totalMaf = 0.0
        var totalSpeed = 0.0
        points.forEach { pt ->
            val maf = pt.mafGramsPerSec ?: return@forEach
            val spd = pt.speedKph ?: return@forEach
            if (spd >= 5 && maf >= 0f) {
                totalMaf += maf
                totalSpeed += spd
            }
        }
        if (totalSpeed == 0.0 || totalMaf == 0.0) null
        else {
            val avgL100km = (totalMaf * 33.23 / totalSpeed).toFloat()
            when (prefs.fuelEconomyUnit) {
                FuelEconomyUnit.L100KM -> "${"%.1f".format(avgL100km)} L/100km"
                FuelEconomyUnit.MPG_US -> "${"%.1f".format(UnitConverter.l100kmToMpgUs(avgL100km)!!)} mpg"
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 20.dp),
    ) {
        // Summary row
        LazyRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            session.maxRpm?.let { item { StatChip("Max RPM", "$it", NeonCyan) } }
            session.maxSpeedKph?.let {
                val speedStr = "${UnitConverter.formatSpeed(it, prefs.speedUnit)} ${prefs.speedUnit.symbol}"
                item { StatChip("Max Speed", speedStr, NeonOrange) }
            }
            session.distanceKm?.let {
                val distStr = if (prefs.speedUnit == SpeedUnit.KMH) "${"%.1f".format(it)} km"
                              else "${"%.1f".format(it * 0.621371f)} mi"
                item { StatChip("Distance", distStr, NeonGreen) }
            }
            avgFuelEconomy?.let { item { StatChip("Avg Economy", it, NeonGreen) } }
            session.totalFuelLitres?.let { fuel ->
                UnitConverter.fuelCost(fuel, prefs)?.let { cost ->
                    item { StatChip("Est. Cost", "$${"%.2f".format(cost)}", NeonGreen) }
                }
            }
        }

        session.vin?.takeIf { it.isNotBlank() }?.let { vin ->
            Text(
                "VIN: $vin",
                fontFamily = FontFamily.Monospace,
                fontSize = 12.sp,
                color = NeonCyan,
            )
            Spacer(Modifier.height(8.dp))
        }

        Spacer(Modifier.height(12.dp))

        // Show CVT-specific series only when that sensor was recorded in this session.
        val availableSeries = GraphSeries.entries.filter { series ->
            when (series) {
                GraphSeries.CVT_SPEED -> points.any { it.cvtSpeedKph != null }
                GraphSeries.CVT_RPM -> points.any { it.cvtEngineRpm != null }
                GraphSeries.CVT_SLIP -> points.any { it.cvtSlipRpm != null }
                GraphSeries.CVT_TEMP -> points.any { it.cvtTempC != null }
                GraphSeries.CVT_RATIO -> points.any { it.cvtRatio != null }
                GraphSeries.CVT_PRIMARY_PRESSURE -> points.any { it.cvtPrimaryPressureMpa != null }
                GraphSeries.CVT_SECONDARY_PRESSURE -> points.any { it.cvtSecondaryPressureMpa != null }
                GraphSeries.CVT_TARGET_PRESSURE -> points.any { it.cvtTargetSecondaryPressureMpa != null }
                GraphSeries.MAZDA_GEAR -> points.any { it.mazdaSelectedGear != null }
                GraphSeries.MAZDA_TEMP -> points.any { it.mazdaTransmissionTempC != null }
                GraphSeries.MAZDA_FRONT_LEFT -> points.any { it.mazdaFrontLeftWheelSpeedKph != null }
                GraphSeries.MAZDA_FRONT_RIGHT -> points.any { it.mazdaFrontRightWheelSpeedKph != null }
                GraphSeries.MAZDA_REAR_LEFT -> points.any { it.mazdaRearLeftWheelSpeedKph != null }
                GraphSeries.MAZDA_REAR_RIGHT -> points.any { it.mazdaRearRightWheelSpeedKph != null }
                else -> true
            }
        }
        if (selected !in availableSeries) selected = availableSeries.firstOrNull() ?: GraphSeries.RPM

        // Series selector
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(availableSeries) { series ->
                FilterChip(
                    selected = selected == series,
                    onClick = { selected = series },
                    label = { Text(series.label, fontFamily = FontFamily.Monospace, fontSize = 11.sp) },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = series.color.copy(alpha = 0.15f),
                        selectedLabelColor = series.color,
                    ),
                )
            }
        }

        Spacer(Modifier.height(8.dp))

        // Graph
        if (points.isEmpty()) {
            Box(
                Modifier.fillMaxWidth().height(220.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text("No data points", color = TextSecondary, fontFamily = FontFamily.Monospace)
            }
        } else {
            val timedValues = remember(points, selected, prefs.speedUnit, prefs.temperatureUnit, prefs.fuelEconomyUnit) {
                points.mapNotNull { point ->
                    val v: Float = when (selected) {
                        GraphSeries.RPM          -> point.rpm?.toFloat() ?: return@mapNotNull null
                        GraphSeries.SPEED        -> point.speedKph?.let { UnitConverter.speed(it, prefs.speedUnit) } ?: return@mapNotNull null
                        GraphSeries.COOLANT      -> {
                            val c = point.coolantTempC ?: return@mapNotNull null
                            // -40°C is the OBD raw=0 sentinel; above 130°C is physically implausible.
                            if (c == -40 || c > 130) return@mapNotNull null
                            UnitConverter.temperature(c, prefs.temperatureUnit)
                        }
                        GraphSeries.FUEL_ECONOMY -> {
                            val maf = point.mafGramsPerSec ?: return@mapNotNull null
                            val spd = point.speedKph ?: return@mapNotNull null
                            val l100km = UnitConverter.fuelEconomyL100km(maf, spd) ?: return@mapNotNull null
                            when (prefs.fuelEconomyUnit) {
                                FuelEconomyUnit.L100KM -> l100km
                                FuelEconomyUnit.MPG_US -> UnitConverter.l100kmToMpgUs(l100km) ?: return@mapNotNull null
                            }
                        }
                        GraphSeries.BATTERY      -> point.batteryVoltage ?: return@mapNotNull null
                        GraphSeries.CVT_SPEED -> point.cvtSpeedKph?.let { UnitConverter.speed(it, prefs.speedUnit) } ?: return@mapNotNull null
                        GraphSeries.CVT_RPM -> point.cvtEngineRpm?.toFloat() ?: return@mapNotNull null
                        GraphSeries.CVT_SLIP -> point.cvtSlipRpm?.toFloat() ?: return@mapNotNull null
                        GraphSeries.CVT_TEMP -> point.cvtTempC?.let { UnitConverter.temperature(it, prefs.temperatureUnit) } ?: return@mapNotNull null
                        GraphSeries.CVT_RATIO -> point.cvtRatio ?: return@mapNotNull null
                        GraphSeries.CVT_PRIMARY_PRESSURE -> point.cvtPrimaryPressureMpa ?: return@mapNotNull null
                        GraphSeries.CVT_SECONDARY_PRESSURE -> point.cvtSecondaryPressureMpa ?: return@mapNotNull null
                        GraphSeries.CVT_TARGET_PRESSURE -> point.cvtTargetSecondaryPressureMpa ?: return@mapNotNull null
                        GraphSeries.MAZDA_GEAR -> point.mazdaSelectedGear?.toFloatOrNull() ?: return@mapNotNull null
                        GraphSeries.MAZDA_TEMP -> {
                            val celsius = point.mazdaTransmissionTempC?.toFloat() ?: return@mapNotNull null
                            when (prefs.temperatureUnit) {
                                TemperatureUnit.CELSIUS -> celsius
                                TemperatureUnit.FAHRENHEIT -> celsius * 9f / 5f + 32f
                            }
                        }
                        GraphSeries.MAZDA_FRONT_LEFT -> point.mazdaFrontLeftWheelSpeedKph?.let { UnitConverter.speed(it, prefs.speedUnit) } ?: return@mapNotNull null
                        GraphSeries.MAZDA_FRONT_RIGHT -> point.mazdaFrontRightWheelSpeedKph?.let { UnitConverter.speed(it, prefs.speedUnit) } ?: return@mapNotNull null
                        GraphSeries.MAZDA_REAR_LEFT -> point.mazdaRearLeftWheelSpeedKph?.let { UnitConverter.speed(it, prefs.speedUnit) } ?: return@mapNotNull null
                        GraphSeries.MAZDA_REAR_RIGHT -> point.mazdaRearRightWheelSpeedKph?.let { UnitConverter.speed(it, prefs.speedUnit) } ?: return@mapNotNull null
                    }
                    point.timestampMs to v
                }
            }

            val unitSuffix = when (selected) {
                GraphSeries.RPM          -> " rpm"
                GraphSeries.SPEED        -> " ${prefs.speedUnit.symbol}"
                GraphSeries.COOLANT      -> " ${prefs.temperatureUnit.symbol}"
                GraphSeries.FUEL_ECONOMY -> " ${prefs.fuelEconomyUnit.symbol}"
                GraphSeries.BATTERY      -> " V"
                GraphSeries.CVT_SPEED -> " " + prefs.speedUnit.symbol
                GraphSeries.CVT_RPM -> " rpm"
                GraphSeries.CVT_SLIP -> " rpm"
                GraphSeries.CVT_TEMP -> " " + prefs.temperatureUnit.symbol
                GraphSeries.CVT_RATIO -> " ratio"
                GraphSeries.CVT_PRIMARY_PRESSURE, GraphSeries.CVT_SECONDARY_PRESSURE, GraphSeries.CVT_TARGET_PRESSURE -> " MPa"
                GraphSeries.MAZDA_GEAR -> " gear"
                GraphSeries.MAZDA_TEMP -> " ${prefs.temperatureUnit.symbol}"
                GraphSeries.MAZDA_FRONT_LEFT, GraphSeries.MAZDA_FRONT_RIGHT,
                GraphSeries.MAZDA_REAR_LEFT, GraphSeries.MAZDA_REAR_RIGHT -> " ${prefs.speedUnit.symbol}"
            }

            if (timedValues.size < 2) {
                Box(
                    Modifier.fillMaxWidth().height(220.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("Not enough data to graph", color = TextSecondary, fontFamily = FontFamily.Monospace)
                }
            } else {
                val values = timedValues.map { it.second }
                val min = values.min()
                val max = values.max()
                val range = (max - min).coerceAtLeast(1f)
                val color = selected.color

                val startMs = timedValues.first().first
                val spanMs = (timedValues.last().first - startMs).coerceAtLeast(1L)
                val visibleSpanMs = (spanMs / zoomScale).toLong().coerceAtLeast(1L)
                val clampedPanFraction = panFraction.coerceIn(0f, (1f - 1f / zoomScale).coerceAtLeast(0f))
                val visibleStart = startMs + (clampedPanFraction * spanMs).toLong()

                val tickIntervalMs: Long = when {
                    visibleSpanMs <= 60_000L    ->  10_000L
                    visibleSpanMs <= 180_000L   ->  30_000L
                    visibleSpanMs <= 600_000L   ->  60_000L
                    visibleSpanMs <= 1_800_000L -> 120_000L
                    visibleSpanMs <= 3_600_000L -> 300_000L
                    else                         -> 600_000L
                }

                Canvas(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(220.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(SurfaceElevated.copy(alpha = 0.5f))
                        .pointerInput(selected, session.id) {
                            detectTransformGestures { _, pan, zoom, _ ->
                                val newZoom = (zoomScale * zoom).coerceIn(1f, 20f)
                                val newMaxPan = (1f - 1f / newZoom).coerceAtLeast(0f)
                                panFraction = (panFraction - pan.x / graphWHolder[0] / newZoom).coerceIn(0f, newMaxPan)
                                zoomScale = newZoom
                            }
                        }
                        .padding(16.dp),
                ) {
                    val w = size.width
                    val h = size.height
                    val labelH = 18.dp.toPx()
                    val graphH = h - labelH

                    val labelStyle = TextStyle(
                        fontSize = 9.sp,
                        fontFamily = FontFamily.Monospace,
                        color = TextSecondary,
                    )

                    // Y-axis: 5 evenly spaced labels (4 intervals)
                    val ySteps = 4
                    val yAxisLabels = (0..ySteps).map { i ->
                        "%.1f".format(min + range * i.toFloat() / ySteps)
                    }
                    val maxYLabelW = yAxisLabels
                        .maxOf { textMeasurer.measure(it, labelStyle).size.width.toFloat() }
                    val graphLeft = maxYLabelW + 6.dp.toPx()
                    val graphW = w - graphLeft

                    yAxisLabels.forEachIndexed { i, label ->
                        val frac = i.toFloat() / ySteps
                        val y = graphH * (1f - frac)
                        drawLine(
                            color = TextSecondary.copy(alpha = 0.15f),
                            start = Offset(graphLeft, y),
                            end = Offset(w, y),
                            strokeWidth = 0.5.dp.toPx(),
                        )
                        val measured = textMeasurer.measure(label, labelStyle)
                        val labelTop = (y - measured.size.height / 2f)
                            .coerceIn(0f, graphH - measured.size.height.toFloat())
                        drawText(
                            textMeasurer = textMeasurer,
                            text = label,
                            topLeft = Offset(graphLeft - measured.size.width - 4.dp.toPx(), labelTop),
                            style = labelStyle,
                        )
                    }

                    graphWHolder[0] = graphW

                    // Data path
                    val path = Path()
                    var firstPoint = true
                    timedValues.forEach { (ts, v) ->
                        val x = graphLeft + ((ts - visibleStart).toFloat() / visibleSpanMs) * graphW
                        val y = graphH - ((v - min) / range) * graphH
                        if (firstPoint) { path.moveTo(x, y); firstPoint = false } else path.lineTo(x, y)
                    }
                    drawPath(path, color = color, style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round))

                    // X-axis tick lines and labels
                    var lastLabelRightX = graphLeft - 1f
                    val firstTickN = (visibleStart - startMs) / tickIntervalMs + 1
                    var tickMs = startMs + firstTickN * tickIntervalMs
                    val visibleEnd = visibleStart + visibleSpanMs
                    while (tickMs < visibleEnd) {
                        val x = graphLeft + ((tickMs - visibleStart).toFloat() / visibleSpanMs) * graphW
                        drawLine(
                            color = TextSecondary.copy(alpha = 0.3f),
                            start = Offset(x, 0f),
                            end = Offset(x, graphH),
                            strokeWidth = 0.5.dp.toPx(),
                        )
                        val label = formatElapsed(tickMs - startMs)
                        val measured = textMeasurer.measure(label, labelStyle)
                        val textW = measured.size.width.toFloat()
                        val labelLeft = (x - textW / 2f).coerceIn(graphLeft, w - textW)
                        if (labelLeft >= lastLabelRightX + 4.dp.toPx()) {
                            drawText(
                                textMeasurer = textMeasurer,
                                text = label,
                                topLeft = Offset(labelLeft, graphH + 2.dp.toPx()),
                                style = labelStyle,
                            )
                            lastLabelRightX = labelLeft + textW
                        }
                        tickMs += tickIntervalMs
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Min: ${"%.1f".format(min)}$unitSuffix", fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = TextSecondary)
                    if (zoomScale > 1.05f)
                        Text("${"%.1f".format(zoomScale)}×", fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = color.copy(alpha = 0.7f))
                    Text("Max: ${"%.1f".format(max)}$unitSuffix", fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = selected.color)
                }
            }
        }

        if (hasVoltageData) {
            Spacer(Modifier.height(12.dp))
            BatteryAnalysisCard(points = points)
        }

        Spacer(Modifier.height(80.dp))
    }
}

@Composable
private fun BatteryAnalysisCard(points: List<SessionDataPoint>) {
    val allVolts = points.mapNotNull { it.batteryVoltage }
    if (allVolts.isEmpty()) return

    val minV = allVolts.min()
    val maxV = allVolts.max()
    val avgV = allVolts.average().toFloat()

    // speed > 0 = moving = engine on; rpm > 0 catches idle stops when the adapter responds.
    // Post-engine-off voltage drops are normal and must not drive alternator warnings.
    val runningVolts = points
        .filter { (it.speedKph ?: 0) > 0 || (it.rpm ?: 0) > 0 }
        .mapNotNull { it.batteryVoltage }

    val (statusText, statusColor) = when {
        maxV > 15.0f                                              -> "Overcharging" to NeonRed
        runningVolts.size >= 5 && runningVolts.min() < 11.5f     -> "Weak Battery?" to NeonRed
        runningVolts.size >= 5 && runningVolts.max() < 13.4f     -> "Check Alternator" to NeonOrange
        else                                                      -> "Healthy" to NeonGreen
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(statusColor.copy(alpha = 0.08f))
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("BATTERY HEALTH", fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 10.sp, color = TextSecondary, letterSpacing = 2.sp)
            Text(statusText, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 11.sp, color = statusColor)
        }
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceAround) {
            VoltStat("Min", minV)
            VoltStat("Avg", avgV)
            VoltStat("Max", maxV)
        }
    }
}

@Composable
private fun VoltStat(label: String, volts: Float) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text("${"%.1f".format(volts)}V", fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 14.sp, color = NeonYellow)
        Text(label, fontFamily = FontFamily.Monospace, fontSize = 9.sp, color = TextSecondary)
    }
}

private fun formatElapsed(ms: Long): String {
    val totalSec = ms / 1000
    val min = totalSec / 60
    val sec = totalSec % 60
    return "%d:%02d".format(min, sec)
}

@Composable
private fun StatChip(label: String, value: String, color: Color) {
    Column(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(color.copy(alpha = 0.1f))
            .padding(horizontal = 12.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(value, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 13.sp, color = color)
        Text(label, fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = TextSecondary)
    }
}
