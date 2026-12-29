package ru.dronegcs.testlab

import ru.dronegcs.AppFileLogger

import android.app.Activity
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
import android.provider.MediaStore
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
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

internal object TestLabProgress {
    data class Snapshot(
        val stage: String,
        val detail: String,
        val profileIndex: Int,
        val profileCount: Int,
        val frameIndex: Int,
        val frameCount: Int,
        val updatedAtMs: Long,
    )

    @Volatile private var listener: ((Snapshot) -> Unit)? = null

    fun attach(callback: ((Snapshot) -> Unit)?) {
        listener = callback
    }

    fun report(
        stage: String,
        detail: String,
        profileIndex: Int,
        profileCount: Int,
        frameIndex: Int = 0,
        frameCount: Int = 0,
    ) {
        listener?.invoke(
            Snapshot(stage, detail, profileIndex, profileCount, frameIndex, frameCount, SystemClock.elapsedRealtime()),
        )
    }
}

class TestLabActivity : Activity() {
    companion object { private const val REQUEST_VIDEO_FILE = 4201 }
    private val executor = Executors.newSingleThreadExecutor()
    private val stopRequested = AtomicBoolean(false)
    private val pauseRequested = AtomicBoolean(false)
    private val skipRequested = AtomicBoolean(false)
    private lateinit var logView: TextView
    private lateinit var statusView: TextView
    private lateinit var runAllButton: Button
    private lateinit var pauseButton: Button
    private lateinit var resumeButton: Button
    private lateinit var skipButton: Button
    private lateinit var progressView: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var telemetryView: TextView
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
    private val progressHandler = Handler(Looper.getMainLooper())
    @Volatile private var lastProgressAtMs = 0L
    @Volatile private var stageStartedAtMs = 0L
    @Volatile private var currentStage = "Ожидание"
    @Volatile private var currentProgressDetail = ""
    private val progressTicker = object : Runnable {
        override fun run() {
            if (statusView.text == "Выполняется…") {
                val now = SystemClock.elapsedRealtime()
                val stageSeconds = if (stageStartedAtMs == 0L) 0L else (now - stageStartedAtMs) / 1000L
                val quietSeconds = if (lastProgressAtMs == 0L) 0L else (now - lastProgressAtMs) / 1000L
                progressView.text = if (quietSeconds >= 90L) {
                    "$currentStage · $currentProgressDetail\nЭтап длится ${formatDuration(stageSeconds)}\nНет обновлений ${formatDuration(quietSeconds)} — возможна длительная компиляция или зависание"
                } else {
                    "$currentStage · $currentProgressDetail\nЭтап длится ${formatDuration(stageSeconds)} · обновление ${quietSeconds} с назад"
                }
                progressHandler.postDelayed(this, 1000L)
            }
        }
    }
    private val prefs by lazy { getSharedPreferences("test_lab", Context.MODE_PRIVATE) }
    private val logBuffer = StringBuilder()
    private val archiveBusy = AtomicBoolean(false)
    private val archiveExecutor = Executors.newSingleThreadExecutor()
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
        appendLog("INFO", "Tests available: ${TestCatalog.tests.size}")
        resumeButton.isEnabled = loadCheckpoint() != null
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
            text = "Готов к запуску"
            textSize = 13f
            setPadding(0, dp(6), 0, dp(10))
        }
        content.addView(title)
        content.addView(statusView)

        progressView = TextView(this).apply {
            text = "Прогресс появится после запуска теста"
            textSize = 12f
            setPadding(0, dp(4), 0, dp(4))
        }
        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            progress = 0
        }
        content.addView(progressView)
        content.addView(progressBar, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(8)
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

        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        runAllButton = button("Запустить все") { runTests(TestCatalog.tests) }
        pauseButton = button("Пауза") {
            if (statusView.text == "Выполняется…") {
                pauseRequested.set(true)
                appendLog("WARN", "Pause requested; current native operation will finish before checkpoint")
                pauseButton.isEnabled = false
            }
        }
        actions.addView(runAllButton, weightedParams())
        actions.addView(pauseButton, weightedParams())
        actions.addView(button("Стоп") {
            stopRequested.set(true)
            clearCheckpoint()
            appendLog("WARN", "Stop requested; saved resume point cleared")
        }, weightedParams())
        content.addView(actions)

        skipButton = button("Продолжить со следующего теста") {
            if (statusView.text == "Выполняется…") {
                skipRequested.set(true)
                skipButton.isEnabled = false
                appendLog("WARN", "Skip requested; current test will be cancelled and next test started")
            }
        }.apply { isEnabled = false }
        content.addView(skipButton, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ))

        resumeButton = button("Возобновить сохранённые тесты") {
            val checkpoint = loadCheckpoint()
            if (checkpoint != null) runTests(emptyList(), checkpoint)
        }.apply { isEnabled = false }
        content.addView(resumeButton, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ))

        val copyActions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        copyActions.addView(button("Копировать лог") { copyToClipboard("DroneGCS Test Lab log", logBuffer.toString()) }, weightedParams())
        copyActions.addView(button("Копировать отчёт") { copyToClipboard("DroneGCS Test Lab report", buildReport()) }, weightedParams())
        content.addView(copyActions)
        val archiveActions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        archiveActions.addView(button("Сохранить ZIP в Downloads") { exportArchive(shareAfterSave = false) }, weightedParams())
        archiveActions.addView(button("Отправить ZIP") { exportArchive(shareAfterSave = true) }, weightedParams())
        content.addView(archiveActions)

        content.addView(button("Выбрать видеофайл · полный AI-конвейер") {
            val picker = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "video/*"
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
            }
            startActivityForResult(picker, REQUEST_VIDEO_FILE)
        })

        val testsHeader = TextView(this).apply {
            text = "Проверки"
            textSize = 18f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, dp(12), 0, dp(6))
        }
        content.addView(testsHeader)

        val testList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        TestCatalog.tests.forEach { test ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(4), 0, dp(4))
            }
            val description = TextView(this).apply {
                text = "${test.category} · ${test.description}"
                textSize = 13f
            }
            row.addView(description, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            val runButton = button(if (test.id == "rootcore-capability-audit") "RootCore · Запустить" else "Запустить") {
                runTests(listOf(test))
            }
            row.addView(runButton)
            testList.addView(row)
        }
        content.addView(testList, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ))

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
        val logScroll = ScrollView(this).apply { addView(logView) }
        content.addView(logScroll, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(170)
        ))
        val pageScroll = ScrollView(this).apply {
            isFillViewport = true
            addView(content)
        }
        setContentView(pageScroll)
    }

    private data class RunCheckpoint(
        val testIds: List<String>,
        val nextIndex: Int,
        val completedOutcomes: List<String>,
    )

    private fun runTests(tests: List<LabTest>, resume: RunCheckpoint? = null) {
        if (statusView.text == "Выполняется…") return
        val selected = if (resume != null) {
            resume.testIds.mapNotNull { id -> TestCatalog.tests.firstOrNull { it.id == id } }
        } else tests
        if (selected.isEmpty()) return
        stopRequested.set(false)
        pauseRequested.set(false)
        skipRequested.set(false)
        runAllButton.isEnabled = false
        pauseButton.isEnabled = true
        skipButton.isEnabled = true
        resumeButton.isEnabled = false
        statusView.text = "Выполняется…"
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        currentStage = if (resume == null) "Запуск" else "Возобновление"
        stageStartedAtMs = SystemClock.elapsedRealtime()
        lastProgressAtMs = stageStartedAtMs
        progressView.text = if (resume == null) "Запуск тестов…" else "Восстановление с теста ${resume.nextIndex + 1}"
        progressBar.progress = 0
        TestLabProgress.attach { snapshot ->
            runOnUiThread { renderProgress(snapshot) }
        }
        progressHandler.removeCallbacks(progressTicker)
        progressHandler.post(progressTicker)
        executor.execute {
            val outcomes = resume?.completedOutcomes?.toMutableList() ?: mutableListOf()
            var nextIndex = (resume?.nextIndex ?: 0).coerceIn(0, selected.size)
            saveCheckpoint(selected.map { it.id }, nextIndex, outcomes)
            while (nextIndex < selected.size) {
                if (stopRequested.get() || pauseRequested.get()) break
                val test = selected[nextIndex]
                if (skipRequested.getAndSet(false)) {
                    val skipped = "${test.id}: SKIP_USER — пропущен пользователем до запуска"
                    outcomes += skipped
                    appendLog("WARN", skipped)
                    nextIndex++
                    saveCheckpoint(selected.map { it.id }, nextIndex, outcomes)
                    runOnUiThread {
                        if (statusView.text == "Выполняется…") skipButton.isEnabled = true
                    }
                    continue
                }
                saveCheckpoint(selected.map { it.id }, nextIndex, outcomes)
                appendLog("INFO", "START ${test.id} — ${test.description}")
                val outcome = try {
                    test.run(this) { stopRequested.get() || pauseRequested.get() || skipRequested.get() }
                } catch (error: Throwable) {
                    TestOutcome(TestStatus.FAIL, "${error.javaClass.simpleName}: ${error.message}")
                }
                if (stopRequested.get()) break
                if (skipRequested.getAndSet(false)) {
                    val skipped = "${test.id}: SKIP_USER — пропущен пользователем; следующий тест запущен"
                    outcomes += skipped
                    appendLog("WARN", skipped)
                    nextIndex++
                    saveCheckpoint(selected.map { it.id }, nextIndex, outcomes)
                    runOnUiThread {
                        if (statusView.text == "Выполняется…") skipButton.isEnabled = true
                    }
                    continue
                }
                if (pauseRequested.get() && outcome.status == TestStatus.SKIP) {
                    appendLog("WARN", "PAUSED at ${test.id}; current test will resume from its safe restart point")
                    saveCheckpoint(selected.map { it.id }, nextIndex, outcomes)
                    break
                }
                val line = "${test.id}: ${outcome.status} — ${outcome.details}"
                outcomes += line
                appendLog(
                    when (outcome.status) {
                        TestStatus.PASS -> "INFO"
                        TestStatus.SKIP -> "WARN"
                        TestStatus.FAIL -> "ERROR"
                    },
                    line,
                )
                if (outcome.status != TestStatus.PASS) {
                    // A failed/skipped test remains the resume point so it can be retried
                    // after inspecting the report or allowing the device to cool down.
                    saveCheckpoint(selected.map { it.id }, nextIndex, outcomes)
                    break
                }
                nextIndex++
                saveCheckpoint(selected.map { it.id }, nextIndex, outcomes)
                if (pauseRequested.get()) break
            }
            val paused = pauseRequested.get() && !stopRequested.get()
            val stopped = stopRequested.get()
            val incomplete = !stopped && nextIndex < selected.size
            val report = buildReport(outcomes)
            prefs.edit().putString("last_report", report).apply()
            TestLabProgress.attach(null)
            runOnUiThread {
                progressHandler.removeCallbacks(progressTicker)
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                when {
                    stopped -> {
                        clearCheckpoint()
                        statusView.text = "Остановлено"
                        progressView.text = "Выполнение остановлено; точка возобновления удалена"
                    }
                    paused -> {
                        saveCheckpoint(selected.map { it.id }, nextIndex, outcomes)
                        statusView.text = "Пауза сохранена"
                        progressView.text = "Можно закрыть Test Lab и продолжить позже с сохранённой точки"
                    }
                    incomplete -> {
                        saveCheckpoint(selected.map { it.id }, nextIndex, outcomes)
                        statusView.text = "Остановка на незавершённом тесте"
                        progressView.text = "Последний тест не прошёл или был пропущен; точка сохранена для повтора"
                    }
                    else -> {
                        clearCheckpoint()
                        statusView.text = "Завершено: ${outcomes.size} результатов"
                        progressView.text = "Все выбранные проверки завершены"
                    }
                }
                runAllButton.isEnabled = true
                pauseButton.isEnabled = false
                skipButton.isEnabled = false
                resumeButton.isEnabled = !stopped && loadCheckpoint() != null
            }
        }
    }

    private fun saveCheckpoint(testIds: List<String>, nextIndex: Int, outcomes: List<String>) {
        val json = JSONObject().apply {
            put("schema", 1)
            put("appVersion", BuildConfig.VERSION_NAME)
            put("gitSha", BuildConfig.GIT_SHA)
            put("device", Build.MODEL)
            put("testIds", JSONArray(testIds))
            put("nextIndex", nextIndex)
            put("completedOutcomes", JSONArray(outcomes))
            put("updatedAt", System.currentTimeMillis())
        }
        prefs.edit().putString("run_checkpoint", json.toString()).commit()
    }

    private fun loadCheckpoint(): RunCheckpoint? = runCatching {
        val raw = prefs.getString("run_checkpoint", null) ?: return null
        val json = JSONObject(raw)
        if (json.optInt("schema") != 1 ||
            json.optString("appVersion") != BuildConfig.VERSION_NAME ||
            json.optString("gitSha") != BuildConfig.GIT_SHA ||
            json.optString("device") != Build.MODEL
        ) {
            clearCheckpoint()
            return null
        }
        val idsJson = json.getJSONArray("testIds")
        val ids = (0 until idsJson.length()).map { idsJson.getString(it) }
        val outcomesJson = json.optJSONArray("completedOutcomes") ?: JSONArray()
        val outcomes = (0 until outcomesJson.length()).map { outcomesJson.getString(it) }
        val index = json.optInt("nextIndex", -1)
        if (ids.isEmpty() || index !in 0..ids.size || ids.any { id -> TestCatalog.tests.none { it.id == id } }) {
            clearCheckpoint()
            return null
        }
        RunCheckpoint(ids, index, outcomes)
    }.getOrNull()

    private fun clearCheckpoint() {
        prefs.edit().remove("run_checkpoint").commit()
    }

    private fun renderProgress(snapshot: TestLabProgress.Snapshot) {
        lastProgressAtMs = snapshot.updatedAtMs
        currentProgressDetail = snapshot.detail
        if (currentStage != snapshot.stage) {
            currentStage = snapshot.stage
            stageStartedAtMs = snapshot.updatedAtMs
        }
        val profileProgress = if (snapshot.frameCount > 0) {
            snapshot.frameIndex.toFloat() / snapshot.frameCount
        } else 0f
        val overall = ((snapshot.profileIndex + profileProgress) / snapshot.profileCount.coerceAtLeast(1))
            .coerceIn(0f, 1f)
        progressBar.progress = (overall * progressBar.max).toInt()
        val frameText = if (snapshot.frameCount > 0) {
            " · кадры ${snapshot.frameIndex}/${snapshot.frameCount}"
        } else ""
        progressView.text = "${snapshot.stage}\n${snapshot.detail}$frameText"
    }

    private fun formatDuration(seconds: Long): String =
        if (seconds >= 3600) "${seconds / 3600}ч ${(seconds % 3600) / 60}м"
        else if (seconds >= 60) "${seconds / 60}м ${seconds % 60}с"
        else "${seconds}с"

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
        appendLog("INFO", "Selected video source: scheme=${uri.scheme}; name=${uri.lastPathSegment}")
        AppFileLogger.log(this, "video_file_selected", "uri_scheme=${uri.scheme}; source=${uri.lastPathSegment}")
        startActivity(Intent(this, ru.dronegcs.CameraAiTestActivity::class.java)
            .setData(uri)
            .putExtra(ru.dronegcs.CameraAiTestActivity.EXTRA_CADENCE_COMPARISON, true)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
    }
    override fun onDestroy() {
        stopRequested.set(true)
        TestLabProgress.attach(null)
        progressHandler.removeCallbacks(progressTicker)
        telemetryHandler.removeCallbacks(telemetryTicker)
        if (::rootTelemetry.isInitialized) rootTelemetry.close()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        executor.shutdownNow()
        archiveExecutor.shutdownNow()
        super.onDestroy()
    }
}