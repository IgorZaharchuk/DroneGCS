package ru.dronegcs.ai.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger

class SharedVideoFrameTest {
    @Test
    fun keepsSourceAliveUntilOwnerAndEveryConsumerRelease() {
        val source = FakeFrame()
        val shared = SharedVideoFrame.wrap(source)
        val display = shared.acquire()
        val ai = shared.acquire()

        shared.close()
        assertEquals(0, source.closeCount.get())
        assertEquals(1, display.colorStandard)
        assertTrue(display.fullRange)
        assertEquals("test_dataspace", ai.colorMetadataSource)
        assertEquals(1920, display.width)
        assertEquals(1080, ai.height)

        display.close()
        assertEquals(0, source.closeCount.get())
        ai.close()

        assertEquals(1, source.closeCount.get())
    }

    @Test
    fun consumerCloseIsIdempotentAndDoesNotReleaseOtherLease() {
        val source = FakeFrame()
        val shared = SharedVideoFrame.wrap(source)
        val display = shared.acquire()
        val ai = shared.acquire()

        display.close()
        display.close()
        assertEquals(0, source.closeCount.get())

        shared.close()
        assertEquals(0, source.closeCount.get())
        ai.close()
        assertEquals(1, source.closeCount.get())
    }

    @Test
    fun ownerCloseIsIdempotentAndRejectsNewConsumers() {
        val source = FakeFrame()
        val shared = SharedVideoFrame.wrap(source)
        val lease = shared.acquire()

        shared.close()
        shared.close()
        assertFalse(source.closed)
        assertTrue(runCatching { shared.acquire() }.isFailure)

        lease.close()
        assertTrue(source.closed)
        assertEquals(1, source.closeCount.get())
    }

    private class FakeFrame : VideoFrame {
        val closeCount = AtomicInteger()
        val closed: Boolean get() = closeCount.get() != 0
        override val width = 1920
        override val height = 1080
        override val pixelFormat = PixelFormat.YUV_420_888
        override val timestampNs = 123456L
        override val colorStandard = 1
        override val fullRange = true
        override val colorMetadataSource = "test_dataspace"
        override val planes = listOf(
            FramePlane(ByteBuffer.allocate(4), 2, 1),
            FramePlane(ByteBuffer.allocate(1), 1, 1),
            FramePlane(ByteBuffer.allocate(1), 1, 1),
        )
        override fun close() { closeCount.incrementAndGet() }
    }
}
