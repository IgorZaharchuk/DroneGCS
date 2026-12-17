package ru.dronegcs.testlab

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.SystemClock
import ru.dronegcs.ai.core.FramePlane
import ru.dronegcs.ai.core.PixelFormat
import ru.dronegcs.ai.core.VideoFrame
import java.nio.ByteBuffer

/**
 * Reproducible virtual video source backed by the published Testvideo release.
 * MediaCodec decodes the clip and frames are copied directly from YUV planes to NV21.
 */
internal class VirtualVideoSource(
    context: Context,
    private val startPositionUs: Long = 0L,
) : AutoCloseable {
    private val extractor = MediaExtractor().apply {
        context.assets.openFd(TEST_VIDEO_ASSET).use { descriptor ->
            setDataSource(
                descriptor.fileDescriptor,
                descriptor.startOffset,
                descriptor.length,
            )
        }
    }
    private val trackIndex: Int
    private val format: MediaFormat
    private var decoder: MediaCodec
    private var inputEos = false
    private var outputEos = false
    private val info = MediaCodec.BufferInfo()
    var decodedFrames: Long = 0
        private set
    var nextFrameWallNs: Long = 0
        private set
    var conversionWallNs: Long = 0
        private set
    var timedFrameCount: Long = 0
        private set
    val sourceWidth: Int
    val sourceHeight: Int

    init {
        trackIndex = (0 until extractor.trackCount).firstOrNull {
            extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
        } ?: error("Testvideo contains no video track")
        extractor.selectTrack(trackIndex)
        if (startPositionUs > 0L) {
            extractor.seekTo(startPositionUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
        }
        format = extractor.getTrackFormat(trackIndex)
        sourceWidth = format.getInteger(MediaFormat.KEY_WIDTH)
        sourceHeight = format.getInteger(MediaFormat.KEY_HEIGHT)
        decoder = createDecoder()
    }

    private fun createDecoder(): MediaCodec {
        val mime = checkNotNull(format.getString(MediaFormat.KEY_MIME))
        return MediaCodec.createDecoderByType(mime).also {
            it.configure(format, null, null, 0)
            it.start()
        }
    }

    fun nextFrame(): VideoFrame {
        val nextFrameStartNs = SystemClock.elapsedRealtimeNanos()
        while (true) {
            if (outputEos) restartAtBeginning()
            if (!inputEos) feedDecoder()
            val outputIndex = decoder.dequeueOutputBuffer(info, 10_000)
            when {
                outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> continue
                outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> continue
                outputIndex >= 0 -> {
                    var frame: VideoFrame? = null
                    try {
                        if (info.size > 0 && info.presentationTimeUs >= startPositionUs) {
                            val image = decoder.getOutputImage(outputIndex)
                                ?: error("MediaCodec decoder did not expose a YUV output image")
                            frame = image.use { imageToNv21(it) }
                            decodedFrames++
                        }
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputEos = true
                        }
                    } finally {
                        decoder.releaseOutputBuffer(outputIndex, false)
                    }
                    if (frame != null) {
                        nextFrameWallNs += SystemClock.elapsedRealtimeNanos() - nextFrameStartNs
                        timedFrameCount++
                        return frame
                    }
                }
            }
        }
    }

    private fun feedDecoder() {
        val inputIndex = decoder.dequeueInputBuffer(10_000)
        if (inputIndex < 0) return
        val input = decoder.getInputBuffer(inputIndex) ?: error("Decoder input buffer unavailable")
        val size = extractor.readSampleData(input, 0)
        if (size < 0) {
            decoder.queueInputBuffer(inputIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            inputEos = true
        } else {
            decoder.queueInputBuffer(inputIndex, 0, size, extractor.sampleTime, 0)
            extractor.advance()
        }
    }

    private fun imageToNv21(image: android.media.Image): VideoFrame {
        val conversionStartNs = SystemClock.elapsedRealtimeNanos()
        val crop = image.cropRect
        val frameWidth = crop.width()
        val frameHeight = crop.height()
        require(frameWidth > 0 && frameHeight > 0 &&
            frameWidth % 2 == 0 && frameHeight % 2 == 0) {
            "Decoder returned unsupported crop ${frameWidth}x${frameHeight}"
        }
        val output = ByteBuffer.allocateDirect(frameWidth * frameHeight * 3 / 2)
        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]
        val y = yPlane.buffer
        if (yPlane.pixelStride == 1) {
            // Bulk-copy the common YUV_420_888 luma layout instead of doing two
            // absolute ByteBuffer operations for every pixel.
            val source = y.duplicate()
            val rowBytes = ByteArray(frameWidth)
            for (row in 0 until frameHeight) {
                val sourceRow = (crop.top + row) * yPlane.rowStride + crop.left
                source.position(sourceRow)
                source.get(rowBytes, 0, frameWidth)
                output.position(row * frameWidth)
                output.put(rowBytes)
            }
        } else {
            for (row in 0 until frameHeight) {
                val sourceRow = (crop.top + row) * yPlane.rowStride + crop.left * yPlane.pixelStride
                for (column in 0 until frameWidth) {
                    output.put(row * frameWidth + column, y.get(sourceRow + column * yPlane.pixelStride))
                }
            }
        }
        val chromaOffset = frameWidth * frameHeight
        val u = uPlane.buffer
        val v = vPlane.buffer
        for (row in 0 until frameHeight / 2) {
            val sourceRow = crop.top / 2 + row
            for (column in 0 until frameWidth / 2) {
                val sourceColumn = crop.left / 2 + column
                val uValue = u.get(sourceRow * uPlane.rowStride + sourceColumn * uPlane.pixelStride)
                val vValue = v.get(sourceRow * vPlane.rowStride + sourceColumn * vPlane.pixelStride)
                val target = chromaOffset + row * frameWidth + column * 2
                output.put(target, vValue)
                output.put(target + 1, uValue)
            }
        }
        output.position(0)
        output.limit(frameWidth * frameHeight * 3 / 2)
        conversionWallNs += SystemClock.elapsedRealtimeNanos() - conversionStartNs
        val timestamp = SystemClock.elapsedRealtimeNanos()
        return object : VideoFrame {
            override val width = frameWidth
            override val height = frameHeight
            override val pixelFormat = PixelFormat.NV21
            override val timestampNs = timestamp
            override val receivedAtNs = timestamp
            override val planes = listOf(FramePlane(output, frameWidth, 1))
            override fun close() = Unit
        }
    }

    fun resetTimingStats() {
        nextFrameWallNs = 0
        conversionWallNs = 0
        timedFrameCount = 0
    }

    fun timingSummary(): String {
        val frames = timedFrameCount.coerceAtLeast(1L)
        val nextFrameMs = nextFrameWallNs / 1_000_000.0 / frames
        val conversionMs = conversionWallNs / 1_000_000.0 / frames
        val decodeWaitMs = (nextFrameMs - conversionMs).coerceAtLeast(0.0)
        fun fmt(value: Double) = "%.2f".format(java.util.Locale.US, value)
        return "sourceNextFrameMsAvg=${fmt(nextFrameMs)};" +
            "yuvToNv21MsAvg=${fmt(conversionMs)};" +
            "sourceDecodeWaitMsAvg=${fmt(decodeWaitMs)};" +
            "sourceTimingFrames=$timedFrameCount"
    }

    private fun restartAtBeginning() {
        decoder.stop()
        decoder.release()
        extractor.seekTo(startPositionUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
        inputEos = false
        outputEos = false
        decoder = createDecoder()
    }

    override fun close() {
        try { decoder.stop() } catch (_: Throwable) { }
        decoder.release()
        extractor.release()
    }

    companion object {
        private const val TEST_VIDEO_ASSET = "virtual-video/testvideo-v1.mp4"
    }
}
