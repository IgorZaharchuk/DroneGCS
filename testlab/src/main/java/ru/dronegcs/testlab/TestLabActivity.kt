package ru.dronegcs.testlab

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class TestLabActivity : Activity() {
    private val executor = Executors.newSingleThreadExecutor()
    private val stopRequested = AtomicBoolean(false)
    private lateinit var logView: TextView
    private lateinit var statusView: TextView
    private lateinit var runAllButton: Button
    private val prefs by lazy { getSharedPreferences("test_lab", Context.MODE_PRIVATE) }
    private val logBuffer = StringBuilder()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        restoreLog()
        buildUi()
        appendLog("INFO", "DroneGCS Test Lab started; appVersion=0.1.0-testlab; device=${Build.MODEL}")
        appendLog("INFO", "Tests available: ${TestCatalog.tests.size}")
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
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
        root.addView(title)
        root.addView(statusView)

        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        runAllButton = button("Запустить все") { runTests(TestCatalog.tests) }
        actions.addView(runAllButton, weightedParams())
        actions.addView(button("Стоп") { stopRequested.set(true); appendLog("WARN", "Stop requested") }, weightedParams())
        actions.addView(button("Camera FPS") { startActivity(Intent(this, CameraFpsDiagnosticActivity::class.java)) }, weightedParams())
        root.addView(actions)

        val copyActions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        copyActions.addView(button("Копировать лог") { copyToClipboard("DroneGCS Test Lab log", logBuffer.toString()) }, weightedParams())
        copyActions.addView(button("Копировать отчёт") { copyToClipboard("DroneGCS Test Lab report", buildReport()) }, weightedParams())
        root.addView(copyActions)

        val testsHeader = TextView(this).apply {
            text = "Проверки"
            textSize = 18f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, dp(12), 0, dp(6))
        }
        root.addView(testsHeader)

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
            row.addView(button("▶") { runTests(listOf(test)) })
            testList.addView(row)
        }
        val listScroll = ScrollView(this).apply { addView(testList) }
        root.addView(listScroll, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
        ))

        val logHeader = TextView(this).apply {
            text = "Журнал"
            textSize = 18f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, dp(10), 0, dp(4))
        }
        root.addView(logHeader)
        logView = TextView(this).apply {
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            text = logBuffer.toString()
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        val logScroll = ScrollView(this).apply { addView(logView) }
        root.addView(logScroll, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(170)
        ))
        setContentView(root)
    }

    private fun runTests(tests: List<LabTest>) {
        if (statusView.text == "Выполняется…") return
        stopRequested.set(false)
        runAllButton.isEnabled = false
        statusView.text = "Выполняется…"
        executor.execute {
            val outcomes = mutableListOf<String>()
            tests.forEach { test ->
                if (stopRequested.get()) return@forEach
                val thermal = currentThermalStatus()
                if (thermal >= 3 && test.id in setOf("jni-repeat", "large-shape")) {
                    val message = "${test.id}: SKIP — thermal status ${thermalName(thermal)}"
                    outcomes += message
                    appendLog("WARN", message)
                    return@forEach
                }
                appendLog("INFO", "START ${test.id} — ${test.description}")
                val outcome = try {
                    test.run(this) { stopRequested.get() }
                } catch (error: Throwable) {
                    TestOutcome(TestStatus.FAIL, "${error.javaClass.simpleName}: ${error.message}")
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
            }
            val report = buildReport(outcomes)
            prefs.edit().putString("last_report", report).apply()
            runOnUiThread {
                statusView.text = if (stopRequested.get()) "Остановлено" else "Завершено: ${outcomes.size} проверок"
                runAllButton.isEnabled = true
            }
        }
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
            logBuffer.append(stamp).append(' ').append(level).append("  ").append(message).append('\n')
            if (logBuffer.length > 100_000) logBuffer.delete(0, logBuffer.length - 100_000)
            prefs.edit().putString("log", logBuffer.toString()).apply()
        }
        if (::logView.isInitialized) runOnUiThread { logView.text = logBuffer.toString() }
    }

    private fun restoreLog() {
        logBuffer.append(prefs.getString("log", "").orEmpty())
    }

    private fun buildReport(outcomes: List<String> = emptyList()): String {
        val previous = prefs.getString("last_report", "").orEmpty()
        val body = if (outcomes.isNotEmpty()) outcomes.joinToString("\n") else previous
        return buildString {
            appendLine("DroneGCS Test Lab report")
            appendLine("appVersion=0.1.0-testlab")
            appendLine("device=${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine("android=${Build.VERSION.RELEASE} API ${Build.VERSION.SDK_INT}")
            appendLine("abis=${Build.SUPPORTED_ABIS.joinToString()}")
            appendLine("cpuCores=${Runtime.getRuntime().availableProcessors()}")
            appendLine("thermal=${thermalName(currentThermalStatus())}")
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
        stopRequested.set(true)
        executor.shutdownNow()
        super.onDestroy()
    }
}