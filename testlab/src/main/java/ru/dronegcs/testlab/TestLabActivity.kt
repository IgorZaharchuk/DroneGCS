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
import android.os.PerformanceHintManager
import android.os.Process
import android.os.Debug
import android.os.WorkDuration
import android.os.SystemClock
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.File
import java.io.ByteArrayInputStream
import java.util.Base64
import java.util.zip.GZIPInputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONArray
import org.json.JSONObject

class TestLabActivity : Activity() {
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
            text = "Готов к диагностике устройства, GPU/Vulkan и HWC"
            textSize = 13f
            setPadding(0, dp(6), 0, dp(10))
        }
        content.addView(title)
        content.addView(statusView)

        val adpfHeader = TextView(this).apply {
            text = "ADPF · Adaptive Performance Hint Session"
            textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, dp(12), 0, dp(3))
        }
        content.addView(adpfHeader)
        content.addView(button("Запустить ADPF session test · 30 samples") {
            runAdpfSessionProbe()
        }, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ))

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
        content.addView(button("HWC / SurfaceControl · тест + авто-проверка DEVICE") {
            runHwcSurfaceControlProbe()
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

    /**
     * Exercises the public ADPF PerformanceHintManager session on a dedicated worker.
     * This proves session creation, target updates and accepted work reports; it cannot
     * prove that the OEM Power HAL changed CPU/GPU clocks.
     */
    private fun runAdpfSessionProbe() {
        if (Build.VERSION.SDK_INT < 31) {
            val report = "ADPF_SESSION_PROBE | unsupported;requiresApi=31;api=${Build.VERSION.SDK_INT}"
            prefs.edit().putString("last_adpf_session_probe", report).apply()
            appendLog("WARN", report)
            statusView.text = "ADPF PerformanceHintManager требует Android 12 / API 31+"
            return
        }
        statusView.text = "ADPF: создаю session и отправляю 30 измеренных work periods…"
        gpuProbeExecutor.execute {
            val report = runCatching {
                val manager = getSystemService(PerformanceHintManager::class.java)
                    ?: error("PerformanceHintManager unavailable")
                val tid = Process.myTid()
                val preferredRate = runCatching { manager.getPreferredUpdateRateNanos() }.getOrDefault(0L)
                val minReportIntervalNs = preferredRate.takeIf { it > 0L } ?: 16_000_000L
                val initialTargetNs = 16_000_000L
                val lines = mutableListOf<String>()
                var reports = 0
                var targetUpdates = 0
                var failures = 0
                var totalCpuNs = 0L
                var totalWallNs = 0L
                val session = manager.createHintSession(intArrayOf(tid), initialTargetNs)
                    ?: error("createHintSession returned null")
                try {
                    lines += "ADPF_SESSION_PROBE | api=${Build.VERSION.SDK_INT};tid=$tid;preferredUpdateRateNs=$preferredRate;minReportIntervalNs=$minReportIntervalNs;initialTargetNs=$initialTargetNs;session=created"
                    for (index in 0 until 30) {
                        val samplePeriodStartNs = SystemClock.uptimeNanos()
                        val targetNs = if (index < 10) 16_000_000L else if (index < 20) 12_000_000L else 20_000_000L
                        if (index == 10 || index == 20) {
                            try {
                                session.updateTargetWorkDuration(targetNs)
                                targetUpdates++
                                lines += "TARGET_UPDATE | sample=$index;targetNs=$targetNs;result=accepted"
                            } catch (error: Throwable) {
                                failures++
                                lines += "TARGET_UPDATE | sample=$index;targetNs=$targetNs;result=failed;error=${error.javaClass.simpleName}:${error.message}"
                            }
                        }
                        val startNs = SystemClock.uptimeNanos()
                        val cpuStartNs = Debug.threadCpuTimeNanos()
                        var accumulator = index.toLong() + 1L
                        while (SystemClock.uptimeNanos() - startNs < 4_000_000L) {
                            accumulator = (accumulator * 1664525L + 1013904223L) xor (accumulator ushr 13)
                        }
                        if (accumulator == Long.MIN_VALUE) lines += "guard"
                        val cpuNs = (Debug.threadCpuTimeNanos() - cpuStartNs).coerceAtLeast(0L)
                        val wallNs = (SystemClock.uptimeNanos() - startNs).coerceAtLeast(1L)
                        try {
                            if (Build.VERSION.SDK_INT >= 35) {
                                val work = WorkDuration().apply {
                                    setWorkPeriodStartTimestampNanos(startNs)
                                    setActualTotalDurationNanos(wallNs)
                                    setActualCpuDurationNanos(cpuNs.coerceAtMost(wallNs))
                                    setActualGpuDurationNanos(0L)
                                }
                                session.reportActualWorkDuration(work)
                            } else {
                                session.reportActualWorkDuration(wallNs)
                            }
                            reports++
                        } catch (error: Throwable) {
                            failures++
                            lines += "REPORT_ERROR | sample=$index;error=${error.javaClass.simpleName}:${error.message}"
                        }
                        totalCpuNs += cpuNs
                        totalWallNs += wallNs
                        while (SystemClock.uptimeNanos() - samplePeriodStartNs < minReportIntervalNs) {
                            SystemClock.sleep(1L)
                        }
                    }
                    lines += "ADPF_RESULT | sessionCreated=yes;reports=$reports;targetUpdates=$targetUpdates;failures=$failures;avgWallMs=${"%.3f".format(Locale.US, totalWallNs / 30_000_000.0)};avgThreadCpuMs=${"%.3f".format(Locale.US, totalCpuNs / 30_000_000.0)};thermal=${thermalName(currentThermalStatus())};sessionStatus=API_ACCEPTED_NOT_POWERHAL_VERIFIED"
                    lines += "LIMITATION | API acceptance does not prove Power HAL response, CPU/GPU frequency change, or improved frame latency."
                } finally {
                    session.close()
                }
                lines.joinToString("\n")
            }.getOrElse { "ADPF_SESSION_PROBE_ERROR | ${it.javaClass.simpleName}:${it.message}" }
            prefs.edit().putString("last_adpf_session_probe", report).apply()
            appendLog(if (report.startsWith("ADPF_SESSION_PROBE |")) "INFO" else "WARN", report)
            AppFileLogger.log(this, "adpf_session_probe", report.take(5000),
                if (report.startsWith("ADPF_SESSION_PROBE |")) "INFO" else "WARN")
            runOnUiThread {
                statusView.text = if (report.startsWith("ADPF_SESSION_PROBE |"))
                    "ADPF session API проверен; реакцию Power HAL подтвердить отдельным A/B"
                else "ADPF test failed; см. журнал"
            }
        }
    }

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
        statusView.text = "Создаю HWC layer; RootCore автоматически снимет SurfaceFlinger…"
        gpuProbeExecutor.execute {
            var rootCaptureStatus = "NOT_ATTEMPTED"
            var evidenceResult = "NOT_RUN"
            val report = runCatching {
                HwcOutputDiagnostics.runSurfaceControlSubmission(this) { layerName ->
                    appendLog("INFO", "HWC_ROOT_CAPTURE_START | layer=$layerName")
                    SystemClock.sleep(300L) // allow SurfaceFlinger to latch the just-submitted layer
                    val raw = runCatching { rootTelemetry.surfaceFlingerDump() }
                        .getOrElse { "ROOTCORE_SURFACEFLINGER_ERROR | ${it.javaClass.simpleName}:${it.message}" }
                    val parsed = runCatching { JSONObject(raw) }.getOrNull()
                    rootCaptureStatus = parsed?.optString("status", "UNKNOWN") ?: "ROOTCORE_ERROR"
                    val encodedDump = parsed?.optString("textGzipBase64", "").orEmpty()
                    val dumpText = runCatching {
                        val compressed = Base64.getDecoder().decode(encodedDump)
                        GZIPInputStream(ByteArrayInputStream(compressed)).bufferedReader(Charsets.UTF_8).use { it.readText() }
                    }.getOrElse { "" }
                    val exitCode = parsed?.optInt("exitCode", -1) ?: -1
                    val truncated = parsed?.optBoolean("truncated", false) ?: false
                    val filtered = parsed?.optBoolean("filtered", true) ?: true
                    val returnedBytes = parsed?.optLong("returnedBytes", 0L) ?: 0L
                    val captureComplete = rootCaptureStatus == "CAPTURED" && exitCode == 0 &&
                        !truncated && !filtered && dumpText.isNotBlank()
                    val captureSummary = buildString {
                        append("HWC_SURFACEFLINGER_CAPTURE | status=$rootCaptureStatus;")
                        append("uid=${parsed?.optInt("uid", -1) ?: -1};")
                        append("exitCode=$exitCode;")
                        append("outputBytes=${parsed?.optLong("outputBytes", 0L) ?: 0L};")
                        append("rawBytesReturned=${parsed?.optLong("rawBytesReturned", 0L) ?: 0L};")
                        append("compressedBase64Bytes=$returnedBytes;filtered=$filtered;")
                        append("truncated=$truncated;complete=$captureComplete")
                    }
                    appendLog(if (captureComplete) "INFO" else "WARN", captureSummary)
                    File(filesDir, "surfaceflinger-dump.txt").writeText(
                        if (dumpText.isNotBlank()) dumpText else raw.take(12000), Charsets.UTF_8)
                    if (captureComplete) {
                        val evidence = analyzeHwcDeviceEvidence(dumpText, layerName)
                        evidenceResult = Regex("result=([^;]+)").find(evidence)?.groupValues?.getOrNull(1) ?: "UNKNOWN"
                        val productionLayerName = "DroneGCS-TestLab-BufferVideo"
                        val productionEvidence = if (dumpText.contains(productionLayerName)) {
                            analyzeHwcDeviceEvidence(dumpText, productionLayerName)
                                .replace("HWC_DEVICE_EVIDENCE", "HWC_PRODUCTION_LAYER_EVIDENCE")
                        } else {
                            "HWC_PRODUCTION_LAYER_EVIDENCE | result=INCONCLUSIVE_PRODUCTION_LAYER_NOT_PRESENT;layer=$productionLayerName;probeLayerResult=$evidenceResult"
                        }
                        val appSurfaceEvidence = analyzeHwcAppSurfaceLayers(dumpText)
                        prefs.edit()
                            .putString("last_hwc_production_layer_evidence", productionEvidence)
                            .putString("last_hwc_app_surface_layers", appSurfaceEvidence)
                            .putString("last_hwc_device_evidence", evidence)
                            .apply()
                        appendLog(if (productionEvidence.contains("COMPOSITION_CONFIRMED")) "INFO" else "WARN", productionEvidence)
                        appendLog(if (appSurfaceEvidence.contains("DEVICE") || appSurfaceEvidence.contains("CLIENT")) "INFO" else "WARN", appSurfaceEvidence)
                        AppFileLogger.log(this, "hwc_production_layer_evidence", productionEvidence.take(3000),
                            if (productionEvidence.contains("COMPOSITION_CONFIRMED")) "INFO" else "WARN")
                        AppFileLogger.log(this, "hwc_app_surface_layers", appSurfaceEvidence.take(3000),
                            if (appSurfaceEvidence.contains("DEVICE") || appSurfaceEvidence.contains("CLIENT")) "INFO" else "WARN")
                    } else {
                        evidenceResult = "CAPTURE_INCOMPLETE"
                        appendLog("WARN", "HWC_DEVICE_EVIDENCE | result=CAPTURE_INCOMPLETE;layer=$layerName;doNotInferComposition=true")
                    }
                }
            }.getOrElse { "HWC_SURFACECONTROL_PROBE_ERROR | ${it.javaClass.simpleName}:${it.message}" }
            prefs.edit().putString("last_hwc_surfacecontrol_probe", report)
                .putString("last_hwc_surfaceflinger_capture_status", rootCaptureStatus)
                .putString("last_hwc_device_evidence_result", evidenceResult).apply()
            val successful = report.startsWith("HWC_SURFACECONTROL_PROBE |") &&
                report.contains("submitted=yes")
            appendLog(if (successful) "INFO" else "WARN", report)
            AppFileLogger.log(this, "hwc_surfacecontrol_probe",
                "capture=$rootCaptureStatus;evidence=$evidenceResult;" + report.take(3000),
                if (successful) "INFO" else "WARN")
            runOnUiThread {
                statusView.text = when {
                    !successful -> "SurfaceControl probe не выполнен; см. журнал"
                    rootCaptureStatus != "CAPTURED" -> "Буфер отправлен; RootCore capture: $rootCaptureStatus"
                    evidenceResult == "DEVICE_COMPOSITION_CONFIRMED" -> "Подтверждена DEVICE-композиция probe layer"
                    else -> "SurfaceFlinger собран полностью; результат композиции: $evidenceResult"
                }
            }
        }
    }

    /**
     * Extracts the actual per-display composition type for the exact generated layer.
     * Accepts both explicit layer fields and the SurfaceFlinger's "HWC layers" table.
     * No inference is made from buffer usage, submission success, or unrelated layers.
     */
    private fun analyzeHwcDeviceEvidence(evidence: String, layerName: String): String {
        val lines = evidence.lineSequence().toList()
        val targetIndices = lines.indices.filter { lines[it].contains(layerName) }
        if (targetIndices.isEmpty()) {
            val report = "HWC_DEVICE_EVIDENCE | result=INCONCLUSIVE_LAYER_NOT_FOUND;layer=$layerName;dumpLines=${lines.size};sourceTextBytes=${evidence.length}"
            prefs.edit().putString("last_hwc_device_evidence", report).apply()
            appendLog("WARN", report)
            AppFileLogger.log(this, "hwc_device_evidence", report, "WARN")
            return report
        }

        val foundTypes = linkedSetOf<String>()
        val matchedLines = mutableListOf<String>()
        val explicitType = Regex(
            "(?i)(?:composition(?:\\s+type)?|comp(?:osition)?\\s*type|hwcCompositionType)\\s*[:=]\\s*(DEVICE|CLIENT|MIXED|CURSOR|SIDEBAND|SOLID[_ ]?COLOR|DISPLAY[_ ]?DECORATION|INVALID)"
        )
        val tokenType = Regex("(?i)\\b(DEVICE|CLIENT|MIXED|CURSOR|SIDEBAND|SOLID_COLOR|DISPLAY_DECORATION|INVALID)\\b")

        for (index in targetIndices) {
            val line = lines[index]
            explicitType.findAll(line).forEach {
                foundTypes += it.groupValues[1].uppercase(Locale.US).replace(' ', '_')
                matchedLines += line.trim().take(500)
            }

            // Some Android builds print a tabular "HWC layers" section. Only
            // interpret a token on the target row when its nearby header names
            // the composition column; never scan arbitrary neighboring words.
            val headerStart = (index - 40).coerceAtLeast(0)
            val hasHwcCompositionHeader = lines.subList(headerStart, index).any {
                it.contains("HWC layers", ignoreCase = true) ||
                    (it.contains("Layer name", ignoreCase = true) &&
                     (it.contains("Comp Type", ignoreCase = true) ||
                      it.contains("Composition", ignoreCase = true)))
            }
            if (hasHwcCompositionHeader) {
                val rowType = tokenType.findAll(line).map { it.groupValues[1].uppercase(Locale.US) }.firstOrNull()
                if (rowType != null) {
                    foundTypes += rowType
                    matchedLines += line.trim().take(500)
                }
            }

            // Detailed layer dumps may put the composition field a few lines
            // after the layer header. Require an explicit field label.
            val end = (index + 24).coerceAtMost(lines.size)
            for (nearby in index + 1 until end) {
                val candidate = lines[nearby]
                if (candidate.contains("Layer ", ignoreCase = true) &&
                    candidate.contains(":", ignoreCase = true) &&
                    !candidate.contains(layerName)) break
                explicitType.findAll(candidate).forEach {
                    foundTypes += it.groupValues[1].uppercase(Locale.US).replace(' ', '_')
                    matchedLines += candidate.trim().take(500)
                }
            }
        }

        val hasDevice = "DEVICE" in foundTypes
        val hasClient = "CLIENT" in foundTypes
        val result = when {
            hasDevice && hasClient -> "MIXED_COMPOSITION"
            hasDevice -> "DEVICE_COMPOSITION_CONFIRMED"
            hasClient -> "CLIENT_COMPOSITION_CONFIRMED"
            "MIXED" in foundTypes -> "MIXED_COMPOSITION"
            foundTypes.isNotEmpty() -> "OTHER_COMPOSITION"
            else -> "INCONCLUSIVE_COMPOSITION_NOT_EXPOSED"
        }
        val report = "HWC_DEVICE_EVIDENCE | result=$result;layer=$layerName;layerMatches=${targetIndices.size};compositionTypes=${foundTypes.joinToString(",").ifBlank { "none" }};evidenceLines=${matchedLines.distinct().size};sourceTextBytes=${evidence.length};samples=${matchedLines.distinct().take(4).joinToString(" || ").take(1400)}"
        prefs.edit().putString("last_hwc_device_evidence", report).apply()
        appendLog(if (result == "DEVICE_COMPOSITION_CONFIRMED") "INFO" else "WARN", report)
        AppFileLogger.log(this, "hwc_device_evidence", report,
            if (result == "DEVICE_COMPOSITION_CONFIRMED") "INFO" else "WARN")
        return report
    }

    /**
     * Inventories app-owned SurfaceView/SurfaceControl rows in the HWC table.
     * This is a discovery aid for the real video layer; it does not conflate
     * unrelated app UI layers with the video output.
     */
    private fun analyzeHwcAppSurfaceLayers(evidence: String): String {
        val lines = evidence.lineSequence().toList()
        val matches = mutableListOf<String>()
        val types = linkedSetOf<String>()
        val tokenType = Regex("(?i)\\b(DEVICE|CLIENT|MIXED|CURSOR|SIDEBAND|SOLID_COLOR|DISPLAY_DECORATION|INVALID)\\b")
        for (index in lines.indices) {
            val line = lines[index]
            val appOwned = line.contains("ru.dronegcs", ignoreCase = true) ||
                line.contains("DroneGCS-", ignoreCase = true)
            val surfaceLayer = line.contains("SurfaceView", ignoreCase = true) ||
                line.contains("BufferVideo", ignoreCase = true) ||
                line.contains("HWC-Probe-", ignoreCase = true)
            if (!appOwned || !surfaceLayer) continue
            val headerStart = (index - 40).coerceAtLeast(0)
            val inHwcTable = lines.subList(headerStart, index).any {
                it.contains("HWC layers", ignoreCase = true) ||
                    (it.contains("Layer name", ignoreCase = true) &&
                     (it.contains("Comp Type", ignoreCase = true) || it.contains("Composition", ignoreCase = true)))
            }
            val rowType = if (inHwcTable) tokenType.findAll(line)
                .map { it.groupValues[1].uppercase(Locale.US) }.firstOrNull() else null
            if (rowType != null) types += rowType
            matches += "composition=${rowType ?: "NOT_EXPOSED"};row=${line.trim().take(500)}"
        }
        val summary = when {
            "DEVICE" in types && "CLIENT" in types -> "MIXED"
            "DEVICE" in types -> "DEVICE_PRESENT"
            "CLIENT" in types -> "CLIENT_PRESENT"
            types.isNotEmpty() -> "OTHER_COMPOSITION"
            matches.isNotEmpty() -> "LAYERS_FOUND_COMPOSITION_NOT_EXPOSED"
            else -> "APP_SURFACE_LAYERS_NOT_FOUND"
        }
        return "HWC_APP_SURFACE_LAYERS | result=$summary;rows=${matches.size};compositionTypes=${types.joinToString(",").ifBlank { "none" }};samples=${matches.take(8).joinToString(" || ").take(3000)}"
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
            appendLine("adpfSessionProbe:")
            appendLine(prefs.getString("last_adpf_session_probe", "not-run").orEmpty())
            appendLine("gpuSchedulingProbe:")
            appendLine(prefs.getString("last_gpu_scheduling_probe", "not-run").orEmpty())
            appendLine("gpuQueueIsolationTrace:")
            appendLine(prefs.getString("last_gpu_queue_isolation_trace", "not-run").orEmpty())
            appendLine("hwcBufferCapabilityProbe:")
            appendLine(prefs.getString("last_hwc_buffer_probe", "not-run").orEmpty())
            appendLine("hwcSurfaceControlSubmissionProbe:")
            appendLine(prefs.getString("last_hwc_surfacecontrol_probe", "not-run").orEmpty())
            appendLine("hwcProbeLayerEvidence:")
            appendLine(prefs.getString("last_hwc_device_evidence", "not-run").orEmpty())
            appendLine("hwcProductionVideoLayerEvidence:")
            appendLine(prefs.getString("last_hwc_production_layer_evidence", "not-run").orEmpty())
            appendLine("hwcAppSurfaceLayerInventory:")
            appendLine(prefs.getString("last_hwc_app_surface_layers", "not-run").orEmpty())
            appendLine("hwcSurfaceFlingerCapture:")
            appendLine("status=" + prefs.getString("last_hwc_surfaceflinger_capture_status", "not-run"))
            appendLine("deviceResult=" + prefs.getString("last_hwc_device_evidence_result", "not-run"))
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

    override fun onDestroy() {
        telemetryHandler.removeCallbacks(telemetryTicker)
        if (::rootTelemetry.isInitialized) rootTelemetry.close()
        archiveExecutor.shutdownNow()
        gpuProbeExecutor.shutdownNow()
        super.onDestroy()
    }
}