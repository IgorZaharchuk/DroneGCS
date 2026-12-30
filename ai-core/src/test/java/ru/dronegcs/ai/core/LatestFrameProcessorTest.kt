package ru.dronegcs.ai.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.util.Collections
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class LatestFrameProcessorTest {
    @Test
    fun replacesStalePendingFrameAndClosesEveryFrame() {
        val firstStarted = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val allClosed = CountDownLatch(3)
        val processed = Collections.synchronizedList(mutableListOf<Long>())
        val frames = (1L..3L).map { FakeFrame(it, allClosed) }
        val detector = object : Detector {
            override val backendName = "test"
            override fun initialize() = Unit
            override fun detect(frame: VideoFrame): InferenceResult {
                if (frame.timestampNs == 1L) {
                    firstStarted.countDown()
                    check(releaseFirst.await(2, TimeUnit.SECONDS))
                }
                processed += frame.timestampNs
                return InferenceResult(frame.timestampNs, 10L, 20L, emptyList())
            }
            override fun close() = Unit
        }
        val completed = CountDownLatch(2)
        val processor = LatestFrameProcessor(detector, { completed.countDown() })

        processor.submit(frames[0])
        assertTrue(firstStarted.await(2, TimeUnit.SECONDS))
        processor.submit(frames[1])
        processor.submit(frames[2])
        releaseFirst.countDown()

        assertTrue(completed.await(2, TimeUnit.SECONDS))
        assertTrue(allClosed.await(2, TimeUnit.SECONDS))
        processor.close()
        assertEquals(listOf(1L, 3L), processed.toList())
        assertEquals(1L, processor.replacedFrames)
        assertTrue(frames.all { it.closed })
    }

    @Test
    fun carriesRouterSequenceThroughClassicInferenceResult() {
        val completed = CountDownLatch(1)
        val sequence = AtomicReference<Long>()
        val detector = object : Detector {
            override val backendName = "sequence-test"
            override fun initialize() = Unit
            override fun detect(frame: VideoFrame) =
                InferenceResult(frame.timestampNs, 1L, 2L, emptyList())
            override fun close() = Unit
        }
        val processor = LatestFrameProcessor(
            detector = detector,
            onResult = { result ->
                sequence.set(result.frameSequenceNumber)
                completed.countDown()
            },
        )
        val router = VideoFrameRouter()
        val subscription = router.subscribe(processor::submit)

        router.publish(FakeFrame(123L))

        assertTrue(completed.await(2, TimeUnit.SECONDS))
        assertEquals(1L, sequence.get())
        subscription.close()
        router.close()
        processor.close()
    }

    @Test
    fun rejectsDetectorResultWithMismatchedFrameTimestamp() {
        val failed = CountDownLatch(1)
        val resultDelivered = java.util.concurrent.atomic.AtomicBoolean(false)
        val detector = object : Detector {
            override val backendName = "timestamp-test"
            override fun initialize() = Unit
            override fun detect(frame: VideoFrame) =
                InferenceResult(frame.timestampNs + 1L, 1L, 2L, emptyList())
            override fun close() = Unit
        }
        val processor = LatestFrameProcessor(
            detector = detector,
            onResult = { resultDelivered.set(true) },
            onError = { failed.countDown() },
        )

        processor.submit(FakeFrame(456L))

        assertTrue(failed.await(2, TimeUnit.SECONDS))
        assertTrue(!resultDelivered.get())
        processor.close()
    }

    @Test
    fun appliesNeuralInferenceGateOnlyToCadencedDetectors() {
        val flags = Collections.synchronizedList(mutableListOf<Boolean>())
        val firstResult = CountDownLatch(1)
        val secondResult = CountDownLatch(1)
        val detector = object : CadencedDetector {
            override val backendName = "cadenced-test"
            override fun initialize() = Unit
            override fun detect(frame: VideoFrame, runNeuralInference: Boolean): InferenceResult {
                flags += runNeuralInference
                return InferenceResult(
                    frameTimestampNs = frame.timestampNs,
                    inferenceStartedNs = 1L,
                    inferenceCompletedNs = 2L,
                    detections = emptyList(),
                    detectorExecuted = runNeuralInference,
                )
            }
            override fun close() = Unit
        }
        val processor = LatestFrameProcessor(
            detector = detector,
            onResult = { result ->
                if (result.frameTimestampNs == 1L) firstResult.countDown()
                if (result.frameTimestampNs == 2L) secondResult.countDown()
            },
            shouldRunNeuralInference = { it.timestampNs % 2L == 0L },
        )

        processor.submit(FakeFrame(1L))
        assertTrue(firstResult.await(2, TimeUnit.SECONDS))
        processor.submit(FakeFrame(2L))
        assertTrue(secondResult.await(2, TimeUnit.SECONDS))
        processor.close()
        assertEquals(listOf(false, true), flags.toList())
    }

    @Test
    fun serializesDetectorAndTrackerFrameTransactions() {
        val firstStarted = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val secondStarted = CountDownLatch(1)
        val bothCompleted = CountDownLatch(2)
        val active = java.util.concurrent.atomic.AtomicInteger(0)
        val maxActive = java.util.concurrent.atomic.AtomicInteger(0)
        val detector = object : CadencedDetector {
            override val backendName = "serial-cv-test"
            override fun initialize() = Unit
            override fun detect(frame: VideoFrame, runNeuralInference: Boolean): InferenceResult {
                val now = active.incrementAndGet()
                maxActive.updateAndGet { previous -> maxOf(previous, now) }
                try {
                    if (frame.timestampNs == 1L) {
                        firstStarted.countDown()
                        check(releaseFirst.await(2, TimeUnit.SECONDS))
                    } else {
                        secondStarted.countDown()
                    }
                    return InferenceResult(
                        frameTimestampNs = frame.timestampNs,
                        inferenceStartedNs = 1L,
                        inferenceCompletedNs = 2L,
                        detections = emptyList(),
                        detectorExecuted = runNeuralInference,
                    )
                } finally {
                    active.decrementAndGet()
                }
            }
            override fun close() = Unit
        }
        val processor = LatestFrameProcessor(
            detector = detector,
            onResult = { bothCompleted.countDown() },
            shouldRunNeuralInference = { it.timestampNs == 1L },
        )

        processor.submit(FakeFrame(1L))
        assertTrue(firstStarted.await(2, TimeUnit.SECONDS))
        processor.submit(FakeFrame(2L))
        assertTrue(!secondStarted.await(100, TimeUnit.MILLISECONDS))
        releaseFirst.countDown()

        assertTrue(secondStarted.await(2, TimeUnit.SECONDS))
        assertTrue(bothCompleted.await(2, TimeUnit.SECONDS))
        processor.close()
        assertEquals(1, maxActive.get())
    }

    @Test
    fun invokesCloseCallbackWhenProcessorWasAlreadyClosed() {
        val initialized = CountDownLatch(1)
        val detectorClosed = CountDownLatch(1)
        val detector = object : Detector {
            override val backendName = "test"
            override fun initialize() { initialized.countDown() }
            override fun detect(frame: VideoFrame) =
                InferenceResult(frame.timestampNs, 1L, 2L, emptyList())
            override fun close() { detectorClosed.countDown() }
        }
        val processor = LatestFrameProcessor(detector, {})
        assertTrue(initialized.await(2, TimeUnit.SECONDS))

        val firstClose = CountDownLatch(1)
        processor.closeAsync { firstClose.countDown() }
        assertTrue(firstClose.await(2, TimeUnit.SECONDS))
        assertTrue(detectorClosed.await(2, TimeUnit.SECONDS))

        val secondClose = CountDownLatch(1)
        processor.closeAsync { secondClose.countDown() }
        assertTrue(secondClose.await(2, TimeUnit.SECONDS))
    }

    @Test
    fun closesFrameSubmittedAfterProcessorClosed() {
        val detector = object : Detector {
            override val backendName = "test"
            override fun initialize() = Unit
            override fun detect(frame: VideoFrame) =
                InferenceResult(frame.timestampNs, 1L, 2L, emptyList())
            override fun close() = Unit
        }
        val processor = LatestFrameProcessor(detector, {})
        processor.close()
        val frame = FakeFrame(9L)
        processor.submit(frame)
        assertTrue(frame.closed)
    }

    @Test
    fun closesPendingSourceFrameWhenPreprocessExecutorRejects() {
        val initialized = CountDownLatch(1)
        val errorReported = CountDownLatch(1)
        val detector = object : PipelinedDetector {
            override val backendName = "test-pipeline"
            override fun initialize() { initialized.countDown() }
            override fun preprocess(frame: VideoFrame): PreparedAiFrame? =
                throw AssertionError("Rejected preprocess task must not run")
            override fun detectPrepared(frame: PreparedAiFrame) =
                InferenceResult(frame.frameTimestampNs, 1L, 2L, emptyList())
            override fun close() = Unit
        }
        val processor = LatestFrameProcessor(
            detector = detector,
            onResult = {},
            onError = { errorReported.countDown() },
            preprocessExecutor = RejectingExecutor(),
        )
        assertTrue(initialized.await(2, TimeUnit.SECONDS))

        val frame = FakeFrame(10L)
        processor.submit(frame)

        assertTrue(errorReported.await(2, TimeUnit.SECONDS))
        assertTrue(frame.closed)
        processor.close()
    }

    @Test
    fun closesPreparedFrameAndResetsInferenceScheduleWhenExecutorRejects() {
        val initialized = CountDownLatch(1)
        val errorReported = CountDownLatch(1)
        val preparedRef = AtomicReference<FakePreparedFrame?>()
        val detector = object : PipelinedDetector {
            override val backendName = "test-pipeline"
            override fun initialize() { initialized.countDown() }
            override fun preprocess(frame: VideoFrame): PreparedAiFrame =
                FakePreparedFrame(frame.timestampNs).also(preparedRef::set)
            override fun detectPrepared(frame: PreparedAiFrame) =
                InferenceResult(frame.frameTimestampNs, 1L, 2L, emptyList())
            override fun close() = Unit
        }
        val inferenceExecutor = ToggleExecutor()
        val processor = LatestFrameProcessor(
            detector = detector,
            onResult = {},
            onError = { errorReported.countDown() },
            executor = inferenceExecutor,
        )
        assertTrue(initialized.await(2, TimeUnit.SECONDS))
        inferenceExecutor.reject = true

        val frame = FakeFrame(11L)
        processor.submit(frame)

        assertTrue(errorReported.await(2, TimeUnit.SECONDS))
        assertTrue(frame.closed)
        assertTrue(preparedRef.get()?.closed == true)
        processor.close()
    }

    @Test
    fun reportsThroughputFrameAgeAndIndependentStageOccupancy() {
        val completed = CountDownLatch(1)
        val diagnostics = AtomicReference<String>()
        val detector = object : PipelinedDetector {
            override val backendName = "pipeline-metrics-test"
            override fun initialize() = Unit
            override fun preprocess(frame: VideoFrame): PreparedAiFrame =
                FakePreparedFrame(frame.timestampNs, frame.timestampNs)
            override fun detectPrepared(frame: PreparedAiFrame) = InferenceResult(
                frameTimestampNs = frame.frameTimestampNs,
                inferenceStartedNs = frame.frameTimestampNs + 50_000_000L,
                inferenceCompletedNs = frame.frameTimestampNs + 200_000_000L,
                detections = emptyList(),
                frameReceivedNs = frame.frameReceivedNs,
            )
            override fun close() = Unit
        }
        val processor = LatestFrameProcessor(
            detector = detector,
            onResult = { result -> diagnostics.set(result.diagnostics); completed.countDown() },
        )
        processor.submit(FakeFrame(1_000_000_000L))
        assertTrue(completed.await(2, TimeUnit.SECONDS))
        processor.close()
        val report = requireNotNull(diagnostics.get())
        assertTrue(report.contains("pipelineThroughputFps="))
        assertTrue(report.contains("p95FrameAgeMs=200.00"))
        assertTrue(report.contains("preprocessOccupancyPct="))
        assertTrue(report.contains("inferenceOccupancyPct="))
        assertTrue(report.contains("preprocessInferenceOverlapMs="))
        assertTrue(report.contains("preprocessInferenceOverlapPct="))
    }
    @Test
    fun dropsSourceFramesBeforeGmcWhenAPreparedFrameIsWaitingForInference() {
        val preprocessCalls = Collections.synchronizedList(mutableListOf<Long>())
        val inferenceCalls = Collections.synchronizedList(mutableListOf<Long>())
        val firstInferenceStarted = CountDownLatch(1)
        val secondPreprocessReturning = CountDownLatch(1)
        val releaseFirstInference = CountDownLatch(1)
        val results = CountDownLatch(2)
        val detector = object : PipelinedDetector {
            override val backendName = "temporal-pipeline-test"
            override fun initialize() = Unit
            override fun preprocess(frame: VideoFrame): PreparedAiFrame {
                preprocessCalls += frame.timestampNs
                if (frame.timestampNs == 2L) secondPreprocessReturning.countDown()
                return FakePreparedFrame(frame.timestampNs)
            }
            override fun detectPrepared(frame: PreparedAiFrame): InferenceResult {
                inferenceCalls += frame.frameTimestampNs
                if (frame.frameTimestampNs == 1L) {
                    firstInferenceStarted.countDown()
                    check(releaseFirstInference.await(2, TimeUnit.SECONDS))
                }
                results.countDown()
                return InferenceResult(frame.frameTimestampNs, 1L, 2L, emptyList())
            }
            override fun close() = Unit
        }
        val processor = LatestFrameProcessor(detector, onResult = {})
        processor.submit(FakeFrame(1L))
        assertTrue(firstInferenceStarted.await(2, TimeUnit.SECONDS))
        processor.submit(FakeFrame(2L))
        assertTrue(secondPreprocessReturning.await(2, TimeUnit.SECONDS))
        val skipped = FakeFrame(3L)
        processor.submit(skipped)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (!skipped.closed && System.nanoTime() < deadline) Thread.yield()
        assertTrue(skipped.closed)
        assertEquals(listOf(1L, 2L), preprocessCalls.toList())
        releaseFirstInference.countDown()
        assertTrue(results.await(2, TimeUnit.SECONDS))
        processor.close()
        assertEquals(listOf(1L, 2L), inferenceCalls.toList())
    }
    @Test
    fun preservesSequenceThroughDelegatingPreparedFrame() {
        val completed = CountDownLatch(1)
        val deliveredSequence = AtomicReference<Long>()
        val detector = object : PipelinedDetector {
            override val backendName = "prepared-wrapper-sequence-test"
            override fun initialize() = Unit
            override fun preprocess(frame: VideoFrame): PreparedAiFrame =
                FakePreparedFrame(frame.timestampNs, frame.receivedAtNs, frame.sequenceNumber)
            override fun detectPrepared(frame: PreparedAiFrame): InferenceResult {
                check(frame is DelegatingPreparedAiFrame)
                assertEquals(frame.frameSequenceNumber, frame.delegate.frameSequenceNumber)
                deliveredSequence.set(frame.frameSequenceNumber)
                return InferenceResult(
                    frameTimestampNs = frame.frameTimestampNs,
                    inferenceStartedNs = 1L,
                    inferenceCompletedNs = 2L,
                    detections = emptyList(),
                    frameSequenceNumber = frame.frameSequenceNumber,
                )
            }
            override fun close() = Unit
        }
        val processor = LatestFrameProcessor(
            detector = detector,
            onResult = { completed.countDown() },
        )
        val router = VideoFrameRouter()
        val subscription = router.subscribe(processor::submit)

        router.publish(FakeFrame(789L))

        assertTrue(completed.await(2, TimeUnit.SECONDS))
        assertEquals(1L, deliveredSequence.get())
        subscription.close()
        router.close()
        processor.close()
    }

    @Test
    fun appliesNeuralInferenceGateToPipelinedDetectors() {
        val flags = Collections.synchronizedList(mutableListOf<Boolean>())
        val completed = CountDownLatch(2)
        val firstResult = CountDownLatch(1)
        val detector = object : PipelinedDetector {
            override val backendName = "cadenced-pipeline-test"
            override fun initialize() = Unit
            override fun preprocess(frame: VideoFrame): PreparedAiFrame =
                FakePreparedFrame(frame.timestampNs)
            override fun preprocess(frame: VideoFrame, runNeuralInference: Boolean): PreparedAiFrame {
                flags += runNeuralInference
                return FakePreparedFrame(frame.timestampNs)
            }
            override fun detectPrepared(frame: PreparedAiFrame) = InferenceResult(
                frameTimestampNs = frame.frameTimestampNs,
                inferenceStartedNs = 1L,
                inferenceCompletedNs = 2L,
                detections = emptyList(),
            )
            override fun close() = Unit
        }
        val processor = LatestFrameProcessor(
            detector = detector,
            onResult = { result ->
                if (result.frameTimestampNs == 1L) firstResult.countDown()
                completed.countDown()
            },
            shouldRunNeuralInference = { it.timestampNs % 2L == 0L },
        )

        processor.submit(FakeFrame(1L))
        assertTrue(firstResult.await(2, TimeUnit.SECONDS))
        processor.submit(FakeFrame(2L))

        assertTrue(completed.await(2, TimeUnit.SECONDS))
        processor.close()
        assertEquals(listOf(false, true), flags.toList())
    }
    @Test
    fun measuresPreprocessOverlapWithPreviousInference() {
        val firstInferenceStarted = CountDownLatch(1)
        val firstInferenceCompleted = CountDownLatch(1)
        val releaseFirstInference = CountDownLatch(1)
        val secondPreprocessStarted = CountDownLatch(1)
        val releaseSecondPreprocess = CountDownLatch(1)
        val secondPreprocessCompleted = CountDownLatch(1)
        val secondPreprocessMetricsRecorded = CountDownLatch(1)
        val delegatePreprocessExecutor = Executors.newSingleThreadExecutor()
        val observedPreprocessExecutor = object : AbstractExecutorService() {
            override fun execute(command: Runnable) {
                delegatePreprocessExecutor.execute {
                    try {
                        command.run()
                    } finally {
                        if (secondPreprocessCompleted.count == 0L) {
                            secondPreprocessMetricsRecorded.countDown()
                        }
                    }
                }
            }
            override fun shutdown() = delegatePreprocessExecutor.shutdown()
            override fun shutdownNow() = delegatePreprocessExecutor.shutdownNow()
            override fun isShutdown() = delegatePreprocessExecutor.isShutdown
            override fun isTerminated() = delegatePreprocessExecutor.isTerminated
            override fun awaitTermination(timeout: Long, unit: TimeUnit) =
                delegatePreprocessExecutor.awaitTermination(timeout, unit)
        }
        val results = CountDownLatch(2)
        val secondDiagnostics = AtomicReference<String>()
        val detector = object : PipelinedDetector {
            override val backendName = "pipeline-overlap-test"
            override fun initialize() = Unit
            override fun preprocess(frame: VideoFrame): PreparedAiFrame {
                if (frame.timestampNs == 2L) {
                    secondPreprocessStarted.countDown()
                    check(releaseSecondPreprocess.await(2, TimeUnit.SECONDS))
                    secondPreprocessCompleted.countDown()
                }
                return FakePreparedFrame(frame.timestampNs, frame.timestampNs)
            }
            override fun detectPrepared(frame: PreparedAiFrame): InferenceResult {
                if (frame.frameTimestampNs == 1L) {
                    firstInferenceStarted.countDown()
                    check(releaseFirstInference.await(2, TimeUnit.SECONDS))
                }
                return InferenceResult(
                    frameTimestampNs = frame.frameTimestampNs,
                    inferenceStartedNs = 1L,
                    inferenceCompletedNs = 2L,
                    detections = emptyList(),
                    frameReceivedNs = frame.frameReceivedNs,
                )
            }
            override fun close() = Unit
        }
        val processor = LatestFrameProcessor(
            detector = detector,
            onResult = { result ->
                if (result.frameTimestampNs == 1L) firstInferenceCompleted.countDown()
                if (result.frameTimestampNs == 2L) secondDiagnostics.set(result.diagnostics)
                results.countDown()
            },
            preprocessExecutor = observedPreprocessExecutor,
        )

        processor.submit(FakeFrame(1L))
        assertTrue(firstInferenceStarted.await(2, TimeUnit.SECONDS))
        processor.submit(FakeFrame(2L))
        assertTrue(secondPreprocessStarted.await(2, TimeUnit.SECONDS))

        // Finish inference while frame 2 is still inside preprocess. This makes
        // the cross-stage interval overlap deterministic rather than timing-based.
        releaseFirstInference.countDown()
        assertTrue(firstInferenceCompleted.await(2, TimeUnit.SECONDS))
        releaseSecondPreprocess.countDown()

        assertTrue(secondPreprocessMetricsRecorded.await(2, TimeUnit.SECONDS))
        assertTrue(results.await(2, TimeUnit.SECONDS))
        processor.close()
        val report = requireNotNull(secondDiagnostics.get())
        val overlap = Regex("preprocessInferenceOverlapMs=([0-9.]+)")
            .find(report)?.groupValues?.get(1)?.toDouble()
        assertTrue("Expected measured cross-frame stage overlap, report=$report", (overlap ?: 0.0) > 0.0)
    }

    private class FakePreparedFrame(
        override val frameTimestampNs: Long,
        override val frameReceivedNs: Long = 0L,
        override val frameSequenceNumber: Long = 0L,
    ) : PreparedAiFrame {
        override val sourceWidth = 2
        override val sourceHeight = 2
        override val sourceRotationDegrees = 0
        @Volatile var closed = false
            private set
        override fun close() { closed = true }
    }

    private class RejectingExecutor : AbstractExecutorService() {
        @Volatile private var stopped = false
        override fun execute(command: Runnable) {
            throw RejectedExecutionException("test rejection")
        }
        override fun shutdown() { stopped = true }
        override fun shutdownNow(): MutableList<Runnable> {
            stopped = true
            return mutableListOf()
        }
        override fun isShutdown() = stopped
        override fun isTerminated() = stopped
        override fun awaitTermination(timeout: Long, unit: TimeUnit) = stopped
    }

    private class ToggleExecutor : AbstractExecutorService() {
        private val delegate: ExecutorService = Executors.newSingleThreadExecutor()
        @Volatile var reject = false
        override fun execute(command: Runnable) {
            if (reject) throw RejectedExecutionException("test rejection")
            delegate.execute(command)
        }
        override fun shutdown() = delegate.shutdown()
        override fun shutdownNow(): MutableList<Runnable> = delegate.shutdownNow()
        override fun isShutdown() = delegate.isShutdown
        override fun isTerminated() = delegate.isTerminated
        override fun awaitTermination(timeout: Long, unit: TimeUnit) =
            delegate.awaitTermination(timeout, unit)
    }

    private class FakeFrame(
        override val timestampNs: Long,
        private val closeLatch: CountDownLatch? = null,
    ) : VideoFrame {
        override val width = 2
        override val height = 2
        override val pixelFormat = PixelFormat.YUV_420_888
        override val planes = listOf(
            FramePlane(ByteBuffer.allocate(4), 2, 1),
            FramePlane(ByteBuffer.allocate(1), 1, 1),
            FramePlane(ByteBuffer.allocate(1), 1, 1),
        )
        @Volatile var closed = false
            private set
        override fun close() {
            if (!closed) {
                closed = true
                closeLatch?.countDown()
            }
        }
    }
}
