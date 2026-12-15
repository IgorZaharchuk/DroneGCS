package ru.dronegcs.ai.preprocess

import junit.framework.TestCase
import ru.dronegcs.ai.core.FramePlane
import ru.dronegcs.ai.core.PixelFormat
import ru.dronegcs.ai.core.VideoFrame
import java.nio.ByteBuffer
import java.util.Random

/**
 * Exercises the production ARM64 native YUV path against the independent Kotlin
 * implementation using identical source bytes, non-zero buffer positions,
 * padded row strides, and interleaved-style chroma pixel strides.
 */
class NativeYuvPreprocessorInstrumentedTest : TestCase() {

    fun testNeonPreprocessorMatchesKotlinReferenceAcrossRotationsAndStrides() {
        assertTrue("Native preprocessing library was not loaded", NativeYoloScoreReducer.available)

        val width = 16
        val height = 12
        val yRowStride = 20
        val chromaRowStride = 18
        val chromaWidth = width / 2
        val chromaHeight = height / 2
        val random = Random(0x5955564E)

        val y = ByteArray(yRowStride * height) { (16 + random.nextInt(220)).toByte() }
        val u = ByteArray(chromaRowStride * chromaHeight) { (16 + random.nextInt(225)).toByte() }
        val v = ByteArray(chromaRowStride * chromaHeight) { (16 + random.nextInt(225)).toByte() }

        // Fill only actual chroma samples; intervening bytes model pixelStride=2.
        for (row in 0 until chromaHeight) {
            for (column in 0 until chromaWidth) {
                u[row * chromaRowStride + column * 2] = (16 + random.nextInt(225)).toByte()
                v[row * chromaRowStride + column * 2] = (16 + random.nextInt(225)).toByte()
            }
        }

        for (rotation in listOf(0, 90, 180, 270)) {
            val nativeFrame = TestFrame(
                width, height, rotation,
                listOf(
                    directPlane(y, yRowStride, 1),
                    directPlane(u, chromaRowStride, 2),
                    directPlane(v, chromaRowStride, 2),
                ),
            )
            val referenceFrame = TestFrame(
                width, height, rotation,
                listOf(
                    heapPlane(y, yRowStride, 1),
                    heapPlane(u, chromaRowStride, 2),
                    heapPlane(v, chromaRowStride, 2),
                ),
            )

            val native = YuvLetterboxPreprocessor().process(nativeFrame, 32, 32)
            val reference = YuvLetterboxPreprocessor().process(referenceFrame, 32, 32)
            assertEquals("Transform differs for rotation=$rotation", reference.transform, native.transform)
            assertEquals(reference.tensor.data.size, native.tensor.data.size)
            reference.tensor.data.indices.forEach { index ->
                assertEquals(
                    "Tensor mismatch rotation=$rotation index=$index",
                    reference.tensor.data[index],
                    native.tensor.data[index],
                    1.1f / 255f,
                )
            }
        }
    }

    private fun directPlane(bytes: ByteArray, rowStride: Int, pixelStride: Int): FramePlane {
        val prefix = 3
        val buffer = ByteBuffer.allocateDirect(prefix + bytes.size + 5)
        repeat(prefix) { buffer.put(0) }
        buffer.put(bytes)
        buffer.position(prefix)
        buffer.limit(prefix + bytes.size)
        return FramePlane(buffer, rowStride, pixelStride)
    }

    private fun heapPlane(bytes: ByteArray, rowStride: Int, pixelStride: Int): FramePlane {
        val padded = ByteArray(bytes.size + 8)
        bytes.copyInto(padded, destinationOffset = 3)
        val buffer = ByteBuffer.wrap(padded)
        buffer.position(3)
        buffer.limit(3 + bytes.size)
        return FramePlane(buffer, rowStride, pixelStride)
    }

    private class TestFrame(
        override val width: Int,
        override val height: Int,
        override val rotationDegrees: Int,
        override val planes: List<FramePlane>,
    ) : VideoFrame {
        override val pixelFormat: PixelFormat = PixelFormat.YUV_420_888
        override val timestampNs: Long = 1L
        override fun close() = Unit
    }
}
