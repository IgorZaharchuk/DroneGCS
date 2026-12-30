package ru.dronegcs.ai.backend.litert

import android.content.Context
import android.os.Build
import android.os.PerformanceHintManager
import android.os.Process
import android.os.SystemClock
import android.os.WorkDuration

/**
 * ADPF workload session for the Vulkan CV stages.
 * Reports measured GPU execution time from calibrated Vulkan timestamps.
 * CPU time is explicitly reported as unmeasured (zero).
 */
internal class AdpfGpuWorkloadSession(context: Context) : AutoCloseable {
    companion object {
        const val TARGET_WORK_DURATION_NS = 13_333_333L // 60 Hz with 20% headroom
    }

    private val lock = Any()
    private val manager = if (Build.VERSION.SDK_INT >= 31) {
        context.getSystemService(PerformanceHintManager::class.java)
    } else null
    private var session: PerformanceHintManager.Session? = null
    private val threadIds = linkedSetOf<Int>()
    private var inferenceThreadAdded = false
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
        session = runCatching {
            manager.createHintSession(threadIds.toIntArray(), TARGET_WORK_DURATION_NS)
        }.getOrNull()
        status = if (session != null) "ACTIVE_GPU_WORK_DURATION" else "UNAVAILABLE_SESSION"
        status
    }

    fun includeCurrentInferenceThread(): String = synchronized(lock) {
        if (session == null || inferenceThreadAdded || Build.VERSION.SDK_INT < 34) return status
        val tid = Process.myTid()
        if (tid <= 0) return status
        threadIds.add(tid)
        runCatching { session?.setThreads(threadIds.toIntArray()) }
            .onSuccess { inferenceThreadAdded = true }
            .onFailure { status = "THREAD_REGISTRATION_FAILED:${it.javaClass.simpleName}" }
        status
    }

    fun reportFrame(
        frameStartElapsedNs: Long,
        frameEndElapsedNs: Long,
        gpuTiming: String,
    ): String = synchronized(lock) {
        val active = session ?: return status
        if (Build.VERSION.SDK_INT < 35) return status
        val totalNs = (frameEndElapsedNs - frameStartElapsedNs).coerceAtLeast(0L)
        if (totalNs <= 0L) return "SKIPPED_INVALID_FRAME_DURATION"

        val gmcNs = parseGpuDurationNs(gpuTiming, "gmcGpuIntervalMs")
        val yoloNs = parseGpuDurationNs(gpuTiming, "yoloGpuIntervalMs")
        val measuredGpuNs = (gmcNs + yoloNs).coerceAtMost(totalNs)
        if (measuredGpuNs <= 0L) return "SKIPPED_GPU_TIMESTAMP_UNAVAILABLE"

        return try {
            val nowUptimeNs = SystemClock.uptimeNanos()
            val work = WorkDuration().apply {
                setWorkPeriodStartTimestampNanos((nowUptimeNs - totalNs).coerceAtLeast(1L))
                setActualTotalDurationNanos(totalNs)
                setActualCpuDurationNanos(0L)
                setActualGpuDurationNanos(measuredGpuNs)
            }
            active.reportActualWorkDuration(work)
            "REPORTED;targetNs=$TARGET_WORK_DURATION_NS;totalNs=$totalNs;gpuNs=$measuredGpuNs;cpuNs=unmeasured"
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
