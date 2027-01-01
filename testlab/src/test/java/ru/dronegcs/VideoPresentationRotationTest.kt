package ru.dronegcs

import org.junit.Assert.assertEquals
import org.junit.Test

class VideoPresentationRotationTest {
    @Test fun selectsLargestAdvertisedYuvOutputByPixelAreaWithoutForcing16x9() {
        val selected = selectMaximumYuv420OutputSize(
            listOf(CameraYuvOutputSize(1920, 1080), CameraYuvOutputSize(3840, 2160), CameraYuvOutputSize(4032, 3024), CameraYuvOutputSize(2560, 1440))
        )
        assertEquals(CameraYuvOutputSize(4032, 3024), selected)
    }

    @Test fun selectsLargestYuvOutputEvenWhenItIsNotTheFirstAdvertisedSize() {
        val selected = selectMaximumYuv420OutputSize(
            listOf(CameraYuvOutputSize(4032, 2268), CameraYuvOutputSize(4000, 3000), CameraYuvOutputSize(1920, 1080))
        )
        assertEquals(CameraYuvOutputSize(4000, 3000), selected)
    }

    @Test fun mapsLandscapeBoxesThroughNativeCenterCropViewport() {
        val mapped = mapDetectionBoxToPresentationViewport(
            box = ru.dronegcs.ai.core.NormalizedBox(0.1f, 0.2f, 0.3f, 0.4f),
            geometry = PresentationViewportGeometry(
                sourceWidth = 1920,
                sourceHeight = 1080,
                composedRotationDegrees = 0,
                surfaceViewWidth = 2520,
                surfaceViewHeight = 1080,
                viewportX = 0f,
                viewportY = -168.75f,
                viewportWidth = 2520f,
                viewportHeight = 1417.5f,
            ),
            sourceWidth = 1920,
            sourceHeight = 1080,
            viewWidth = 2520,
            viewHeight = 1080,
        ) ?: error("Expected visible overlay rectangle")
        assertEquals(252f, mapped.left, 0.01f)
        assertEquals(114.75f, mapped.top, 0.01f)
        assertEquals(756f, mapped.right, 0.01f)
        assertEquals(398.25f, mapped.bottom, 0.01f)
    }

    @Test fun rotatesBoxesWithTheComposedSwapchainTransform() {
        val mapped = mapDetectionBoxToPresentationViewport(
            box = ru.dronegcs.ai.core.NormalizedBox(0.45f, 0.2f, 0.55f, 0.4f),
            geometry = PresentationViewportGeometry(
                sourceWidth = 1920,
                sourceHeight = 1080,
                composedRotationDegrees = 90,
                surfaceViewWidth = 2520,
                surfaceViewHeight = 1080,
                viewportX = 0f,
                viewportY = -1700f,
                viewportWidth = 2520f,
                viewportHeight = 4480f,
            ),
            sourceWidth = 1920,
            sourceHeight = 1080,
            viewWidth = 2520,
            viewHeight = 1080,
        ) ?: error("Expected visible rotated overlay rectangle")
        assertEquals(1512f, mapped.left, 0.01f)
        assertEquals(316f, mapped.top, 0.01f)
        assertEquals(2016f, mapped.right, 0.01f)
        assertEquals(764f, mapped.bottom, 0.01f)
    }

    @Test fun mapsBoxesFor180DegreeComposedRotation() {
        val mapped = mapDetectionBoxToPresentationViewport(
            ru.dronegcs.ai.core.NormalizedBox(0.1f, 0.2f, 0.3f, 0.4f),
            PresentationViewportGeometry(1920, 1080, 180, 2520, 1080, 0f, -168.75f, 2520f, 1417.5f),
            1920, 1080, 2520, 1080,
        ) ?: error("Expected visible 180-degree overlay rectangle")
        assertEquals(1764f, mapped.left, 0.01f)
        assertEquals(681.75f, mapped.top, 0.01f)
        assertEquals(2268f, mapped.right, 0.01f)
        assertEquals(965.25f, mapped.bottom, 0.01f)
    }

    @Test fun mapsBoxesFor270DegreeComposedRotation() {
        val mapped = mapDetectionBoxToPresentationViewport(
            ru.dronegcs.ai.core.NormalizedBox(0.45f, 0.2f, 0.55f, 0.4f),
            PresentationViewportGeometry(1920, 1080, 270, 2520, 1080, 0f, -1700f, 2520f, 4480f),
            1920, 1080, 2520, 1080,
        ) ?: error("Expected visible 270-degree overlay rectangle")
        assertEquals(504f, mapped.left, 0.01f)
        assertEquals(316f, mapped.top, 0.01f)
        assertEquals(1008f, mapped.right, 0.01f)
        assertEquals(764f, mapped.bottom, 0.01f)
    }

    @Test fun clipsDetectionsToTheVisibleCenterCropAndDropsFullyCroppedBoxes() {
        val geometry = PresentationViewportGeometry(
            sourceWidth = 1920,
            sourceHeight = 1080,
            composedRotationDegrees = 0,
            surfaceViewWidth = 2520,
            surfaceViewHeight = 1080,
            viewportX = 0f,
            viewportY = -168.75f,
            viewportWidth = 2520f,
            viewportHeight = 1417.5f,
        )
        val visible = mapDetectionBoxToPresentationViewport(
            ru.dronegcs.ai.core.NormalizedBox(0.1f, 0.1f, 0.3f, 0.2f),
            geometry, 1920, 1080, 2520, 1080,
        ) ?: error("Expected partially visible box")
        assertEquals(0f, visible.top, 0.01f)
        assertEquals(114.75f, visible.bottom, 0.01f)
        val cropped = mapDetectionBoxToPresentationViewport(
            ru.dronegcs.ai.core.NormalizedBox(0.1f, 0.0f, 0.3f, 0.02f),
            geometry, 1920, 1080, 2520, 1080,
        )
        assertEquals(null, cropped)
    }

    @Test fun rejectsOverlayGeometryForAnotherSourceFrame() {
        val mapped = mapDetectionBoxToPresentationViewport(
            ru.dronegcs.ai.core.NormalizedBox(0.1f, 0.1f, 0.2f, 0.2f),
            PresentationViewportGeometry(1280, 720, 0, 1920, 1080, 0f, 0f, 1920f, 1080f),
            1920, 1080, 1920, 1080,
        )
        assertEquals(null, mapped)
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
