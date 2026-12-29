package ru.dronegcs

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoViewingSessionPolicyTest {
    @Test fun allowsViewingBeforeTheOneMinuteDeadline() {
        assertTrue(VideoViewingSessionPolicy.hasTimeRemaining(10_000L, 69_999L))
    }

    @Test fun stopsViewingAtExactlySixtySeconds() {
        assertFalse(VideoViewingSessionPolicy.hasTimeRemaining(10_000L, 70_000L))
    }

    @Test fun rejectsViewingAfterSixtySeconds() {
        assertFalse(VideoViewingSessionPolicy.hasTimeRemaining(10_000L, 70_001L))
    }

    @Test fun rejectsAnUninitializedOrReversedMonotonicTimestamp() {
        assertFalse(VideoViewingSessionPolicy.hasTimeRemaining(0L, 1L))
        assertFalse(VideoViewingSessionPolicy.hasTimeRemaining(20L, 19L))
    }
}
