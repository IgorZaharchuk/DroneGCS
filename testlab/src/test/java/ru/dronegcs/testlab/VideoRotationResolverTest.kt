package ru.dronegcs.testlab

import org.junit.Assert.assertEquals
import org.junit.Test

class VideoRotationResolverTest {
    @Test fun prefersNonZeroContainerMetadataOverTrackDefaultZero() {
        assertEquals(90, resolveVideoRotationDegrees(0, 90))
    }
    @Test fun retainsTrackRotationWhenRetrieverHasNoValue() {
        assertEquals(270, resolveVideoRotationDegrees(270, null))
    }
    @Test fun retainsTrackRotationWhenRetrieverReportsZero() {
        assertEquals(180, resolveVideoRotationDegrees(180, 0))
    }
    @Test fun normalizesNegativeAndLargeAngles() {
        assertEquals(270, resolveVideoRotationDegrees(-90, null))
        assertEquals(90, resolveVideoRotationDegrees(450, null))
    }
    @Test fun defaultsToZeroWhenBothSourcesAreUnavailable() {
        assertEquals(0, resolveVideoRotationDegrees(null, null))
    }
}
