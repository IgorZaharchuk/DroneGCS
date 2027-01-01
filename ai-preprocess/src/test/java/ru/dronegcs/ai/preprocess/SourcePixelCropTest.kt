package ru.dronegcs.ai.preprocess

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import ru.dronegcs.ai.core.NormalizedBox

class SourcePixelCropTest {
    @Test
    fun landscape1920x1080UsesFullHeightCenteredSquare() {
        val crop = SourcePixelCrop.fullHeightCenteredSquare(1920, 1080)
        assertEquals(420, crop.left)
        assertEquals(0, crop.top)
        assertEquals(1080, crop.width)
        assertEquals(1080, crop.height)
        assertEquals(1080, crop.top + crop.height)
    }

    @Test
    fun highResolutionLandscapeUsesFullHeightAndCenteredSides() {
        val crop = SourcePixelCrop.fullHeightCenteredSquare(3968, 1700)
        assertEquals(1134, crop.left)
        assertEquals(0, crop.top)
        assertEquals(1700, crop.width)
        assertEquals(1700, crop.height)
        assertEquals(1700, crop.top + crop.height)
    }

    @Test
    fun unfoldedCameraLandscapeUsesFullHeightSquare() {
        val crop = SourcePixelCrop.fullHeightCenteredSquare(3040, 2736)
        assertEquals(152, crop.left)
        assertEquals(0, crop.top)
        assertEquals(2736, crop.width)
        assertEquals(2736, crop.height)
    }

    @Test
    fun squareSourceUsesWholeFrame() {
        val crop = SourcePixelCrop.fullHeightCenteredSquare(1080, 1080)
        assertEquals(0, crop.left)
        assertEquals(0, crop.top)
        assertEquals(1080, crop.width)
        assertEquals(1080, crop.height)
    }

    @Test
    fun portraitSourceUsesFullWidthCenteredVertically() {
        val crop = SourcePixelCrop.fullHeightCenteredSquare(1080, 1920)
        assertEquals(0, crop.left)
        assertEquals(420, crop.top)
        assertEquals(1080, crop.width)
        assertEquals(1080, crop.height)
    }

    @Test
    fun cropLocalDetectionMapsBackToFullSourceCoordinates() {
        val crop = SourcePixelCrop.fullHeightCenteredSquare(1920, 1080)
        val mapped = crop.toSource(NormalizedBox(0f, 0f, 1f, 1f))
        assertEquals(420f / 1920f, mapped.left, 0.000001f)
        assertEquals(0f, mapped.top, 0.000001f)
        assertEquals(1500f / 1920f, mapped.right, 0.000001f)
        assertEquals(1f, mapped.bottom, 0.000001f)
    }

    @Test
    fun cropOffsetsRespectYuyvAndYuv420PlaneStrides() {
        val crop = SourcePixelCrop.fullHeightCenteredSquare(1920, 1080)
        assertEquals(1_612_800, crop.yuyvByteOffset(rowStride = 3840))
        assertEquals(806_400, crop.yPlaneByteOffset(rowStride = 1920, pixelStride = 1))
        assertEquals(201_600, crop.chromaPlaneByteOffset(rowStride = 960, pixelStride = 2))
    }

    @Test
    fun rotatedCropBoxIsMappedBackToUnrotatedSourceCoordinates() {
        val crop = SourcePixelCrop.fullHeightCenteredSquare(1920, 1080)
        val mapped = crop.toSource(NormalizedBox(0.1f, 0.2f, 0.6f, 0.8f), rotationDegrees = 90)
        assertEquals((420f + 0.2f * 1080f) / 1920f, mapped.left, 0.000001f)
        assertEquals((0f + 0.4f * 1080f) / 1080f, mapped.top, 0.000001f)
        assertEquals((420f + 0.8f * 1080f) / 1920f, mapped.right, 0.000001f)
        assertEquals((0f + 0.9f * 1080f) / 1080f, mapped.bottom, 0.000001f)
    }

    @Test
    fun rejectsCropThatDoesNotFit() {
        assertThrows(IllegalArgumentException::class.java) {
            SourcePixelCrop.bottomCenteredSquare(1920, 720)
        }
    }

    @Test
    fun rejectsOddCropSizeForChromaAlignment() {
        assertThrows(IllegalArgumentException::class.java) {
            SourcePixelCrop.bottomCenteredSquare(1920, 1080, 1023)
        }
    }

    @Test
    fun rejectsUnsupportedRotation() {
        val crop = SourcePixelCrop.fullHeightCenteredSquare(1920, 1080)
        assertThrows(IllegalArgumentException::class.java) {
            crop.toSource(NormalizedBox(0f, 0f, 1f, 1f), 45)
        }
    }
}
