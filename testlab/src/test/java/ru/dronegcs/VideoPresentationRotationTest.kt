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

    @Test fun shaderAppliesOnlySourceRotationAndLeavesSurfaceTransformToSwapchain() {
        assertEquals(0, resolveLandscapePresentationRotationDegrees(0, 90))
        assertEquals(0, resolveLandscapePresentationRotationDegrees(0, 270))
        assertEquals(90, resolveLandscapePresentationRotationDegrees(90, 90))
        assertEquals(270, resolveLandscapePresentationRotationDegrees(270, 90))
        assertEquals(180, resolveLandscapePresentationRotationDegrees(180, 90))
    }

    @Test fun sourceRotationIsIndependentOfSurfaceTransform() {
        for (surface in listOf(0, 90, 180, 270)) {
            assertEquals(0, resolveLandscapePresentationRotationDegrees(0, surface))
            assertEquals(90, resolveLandscapePresentationRotationDegrees(90, surface))
            assertEquals(180, resolveLandscapePresentationRotationDegrees(180, surface))
            assertEquals(270, resolveLandscapePresentationRotationDegrees(270, surface))
        }
    }

    @Test fun presentationRotationAnglesAreNormalized() {
        assertEquals(270, resolveLandscapePresentationRotationDegrees(-90, 0))
        assertEquals(90, resolveLandscapePresentationRotationDegrees(450, 0))
        assertEquals(180, resolveLandscapePresentationRotationDegrees(540, 0))
    }
}
