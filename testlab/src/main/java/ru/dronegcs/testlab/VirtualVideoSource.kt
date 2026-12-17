package ru.dronegcs.testlab

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.SystemClock
import ru.dronegcs.ai.core.FramePlane
import ru.dronegcs.ai.core.PixelFormat
import ru.dronegcs.ai.core.VideoFrame
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.nio.ByteBuffer

/**
 * Reproducible virtual video source backed by the published Testvideo release.
 * MediaCodec decodes the clip and frames are copied directly from YUV planes to NV21.
 */
internal class VirtualVideoSource(
    context: Context,
    private val startPositionUs: Long = 0L,
) : AutoCloseable {
    private val videoFile = obtainVideo(context.applicationContext)
    private val extractor = MediaExtractor()
    private val trackIndex: Int
    private val format: MediaFormat
    private var decoder: MediaCodec
    private var inputEos = false
    private var outputEos = false
    private val info = MediaCodec.BufferInfo()
    var decodedFrames: Long = 0
        private set
    val sourceWidth: Int
    val sourceHeight: Int

    init {
        extractor.setDataSource(videoFile.absolutePath)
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
                    if (frame != null) return frame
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
        for (row in 0 until frameHeight) {
            val sourceRow = (crop.top + row) * yPlane.rowStride + crop.left * yPlane.pixelStride
            for (column in 0 until frameWidth) {
                output.put(row * frameWidth + column, y.get(sourceRow + column * yPlane.pixelStride))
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
        private const val VIDEO_URL =
            "https://github.com/IgorZaharchuk/DroneGCS/releases/download/Testvideo/Screen_Recording_20261217_111637_YouTube.mp4"
        private const val EXPECTED_SHA256 =
            "5fde84dc63832eb28099b0ed3b690896479feca7ce43d69e339b5fe7c1ea3f42"
        private const val EXPECTED_BYTES = 20_549_518L

        private fun obtainVideo(context: Context): File {
            val file = File(context.cacheDir, "testvideo-v1.mp4")
            if (file.isFile && file.length() == EXPECTED_BYTES && sha256(file) == EXPECTED_SHA256) {
                return file
            }
            file.delete()
            val connection = (URL(VIDEO_URL).openConnection() as HttpURLConnection).apply {
                connectTimeout = 20_000
                readTimeout = 30_000
                instanceFollowRedirects = true
                requestMethod = "GET"
            }
            try {
                connection.connect()
                check(connection.responseCode == HttpURLConnection.HTTP_OK) {
                    "Testvideo download failed: HTTP ${connection.responseCode}"
                }
                check(connection.contentLengthLong == EXPECTED_BYTES) {
                    "Unexpected Testvideo size: ${connection.contentLengthLong}"
                }
                connection.inputStream.use { input ->
                    file.outputStream().use { output -> input.copyTo(output) }
                }
            } finally {
                connection.disconnect()
            }
            check(file.length() == EXPECTED_BYTES && sha256(file) == EXPECTED_SHA256) {
                file.delete()
                "Testvideo checksum/size validation failed"
            }
            return file
        }

        private fun sha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().buffered().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
