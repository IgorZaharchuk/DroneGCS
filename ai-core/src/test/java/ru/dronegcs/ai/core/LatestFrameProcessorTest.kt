package ru.dronegcs.ai.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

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

    private class FakeFrame(
        override val timestampNs: Long,
        private val closeLatch: CountDownLatch? = null,
    ) : VideoFrame {
        override val width = 2
        override val height = 2
        override val pixelFormat = PixelFormat.NV21
        override val planes = listOf(FramePlane(ByteBuffer.allocate(6), 2, 1))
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
