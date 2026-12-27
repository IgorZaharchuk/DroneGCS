package ru.dronegcs.ai.core

/**
 * A frame after source pixels have been converted into backend-ready input.
 * The prepared object owns any reusable staging storage until close().
 */
interface PreparedAiFrame : AutoCloseable {
    val frameTimestampNs: Long
    /** Router-assigned source identity retained across preprocessing; 0 if unavailable. */
    val frameSequenceNumber: Long get() = 0L
    val frameReceivedNs: Long
    /** Start of preprocessing, in elapsedRealtimeNanos clock domain. */
    val preprocessStartedNs: Long get() = 0L
    /** Completion of preprocessing, in elapsedRealtimeNanos clock domain. */
    val preprocessCompletedNs: Long get() = 0L
    /** Processor acceptance timestamp, separate from source decode/analyzer delivery. */
    val processorSubmittedNs: Long get() = 0L
    /** Time the bounded preprocess worker selected this frame. */
    val preprocessWorkerStartedNs: Long get() = 0L
    val sourceWidth: Int
    val sourceHeight: Int
    val sourceRotationDegrees: Int
}

/**
 * Optional two-stage detector contract. Preprocessing may run concurrently
 * with the previous frame's serialized accelerator inference.
 */
interface PipelinedDetector : Detector {
    /** Returns null when no staging slot is free; the source frame is still caller-owned. */
    fun preprocess(frame: VideoFrame): PreparedAiFrame?

    /** Cadenced variant; implementations may omit the expensive detector tensor when false. */
    fun preprocess(frame: VideoFrame, runNeuralInference: Boolean): PreparedAiFrame? = preprocess(frame)

    fun detectPrepared(frame: PreparedAiFrame): InferenceResult

    override fun detect(frame: VideoFrame): InferenceResult {
        val prepared = preprocess(frame)
            ?: throw IllegalStateException("No prepared-frame buffer is available")
        return try {
            detectPrepared(prepared)
        } finally {
            prepared.close()
        }
    }
}


/** A metadata-preserving view around another prepared frame. */
interface DelegatingPreparedAiFrame : PreparedAiFrame {
    val delegate: PreparedAiFrame
}
