package ru.dronegcs.ai.core

import android.os.Process
import android.os.SystemClock
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.ArrayDeque
import java.util.Locale

/**
 * Bounded latest-frame consumer.
 *
 * Classic detectors use one serial worker. PipelinedDetector instances use a
 * source/preprocess worker and a separate serial inference worker. At most one
 * source frame and one prepared frame wait; newer frames replace stale work.
 */
private fun processorMonotonicNowNs(): Long = try {
    SystemClock.elapsedRealtimeNanos()
} catch (_: RuntimeException) {
    // Android framework stubs throw in local JVM unit tests; nanoTime is monotonic there.
    System.nanoTime()
}

private class ProcessorQueuedVideoFrame(
    private val delegate: VideoFrame,
    override val processorSubmittedNs: Long,
) : VideoFrame {
    @Volatile private var workerStartedNs: Long = 0L
    override val preprocessWorkerStartedNs: Long get() = workerStartedNs
    fun markPreprocessWorkerStarted(atNs: Long) { workerStartedNs = atNs }
    override val width get() = delegate.width
    override val height get() = delegate.height
    override val pixelFormat get() = delegate.pixelFormat
    override val timestampNs get() = delegate.timestampNs
    override val sequenceNumber get() = delegate.sequenceNumber
    override val receivedAtNs get() = delegate.receivedAtNs
    override val rotationDegrees get() = delegate.rotationDegrees
    override val colorStandard get() = delegate.colorStandard
    override val fullRange get() = delegate.fullRange
    override val colorMetadataSource get() = delegate.colorMetadataSource
    override val planes get() = delegate.planes
    override fun close() = delegate.close()
}

private class SequencedPreparedAiFrame(
    override val delegate: PreparedAiFrame,
    override val frameSequenceNumber: Long,
) : DelegatingPreparedAiFrame {
    override val frameTimestampNs get() = delegate.frameTimestampNs
    override val frameReceivedNs get() = delegate.frameReceivedNs
    override val preprocessStartedNs get() = delegate.preprocessStartedNs
    override val preprocessCompletedNs get() = delegate.preprocessCompletedNs
    override val processorSubmittedNs get() = delegate.processorSubmittedNs
    override val preprocessWorkerStartedNs get() = delegate.preprocessWorkerStartedNs
    override val sourceWidth get() = delegate.sourceWidth
    override val sourceHeight get() = delegate.sourceHeight
    override val sourceRotationDegrees get() = delegate.sourceRotationDegrees
    override fun close() = delegate.close()
}

class LatestFrameProcessor(
    private val detector: Detector,
    private val onResult: (InferenceResult) -> Unit,
    private val onError: (Throwable) -> Unit = {},
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "dronegcs-ai-inference").apply { isDaemon = true }
    },
    private val preprocessExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "dronegcs-ai-preprocess").apply { isDaemon = true }
    },
    private val stopOnError: Boolean = false,
    private val shouldRunNeuralInference: ((VideoFrame) -> Boolean)? = null,
) : AutoCloseable {
    private val lock = Any()
    private val pipelineMetrics = RollingPipelineMetrics()
    private val pipelinedDetector = detector as? PipelinedDetector
    private var pendingFrame: VideoFrame? = null
    private var pendingPrepared: PreparedAiFrame? = null
    private var workerScheduled = pipelinedDetector == null
    private var preprocessScheduled = false
    private var inferenceScheduled = false
    private var initialized = false
    private var closed = false
    private val closeCallbackLock = Any()
    private var detectorCloseComplete = false
    private val closeCallbacks = mutableListOf<() -> Unit>()

    @Volatile var submittedFrames: Long = 0
        private set
    @Volatile var replacedFrames: Long = 0
        private set
    @Volatile var processedFrames: Long = 0
        private set
    @Volatile var failedFrames: Long = 0
        private set
    @Volatile var droppedFrames: Long = 0
        private set

    init {
        executor.execute {
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_MORE_FAVORABLE) }
            try {
                detector.initialize()
                val schedulePreprocess = synchronized(lock) {
                    initialized = true
                    shouldSchedulePreprocessLocked()
                }
                if (pipelinedDetector == null) {
                    drainFrames()
                } else if (schedulePreprocess) {
                    schedulePreprocessDrain()
                }
            } catch (error: Throwable) {
                failInitialization(error)
            }
        }
    }

    /** Transfers ownership of every submitted frame to this processor. */
    fun submit(frame: VideoFrame) {
        val queuedFrame = ProcessorQueuedVideoFrame(frame, processorMonotonicNowNs())
        var toClose: VideoFrame? = null
        var scheduleClassic = false
        var schedulePreprocess = false
        synchronized(lock) {
            if (closed) {
                toClose = queuedFrame
            } else {
                submittedFrames++
                toClose = pendingFrame
                if (toClose != null) replacedFrames++
                pendingFrame = queuedFrame
                if (pipelinedDetector == null) {
                    if (initialized && !workerScheduled) {
                        workerScheduled = true
                        scheduleClassic = true
                    }
                } else {
                    schedulePreprocess = shouldSchedulePreprocessLocked()
                }
            }
        }
        toClose?.close()
        if (scheduleClassic) {
            try {
                executor.execute { drainFrames() }
            } catch (error: java.util.concurrent.RejectedExecutionException) {
                rejectClassicSchedule(error)
            }
        }
        if (schedulePreprocess) schedulePreprocessDrain()
    }

    private fun shouldSchedulePreprocessLocked(): Boolean {
        if (closed || !initialized || pipelinedDetector == null ||
            preprocessScheduled || pendingFrame == null
        ) return false
        preprocessScheduled = true
        return true
    }

    private fun schedulePreprocessDrain() {
        try {
            preprocessExecutor.execute { drainPreprocessFrames() }
        } catch (error: java.util.concurrent.RejectedExecutionException) {
            rejectPreprocessSchedule(error)
        }
    }

    private fun rejectClassicSchedule(error: java.util.concurrent.RejectedExecutionException) {
        val abandoned = synchronized(lock) {
            workerScheduled = false
            pendingFrame.also { pendingFrame = null }
        }
        closeFrameSafely(abandoned)
        onErrorSafely(error)
    }

    private fun rejectPreprocessSchedule(error: java.util.concurrent.RejectedExecutionException) {
        val abandoned = synchronized(lock) {
            preprocessScheduled = false
            pendingFrame.also { pendingFrame = null }
        }
        closeFrameSafely(abandoned)
        onErrorSafely(error)
    }

    private fun rejectInferenceSchedule(error: java.util.concurrent.RejectedExecutionException) {
        val abandoned = synchronized(lock) {
            inferenceScheduled = false
            pendingPrepared.also { pendingPrepared = null }
        }
        closePreparedSafely(abandoned)
        onErrorSafely(error)
    }

    private fun closeFrameSafely(frame: VideoFrame?) {
        try {
            frame?.close()
        } catch (error: Throwable) {
            onErrorSafely(error)
        }
    }

    private fun closePreparedSafely(frame: PreparedAiFrame?) {
        try {
            frame?.close()
        } catch (error: Throwable) {
            onErrorSafely(error)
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
                val inferenceStageStartedNs = System.nanoTime()
                val rawResult = if (detector is CadencedDetector) {
                    detector.detect(
                        frame,
                        runNeuralInference = shouldRunNeuralInference?.invoke(frame) ?: true,
                    )
                } else {
                    detector.detect(frame)
                }
                val inferenceStageCompletedNs = System.nanoTime()
                check(rawResult.frameTimestampNs == frame.timestampNs) {
                    "Detector returned timestamp ${rawResult.frameTimestampNs} for frame ${frame.timestampNs}"
                }
                check(rawResult.frameSequenceNumber == 0L || rawResult.frameSequenceNumber == frame.sequenceNumber) {
                    "Detector returned sequence ${rawResult.frameSequenceNumber} for frame ${frame.sequenceNumber}"
                }
                pipelineMetrics.recordInference(inferenceStageStartedNs,inferenceStageCompletedNs,rawResult)
                val measuredResult = rawResult.copy(diagnostics = rawResult.diagnostics + "; " + pipelineMetrics.snapshot())
                val result = measuredResult.copy(frameSequenceNumber = frame.sequenceNumber)
                processedFrames++
                try {
                    onResult(result)
                } catch (callbackError: Throwable) {
                    onErrorSafely(callbackError)
                }
            } catch (error: Throwable) {
                failedFrames++
                onErrorSafely(error)
                if (stopOnError) closeAsync()
            } finally {
                try {
                    frame.close()
                } catch (closeError: Throwable) {
                    onErrorSafely(closeError)
                }
            }
        }
    }

    private fun drainPreprocessFrames() {
        val pipeline = pipelinedDetector ?: return
        while (true) {
            val selection = synchronized(lock) {
                if (pendingPrepared != null) {
                    val skipped = pendingFrame
                    pendingFrame = null
                    if (skipped == null) preprocessScheduled = false
                    null to skipped
                } else {
                    val next = pendingFrame
                    pendingFrame = null
                    if (next == null) preprocessScheduled = false
                    next to null
                }
            }
            val skippedBeforePreprocess = selection.second
            if (skippedBeforePreprocess != null) {
                droppedFrames++
                try { skippedBeforePreprocess.close() } catch (error: Throwable) { onErrorSafely(error) }
                continue
            }
            val frame = selection.first ?: return
            (frame as? ProcessorQueuedVideoFrame)?.markPreprocessWorkerStarted(processorMonotonicNowNs())

            var prepared: PreparedAiFrame? = null
            val preprocessStageStartedNs = System.nanoTime()
            try {
                val runNeuralInference = shouldRunNeuralInference?.invoke(frame) ?: true
                prepared = pipeline.preprocess(frame, runNeuralInference)
                    ?.let { SequencedPreparedAiFrame(it, frame.sequenceNumber) }
                if (prepared == null) droppedFrames++
            } catch (error: Throwable) {
                failedFrames++
                onErrorSafely(error)
            } finally {
                pipelineMetrics.recordPreprocess(preprocessStageStartedNs,System.nanoTime())
                try {
                    frame.close()
                } catch (closeError: Throwable) {
                    onErrorSafely(closeError)
                }
            }

            if (prepared != null) {
                var closeNew = false
                var scheduleInference = false
                synchronized(lock) {
                    if (closed) {
                        closeNew = true
                    } else {
                        check(pendingPrepared == null) {
                            "Prepared frame replacement would break temporal GMC-to-tracker association"
                        }
                        pendingPrepared = prepared
                        if (!inferenceScheduled) {
                            inferenceScheduled = true
                            scheduleInference = true
                        }
                    }
                }
                if (closeNew) prepared.close()
                if (scheduleInference) {
                    try {
                        executor.execute { drainPreparedFrames() }
                    } catch (error: java.util.concurrent.RejectedExecutionException) {
                        rejectInferenceSchedule(error)
                    }
                }
            }
        }
    }

    private fun drainPreparedFrames() {
        val pipeline = pipelinedDetector ?: return
        while (true) {
            val prepared = synchronized(lock) {
                val next = pendingPrepared
                pendingPrepared = null
                if (next == null) inferenceScheduled = false
                next
            } ?: return

            try {
                val inferenceStageStartedNs = System.nanoTime()
                val rawResult = pipeline.detectPrepared(prepared)
                val inferenceStageCompletedNs = System.nanoTime()
                check(rawResult.frameTimestampNs == prepared.frameTimestampNs) {
                    "Prepared detector returned timestamp ${rawResult.frameTimestampNs} for frame ${prepared.frameTimestampNs}"
                }
                check(rawResult.frameSequenceNumber == 0L || rawResult.frameSequenceNumber == prepared.frameSequenceNumber) {
                    "Prepared detector returned sequence ${rawResult.frameSequenceNumber} for frame ${prepared.frameSequenceNumber}"
                }
                pipelineMetrics.recordInference(inferenceStageStartedNs,inferenceStageCompletedNs,rawResult)
                val measuredResult = rawResult.copy(diagnostics = rawResult.diagnostics + "; " + pipelineMetrics.snapshot())
                val result = measuredResult.copy(frameSequenceNumber = prepared.frameSequenceNumber)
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
                    prepared.close()
                } catch (closeError: Throwable) {
                    onErrorSafely(closeError)
                }
            }
        }
    }

    private fun registerCloseCallback(callback: (() -> Unit)?) {
        if (callback == null) return
        val invokeNow = synchronized(closeCallbackLock) {
            if (detectorCloseComplete) {
                true
            } else {
                closeCallbacks += callback
                false
            }
        }
        if (invokeNow) invokeCloseCallback(callback)
    }

    private fun completeDetectorClose() {
        val callbacks = synchronized(closeCallbackLock) {
            if (detectorCloseComplete) return
            detectorCloseComplete = true
            closeCallbacks.toList().also { closeCallbacks.clear() }
        }
        callbacks.forEach(::invokeCloseCallback)
    }

    private fun invokeCloseCallback(callback: () -> Unit) {
        try {
            callback()
        } catch (error: Throwable) {
            onErrorSafely(error)
        }
    }

    private fun failInitialization(error: Throwable) {
        val abandoned = synchronized(lock) {
            closed = true
            workerScheduled = false
            preprocessScheduled = false
            inferenceScheduled = false
            val frame = pendingFrame
            val prepared = pendingPrepared
            pendingFrame = null
            pendingPrepared = null
            frame to prepared
        }
        abandoned.first?.close()
        abandoned.second?.close()
        onErrorSafely(error)
        preprocessExecutor.shutdownNow()
        try {
            detector.close()
        } catch (closeError: Throwable) {
            onErrorSafely(closeError)
        } finally {
            completeDetectorClose()
        }
        executor.shutdown()
    }

    private fun onErrorSafely(error: Throwable) {
        try {
            onError(error)
        } catch (_: Throwable) {
            // Consumer callbacks must not terminate worker threads.
        }
    }

    override fun close() = closeAsync()

    /**
     * Closes the detector after all in-flight work has stopped, then invokes
     * [onClosed]. This is used when replacing a hardware-backed detector so
     * two HTP sessions never overlap.
     */
    fun closeAsync(onClosed: (() -> Unit)? = null) {
        registerCloseCallback(onClosed)
        val abandoned = synchronized(lock) {
            if (closed) return
            closed = true
            val frame = pendingFrame
            val prepared = pendingPrepared
            pendingFrame = null
            pendingPrepared = null
            frame to prepared
        }
        abandoned.first?.close()
        abandoned.second?.close()

        if (pipelinedDetector == null) {
            try {
                executor.execute {
                    try {
                        detector.close()
                    } catch (error: Throwable) {
                        onErrorSafely(error)
                    } finally {
                        completeDetectorClose()
                    }
                }
            } catch (error: Throwable) {
                onErrorSafely(error)
                try {
                    detector.close()
                } catch (closeError: Throwable) {
                    onErrorSafely(closeError)
                } finally {
                    completeDetectorClose()
                }
            } finally {
                executor.shutdown()
            }
            preprocessExecutor.shutdown()
            return
        }

        // Do not close detector resources while preprocessing or HTP inference
        // is still using them. The inference executor serializes close after run().
        preprocessExecutor.shutdown()
        Thread({
            try {
                preprocessExecutor.awaitTermination(Long.MAX_VALUE, TimeUnit.NANOSECONDS)
                executor.execute {
                    try {
                        detector.close()
                    } catch (error: Throwable) {
                        onErrorSafely(error)
                    } finally {
                        completeDetectorClose()
                        executor.shutdown()
                    }
                }
            } catch (error: Throwable) {
                onErrorSafely(error)
                try {
                    detector.close()
                } catch (closeError: Throwable) {
                    onErrorSafely(closeError)
                } finally {
                    completeDetectorClose()
                    executor.shutdown()
                }
            }
        }, "dronegcs-ai-pipeline-close").apply { isDaemon = true }.start()
    }
}

private class RollingPipelineMetrics(
    private val windowNs: Long = TimeUnit.SECONDS.toNanos(5),
    private val maxAgeSamples: Int = 256,
) {
    private data class Interval(val startNs: Long,val endNs: Long)
    private val lock = Any()
    private val preprocessIntervals = ArrayDeque<Interval>()
    private val inferenceIntervals = ArrayDeque<Interval>()
    private val completionTimes = ArrayDeque<Long>()
    private val frameAgesMs = ArrayDeque<Double>()

    fun recordPreprocess(startNs: Long,endNs: Long) = synchronized(lock) {
        if(endNs>=startNs) preprocessIntervals.addLast(Interval(startNs,endNs))
        while(preprocessIntervals.size>512) preprocessIntervals.removeFirst()
    }

    fun recordInference(startNs: Long,endNs: Long,result: InferenceResult) = synchronized(lock) {
        if(endNs>=startNs) inferenceIntervals.addLast(Interval(startNs,endNs))
        while(inferenceIntervals.size>512) inferenceIntervals.removeFirst()
        completionTimes.addLast(System.nanoTime())
        if(result.frameReceivedNs>0L&&result.inferenceCompletedNs>=result.frameReceivedNs) {
            frameAgesMs.addLast((result.inferenceCompletedNs-result.frameReceivedNs)/1_000_000.0)
            while(frameAgesMs.size>maxAgeSamples) frameAgesMs.removeFirst()
        }
    }

    fun snapshot(): String = synchronized(lock) {
        val now=System.nanoTime()
        val cutoff=now-windowNs
        while(preprocessIntervals.isNotEmpty()&&preprocessIntervals.first().endNs<cutoff) preprocessIntervals.removeFirst()
        while(inferenceIntervals.isNotEmpty()&&inferenceIntervals.first().endNs<cutoff) inferenceIntervals.removeFirst()
        while(completionTimes.isNotEmpty()&&completionTimes.first()<cutoff) completionTimes.removeFirst()
        val firstSample=minOf(
            preprocessIntervals.firstOrNull()?.startNs ?: now,
            inferenceIntervals.firstOrNull()?.startNs ?: now,
            completionTimes.firstOrNull() ?: now,
        )
        val windowStart=maxOf(cutoff,firstSample)
        val elapsedNs=(now-windowStart).coerceAtLeast(1L)
        fun busyNs(intervals: ArrayDeque<Interval>): Long = intervals.sumOf {
            (minOf(now,it.endNs)-maxOf(windowStart,it.startNs)).coerceAtLeast(0L)
        }
        val preprocessPct=(busyNs(preprocessIntervals).toDouble()/elapsedNs*100.0).coerceIn(0.0,100.0)
        val inferencePct=(busyNs(inferenceIntervals).toDouble()/elapsedNs*100.0).coerceIn(0.0,100.0)
        val throughput=if(completionTimes.size>=2) {
            (completionTimes.size-1)*1_000_000_000.0/(completionTimes.last()-completionTimes.first()).coerceAtLeast(1L)
        } else 0.0
        val p95=if(frameAgesMs.isEmpty()) Double.NaN else {
            val sorted=frameAgesMs.sorted()
            sorted[(kotlin.math.ceil(sorted.size*0.95).toInt()-1).coerceIn(0,sorted.lastIndex)]
        }
        val overlapNs = preprocessIntervals.sumOf { preprocess ->
            inferenceIntervals.sumOf { inference ->
                val overlapStart = maxOf(windowStart, preprocess.startNs, inference.startNs)
                val overlapEnd = minOf(now, preprocess.endNs, inference.endNs)
                (overlapEnd - overlapStart).coerceAtLeast(0L)
            }
        }
        val overlapMs = overlapNs / 1_000_000.0
        val overlapPct = (overlapNs.toDouble() / elapsedNs * 100.0).coerceIn(0.0, 100.0)
        String.format(Locale.US,"pipelineThroughputFps=%.2f;p95FrameAgeMs=%.2f;preprocessOccupancyPct=%.1f;inferenceOccupancyPct=%.1f;preprocessInferenceOverlapMs=%.2f;preprocessInferenceOverlapPct=%.1f",
            throughput,p95,preprocessPct,inferencePct,overlapMs,overlapPct,
        )
    }
}
