package ru.dronegcs.ai.core

/**
 * Source-independent frame consumed by the AI pipeline.
 *
 * The source owns plane buffers until close() returns. A CameraX adapter may
 * close its ImageProxy here; a UVC adapter may return a pooled buffer. Raw UVC
 * callbacks must transfer a bounded, independently-owned buffer to this frame
 * before returning to native code; a direct view of native preview memory is
 * valid only for the duration of that callback.
 */
interface VideoFrame : AutoCloseable {
    val width: Int
    val height: Int
    val pixelFormat: PixelFormat
    /** Monotonic capture timestamp in nanoseconds. */
    val timestampNs: Long
    /** Monotonic sequence assigned by the shared router; 0 means not routed. */
    val sequenceNumber: Long get() = 0L
    /** elapsedRealtimeNanos when the source made this frame available; file playback records decode-ready before PTS pacing. */
    val receivedAtNs: Long get() = 0L
    /** elapsedRealtimeNanos when the frame was accepted by LatestFrameProcessor; 0 when unavailable. */
    val processorSubmittedNs: Long get() = 0L
    /** elapsedRealtimeNanos when the preprocess worker dequeued this frame; 0 when unavailable. */
    val preprocessWorkerStartedNs: Long get() = 0L
    /** Clockwise rotation needed to display the source frame upright. */
    val rotationDegrees: Int get() = 0
    /** 0 = BT.601, 1 = BT.709, 2 = source standard/transfer unsupported by the SDR shader. */
    val colorStandard: Int get() = 0
    /** True for full-range YCbCr; false for limited range. */
    val fullRange: Boolean get() = false
    /** Origin of color metadata or the explicit fallback assumption. */
    val colorMetadataSource: String get() = "fallback_bt601_limited"
    val planes: List<FramePlane>

    override fun close()
}
