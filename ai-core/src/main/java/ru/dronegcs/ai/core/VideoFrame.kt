package ru.dronegcs.ai.core

/**
 * Source-independent frame consumed by the AI pipeline.
 *
 * The source owns plane buffers until close() returns. A CameraX adapter may
 * close its ImageProxy here; a UVC adapter may return a pooled buffer.
 */
interface VideoFrame : AutoCloseable {
    val width: Int
    val height: Int
    val pixelFormat: PixelFormat
    /** Monotonic capture timestamp in nanoseconds. */
    val timestampNs: Long
    val planes: List<FramePlane>

    override fun close()
}
