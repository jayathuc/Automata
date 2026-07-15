package com.jayathu.automata.diagnostics

import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.util.Log
import com.jayathu.automata.BuildConfig
import com.jayathu.automata.engine.AutomationResult
import com.jayathu.automata.engine.ScreenReader
import com.jayathu.automata.engine.UiInspector
import com.jayathu.automata.service.AutomataAccessibilityService
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Records what happened during the last automation run so the user can send
 * a problem report to the developer.
 *
 * Captured artifacts, persisted under filesDir/diagnostics/:
 * - trace.txt: run header plus one line per executed step with its outcome
 * - screenshot.png: the offending app screen at the moment of a hard failure
 * - ui_dump.txt: accessibility tree of that screen
 * - logcat.txt: this app's own log output, captured when the run ends
 *
 * Nothing here leaves the device by itself. The report screen zips selected
 * artifacts and hands them to the system share sheet.
 */
object DiagnosticsCollector {

    private const val TAG = "DiagnosticsCollector"
    private const val DIR = "diagnostics"
    private const val MAX_LOG_LINES = 3000

    private val stepLines = mutableListOf<String>()
    private var runHeader: String = ""
    private var runStartMs: Long = 0L

    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

    private fun dir(context: Context): File =
        File(context.filesDir, DIR).apply { mkdirs() }

    fun traceFile(context: Context): File = File(dir(context), "trace.txt")
    fun screenshotFile(context: Context): File = File(dir(context), "screenshot.png")
    fun uiDumpFile(context: Context): File = File(dir(context), "ui_dump.txt")
    fun logcatFile(context: Context): File = File(dir(context), "logcat.txt")

    /** Begin a new run: clears the previous run's artifacts. */
    @Synchronized
    fun startRun(context: Context, taskName: String, decisionMode: String) {
        stepLines.clear()
        runStartMs = System.currentTimeMillis()
        runHeader = buildString {
            appendLine("Automata problem report data")
            appendLine("App version: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            appendLine("Task: $taskName")
            appendLine("Mode: $decisionMode")
            appendLine("Started: ${dateFormat.format(Date(runStartMs))}")
        }
        // Clear stale artifacts so a report never mixes two runs
        screenshotFile(context).delete()
        uiDumpFile(context).delete()
        logcatFile(context).delete()
        traceFile(context).delete()
    }

    /** Record one executed step's outcome. Called by the step sequencer. */
    @Synchronized
    fun recordStep(index: Int, total: Int, name: String, outcome: String, detail: String? = null) {
        val elapsed = System.currentTimeMillis() - runStartMs
        val line = buildString {
            append(timeFormat.format(Date()))
            append(" [+${elapsed}ms] ")
            append("${index + 1}/$total $name: $outcome")
            if (!detail.isNullOrBlank()) append(" ($detail)")
        }
        stepLines.add(line)
    }

    /**
     * Capture the failing screen while it is still in front: screenshot
     * (API 30+) and accessibility tree dump. Called before back-out recovery.
     */
    suspend fun captureFailure(service: AutomataAccessibilityService, stepName: String, reason: String) {
        val context = service.applicationContext
        try {
            val root = service.getRootNode()
            val dump = buildString {
                appendLine("Failure at step: $stepName")
                appendLine("Reason: $reason")
                appendLine("Captured: ${dateFormat.format(Date())}")
                appendLine()
                append(UiInspector.dumpToString(root))
            }
            uiDumpFile(context).writeText(dump)
        } catch (e: Exception) {
            Log.e(TAG, "UI dump capture failed", e)
        }
        try {
            val bitmap = ScreenReader.takeScreenshot(service)
            if (bitmap != null) {
                FileOutputStream(screenshotFile(context)).use { out ->
                    bitmap.compress(Bitmap.CompressFormat.PNG, 90, out)
                }
                bitmap.recycle()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failure screenshot capture failed", e)
        }
    }

    /** Finish the run: write the step trace and snapshot our own logcat. */
    @Synchronized
    fun finishRun(context: Context, result: AutomationResult) {
        val summary = when (result) {
            is AutomationResult.Success -> "Result: SUCCESS"
            is AutomationResult.Failed -> "Result: FAILED at '${result.stepName}': ${result.reason}"
            is AutomationResult.Aborted -> "Result: ABORTED by user"
        }
        try {
            traceFile(context).writeText(buildString {
                append(runHeader)
                appendLine(summary)
                appendLine()
                appendLine("Step trace:")
                stepLines.forEach { appendLine(it) }
            })
        } catch (e: Exception) {
            Log.e(TAG, "Trace write failed", e)
        }
        try {
            logcatFile(context).writeText(captureOwnLogcat())
        } catch (e: Exception) {
            Log.e(TAG, "Logcat write failed", e)
        }
    }

    /**
     * Reads this app's own logcat buffer (logd allows reading same-UID
     * entries without READ_LOGS).
     */
    private fun captureOwnLogcat(): String = try {
        val process = Runtime.getRuntime().exec(arrayOf("logcat", "-d", "-v", "time"))
        val text = process.inputStream.bufferedReader().use { it.readText() }
        process.destroy()
        text.lines().takeLast(MAX_LOG_LINES).joinToString("\n")
    } catch (e: Exception) {
        "logcat capture failed: ${e.message}"
    }

    /** Short human-readable summary of the last run for the report screen. */
    fun lastRunSummary(context: Context): String? {
        val trace = traceFile(context)
        if (!trace.exists()) return null
        return try {
            trace.readLines()
                .filter { it.startsWith("Task: ") || it.startsWith("Started: ") || it.startsWith("Result: ") }
                .joinToString("\n")
                .ifBlank { null }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Zip the selected artifacts plus the user's description into
     * cacheDir/reports/ and return the file, ready for FileProvider sharing.
     */
    fun buildReportZip(
        context: Context,
        userDescription: String,
        includeTrace: Boolean,
        includeLogcat: Boolean,
        includeScreenshot: Boolean,
        includeUiDump: Boolean
    ): File {
        val reportsDir = File(context.cacheDir, "reports").apply { mkdirs() }
        // One stable name per build so old reports don't pile up in cache
        val zipFile = File(reportsDir, "automata-report.zip")
        zipFile.delete()

        ZipOutputStream(FileOutputStream(zipFile)).use { zip ->
            fun addText(name: String, content: String) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(content.toByteArray())
                zip.closeEntry()
            }

            fun addFile(name: String, file: File) {
                if (!file.exists()) return
                zip.putNextEntry(ZipEntry(name))
                file.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
            }

            addText("report.txt", buildString {
                appendLine("What the user says happened:")
                appendLine(userDescription.ifBlank { "(no description provided)" })
                appendLine()
                appendLine("App version: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
                appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
                appendLine("Report created: ${dateFormat.format(Date())}")
            })
            if (includeTrace) addFile("trace.txt", traceFile(context))
            if (includeLogcat) addFile("logcat.txt", logcatFile(context))
            if (includeScreenshot) addFile("screenshot.png", screenshotFile(context))
            if (includeUiDump) addFile("ui_dump.txt", uiDumpFile(context))
        }
        return zipFile
    }
}
