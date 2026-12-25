package ru.dronegcs

import android.util.Size
import org.junit.Assert.assertEquals
import org.junit.Test

class VideoPresentationRotationTest {
    @Test fun selectsLargestAdvertisedYuvOutputByPixelAreaWithoutForcing16x9() {
        val selected = selectMaximumYuv420OutputSize(
            arrayOf(Size(1920, 1080), Size(3840, 2160), Size(4032, 3024), Size(2560, 1440))
        )
        assertEquals(Size(4032, 3024), selected)
    }

    @Test fun selectsLargestYuvOutputEvenWhenItIsNotTheFirstAdvertisedSize() {
        val selected = selectMaximumYuv420OutputSize(
            arrayOf(Size(4032, 2268), Size(4000, 3000), Size(1920, 1080))
        )
        assertEquals(Size(4000, 3000), selected)
    }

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
        assertEquals(0, resolveLandscapePresentationRotationDegrees(0))
        assertEquals(90, resolveLandscapePresentationRotationDegrees(90))
        assertEquals(180, resolveLandscapePresentationRotationDegrees(180))
        assertEquals(270, resolveLandscapePresentationRotationDegrees(270))
    }

    @Test fun presentationRotationAnglesAreNormalized() {
        assertEquals(270, resolveLandscapePresentationRotationDegrees(-90))
        assertEquals(90, resolveLandscapePresentationRotationDegrees(450))
        assertEquals(180, resolveLandscapePresentationRotationDegrees(540))
    }
}
