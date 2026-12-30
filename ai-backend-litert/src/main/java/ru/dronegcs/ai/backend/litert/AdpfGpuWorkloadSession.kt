package ru.dronegcs.ai.backend.litert

import android.content.Context
import android.os.Build
import android.os.Debug
import android.os.PerformanceHintManager
import android.os.Process
import android.os.SystemClock
import android.os.WorkDuration

/**
 * Experimental ADPF workload session for the measured CV path.
 *
 * GPU duration covers only GMC + YOLO Vulkan timestamps. Present is not part
 * of this session yet and is explicitly reported as excluded.
 * CPU duration covers the detectPrepared caller plus explicitly measured
 * GMC, YOLO-preprocess and tracker executor work. Capture/copy CPU is excluded.
 */
internal class AdpfGpuWorkloadSession(context: Context) : AutoCloseable {
    companion object {
        const val TARGET_WORK_DURATION_NS = 5_000_000L // aggressive mechanism test; not product target
    }

    private val lock = Any()
    private val manager = if (Build.VERSION.SDK_INT >= 31) {
        context.getSystemService(PerformanceHintManager::class.java)
    } else null
    private var session: PerformanceHintManager.Session? = null
    private val threadIds = linkedSetOf<Int>()
    private var inferenceThreadAdded = false
    private var inferenceThreadId = 0
    private var inferenceCallerCpuStartNs = 0L
    private val preferredUpdateRateNs: Long
        get() = if (Build.VERSION.SDK_INT >= 31) {
            runCatching { manager?.getPreferredUpdateRateNanos() ?: 0L }.getOrDefault(0L)
        } else 0L

    @Volatile private var status = when {
        Build.VERSION.SDK_INT < 35 -> "UNSUPPORTED_API"
        manager == null -> "UNAVAILABLE_MANAGER"
        else -> "NOT_INITIALIZED"
    }

    fun initialize(workerThreadIds: IntArray): String = synchronized(lock) {
        if (Build.VERSION.SDK_INT < 35 || manager == null) return status
        threadIds.clear()
        workerThreadIds.filter { it > 0 }.forEach(threadIds::add)
        if (threadIds.isEmpty()) {
            status = "FAIL_NO_WORKER_THREADS"
            return status
        }
        val hintManager = manager ?: return status
        session = runCatching {
            hintManager.createHintSession(threadIds.toIntArray(), TARGET_WORK_DURATION_NS)
        }.getOrNull()
        status = if (session != null) "ACTIVE_EXPERIMENTAL_5MS" else "UNAVAILABLE_SESSION"
        status
    }

    /**
     * Called at the beginning of each detectPrepared invocation.
     * CPU time is sampled from this exact caller thread, never derived as
     * wall duration minus GPU duration.
     */
    fun includeCurrentInferenceThread(): String = synchronized(lock) {
        val active = session ?: return status
        if (Build.VERSION.SDK_INT < 34) return status
        val tid = Process.myTid()
        if (tid <= 0) return status
        if (!inferenceThreadAdded) {
            threadIds.add(tid)
            runCatching { active.setThreads(threadIds.toIntArray()) }
                .onSuccess {
                    inferenceThreadAdded = true
                    inferenceThreadId = tid
                }
                .onFailure { status = "THREAD_REGISTRATION_FAILED:${it.javaClass.simpleName}" }
        }
        if (inferenceThreadId == tid) {
            inferenceCallerCpuStartNs = runCatching { Debug.threadCpuTimeNanos() }.getOrDefault(0L)
        }
        status
    }

    fun reportFrame(
        frameStartElapsedNs: Long,
        frameEndElapsedNs: Long,
        gpuTiming: String,
        workerCpuNs: Long,
    ): String = synchronized(lock) {
        val active = session ?: return status
        if (Build.VERSION.SDK_INT < 35) return status
        val totalNs = (frameEndElapsedNs - frameStartElapsedNs).coerceAtLeast(0L)
        if (totalNs <= 0L) return "SKIPPED_INVALID_FRAME_DURATION"

        val gmcNs = parseGpuDurationNs(gpuTiming, "gmcGpuIntervalMs")
        val yoloNs = parseGpuDurationNs(gpuTiming, "yoloGpuIntervalMs")
        // Present is timestamped on its own queue, but the latest completed
        // present may belong to a different source frame. Keep it as telemetry;
        // do not mix it into this frame's ADPF WorkDuration GPU accounting.
        val presentGpuNs = parseGpuDurationNs(gpuTiming, "presentGpuIntervalMs")
        val measuredGpuNs = (gmcNs + yoloNs).coerceAtMost(totalNs)
        if (measuredGpuNs <= 0L) return "SKIPPED_GPU_TIMESTAMP_UNAVAILABLE"

        val cpuNowNs = runCatching { Debug.threadCpuTimeNanos() }.getOrDefault(0L)
        val inferenceCpuNs = if (inferenceCallerCpuStartNs > 0L && cpuNowNs >= inferenceCallerCpuStartNs) {
            cpuNowNs - inferenceCallerCpuStartNs
        } else 0L
        inferenceCallerCpuStartNs = 0L
        // Worker CPU is measured on the exact GMC, YOLO-preprocess and tracker
        // executor threads. Sum is capped to the work-period wall duration because
        // WorkDuration CPU duration must remain bounded by the reported period.
        val measuredCpuNs = (inferenceCpuNs + workerCpuNs.coerceAtLeast(0L)).coerceAtMost(totalNs)

        return try {
            val nowUptimeNs = SystemClock.uptimeNanos()
            val work = WorkDuration().apply {
                setWorkPeriodStartTimestampNanos((nowUptimeNs - totalNs).coerceAtLeast(1L))
                setActualTotalDurationNanos(totalNs)
                setActualCpuDurationNanos(measuredCpuNs)
                setActualGpuDurationNanos(measuredGpuNs)
            }
            active.reportActualWorkDuration(work)
            "REPORTED;profile=EXPERIMENTAL_5MS;targetNs=$TARGET_WORK_DURATION_NS;" +
                "preferredUpdateRateNs=$preferredUpdateRateNs;totalNs=$totalNs;" +
                "gpuNs=$measuredGpuNs;gpuCoverage=GMC+YOLO_VULKAN_ONLY;presentGpuNs=$presentGpuNs;presentGpu=TELEMETRY_ONLY_FRAME_NOT_CORRELATED;" +
                "cpuNs=$measuredCpuNs;cpuCoverage=INFERENCE_CALLER+GMC+YOLO_PREPROCESS+TRACKER_WORKERS;" +
                "captureCopyCpu=NOT_INCLUDED;workerCpuNs=$workerCpuNs;workerTids=${threadIds.joinToString(",")};inferenceTid=$inferenceThreadId"
        } catch (error: Throwable) {
            status = "REPORT_FAILED:${error.javaClass.simpleName}"
            status
        }
    }

    fun status(): String = status

    private fun parseGpuDurationNs(trace: String, key: String): Long {
        val value = Regex("(?:^|;)$key=([0-9]+(?:\\.[0-9]+)?)")
            .find(trace)?.groupValues?.getOrNull(1)?.toDoubleOrNull() ?: return 0L
        if (!value.isFinite() || value <= 0.0) return 0L
        return (value * 1_000_000.0).toLong().coerceAtLeast(0L)
    }

    override fun close() {
        synchronized(lock) {
            runCatching { session?.close() }
            session = null
            status = "CLOSED"
        }
    }
}
