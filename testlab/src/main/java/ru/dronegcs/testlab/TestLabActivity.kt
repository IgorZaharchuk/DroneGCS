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
    private lateinit var gpuLoadTestButton: Button
    private lateinit var gpuMatrixButton: Button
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

        gpuQueueIsolationButton = button("GPU queue isolation · qf0 GMC / qf1 YOLO") {
            runGpuQueueIsolationTrace()
        }
        content.addView(gpuQueueIsolationButton, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ))

        gpuLoadTestButton = button("GPU test: idle → CV + Present") {
            runStagedGpuLoadTest()
        }
        content.addView(gpuLoadTestButton, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ))

        gpuMatrixButton = button("GPU experiment matrix · 5 stages") {
            runGpuExperimentMatrix()
        }
        content.addView(gpuMatrixButton, LinearLayout.LayoutParams(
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
        statusView.text = "Снимаю GMC/qf0 и YOLO/qf1 execution trace…"
        gpuProbeExecutor.execute {
            val report = runCatching {
                "GPU_QUEUE_ISOLATION_TRACE | requiresLiveCvHtp=true\n" +
                    "GMC_STATUS | " + VulkanYuvPreprocessor.gmcStatus() + "\\n" +
                    "GPU_TIMING | " + VulkanYuvPreprocessor.gmcTimingInfo()
            }.getOrElse { "GPU_QUEUE_ISOLATION_TRACE_ERROR | ${it.javaClass.simpleName}: ${it.message}" }
            prefs.edit().putString("last_gpu_queue_isolation_trace", report).apply()
            appendLog(if (report.startsWith("GPU_QUEUE_ISOLATION_TRACE |")) "INFO" else "WARN", report)
            AppFileLogger.log(this, "gpu_queue_isolation_trace", report.take(4000),
                if (report.startsWith("GPU_QUEUE_ISOLATION_TRACE |")) "INFO" else "WARN")
            runOnUiThread {
                gpuQueueIsolationButton.isEnabled = true
                statusView.text = if (report.startsWith("GPU_QUEUE_ISOLATION_TRACE |"))
                    "Queue isolation trace сохранён; проверьте lastYoloQueueFamily и overlap"
                else "Queue isolation trace failed; см. журнал"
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
    private fun runStagedGpuLoadTest() {
        if (!gpuLoadTestButton.isEnabled) return
        gpuLoadTestButton.isEnabled = false
        statusView.text = "GPU test: idle baseline 10 s…"
        appendLog("INFO", "GPU staged test started; phase=IDLE; duration=10s; interval=1s; readOnly=true")
        gpuProbeExecutor.execute {
            val idleSamples = collectGpuLoadSamples("IDLE", 10)
            runOnUiThread {
                if (isFinishing || isDestroyed) {
                    gpuLoadTestButton.isEnabled = true
                    return@runOnUiThread
                }
                statusView.text = "Idle baseline собран. Подготовьте CV + Present."
                AlertDialog.Builder(this)
                    .setTitle("Следующий этап: CV + Present")
                    .setMessage("Запустите видеоисточник и CV так, чтобы Present был включён. Когда поток стабилен, нажмите «Снять 30 с». Сбор будет read-only.")
                    .setPositiveButton("Снять 30 с") { _, _ ->
                        statusView.text = "GPU test: CV + Present 30 s…"
                        appendLog("INFO", "GPU staged test phase=CV_PRESENT; duration=30s; operatorConfirmed=true")
                        gpuProbeExecutor.execute {
                            val activeSamples = collectGpuLoadSamples("CV_PRESENT", 30)
                            val report = JSONObject().apply {
                                put("schema", 1)
                                put("test", "KGSL_IDLE_VS_CV_PRESENT")
                                put("device", Build.MODEL)
                                put("sampleIntervalMs", 1000)
                                put("idleDurationSeconds", 10)
                                put("activeDurationSeconds", 30)
                                put("writeProbe", "NOT_PERFORMED_READ_ONLY")
                                put("idleSamples", idleSamples)
                                put("cvPresentSamples", activeSamples)
                            }.toString(2)
                            prefs.edit().putString("last_gpu_load_test", report).apply()
                            appendLog("INFO", "GPU_STAGED_TEST_REPORT | $report")
                            AppFileLogger.log(this, "gpu_staged_load_test",
                                "idleSamples=${idleSamples.length()};activeSamples=${activeSamples.length()};readOnly=true", "INFO")
                            runOnUiThread {
                                gpuLoadTestButton.isEnabled = true
                                statusView.text = "GPU staged test завершён: 10 с idle + 30 с CV/Present; отчёт сохранён"
                            }
                        }
                    }
                    .setNegativeButton("Отмена") { _, _ ->
                        val report = JSONObject().apply {
                            put("schema", 1)
                            put("test", "KGSL_IDLE_BASELINE_ONLY")
                            put("writeProbe", "NOT_PERFORMED_READ_ONLY")
                            put("idleSamples", idleSamples)
                        }.toString(2)
                        prefs.edit().putString("last_gpu_load_test", report).apply()
                        appendLog("INFO", "GPU staged test stopped after idle baseline; no active phase")
                        gpuLoadTestButton.isEnabled = true
                        statusView.text = "Сохранён только idle baseline"
                    }
                    .setOnCancelListener {
                        gpuLoadTestButton.isEnabled = true
                    }
                    .show()
            }
        }
    }

    private data class GpuExperimentStage(
        val id: String,
        val title: String,
        val setup: String,
        val expectedVariable: String,
    )

    /**
     * Operator-guided A/B matrix. Only the operator changes the presentation setting;
     * every capture is read-only and uses the same 20 s / 1 Hz KGSL sampling window.
     */
    private fun runGpuExperimentMatrix() {
        if (!gpuMatrixButton.isEnabled) return
        val stages = listOf(
            GpuExperimentStage(
                "A_BASELINE", "A — Present ON, штатный режим",
                "Оставьте текущие разрешение и частоту вывода. CV/GMC и источник не меняйте.",
                "reference",
            ),
            GpuExperimentStage(
                "B_PRESENT_30FPS", "B — Present ON, 30 fps",
                "Уменьшите только частоту обновления Present до 30 fps (если настройка доступна). Разрешение и CV не меняйте. Если настройка недоступна — пропустите этап.",
                "presentation cadence",
            ),
            GpuExperimentStage(
                "C_PRESENT_HALF_RES", "C — Present ON, половинное разрешение",
                "Верните штатную частоту Present и уменьшите только разрешение/scale вывода примерно вдвое (если настройка доступна). CV/GMC не меняйте. Если настройка недоступна — пропустите этап.",
                "presentation resolution",
            ),
            GpuExperimentStage(
                "D_PRESENT_OFF", "D — Present OFF (контроль)",
                "Отключите только Present, сохранив источник и CV/GMC. Это контроль полного отключения presentation branch, а не изолированная стоимость vkQueuePresentKHR.",
                "presentation branch disabled",
            ),
            GpuExperimentStage(
                "A2_BASELINE_REPEAT", "A2 — повтор исходного режима",
                "Верните штатный Present ON, исходные разрешение и частоту. Этот повтор выявит температурный/DVFS drift.",
                "repeatability",
            ),
        )
        gpuMatrixButton.isEnabled = false
        gpuLoadTestButton.isEnabled = false
        val results = JSONArray()
        appendLog("INFO", "GPU_EXPERIMENT_MATRIX started; stages=5; sampleWindow=20s; sampleHz=1; writeProbe=NOT_PERFORMED")
        AlertDialog.Builder(this)
            .setTitle("GPU experiment matrix")
            .setMessage("Один и тот же источник/сцена, адаптивный GMC без изменений. Между этапами меняйте только указанный параметр. Каждый этап: 20 секунд, 1 замер/с. Не меняйте частоты GPU, priority или queue routing.")
            .setPositiveButton("Начать") { _, _ ->
                runGpuExperimentStage(stages, 0, results)
            }
            .setNegativeButton("Отмена") { _, _ ->
                gpuMatrixButton.isEnabled = true
                gpuLoadTestButton.isEnabled = true
            }
            .setOnCancelListener {
                gpuMatrixButton.isEnabled = true
                gpuLoadTestButton.isEnabled = true
            }
            .show()
    }

    private fun runGpuExperimentStage(
        stages: List<GpuExperimentStage>,
        index: Int,
        results: JSONArray,
    ) {
        if (index >= stages.size || isFinishing || isDestroyed) {
            finishGpuExperimentMatrix(results, stages.size)
            return
        }
        val stage = stages[index]
        AlertDialog.Builder(this)
            .setTitle(stage.title)
            .setMessage(stage.setup + "\n\nПодготовьте режим, дождитесь стабильного потока и нажмите «Снять 20 с». Если режим недоступен, нажмите «Пропустить».")
            .setPositiveButton("Снять 20 с") { _, _ ->
                statusView.text = "GPU experiment ${index + 1}/${stages.size}: ${stage.id}"
                appendLog("INFO", "GPU_EXPERIMENT_STAGE_BEGIN | id=${stage.id};operatorConfirmed=true")
                gpuProbeExecutor.execute {
                    val samples = collectGpuLoadSamples(stage.id, 20)
                    val logTail = synchronized(logBuffer) { logBuffer.toString().takeLast(12000) }
                    val result = JSONObject().apply {
                        put("stage", stage.id)
                        put("title", stage.title)
                        put("expectedVariable", stage.expectedVariable)
                        put("operatorConfirmed", true)
                        put("sampleCount", samples.length())
                        put("samples", samples)
                        put("thermalStatusAtEnd", thermalName(currentThermalStatus()))
                        put("appLogTail", logTail)
                    }
                    results.put(result)
                    appendLog("INFO", "GPU_EXPERIMENT_STAGE_END | id=${stage.id};samples=${samples.length()}")
                    runOnUiThread { runGpuExperimentStage(stages, index + 1, results) }
                }
            }
            .setNeutralButton("Пропустить") { _, _ ->
                results.put(JSONObject().apply {
                    put("stage", stage.id)
                    put("title", stage.title)
                    put("skipped", true)
                    put("reason", "operator skipped or setting unavailable")
                })
                appendLog("WARN", "GPU_EXPERIMENT_STAGE_SKIPPED | id=${stage.id}")
                runGpuExperimentStage(stages, index + 1, results)
            }
            .setNegativeButton("Остановить") { _, _ ->
                finishGpuExperimentMatrix(results, stages.size)
            }
            .setOnCancelListener {
                finishGpuExperimentMatrix(results, stages.size)
            }
            .show()
    }

    private fun finishGpuExperimentMatrix(results: JSONArray, plannedStages: Int) {
        val report = JSONObject().apply {
            put("schema", 2)
            put("test", "GPU_PRESENT_DVFS_EXPERIMENT_MATRIX")
            put("device", Build.MODEL)
            put("plannedStages", plannedStages)
            put("completedOrSkippedStages", results.length())
            put("sampleIntervalMs", 1000)
            put("sampleWindowSeconds", 20)
            put("writeProbe", "NOT_PERFORMED_READ_ONLY")
            put("gmcCadencePolicy", "adaptive_unchanged")
            put("stages", results)
            put("queueFamilyIsolationExperiment", JSONObject()
                .put("id", "F_COMPUTE_FAMILY_1")
                .put("status", "ACTIVE_EXPERIMENTAL_ROUTE")
                .put("gmc", "qf0/queue0")
                .put("preparedYolo", "dedicated compute-only family/queue0")
                .put("bufferSharing", "CONCURRENT between qf0 and dedicated compute family")
                .put("fallback", "DISABLED_FAIL_CLOSED"))
            put("deferredExperiments", JSONArray().put(
                JSONObject().put("id", "E_GLOBAL_PRIORITY_HIGH")
                    .put("status", "requires dedicated Vulkan queue-create/query instrumentation build")
            ).put(
                JSONObject().put("id", "G_DVFS_FORCE_CLOCK")
                    .put("status", "not automated; no sysfs writes; separate explicit root safety experiment required")
            ))
        }.toString(2)
        prefs.edit().putString("last_gpu_experiment_matrix", report).apply()
        appendLog("INFO", "GPU_EXPERIMENT_MATRIX_REPORT | $report")
        AppFileLogger.log(this, "gpu_experiment_matrix",
            "stages=${results.length()};planned=$plannedStages;readOnly=true", "INFO")
        gpuMatrixButton.isEnabled = true
        gpuLoadTestButton.isEnabled = true
        statusView.text = "GPU experiment matrix сохранена: ${results.length()}/$plannedStages этапов"
    }

    private fun collectGpuLoadSamples(phase: String, seconds: Int): JSONArray {
        val samples = JSONArray()
        repeat(seconds) { index ->
            val raw = rootTelemetry.gpuLoadSample()
            val sample = runCatching { JSONObject(raw) }.getOrElse {
                JSONObject().put("sampleError", raw)
            }
            sample.put("phase", phase)
            sample.put("sampleIndex", index)
            sample.put("timestampEpochMs", System.currentTimeMillis())
            samples.put(sample)
            if (index + 1 < seconds) Thread.sleep(1000L)
        }
        return samples
    }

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
            appendLine("gpuLoadTest:")
            appendLine(prefs.getString("last_gpu_load_test", "not-run").orEmpty())
            appendLine("gpuExperimentMatrix:")
            appendLine(prefs.getString("last_gpu_experiment_matrix", "not-run").orEmpty())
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