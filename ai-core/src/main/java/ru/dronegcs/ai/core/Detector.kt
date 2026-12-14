package ru.dronegcs.ai.core

/** Backend-neutral detector lifecycle. Create and reuse off the UI thread. */
interface Detector : AutoCloseable {
    val backendName: String

    fun initialize()

    /** Called on a dedicated inference thread; calls are serialized by default. */
    fun detect(frame: VideoFrame): InferenceResult

    override fun close()
}
