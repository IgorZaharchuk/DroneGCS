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
        cadence.onTrackingResult(1_000_000_000L, setOf(11L, 12L))
        cadence.onTrackingResult(3_000_000_000L, setOf(11L, 12L))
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
        cadence.onTrackingResult(1_000_000_000L, setOf(7L))
        cadence.onTrackingResult(3_000_000_000L, setOf(7L))
        assertTrue(cadence.isStableTracking())

        cadence.onTrackingResult(3_100_000_000L, emptySet())
        assertFalse(cadence.isStableTracking())
        assertTrue(cadence.shouldSubmitFrame(3_100_000_000L))
        assertTrue(cadence.shouldRunDetector(3_100_000_000L))
    }

    @Test
    fun strongCameraMotionImmediatelyBoostsBothCadences() {
        val cadence = AdaptiveCvCadenceController()
        cadence.onTrackingResult(1_000_000_000L, 2)
        cadence.onTrackingResult(3_000_000_000L, 2)
        assertTrue(cadence.isStableTracking())

        cadence.onTrackingResult(3_100_000_000L, setOf(11L, 12L), motionMagnitudePx = 9f)
        assertFalse(cadence.isStableTracking())
        assertTrue(cadence.shouldSubmitFrame(3_100_000_000L))
        assertFalse(cadence.shouldSubmitFrame(3_149_000_000L))
        assertTrue(cadence.shouldSubmitFrame(3_150_000_000L))
        assertTrue(cadence.shouldRunDetector(3_100_000_000L))
    }

    @Test
    fun nonMonotonicSourceTimestampResetsSamplingEpoch() {
        val cadence = AdaptiveCvCadenceController()
        assertTrue(cadence.shouldSubmitFrame(2_000_000_000L))
        assertTrue(cadence.shouldSubmitFrame(1_000_000_000L))
    }
}
