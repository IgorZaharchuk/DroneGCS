package ru.dronegcs.ai.preprocess

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import ru.dronegcs.ai.core.NormalizedBox

class SourcePixelCropTest {
    @Test
    fun landscape1920x1080UsesBottomCentered1024Square() {
        val crop = SourcePixelCrop.bottomCenteredSquare(1920, 1080)
        assertEquals(448, crop.left)
        assertEquals(56, crop.top)
        assertEquals(1024, crop.width)
        assertEquals(1024, crop.height)
        assertEquals(1080, crop.top + crop.height)
    }

    @Test
    fun highResolutionCameraScalesCropToMatchCanonicalVideoFieldOfView() {
        val crop = SourcePixelCrop.visDroneProfileCrop(3840, 2160)
        assertEquals(896, crop.left)
        assertEquals(112, crop.top)
        assertEquals(2048, crop.width)
        assertEquals(2048, crop.height)
        assertEquals(2160, crop.top + crop.height)
        assertEquals(448f / 1920f, crop.left / 3840f, 0.000001f)
        assertEquals(56f / 1080f, crop.top / 2160f, 0.000001f)
        assertEquals(1472f / 1920f, (crop.left + crop.width) / 3840f, 0.000001f)
    }

    @Test
    fun lowerResolutionCameraScalesCropDownWithoutChangingFieldOfView() {
        val crop = SourcePixelCrop.visDroneProfileCrop(1280, 720)
        assertEquals(682, crop.width)
        assertEquals(crop.width, crop.height)
        assertEquals(720, crop.top + crop.height)
        assertEquals(448f / 1920f, crop.left / 1280f, 0.002f)
        assertEquals(56f / 1080f, crop.top / 720f, 0.002f)
    }

    @Test
    fun cropLocalDetectionMapsBackToFullSourceCoordinates() {
        val crop = SourcePixelCrop.bottomCenteredSquare(1920, 1080)
        val mapped = crop.toSource(NormalizedBox(0f, 0f, 1f, 1f))
        assertEquals(448f / 1920f, mapped.left, 0.000001f)
        assertEquals(56f / 1080f, mapped.top, 0.000001f)
        assertEquals(1472f / 1920f, mapped.right, 0.000001f)
        assertEquals(1f, mapped.bottom, 0.000001f)
    }

    @Test
    fun cropOffsetsRespectYuyvAndYuv420PlaneStrides() {
        val crop = SourcePixelCrop.bottomCenteredSquare(1920, 1080)
        assertEquals(215_936, crop.yuyvByteOffset(rowStride = 3840))
        assertEquals(107_968, crop.yPlaneByteOffset(rowStride = 1920, pixelStride = 1))
        assertEquals(27_328, crop.chromaPlaneByteOffset(rowStride = 960, pixelStride = 2))
    }

    @Test
    fun rotatedCropBoxIsMappedBackToUnrotatedSourceCoordinates() {
        val crop = SourcePixelCrop.bottomCenteredSquare(1920, 1080)
        val mapped = crop.toSource(NormalizedBox(0.1f, 0.2f, 0.6f, 0.8f), rotationDegrees = 90)
        assertEquals((448f + 0.2f * 1024f) / 1920f, mapped.left, 0.000001f)
        assertEquals((56f + 0.4f * 1024f) / 1080f, mapped.top, 0.000001f)
        assertEquals((448f + 0.8f * 1024f) / 1920f, mapped.right, 0.000001f)
        assertEquals((56f + 0.9f * 1024f) / 1080f, mapped.bottom, 0.000001f)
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
        val crop = SourcePixelCrop.bottomCenteredSquare(1920, 1080)
        assertThrows(IllegalArgumentException::class.java) {
            crop.toSource(NormalizedBox(0f, 0f, 1f, 1f), 45)
        }
    }
}
