package ru.dronegcs

import org.junit.Assert.assertEquals
import org.junit.Test

class VideoPresentationRotationTest {
    @Test fun defaultsToLandscapeLeftWhenStartedInPortrait() {
        assertEquals(90, resolveLandscapeVideoTargetRotationDegrees(0, 0))
        assertEquals(90, resolveLandscapeVideoTargetRotationDegrees(180, 0))
    }

    @Test fun followsEitherLandscapeDirection() {
        assertEquals(90, resolveLandscapeVideoTargetRotationDegrees(90, 270))
        assertEquals(270, resolveLandscapeVideoTargetRotationDegrees(270, 90))
    }

    @Test fun retainsLastLandscapeDirectionWhileDisplayIsPortrait() {
        assertEquals(270, resolveLandscapeVideoTargetRotationDegrees(0, 270))
        assertEquals(90, resolveLandscapeVideoTargetRotationDegrees(180, 90))
    }

    @Test fun convertsLandscapeVideoToPortraitSurfaceCoordinatesWithoutChangingAiRotation() {
        assertEquals(
            90,
            resolveLandscapePresentationRotationDegrees(
                sourceRotationDegrees = 0,
                landscapeTargetRotationDegrees = 90,
                surfaceDisplayRotationDegrees = 0,
            ),
        )
    }

    @Test fun leavesPresentationRotationUnchangedWhenSurfaceIsLandscape() {
        assertEquals(
            90,
            resolveLandscapePresentationRotationDegrees(
                sourceRotationDegrees = 90,
                landscapeTargetRotationDegrees = 90,
                surfaceDisplayRotationDegrees = 90,
            ),
        )
    }

    @Test fun handlesOppositeLandscapeDirectionAndAngleNormalization() {
        assertEquals(
            180,
            resolveLandscapePresentationRotationDegrees(
                sourceRotationDegrees = 90,
                landscapeTargetRotationDegrees = 90,
                surfaceDisplayRotationDegrees = 270,
            ),
        )
        assertEquals(270, normalizeVideoRotationDegrees(-90))
        assertEquals(90, normalizeVideoRotationDegrees(450))
    }
}
