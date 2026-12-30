package com.obdiitools

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.ai.FirebaseAI
import com.google.firebase.ai.type.FunctionDeclaration
import com.google.firebase.ai.type.FunctionResponsePart
import com.google.firebase.ai.type.GenerativeBackend
import com.google.firebase.ai.type.Schema
import com.google.firebase.ai.type.Tool
import com.google.firebase.ai.type.content
import com.google.firebase.appcheck.FirebaseAppCheck
import com.google.firebase.appcheck.debug.DebugAppCheckProviderFactory
import com.google.firebase.appcheck.playintegrity.PlayIntegrityAppCheckProviderFactory
import com.obdiitools.bluetooth.OBDRepository
import com.obdiitools.obd.ConnectionState
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

data class InvestigatorChatMessage(val role: String, val text: String)

@HiltViewModel
class InvestigatorAiViewModel @Inject constructor(
    private val repository: OBDRepository,
    @ApplicationContext private val context: Context,
) : ViewModel() {
    private val preferences = context.getSharedPreferences("investigator_ai", Context.MODE_PRIVATE)
    private val _configured = MutableStateFlow(false)
    val configured: StateFlow<Boolean> = _configured
    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy
    private val _messages = MutableStateFlow<List<InvestigatorChatMessage>>(emptyList())
    val messages: StateFlow<List<InvestigatorChatMessage>> = _messages
    private val _status = MutableStateFlow("Connect Firebase AI Logic to enable the free-tier Gemini assistant.")
    val status: StateFlow<String> = _status

    private var chat: com.google.firebase.ai.Chat? = null
    private var fallbackChat: com.google.firebase.ai.Chat? = null

    init {
        val appId = preferences.getString("app_id", "").orEmpty()
        val projectId = preferences.getString("project_id", "").orEmpty()
        val apiKey = preferences.getString("api_key", "").orEmpty()
        val senderId = preferences.getString("sender_id", "").orEmpty()
        if (appId.isNotBlank() && projectId.isNotBlank() && apiKey.isNotBlank() && senderId.isNotBlank()) {
            configure(appId, projectId, apiKey, senderId, persist = false)
        }
    }

    fun configure(appId: String, projectId: String, apiKey: String, senderId: String, persist: Boolean = true) {
        if (appId.isBlank() || projectId.isBlank() || apiKey.isBlank() || senderId.isBlank()) {
            _status.value = "All four Firebase configuration values are required."
            return
        }
        viewModelScope.launch {
            _status.value = "Connecting to Firebase AI Logic…"
            runCatching {
                val options = FirebaseOptions.Builder()
                    .setApplicationId(appId.trim())
                    .setProjectId(projectId.trim())
                    .setApiKey(apiKey.trim())
                    .setGcmSenderId(senderId.trim())
                    .build()
                val firebaseApp = runCatching { FirebaseApp.getInstance(APP_NAME) }.getOrElse {
                    FirebaseApp.initializeApp(context, options, APP_NAME)
                        ?: error("Firebase could not initialize. Check the configuration values.")
                }
                FirebaseAppCheck.getInstance(firebaseApp).installAppCheckProviderFactory(
                    if (BuildConfig.USE_DEBUG_APP_CHECK) DebugAppCheckProviderFactory.getInstance()
                    else PlayIntegrityAppCheckProviderFactory.getInstance()
                )
                chat = startChat(firebaseApp, MODEL_NAME)
                fallbackChat = startChat(firebaseApp, FALLBACK_MODEL_NAME)
                if (persist) {
                    preferences.edit()
                        .putString("app_id", appId.trim())
                        .putString("project_id", projectId.trim())
                        .putString("api_key", apiKey.trim())
                        .putString("sender_id", senderId.trim())
                        .apply()
                }
                _configured.value = true
                _status.value = if (BuildConfig.USE_DEBUG_APP_CHECK) {
                    "Connected. If Firebase App Check asks for a debug token, copy it from Logcat into Firebase Console → App Check → Debug tokens."
                } else {
                    "Connected. Play Integrity App Check is active."
                }
            }.onFailure {
                _configured.value = false
                _status.value = it.message ?: "Firebase setup failed. Check your project and App Check configuration."
            }
        }
    }

    private fun startChat(firebaseApp: FirebaseApp, modelName: String): com.google.firebase.ai.Chat =
        FirebaseAI.getInstance(firebaseApp, GenerativeBackend.googleAI())
            .generativeModel(
                modelName = modelName,
                tools = listOf(Tool.functionDeclarations(functionDeclarations())),
                systemInstruction = content("system") {
                    text(SYSTEM_INSTRUCTIONS)
                },
            )
            .startChat()

    private suspend fun runChat(activeChat: com.google.firebase.ai.Chat, prompt: String): String {
        var response = activeChat.sendMessage(prompt)
        var rounds = 0
        var toolCallsExecuted = 0
        val toolNamesUsed = mutableListOf<String>()
        while (response.functionCalls.isNotEmpty() && rounds < MAX_TOOL_ROUNDS) {
            val results = mutableListOf<FunctionResponsePart>()
            for (call in response.functionCalls) {
                results += FunctionResponsePart(call.name, executeTool(call.name, call.args).toJsonObject(), call.id)
                toolCallsExecuted++
                if (call.name !in toolNamesUsed) toolNamesUsed += call.name
            }
            response = activeChat.sendMessage(content("user") {
                results.forEach { part(it) }
            })
            rounds++
        }
        // Tool-round budget exhausted while the model still wants more calls:
        // ask once for a summary of what was already gathered instead of
        // dropping the investigation on the floor.
        if (response.functionCalls.isNotEmpty()) {
            response = runCatching {
                activeChat.sendMessage(
                    "Stop calling tools now. Summarize the tool results you already received, " +
                        "including any raw responses, and state what remains untested."
                )
            }.getOrDefault(response)
        }
        return response.text?.takeIf { it.isNotBlank() }
            ?: if (toolCallsExecuted > 0) {
                "The model ran $toolCallsExecuted tool call(s) (${toolNamesUsed.joinToString(", ")}) " +
                    "but did not return a summary. Ask it to summarize the results it just received, " +
                    "or narrow the request (for identifier sweeps, one probe_mode21_identifiers call " +
                    "covers up to 32 identifiers)."
            } else {
                "The model did not return a text response. Try a narrower diagnostic question."
            }
    }

    private fun isFallbackError(error: Exception): Boolean {
        val message = (error.message ?: "").lowercase()
        return listOf(
                "overloaded", "503", "unavailable", "high demand", "resource_exhausted", "429",
                "quota", "rate limit", "rate-limit", "exceeded your current quota", "too many requests",
            )
            .any { it in message }
    }

    fun sendMessage(prompt: String) {
        val cleaned = prompt.trim()
        if (cleaned.isEmpty() || _busy.value) return
        val activeChat = chat ?: run {
            _status.value = "Configure Firebase AI Logic first."
            return
        }
        _messages.value = _messages.value + InvestigatorChatMessage("You", cleaned)
        viewModelScope.launch {
            _busy.value = true
            _status.value = "Gemini is investigating…"
            try {
                val answer = try {
                    runChat(activeChat, cleaned)
                } catch (error: Exception) {
                    val fallback = fallbackChat
                    if (!isFallbackError(error) || fallback == null) throw error
                    _status.value = "Gemini 3.8 Flash unavailable (overloaded/quota) — retrying on 3.5 Flash Lite…"
                    val fallbackAnswer = runChat(fallback, cleaned)
                    _status.value = "Ready (answered by 3.5 Flash Lite fallback)"
                    fallbackAnswer
                }
                _messages.value = _messages.value + InvestigatorChatMessage("Investigator", answer)
                if (_status.value != "Ready (answered by 3.5 Flash Lite fallback)") {
                    _status.value = "Ready"
                }
            } catch (error: Exception) {
                val message = error.message ?: "Unknown error"
                _messages.value = _messages.value + InvestigatorChatMessage("Investigator", "Request failed: $message")
                _status.value = "Request failed. Free-tier quotas may be exhausted, or Firebase/App Check may need attention."
            } finally {
                _busy.value = false
            }
        }
    }

    private suspend fun executeTool(name: String, args: Map<String, JsonElement>): Map<String, Any> {
        fun argument(key: String): String = args[key]?.toString()?.trim('"')?.uppercase().orEmpty()
        if (repository.connectionState.value !is ConnectionState.Connected) {
            return mapOf("ok" to false, "error" to "No OBD adapter is connected. Ask the user to connect first.")
        }
        return when (name) {
            "get_vehicle_snapshot" -> mapOf(
                "ok" to true,
                "connection" to "Connected",
                "standard_obd_data" to repository.obdData.value.toString(),
                "live_pid_values" to repository.livePidValues.value.entries
                    .take(100).associate { it.key to it.value.toString() },
                "confirmed_pids" to repository.confirmedPids.value.sorted(),
                "supported_pids" to repository.supportedPids.value.sorted(),
                "trouble_codes" to repository.dtcList.value.map { it.toString() },
                "nissan_cvt_data" to repository.nissanCvt7Data.value.toString(),
                "nissan_cvt_status" to repository.nissanCvt7Status.value,
                "nissan_cvt_ecu" to (repository.nissanCvt7EcuAddress.value ?: "unknown"),
                "nissan_wheel_speeds" to (repository.nissanWheelSpeeds.value?.toString() ?: "not available"),
                "mazda_dashboard_data" to (repository.mazdaCx5DashboardData.value?.toString() ?: "not available"),
                "note" to "VIN and Bluetooth hardware address are deliberately excluded."
            )
            "read_mode01_pid" -> {
                val pid = argument("pid")
                if (!pid.matches(Regex("^[0-9A-F]{2}$"))) {
                    mapOf("ok" to false, "error" to "PID must be exactly two hexadecimal characters.")
                } else {
                    mapOf("ok" to true, "pid" to pid, "ecu" to "7DF",
                        "raw_response" to repository.queryRawMode01Pid("7DF", "01$pid"))
                }
            }
            "read_uds_did" -> {
                val address = argument("ecu_address")
                val did = argument("did")
                val addressValue = address.toIntOrNull(16)
                if (!address.matches(Regex("^[0-9A-F]{3}$")) ||
                    addressValue == null || addressValue !in 0x700..0x7FF ||
                    !did.matches(Regex("^[0-9A-F]{4}$"))) {
                    mapOf("ok" to false, "error" to "Use a 3-digit 11-bit ECU address from 700–7FF and a 4-digit DID.")
                } else {
                    mapOf("ok" to true, "ecu_address" to address, "did" to did,
                        "raw_response" to repository.queryRawUds(address, did),
                        "note" to "Read-only UDS data identifier request. No session changes, security access, writes, resets, actuator tests, or DTC clearing.")
                }
            }
            "read_mode21_identifier" -> {
                val address = argument("ecu_address")
                val identifier = argument("identifier")
                val addressValue = address.toIntOrNull(16)
                if (!address.matches(Regex("^[0-9A-F]{3}$")) ||
                    addressValue == null || addressValue !in 0x700..0x7FF ||
                    !identifier.matches(Regex("^[0-9A-F]{2}$"))) {
                    mapOf("ok" to false, "error" to "Use a 3-digit 11-bit ECU address from 700–7FF and a 2-digit Mode 21 identifier.")
                } else {
                    mapOf("ok" to true, "ecu_address" to address, "identifier" to identifier,
                        "raw_response" to repository.readNissanLocalIdentifier(address, identifier),
                        "note" to "Read-only Nissan Mode 21 local-identifier request (service 21; adapter routed to the ECU paired response ID and Nissan C0 session entered/closed internally). Response is uninterpreted raw data; do not assume byte meanings or scaling without validation.")
                }
            }
            "probe_mode21_identifiers" -> {
                val address = argument("ecu_address")
                val identifiers = argument("identifiers")
                    .split(",").map { it.trim() }.filter { it.isNotEmpty() }.distinct()
                val addressValue = address.toIntOrNull(16)
                if (!address.matches(Regex("^[0-9A-F]{3}$")) ||
                    addressValue == null || addressValue !in 0x700..0x7FF ||
                    identifiers.isEmpty() || identifiers.size > 32 ||
                    identifiers.any { !it.matches(Regex("^[0-9A-F]{2}$")) }) {
                    mapOf("ok" to false, "error" to "Use a 3-digit 11-bit ECU address from 700–7FF and 1–32 comma-separated 2-digit Mode 21 identifiers.")
                } else {
                    _status.value = "Probing ${identifiers.size} Mode 21 identifiers on ECU $address…"
                    // One repository call: adapter routing (ATCRA paired
                    // response) and the Nissan C0 session are set up once
                    // for the whole batch. First pair is the 10C0 reply.
                    val probePairs = repository.probeNissanLocalIdentifierList(address, identifiers)
                    val sessionRaw = probePairs.firstOrNull { it.first == "10C0" }?.second
                        ?: "NO DATA / no adapter response"
                    val rawByIdentifier = probePairs.filter { it.first != "10C0" }.toMap()
                    val results = identifiers.map { identifier ->
                        val raw = rawByIdentifier[identifier] ?: "NO DATA / no adapter response"
                        val compact = raw.uppercase().replace(Regex("[^0-9A-F]"), "")
                        val positiveIndex = compact.indexOf("61$identifier")
                        val negativeMatch = Regex("7F21([0-9A-F]{2})").find(compact)
                        val status = when {
                            positiveIndex >= 0 -> "positive"
                            negativeMatch != null -> "negative_nrc_${negativeMatch.groupValues[1]}"
                            else -> "no_data"
                        }
                        val payloadBytes = if (positiveIndex >= 0) {
                            (compact.length - positiveIndex - 4).coerceAtLeast(0) / 2
                        } else {
                            0
                        }
                        mapOf(
                            "identifier" to identifier,
                            "status" to status,
                            "payload_bytes" to payloadBytes,
                            "raw_response" to raw.ifBlank { "NO DATA / no adapter response" }.take(300),
                        )
                    }
                    val positives = results.filter { it["status"] == "positive" }
                    mapOf(
                        "ok" to true,
                        "ecu_address" to address,
                        "requested" to identifiers.size,
                        "positive_count" to positives.size,
                        "positive_identifiers" to positives.map { it["identifier"] },
                        "session_entry_10c0" to sessionRaw,
                        "results" to results,
                        "note" to "Read-only batch Mode 21 sweep in one tool call and one diagnostic session; session_entry_10c0 shows the raw session-entry reply (50C0 = entered) so routing/session failure is distinguishable from per-identifier no-data. Positive means a 61<identifier> response; payload_bytes counts bytes after the 61<identifier> header. Long positive payloads are candidate live-data blocks. Raw data is uninterpreted; do not assume byte meanings or scaling without validation.",
                    )
                }
            }
            "capture_mode21_identifiers" -> {
                val address = argument("ecu_address")
                val identifiers = argument("identifiers")
                    .split(",").map { it.trim() }.filter { it.isNotEmpty() }.distinct()
                val durationSeconds = argument("duration_seconds").toIntOrNull()?.coerceIn(5, 120) ?: 30
                val addressValue = address.toIntOrNull(16)
                if (!address.matches(Regex("^[0-9A-F]{3}$")) ||
                    addressValue == null || addressValue !in 0x700..0x7FF ||
                    identifiers.isEmpty() || identifiers.size > 8 ||
                    identifiers.any { !it.matches(Regex("^[0-9A-F]{2}$")) }) {
                    mapOf("ok" to false, "error" to "Use a 3-digit 11-bit ECU address from 700–7FF and 1–8 comma-separated 2-digit Mode 21 identifiers.")
                } else {
                    val referenceBefore = repository.obdData.value.toString()
                    _status.value = "Capturing Mode 21 identifiers on ECU $address for $durationSeconds s…"
                    val rows = repository.rollingScanNissanLocalIdentifiers(
                        address, identifiers, durationSeconds * 1000L
                    )
                    val maxRows = 200
                    val maxChars = 12000
                    var csv = rows.take(maxRows).joinToString("\n")
                    var truncated = rows.size > maxRows
                    if (csv.length > maxChars) {
                        csv = csv.take(maxChars)
                        truncated = true
                    }
                    mapOf(
                        "ok" to true,
                        "ecu_address" to address,
                        "identifiers" to identifiers,
                        "duration_seconds" to durationSeconds,
                        "sample_count" to rows.size,
                        "csv_header" to "elapsed_ms,identifier,raw_response",
                        "csv" to csv,
                        "truncated" to truncated,
                        "reference_snapshot_before" to referenceBefore,
                        "note" to "Read-only repeated Mode 21 sampling for signal discovery. Correlate changing bytes with known vehicle speed/conditions before claiming any decoder or scaling." +
                            if (truncated) " CSV truncated to first $maxRows rows / $maxChars chars." else ""
                    )
                }
            }
            else -> mapOf("ok" to false, "error" to "Tool not permitted.")
        }
    }


    private fun Map<String, Any>.toJsonObject(): JsonObject = buildJsonObject {
        forEach { (key, value) -> put(key, value.toJsonElement()) }
    }

    private fun Any?.toJsonElement(): JsonElement = when (this) {
        null -> JsonNull
        is String -> JsonPrimitive(this)
        is Number -> JsonPrimitive(this)
        is Boolean -> JsonPrimitive(this)
        is Map<*, *> -> buildJsonObject {
            this@toJsonElement.forEach { (key, value) ->
                if (key is String) put(key, value.toJsonElement())
            }
        }
        is Iterable<*> -> JsonArray(map { it.toJsonElement() })
        else -> JsonPrimitive(toString())
    }

    private fun functionDeclarations() = listOf(
        FunctionDeclaration(
            "get_vehicle_snapshot",
            "Read a privacy-filtered snapshot of currently available live vehicle data, supported PIDs, DTCs and existing Nissan/Mazda data.",
            emptyMap()
        ),
        FunctionDeclaration(
            "read_mode01_pid",
            "Read one standard OBD-II Mode 01 PID from the functional OBD address. pid is exactly two hexadecimal characters, such as 0C for RPM or 0D for vehicle speed.",
            mapOf("pid" to Schema.string("Two hexadecimal PID characters, without the 01 service prefix."))
        ),
        FunctionDeclaration(
            "read_uds_did",
            "Read one UDS data identifier using service 22 from a physical 11-bit ECU address. This is strictly read-only; do not request writes, session changes, security access or actuator tests.",
            mapOf(
                "ecu_address" to Schema.string("Three hexadecimal characters, for example 740 or 7E0."),
                "did" to Schema.string("Four hexadecimal characters identifying the data identifier.")
            )
        ),
        FunctionDeclaration(
            "read_mode21_identifier",
            "Read one Nissan Mode 21 local identifier (service 0x21) from a physical 11-bit ECU address, e.g. ABS 740 or VDC 73F when hunting wheel-speed signals on a Sentra. Strictly read-only; the raw response is uninterpreted evidence, not a decoded value.",
            mapOf(
                "ecu_address" to Schema.string("Three hexadecimal characters, for example 740 or 73F."),
                "identifier" to Schema.string("Two hexadecimal characters identifying the Mode 21 local identifier, without the 21 service prefix.")
            )
        ),
        FunctionDeclaration(
            "probe_mode21_identifiers",
            "Batch-probe up to 32 Nissan Mode 21 local identifiers on one ECU in a SINGLE tool call, returning per-identifier status (positive 61xx response, negative NRC, or no data), payload length in bytes, and raw response. ALWAYS use this instead of repeated read_mode21_identifier calls when checking more than two identifiers, e.g. sweeping ABS 740 identifiers 00-0F hunting wheel-speed live-data blocks. Strictly read-only; raw responses are uninterpreted evidence.",
            mapOf(
                "ecu_address" to Schema.string("Three hexadecimal characters, for example 740 or 73F."),
                "identifiers" to Schema.string("Comma-separated list of 1-32 two-hexadecimal-character Mode 21 identifiers, e.g. 00,01,02,03,04,05,06,07,08,09,0A,0B,0C,0D,0E,0F.")
            )
        ),
        FunctionDeclaration(
            "capture_mode21_identifiers",
            "Repeatedly sample up to 8 Nissan Mode 21 local identifiers on one ECU for a set duration, returning timestamped CSV rows (elapsed_ms,identifier,raw_response). Use for signal discovery: correlate changing bytes with known vehicle speed and conditions over time, e.g. ABS 740 / VDC 73F wheel speeds. Strictly read-only. Plan captures with the user first: a passenger operates the phone, steady speeds, never ask the driver to interact while driving.",
            mapOf(
                "ecu_address" to Schema.string("Three hexadecimal characters, for example 740 or 73F."),
                "identifiers" to Schema.string("Comma-separated list of 1-8 two-hexadecimal-character Mode 21 identifiers, e.g. 01,02,03."),
                "duration_seconds" to Schema.string("Capture duration in seconds as a number from 5 to 120; default 30 if omitted or invalid.")
            )
        )
    )

    companion object {
        private const val APP_NAME = "obd_investigator_ai"
        private const val MODEL_NAME = "gemini-3.8-flash"
        private const val FALLBACK_MODEL_NAME = "gemini-3.5-flash-lite"
        private const val MAX_TOOL_ROUNDS = 12
        private const val SYSTEM_INSTRUCTIONS = """
You are the diagnostic investigator inside OBD Investigator, connected to a real vehicle through an OBD-II adapter.
Investigate methodically using the supplied live data and read-only diagnostic tools. Ask for a live snapshot when needed.
You may read standard Mode 01 PIDs, UDS service 22 data identifiers, and Nissan Mode 21 local identifiers (single reads, batch probes, and timed captures) only. Never ask the app to send arbitrary raw commands.
Tool-call budget is limited: when checking more than two Mode 21 identifiers, make ONE probe_mode21_identifiers call with the full comma-separated list (up to 32) instead of repeated read_mode21_identifier calls. Prefer batching tool calls in parallel whenever they are independent.
Never perform or recommend executing writes, coding, adaptations, resets, security access, actuator tests, DTC clearing, or other state-changing ECU operations.
Treat raw ECU responses as evidence, not decoded facts. Clearly distinguish confirmed decoding from hypotheses.
For wheel-speed investigations, record exact ECU address, DID/identifier, raw response, vehicle conditions and repeated samples; do not guess scaling or byte order. Mode 21 captures on Nissan chassis ECUs (e.g. ABS 740, VDC 73F) are for signal discovery: plan each capture with the user first — a passenger operates the phone, use steady speeds and known conditions, and never ask the driver to interact with the phone while driving. Raw bytes from a capture are hypotheses until validated against known vehicle speed (e.g. Mode 01 PID 0D) across multiple speeds and conditions; never claim a decoder, byte meaning, or scaling from a single sample.
Avoid collecting or transmitting VIN, Bluetooth addresses, or other identifying information. Keep each investigation focused and explain the next useful read-only test.
"""
    }
}
