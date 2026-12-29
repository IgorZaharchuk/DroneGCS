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
    private val lifecycleClassifier = TrackLifecycleClassifier()
    private val processor = LatestFrameProcessor(
        detector = detector,
        onResult = { result ->
            val lifecycle = lifecycleClassifier.update(
                timestampNs = result.frameTimestampNs,
                detections = result.detections,
                sourceWidth = result.sourceWidth,
                sourceHeight = result.sourceHeight,
                cameraMotionMagnitudePx = result.gmcMotionMagnitudePx,
            )
            cadence.onTrackingResult(
                timestampNs = result.frameTimestampNs,
                trackIdsByClass = lifecycle.effectiveTrackIdsByClass,
                motionMagnitudePx = result.gmcMotionMagnitudePx,
                detectorExecuted = result.detectorExecuted,
                yoloCandidateClassIds = result.yoloCandidates.map { it.canonicalClassId ?: it.classId }.toSet(),
                exitedTrackIds = lifecycle.exitedTrackIds,
                reassignedTrackIds = lifecycle.reassignedTrackIds,
            )
            val cadenceDetails = cadence.diagnosticsSnapshot(result.frameTimestampNs)
            val lifecycleDetails = lifecycle.events.joinToString("|") {
                "${it.kind}(id=${it.trackId},class=${it.classId},${it.detail})"
            }.ifBlank { "none" }
            val combinedDiagnostics = listOfNotNull(result.diagnostics, cadenceDetails, "track_lifecycle=$lifecycleDetails")
                .joinToString("; ")
            onResult(result.copy(diagnostics = combinedDiagnostics))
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
