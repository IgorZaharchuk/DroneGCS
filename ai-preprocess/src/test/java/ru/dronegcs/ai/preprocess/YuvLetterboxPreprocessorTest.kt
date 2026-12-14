package ru.dronegcs.ai.preprocess

import org.junit.Assert.assertEquals
import org.junit.Test
import ru.dronegcs.ai.core.FramePlane
import ru.dronegcs.ai.core.PixelFormat
import ru.dronegcs.ai.core.VideoFrame
import java.nio.ByteBuffer

class YuvLetterboxPreprocessorTest {
    @Test
    fun fusedPathMatchesReferenceTwoStagePath() {
        val frame = FakeFrame(
            width = 4,
            height = 2,
            pixelFormat = PixelFormat.YUV_420_888,
            planes = listOf(
                FramePlane(ByteBuffer.wrap(ByteArray(8) { 82 }), 4, 1),
                FramePlane(ByteBuffer.wrap(byteArrayOf(128.toByte(), 128.toByte())), 2, 1),
                FramePlane(ByteBuffer.wrap(byteArrayOf(128.toByte(), 128.toByte())), 2, 1),
            ),
        )
        assertMatchesReference(frame, tolerance = 0.0001f)
    }

    @Test
    fun yuvSpaceInterpolationMatchesRgbReferenceForVaryingSamples() {
        val frame = FakeFrame(
            width = 4,
            height = 4,
            pixelFormat = PixelFormat.YUV_420_888,
            planes = listOf(
                FramePlane(ByteBuffer.wrap(intArrayOf(
                    110, 112, 114, 116,
                    112, 114, 116, 118,
                    116, 118, 120, 122,
                    118, 120, 122, 124,
                ).map { it.toByte() }.toByteArray()), 4, 1),
                FramePlane(ByteBuffer.wrap(byteArrayOf(124, 126, 128, 130).map { it.toByte() }.toByteArray()), 2, 1),
                FramePlane(ByteBuffer.wrap(byteArrayOf(130, 128, 126, 124).map { it.toByte() }.toByteArray()), 2, 1),
            ),
        )
        assertMatchesReference(frame, tolerance = 0.01f)
    }

    private fun assertMatchesReference(frame: VideoFrame, tolerance: Float) {
        val reader = Yuv420Reader()
        val expected = Letterbox().apply(reader.toRgbTensor(frame), 8, 8)
        val actual = YuvLetterboxPreprocessor(reader).process(frame, 8, 8)

        assertEquals(expected.transform, actual.transform)
        expected.tensor.data.indices.forEach { index ->
            assertEquals(expected.tensor.data[index], actual.tensor.data[index], tolerance)
        }
    }

    private class FakeFrame(
        override val width: Int,
        override val height: Int,
        override val pixelFormat: PixelFormat,
        override val planes: List<FramePlane>,
    ) : VideoFrame {
        override val timestampNs: Long = 1L
        override fun close() = Unit
    }
}
