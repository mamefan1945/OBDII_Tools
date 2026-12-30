package com.obdiitools

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.obdiitools.ui.screens.BluetoothScreen
import com.obdiitools.ui.screens.CanMonitorScreen
import com.obdiitools.ui.screens.DeepScanScreen
import com.obdiitools.ui.screens.LiveDataScreen
import com.obdiitools.ui.screens.UdsScreen
import com.obdiitools.ui.screens.WheelHuntScreen
import com.obdiitools.viewmodel.DiagnosticsViewModel
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.compose.runtime.collectAsState
import com.obdiitools.ui.theme.OBDIITheme
import com.obdiitools.viewmodel.MainViewModel
import dagger.hilt.android.AndroidEntryPoint

@AndroidEntryPoint
class InvestigatorActivity : ComponentActivity() {
    private val mainViewModel: MainViewModel by viewModels()
    private val aiViewModel: InvestigatorAiViewModel by viewModels()
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Match MainActivity: draw edge-to-edge, then inset content below.
        enableEdgeToEdge()
        setContent {
            OBDIITheme {
                // Root safe-drawing padding: reused app screens zero their
                // Scaffold insets because the main app's Scaffold pads them,
                // and the AI/home screens have no inset handling of their
                // own. Padding here (which consumes the insets, so nested
                // Scaffolds/TopAppBars don't double-pad) keeps every screen
                // clear of the status bar, nav bar, and keyboard.
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(MaterialTheme.colorScheme.background)
                        .safeDrawingPadding(),
                ) {
                    InvestigatorApp(mainViewModel, aiViewModel)
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun InvestigatorApp(mainViewModel: MainViewModel, aiViewModel: InvestigatorAiViewModel) {
    var destination by remember { mutableStateOf("home") }
    BackHandler(enabled = destination != "home") { destination = "home" }
    when (destination) {
        "bluetooth" -> BluetoothScreen(mainViewModel)
        "uds" -> UdsScreen(onNavigateBack = { destination = "home" })
        "deep_scan" -> DeepScanScreen(
            onNavigateBack = { destination = "home" },
            onNavigateToVehicleDiscovery = { destination = "deep_scan" },
        )
        "can" -> CanMonitorScreen(onNavigateBack = { destination = "home" })
        "wheel_hunt" -> WheelHuntScreen(onNavigateBack = { destination = "home" })
        "live" -> LiveDataScreen(onNavigateBack = { destination = "home" })
        "ai" -> InvestigatorAiScreen(aiViewModel)
        else -> Scaffold(topBar = { TopAppBar(title = { Text("OBD Investigator") }) }) { padding ->
            Column(
                modifier = Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text("Vehicle investigation workspace", style = MaterialTheme.typography.titleLarge)
                Text(
                    "Connect to the adapter, inspect ECU responses, run discovery scans, and monitor live data. This separate app reuses the established OBD communication code without changing OBDII Tools.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                InvestigatorAction("Connect Bluetooth adapter", "bluetooth") { destination = it }
                InvestigatorAction("UDS / ECU reader", "uds") { destination = it }
                InvestigatorAction("Deep ECU scan", "deep_scan") { destination = it }
                InvestigatorAction("CAN bus monitor", "can") { destination = it }
                InvestigatorAction("Live data", "live") { destination = it }
                InvestigatorAction("AI vehicle investigator", "ai") { destination = it }
                InvestigatorAction("Wheel-speed hunt wizard", "wheel_hunt") { destination = it }
                ShareDiagnosticsButton()
                Text(
                    "AI investigation uses Google Gemini through Firebase AI Logic free tier. It can request approved read-only OBD and UDS data directly from the connected adapter.",
                    style = MaterialTheme.typography.bodySmall,
                )
                BuildVersionFooter()
            }
        }
    }
}

@Composable
private fun InvestigatorAction(label: String, route: String, onSelect: (String) -> Unit) {
    Button(onClick = { onSelect(route) }, modifier = Modifier.fillMaxWidth(), contentPadding = PaddingValues(horizontal = 18.dp, vertical = 16.dp)) {
        Text(label)
    }
}

@Composable
private fun ShareDiagnosticsButton(
    viewModel: DiagnosticsViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsState()
    val context = LocalContext.current
    LaunchedEffect(state.shareIntent) {
        state.shareIntent?.let { intent ->
            context.startActivity(Intent.createChooser(intent, "Share diagnostics"))
            viewModel.consumeShareIntent()
        }
    }
    Button(
        onClick = { viewModel.shareDiagnostics() },
        enabled = !state.building,
        modifier = Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = 18.dp, vertical = 16.dp),
    ) {
        Text(if (state.building) "Building diagnostics bundle…" else "Share diagnostics bundle")
    }
    state.error?.let { Text("Bundle failed: $it", style = MaterialTheme.typography.bodySmall) }
}


@Composable
private fun BuildVersionFooter() {
    val context = LocalContext.current
    // versionName is 0.1.0-<CI run>; versionCode is 1_000_000 + run.
    // Plain versionCode (not longVersionCode, API 28+) for minSdk 26.
    val label = remember {
        runCatching {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            val versionName = info.versionName ?: "unknown"
            val build = versionName.substringAfterLast('-').toIntOrNull()
                ?: (info.versionCode - 1_000_000).takeIf { it > 0 }
            if (build != null) "Build $build \u00b7 v$versionName" else "v$versionName"
        }.getOrDefault("Build unknown")
    }
    Text(
        label,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
