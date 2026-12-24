package ru.dronegcs.ai.core

/**
 * Source-independent owner of the adaptive CV cadence and the bounded AI worker.
 *
 * Source adapters are responsible only for obtaining a frame and satisfying its
 * buffer lifetime contract. They may gate before allocating/copying source memory
 * with shouldAcceptFrame(), then transfer accepted frames with submitAccepted().
 * offer() is the convenience path when a VideoFrame already exists.
 */
class SharedAiPipeline(
    detector: Detector,
    val cadence: AdaptiveCvCadenceController = AdaptiveCvCadenceController(),
    private val onResult: (InferenceResult) -> Unit,
    private val onError: (Throwable) -> Unit = {},
    stopOnError: Boolean = false,
    onDetectorGate: (Boolean) -> Unit = {},
) : AutoCloseable {
    private val processor = LatestFrameProcessor(
        detector = detector,
        onResult = { result ->
            cadence.onTrackingResult(
                timestampNs = result.frameTimestampNs,
                trackIdsByClass = result.detections.groupBy { it.canonicalClassId ?: it.classId }.mapValues { (_, items) ->
                    items.mapNotNull { it.trackId }.toSet()
                },
                motionMagnitudePx = result.gmcMotionMagnitudePx,
                detectorExecuted = result.detectorExecuted,
                yoloCandidateClassIds = result.yoloCandidates.map { it.canonicalClassId ?: it.classId }.toSet(),
            )
            val cadenceDetails = cadence.diagnosticsSnapshot(result.frameTimestampNs)
            onResult(result.copy(diagnostics = result.diagnostics + "; " + cadenceDetails))
        },
        onError = onError,
        stopOnError = stopOnError,
        shouldRunNeuralInference = { frame ->
            cadence.shouldRunDetector(frame.timestampNs).also(onDetectorGate)
        },
    )

    /** Cadence decision using the source's timestamp clock domain. */
    fun shouldAcceptFrame(timestampNs: Long): Boolean =
        cadence.shouldSubmitFrame(timestampNs)

    /** Transfers ownership of an already accepted frame to the common worker. */
    fun submitAccepted(frame: VideoFrame) = processor.submit(frame)

    /** Applies common cadence, closing rejected frames immediately. */
    fun offer(frame: VideoFrame): Boolean {
        if (!shouldAcceptFrame(frame.timestampNs)) {
            frame.close()
            return false
        }
        submitAccepted(frame)
        return true
    }

    val submittedFrames: Long get() = processor.submittedFrames
    val replacedFrames: Long get() = processor.replacedFrames
    val processedFrames: Long get() = processor.processedFrames
    val failedFrames: Long get() = processor.failedFrames
    val droppedFrames: Long get() = processor.droppedFrames

    fun closeAsync(onClosed: (() -> Unit)? = null) = processor.closeAsync(onClosed)

    override fun close() = processor.close()
}
