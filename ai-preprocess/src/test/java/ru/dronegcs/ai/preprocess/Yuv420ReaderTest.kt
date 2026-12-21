package ru.dronegcs.ai.preprocess

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import ru.dronegcs.ai.core.FramePlane
import ru.dronegcs.ai.core.PixelFormat
import ru.dronegcs.ai.core.VideoFrame
import java.nio.ByteBuffer

class Yuv420ReaderTest {
    private val reader = Yuv420Reader()

    @Test
    fun nv21RespectsBufferPositionAndRowStride() {
        // Prefix=4, Y rows have stride 4, followed by one VU row.
        val bytes = byteArrayOf(
            99, 99, 99, 99,
            16, 16, 88, 88,
            16, 16, 88, 88,
            128.toByte(), 128.toByte(), 77, 77,
        )
        val plane = FramePlane(ByteBuffer.wrap(bytes).apply { position(4); limit(16) }, 4, 1)
        val tensor = reader.toRgbTensor(FakeFrame(2, 2, PixelFormat.NV21, listOf(plane)))
        repeat(4) { index ->
            assertEquals(0f, tensor.data[index], 0.01f)
            assertEquals(0f, tensor.data[4 + index], 0.01f)
            assertEquals(0f, tensor.data[8 + index], 0.01f)
        }
    }

    @Test
    fun yuv420888RespectsIndependentPixelStrides() {
        val y = FramePlane(ByteBuffer.wrap(byteArrayOf(16, 16, 16, 16)), 2, 1)
        val u = FramePlane(ByteBuffer.wrap(byteArrayOf(128.toByte(), 0, 55, 0)), 4, 2)
        val v = FramePlane(ByteBuffer.wrap(byteArrayOf(128.toByte(), 0, 66, 0)), 4, 2)
        val tensor = reader.toRgbTensor(FakeFrame(2, 2, PixelFormat.YUV_420_888, listOf(y, u, v)))
        assertEquals(0f, tensor.red(0, 0), 0.01f)
        assertEquals(0f, tensor.green(1, 1), 0.01f)
        assertEquals(0f, tensor.blue(0, 1), 0.01f)
    }

    @Test
    fun yuyvReadsPacked422WithBufferOffsetAndRowStride() {
        // Prefix=2, each row has 4 active YUYV bytes and 2 bytes of padding.
        // Y=82, U=90, V=240 is a BT.601 limited-range red sample.
        val bytes = byteArrayOf(
            7, 7,
            82, 90.toByte(), 82, 240.toByte(), 99, 99,
            82, 90.toByte(), 82, 240.toByte(), 88, 88,
        )
        val plane = FramePlane(
            ByteBuffer.wrap(bytes).apply { position(2); limit(bytes.size) },
            rowStride = 6,
            pixelStride = 2,
        )
        val tensor = reader.toRgbTensor(
            FakeFrame(2, 2, PixelFormat.YUYV, listOf(plane)),
        )
        repeat(4) { index ->
            assertEquals(1f, tensor.data[index], 0.02f)
            assertEquals(0f, tensor.data[4 + index], 0.02f)
            assertEquals(0f, tensor.data[8 + index], 0.02f)
        }
    }

    @Test
    fun rejectsOddWidthYuyv() {
        val frame = FakeFrame(
            3, 2, PixelFormat.YUYV,
            listOf(FramePlane(ByteBuffer.allocate(12), 6, 2)),
        )
        assertThrows(IllegalArgumentException::class.java) { reader.toRgbTensor(frame) }
    }

    @Test
    fun convertsBt601LimitedRangeRedSample() {
        // BT.601 limited-range red: Y=82, U=90, V=240.
        val y = FramePlane(ByteBuffer.wrap(byteArrayOf(82, 82, 82, 82)), 2, 1)
        val u = FramePlane(ByteBuffer.wrap(byteArrayOf(90.toByte())), 1, 1)
        val v = FramePlane(ByteBuffer.wrap(byteArrayOf(240.toByte())), 1, 1)
        val tensor = reader.toRgbTensor(
            FakeFrame(2, 2, PixelFormat.YUV_420_888, listOf(y, u, v)),
        )
        assertEquals(1f, tensor.red(0, 0), 0.02f)
        assertEquals(0f, tensor.green(0, 0), 0.02f)
        assertEquals(0f, tensor.blue(0, 0), 0.02f)
    }

    @Test
    fun nv21UsesVuChromaOrder() {
        // BT.601 red sample: NV21 stores V first, then U.
        val bytes = byteArrayOf(
            82, 82, 82, 82,
            240.toByte(), 90.toByte(),
        )
        val plane = FramePlane(ByteBuffer.wrap(bytes), 2, 1)
        val tensor = reader.toRgbTensor(FakeFrame(2, 2, PixelFormat.NV21, listOf(plane)))
        assertEquals(1f, tensor.red(0, 0), 0.02f)
        assertEquals(0f, tensor.green(0, 0), 0.02f)
        assertEquals(0f, tensor.blue(0, 0), 0.02f)
    }

    @Test
    fun supportsBt709LimitedRange() {
        // BT.709 limited-range red: Y=63, U=102, V=240.
        val y = FramePlane(ByteBuffer.wrap(byteArrayOf(63, 63, 63, 63)), 2, 1)
        val u = FramePlane(ByteBuffer.wrap(byteArrayOf(102.toByte())), 1, 1)
        val v = FramePlane(ByteBuffer.wrap(byteArrayOf(240.toByte())), 1, 1)
        val tensor = Yuv420Reader(YuvColorMatrix.BT709_LIMITED).toRgbTensor(
            FakeFrame(2, 2, PixelFormat.YUV_420_888, listOf(y, u, v)),
        )
        assertEquals(1f, tensor.red(0, 0), 0.02f)
        assertEquals(0f, tensor.green(0, 0), 0.02f)
        assertEquals(0f, tensor.blue(0, 0), 0.02f)
    }

    @Test
    fun rejectsMissingPlanes() {
        val frame = FakeFrame(2, 2, PixelFormat.YUV_420_888,
            listOf(FramePlane(ByteBuffer.allocate(4), 2, 1)))
        assertThrows(IllegalArgumentException::class.java) { reader.toRgbTensor(frame) }
    }

    @Test
    fun rejectsPlaneBufferOverrun() {
        val frame = FakeFrame(2, 2, PixelFormat.NV21,
            listOf(FramePlane(ByteBuffer.wrap(byteArrayOf(16, 16, 16, 16)), 2, 1)))
        assertThrows(IllegalArgumentException::class.java) { reader.toRgbTensor(frame) }
    }

    private class FakeFrame(
        override val width: Int,
        override val height: Int,
        override val pixelFormat: PixelFormat,
        override val planes: List<FramePlane>,
    ) : VideoFrame {
        override val timestampNs: Long = 123L
        override fun close() = Unit
    }
}
