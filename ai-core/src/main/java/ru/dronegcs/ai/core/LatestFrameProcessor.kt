package ru.dronegcs.ai.core

import android.os.Process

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
    private var workerScheduled = true
    private var closed = false

    @Volatile var submittedFrames: Long = 0
        private set
    @Volatile var replacedFrames: Long = 0
        private set
    @Volatile var processedFrames: Long = 0
        private set
    @Volatile var failedFrames: Long = 0
        private set

    init {
        // Initialization and inference share one worker and never run on UI/camera threads.
        executor.execute {
            // Slightly favor real-time inference/preprocessing without elevating it
            // to display priority or risking starvation of camera and UI threads.
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_MORE_FAVORABLE) }
            try {
                detector.initialize()
                drainFrames()
            } catch (error: Throwable) {
                failInitialization(error)
            }
        }
    }

    /**
     * Transfers ownership of [frame] to this processor. Safe for camera callbacks:
     * it only swaps a reference and closes a stale frame; it never waits for inference.
     */
    fun submit(frame: VideoFrame) {
        var toClose: VideoFrame? = null
        var scheduleWorker = false
        synchronized(lock) {
            if (closed) {
                toClose = frame
            } else {
                submittedFrames++
                toClose = pendingFrame
                if (toClose != null) replacedFrames++
                pendingFrame = frame
                if (!workerScheduled) {
                    workerScheduled = true
                    scheduleWorker = true
                }
            }
        }
        toClose?.close()
        if (scheduleWorker) {
            try {
                executor.execute { drainFrames() }
            } catch (error: java.util.concurrent.RejectedExecutionException) {
                // A concurrent close() may shut down the executor after submit()
                // releases the lock but before it schedules this drain. close()
                // has already queued detector.close(); never close the backend here,
                // because this code may be running on a camera callback thread.
                onErrorSafely(error)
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
        try {
            detector.close()
        } catch (closeError: Throwable) {
            onErrorSafely(closeError)
        }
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
        // The executor serializes this after initialization/in-flight inference.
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
