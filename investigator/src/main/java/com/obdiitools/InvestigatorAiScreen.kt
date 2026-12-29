package com.obdiitools

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

@Composable
fun InvestigatorAiScreen(viewModel: InvestigatorAiViewModel) {
    val configured by viewModel.configured.collectAsState()
    val busy by viewModel.busy.collectAsState()
    val messages by viewModel.messages.collectAsState()
    val status by viewModel.status.collectAsState()
    var appId by remember { mutableStateOf("") }
    var projectId by remember { mutableStateOf("") }
    var apiKey by remember { mutableStateOf("") }
    var senderId by remember { mutableStateOf("") }
    var prompt by remember { mutableStateOf("") }

    Column(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text("AI vehicle investigator", style = MaterialTheme.typography.headlineSmall)
        Text(status, style = MaterialTheme.typography.bodySmall)
        if (!configured) {
            Text("Free-tier setup", fontWeight = FontWeight.SemiBold)
            Text(
                "Create a Firebase project at console.firebase.google.com. In AI Services → AI Logic, enable the Gemini Developer API (not Vertex AI). Register an Android app with package name com.obdiitools.investigator. Copy these four values from its Firebase configuration. Do not paste a Gemini API key here.",
                style = MaterialTheme.typography.bodyMedium
            )
            OutlinedTextField(appId, { appId = it }, label = { Text("Firebase App ID") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
            OutlinedTextField(projectId, { projectId = it }, label = { Text("Firebase Project ID") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
            OutlinedTextField(apiKey, { apiKey = it }, label = { Text("Firebase app API key") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
            OutlinedTextField(senderId, { senderId = it }, label = { Text("Messaging sender ID") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
            Button(
                onClick = { viewModel.configure(appId, projectId, apiKey, senderId) },
                modifier = Modifier.fillMaxWidth(),
                enabled = appId.isNotBlank() && projectId.isNotBlank() && apiKey.isNotBlank() && senderId.isNotBlank() && !busy
            ) { Text("Connect free-tier Gemini") }
            Text(
                "Debug and private builds use Firebase App Check's debug provider. Copy its token from Logcat into Firebase Console → App Check → Debug tokens. The private APK is built with :investigator:assemblePrivate (CI uploads it as a workflow artifact, not a public release asset), is optimized like release, and must not be publicly distributed. Public release builds use Play Integrity; for GitHub-installed APKs, configure App Check to allow unrecognized app versions and require Device integrity. Register the release signing certificate SHA-256. Free-tier quotas apply; this app does not enable billing. Google may use free-tier prompts and responses to improve its products, so do not send personal or identifying information.",
                style = MaterialTheme.typography.bodySmall
            )
        } else {
            Text("Connected to Gemini 3.8 Flash (3.5 Flash Lite fallback) · free-tier provider", style = MaterialTheme.typography.labelMedium)
            LazyColumn(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(messages) { message ->
                    val clipboardManager = LocalClipboardManager.current
                    var copied by remember(message) { mutableStateOf(false) }
                    LaunchedEffect(copied) {
                        if (copied) {
                            kotlinx.coroutines.delay(2000)
                            copied = false
                        }
                    }
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(12.dp)) {
                            Row(modifier = Modifier.fillMaxWidth()) {
                                Text(message.role, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.labelMedium)
                                Spacer(Modifier.weight(1f))
                                TextButton(onClick = {
                                    clipboardManager.setText(AnnotatedString(message.text))
                                    copied = true
                                }) {
                                    Text(if (copied) "Copied" else "Copy", style = MaterialTheme.typography.labelMedium)
                                }
                            }
                            SelectionContainer {
                                Text(message.text, style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                }
            }
            OutlinedTextField(
                value = prompt,
                onValueChange = { prompt = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("Ask the investigator") },
                enabled = !busy
            )
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                Button(onClick = {
                    viewModel.sendMessage(prompt)
                    prompt = ""
                }, enabled = prompt.isNotBlank() && !busy) {
                    Text(if (busy) "Investigating…" else "Send")
                }
            }
            Text(
                "Vehicle tools are read-only: live snapshot, Mode 01 PID reads, UDS service 22 DID reads, and Nissan Mode 21 identifier reads and timed captures. No ECU writes, resets, security access, actuator tests, or DTC clearing.",
                style = MaterialTheme.typography.bodySmall
            )
        }
    }
}
