package ru.dronegcs.ai.core

import java.util.ArrayDeque

/** Configuration for one periodic workload. Work budget and end-to-end age budget are distinct. */
data class AdaptiveWorkloadProfile(
    val id: String,
    val cadenceNs: Long,
    val processingDeadlineNs: Long,
    val frameAgeBudgetNs: Long,
    val targetWorkDurationNs: Long,
    val priority: Int,
) {
    init {
        require(id.isNotBlank())
        require(cadenceNs > 0L)
        require(processingDeadlineNs > 0L)
        require(frameAgeBudgetNs > 0L)
        require(targetWorkDurationNs > 0L)
        require(priority >= 0)
    }
}

/** One completed workload sample; all durations are measured, never inferred from frame age. */
data class AdaptiveWorkloadSample(
    val workloadId: String,
    val completedUptimeNs: Long,
    val processingTimeNs: Long,
    val frameAgeNs: Long,
    val cpuTimeNs: Long,
    val gpuTimeNs: Long,
) {
    init {
        require(workloadId.isNotBlank())
        require(completedUptimeNs > 0L)
        require(processingTimeNs >= 0L)
        require(frameAgeNs >= 0L)
        require(cpuTimeNs >= 0L)
        require(gpuTimeNs >= 0L)
    }
}

data class AdaptiveWorkloadStats(
    val workloadId: String,
    val sampleCount: Int,
    val processingP50Ns: Long,
    val processingP90Ns: Long,
    val processingP95Ns: Long,
    val frameAgeP50Ns: Long,
    val frameAgeP90Ns: Long,
    val frameAgeP95Ns: Long,
    val cpuP90Ns: Long,
    val gpuP90Ns: Long,
    val sampleCount: Int,
    val deadlineMisses: Int,
    val totalDeadlineMisses: Long,
    val deadlineMissRate: Double,
    val cadenceNs: Long,
    val processingDeadlineNs: Long,
    val frameAgeBudgetNs: Long,
    val targetWorkDurationNs: Long,
    val priority: Int,
)

data class AdaptivePerformanceDecision(
    val targetWorkDurationNs: Long,
    val urgency: String,
    val reason: String,
    val thermalStatus: Int,
    val activeWorkloads: List<String>,
    val workloadStats: List<AdaptiveWorkloadStats>,
)

/**
 * One coordinator for all registered workloads. Per-workload windows/deadlines remain
 * independent; the returned target is a single coordinated ADPF target.
 */
class AdaptiveWorkloadController(
    profiles: List<AdaptiveWorkloadProfile> = emptyList(),
    private val windowSize: Int = 64,
    private val minimumTargetWorkDurationNs: Long = 5_000_000L,
    private val staleAfterCadences: Long = 2L,
) {
    private data class State(
        val profile: AdaptiveWorkloadProfile,
        val samples: ArrayDeque<AdaptiveWorkloadSample> = ArrayDeque(),
        var previousFrameAgeP90Ns: Long = -1L,
        var lastTrendSampleUptimeNs: Long = -1L,
        var improvingAgeWindows: Int = 0,
        var totalDeadlineMisses: Long = 0L,
    )

    private val states = LinkedHashMap<String, State>()
    private var currentTargetWorkDurationNs = 0L

    init {
        require(windowSize >= 8)
        require(minimumTargetWorkDurationNs > 0L)
        require(staleAfterCadences >= 1L)
        profiles.forEach(::register)
    }

    @Synchronized
    fun register(profile: AdaptiveWorkloadProfile) {
        require(profile.id !in states) { "Workload already registered: ${profile.id}" }
        states[profile.id] = State(profile)
        val base = states.values.minOfOrNull { it.profile.targetWorkDurationNs } ?: profile.targetWorkDurationNs
        currentTargetWorkDurationNs = if (currentTargetWorkDurationNs <= 0L) base
            else minOf(currentTargetWorkDurationNs, base)
    }

    @Synchronized
    fun record(sample: AdaptiveWorkloadSample, thermalStatus: Int = 0): AdaptivePerformanceDecision =
        recordAllLocked(listOf(sample), sample.completedUptimeNs, thermalStatus)

    /** Adds all completed workloads for one frame before evaluating the shared controller once. */
    @Synchronized
    fun recordAll(
        samples: List<AdaptiveWorkloadSample>,
        nowUptimeNs: Long,
        thermalStatus: Int = 0,
    ): AdaptivePerformanceDecision = recordAllLocked(samples, nowUptimeNs, thermalStatus)

    @Synchronized
    fun snapshot(nowUptimeNs: Long, thermalStatus: Int = 0): AdaptivePerformanceDecision =
        decideLocked(nowUptimeNs, thermalStatus)

    private fun recordAllLocked(
        samples: List<AdaptiveWorkloadSample>,
        nowUptimeNs: Long,
        thermalStatus: Int,
    ): AdaptivePerformanceDecision {
        samples.forEach { sample ->
            val state = states[sample.workloadId]
                ?: error("Workload is not registered: ${sample.workloadId}")
            state.samples.addLast(sample)
            if (sample.processingTimeNs > state.profile.processingDeadlineNs) state.totalDeadlineMisses++
            while (state.samples.size > windowSize) state.samples.removeFirst()
        }
        return decideLocked(nowUptimeNs, thermalStatus)
    }

    private fun decideLocked(nowUptimeNs: Long, thermalStatus: Int): AdaptivePerformanceDecision {
        require(nowUptimeNs > 0L)
        if (states.isEmpty()) {
            return AdaptivePerformanceDecision(
                minimumTargetWorkDurationNs, "IDLE", "no_registered_workloads", thermalStatus, emptyList(), emptyList(),
            )
        }

        val allStats = states.values.mapNotNull { state -> statsLocked(state) }
        val activeStates = states.values.filter { state ->
            val latest = state.samples.peekLast() ?: return@filter false
            val staleNs = state.profile.cadenceNs * staleAfterCadences
            nowUptimeNs >= latest.completedUptimeNs &&
                nowUptimeNs - latest.completedUptimeNs <= maxOf(staleNs, 500_000_000L)
        }
        val baseTarget = activeStates.minOfOrNull { it.profile.targetWorkDurationNs }
            ?: states.values.minOf { it.profile.targetWorkDurationNs }
        if (activeStates.isEmpty()) {
            currentTargetWorkDurationNs = baseTarget
            return AdaptivePerformanceDecision(
                targetWorkDurationNs = baseTarget,
                urgency = "IDLE",
                reason = "no_recent_workload_samples",
                thermalStatus = thermalStatus,
                activeWorkloads = emptyList(),
                workloadStats = allStats.sortedByDescending { it.priority },
            )
        }
        if (currentTargetWorkDurationNs <= 0L) currentTargetWorkDurationNs = baseTarget
        currentTargetWorkDurationNs = minOf(
            currentTargetWorkDurationNs.coerceAtLeast(minimumTargetWorkDurationNs),
            maxOf(baseTarget, minimumTargetWorkDurationNs),
        )

        val activeStats = activeStates.mapNotNull { statsLocked(it) }
        val ageRisingWorkloads = activeStates.filter { state ->
            val latest = state.samples.peekLast() ?: return@filter false
            if (latest.completedUptimeNs <= state.lastTrendSampleUptimeNs) return@filter false
            state.lastTrendSampleUptimeNs = latest.completedUptimeNs
            val stats = statsLocked(state) ?: return@filter false
            val previous = state.previousFrameAgeP90Ns
            val rising = previous > 0L && stats.frameAgeP90Ns >= (previous * 1.05).toLong()
            val falling = previous > 0L && stats.frameAgeP90Ns <= (previous * 0.95).toLong()
            state.previousFrameAgeP90Ns = stats.frameAgeP90Ns
            if (falling) state.improvingAgeWindows++ else state.improvingAgeWindows = 0
            rising
        }.map { it.profile.id }.toSet()
        val missState = activeStats.filter {
            (it.sampleCount >= MIN_SAMPLES_FOR_MISS_RATE && it.deadlineMissRate >= DEADLINE_MISS_RATE_THRESHOLD) ||
                it.deadlineMisses >= 3
        }
            .maxWithOrNull(compareBy<AdaptiveWorkloadStats> { it.deadlineMissRate }
                .thenBy { it.priority })
        val computePressure = activeStats
            .filter { it.processingP90Ns >= it.processingDeadlineNs * 0.85 }
            .maxWithOrNull(compareBy<AdaptiveWorkloadStats> {
                it.processingP90Ns.toDouble() / it.processingDeadlineNs.toDouble()
            }.thenBy { it.priority })
        val backlog = activeStats
            .filter {
                (it.frameAgeP90Ns >= it.frameAgeBudgetNs || it.workloadId in ageRisingWorkloads) &&
                    it.processingP90Ns < it.processingDeadlineNs * 0.85
            }
            .maxWithOrNull(compareBy<AdaptiveWorkloadStats> {
                it.frameAgeP90Ns.toDouble() / it.frameAgeBudgetNs.toDouble()
            }.thenBy { it.priority })

        val urgency: String
        val reason: String
        when {
            thermalStatus >= THERMAL_STATUS_SEVERE -> {
                // At severe or higher thermal status, do not tighten ADPF hints.
                // Return to the workload's normal target and let Android's thermal policy win.
                currentTargetWorkDurationNs = baseTarget
                urgency = "THERMAL_LIMITED"
                reason = when {
                    missState != null -> "thermal_severe_with_deadline_misses_${missState.workloadId}"
                    computePressure != null -> "thermal_severe_with_compute_pressure_${computePressure.workloadId}"
                    backlog != null -> "thermal_severe_with_pipeline_backlog_${backlog.workloadId}"
                    else -> "thermal_status_severe_or_higher"
                }
            }
            missState != null -> {
                val factor = if (thermalStatus >= THERMAL_STATUS_MODERATE) 0.90 else 0.80
                currentTargetWorkDurationNs = maxOf(
                    minimumTargetWorkDurationNs,
                    minOf(currentTargetWorkDurationNs, (baseTarget * factor).toLong()),
                )
                urgency = "DEADLINE_MISSES"
                reason = "${missState.workloadId}_processing_deadline_misses=${missState.deadlineMisses}"
            }
            computePressure != null -> {
                val factor = if (thermalStatus >= THERMAL_STATUS_MODERATE) 0.95 else 0.90
                currentTargetWorkDurationNs = maxOf(
                    minimumTargetWorkDurationNs,
                    minOf(currentTargetWorkDurationNs, (baseTarget * factor).toLong()),
                )
                urgency = "COMPUTE_PRESSURE"
                reason = "${computePressure.workloadId}_processing_p90_near_deadline"
            }
            backlog != null -> {
                // Aged frames with cheap processing indicate queue/capture/buffer delay,
                // not a compute deficit. Do not tighten the ADPF target.
                urgency = "PIPELINE_BACKLOG"
                reason = "${backlog.workloadId}_frame_age_high_processing_time_low"
            }
            activeStats.isNotEmpty() && activeStats.all {
                it.processingP90Ns < it.processingDeadlineNs * 0.60
            } -> {
                if (activeStates.all { it.improvingAgeWindows >= 3 }) {
                    currentTargetWorkDurationNs = minOf(
                        baseTarget,
                        maxOf(minimumTargetWorkDurationNs, (currentTargetWorkDurationNs * 1.05).toLong()),
                    )
                    urgency = "HEADROOM"
                    reason = "processing_below_budget_and_frame_age_falling_relax_hint"
                } else {
                    urgency = "ON_TARGET"
                    reason = "processing_has_headroom_waiting_for_stable_age_trend"
                    activeStates.forEach { state ->
                        val stats = statsLocked(state)
                        if (stats != null && state.previousFrameAgeP90Ns <= 0L) {
                            state.previousFrameAgeP90Ns = stats.frameAgeP90Ns
                        }
                    }
                }
            }
            else -> {
                urgency = "ON_TARGET"
                reason = "no_sustained_compute_pressure"
                activeStates.forEach { state ->
                    state.improvingAgeWindows = 0
                    statsLocked(state)?.let { state.previousFrameAgeP90Ns = it.frameAgeP90Ns }
                }
            }
        }

        return AdaptivePerformanceDecision(
            targetWorkDurationNs = currentTargetWorkDurationNs.coerceAtLeast(minimumTargetWorkDurationNs),
            urgency = urgency,
            reason = reason,
            thermalStatus = thermalStatus,
            activeWorkloads = activeStates.sortedByDescending { it.profile.priority }.map { it.profile.id },
            workloadStats = allStats.sortedByDescending { it.priority },
        )
    }

    private fun statsLocked(state: State): AdaptiveWorkloadStats? {
        if (state.samples.isEmpty()) return null
        val samples = state.samples.toList()
        val processing = samples.map { it.processingTimeNs }
        val ages = samples.map { it.frameAgeNs }
        val cpu = samples.map { it.cpuTimeNs }
        val gpu = samples.map { it.gpuTimeNs }
        val misses = samples.count { it.processingTimeNs > state.profile.processingDeadlineNs }
        return AdaptiveWorkloadStats(
            workloadId = state.profile.id,
            sampleCount = samples.size,
            processingP50Ns = percentile(processing, 0.50),
            processingP90Ns = percentile(processing, 0.90),
            processingP95Ns = percentile(processing, 0.95),
            frameAgeP50Ns = percentile(ages, 0.50),
            frameAgeP90Ns = percentile(ages, 0.90),
            frameAgeP95Ns = percentile(ages, 0.95),
            cpuP90Ns = percentile(cpu, 0.90),
            gpuP90Ns = percentile(gpu, 0.90),
            sampleCount = samples.size,
            deadlineMisses = misses,
            totalDeadlineMisses = state.totalDeadlineMisses,
            deadlineMissRate = misses.toDouble() / samples.size.toDouble(),
            cadenceNs = state.profile.cadenceNs,
            processingDeadlineNs = state.profile.processingDeadlineNs,
            frameAgeBudgetNs = state.profile.frameAgeBudgetNs,
            targetWorkDurationNs = state.profile.targetWorkDurationNs,
            priority = state.profile.priority,
        )
    }

    private fun percentile(values: List<Long>, fraction: Double): Long {
        if (values.isEmpty()) return 0L
        val sorted = values.sorted()
        val index = kotlin.math.ceil((sorted.size - 1) * fraction).toInt().coerceIn(0, sorted.lastIndex)
        return sorted[index]
    }

    companion object {
        const val GMC_LK_TRACKER = "GMC_LK_TRACKER"
        const val YOLO = "YOLO"
        const val THERMAL_STATUS_MODERATE = 2
        const val THERMAL_STATUS_SEVERE = 3
        const val DEADLINE_MISS_RATE_THRESHOLD = 0.05
        const val MIN_SAMPLES_FOR_MISS_RATE = 4

        fun currentBuildProfiles() = listOf(
            AdaptiveWorkloadProfile(
                id = GMC_LK_TRACKER,
                cadenceNs = 50_000_000L,
                processingDeadlineNs = 50_000_000L,
                frameAgeBudgetNs = 100_000_000L,
                targetWorkDurationNs = 20_000_000L,
                priority = 100,
            ),
            AdaptiveWorkloadProfile(
                id = YOLO,
                cadenceNs = 100_000_000L,
                processingDeadlineNs = 100_000_000L,
                frameAgeBudgetNs = 200_000_000L,
                targetWorkDurationNs = 50_000_000L,
                priority = 80,
            ),
        )
    }
}
