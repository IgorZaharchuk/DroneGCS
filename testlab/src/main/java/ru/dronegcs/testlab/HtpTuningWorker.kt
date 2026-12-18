package ru.dronegcs.testlab

import android.app.ActivityManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.os.Process
import android.os.SystemClock
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors

/** Disposable process boundary around native HTP compilation and inference. */
internal object HtpTuningIsolatedRunner {
    internal const val EXTRA_RUN_ID = "ru.dronegcs.testlab.extra.HTP_RUN_ID"
    internal const val EXTRA_MODE = "ru.dronegcs.testlab.extra.HTP_MODE"
    private const val POLL_INTERVAL_MS = 500L

    fun run(context: Context, shouldStop: () -> Boolean, mode: String = "tuning"): TestOutcome {
        val runId = UUID.randomUUID().toString()
        val runDir = File(context.cacheDir, "htp-worker-$runId").apply { mkdirs() }
        val progressFile = File(runDir, "progress.json")
        val resultFile = File(runDir, "result.json")
        val startedAt = SystemClock.elapsedRealtime()
        var lastProgressAt = startedAt
        var lastProgressStamp = -1L
        var lastStage = "Запуск HTP worker"
        var lastDetail = "Запуск изолированного процесса"
        TestLabProgress.report(lastStage, lastDetail, 0, 1)

        try {
            context.startService(
                Intent(context, HtpTuningWorkerService::class.java)
                    .putExtra(EXTRA_RUN_ID, runId)
                    .putExtra(EXTRA_MODE, mode)
            )
        } catch (error: Throwable) {
            runDir.deleteRecursively()
            return TestOutcome(TestStatus.FAIL, "Не удалось запустить HTP worker: ${error.javaClass.simpleName}: ${error.message}")
        }

        while (true) {
            if (shouldStop()) {
                terminateWorker(context, runDir)
                runDir.deleteRecursively()
                return TestOutcome(TestStatus.SKIP, "Остановлено пользователем; HTP worker принудительно завершён")
            }

            readJson(progressFile)?.let { progress ->
                val stamp = progress.optLong("updatedAtMs", -1L)
                if (stamp > lastProgressStamp) {
                    lastProgressStamp = stamp
                    lastProgressAt = SystemClock.elapsedRealtime()
                    lastStage = progress.optString("stage", lastStage)
                    lastDetail = progress.optString("detail", lastDetail)
                    TestLabProgress.report(
                        lastStage, lastDetail,
                        progress.optInt("profileIndex", 0), progress.optInt("profileCount", 1),
                        progress.optInt("frameIndex", 0), progress.optInt("frameCount", 0),
                    )
                }
            }

            readJson(resultFile)?.let { result ->
                val status = runCatching { TestStatus.valueOf(result.optString("status")) }
                    .getOrDefault(TestStatus.FAIL)
                val details = result.optString("details", "HTP worker завершился без отчёта")
                runDir.deleteRecursively()
                return TestOutcome(status, details)
            }

            val now = SystemClock.elapsedRealtime()
            val stageTimeoutMs = when {
                lastStage.contains("Компиляция HTP") -> 12 * 60 * 1000L
                lastStage.contains("Прогрев HTP") || lastStage.contains("Измерение HTP") -> 90 * 1000L
                else -> 3 * 60 * 1000L
            }
            if (now - lastProgressAt >= stageTimeoutMs) {
                val stalledFor = (now - lastProgressAt) / 1000L
                terminateWorker(context, runDir)
                runDir.deleteRecursively()
                return TestOutcome(
                    TestStatus.SKIP,
                    "Watchdog завершил HTP worker: нет обновлений прогресса ${stalledFor}с; последний этап=${lastStage}; ${lastDetail}",
                )
            }
            if (now - startedAt > 30_000L && now - lastProgressAt > 10_000L && isWorkerDefinitelyGone(context)) {
                runDir.deleteRecursively()
                return TestOutcome(TestStatus.FAIL, "HTP worker process exited unexpectedly; lastStage=$lastStage; $lastDetail")
            }
            SystemClock.sleep(POLL_INTERVAL_MS)
        }
    }

    private fun readJson(file: File): JSONObject? = runCatching {
        if (file.isFile) JSONObject(file.readText()) else null
    }.getOrNull()

    private fun isWorkerDefinitelyGone(context: Context): Boolean {
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val processes = manager.runningAppProcesses ?: return false
        return processes.none { it.processName == "${context.packageName}:htpworker" }
    }

    private fun terminateWorker(context: Context, runDir: File) {
        runCatching { context.stopService(Intent(context, HtpTuningWorkerService::class.java)) }
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val matchingPids = manager.runningAppProcesses
            ?.filter { it.processName == "${context.packageName}:htpworker" }
            ?.map { it.pid }
            .orEmpty()
        if (matchingPids.isNotEmpty()) {
            matchingPids.forEach { Process.killProcess(it) }
            return
        }
        val pid = runCatching { File(runDir, "worker.pid").readText().trim().toInt() }.getOrNull() ?: return
        val processName = runCatching { File("/proc/$pid/cmdline").readText().substringBefore('\u0000') }.getOrNull()
        if (processName == "${context.packageName}:htpworker") Process.killProcess(pid)
    }

    internal fun runDirectory(context: Context, runId: String) =
        File(context.cacheDir, "htp-worker-$runId")
}

internal class HtpTuningWorkerService : Service() {
    private val executor = Executors.newSingleThreadExecutor()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val runId = intent?.getStringExtra(HtpTuningIsolatedRunner.EXTRA_RUN_ID)
        if (runId.isNullOrBlank()) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val mode = intent?.getStringExtra(HtpTuningIsolatedRunner.EXTRA_MODE) ?: "tuning"
        executor.execute {
            val runDir = HtpTuningIsolatedRunner.runDirectory(this, runId).apply { mkdirs() }
            val progressFile = File(runDir, "progress.json")
            val resultFile = File(runDir, "result.json")
            File(runDir, "worker.pid").writeText(Process.myPid().toString())
            TestLabProgress.attach { snapshot ->
                writeJson(progressFile, JSONObject().apply {
                    put("stage", snapshot.stage)
                    put("detail", snapshot.detail)
                    put("profileIndex", snapshot.profileIndex)
                    put("profileCount", snapshot.profileCount)
                    put("frameIndex", snapshot.frameIndex)
                    put("frameCount", snapshot.frameCount)
                    put("updatedAtMs", snapshot.updatedAtMs)
                })
            }
            val outcome = try {
                when (mode) {
                    "production-fast-rpc" -> HtpProductionProfileBenchmark.run(this) { false }
                    "tuning" -> HtpTuningBenchmark.run(this) { false }
                    else -> TestOutcome(TestStatus.FAIL, "Unknown HTP worker mode: $mode")
                }
            } catch (error: Throwable) {
                TestOutcome(TestStatus.FAIL, "${error.javaClass.simpleName}: ${error.message}")
            } finally {
                TestLabProgress.attach(null)
            }
            writeJson(resultFile, JSONObject().apply {
                put("status", outcome.status.name)
                put("details", outcome.details)
            })
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        executor.shutdownNow()
        super.onDestroy()
    }

    private fun writeJson(file: File, json: JSONObject) {
        runCatching {
            val temporary = File(file.parentFile, "${file.name}.tmp")
            temporary.writeText(json.toString())
            if (file.exists()) file.delete()
            check(temporary.renameTo(file)) { "Unable to publish worker state" }
        }
    }
}
