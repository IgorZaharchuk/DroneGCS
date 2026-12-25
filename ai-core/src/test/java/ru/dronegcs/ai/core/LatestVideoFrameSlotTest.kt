package ru.dronegcs.ai.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger

class LatestVideoFrameSlotTest {
    @Test
    fun replacingPendingFrameClosesOldLeaseAndKeepsOnlyNewest() {
        val slot = LatestVideoFrameSlot()
        val first = FakeFrame(1L)
        val second = FakeFrame(2L)

        assertTrue(slot.offer(first))
        assertTrue(slot.offer(second))

        assertEquals(1, first.closeCount.get())
        assertSame(second, slot.takeLatest())
        assertEquals(1L, slot.replacedFrames.get())
        assertEquals(1L, slot.takenFrames.get())

        slot.close()
        assertEquals(0, second.closeCount.get())
        second.close()
        assertEquals(1, second.closeCount.get())
    }

    @Test
    fun closeReleasesPendingLeaseAndRejectsFutureOffers() {
        val slot = LatestVideoFrameSlot()
        val pending = FakeFrame(1L)
        val rejected = FakeFrame(2L)

        slot.offer(pending)
        slot.close()
        slot.close()

        assertEquals(1, pending.closeCount.get())
        assertNull(slot.takeLatest())
        assertFalse(slot.offer(rejected))
        assertEquals(1, rejected.closeCount.get())
        assertEquals(1L, slot.rejectedFrames.get())
    }

    @Test
    fun takenLeaseIsOwnedByConsumerAndNotClosedBySlot() {
        val slot = LatestVideoFrameSlot()
        val frame = FakeFrame(1L)
        slot.offer(frame)

        val taken = slot.takeLatest()
        slot.close()

        assertSame(frame, taken)
        assertEquals(0, frame.closeCount.get())
        taken!!.close()
        assertEquals(1, frame.closeCount.get())
    }

    private class FakeFrame(override val timestampNs: Long) : VideoFrame {
        val closeCount = AtomicInteger()
        override val width = 16
        override val height = 16
        override val pixelFormat = PixelFormat.YUV_420_888
        override val planes = listOf(
            FramePlane(ByteBuffer.allocateDirect(256), 16, 1),
            FramePlane(ByteBuffer.allocateDirect(64), 8, 1),
            FramePlane(ByteBuffer.allocateDirect(64), 8, 1),
        )
        override fun close() { closeCount.incrementAndGet() }
    }
}
