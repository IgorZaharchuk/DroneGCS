package ru.dronegcs.ai.backend.litert

import android.content.Context
import android.os.Build
import android.os.PerformanceHintManager
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.os.WorkDuration
import ru.dronegcs.ai.core.AdaptivePerformanceDecision
import ru.dronegcs.ai.core.AdaptiveWorkloadController
import ru.dronegcs.ai.core.AdaptiveWorkloadSample

/**
 * One ADPF session coordinated by one manager. Workload statistics remain separate;
 * only the selected target is shared with Android's performance hint session.
 */
internal class AdaptivePerformanceManager(context: Context) : AutoCloseable {
    private val lock = Any()
    private val controller = AdaptiveWorkloadController(
        profiles = AdaptiveWorkloadController.currentBuildProfiles(),
    )
    private val powerManager = if (Build.VERSION.SDK_INT >= 29) {
        context.getSystemService(PowerManager::class.java)
    } else null
    private val manager = if (Build.VERSION.SDK_INT >= 31) {
        context.getSystemService(PerformanceHintManager::class.java)
    } else null
    private var session: PerformanceHintManager.Session? = null
    private val threadIds = linkedSetOf<Int>()
    private var inferenceThreadAdded = false
    private var inferenceThreadId = 0
    private var reportCount = 0L
    private var skippedCount = 0L
    private var lastTargetWorkDurationNs = 0L
    private val preferredUpdateRateNs: Long
        get() = if (Build.VERSION.SDK_INT >= 31) {
            runCatching { manager?.getPreferredUpdateRateNanos() ?: 0L }.getOrDefault(0L)
        } else 0L

    @Volatile private var status = when {
        Build.VERSION.SDK_INT < 31 -> "UNSUPPORTED_API"
        manager == null -> "UNAVAILABLE_MANAGER"
        else -> "NOT_INITIALIZED"
    }

    fun initialize(workerThreadIds: IntArray): String = synchronized(lock) {
        if (Build.VERSION.SDK_INT < 31 || manager == null) return status
        threadIds.clear()
        workerThreadIds.filter { it > 0 }.forEach(threadIds::add)
        if (threadIds.isEmpty()) {
            status = "FAIL_NO_WORKER_THREADS"
            return status
        }
        val initialTargetNs = controller.snapshot(SystemClock.uptimeNanos(), currentThermalStatus()).targetWorkDurationNs
        session = runCatching {
            manager?.createHintSession(threadIds.toIntArray(), initialTargetNs)
        }.getOrNull()
        lastTargetWorkDurationNs = initialTargetNs
        status = if (session != null) "ACTIVE_UNIFIED_APM" else "UNAVAILABLE_SESSION"
        status
    }

    /** Registers the inference caller with the same session; no second controller/session is created. */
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

    /**
     * Reports measured processing duration to ADPF. frameAge is fed only to the
     * urgency/backlog policy; it is never used as targetWorkDuration.
     */
    fun reportFrame(
        frameStartUptimeNs: Long,
        frameEndUptimeNs: Long,
        expectedFrameSequenceNumber: Long,
        frameReceivedElapsedNs: Long,
        frameCompletedElapsedNs: Long,
        measuredCpuNs: Long,
        gpuTimingForFrame: String,
        gmcProcessingNs: Long,
        gmcCpuNs: Long,
        yoloProcessingNs: Long,
        yoloCpuNs: Long,
        yoloExecuted: Boolean,
    ): String = synchronized(lock) {
        val active = session
        val processingNs = frameEndUptimeNs - frameStartUptimeNs
        val frameAgeNs = if (frameReceivedElapsedNs > 0L &&
            frameCompletedElapsedNs >= frameReceivedElapsedNs
        ) frameCompletedElapsedNs - frameReceivedElapsedNs else 0L

        if (frameStartUptimeNs <= 0L || frameEndUptimeNs <= frameStartUptimeNs ||
            measuredCpuNs < 0L || gmcProcessingNs < 0L || yoloProcessingNs < 0L
        ) {
            skippedCount++
            return "SKIPPED_INVALID_WORK_PERIOD;processingNs=$processingNs;frameAgeNs=$frameAgeNs"
        }

        val gpuNs = metric(gpuTimingForFrame, "gpuNs")
        val sequence = Regex("(?:^|;)sequence=([0-9]+)")
            .find(gpuTimingForFrame)?.groupValues?.getOrNull(1)
        val correlated = gpuTimingForFrame.startsWith("GPU_TIMING_FRAME;") &&
            sequence?.toLongOrNull() == expectedFrameSequenceNumber &&
            gpuNs > 0L
        val reportedGpuNs = if (correlated) gpuNs else 0L
        val gmcGpuNs = if (correlated) metric(gpuTimingForFrame, "gmcNs") else 0L
        val yoloGpuNs = if (correlated) metric(gpuTimingForFrame, "yoloNs") else 0L

        val upstreamDelayEstimateNs = (frameAgeNs - processingNs).coerceAtLeast(0L)
        val completedUptimeNs = frameEndUptimeNs
        val thermalStatus = currentThermalStatus()
        val workloadSamples = ArrayList<AdaptiveWorkloadSample>(2)
        if (gmcProcessingNs > 0L) {
            workloadSamples += AdaptiveWorkloadSample(
                workloadId = AdaptiveWorkloadController.GMC_LK_TRACKER,
                completedUptimeNs = completedUptimeNs,
                processingTimeNs = gmcProcessingNs,
                frameAgeNs = frameAgeNs,
                cpuTimeNs = gmcCpuNs,
                gpuTimeNs = gmcGpuNs,
            )
        }
        if (yoloExecuted && yoloProcessingNs > 0L) {
            workloadSamples += AdaptiveWorkloadSample(
                workloadId = AdaptiveWorkloadController.YOLO,
                completedUptimeNs = completedUptimeNs,
                processingTimeNs = yoloProcessingNs,
                frameAgeNs = frameAgeNs,
                cpuTimeNs = yoloCpuNs,
                gpuTimeNs = yoloGpuNs,
            )
        }
        val decision = controller.recordAll(workloadSamples, completedUptimeNs, thermalStatus)
        if (active != null && decision.targetWorkDurationNs != lastTargetWorkDurationNs) {
            runCatching { active.updateTargetWorkDuration(decision.targetWorkDurationNs) }
                .onSuccess {
                    lastTargetWorkDurationNs = decision.targetWorkDurationNs
                    status = "ACTIVE_UNIFIED_APM"
                }
                .onFailure { status = "TARGET_UPDATE_FAILED:${it.javaClass.simpleName}" }
        }
        if (active == null || Build.VERSION.SDK_INT < 31) {
            skippedCount++
            return "NO_ADPF_SESSION;processingNs=$processingNs;frameAgeNs=$frameAgeNs;" +
                "cpuNs=$measuredCpuNs;gpuNs=$reportedGpuNs;upstreamDelayEstimateNs=$upstreamDelayEstimateNs;gpuTimingCorrelated=$correlated;" +
                "skipped=$skippedCount;${formatDecision(decision)}"
        }

        if (Build.VERSION.SDK_INT >= 35) {
            return try {
                val work = WorkDuration().apply {
                    setWorkPeriodStartTimestampNanos(frameStartUptimeNs)
                    setActualTotalDurationNanos(processingNs)
                    // Thread CPU clocks are retained in telemetry, but WorkDuration requires wall-time components.
                    // Until per-workload CPU wall intervals are available, report CPU as unavailable rather than mislabel thread CPU time.
                    setActualCpuDurationNanos(0L)
                    setActualGpuDurationNanos(reportedGpuNs)
                }
                active.reportActualWorkDuration(work)
                status = "ACTIVE_UNIFIED_APM"
                reportCount++
                "REPORTED;api=35+;processingNs=$processingNs;cpuNs=$measuredCpuNs;gpuNs=$reportedGpuNs;" +
                    "adpfCpuNs=0;cpuTelemetryNs=$measuredCpuNs;gpuTimingCorrelated=$correlated;frameAgeNs=$frameAgeNs;upstreamDelayEstimateNs=$upstreamDelayEstimateNs;preferredUpdateRateNs=$preferredUpdateRateNs;" +
                    "reports=$reportCount;skipped=$skippedCount;workerTids=${threadIds.joinToString(",")};" +
                    "inferenceTid=$inferenceThreadId;${formatDecision(decision)}"
            } catch (error: Throwable) {
                status = "REPORT_FAILED:${error.javaClass.simpleName}"
                status
            }
        }

        return try {
            active.reportActualWorkDuration(processingNs)
            status = "ACTIVE_UNIFIED_APM"
            reportCount++
            "REPORTED;api=31-34;processingNs=$processingNs;cpuNs=$measuredCpuNs;" +
                "frameAgeNs=$frameAgeNs;upstreamDelayEstimateNs=$upstreamDelayEstimateNs;preferredUpdateRateNs=$preferredUpdateRateNs;" +
                "reports=$reportCount;skipped=$skippedCount;${formatDecision(decision)}"
        } catch (error: Throwable) {
            status = "REPORT_FAILED:${error.javaClass.simpleName}"
            status
        }
    }

    private fun currentThermalStatus(): Int {
        if (Build.VERSION.SDK_INT < 29) return 0
        return runCatching { powerManager?.currentThermalStatus ?: 0 }.getOrDefault(0)
    }

    private fun metric(report: String, name: String): Long =
        Regex("(?:^|;)${Regex.escape(name)}=([0-9]+)")
            .find(report)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L

    private fun formatDecision(decision: AdaptivePerformanceDecision): String = buildString {
        append("apm=UNIFIED;targetWorkDurationNs=").append(decision.targetWorkDurationNs)
        append(";thermalStatus=").append(decision.thermalStatus)
        append(";urgency=").append(decision.urgency)
        append(";reason=").append(decision.reason)
        append(";activeWorkloads=").append(decision.activeWorkloads.joinToString(","))
        decision.workloadStats.forEach { stats ->
            val prefix = ";workload.${stats.workloadId}."
            append(prefix).append("processingP50Ms=").append(ms(stats.processingP50Ns))
            append(prefix).append("processingP90Ms=").append(ms(stats.processingP90Ns))
            append(prefix).append("processingP95Ms=").append(ms(stats.processingP95Ns))
            append(prefix).append("frameAgeP50Ms=").append(ms(stats.frameAgeP50Ns))
            append(prefix).append("frameAgeP90Ms=").append(ms(stats.frameAgeP90Ns))
            append(prefix).append("frameAgeP95Ms=").append(ms(stats.frameAgeP95Ns))
            append(prefix).append("cpuP90Ms=").append(ms(stats.cpuP90Ns))
            append(prefix).append("gpuP90Ms=").append(ms(stats.gpuP90Ns))
            append(prefix).append("cadenceMs=").append(ms(stats.cadenceNs))
            append(prefix).append("targetWorkBudgetMs=").append(ms(stats.targetWorkDurationNs))
            append(prefix).append("sampleCount=").append(stats.sampleCount)
            append(prefix).append("deadlineMissesWindow=").append(stats.deadlineMisses)
            append(prefix).append("deadlineMissesTotal=").append(stats.totalDeadlineMisses)
            append(prefix).append("deadlineMissRate=").append(stats.deadlineMissRate)
            append(prefix).append("processingDeadlineMs=").append(ms(stats.processingDeadlineNs))
            append(prefix).append("frameAgeBudgetMs=").append(ms(stats.frameAgeBudgetNs))
        }
    }

    private fun ms(valueNs: Long): String = "%.3f".format(java.util.Locale.US, valueNs / 1_000_000.0)

    fun status(): String = status

    override fun close() {
        synchronized(lock) {
            runCatching { session?.close() }
            session = null
            status = "CLOSED"
        }
    }
}
