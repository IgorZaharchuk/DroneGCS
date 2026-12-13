package ru.dronegcs.ai.preprocess

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LetterboxTest {
    @Test
    fun wideFrameIsLetterboxedWithoutCropping() {
        val source = solidTensor(1920, 1080, 0.25f)
        val result = Letterbox().apply(source, 640, 640)

        assertEquals(640, result.tensor.width)
        assertEquals(640, result.tensor.height)
        assertEquals(640, result.transform.resizedWidth)
        assertEquals(360, result.transform.resizedHeight)
        assertEquals(0, result.transform.padLeft)
        assertEquals(140, result.transform.padTop)
        assertEquals(114f / 255f, result.tensor.red(10, 10), 0.0001f)
        assertEquals(0.25f, result.tensor.red(10, 150), 0.0001f)
    }

    @Test
    fun tallFrameUsesSidePadding() {
        val source = solidTensor(720, 1280, 0.5f)
        val result = Letterbox().apply(source, 640, 640)

        assertEquals(360, result.transform.resizedWidth)
        assertEquals(640, result.transform.resizedHeight)
        assertEquals(140, result.transform.padLeft)
        assertEquals(0, result.transform.padTop)
    }

    @Test
    fun mapsCanvasCoordinatesBackToSource() {
        val result = Letterbox().apply(solidTensor(1920, 1080, 0.5f), 640, 640)
        val center = result.transform.toSourceNormalized(320f, 320f)
        assertEquals(0.5f, center.first, 0.001f)
        assertEquals(0.5f, center.second, 0.001f)
    }

    @Test
    fun oddPaddingIsSplitDeterministically() {
        val result = Letterbox().apply(solidTensor(5, 2, 0.5f), 8, 8)
        assertEquals(8, result.transform.resizedWidth)
        assertEquals(3, result.transform.resizedHeight)
        assertEquals(2, result.transform.padTop)
        assertEquals(3, 8 - result.transform.resizedHeight - result.transform.padTop)
    }

    private fun solidTensor(width: Int, height: Int, value: Float) =
        RgbTensor(width, height, FloatArray(width * height * 3) { value })
}
