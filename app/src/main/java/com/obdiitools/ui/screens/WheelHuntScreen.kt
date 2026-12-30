package com.obdiitools.ui.screens

import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import com.obdiitools.obd.ConnectionState
import com.obdiitools.viewmodel.WheelHuntViewModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WheelHuntScreen(
    onNavigateBack: () -> Unit,
    viewModel: WheelHuntViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsState()
    val connectionState by viewModel.connectionState.collectAsState()
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current

    LaunchedEffect(state.shareIntent) {
        state.shareIntent?.let { intent ->
            context.startActivity(Intent.createChooser(intent, "Share diagnostics"))
            viewModel.consumeShareIntent()
        }
    }

    val running = state.phase == WheelHuntViewModel.Phase.PRESENCE_RUNNING ||
        state.phase == WheelHuntViewModel.Phase.ROLLING_RUNNING

    Scaffold(topBar = { TopAppBar(title = { Text("Wheel-speed hunt") }) }) { padding ->
        Column(
            modifier = Modifier.fillMaxSize().padding(padding)
                .verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                "Finds Nissan wheel-speed CAN frames (284/285, or 29A/29B) and settles the " +
                    "scale (0.005 vs 1/175 km/h per count) against GPS. Read-only listening only.",
                style = MaterialTheme.typography.bodyMedium,
            )
            Text(
                "Safety: passenger operates the phone. Driver must not interact while driving.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
            )
            Text(
                "Adapter: $connectionState" +
                    if (connectionState !is ConnectionState.Connected) " — connect first." else "",
                style = MaterialTheme.typography.bodySmall,
            )
            Text(state.status, style = MaterialTheme.typography.bodyMedium)
            if (running) {
                Text(
                    "Frames so far: ${state.liveFrames}" +
                        (state.liveGpsKph?.let { " · GPS ${"%.0f".format(it)} km/h" } ?: ""),
                    style = MaterialTheme.typography.bodySmall,
                )
            }

            Text("Step 1 — parked presence test (15s)", style = MaterialTheme.typography.titleMedium)
            Button(
                onClick = { viewModel.runPresenceTest() },
                enabled = !running,
                modifier = Modifier.fillMaxWidth(),
                contentPadding = PaddingValues(vertical = 14.dp),
            ) { Text("Run presence test") }

            state.presence?.let { presence ->
                presence.stats.forEach { s ->
                    Text(
                        "${s.id}: " + if (s.count == 0) "ABSENT" else
                            "PRESENT x${s.count} (${"%.1f".format(s.rateHz)} Hz, " +
                                "counter ${if (s.counterIncrementing) "incrementing" else "unconfirmed"}, " +
                                "wheel bytes zero at rest: ${s.wheelBytesZeroAtRest})",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                if (presence.totalFrames > 0) {
                    Text(
                        "Top IDs: " + presence.topIds.joinToString { "${it.first}x${it.second}" },
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }

            Text("Step 2 — rolling capture (45s)", style = MaterialTheme.typography.titleMedium)
            Text(
                "Steady speed about 40-60 km/h, straight road, passenger taps start.",
                style = MaterialTheme.typography.bodySmall,
            )
            Button(
                onClick = { viewModel.runRollingCapture() },
                enabled = !running,
                modifier = Modifier.fillMaxWidth(),
                contentPadding = PaddingValues(vertical = 14.dp),
            ) { Text("Start rolling capture") }

            if (running) {
                OutlinedButton(onClick = { viewModel.cancel() }, modifier = Modifier.fillMaxWidth()) {
                    Text("Cancel")
                }
            }

            if (state.verdict.isNotBlank()) {
                Text("Verdict", style = MaterialTheme.typography.titleMedium)
                SelectionContainer {
                    Text(state.verdict, style = MaterialTheme.typography.bodySmall)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedButton(onClick = { clipboard.setText(AnnotatedString(state.verdict)) }) {
                        Text("Copy verdict")
                    }
                    Button(
                        onClick = { viewModel.shareDiagnostics() },
                        enabled = !state.buildingBundle,
                    ) {
                        Text(if (state.buildingBundle) "Building bundle…" else "Share diagnostics")
                    }
                }
            } else {
                Button(
                    onClick = { viewModel.shareDiagnostics() },
                    enabled = !state.buildingBundle,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(if (state.buildingBundle) "Building bundle…" else "Share diagnostics bundle")
                }
            }

            OutlinedButton(onClick = onNavigateBack, modifier = Modifier.fillMaxWidth()) {
                Text("Back")
            }
        }
    }
}
