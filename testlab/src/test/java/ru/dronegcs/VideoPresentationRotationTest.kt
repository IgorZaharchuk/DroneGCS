package ru.dronegcs

import org.junit.Assert.assertEquals
import org.junit.Test

class VideoPresentationRotationTest {
    @Test fun removesPortraitTargetOffsetWhenSurfaceIsLandscape() {
        assertEquals(
            0,
            resolveCameraPresentationRotationDegrees(
                sourceRotationDegrees = 90,
                analysisTargetRotationDegrees = 0,
                surfaceDisplayRotationDegrees = 90,
            ),
        )
    }

    @Test fun preservesRotationWhenAnalysisAndSurfaceUseSameDisplayRotation() {
        assertEquals(
            90,
            resolveCameraPresentationRotationDegrees(
                sourceRotationDegrees = 90,
                analysisTargetRotationDegrees = 90,
                surfaceDisplayRotationDegrees = 90,
            ),
        )
    }

    @Test fun handlesOppositeLandscapeDirection() {
        assertEquals(
            180,
            resolveCameraPresentationRotationDegrees(
                sourceRotationDegrees = 90,
                analysisTargetRotationDegrees = 0,
                surfaceDisplayRotationDegrees = 270,
            ),
        )
    }

    @Test fun normalizesNegativeAndLargeAngles() {
        assertEquals(270, normalizeVideoRotationDegrees(-90))
        assertEquals(90, normalizeVideoRotationDegrees(450))
    }
}
