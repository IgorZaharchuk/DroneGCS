package ru.dronegcs.testlab

import ru.dronegcs.AppFileLogger
import ru.dronegcs.ai.preprocess.VulkanYuvPreprocessor

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONArray
import org.json.JSONObject

class TestLabActivity : Activity() {
    companion object { private const val REQUEST_VIDEO_FILE = 4201 }
    private lateinit var logView: TextView
    private lateinit var statusView: TextView
    private lateinit var telemetryView: TextView
    private lateinit var gpuProbeButton: Button
    private lateinit var gpuQueueIsolationButton: Button
    private lateinit var deviceTelemetry: DeviceTelemetry
    private lateinit var rootTelemetry: RootCoreTelemetry
    @Volatile private var rootTelemetryStatus = "RootCore: проверка доступа…"
    @Volatile private var rootTelemetrySnapshot: String? = null
    private val telemetryHandler = Handler(Looper.getMainLooper())
    private val telemetryTicker = object : Runnable {
        override fun run() {
            if (::telemetryView.isInitialized && ::deviceTelemetry.isInitialized) {
                val snapshot = deviceTelemetry.render(rootTelemetrySnapshot)
                telemetryView.text = snapshot
                appendTelemetrySample(snapshot)
                telemetryHandler.postDelayed(this, 1000L)
            }
        }
    }
    private val prefs by lazy { getSharedPreferences("test_lab", Context.MODE_PRIVATE) }
    private val logBuffer = StringBuilder()
    private val archiveBusy = AtomicBoolean(false)
    private val archiveExecutor = Executors.newSingleThreadExecutor()
    private val gpuProbeExecutor = Executors.newSingleThreadExecutor()
    private val sessionLogFile by lazy { File(filesDir, "testlab-session.log") }
    private val telemetryFile by lazy { File(filesDir, "testlab-telemetry.jsonl") }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        restoreLog()
        deviceTelemetry = DeviceTelemetry(this)
        rootTelemetry = RootCoreTelemetry(this)
        buildUi()
        telemetryHandler.post(telemetryTicker)
        rootTelemetry.start { status, snapshot ->
            rootTelemetryStatus = status
            rootTelemetrySnapshot = snapshot
            if (snapshot == null || status.contains("ошибка", ignoreCase = true)) {
                appendLog(if (status.contains("ошибка", ignoreCase = true) || status.contains("отказ", ignoreCase = true)) "WARN" else "INFO", status)
            }
        }
        appendLog("INFO", "DroneGCS Test Lab started; appVersion=0.1.0-testlab; device=${Build.MODEL}")
    }

    private fun buildUi() {
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        val title = TextView(this).apply {
            text = "DroneGCS Test Lab"
            textSize = 23f
            setTypeface(typeface, Typeface.BOLD)
        }
        statusView = TextView(this).apply {
            text = "Готов к сравнению T15/D10 и адаптивной частоты"
            textSize = 13f
            setPadding(0, dp(6), 0, dp(10))
        }
        content.addView(title)
        content.addView(statusView)

        val telemetryHeader = TextView(this).apply {
            text = "Состояние устройства"
            textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, dp(10), 0, dp(3))
        }
        telemetryView = TextView(this).apply {
            text = "Считывание датчиков…"
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }
        content.addView(telemetryHeader)
        content.addView(telemetryView)

        val gpuProbeHeader = TextView(this).apply {
            text = "GPU / Vulkan scheduling"
            textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, dp(12), 0, dp(3))
        }
        content.addView(gpuProbeHeader)
        gpuProbeButton = button("Снять GPU / KGSL / LPAC probe") {
            runGpuSchedulingProbe()
        }
        content.addView(gpuProbeButton, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ))

        gpuQueueIsolationButton = button("GPU queue topology · GMC QF0 / YOLO QF1") {
            runGpuQueueIsolationTrace()
        }
        content.addView(gpuQueueIsolationButton, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ))

        content.addView(button("HWC / SurfaceFlinger · проверить HardwareBuffer") {
            runHwcBufferCapabilityProbe()
        }, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ))
        content.addView(button("Скопировать команды SurfaceFlinger / Perfetto") {
            copyToClipboard("HWC capture commands", HwcOutputDiagnostics.captureInstructions())
        }, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ))

        content.addView(button("HWC / SurfaceControl · отправить тестовый буфер") {
            runHwcSurfaceControlProbe()
        }, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ))

        content.addView(button("A/B: T15/D10 против адаптивного · выбрать видео") {
            val picker = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "video/*"
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
            }
            startActivityForResult(picker, REQUEST_VIDEO_FILE)
        }, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ))

        val copyActions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        copyActions.addView(button("Копировать лог") {
            copyToClipboard("DroneGCS Test Lab log", logBuffer.toString())
        }, weightedParams())
        copyActions.addView(button("Копировать отчёт") {
            copyToClipboard("DroneGCS Test Lab report", buildReport())
        }, weightedParams())
        content.addView(copyActions)

        val archiveActions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        archiveActions.addView(button("Сохранить ZIP в Downloads") {
            exportArchive(shareAfterSave = false)
        }, weightedParams())
        archiveActions.addView(button("Отправить ZIP") {
            exportArchive(shareAfterSave = true)
        }, weightedParams())
        content.addView(archiveActions)

        val logHeader = TextView(this).apply {
            text = "Журнал"
            textSize = 18f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, dp(10), 0, dp(4))
        }
        content.addView(logHeader)
        logView = TextView(this).apply {
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            text = logBuffer.toString()
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        content.addView(ScrollView(this).apply { addView(logView) },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(220)))
        setContentView(ScrollView(this).apply {
            isFillViewport = true
            addView(content)
        })
    }

    /** Capture the actual last GMC/YOLO GPU intervals while live CV + HTP are running. */
    private fun runGpuQueueIsolationTrace() {
        if (!gpuQueueIsolationButton.isEnabled) return
        gpuQueueIsolationButton.isEnabled = false
        statusView.text = "Снимаю GMC/QF0 и YOLO/QF1 execution trace…"
        gpuProbeExecutor.execute {
            val report = runCatching {
                "GPU_QUEUE_ISOLATION_TRACE | requiresLiveCvHtp=true;gmcRoute=qf0/queue0;yoloRoute=qf1/queue0;vulkanPresent=REMOVED;qf0ExtraQueues=not_requested;gmcPriorityScope=qf0-family\n" +
                    "GMC_STATUS | " + VulkanYuvPreprocessor.gmcStatus() + "\n" +
                    "GPU_TIMING | " + VulkanYuvPreprocessor.gmcTimingInfo()
            }.getOrElse { "GPU_QUEUE_ISOLATION_TRACE_ERROR | ${it.javaClass.simpleName}: ${it.message}" }
            prefs.edit().putString("last_gpu_queue_isolation_trace", report).apply()
            appendLog(if (report.startsWith("GPU_QUEUE_ISOLATION_TRACE |")) "INFO" else "WARN", report)
            AppFileLogger.log(this, "gpu_queue_isolation_trace", report.take(4000),
                if (report.startsWith("GPU_QUEUE_ISOLATION_TRACE |")) "INFO" else "WARN")
            runOnUiThread {
                gpuQueueIsolationButton.isEnabled = true
                statusView.text = if (report.startsWith("GPU_QUEUE_ISOLATION_TRACE |"))
                    "Queue topology trace сохранён; проверьте gmcQueueFamily, lastYoloQueueFamily и overlap"
                else "Queue isolation trace failed; см. журнал"
            }
        }
    }


    private fun runHwcBufferCapabilityProbe() {
        statusView.text = "Проверяю публичные AHardwareBuffer форматы и usage…"
        gpuProbeExecutor.execute {
            val report = runCatching { HwcOutputDiagnostics.run(this) }
                .getOrElse { "HWC_BUFFER_PROBE_ERROR | ${it.javaClass.simpleName}: ${it.message}" }
            prefs.edit().putString("last_hwc_buffer_probe", report).apply()
            appendLog(if (report.startsWith("HWC_BUFFER_PROBE |")) "INFO" else "WARN", report)
            AppFileLogger.log(this, "hwc_buffer_capability_probe", report.take(4000),
                if (report.startsWith("HWC_BUFFER_PROBE |")) "INFO" else "WARN")
            runOnUiThread {
                statusView.text = if (report.startsWith("HWC_BUFFER_PROBE |"))
                    "HardwareBuffer capability matrix сохранена; allocation ≠ HWC DEVICE"
                else "HWC buffer probe failed; см. журнал"
            }
        }
    }

    private fun runHwcSurfaceControlProbe() {
        if (Build.VERSION.SDK_INT < 33) {
            val report = "HWC_SURFACECONTROL_PROBE | unsupported;requiresApi=33;api=${Build.VERSION.SDK_INT}"
            prefs.edit().putString("last_hwc_surfacecontrol_probe", report).apply()
            appendLog("WARN", report)
            statusView.text = "SurfaceControl setBuffer с release callback требует Android 13+"
            return
        }
        statusView.text = "Создаю отдельный HWC diagnostic layer и ожидаю release fence…"
        gpuProbeExecutor.execute {
            val report = runCatching { HwcOutputDiagnostics.runSurfaceControlSubmission(this) }
                .getOrElse { "HWC_SURFACECONTROL_PROBE_ERROR | ${it.javaClass.simpleName}:${it.message}" }
            prefs.edit().putString("last_hwc_surfacecontrol_probe", report).apply()
            val successful = report.startsWith("HWC_SURFACECONTROL_PROBE |") &&
                report.contains("submitted=yes")
            appendLog(if (successful) "INFO" else "WARN", report)
            AppFileLogger.log(this, "hwc_surfacecontrol_probe", report.take(4000),
                if (successful) "INFO" else "WARN")
            runOnUiThread {
                statusView.text = when {
                    report.contains("releaseCallback=received") ->
                        "Тестовый слой отправлен и безопасно освобождён; проверь DEVICE/CLIENT в SurfaceFlinger"
                    successful -> "Буфер отправлен, но release callback задержан; см. журнал"
                    else -> "SurfaceControl probe не выполнен; см. журнал"
                }
            }
        }
    }

    private fun runGpuSchedulingProbe() {
        if (!gpuProbeButton.isEnabled) return
        gpuProbeButton.isEnabled = false
        statusView.text = "Сбор GPU/Vulkan capabilities…"
        appendLog("INFO", "GPU scheduling probe requested from Test Lab")
        gpuProbeExecutor.execute {
            val report = runCatching {
                val vulkan = VulkanYuvPreprocessor.gpuSchedulingProbe()
                val kgsl = rootTelemetry.gpuDriverAudit()
                vulkan + "\nKGSL_DRIVER_AUDIT | " + kgsl
            }.getOrElse { "GPU_SCHEDULING_PROBE_ERROR | ${it.javaClass.simpleName}: ${it.message}" }
            prefs.edit().putString("last_gpu_scheduling_probe", report).apply()
            val successful = report.startsWith("GPU_SCHEDULING_PROBE |")
            val kgslAvailable = report.contains("entries")
            appendLog(if (successful) "INFO" else "WARN", report)
            AppFileLogger.log(
                this, "gpu_scheduling_probe",
                "vulkan=" + report.lineSequence().firstOrNull().orEmpty().take(1800) +
                    ";kgslAuditAvailable=" + kgslAvailable + ";reportBytes=" + report.length,
                if (successful) "INFO" else "WARN",
            )
            runOnUiThread {
                gpuProbeButton.isEnabled = true
                statusView.text = when {
                    successful && kgslAvailable -> "Vulkan + read-only KGSL audit сохранены в журнал и отчёт"
                    successful -> "Vulkan probe готов; RootCore/KGSL audit недоступен — см. журнал"
                    else -> "GPU probe не выполнен: см. журнал"
                }
            }
        }
    }

    /**
     * Two-phase, read-only KGSL capture: 10 s idle baseline, then an operator-confirmed
     * 30 s CV+Present window. It never changes GPU clocks, queue routing or sysfs state.
     */
    private fun currentThermalStatus(): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return -1
        val power = getSystemService(Context.POWER_SERVICE) as PowerManager
        return power.currentThermalStatus
    }

    private fun thermalName(status: Int) = when (status) {
        0 -> "NONE"
        1 -> "LIGHT"
        2 -> "MODERATE"
        3 -> "SEVERE"
        4 -> "CRITICAL"
        5 -> "EMERGENCY"
        6 -> "SHUTDOWN"
        else -> status.toString()
    }

    private fun appendLog(level: String, message: String) {
        val stamp = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
        synchronized(logBuffer) {
            val line = stamp + " " + level + "  " + message + "\n"
            logBuffer.append(line)
            if (logBuffer.length > 100_000) logBuffer.delete(0, logBuffer.length - 100_000)
            runCatching { sessionLogFile.appendText(line, Charsets.UTF_8) }
            prefs.edit().putString("log", logBuffer.toString()).apply()
        }
        if (::logView.isInitialized) runOnUiThread { logView.text = logBuffer.toString() }
    }

    private fun restoreLog() {
        logBuffer.append(prefs.getString("log", "").orEmpty())
    }

    private fun appendTelemetrySample(rendered: String) {
        val sample = JSONObject().apply {
            put("timestampEpochMs", System.currentTimeMillis())
            put("elapsedRealtimeMs", SystemClock.elapsedRealtime())
            put("device", JSONObject().apply {
                put("manufacturer", Build.MANUFACTURER)
                put("model", Build.MODEL)
                put("device", Build.DEVICE)
                put("hardware", Build.HARDWARE)
                put("board", Build.BOARD)
                put("androidRelease", Build.VERSION.RELEASE)
                put("apiLevel", Build.VERSION.SDK_INT)
                put("supportedAbis", JSONArray(Build.SUPPORTED_ABIS))
                put("availableProcessors", Runtime.getRuntime().availableProcessors())
                put("appVersion", runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull())
                put("gitSha", BuildConfig.GIT_SHA)
            })
            put("deviceTelemetry", rendered)
            put("rootCoreStatus", rootTelemetryStatus)
            put("rootCore", rootTelemetrySnapshot?.let { runCatching { JSONObject(it) }.getOrNull() } ?: JSONObject().put("available", false))
        }
        runCatching { telemetryFile.appendText(sample.toString() + "\n", Charsets.UTF_8) }
    }

    private fun exportArchive(shareAfterSave: Boolean) {
        if (!archiveBusy.compareAndSet(false, true)) return
        appendLog("INFO", if (shareAfterSave) "Preparing diagnostic archive for sharing" else "Preparing diagnostic archive for Downloads")
        archiveExecutor.execute {
            try {
                val uri = TestLabArchiveExporter.export(
                    context = this,
                    report = buildReport(),
                    logFile = sessionLogFile,
                    telemetryFile = telemetryFile,
                    trackerCsvFile = File(filesDir, "ultralytics-tracker-video.csv"),
                    gmcCsvFile = File(filesDir, "gmc-lk-microbenchmark.csv"),
                    gmcMotionCsvFile = File(filesDir, "gmc-camera-motion-benchmark.csv"),
                )
                runOnUiThread {
                    appendLog("INFO", "Diagnostic archive saved: $uri")
                    if (shareAfterSave) {
                        val intent = Intent(Intent.ACTION_SEND).apply {
                            type = "application/zip"
                            putExtra(Intent.EXTRA_STREAM, uri)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        startActivity(Intent.createChooser(intent, "Отправить отчёт DroneGCS Test Lab"))
                    }
                }
            } catch (error: Throwable) {
                runOnUiThread { appendLog("ERROR", "Archive export failed: ${error.javaClass.simpleName}: ${error.message}") }
            } finally {
                archiveBusy.set(false)
            }
        }
    }

    private fun buildReport(outcomes: List<String> = emptyList()): String {
        val previous = prefs.getString("last_report", "").orEmpty()
        val body = if (outcomes.isNotEmpty()) outcomes.joinToString("\n") else previous
        return buildString {
            appendLine("DroneGCS Test Lab report")
            appendLine("reportSchemaVersion=2")
            appendLine("appVersion=${BuildConfig.VERSION_NAME}")
            appendLine("buildType=${BuildConfig.BUILD_TYPE}")
            appendLine("gitCommit=${BuildConfig.GIT_SHA}")
            appendLine("device=${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine("android=${Build.VERSION.RELEASE} API ${Build.VERSION.SDK_INT}")
            appendLine("abis=${Build.SUPPORTED_ABIS.joinToString()}")
            appendLine("cpuCores=${Runtime.getRuntime().availableProcessors()}")
            appendLine("thermal=${thermalName(currentThermalStatus())}")
            appendLine("gpuSchedulingProbe:")
            appendLine(prefs.getString("last_gpu_scheduling_probe", "not-run").orEmpty())
            appendLine("gpuQueueIsolationTrace:")
            appendLine(prefs.getString("last_gpu_queue_isolation_trace", "not-run").orEmpty())
            appendLine("hwcBufferCapabilityProbe:")
            appendLine(prefs.getString("last_hwc_buffer_probe", "not-run").orEmpty())
            appendLine("hwcSurfaceControlSubmissionProbe:")
            appendLine(prefs.getString("last_hwc_surfacecontrol_probe", "not-run").orEmpty())
            appendLine("hwcCaptureInstructions:")
            appendLine(HwcOutputDiagnostics.captureInstructions())
            appendLine("deviceTelemetry:")
            appendLine(deviceTelemetry.render(rootTelemetrySnapshot))
            appendLine("timestamp=${Date()}")
            appendLine()
            appendLine(body.ifBlank { "No test results yet" })
            appendLine()
            appendLine("Recent log:")
            append(logBuffer.toString())
        }
    }

    private fun copyToClipboard(label: String, value: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText(label, value))
        appendLog("INFO", "$label copied to clipboard (${value.length} chars)")
    }

    private fun button(label: String, action: () -> Unit) = Button(this).apply {
        text = label
        textSize = 12f
        setOnClickListener { action() }
    }

    private fun weightedParams() = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    @Deprecated("Uses ACTION_OPEN_DOCUMENT for broad Android API compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_VIDEO_FILE || resultCode != Activity.RESULT_OK) return
        val uri = data?.data ?: return
        runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        statusView.text = "Four-pass test started · cadence + GMC 32/128 with early-exit"
        appendLog("INFO", "Selected video source: scheme=${uri.scheme}; name=${uri.lastPathSegment}")
        AppFileLogger.log(this, "video_file_selected", "uri_scheme=${uri.scheme}; source=${uri.lastPathSegment}")
        startActivity(Intent(this, ru.dronegcs.CameraAiTestActivity::class.java)
            .setData(uri)
            .putExtra(ru.dronegcs.CameraAiTestActivity.EXTRA_CADENCE_COMPARISON, true)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
    }
    override fun onDestroy() {
        telemetryHandler.removeCallbacks(telemetryTicker)
        if (::rootTelemetry.isInitialized) rootTelemetry.close()
        archiveExecutor.shutdownNow()
        gpuProbeExecutor.shutdownNow()
        super.onDestroy()
    }
}