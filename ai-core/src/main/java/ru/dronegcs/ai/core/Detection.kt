package ru.dronegcs.ai.core

/** Bounding box normalized to the original source frame. */
data class NormalizedBox(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
) {
    init {
        require(left in 0f..1f && top in 0f..1f)
        require(right in left..1f && bottom in top..1f)
    }
}

data class Detection(
    val classId: Int,
    val label: String,
    val confidence: Float,
    val box: NormalizedBox,
    val trackId: Long? = null,
    /** Canonical association class; null when the detector uses source-class matching. */
    val canonicalClassId: Int? = null,
    /** Ordered source-class transitions observed for this track, including the current class. */
    val sourceClassHistory: List<Int> = emptyList(),
)

data class InferenceResult(
    val frameTimestampNs: Long,
    val inferenceStartedNs: Long,
    val inferenceCompletedNs: Long,
    val detections: List<Detection>,
    val sourceWidth: Int = 0,
    val sourceHeight: Int = 0,
    /** Optional backend-specific diagnostics for development/test screens. */
    val diagnostics: String? = null,
    /** Clockwise rotation from source-buffer coordinates to upright preview coordinates. */
    val sourceRotationDegrees: Int = 0,
    /** elapsedRealtimeNanos at source/analyzer delivery; 0 when unavailable. */
    val frameReceivedNs: Long = 0L,
    /** Start of source-frame preprocessing; 0 when unavailable. */
    val preprocessStartedNs: Long = 0L,
    /** Completion of source-frame preprocessing; 0 when unavailable. */
    val preprocessCompletedNs: Long = 0L,
    /** LatestFrameProcessor acceptance time; 0 when unavailable. */
    val processorSubmittedNs: Long = 0L,
    /** Time the bounded preprocess worker selected this frame; 0 when unavailable. */
    val preprocessWorkerStartedNs: Long = 0L,
    /** False when this frame only advanced GMC/tracking without running YOLO. */
    val detectorExecuted: Boolean = true,
    /** Mean valid GPU GMC flow displacement in half-resolution pixels. */
    val gmcMotionMagnitudePx: Float = 0f,
    /** YOLO candidates before Rust association; empty when neural inference was skipped. */
    val yoloCandidates: List<Detection> = emptyList(),
    /** Router-assigned source frame identity; 0 when the frame bypassed the router. */
    val frameSequenceNumber: Long = 0L,
)
