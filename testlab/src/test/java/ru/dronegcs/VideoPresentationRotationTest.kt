package ru.dronegcs

import org.junit.Assert.assertEquals
import org.junit.Test

class VideoPresentationRotationTest {
    @Test fun preservesSupportedPresentationColorStandards() {
        assertEquals(0, resolveSdrPresentationColorStandard(0, 1920, 1080))
        assertEquals(1, resolveSdrPresentationColorStandard(1, 640, 480))
    }

    @Test fun fallsBackToBt709ForHdAndBt601ForSdWhenSourceColorIsUnsupported() {
        assertEquals(1, resolveSdrPresentationColorStandard(2, 1920, 1080))
        assertEquals(0, resolveSdrPresentationColorStandard(2, 640, 480))
        assertEquals(1, resolveSdrPresentationColorStandard(99, 1280, 720))
    }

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
            270,
            resolveLandscapePresentationRotationDegrees(
                sourceRotationDegrees = 0,
                landscapeTargetRotationDegrees = 90,
                surfaceDisplayRotationDegrees = 0,
            ),
        )
    }

    @Test fun leavesPresentationRotationUnchangedWhenSurfaceIsLandscape() {
        assertEquals(
            270,
            resolveLandscapePresentationRotationDegrees(
                sourceRotationDegrees = 90,
                landscapeTargetRotationDegrees = 90,
                surfaceDisplayRotationDegrees = 90,
            ),
        )
    }

    @Test fun flipsPresentationBy180DegreesWithoutChangingSourceRotation() {
        assertEquals(
            180,
            resolveLandscapePresentationRotationDegrees(
                sourceRotationDegrees = 0,
                landscapeTargetRotationDegrees = 0,
                surfaceDisplayRotationDegrees = 0,
            ),
        )
        assertEquals(0, normalizeVideoRotationDegrees(540))
    }

    @Test fun handlesOppositeLandscapeDirectionAndAngleNormalization() {
        assertEquals(
            0,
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
