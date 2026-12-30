package com.obdiitools.data

import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.content.FileProvider
import com.obdiitools.bluetooth.OBDRepository
import com.obdiitools.util.SessionExporter
import com.obdiitools.util.SessionShareOptions
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.first
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.inject.Inject
import javax.inject.Singleton

/**
 * One-tap diagnostics bundle: summary.txt + latest session CSV + latest CAN
 * capture + last Deep Scan report + wheel-hunt results, zipped and shared.
 * Missing pieces are noted in summary.txt; the bundle never fails whole
 * because one piece is absent.
 */
@Singleton
class DiagnosticsBundleService @Inject constructor(
    @ApplicationContext private val context: Context,
    private val repository: OBDRepository,
    private val sessionRepository: SessionRepository,
) {

    /** Builds the zip and returns a share intent for it. Call off main thread. */
    suspend fun buildShareIntent(): Intent {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val notes = mutableListOf<String>()
        val entries = linkedMapOf<String, ByteArray>()

        // Latest session export CSV.
        val session = runCatching { sessionRepository.allSessions.first().maxByOrNull { it.startTimeMs } }
            .onFailure { notes += "session lookup failed: ${it.message}" }.getOrNull()
        if (session != null) {
            runCatching {
                val points = sessionRepository.getDataPoints(session.id)
                entries["session_${session.id}.csv"] =
                    SessionExporter.buildCsv(session, points, SessionShareOptions()).toByteArray()
                notes += "session: id=${session.id} points=${points.size} " +
                    "start=${formatTs(session.startTimeMs)} end=${session.endTimeMs?.let { formatTs(it) } ?: "open"}"
            }.onFailure { notes += "session export failed: ${it.message}" }
        } else {
            notes += "session: none recorded"
        }

        // Latest CAN capture written by the CAN monitor.
        val canCapture = context.filesDir.listFiles { f -> f.name.startsWith("can_capture_") && f.name.endsWith(".csv") }
            ?.maxByOrNull { it.lastModified() }
        if (canCapture != null) {
            runCatching { entries[canCapture.name] = canCapture.readBytes() }
                .onFailure { notes += "CAN capture read failed: ${it.message}" }
            notes += "CAN capture: ${canCapture.name} (${canCapture.length()} bytes, ${formatTs(canCapture.lastModified())})"
        } else {
            notes += "CAN capture: none saved yet (open CAN bus monitor and run it)"
        }

        // Last Deep Scan report, persisted by DeepScanScreen.
        val deepScan = File(context.filesDir, DEEP_SCAN_REPORT_FILE)
        if (deepScan.exists() && deepScan.length() > 0) {
            runCatching { entries["deep_scan_report.txt"] = deepScan.readBytes() }
                .onFailure { notes += "deep scan report read failed: ${it.message}" }
            notes += "deep scan report: ${formatTs(deepScan.lastModified())}"
        } else {
            notes += "deep scan report: none yet (run Deep ECU scan)"
        }

        // Wheel-speed hunt results + capture, persisted by the wizard.
        val huntDir = File(context.filesDir, WHEEL_HUNT_DIR)
        val huntFiles = huntDir.listFiles()?.filter { it.isFile }?.sortedBy { it.name }.orEmpty()
        if (huntFiles.isNotEmpty()) {
            huntFiles.forEach { f ->
                runCatching { entries["wheel_hunt/${f.name}"] = f.readBytes() }
                    .onFailure { notes += "wheel hunt file ${f.name} read failed: ${it.message}" }
            }
            notes += "wheel hunt files: ${huntFiles.joinToString { it.name }}"
        } else {
            notes += "wheel hunt: not run yet"
        }

        entries["summary.txt"] = buildSummary(session, notes).toByteArray()

        val dir = File(context.cacheDir, "exports").also { it.mkdirs() }
        val zipFile = File(dir, "obd_diagnostics_$stamp.zip")
        ZipOutputStream(zipFile.outputStream().buffered()).use { zip ->
            // summary first so it is the first thing a reader sees.
            val ordered = listOf("summary.txt") + entries.keys.filter { it != "summary.txt" }
            ordered.forEach { name ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(entries.getValue(name))
                zip.closeEntry()
            }
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", zipFile)
        return Intent(Intent.ACTION_SEND).apply {
            type = "application/zip"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "OBD diagnostics bundle $stamp")
            putExtra(
                Intent.EXTRA_TEXT,
                "Diagnostics bundle: summary, latest session, CAN capture, deep scan, wheel hunt (where available).",
            )
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    private fun buildSummary(session: SessionEntity?, notes: List<String>): String {
        val pkg = runCatching {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            "${context.packageName} version=${info.versionName} code=${info.versionCode}"
        }.getOrElse { context.packageName }
        val vin = session?.vin.orEmpty()
        val wmiMake = VinWmi.makeForVin(vin)
        val makeSource = when {
            session == null || session.make.isBlank() -> "unknown (no identity recorded)"
            wmiMake != null && session.make.equals(wmiMake, ignoreCase = true) ->
                "make matches VIN WMI ($wmiMake); may be decode or WMI fallback — see session diagnostic events"
            else -> "online decode (differs from WMI make $wmiMake)"
        }
        return buildString {
            appendLine("OBD diagnostics bundle")
            appendLine("Generated: ${formatTs(System.currentTimeMillis())}")
            appendLine("App: $pkg")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
            appendLine("Connection: ${repository.connectionState.value}")
            appendLine("Adapter (latest session): name=${session?.deviceName.orEmpty()} transport=${session?.transport ?: "unknown"} ATI=${session?.adapterAti.orEmpty()} model=${session?.adapterModel.orEmpty()}")
            appendLine("Vehicle: make=${session?.make.orEmpty()} model=${session?.model.orEmpty()} VIN(last6)=${vin.takeLast(6)} WMI=${vin.take(3)}")
            appendLine("Make source: $makeSource")
            appendLine("CVT status: ${repository.nissanCvt7Status.value}")
            appendLine("CVT diagnostics: ${repository.nissanCvt7Diagnostics.value}")
            appendLine("CVT ECU: ${repository.nissanCvt7EcuAddress.value ?: "not confirmed"}")
            appendLine("Live speed (PID 0D): ${repository.obdData.value.speedKph ?: "n/a"} km/h, RPM=${repository.obdData.value.rpm ?: "n/a"}")
            appendLine()
            appendLine("Bundle contents / missing pieces:")
            notes.forEach { appendLine("  - $it") }
            appendLine()
            appendLine("Recent diagnostic events are in the session CSV (diagnostic_event_type/detail columns),")
            appendLine("including VIN decode, CVT polling skipped/discovery, and CAN monitor outcomes where logged.")
            appendLine("Note: session CSV may contain GPS coordinates and full VIN; share deliberately.")
        }
    }

    private fun formatTs(ms: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(ms))

    companion object {
        const val DEEP_SCAN_REPORT_FILE = "last_deep_scan_report.txt"
        const val WHEEL_HUNT_DIR = "wheel_hunt"
    }
}
