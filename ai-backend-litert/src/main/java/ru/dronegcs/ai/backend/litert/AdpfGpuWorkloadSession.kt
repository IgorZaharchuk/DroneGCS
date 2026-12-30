package ru.dronegcs.ai.backend.litert

import android.content.Context
import android.os.Build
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
    private var reportCount = 0L
    private var skippedCount = 0L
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
     * Registers the inference caller with the hint session. CPU duration is
     * intentionally not reported until per-frame CPU wall-work spans can be
     * correlated; GPU wait time is never mislabelled as CPU work.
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
        status
    }

    fun reportFrame(
        frameStartUptimeNs: Long,
        frameEndUptimeNs: Long,
        gpuTimingForFrame: String,
    ): String = synchronized(lock) {
        val active = session ?: return status
        if (Build.VERSION.SDK_INT < 35) return status
        val totalNs = frameEndUptimeNs - frameStartUptimeNs
        if (frameStartUptimeNs <= 0L || totalNs <= 0L) {
            skippedCount++
            return "SKIPPED_INVALID_UPTIME_PERIOD"
        }
        val gpuNs = Regex("(?:^|;)gpuNs=([0-9]+)")
            .find(gpuTimingForFrame)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
        if (!gpuTimingForFrame.startsWith("GPU_TIMING_FRAME;") || gpuNs <= 0L) {
            skippedCount++
            return "SKIPPED_UNCORRELATED_GPU_TIMING;reason=$gpuTimingForFrame"
        }
        if (gpuNs > totalNs) {
            skippedCount++
            return "SKIPPED_GPU_EXCEEDS_WORK_PERIOD;gpuNs=$gpuNs;totalNs=$totalNs"
        }
        return try {
            val work = WorkDuration().apply {
                setWorkPeriodStartTimestampNanos(frameStartUptimeNs)
                setActualTotalDurationNanos(totalNs)
                setActualCpuDurationNanos(0L)
                setActualGpuDurationNanos(gpuNs)
            }
            active.reportActualWorkDuration(work)
            reportCount++
            "REPORTED;profile=EXPERIMENTAL_5MS;targetNs=$TARGET_WORK_DURATION_NS;" +
                "preferredUpdateRateNs=$preferredUpdateRateNs;totalNs=$totalNs;cpuNs=0;cpuCoverage=NOT_YET_MEASURED;" +
                "gpuNs=$gpuNs;gpuCoverage=GMC+YOLO_PER_FRAME_UNION;gpuTimingCorrelation=EXACT_FRAME_SEQUENCE;" +
                "reports=$reportCount;skipped=$skippedCount;workerTids=${threadIds.joinToString(",")};inferenceTid=$inferenceThreadId"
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
