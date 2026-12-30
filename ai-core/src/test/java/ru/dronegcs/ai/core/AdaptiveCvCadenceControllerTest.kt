package ru.dronegcs.ai.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptiveCvCadenceControllerTest {
    private fun track(
        id: Long = 11L,
        x: Float = 0.4f,
        confidence: Float = 0.9f,
        lkSupport: Int = 4,
        lkCoherence: Float = 0.8f,
    ) = Detection(
        classId = 3,
        label = "car",
        confidence = confidence,
        box = NormalizedBox(x, 0.4f, x + 0.1f, 0.5f),
        trackId = id,
        canonicalClassId = 2,
        lkSupport = lkSupport,
        lkCoherence = lkCoherence,
    )

    @Test
    fun searchAndStableCadenceRemainAdaptiveAndIndependent() {
        val cadence = AdaptiveCvCadenceController()
        assertTrue(cadence.shouldSubmitFrame(1_000_000_000L))
        assertFalse(cadence.shouldSubmitFrame(1_049_000_000L))
        assertTrue(cadence.shouldSubmitFrame(1_050_000_000L))
        assertTrue(cadence.shouldRunDetector(1_000_000_000L))
        assertFalse(cadence.shouldRunDetector(1_099_000_000L))
        assertTrue(cadence.shouldRunDetector(1_100_000_000L))

        val stable = AdaptiveCvCadenceController()
        val ids = mapOf(2 to setOf(11L))
        stable.onTrackingResult(1_000_000_000L, ids, listOf(track()))
        stable.onTrackingResult(3_000_000_000L, ids, listOf(track()))
        assertTrue(stable.isStableTracking())
        assertTrue(stable.shouldSubmitFrame(3_000_000_000L))
        assertFalse(stable.shouldSubmitFrame(3_066_000_000L))
        assertTrue(stable.shouldSubmitFrame(3_067_000_000L))
        assertTrue(stable.shouldRunDetector(3_000_000_000L))
        assertFalse(stable.shouldRunDetector(3_199_000_000L))
        assertTrue(stable.shouldRunDetector(3_200_000_000L))
    }

    @Test
    fun confirmedTrackWithPoorLkQualityAdvancesOnEverySourceFrame() {
        val cadence = AdaptiveCvCadenceController()
        val ids = mapOf(2 to setOf(11L))
        assertTrue(cadence.shouldRunDetector(1_000_000_000L))
        cadence.onTrackingResult(1_000_000_000L, ids, listOf(track(lkSupport = 0, lkCoherence = 0f)))
        assertTrue(cadence.shouldSubmitFrame(1_000_000_000L))
        assertTrue(cadence.shouldRunDetector(1_050_000_000L))
        assertTrue(cadence.shouldSubmitFrame(1_033_333_333L))
        assertTrue(cadence.shouldSubmitFrame(1_066_666_666L))
        assertTrue(cadence.diagnosticsSnapshot(1_066_666_666L).contains("tracker_target_hz=source_rate"))
    }

    @Test
    fun confirmedTrackSpeedBoostsTrackingWithoutCandidateDrivenCadence() {
        val cadence = AdaptiveCvCadenceController()
        val ids = mapOf(2 to setOf(11L))
        cadence.onTrackingResult(1_000_000_000L, ids, listOf(track()))
        cadence.onTrackingResult(
            1_100_000_000L,
            ids,
            listOf(track(x = 0.44f)),
            detectorExecuted = true,
            yoloCandidateClassIds = (0..400).toSet(),
        )
        assertTrue(cadence.shouldSubmitFrame(1_100_000_000L))
        assertTrue(cadence.shouldSubmitFrame(1_133_333_333L))
        assertTrue(cadence.diagnosticsSnapshot(1_133_333_333L).contains("confirmed_track_motion"))
        assertTrue(cadence.diagnosticsSnapshot(1_133_333_333L).contains("untracked_yolo_candidate_classes=400"))
    }

    @Test
    fun lowConfirmedTrackConfidenceSpeedsDetectorIndependently() {
        val cadence = AdaptiveCvCadenceController()
        val ids = mapOf(2 to setOf(11L))
        assertTrue(cadence.shouldRunDetector(1_000_000_000L))
        cadence.onTrackingResult(
            1_050_000_000L,
            ids,
            listOf(track(confidence = 0.35f)),
        )
        assertTrue(cadence.shouldSubmitFrame(1_050_000_000L))
        assertTrue(cadence.shouldRunDetector(1_100_000_000L))
        assertTrue(cadence.diagnosticsSnapshot(1_100_000_000L).contains("track_quality_interval_elapsed"))
    }

    @Test
    fun candidateClassesNeverForceDetectorOrTrackingCadence() {
        val cadence = AdaptiveCvCadenceController()
        val ids = mapOf(2 to setOf(11L))
        cadence.onTrackingResult(1_000_000_000L, ids, listOf(track()))
        cadence.onTrackingResult(
            3_000_000_000L,
            ids,
            listOf(track()),
            detectorExecuted = true,
            yoloCandidateClassIds = (0..500).toSet(),
        )
        assertTrue(cadence.isStableTracking())
        assertFalse(cadence.diagnosticsSnapshot(3_000_000_000L).contains("confirmed_track_urgent=true"))
        assertTrue(cadence.diagnosticsSnapshot(3_000_000_000L).contains("untracked_yolo_candidate_classes=500"))
    }

    @Test
    fun confirmedTrackObservationGapAcceleratesTrackingAndDetector() {
        val cadence = AdaptiveCvCadenceController()
        val ids = mapOf(2 to setOf(11L))
        cadence.onTrackingResult(1_000_000_000L, ids, listOf(track()))
        assertTrue(cadence.shouldRunDetector(1_000_000_000L))
        cadence.onTrackingResult(1_100_000_000L, ids, emptyList(), detectorExecuted = false)
        assertTrue(cadence.shouldSubmitFrame(1_100_000_000L))
        assertTrue(cadence.shouldSubmitFrame(1_133_333_333L))
        assertTrue(cadence.shouldRunDetector(1_150_000_000L))
    }

    @Test
    fun lossOfAllConfirmedTracksReturnsToSearchAndReacquires() {
        val cadence = AdaptiveCvCadenceController()
        val ids = mapOf(2 to setOf(11L))
        cadence.onTrackingResult(1_000_000_000L, ids, listOf(track()))
        cadence.onTrackingResult(3_000_000_000L, ids, listOf(track()))
        assertTrue(cadence.isStableTracking())
        cadence.onTrackingResult(3_100_000_000L, emptyMap())
        assertFalse(cadence.isStableTracking())
        assertTrue(cadence.shouldRunDetector(3_100_000_000L))
        assertTrue(cadence.shouldSubmitFrame(3_100_000_000L))
    }
}
