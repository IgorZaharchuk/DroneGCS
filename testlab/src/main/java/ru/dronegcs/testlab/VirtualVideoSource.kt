package ru.dronegcs.testlab

import android.content.Context
import android.net.Uri
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.os.SystemClock
import ru.dronegcs.AppFileLogger
import ru.dronegcs.ai.core.FramePlane
import ru.dronegcs.ai.core.PixelFormat
import ru.dronegcs.ai.core.VideoFrame
import ru.dronegcs.ai.core.VideoColorMetadata
import ru.dronegcs.ai.preprocess.VulkanYuvPreprocessor
import java.nio.ByteBuffer
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean
import android.provider.OpenableColumns

/**
 * User-selected content-URI video source. MediaCodec decodes the selected file
 * and delivers each decoded YUV frame into the shared VideoFrame contract. The caller
 * can display every frame while applying the AI cadence gate independently.
 */
internal class VirtualVideoSource(
    private val context: Context,
    private val sourceUri: Uri,
    private val startPositionUs: Long = 0L,
) : AutoCloseable {
    private val appContext = context.applicationContext
    private val extractor = MediaExtractor().apply { setDataSource(context, sourceUri, null) }
    private val trackIndex: Int
    private val format: MediaFormat
    private var decoder: MediaCodec
    private var decodedOutputFormat: MediaFormat? = null
    private var inputEos = false
    private var outputEos = false
    private var lastOutputPtsUs = -1L
    private var inputSampleCount = 0L
    private var compressedInputBytes = 0L
    private var firstInputPtsUs = -1L
    private var lastInputPtsUs = -1L
    private val info = MediaCodec.BufferInfo()
    private val planePoolLock = Any()
    private val planeBufferPool = ArrayDeque<ByteBuffer>()
    private var pooledPlaneBytes = 0L
    private var planeBufferAllocations = 0L
    private var planeBufferReuses = 0L
    private val maxPooledPlaneBytes = 32L * 1024L * 1024L
    var decodedFrames: Long = 0
        private set
    var cadenceSkippedFrames: Long = 0
        private set
    var nextFrameWallNs: Long = 0
        private set
    var conversionWallNs: Long = 0
        private set
    var timedFrameCount: Long = 0
        private set
    val sourceWidth: Int
    val sourceHeight: Int
    private var sourceRotationDegrees: Int = 0
    private var sourceRotationMetadata = "unresolved"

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
        val extractorRotation = format.getIntegerOrNull(MediaFormat.KEY_ROTATION)
        val retrieverRotation = readContainerRotationDegrees()
        sourceRotationDegrees = resolveVideoRotationDegrees(extractorRotation, retrieverRotation)
        sourceRotationMetadata = when {
            retrieverRotation.normalizedRotationOrNull()?.let { it != 0 } == true -> "MediaMetadataRetriever"
            extractorRotation.normalizedRotationOrNull() != null -> "MediaExtractor.KEY_ROTATION"
            retrieverRotation.normalizedRotationOrNull() != null -> "MediaMetadataRetriever_zero"
            else -> "default_zero"
        }
        decoder = createDecoder()
        val sourceName = sourceUri?.let { uri ->
            runCatching {
                appContext.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                    ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
            }.getOrNull()
        } ?: "selected-content-uri"
        val durationUs = format.getLongOrNull(MediaFormat.KEY_DURATION)
        val frameRate = format.getIntegerOrNull(MediaFormat.KEY_FRAME_RATE)
        AppFileLogger.log(appContext, "video_file_source_opened",
            "name=$sourceName; uri_scheme=${sourceUri.scheme ?: "unknown"}; width=$sourceWidth; height=$sourceHeight; " +
                "mime=${format.getString(MediaFormat.KEY_MIME)}; rotation_degrees=$sourceRotationDegrees; " +
                "rotation_source=$sourceRotationMetadata; extractor_rotation=${extractorRotation ?: "n/a"}; " +
                "retriever_rotation=${retrieverRotation ?: "n/a"}; fps=${frameRate ?: "n/a"}; " +
                "color_standard=${VideoColorMetadata.fromMediaFormat(format).standard}; " +
                "full_range=${VideoColorMetadata.fromMediaFormat(format).fullRange}; " +
                "color_metadata=${VideoColorMetadata.fromMediaFormat(format).source}; " +
                "duration_ms=${durationUs?.div(1000L) ?: "n/a"}; pixel_format=YUV_420_888; decoder=${decoder.name}")
    }

    /** Read container orientation independently of MediaExtractor track metadata. */
    private fun readContainerRotationDegrees(): Int? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(appContext, sourceUri)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull()
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { retriever.release() }
        }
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
    fun nextFrameOrNull(shouldDeliverFrame: (Long) -> Boolean = { true }): VideoFrame? {
        val nextFrameStartNs = SystemClock.elapsedRealtimeNanos()
        while (true) {
            if (outputEos) return null
            if (!inputEos) feedDecoder()
            val outputIndex = decoder.dequeueOutputBuffer(info, 10_000)
            when {
                outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> continue
                outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    decodedOutputFormat = decoder.outputFormat
                    val decoderRotation = decodedOutputFormat?.getIntegerOrNull(MediaFormat.KEY_ROTATION)
                    if (sourceRotationDegrees == 0 && decoderRotation.normalizedRotationOrNull()?.let { it != 0 } == true) {
                        sourceRotationDegrees = decoderRotation.normalizedRotationOrNull()!!
                        sourceRotationMetadata = "MediaCodec.outputFormat.KEY_ROTATION"
                        AppFileLogger.log(appContext, "video_file_rotation_resolved",
                            "rotation_degrees=$sourceRotationDegrees; source=$sourceRotationMetadata")
                    }
                    continue
                }
                outputIndex >= 0 -> {
                    var frame: VideoFrame? = null
                    try {
                        if (info.size > 0 && info.presentationTimeUs >= startPositionUs) {
                            decodedFrames++
                            val frameTimestampNs = info.presentationTimeUs * 1_000L
                            if (shouldDeliverFrame(frameTimestampNs)) {
                                val image = decoder.getOutputImage(outputIndex)
                                    ?: error("MediaCodec decoder did not expose a YUV output image")
                                val crop = image.cropRect
                                val planeStrides = image.planes.joinToString("|") { "${it.rowStride}/${it.pixelStride}" }
                                frame = image.use { imageToYuv420(it, info.presentationTimeUs) }
                                if (decodedFrames <= 3L || decodedFrames % 30L == 0L) {
                                    val planes = frame.planes
                                    val yStats = planeStats(planes[0].buffer)
                                    val uStats = planeStats(planes[1].buffer)
                                    val vStats = planeStats(planes[2].buffer)
                                    AppFileLogger.log(appContext, "video_file_decode_probe",
                                        "frame_id=$decodedFrames; pts_us=${info.presentationTimeUs}; " +
                                            "image_crop=${crop.left},${crop.top},${crop.right},${crop.bottom}; " +
                                            "size=${frame.width}x${frame.height}; format=YUV_420_888; " +
                                            "color_standard=${frame.colorStandard}; full_range=${frame.fullRange}; " +
                                            "color_metadata=${frame.colorMetadataSource}; " +
                                            "plane_strides=$planeStrides; " +
                                            "pts_delta_us=${if (lastOutputPtsUs >= 0L) info.presentationTimeUs - lastOutputPtsUs else -1L}; " +
                                            "y_direct=${planes[0].buffer.isDirect};u_direct=${planes[1].buffer.isDirect};v_direct=${planes[2].buffer.isDirect}; " +
                                            "y_capacity=${planes[0].buffer.capacity()};u_capacity=${planes[1].buffer.capacity()};v_capacity=${planes[2].buffer.capacity()}; " +
                                            "Y{$yStats};U{$uStats};V{$vStats}; " +
                                            "yuv_copy_avg_ms=" + String.format(java.util.Locale.US, "%.3f", conversionWallNs / 1_000_000.0 / decodedFrames))
                                }
                                lastOutputPtsUs = info.presentationTimeUs
                            } else {
                                cadenceSkippedFrames++
                                lastOutputPtsUs = info.presentationTimeUs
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
            val samplePtsUs = extractor.sampleTime
            if (firstInputPtsUs < 0L) firstInputPtsUs = samplePtsUs
            lastInputPtsUs = samplePtsUs
            inputSampleCount++
            compressedInputBytes += size.toLong()
            decoder.queueInputBuffer(inputIndex, 0, size, samplePtsUs, 0)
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
        var y: ByteBuffer? = null
        var u: ByteBuffer? = null
        var v: ByteBuffer? = null
        try {
            y = copyPlane(image.planes[0], crop.left, crop.top, frameWidth, frameHeight)
            u = copyPlane(image.planes[1], crop.left / 2, crop.top / 2, frameWidth / 2, frameHeight / 2)
            v = copyPlane(image.planes[2], crop.left / 2, crop.top / 2, frameWidth / 2, frameHeight / 2)
        } catch (error: Throwable) {
            y?.let(::releasePlaneBuffer)
            u?.let(::releasePlaneBuffer)
            v?.let(::releasePlaneBuffer)
            throw error
        }
        val yPlane = checkNotNull(y)
        val uPlane = checkNotNull(u)
        val vPlane = checkNotNull(v)
        conversionWallNs += SystemClock.elapsedRealtimeNanos() - copyStartedNs
        val timestamp = presentationTimeUs * 1_000L
        val dataspaceMetadata = VideoColorMetadata.fromAndroidDataSpace(
            if (android.os.Build.VERSION.SDK_INT >= 33) image.dataSpace else 0,
            "media_codec_dataspace_unavailable",
        )
        val colorMetadata = if (dataspaceMetadata.source == "media_codec_dataspace_unavailable") {
            VideoColorMetadata.fromMediaFormat(decodedOutputFormat ?: format)
        } else {
            dataspaceMetadata
        }
        return object : VideoFrame {
            override val width = frameWidth
            override val height = frameHeight
            override val pixelFormat = PixelFormat.YUV_420_888
            override val timestampNs = timestamp
            override val rotationDegrees = sourceRotationDegrees
            override val colorStandard = colorMetadata.standard
            override val fullRange = colorMetadata.fullRange
            override val colorMetadataSource = colorMetadata.source
            override val receivedAtNs = SystemClock.elapsedRealtimeNanos()
            override val planes = listOf(
                FramePlane(yPlane, frameWidth, 1),
                FramePlane(uPlane, frameWidth / 2, 1),
                FramePlane(vPlane, frameWidth / 2, 1),
            )
            private val released = AtomicBoolean(false)
            override fun close() {
                if (released.compareAndSet(false, true)) {
                    releasePlaneBuffer(yPlane)
                    releasePlaneBuffer(uPlane)
                    releasePlaneBuffer(vPlane)
                }
            }
        }
    }

    /**
     * Deterministic bounded sample of a direct YUV plane. The checksum and moments
     * make black/empty/stale/repeated inputs distinguishable without scanning every byte.
     */
    private fun planeStats(buffer: ByteBuffer): String {
        val b = buffer.duplicate()
        val limit = b.limit()
        if (!b.isDirect || limit <= 0) return "invalid(direct=${b.isDirect},limit=$limit)"
        val samples = minOf(2048, limit)
        val stride = (limit / samples).coerceAtLeast(1)
        var min = 255
        var max = 0
        var sum = 0L
        var sumSquares = 0L
        var hash = 0xcbf29ce484222325UL
        var count = 0
        var index = 0
        while (index < limit && count < samples) {
            val value = b.get(index).toInt() and 0xff
            min = minOf(min, value)
            max = maxOf(max, value)
            sum += value
            sumSquares += value.toLong() * value
            hash = (hash xor value.toULong()) * 0x100000001b3UL
            count++
            index += stride
        }
        val mean = sum.toDouble() / count.coerceAtLeast(1)
        val variance = (sumSquares.toDouble() / count.coerceAtLeast(1) - mean * mean).coerceAtLeast(0.0)
        return "n=$limit,samples=$count,min=$min,max=$max,mean=${"%.1f".format(java.util.Locale.US, mean)}," +
            "sd=${"%.1f".format(java.util.Locale.US, kotlin.math.sqrt(variance))},hash=${hash.toString(16)}"
    }

    /**
     * Copy one MediaCodec image plane into a tightly packed direct buffer.
     * The decoder Image can then be released without retaining codec-owned memory.
     */
    private fun acquirePlaneBuffer(requiredBytes: Int): ByteBuffer {
        require(requiredBytes > 0) { "YUV plane buffer size must be positive" }
        val pooled = synchronized(planePoolLock) {
            val iterator = planeBufferPool.iterator()
            var match: ByteBuffer? = null
            while (iterator.hasNext()) {
                val candidate = iterator.next()
                if (candidate.capacity() >= requiredBytes) {
                    iterator.remove()
                    pooledPlaneBytes -= candidate.capacity().toLong()
                    planeBufferReuses++
                    match = candidate
                    break
                }
            }
            match
        }
        if (pooled == null) synchronized(planePoolLock) { planeBufferAllocations++ }
        return (pooled ?: ByteBuffer.allocateDirect(requiredBytes)).apply {
            clear()
            limit(requiredBytes)
        }
    }

    private fun releasePlaneBuffer(buffer: ByteBuffer) {
        buffer.clear()
        synchronized(planePoolLock) {
            val capacity = buffer.capacity().toLong()
            if (pooledPlaneBytes + capacity <= maxPooledPlaneBytes) {
                planeBufferPool.addFirst(buffer)
                pooledPlaneBytes += capacity
            }
        }
    }

    /**
     * Copies a MediaCodec image plane into a pooled direct buffer.
     * Pixel-stride-1 rows use bulk ByteBuffer copies; interleaved chroma rows
     * use one bulk source read followed by a small stride extraction loop.
     * This avoids millions of absolute ByteBuffer reads and per-frame direct
     * buffer allocation while preserving the original YUV_420_888 plane data.
     */
    private fun copyPlane(
        plane: android.media.Image.Plane,
        cropLeft: Int,
        cropTop: Int,
        width: Int,
        height: Int,
    ): ByteBuffer {
        val source = plane.buffer.duplicate()
        val sourceLimit = source.limit()
        val pixelStride = plane.pixelStride
        require(pixelStride > 0) { "Invalid YUV plane pixelStride=$pixelStride" }
        val rowBytes = (width - 1) * pixelStride + 1
        val base = source.position() + cropTop * plane.rowStride + cropLeft * pixelStride
        val requiredSourceBytes = (height - 1) * plane.rowStride + rowBytes
        require(base >= 0 && base.toLong() + requiredSourceBytes <= source.limit().toLong()) {
            "YUV plane bounds exceeded: base=" + base + "; required=" + requiredSourceBytes + "; limit=" + source.limit()
        }
        val output = acquirePlaneBuffer(width * height)
        try {
            val scratch = if (pixelStride == 1) null else ByteArray(rowBytes)
            for (row in 0 until height) {
                val sourceRow = base + row * plane.rowStride
                val targetRow = row * width
                source.limit(sourceLimit)
                source.position(sourceRow)
                if (pixelStride == 1) {
                    source.limit(sourceRow + width)
                    output.position(targetRow)
                    output.put(source)
                } else {
                    source.get(checkNotNull(scratch), 0, rowBytes)
                    val rowData = checkNotNull(scratch)
                    for (column in 0 until width) {
                        output.put(targetRow + column, rowData[column * pixelStride])
                    }
                }
            }
            output.position(0)
            output.limit(width * height)
            return output
        } catch (error: Throwable) {
            releasePlaneBuffer(output)
            throw error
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
        val poolStats = synchronized(planePoolLock) {
            Triple(planeBufferAllocations, planeBufferReuses, pooledPlaneBytes)
        }
        fun fmt(value: Double) = "%.2f".format(java.util.Locale.US, value)
        return "sourceNextFrameMsAvg=${fmt(nextFrameMs)};" +
            "yuvPlaneCopyMsAvg=${fmt(conversionMs)};format=YUV_420_888;" +
            "sourceDecodeWaitMsAvg=${fmt(decodeWaitMs)};" +
            "sourceTimingFrames=$timedFrameCount;planePoolAllocations=${poolStats.first};" +
            "planePoolReuses=${poolStats.second};planePoolBytes=${poolStats.third}"
    }

    private fun restartAtBeginning() {
        decoder.stop()
        decoder.release()
        extractor.seekTo(startPositionUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
        inputEos = false
        outputEos = false
        decodedOutputFormat = null
        decoder = createDecoder()
    }

    override fun close() {
        try { decoder.stop() } catch (_: Throwable) { }
        decoder.release()
        extractor.release()
        AppFileLogger.log(appContext, "video_file_source_closed",
            "decoded_frames=$decodedFrames; input_samples=$inputSampleCount; compressed_input_bytes=$compressedInputBytes; " +
                "first_input_pts_us=$firstInputPtsUs; last_input_pts_us=$lastInputPtsUs; " +
                "last_output_pts_us=$lastOutputPtsUs; output_eos=$outputEos; input_eos=$inputEos; " +
                "source=${sourceUri.lastPathSegment ?: "selected-video"}; " + timingSummary())
    }

}

private fun MediaFormat.getLongOrNull(key: String): Long? =
    if (containsKey(key)) runCatching { getLong(key) }.getOrNull() else null

private fun MediaFormat.getIntegerOrNull(key: String): Int? =
    if (containsKey(key)) runCatching { getInteger(key) }.getOrNull() else null


private fun Int?.normalizedRotationOrNull(): Int? =
    this?.let { ((it % 360) + 360) % 360 }?.takeIf { it == 0 || it == 90 || it == 180 || it == 270 }

internal fun resolveVideoRotationDegrees(extractorRotation: Int?, metadataRotation: Int?): Int {
    val metadata = metadataRotation.normalizedRotationOrNull()
    val track = extractorRotation.normalizedRotationOrNull()
    return metadata?.takeIf { it != 0 } ?: track ?: metadata ?: 0
}
