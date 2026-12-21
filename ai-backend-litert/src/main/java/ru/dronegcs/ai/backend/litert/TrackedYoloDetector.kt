package ru.dronegcs.ai.backend.litert

import android.content.Context
import android.os.SystemClock
import ru.dronegcs.ai.core.Detector
import ru.dronegcs.ai.core.InferenceResult
import ru.dronegcs.ai.core.NormalizedBox
import ru.dronegcs.ai.core.PixelFormat
import ru.dronegcs.ai.core.VideoFrame
import ru.dronegcs.ai.preprocess.LetterboxTransform
import ru.dronegcs.ai.preprocess.VulkanYuvPreprocessor
import ru.dronegcs.ai.yolo.YoloDecoder
import ru.dronegcs.ai.yolo.YoloDecoderConfig
import ru.dronegcs.ai.yolo.YoloOutputLayout
import ru.dronegcs.ai.yolo.YoloOutputTensor
import ru.dronegcs.ai.yolo.YoloScoreActivation
import ru.dronegcs.ai.yolo.YoloScoreFormat
import ru.dronegcs.ai.yolo.YoloBoxFormat
import ru.dronegcs.ai.yolo.YoloCoordinateUnits
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Production UVC detector: YOLO26n W8A8 1280 on FastRPC one-copy HTP, with
 * detector-native P3 descriptors and Vulkan GPU sparse-flow GMC.
 */
class TrackedYoloDetector(
    context: Context,
    private val onInitializationStage: (String) -> Unit = {},
) : Detector {
    private val inputSize = 1280
    private val modelAsset = "yolo26n-1280-w8a8-ultralytics-tracker.tflite"
    private val appContext = context.applicationContext
    private val modelFile = File(appContext.cacheDir, "dronegcs-$modelAsset")
    private val candidateCount = candidatesFor(inputSize)
    private val decoder = YoloDecoder(
        YoloDecoderConfig(
            classCount = CLASS_COUNT,
            classNames = CocoLabels.names,
            outputLayout = YoloOutputLayout.CHANNELS_FIRST,
            boxFormat = YoloBoxFormat.CENTER_XY_WIDTH_HEIGHT,
            scoreFormat = YoloScoreFormat.CLASS_SCORES_ONLY,
            scoreActivation = YoloScoreActivation.NONE,
            coordinateUnits = YoloCoordinateUnits.NORMALIZED,
            confidenceThreshold = 0.25f,
            candidateConfidenceThreshold = 0.065f,
            iouThreshold = 0.45f,
            maxDetections = 100,
            classAwareNms = true,
        )
    )
    private var output: FloatArray? = null
    private var tracker: UltralyticsTrackerSession? = null
    private val gmcFlowOutput = FloatArray(2000)
    private var gmcHistoryPrimed = false
    private var initReport = "Not initialized"
    private var closed = false

    override val backendName: String =
        "FastRPC one-copy HTP + P3 + Ultralytics Tracker / $modelAsset"

    override fun initialize() {
        check(!closed && initReport == "Not initialized")
        onInitializationStage("Checking Vulkan device")
        check(VulkanYuvPreprocessor.deviceInfo().startsWith("READY | ")) {
            "Vulkan unavailable: ${VulkanYuvPreprocessor.deviceInfo()}"
        }
        if (!modelFile.isFile || modelFile.length() == 0L) {
            appContext.assets.open(modelAsset).use { input ->
                modelFile.outputStream().use { output -> input.copyTo(output) }
            }
        }
        output = FloatArray((CLASS_COUNT + 4) * candidateCount)
        onInitializationStage("Initializing Qualcomm HTP / FastRPC / P3 session")
        val htpStartedNs = SystemClock.elapsedRealtimeNanos()
        initReport = VulkanYuvPreprocessor.initializeFastRpcReducedCopyHtpSessionWithP3(
            modelFile.absolutePath,
            appContext.applicationInfo.nativeLibraryDir,
            inputSize,
            -1,
        )
        onInitializationStage("HTP session returned in %.1f ms".format(Locale.US, (SystemClock.elapsedRealtimeNanos() - htpStartedNs) / 1_000_000.0))
        check(
            initReport.startsWith("PASS | ") &&
                initReport.contains("nonCpuFullyAccelerated=yes") &&
                initReport.contains("inputType=FastRPC") &&
                initReport.contains("requireFastRpc=yes") &&
                initReport.contains("p3Enabled=yes") &&
                initReport.contains("htpPerformanceMode=BURST") &&
                initReport.contains("vtcmSizeMb=MAX")
        ) { "NPU-only HTP/P3 initialization failed: $initReport" }
        val p3Type = Regex("p3Quantization=([A-Z0-9]+)").find(initReport)?.groupValues?.get(1)
            ?: error("P3 quantization missing: $initReport")
        val expectedP3 = if (modelAsset.contains("w8a8")) "INT8" else "FP32"
        check(p3Type == expectedP3) { "Expected P3 $expectedP3, got $p3Type" }
        val channels = Regex("p3Channels=(\\d+)").find(initReport)?.groupValues?.get(1)?.toIntOrNull()
            ?: error("P3 channel count missing: $initReport")
        check(channels == 64 && initReport.contains("p3Grid=${inputSize / 8}x${inputSize / 8}")) {
            "Invalid P3 tensor contract: $initReport"
        }
        if (p3Type == "INT8") {
            val scale = Regex("p3Scale=([0-9.eE+-]+)").find(initReport)?.groupValues?.get(1)?.toDoubleOrNull()
                ?: error("P3 INT8 scale missing")
            val zero = Regex("p3ZeroPoint=(-?\\d+)").find(initReport)?.groupValues?.get(1)?.toIntOrNull()
                ?: error("P3 INT8 zero point missing")
            check(scale.isFinite() && kotlin.math.abs(scale - 0.020) < 0.0005 && zero == -114) {
                "Unexpected YOLO26n W8A8 P3 quantization: scale=$scale zeroPoint=$zero"
            }
        }
        onInitializationStage("Initializing Vulkan GPU GMC pipelines (shader/pipeline creation)")
        val gmcStartedNs = SystemClock.elapsedRealtimeNanos()
        check(VulkanYuvPreprocessor.setGmcSortMode(1)) { "GPU GMC fused bitonic selector initialization failed" }
        onInitializationStage("GPU GMC core pipelines ready in %.1f ms".format(Locale.US, (SystemClock.elapsedRealtimeNanos() - gmcStartedNs) / 1_000_000.0))
        onInitializationStage("Configuring GPU GMC LK tile reuse")
        check(VulkanYuvPreprocessor.setGmcLkTileMode(3)) { "GPU GMC tile-reuse mode initialization failed" }
        onInitializationStage("Configuring GPU GMC 128-lane LK")
        check(VulkanYuvPreprocessor.setGmcLkWorkgroupSize(128)) { "GPU GMC 128-lane LK initialization failed" }
        check(VulkanYuvPreprocessor.setGmcLkVectorizedLoads(false)) { "GPU GMC scalar tile-load configuration failed" }
        check(VulkanYuvPreprocessor.setGmcLkEarlyExit(false)) { "GPU GMC full-iteration LK configuration failed" }
        onInitializationStage("Initializing Ultralytics Rust tracker")
        tracker = UltralyticsTrackerSession()
        gmcHistoryPrimed = false
        onInitializationStage("Detector initialization complete")
    }

    override fun detect(frame: VideoFrame): InferenceResult = try {
        detectFrame(frame)
    } catch (error: Throwable) {
        resetTemporalState()
        throw error
    }

    private fun detectFrame(frame: VideoFrame): InferenceResult {
        check(initReport.startsWith("PASS | ")) { "Detector is not initialized" }
        val startedNs = SystemClock.elapsedRealtimeNanos()
        val tensor = checkNotNull(output)
        val lumaPlane: ru.dronegcs.ai.core.FramePlane
        val nativeReport = when (frame.pixelFormat) {
            PixelFormat.NV21 -> {
                require(frame.planes.size == 1) { "NV21 frame must contain one packed plane" }
                val plane = frame.planes.single()
                require(plane.buffer.isDirect) { "NV21 input must be a direct ByteBuffer" }
                lumaPlane = plane
                VulkanYuvPreprocessor.runReducedCopyNv21Htp(
                    plane.buffer, plane.buffer.position(), plane.buffer.limit(), plane.rowStride,
                    frame.width, frame.height, frame.rotationDegrees, inputSize, tensor,
                )
            }
            PixelFormat.YUV_420_888 -> {
                require(frame.planes.size == 3) { "YUV_420_888 frame must contain Y, U and V planes" }
                val y = frame.planes[0]
                val u = frame.planes[1]
                val v = frame.planes[2]
                require(listOf(y, u, v).all { it.buffer.isDirect }) {
                    "YUV_420_888 planes must be direct ByteBuffers"
                }
                require(y.pixelStride == 1) { "Y plane pixelStride must be 1 for direct GMC input" }
                lumaPlane = y
                VulkanYuvPreprocessor.runReducedCopyYuv420Htp(
                    y.buffer, y.buffer.position(), y.buffer.limit(), y.rowStride, y.pixelStride,
                    u.buffer, u.buffer.position(), u.buffer.limit(), u.rowStride, u.pixelStride,
                    v.buffer, v.buffer.position(), v.buffer.limit(), v.rowStride, v.pixelStride,
                    frame.width, frame.height, frame.rotationDegrees, inputSize, tensor,
                )
            }
            PixelFormat.YUYV -> {
                require(frame.planes.size == 1) { "YUYV frame must contain one packed plane" }
                val plane = frame.planes.single()
                require(plane.buffer.isDirect && plane.pixelStride == 2) {
                    "YUYV input must be a direct packed ByteBuffer with pixelStride=2"
                }
                lumaPlane = plane
                VulkanYuvPreprocessor.runReducedCopyYuyvHtp(
                    plane.buffer, plane.buffer.position(), plane.buffer.limit(), plane.rowStride,
                    frame.width, frame.height, frame.rotationDegrees, inputSize, tensor,
                )
            }
        }
        check(nativeReport.startsWith("PASS | ") && nativeReport.contains("inputType=FastRPC") &&
            nativeReport.contains("nonCpuFullyAccelerated=yes") && nativeReport.contains("copiesToHtpInput=1")) {
            "FastRPC HTP inference failed: $nativeReport"
        }
        val decoded = decoder.decodeProfiled(
            YoloOutputTensor(intArrayOf(1, CLASS_COUNT + 4, candidateCount), tensor),
            transform(frame.width, frame.height, frame.rotationDegrees),
        )
        // YOLO boxes and P3 sample points use the upright, rotated inference image.
        // GMC and Ultralytics tracker use the original sensor-frame luma coordinates.
        val modelDetections = decoded.trackerCandidates.take(MAX_DETECTIONS)
        val detections = modelDetections.map { it.copy(box = rotateBoxToSensor(it.box, frame.rotationDegrees)) }
        val recoveryCandidates = decoded.recoveryCandidates.map {
            it.copy(box = rotateBoxToSensor(it.box, frame.rotationDegrees))
        }
        var sampleMs = 0.0
        var trackerMs = 0.0
        val features = if (modelDetections.isEmpty()) FloatArray(0) else FloatArray(modelDetections.size * 256)
        if (modelDetections.isNotEmpty()) {
            val sampleStarted = SystemClock.elapsedRealtimeNanos()
            val sampleReport = VulkanYuvPreprocessor.sampleP3Features(
                samplePoints(modelDetections, frame.width, frame.height, frame.rotationDegrees),
                features,
            )
            sampleMs = elapsedMs(sampleStarted)
            check(sampleReport.startsWith("PASS | ") && features.all(Float::isFinite)) {
                "P3 sampling failed: $sampleReport"
            }
            normalizeFeatures(features)
        }
        val gmcStarted = SystemClock.elapsedRealtimeNanos()
        val gmcResult = if (frame.pixelFormat == PixelFormat.YUYV) {
            VulkanYuvPreprocessor.processGmcFrameYuyvDirect(
                input = lumaPlane.buffer,
                offset = lumaPlane.buffer.position(),
                limit = lumaPlane.buffer.limit(),
                rowStride = lumaPlane.rowStride,
                width = frame.width,
                height = frame.height,
                flowOutput = gmcFlowOutput,
            )
        } else {
            VulkanYuvPreprocessor.processGmcFrameDirect(
                luma = lumaPlane.buffer,
                offset = lumaPlane.buffer.position(),
                limit = lumaPlane.buffer.limit(),
                rowStride = lumaPlane.rowStride,
                width = frame.width,
                height = frame.height,
                flowOutput = gmcFlowOutput,
            )
        }
        val gmcMs = elapsedMs(gmcStarted)
        if (gmcResult < 0) {
            failGmc("Vulkan GPU GMC dispatch failed: ${VulkanYuvPreprocessor.gmcStatus()}")
        }
        val gmcValidFlowCount = (0 until 400).count { gmcFlowOutput[it * 5 + 4] > 0.5f }
        val hadGmcHistory = gmcHistoryPrimed
        // Sparse LK can temporarily lose texture or valid correspondences. Keep the
        // detections and tracker epoch; Rust GMC uses an identity warp for this frame
        // when there are too few pairs or RANSAC cannot fit a reliable transform.
        val gmcIdentityFallback = hadGmcHistory && gmcValidFlowCount <= 4
        gmcHistoryPrimed = true
        val compactFlowForTracker =
            if (hadGmcHistory && !gmcIdentityFallback) gmcFlowOutput else FloatArray(0)

        val trackerStarted = SystemClock.elapsedRealtimeNanos()
        val tracks = checkNotNull(tracker).update(
            ptsNs = frame.timestampNs,
            frameWidth = frame.width,
            frameHeight = frame.height,
            detections = detections,
            recoveryCandidates = recoveryCandidates,
            p3Descriptors = features,
            gmcFlowRows = compactFlowForTracker,
        )
        trackerMs = elapsedMs(trackerStarted)
        val tracked = tracks.map { item ->
            val box = NormalizedBox(
                (item.left / frame.width).coerceIn(0f, 1f),
                (item.top / frame.height).coerceIn(0f, 1f),
                (item.right / frame.width).coerceIn(0f, 1f),
                (item.bottom / frame.height).coerceIn(0f, 1f),
            )
            val sourceDetection = detections.getOrNull(item.detectionIndex)
            if (sourceDetection != null) {
                sourceDetection.copy(box = box, trackId = item.trackId)
            } else {
                ru.dronegcs.ai.core.Detection(
                    classId = item.classId,
                    label = CocoLabels.names.getOrNull(item.classId) ?: "class-${item.classId}",
                    confidence = item.confidence,
                    box = box,
                    trackId = item.trackId,
                )
            }
        }
        val completedNs = SystemClock.elapsedRealtimeNanos()
        return InferenceResult(
            frameTimestampNs = frame.timestampNs,
            inferenceStartedNs = startedNs,
            inferenceCompletedNs = completedNs,
            detections = tracked,
            sourceWidth = frame.width,
            sourceHeight = frame.height,
            sourceRotationDegrees = frame.rotationDegrees,
            frameReceivedNs = frame.receivedAtNs,
            diagnostics = buildString {
                val inputFormat = when (frame.pixelFormat) {
                    PixelFormat.YUYV -> "YUYV"
                    PixelFormat.NV21 -> "NV21"
                    PixelFormat.YUV_420_888 -> "YUV_420_888"
                }
                val packedBytes = when (frame.pixelFormat) {
                    PixelFormat.YUYV -> frame.width.toLong() * frame.height * 2L
                    PixelFormat.NV21 -> frame.width.toLong() * frame.height * 3L / 2L
                    PixelFormat.YUV_420_888 -> null // Three independently-strided planes; no single packed size.
                }
                append("Input: $inputFormat | ${frame.width}×${frame.height}" +
                    (packedBytes?.let { " | $it bytes" } ?: " | 3 planes") + "\\n")
                append("Backend: $inputFormat → Vulkan CHW FP32 → one FastRPC copy → Qualcomm HTP\\n")
                append("HTP/P3: $initReport\nStages: $nativeReport\n")
                append("Tracked: ${tracked.size}/${modelDetections.size} | P3 sample %.3f ms | tracker %.3f ms".format(
                    Locale.US, sampleMs, trackerMs,
                ))
                append("\nUltralytics Rust tracker; P3 4×64→256; cameraMotionWarp=Vulkan GPU LK → Rust RANSAC; cpuGmcFallback=false; looseNmsRecovery=true; separateReID=false")
                append("\nGPU GMC: %.3f ms | valid LK pairs=%d | identityFallback=%s | %s".format(Locale.US, gmcMs, gmcValidFlowCount, gmcIdentityFallback, VulkanYuvPreprocessor.gmcTimingInfo()))
                append("\nE2E ms: %.2f | cpuFallback=false".format(Locale.US, elapsedMs(startedNs)))
            },
        )
    }

    override fun close() {
        if (closed) return
        closed = true
        initReport = "Closed"
        output = null
        tracker?.close()
        tracker = null
        gmcHistoryPrimed = false
        VulkanYuvPreprocessor.resetGmcHistory()
        VulkanYuvPreprocessor.shutdown()
    }

    private fun resetTemporalState() {
        gmcHistoryPrimed = false
        runCatching { VulkanYuvPreprocessor.resetGmcHistory() }
        runCatching { tracker?.reset() }
    }

    private fun failGmc(message: String): Nothing = error(message)

    /** Convert an upright/display-space normalized box back to sensor-frame coordinates. */
    private fun rotateBoxToSensor(box: NormalizedBox, rotationDegrees: Int): NormalizedBox =
        when (((rotationDegrees % 360) + 360) % 360) {
            90 -> NormalizedBox(box.top, 1f - box.right, box.bottom, 1f - box.left)
            180 -> NormalizedBox(1f - box.right, 1f - box.bottom, 1f - box.left, 1f - box.top)
            270 -> NormalizedBox(1f - box.bottom, box.left, 1f - box.top, box.right)
            else -> box
        }

    private fun transform(width: Int, height: Int, rotationDegrees: Int): LetterboxTransform {
        val rotation = ((rotationDegrees % 360) + 360) % 360
        require(rotation == 0 || rotation == 90 || rotation == 180 || rotation == 270)
        val sw = if (rotation == 90 || rotation == 270) height else width
        val sh = if (rotation == 90 || rotation == 270) width else height
        val scale = minOf(inputSize.toFloat() / sw, inputSize.toFloat() / sh)
        val rw = (sw * scale).roundToInt().coerceIn(1, inputSize)
        val rh = (sh * scale).roundToInt().coerceIn(1, inputSize)
        return LetterboxTransform(
            sw, sh, inputSize, inputSize, rw, rh,
            rw.toFloat() / sw, rh.toFloat() / sh,
            (inputSize - rw) / 2, (inputSize - rh) / 2,
        )
    }

    private fun samplePoints(
        detections: List<ru.dronegcs.ai.core.Detection>,
        width: Int,
        height: Int,
        rotationDegrees: Int,
    ): FloatArray {
        val rotation = ((rotationDegrees % 360) + 360) % 360
        val sw = if (rotation == 90 || rotation == 270) height else width
        val sh = if (rotation == 90 || rotation == 270) width else height
        val scale = minOf(inputSize.toFloat() / sw, inputSize.toFloat() / sh)
        val rw = (sw * scale).roundToInt().coerceIn(1, inputSize)
        val rh = (sh * scale).roundToInt().coerceIn(1, inputSize)
        val sx = rw.toFloat() / sw
        val sy = rh.toFloat() / sh
        val px = ((inputSize - rw) / 2).toFloat()
        val py = ((inputSize - rh) / 2).toFloat()
        val points = FloatArray(detections.size * 8)
        detections.forEachIndexed { index, detection ->
            val left = px + detection.box.left * sw * sx
            val top = py + detection.box.top * sh * sy
            val right = px + detection.box.right * sw * sx
            val bottom = py + detection.box.bottom * sh * sy
            val xs = floatArrayOf(left + (right - left) * .25f, left + (right - left) * .75f)
            val ys = floatArrayOf(top + (bottom - top) * .25f, top + (bottom - top) * .75f)
            val o = index * 8
            points[o] = xs[0] / 8f - .5f
            points[o + 1] = ys[0] / 8f - .5f
            points[o + 2] = xs[1] / 8f - .5f
            points[o + 3] = ys[0] / 8f - .5f
            points[o + 4] = xs[0] / 8f - .5f
            points[o + 5] = ys[1] / 8f - .5f
            points[o + 6] = xs[1] / 8f - .5f
            points[o + 7] = ys[1] / 8f - .5f
        }
        return points
    }

    private fun normalizeFeatures(features: FloatArray) {
        var offset = 0
        while (offset < features.size) {
            var norm2 = 0.0
            for (point in 0 until 4) {
                var pointNorm2 = 0.0
                val pointOffset = offset + point * 64
                for (channel in 0 until 64) {
                    val value = features[pointOffset + channel].toDouble()
                    check(value.isFinite())
                    pointNorm2 += value * value
                }
                check(pointNorm2 == 0.0 || kotlin.math.abs(sqrt(pointNorm2) - 1.0) < .02) {
                    "P3 point descriptor is not normalized: ${sqrt(pointNorm2)}"
                }
                norm2 += pointNorm2
            }
            val norm = sqrt(norm2)
            if (norm > 1e-12) for (i in 0 until 256) {
                features[offset + i] = (features[offset + i] / norm).toFloat()
            }
            offset += 256
        }
    }

    private fun elapsedMs(startedNs: Long) =
        (SystemClock.elapsedRealtimeNanos() - startedNs) / 1_000_000.0

    private companion object {
        const val CLASS_COUNT = 80
        const val MAX_DETECTIONS = 100
        fun candidatesFor(size: Int): Int {
            require(size > 0 && size % 32 == 0)
            return (size / 8) * (size / 8) + (size / 16) * (size / 16) + (size / 32) * (size / 32)
        }
    }
}
