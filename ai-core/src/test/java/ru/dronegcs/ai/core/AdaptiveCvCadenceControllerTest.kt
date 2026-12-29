package ru.dronegcs.ai.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptiveCvCadenceControllerTest {
    @Test
    fun searchStartsAtTwentyTrackerAndTenDetectorUpdatesPerSecond() {
        val cadence = AdaptiveCvCadenceController()
        assertTrue(cadence.shouldSubmitFrame(1_000_000_000L))
        assertFalse(cadence.shouldSubmitFrame(1_049_000_000L))
        assertTrue(cadence.shouldSubmitFrame(1_050_000_000L))

        assertTrue(cadence.shouldRunDetector(1_000_000_000L))
        assertFalse(cadence.shouldRunDetector(1_099_000_000L))
        assertTrue(cadence.shouldRunDetector(1_100_000_000L))
    }

    @Test
    fun stableTracksReduceCadenceToFifteenAndFiveHertz() {
        val cadence = AdaptiveCvCadenceController()
        cadence.onTrackingResult(1_000_000_000L, mapOf(0 to setOf(11L), 1 to setOf(12L)))
        cadence.onTrackingResult(3_000_000_000L, mapOf(0 to setOf(11L), 1 to setOf(12L)))
        assertTrue(cadence.isStableTracking())

        assertTrue(cadence.shouldSubmitFrame(3_000_000_000L))
        assertFalse(cadence.shouldSubmitFrame(3_066_000_000L))
        assertTrue(cadence.shouldSubmitFrame(3_067_000_000L))

        assertTrue(cadence.shouldRunDetector(3_000_000_000L))
        assertFalse(cadence.shouldRunDetector(3_199_000_000L))
        assertTrue(cadence.shouldRunDetector(3_200_000_000L))
    }

    @Test
    fun lossOfAllTracksImmediatelyRestoresSearchCadence() {
        val cadence = AdaptiveCvCadenceController()
        cadence.onTrackingResult(1_000_000_000L, mapOf(0 to setOf(7L)))
        cadence.onTrackingResult(3_000_000_000L, mapOf(0 to setOf(7L)))
        assertTrue(cadence.isStableTracking())

        assertTrue(cadence.shouldRunDetector(3_000_000_000L))
        assertFalse(cadence.shouldRunDetector(3_050_000_000L))
        cadence.onTrackingResult(3_100_000_000L, emptyMap())
        assertFalse(cadence.isStableTracking())
        assertTrue(cadence.shouldSubmitFrame(3_100_000_000L))
        assertTrue(cadence.shouldRunDetector(3_100_000_000L))
    }

    @Test
    fun persistentLossOfOneClassForcesDetectionEvenIfAnotherClassRemains() {
        val cadence = AdaptiveCvCadenceController()
        val carAndPerson = mapOf(0 to setOf(10L), 1 to setOf(20L))
        cadence.onTrackingResult(1_000_000_000L, carAndPerson)
        cadence.onTrackingResult(3_000_000_000L, carAndPerson)
        assertTrue(cadence.isStableTracking())
        assertTrue(cadence.shouldRunDetector(3_000_000_000L))
        assertFalse(cadence.shouldRunDetector(3_050_000_000L))

        cadence.onTrackingResult(3_100_000_000L, mapOf(0 to setOf(10L)))
        assertTrue(cadence.isStableTracking()) // one-result grace
        assertFalse(cadence.shouldRunDetector(3_100_000_000L))
        cadence.onTrackingResult(3_166_666_667L, mapOf(0 to setOf(10L)))
        assertFalse(cadence.isStableTracking())
        assertTrue(cadence.shouldRunDetector(3_200_000_000L))
    }

    @Test
    fun unmatchedYoloCandidateDoesNotForceImmediateReacquisition() {
        val cadence = AdaptiveCvCadenceController()
        val carOnly = mapOf(0 to setOf(10L))
        cadence.onTrackingResult(1_000_000_000L, carOnly)
        cadence.onTrackingResult(3_000_000_000L, carOnly)
        assertTrue(cadence.isStableTracking())
        assertTrue(cadence.shouldRunDetector(3_000_000_000L))
        assertFalse(cadence.shouldRunDetector(3_050_000_000L))

        cadence.onTrackingResult(
            3_100_000_000L,
            carOnly,
            detectorExecuted = true,
            yoloCandidateClassIds = setOf(0, 1),
        )
        assertTrue(cadence.isStableTracking())
        assertFalse(cadence.shouldRunDetector(3_100_000_000L))
        assertTrue(cadence.diagnosticsSnapshot(3_100_000_000L).contains("untracked_yolo_candidate_classes=1"))
    }

    @Test
    fun oneTransientClassOrIdMissDoesNotForceDetectorReacquisition() {
        val cadence = AdaptiveCvCadenceController()
        val carAndPerson = mapOf(0 to setOf(10L), 1 to setOf(20L))
        cadence.onTrackingResult(1_000_000_000L, carAndPerson)
        cadence.onTrackingResult(3_000_000_000L, carAndPerson)
        assertTrue(cadence.isStableTracking())
        assertTrue(cadence.shouldRunDetector(3_000_000_000L))

        cadence.onTrackingResult(3_066_666_667L, mapOf(0 to setOf(10L)))
        assertTrue(cadence.isStableTracking())
        assertFalse(cadence.shouldRunDetector(3_100_000_000L))

        cadence.onTrackingResult(3_133_333_334L, carAndPerson)
        assertTrue(cadence.isStableTracking())
        assertFalse(cadence.shouldRunDetector(3_150_000_000L))
    }

    @Test
    fun persistentClassLossForcesDetectorAfterOneGraceResult() {
        val cadence = AdaptiveCvCadenceController()
        val carAndPerson = mapOf(0 to setOf(10L), 1 to setOf(20L))
        cadence.onTrackingResult(1_000_000_000L, carAndPerson)
        cadence.onTrackingResult(3_000_000_000L, carAndPerson)
        assertTrue(cadence.isStableTracking())
        assertTrue(cadence.shouldRunDetector(3_000_000_000L))

        cadence.onTrackingResult(3_066_666_667L, mapOf(0 to setOf(10L)))
        assertFalse(cadence.shouldRunDetector(3_100_000_000L))
        cadence.onTrackingResult(3_133_333_334L, mapOf(0 to setOf(10L)))
        assertFalse(cadence.isStableTracking())
        assertTrue(cadence.shouldRunDetector(3_150_000_000L))
    }

    @Test
    fun replacementOfAllTrackIdsRestartsStabilityWindow() {
        val cadence = AdaptiveCvCadenceController()
        val originalTrack = mapOf(0 to setOf(1L))
        val replacementTrack = mapOf(0 to setOf(2L))
        cadence.onTrackingResult(1_000_000_000L, originalTrack)
        cadence.onTrackingResult(3_000_000_000L, originalTrack)
        assertTrue(cadence.isStableTracking())

        cadence.onTrackingResult(3_100_000_000L, replacementTrack)
        assertTrue(cadence.isStableTracking()) // one-result grace
        cadence.onTrackingResult(3_200_000_000L, replacementTrack)
        assertFalse(cadence.isStableTracking()) // persistent ID replacement restarts stability
        cadence.onTrackingResult(5_200_000_000L, replacementTrack)
        assertTrue(cadence.isStableTracking())
    }

    @Test
    fun strongCameraMotionImmediatelyBoostsBothCadences() {
        val cadence = AdaptiveCvCadenceController()
        cadence.onTrackingResult(1_000_000_000L, mapOf(0 to setOf(11L), 1 to setOf(12L)))
        cadence.onTrackingResult(3_000_000_000L, mapOf(0 to setOf(11L), 1 to setOf(12L)))
        assertTrue(cadence.isStableTracking())
        assertTrue(cadence.shouldRunDetector(3_000_000_000L))
        assertFalse(cadence.shouldRunDetector(3_050_000_000L))

        cadence.onTrackingResult(3_100_000_000L, mapOf(0 to setOf(11L), 1 to setOf(12L)), motionMagnitudePx = 9f)
        assertFalse(cadence.isStableTracking())
        assertTrue(cadence.shouldSubmitFrame(3_100_000_000L))
        assertFalse(cadence.shouldSubmitFrame(3_149_000_000L))
        assertTrue(cadence.shouldSubmitFrame(3_150_000_000L))
        assertTrue(cadence.shouldRunDetector(3_100_000_000L))
        cadence.onTrackingResult(4_100_000_000L, mapOf(0 to setOf(11L), 1 to setOf(12L)))
        assertFalse(cadence.isStableTracking())
        cadence.onTrackingResult(6_100_000_000L, mapOf(0 to setOf(11L), 1 to setOf(12L)))
        assertTrue(cadence.isStableTracking())
    }

    @Test
    fun trackerAndDetectorIntervalsRampSmoothlyBetweenSearchAndStableRates() {
        val cadence = AdaptiveCvCadenceController()
        cadence.onTrackingResult(1_000_000_000L, mapOf(0 to setOf(11L)))

        assertTrue(cadence.shouldSubmitFrame(1_000_000_000L))
        assertTrue(cadence.shouldSubmitFrame(2_000_000_000L))
        val midpoint = cadence.diagnosticsSnapshot(2_000_000_000L)
        assertTrue(midpoint.contains("tracker_interval_ms=58.33"))
        assertTrue(midpoint.contains("detector_interval_ms=150.00"))
        assertTrue(midpoint.contains("cadence_ramp=0.500"))

        assertTrue(cadence.shouldRunDetector(1_000_000_000L))
        assertTrue(cadence.shouldRunDetector(2_000_000_000L))
        assertFalse(cadence.shouldRunDetector(2_150_000_000L))
        assertTrue(cadence.shouldRunDetector(2_160_000_000L))
    }

    @Test
    fun exitedFovTrackFallsBackToPeriodicSearchWithoutRepeatedForcedReacquisition() {
        val cadence = AdaptiveCvCadenceController()
        cadence.onTrackingResult(1_000_000_000L, mapOf(0 to setOf(42L)))
        assertTrue(cadence.shouldRunDetector(1_000_000_000L))

        cadence.onTrackingResult(
            1_050_000_000L,
            emptyMap(),
            exitedTrackIds = setOf(42L),
        )
        assertFalse(cadence.shouldRunDetector(1_050_000_000L))

        cadence.onTrackingResult(1_100_000_000L, emptyMap())
        assertTrue(cadence.shouldRunDetector(1_100_000_000L))
        cadence.onTrackingResult(1_150_000_000L, emptyMap())
        assertFalse(cadence.shouldRunDetector(1_150_000_000L))
    }

    @Test
    fun confirmedNearbyIdReassignmentDoesNotTriggerDetectorReacquisition() {
        val cadence = AdaptiveCvCadenceController()
        cadence.onTrackingResult(1_000_000_000L, mapOf(0 to setOf(10L)))
        assertTrue(cadence.shouldRunDetector(1_000_000_000L))

        cadence.onTrackingResult(
            1_100_000_000L,
            mapOf(0 to setOf(11L)),
            reassignedTrackIds = mapOf(10L to 11L),
        )
        cadence.onTrackingResult(1_200_000_000L, mapOf(0 to setOf(11L)))
        assertTrue(cadence.shouldRunDetector(1_200_000_000L))
        assertTrue(cadence.diagnosticsSnapshot(1_200_000_000L).contains("detector_forced=1"))
    }

    @Test
    fun nonMonotonicSourceTimestampResetsSamplingEpoch() {
        val cadence = AdaptiveCvCadenceController()
        assertTrue(cadence.shouldSubmitFrame(2_000_000_000L))
        assertTrue(cadence.shouldSubmitFrame(1_000_000_000L))
    }
}

    @Test
    fun fixedTwentyTenRatesKeepTwentyTrackerAndTenDetectorUpdatesOnThirtyFpsInput() {
        val cadence = AdaptiveCvCadenceController(
            forceReacquisitionOnTrackLoss = false,
            fixedTrackerIntervalNs = 50_000_000L,
            fixedDetectorIntervalNs = 100_000_000L,
        )
        var trackerUpdates = 0
        var detectorUpdates = 0
        repeat(301) { frameIndex ->
            val timestampNs = 1_000_000_000L + frameIndex * 33_333_333L
            if (cadence.shouldSubmitFrame(timestampNs)) {
                trackerUpdates++
                if (cadence.shouldRunDetector(timestampNs)) detectorUpdates++
            }
        }
        assertTrue("tracker updates=$trackerUpdates", trackerUpdates in 199..201)
        assertTrue("detector updates=$detectorUpdates", detectorUpdates in 99..101)
        val diagnostics = cadence.diagnosticsSnapshot(11_000_000_000L)
        assertTrue(diagnostics.contains("cadence_mode=fixed"))
        assertTrue(diagnostics.contains("tracker_target_hz=20.00"))
        assertTrue(diagnostics.contains("detector_target_hz=10.00"))
    }

    @Test
    fun fixedFifteenTenRatesRemainIndependentOnThirtyFpsInput() {
        val cadence = AdaptiveCvCadenceController(
            forceReacquisitionOnTrackLoss = false,
            fixedTrackerIntervalNs = 66_666_667L,
            fixedDetectorIntervalNs = 100_000_000L,
        )
        var trackerUpdates = 0
        var detectorUpdates = 0
        repeat(301) { frameIndex ->
            val timestampNs = 1_000_000_000L + frameIndex * 33_333_333L
            if (cadence.shouldSubmitFrame(timestampNs)) {
                trackerUpdates++
                if (cadence.shouldRunDetector(timestampNs)) detectorUpdates++
            }
        }
        assertTrue("tracker updates=$trackerUpdates", trackerUpdates in 149..151)
        assertTrue("detector updates=$detectorUpdates", detectorUpdates in 99..101)
        val diagnostics = cadence.diagnosticsSnapshot(11_000_000_000L)
        assertTrue(diagnostics.contains("tracker_target_hz=15.00"))
        assertTrue(diagnostics.contains("detector_target_hz=10.00"))
    }

