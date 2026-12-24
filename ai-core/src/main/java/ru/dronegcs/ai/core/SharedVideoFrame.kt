package ru.dronegcs.ai.core

import java.util.concurrent.atomic.AtomicBoolean

/**
 * Reference-counted owner for one source frame shared by independent consumers.
 *
 * The creator owns the initial reference. Each consumer must acquire exactly one
 * lease and close it when it has finished reading the frame. Closing the owner
 * prevents new leases but does not invalidate leases already handed out.
 *
 * The underlying source frame is closed exactly once, after the owner and every
 * acquired lease have been closed. This keeps CameraX ImageProxy and pooled UVC
 * buffers alive until both presentation and AI have completed.
 */
class SharedVideoFrame private constructor(
    private val source: VideoFrame,
) : AutoCloseable {
    private val lock = Any()
    private var references = 1
    private var ownerClosed = false
    private var sourceClosed = false

    /**
     * Acquires a consumer-owned VideoFrame view.
     *
     * The returned lease has the same metadata and plane buffers as the source,
     * but its close() releases only this consumer's reference.
     */
    fun acquire(): VideoFrame = synchronized(lock) {
        check(!ownerClosed && !sourceClosed) {
            "Cannot acquire a frame after its owner has been closed"
        }
        references++
        Lease(source, this)
    }

    /** Releases the creator's reference. Safe to call more than once. */
    override fun close() {
        val closeSource = synchronized(lock) {
            if (ownerClosed) return
            ownerClosed = true
            releaseReferenceLocked()
        }
        if (closeSource) source.close()
    }

    private fun releaseLease() {
        val closeSource = synchronized(lock) {
            if (sourceClosed) return
            releaseReferenceLocked()
        }
        if (closeSource) source.close()
    }

    /** Must be called under [lock]. */
    private fun releaseReferenceLocked(): Boolean {
        check(references > 0) { "Shared frame reference count underflow" }
        references--
        if (references == 0) {
            sourceClosed = true
            return true
        }
        return false
    }

    private class Lease(
        private val source: VideoFrame,
        private val owner: SharedVideoFrame,
    ) : VideoFrame {
        private val closed = AtomicBoolean(false)

        override val width: Int get() = source.width
        override val height: Int get() = source.height
        override val pixelFormat: PixelFormat get() = source.pixelFormat
        override val timestampNs: Long get() = source.timestampNs
        override val sequenceNumber: Long get() = source.sequenceNumber
        override val receivedAtNs: Long get() = source.receivedAtNs
        override val rotationDegrees: Int get() = source.rotationDegrees
        override val colorStandard: Int get() = source.colorStandard
        override val fullRange: Boolean get() = source.fullRange
        override val colorMetadataSource: String get() = source.colorMetadataSource
        override val planes: List<FramePlane> get() = source.planes

        override fun close() {
            if (closed.compareAndSet(false, true)) owner.releaseLease()
        }
    }

    companion object {
        /** Wraps a frame; the caller must close the returned owner after acquiring consumers. */
        fun wrap(frame: VideoFrame): SharedVideoFrame = SharedVideoFrame(frame)
    }
}
