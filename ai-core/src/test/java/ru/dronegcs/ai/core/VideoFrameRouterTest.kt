package ru.dronegcs.ai.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger

class VideoFrameRouterTest {
    @Test
    fun fansOutIndependentLeasesAndClosesSourceAfterBothConsumers() {
        val router = VideoFrameRouter()
        val source = FakeFrame()
        var first: VideoFrame? = null
        var second: VideoFrame? = null
        val firstSubscription = router.subscribe { first = it }
        val secondSubscription = router.subscribe { second = it }

        val result = router.publish(source)

        assertEquals(2, result.subscribers)
        assertEquals(2, result.delivered)
        assertEquals(0, result.failed)
        assertEquals(0, source.closeCount.get())
        assertEquals(1920, first!!.width)
        assertEquals(1080, second!!.height)
        assertEquals(1L, first!!.sequenceNumber)
        assertEquals(1L, second!!.sequenceNumber)

        first!!.close()
        assertEquals(0, source.closeCount.get())
        second!!.close()
        assertEquals(1, source.closeCount.get())

        firstSubscription.close()
        secondSubscription.close()
        router.close()
    }

    @Test
    fun failingConsumerDoesNotLeakLeaseOrBlockOtherConsumers() {
        val router = VideoFrameRouter()
        val source = FakeFrame()
        var accepted: VideoFrame? = null
        router.subscribe { error("consumer failed") }
        router.subscribe { accepted = it }

        val result = router.publish(source)

        assertEquals(1, result.failed)
        assertEquals(1, result.delivered)
        assertEquals(1L, router.failedDeliveries.get())
        assertEquals(0, source.closeCount.get())
        accepted!!.close()
        assertEquals(1, source.closeCount.get())
    }

    @Test
    fun noSubscribersClosesTransferredFrameImmediately() {
        val router = VideoFrameRouter()
        val source = FakeFrame()

        val result = router.publish(source)

        assertEquals(0, result.subscribers)
        assertEquals(1, source.closeCount.get())
        assertEquals(1L, router.framesWithoutSubscribers.get())
    }

    @Test
    fun closingSubscriptionStopsFutureDelivery() {
        val router = VideoFrameRouter()
        val delivered = AtomicInteger()
        val subscription = router.subscribe { delivered.incrementAndGet(); it.close() }
        subscription.close()

        val source = FakeFrame()
        val result = router.publish(source)

        assertEquals(0, result.subscribers)
        assertEquals(0, delivered.get())
        assertTrue(source.closed)
    }

    private class FakeFrame : VideoFrame {
        val closeCount = AtomicInteger()
        val closed: Boolean get() = closeCount.get() != 0
        override val width = 1920
        override val height = 1080
        override val pixelFormat = PixelFormat.YUV_420_888
        override val timestampNs = 123456L
        override val planes = listOf(
            FramePlane(ByteBuffer.allocate(4), 2, 1),
            FramePlane(ByteBuffer.allocate(1), 1, 1),
            FramePlane(ByteBuffer.allocate(1), 1, 1),
        )
        override fun close() { closeCount.incrementAndGet() }
    }
}
