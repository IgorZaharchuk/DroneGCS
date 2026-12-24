package ru.dronegcs.ai.core

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Single fan-out point for source frames shared by display, AI and future consumers.
 *
 * A source transfers ownership to [publish]. Each subscriber receives an independent
 * VideoFrame lease and owns closing it. The source frame is closed exactly once after
 * every subscriber has either accepted or rejected its lease.
 *
 * Subscribers must hand accepted leases to bounded downstream workers (for example
 * LatestFrameProcessor); this router never creates a worker or an unbounded queue.
 */
class VideoFrameRouter : AutoCloseable {
    private data class Subscriber(val onFrame: (VideoFrame) -> Unit)

    data class DispatchResult(
        val subscribers: Int,
        val delivered: Int,
        val failed: Int,
    )

    private val lock = Any()
    private val nextId = AtomicLong(1L)
    private val nextFrameSequence = AtomicLong(1L)
    private val subscribers = LinkedHashMap<Long, Subscriber>()
    private var closed = false

    val publishedFrames = AtomicLong(0L)
    val deliveredLeases = AtomicLong(0L)
    val failedDeliveries = AtomicLong(0L)
    val framesWithoutSubscribers = AtomicLong(0L)

    /** Registers a consumer. Closing the returned handle unregisters it. */
    fun subscribe(onFrame: (VideoFrame) -> Unit): AutoCloseable {
        val id = nextId.getAndIncrement()
        synchronized(lock) {
            check(!closed) { "VideoFrameRouter is closed" }
            subscribers[id] = Subscriber(onFrame)
        }
        return Subscription(this, id)
    }

    /**
     * Transfers [frame] into the shared frame graph. Every current subscriber gets
     * one lease. A throwing subscriber cannot leak its lease or block other consumers.
     */
    fun publish(frame: VideoFrame): DispatchResult {
        val targets = synchronized(lock) {
            if (closed) null else subscribers.values.toList()
        }
        if (targets == null) {
            frame.close()
            return DispatchResult(0, 0, 0)
        }
        publishedFrames.incrementAndGet()
        if (targets.isEmpty()) {
            framesWithoutSubscribers.incrementAndGet()
            frame.close()
            return DispatchResult(0, 0, 0)
        }

        val shared = SharedVideoFrame.wrap(SequencedFrame(frame, nextFrameSequence.getAndIncrement()))
        var delivered = 0
        var failed = 0
        try {
            targets.forEach { subscriber ->
                val lease = shared.acquire()
                try {
                    subscriber.onFrame(lease)
                    delivered++
                    deliveredLeases.incrementAndGet()
                } catch (error: Throwable) {
                    lease.close()
                    failed++
                    failedDeliveries.incrementAndGet()
                    if (error is Error) throw error
                }
            }
        } finally {
            shared.close()
        }
        return DispatchResult(targets.size, delivered, failed)
    }

    private fun unsubscribe(id: Long) {
        synchronized(lock) { subscribers.remove(id) }
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            subscribers.clear()
        }
    }

    private class SequencedFrame(
        private val source: VideoFrame,
        override val sequenceNumber: Long,
    ) : VideoFrame {
        override val width get() = source.width
        override val height get() = source.height
        override val pixelFormat get() = source.pixelFormat
        override val timestampNs get() = source.timestampNs
        override val receivedAtNs get() = source.receivedAtNs
        override val rotationDegrees get() = source.rotationDegrees
        override val colorStandard get() = source.colorStandard
        override val fullRange get() = source.fullRange
        override val colorMetadataSource get() = source.colorMetadataSource
        override val planes get() = source.planes
        override fun close() = source.close()
    }

    private class Subscription(
        private val router: VideoFrameRouter,
        private val id: Long,
    ) : AutoCloseable {
        private val closed = AtomicBoolean(false)
        override fun close() {
            if (closed.compareAndSet(false, true)) router.unsubscribe(id)
        }
    }
}
