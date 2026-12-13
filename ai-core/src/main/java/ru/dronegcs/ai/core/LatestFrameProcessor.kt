package ru.dronegcs.ai.core

import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Serial, best-effort inference consumer.
 *
 * At most one frame is being processed and one newest frame is waiting.
 * Submitting a newer frame replaces and closes the previous pending frame.
 * The caller transfers ownership of every submitted frame to this processor,
 * whether the frame is accepted, replaced, or rejected after close().
 */
class LatestFrameProcessor(
    private val detector: Detector,
    private val onResult: (InferenceResult) -> Unit,
    private val onError: (Throwable) -> Unit = {},
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "dronegcs-ai-inference").apply { isDaemon = true }
    },
) : AutoCloseable {
    private val lock = Any()
    private var pendingFrame: VideoFrame? = null
    private var workerScheduled = false
    private var closed = false

    @Volatile
    var submittedFrames: Long = 0
        private set

    @Volatile
    var replacedFrames: Long = 0
        private set

    @Volatile
    var processedFrames: Long = 0
        private set

    @Volatile
    var failedFrames: Long = 0
        private set

    init {
        // Detector initialization happens on the same worker as inference.
        executor.execute {
            try {
                detector.initialize()
                drainFrames()
            } catch (error: Throwable) {
                failInitialization(error)
            }
        }
        synchronized(lock) {
            workerScheduled = true
        }
    }

    /**
     * Transfers ownership of [frame] to this processor. This method is safe
     * to call from a camera callback and never waits for inference.
     */
    fun submit(frame: VideoFrame) {
        var replaced: VideoFrame? = null
        var scheduleWorker = false
        synchronized(lock) {
            if (closed) {
                replaced = frame
            } else {
                submittedFrames++
                replaced = pendingFrame
                if (replaced != null) replacedFrames++
                pendingFrame = frame
                if (!workerScheduled) {
                    workerScheduled = true
                    scheduleWorker = true
                }
            }
        }
        replaced?.close()
        if (scheduleWorker) {
            try {
                executor.execute { drainFrames() }
            } catch (error: Throwable) {
                failInitialization(error)
            }
        }
    }

    private fun drainFrames() {
        while (true) {
            val frame = synchronized(lock) {
                val next = pendingFrame
                pendingFrame = null
                if (next == null) workerScheduled = false
                next
            } ?: return

            try {
                val result = detector.detect(frame)
                processedFrames++
                try {
                    onResult(result)
                } catch (callbackError: Throwable) {
                    onErrorSafely(callbackError)
                }
            } catch (error: Throwable) {
                failedFrames++
                onErrorSafely(error)
            } finally {
                try {
                    frame.close()
                } catch (closeError: Throwable) {
                    onErrorSafely(closeError)
                }
            }
        }
    }

    private fun failInitialization(error: Throwable) {
        val abandoned = synchronized(lock) {
            closed = true
            workerScheduled = false
            pendingFrame.also { pendingFrame = null }
        }
        abandoned?.close()
        onErrorSafely(error)
        executor.shutdown()
    }

    private fun onErrorSafely(error: Throwable) {
        try {
            onError(error)
        } catch (_: Throwable) {
            // Consumer callbacks must not terminate the inference worker.
        }
    }

    override fun close() {
        val abandoned = synchronized(lock) {
            if (closed) return
            closed = true
            pendingFrame.also { pendingFrame = null }
        }
        abandoned?.close()
        // The worker finishes the in-flight frame before closing the detector.
        try {
            executor.execute {
                try {
                    detector.close()
                } catch (error: Throwable) {
                    onErrorSafely(error)
                }
            }
        } catch (error: Throwable) {
            onErrorSafely(error)
        } finally {
            executor.shutdown()
        }
    }
}
