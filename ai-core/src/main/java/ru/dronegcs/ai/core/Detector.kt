package ru.dronegcs.ai.core

/** Backend-neutral detector lifecycle. Create and reuse off the UI thread. */
interface Detector : AutoCloseable {
    val backendName: String

    fun initialize()

    /** Called on a dedicated inference thread; calls are serialized by default. */
    fun detect(frame: VideoFrame): InferenceResult

    override fun close()
}

/**
 * Detector whose expensive neural inference can be skipped while temporal
 * motion compensation and tracking still advance on the supplied frame.
 */
interface CadencedDetector : Detector {
    fun detect(frame: VideoFrame, runNeuralInference: Boolean): InferenceResult

    override fun detect(frame: VideoFrame): InferenceResult =
        detect(frame, runNeuralInference = true)
}
