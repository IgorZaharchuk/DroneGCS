package ru.dronegcs.ai.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptiveWorkloadControllerTest {
    private fun controller() = AdaptiveWorkloadController(
        profiles = AdaptiveWorkloadController.currentBuildProfiles(),
    )

    private fun sample(
        id: String = AdaptiveWorkloadController.GMC_LK_TRACKER,
        atNs: Long = 1_000_000_000L,
        processingMs: Long = 10L,
        frameAgeMs: Long = 20L,
        cpuMs: Long = 3L,
        gpuMs: Long = 5L,
    ) = AdaptiveWorkloadSample(
        workloadId = id,
        completedUptimeNs = atNs,
        processingTimeNs = processingMs * 1_000_000L,
        frameAgeNs = frameAgeMs * 1_000_000L,
        cpuTimeNs = cpuMs * 1_000_000L,
        gpuTimeNs = gpuMs * 1_000_000L,
    )

    @Test
    fun processingP90NearDeadlineTightensSingleTarget() {
        val controller = controller()
        val decision = controller.record(sample(processingMs = 46L, frameAgeMs = 55L))

        assertEquals("COMPUTE_PRESSURE", decision.urgency)
        assertTrue(decision.targetWorkDurationNs < 20_000_000L)
        assertEquals(46_000_000L, decision.workloadStats.first().processingP90Ns)
    }

    @Test
    fun highFrameAgeWithLowProcessingDoesNotRequestMorePerformance() {
        val controller = controller()
        val decision = controller.record(sample(processingMs = 10L, frameAgeMs = 150L))

        assertEquals("PIPELINE_BACKLOG", decision.urgency)
        assertEquals(20_000_000L, decision.targetWorkDurationNs)
        assertTrue(decision.reason.contains("frame_age_high_processing_time_low"))
    }

    @Test
    fun risingFrameAgeRaisesUrgencyWithoutTighteningTarget() {
        val controller = controller()
        controller.record(sample(atNs = 1_000_000_000L, processingMs = 10L, frameAgeMs = 30L))
        val decision = controller.record(
            sample(atNs = 1_050_000_000L, processingMs = 11L, frameAgeMs = 42L),
        )

        assertEquals("PIPELINE_BACKLOG", decision.urgency)
        assertEquals(20_000_000L, decision.targetWorkDurationNs)
    }

    @Test
    fun deadlineMissesAreCountedSeparatelyFromPercentiles() {
        val controller = controller()
        val decision = controller.recordAll(
            listOf(
                sample(atNs = 1_000_000_000L, processingMs = 10L, frameAgeMs = 30L),
                sample(atNs = 1_050_000_000L, processingMs = 55L, frameAgeMs = 65L),
                sample(atNs = 1_100_000_000L, processingMs = 11L, frameAgeMs = 32L),
                sample(atNs = 1_150_000_000L, processingMs = 12L, frameAgeMs = 34L),
            ),
            nowUptimeNs = 1_150_000_000L,
        )
        val stats = decision.workloadStats.first()

        assertEquals("DEADLINE_MISSES", decision.urgency)
        assertEquals(4, stats.sampleCount)
        assertEquals(1, stats.deadlineMisses)
        assertEquals(1L, stats.totalDeadlineMisses)
        assertEquals(0.25, stats.deadlineMissRate, 0.0)
        assertEquals(16_000_000L, decision.targetWorkDurationNs)
    }

    @Test
    fun severeThermalStatusPreventsMoreAggressivePerformanceHints() {
        val controller = controller()
        val decision = controller.record(
            sample(processingMs = 55L, frameAgeMs = 75L),
            thermalStatus = AdaptiveWorkloadController.THERMAL_STATUS_SEVERE,
        )

        assertEquals("THERMAL_LIMITED", decision.urgency)
        assertEquals(20_000_000L, decision.targetWorkDurationNs)
        assertEquals(1, decision.workloadStats.first().deadlineMisses)
    }

    @Test
    fun workloadsKeepIndependentStatisticsAndShareOneDecision() {
        val controller = controller()
        val decision = controller.recordAll(
            listOf(
                sample(processingMs = 12L, frameAgeMs = 30L),
                sample(
                    id = AdaptiveWorkloadController.YOLO,
                    atNs = 1_020_000_000L,
                    processingMs = 42L,
                    frameAgeMs = 90L,
                    cpuMs = 8L,
                    gpuMs = 20L,
                ),
            ),
            nowUptimeNs = 1_020_000_000L,
        )

        assertEquals(
            listOf(
                AdaptiveWorkloadController.GMC_LK_TRACKER,
                AdaptiveWorkloadController.YOLO,
            ),
            decision.activeWorkloads,
        )
        assertEquals(1, decision.workloadStats.first { it.workloadId == AdaptiveWorkloadController.GMC_LK_TRACKER }.sampleCount)
        assertEquals(1, decision.workloadStats.first { it.workloadId == AdaptiveWorkloadController.YOLO }.sampleCount)
        assertTrue(decision.targetWorkDurationNs > 0L)
    }

    @Test
    fun registryCanAcceptFutureWorkloadWithoutAddingItsRuntimeNow() {
        val controller = controller()
        controller.register(
            AdaptiveWorkloadProfile(
                id = "FUTURE_WORKLOAD_TEST_ONLY",
                cadenceNs = 200_000_000L,
                processingDeadlineNs = 150_000_000L,
                frameAgeBudgetNs = 300_000_000L,
                targetWorkDurationNs = 75_000_000L,
                priority = 40,
            ),
        )
        val decision = controller.record(
            sample(id = "FUTURE_WORKLOAD_TEST_ONLY", processingMs = 25L, frameAgeMs = 40L),
        )

        assertTrue(decision.activeWorkloads.contains("FUTURE_WORKLOAD_TEST_ONLY"))
    }
}
