package ru.dronegcs.testlab

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.SystemClock
import ru.dronegcs.ai.core.FramePlane
import ru.dronegcs.ai.core.PixelFormat
import ru.dronegcs.ai.core.VideoFrame
import ru.dronegcs.ai.preprocess.VulkanYuvPreprocessor
import java.nio.ByteBuffer
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Reproducible virtual video source backed by the published Testvideo release.
 * MediaCodec decodes the clip and frames are copied directly from YUV planes to NV21.
 */
internal class VirtualVideoSource(
    context: Context,
    private val startPositionUs: Long = 0L,
) : AutoCloseable {
    private val videoFile = resolveVideoFile(context)
    private val extractor = MediaExtractor().apply {
        setDataSource(videoFile.absolutePath)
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
    private var vulkanParityChecks = 0
    private var vulkanParityPassed = 0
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

    private fun resolveVideoFile(context: Context): File {
        val target = File(context.cacheDir, "testvideo-v1.mp4")
        if (target.isFile && target.length() == TEST_VIDEO_BYTES && sha256(target) == TEST_VIDEO_SHA256) {
            return target
        }
        val partial = File(context.cacheDir, "testvideo-v1.mp4.partial")
        partial.delete()
        val connection = (URL(TEST_VIDEO_URL).openConnection() as HttpURLConnection).apply {
            connectTimeout = 30_000
            readTimeout = 60_000
            instanceFollowRedirects = true
        }
        try {
            connection.connect()
            check(connection.responseCode in 200..299) {
                "Test video download HTTP ${connection.responseCode}"
            }
            connection.inputStream.use { input ->
                partial.outputStream().buffered().use { output ->
                    input.copyTo(output, 1024 * 1024)
                }
            }
        } finally {
            connection.disconnect()
        }
        check(partial.length() == TEST_VIDEO_BYTES) {
            "Test video size mismatch: expected $TEST_VIDEO_BYTES, got ${partial.length()}"
        }
        check(sha256(partial) == TEST_VIDEO_SHA256) { "Test video SHA-256 mismatch" }
        target.delete()
        check(partial.renameTo(target)) { "Unable to activate downloaded test video" }
        return target
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    private fun createDecoder(): MediaCodec {
        val mime = checkNotNull(format.getString(MediaFormat.KEY_MIME))
        return MediaCodec.createDecoderByType(mime).also {
            it.configure(format, null, null, 0)
            it.start()
        }
    }

    fun nextFrame(): VideoFrame {
        while (true) {
            nextFrameOrNull()?.let { return it }
            restartAtBeginning()
        }
    }

    /** Returns null at the end of the current clip instead of silently looping. */
    fun nextFrameOrNull(): VideoFrame? {
        val nextFrameStartNs = SystemClock.elapsedRealtimeNanos()
        while (true) {
            if (outputEos) return null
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
                            frame = image.use { imageToNv21(it, info.presentationTimeUs) }
                            decodedFrames++
                        }
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputEos = true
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

    private fun imageToNv21(image: android.media.Image, presentationTimeUs: Long): VideoFrame {
        val conversionStartNs = SystemClock.elapsedRealtimeNanos()
        val crop = image.cropRect
        val frameWidth = crop.width()
        val frameHeight = crop.height()
        require(frameWidth > 0 && frameHeight > 0 &&
            frameWidth % 2 == 0 && frameHeight % 2 == 0) {
            "Decoder returned unsupported crop ${frameWidth}x${frameHeight}"
        }
        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]
        val y = yPlane.buffer.duplicate()
        val u = uPlane.buffer.duplicate()
        val v = vPlane.buffer.duplicate()
        val output = ByteBuffer.allocateDirect(frameWidth * frameHeight * 3 / 2)
        val converted = VulkanYuvPreprocessor.convertYuv420ToNv21(
            y, y.position() + crop.top * yPlane.rowStride + crop.left * yPlane.pixelStride,
            y.limit(), yPlane.rowStride, yPlane.pixelStride,
            u, u.position() + (crop.top / 2) * uPlane.rowStride + (crop.left / 2) * uPlane.pixelStride,
            u.limit(), uPlane.rowStride, uPlane.pixelStride,
            v, v.position() + (crop.top / 2) * vPlane.rowStride + (crop.left / 2) * vPlane.pixelStride,
            v.limit(), vPlane.rowStride, vPlane.pixelStride,
            frameWidth, frameHeight, output,
        )
        check(converted) { "Vulkan YUV_420_888 to NV21 conversion failed" }

        // Verify exact byte-for-byte layout against the CPU reference on the first frames.
        if (vulkanParityChecks < PARITY_FRAME_COUNT) {
            val expected = cpuConvertToNv21(image)
            val actualBytes = ByteArray(output.capacity())
            val expectedBytes = ByteArray(expected.capacity())
            output.duplicate().apply { position(0); get(actualBytes) }
            expected.duplicate().apply { position(0); get(expectedBytes) }
            check(actualBytes.contentEquals(expectedBytes)) {
                "Vulkan NV21 parity mismatch on frame ${vulkanParityChecks + 1}"
            }
            vulkanParityChecks++
            vulkanParityPassed++
        }

        output.position(0)
        output.limit(output.capacity())
        conversionWallNs += SystemClock.elapsedRealtimeNanos() - conversionStartNs
        val timestamp = presentationTimeUs * 1_000L
        val receivedAt = SystemClock.elapsedRealtimeNanos()
        return object : VideoFrame {
            override val width = frameWidth
            override val height = frameHeight
            override val pixelFormat = PixelFormat.NV21
            override val timestampNs = timestamp
            override val receivedAtNs = receivedAt
            override val planes = listOf(FramePlane(output, frameWidth, 1))
            override fun close() = Unit
        }
    }

    private fun cpuConvertToNv21(image: android.media.Image): ByteBuffer {
        val crop = image.cropRect
        val frameWidth = crop.width()
        val frameHeight = crop.height()
        val output = ByteBuffer.allocateDirect(frameWidth * frameHeight * 3 / 2)
        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]
        val y = yPlane.buffer.duplicate()
        val yBasePosition = y.position()
        if (yPlane.pixelStride == 1) {
            val rowBytes = ByteArray(frameWidth)
            for (row in 0 until frameHeight) {
                val sourceRow = yBasePosition + (crop.top + row) * yPlane.rowStride + crop.left
                y.position(sourceRow)
                y.get(rowBytes, 0, frameWidth)
                output.position(row * frameWidth)
                output.put(rowBytes)
            }
        } else {
            for (row in 0 until frameHeight) {
                val sourceRow = yBasePosition + (crop.top + row) * yPlane.rowStride + crop.left * yPlane.pixelStride
                for (column in 0 until frameWidth) {
                    output.put(row * frameWidth + column, y.get(sourceRow + column * yPlane.pixelStride))
                }
            }
        }
        val u = uPlane.buffer.duplicate()
        val v = vPlane.buffer.duplicate()
        val chromaOffset = frameWidth * frameHeight
        for (row in 0 until frameHeight / 2) {
            val sourceRow = crop.top / 2 + row
            for (column in 0 until frameWidth / 2) {
                val sourceColumn = crop.left / 2 + column
                val uValue = u.get(u.position() + sourceRow * uPlane.rowStride + sourceColumn * uPlane.pixelStride)
                val vValue = v.get(v.position() + sourceRow * vPlane.rowStride + sourceColumn * vPlane.pixelStride)
                val target = chromaOffset + row * frameWidth + column * 2
                output.put(target, vValue)
                output.put(target + 1, uValue)
            }
        }
        output.position(0)
        output.limit(output.capacity())
        return output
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
            "yuvToNv21MsAvg=${fmt(conversionMs)};converter=Vulkan;vulkanParity=${vulkanParityPassed}/${vulkanParityChecks};" +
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
        private const val TEST_VIDEO_URL =
            "https://github.com/IgorZaharchuk/DroneGCS/releases/download/Testvideo/Screen_Recording_20261217_111637_YouTube.mp4"
        private const val TEST_VIDEO_BYTES = 20_549_518L
        private const val TEST_VIDEO_SHA256 = "5fde84dc63832eb28099b0ed3b690896479feca7ce43d69e339b5fe7c1ea3f42"
        private const val PARITY_FRAME_COUNT = 3
    }
}
