package ru.dronegcs.testlab

import android.content.Context
import android.net.Uri
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.SystemClock
import ru.dronegcs.AppFileLogger
import ru.dronegcs.ai.core.FramePlane
import ru.dronegcs.ai.core.PixelFormat
import ru.dronegcs.ai.core.VideoFrame
import ru.dronegcs.ai.preprocess.VulkanYuvPreprocessor
import java.nio.ByteBuffer
import java.io.File
import android.provider.OpenableColumns
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Reproducible virtual video source backed by the published Testvideo release.
 * MediaCodec decodes the clip and copies its three YUV_420_888 planes directly.
 */
internal class VirtualVideoSource private constructor(
    context: Context,
    sourceUri: Uri?,
    sourceFile: File?,
    private val startPositionUs: Long,
) : AutoCloseable {
    constructor(context: Context, sourceUri: Uri, startPositionUs: Long = 0L) :
        this(context, sourceUri, null, startPositionUs)

    /** Compatibility constructor for the legacy reproducible benchmark clip. */
    constructor(context: Context, startPositionUs: Long = 0L) :
        this(context, null, resolveVideoFile(context), startPositionUs)

    private val appContext = context.applicationContext
    private val extractor = MediaExtractor().apply {
        if (sourceUri != null) setDataSource(context, sourceUri, null)
        else setDataSource(checkNotNull(sourceFile).absolutePath)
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
        val sourceName = sourceUri?.let { uri ->
            runCatching {
                appContext.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                    ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
            }.getOrNull()
        } ?: sourceFile?.name ?: "unknown"
        val durationUs = format.getLongOrNull(MediaFormat.KEY_DURATION)
        val frameRate = format.getIntegerOrNull(MediaFormat.KEY_FRAME_RATE)
        AppFileLogger.log(appContext, "video_file_source_opened",
            "name=$sourceName; uri_scheme=${sourceUri?.scheme ?: "file"}; width=$sourceWidth; height=$sourceHeight; " +
                "mime=${format.getString(MediaFormat.KEY_MIME)}; fps=${frameRate ?: "n/a"}; " +
                "duration_ms=${durationUs?.div(1000L) ?: "n/a"}; pixel_format=YUV_420_888; decoder=${decoder.name}")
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
                            frame = image.use { imageToYuv420(it, info.presentationTimeUs) }
                            decodedFrames++
                            if (decodedFrames == 1L || decodedFrames % 120L == 0L) {
                                AppFileLogger.log(appContext, "video_file_decode_progress",
                                    "frames=$decodedFrames; pts_us=${info.presentationTimeUs}; " +
                                        "width=${frame.width}; height=${frame.height}; format=YUV_420_888; " +
                                        "yuv_copy_avg_ms=" + String.format(java.util.Locale.US, "%.3f", conversionWallNs / 1_000_000.0 / decodedFrames))
                            }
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

    private fun imageToYuv420(image: android.media.Image, presentationTimeUs: Long): VideoFrame {
        val copyStartedNs = SystemClock.elapsedRealtimeNanos()
        val crop = image.cropRect
        val frameWidth = crop.width()
        val frameHeight = crop.height()
        require(frameWidth > 0 && frameHeight > 0 && frameWidth % 2 == 0 && frameHeight % 2 == 0) {
            "Decoder returned unsupported crop ${frameWidth}x${frameHeight}"
        }
        val y = copyPlane(image.planes[0], crop.left, crop.top, frameWidth, frameHeight)
        val u = copyPlane(image.planes[1], crop.left / 2, crop.top / 2, frameWidth / 2, frameHeight / 2)
        val v = copyPlane(image.planes[2], crop.left / 2, crop.top / 2, frameWidth / 2, frameHeight / 2)
        conversionWallNs += SystemClock.elapsedRealtimeNanos() - copyStartedNs
        val timestamp = presentationTimeUs * 1_000L
        return object : VideoFrame {
            override val width = frameWidth
            override val height = frameHeight
            override val pixelFormat = PixelFormat.YUV_420_888
            override val timestampNs = timestamp
            override val receivedAtNs = SystemClock.elapsedRealtimeNanos()
            override val planes = listOf(
                FramePlane(y, frameWidth, 1),
                FramePlane(u, frameWidth / 2, 1),
                FramePlane(v, frameWidth / 2, 1),
            )
            override fun close() = Unit
        }
    }

    /**
     * Copy one MediaCodec image plane into a tightly packed direct buffer.
     * The decoder Image can then be released without retaining codec-owned memory.
     */
    private fun copyPlane(
        plane: android.media.Image.Plane,
        cropLeft: Int,
        cropTop: Int,
        width: Int,
        height: Int,
    ): ByteBuffer {
        val source = plane.buffer.duplicate()
        val base = source.position() + cropTop * plane.rowStride + cropLeft * plane.pixelStride
        val output = ByteBuffer.allocateDirect(width * height)
        for (row in 0 until height) {
            val sourceRow = base + row * plane.rowStride
            val targetRow = row * width
            for (column in 0 until width) {
                output.put(targetRow + column, source.get(sourceRow + column * plane.pixelStride))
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
            "yuvPlaneCopyMsAvg=${fmt(conversionMs)};format=YUV_420_888;" +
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
        AppFileLogger.log(appContext, "video_file_source_closed",
            "decoded_frames=$decodedFrames; source=${sourceUri?.lastPathSegment ?: sourceFile?.name ?: "unknown"}; " + timingSummary())
    }

    companion object {
        private const val TEST_VIDEO_URL =
            "https://github.com/IgorZaharchuk/DroneGCS/releases/download/Testvideo/Screen_Recording_20261217_111637_YouTube.mp4"
        private const val TEST_VIDEO_BYTES = 20_549_518L
        private const val TEST_VIDEO_SHA256 = "5fde84dc63832eb28099b0ed3b690896479feca7ce43d69e339b5fe7c1ea3f42"
        private const val PARITY_FRAME_COUNT = 3
    }
}

private fun MediaFormat.getLongOrNull(key: String): Long? =
    if (containsKey(key)) runCatching { getLong(key) }.getOrNull() else null

private fun MediaFormat.getIntegerOrNull(key: String): Int? =
    if (containsKey(key)) runCatching { getInteger(key) }.getOrNull() else null
