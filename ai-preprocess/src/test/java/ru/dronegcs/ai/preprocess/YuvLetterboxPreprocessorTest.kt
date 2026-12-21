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
                FramePlane(ByteBuffer.wrap(intArrayOf(124, 126, 128, 130).map { it.toByte() }.toByteArray()), 2, 1),
                FramePlane(ByteBuffer.wrap(intArrayOf(130, 128, 126, 124).map { it.toByte() }.toByteArray()), 2, 1),
            ),
        )
        assertMatchesReference(frame, tolerance = 0.01f)
    }

    @Test
    fun packedYuyvPreprocessorMatchesReferenceReader() {
        val frame = FakeFrame(
            width = 4,
            height = 2,
            pixelFormat = PixelFormat.YUYV,
            planes = listOf(
                FramePlane(
                    ByteBuffer.wrap(byteArrayOf(
                        82, 90.toByte(), 82, 240.toByte(),
                        82, 90.toByte(), 82, 240.toByte(),
                        82, 90.toByte(), 82, 240.toByte(),
                        82, 90.toByte(), 82, 240.toByte(),
                    )),
                    rowStride = 8,
                    pixelStride = 2,
                ),
            ),
        )
        assertMatchesReference(frame, tolerance = 0.0001f)
    }

    @Test
    fun rotationIsAppliedBeforeLetterboxAndSwapsSourceDimensions() {
        val frame = FakeFrame(
            width = 4,
            height = 2,
            pixelFormat = PixelFormat.YUV_420_888,
            planes = listOf(
                FramePlane(ByteBuffer.wrap(byteArrayOf(
                    90.toByte(), 100.toByte(), 110.toByte(), 120.toByte(),
                    130.toByte(), 140.toByte(), 150.toByte(), 160.toByte(),
                )), 4, 1),
                FramePlane(ByteBuffer.wrap(byteArrayOf(128.toByte(), 128.toByte())), 2, 1),
                FramePlane(ByteBuffer.wrap(byteArrayOf(128.toByte(), 128.toByte())), 2, 1),
            ),
            rotationDegrees = 90,
        )
        val actual = YuvLetterboxPreprocessor().process(frame, 8, 8)
        assertEquals(2, actual.transform.sourceWidth)
        assertEquals(4, actual.transform.sourceHeight)

        val raw = Yuv420Reader().toRgbTensor(frame)
        val rotatedData = FloatArray(raw.data.size)
        val rawPixels = raw.width * raw.height
        val outWidth = raw.height
        val outHeight = raw.width
        val outPixels = outWidth * outHeight
        for (y in 0 until outHeight) {
            for (x in 0 until outWidth) {
                val sx = y
                val sy = raw.height - 1 - x
                val sourceIndex = sy * raw.width + sx
                val targetIndex = y * outWidth + x
                for (channel in 0..2) {
                    rotatedData[channel * outPixels + targetIndex] =
                        raw.data[channel * rawPixels + sourceIndex]
                }
            }
        }
        val expected = Letterbox().apply(RgbTensor(outWidth, outHeight, rotatedData), 8, 8)
        assertEquals(expected.transform, actual.transform)
        expected.tensor.data.indices.forEach { index ->
            assertEquals(expected.tensor.data[index], actual.tensor.data[index], 0.01f)
        }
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
        override val rotationDegrees: Int = 0,
    ) : VideoFrame {
        override val timestampNs: Long = 1L
        override fun close() = Unit
    }
}
