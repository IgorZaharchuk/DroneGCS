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
    fun cropLocalDetectionMapsBackToFullSourceCoordinates() {
        val crop = SourcePixelCrop.bottomCenteredSquare(1920, 1080)
        val mapped = crop.toSource(NormalizedBox(0f, 0f, 1f, 1f))
        assertEquals(448f / 1920f, mapped.left, 0.000001f)
        assertEquals(56f / 1080f, mapped.top, 0.000001f)
        assertEquals(1472f / 1920f, mapped.right, 0.000001f)
        assertEquals(1f, mapped.bottom, 0.000001f)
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
}
