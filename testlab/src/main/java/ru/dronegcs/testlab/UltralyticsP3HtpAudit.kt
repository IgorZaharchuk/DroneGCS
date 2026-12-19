package ru.dronegcs.testlab

import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import ru.dronegcs.ai.backend.litert.Yolo11CocoLabels
import ru.dronegcs.ai.core.Detection
import ru.dronegcs.ai.preprocess.LetterboxTransform
import ru.dronegcs.ai.preprocess.VulkanYuvPreprocessor
import ru.dronegcs.ai.yolo.YoloBoxFormat
import ru.dronegcs.ai.yolo.YoloCoordinateUnits
import ru.dronegcs.ai.yolo.YoloDecoder
import ru.dronegcs.ai.yolo.YoloDecoderConfig
import ru.dronegcs.ai.yolo.YoloOutputLayout
import ru.dronegcs.ai.yolo.YoloOutputTensor
import ru.dronegcs.ai.yolo.YoloScoreActivation
import ru.dronegcs.ai.yolo.YoloScoreFormat
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Verifies detector-native P3 export and sampled P3 readback on the Fold 7 HTP path.
 * This is a capability/performance audit, not the tracking benchmark itself.
 */
internal object UltralyticsP3HtpAudit {
    private const val INPUT_SIZE = 960
    private const val CLASS_COUNT = 80
    private const val CANDIDATES = 18_900
    private const val WARMUP = 10
    private const val MEASURED = 120
    private const val MAX_SAMPLES = 100

    private val decoder = YoloDecoder(
        YoloDecoderConfig(
            classCount = CLASS_COUNT,
            classNames = Yolo11CocoLabels.names,
            outputLayout = YoloOutputLayout.CHANNELS_FIRST,
            boxFormat = YoloBoxFormat.CENTER_XY_WIDTH_HEIGHT,
            scoreFormat = YoloScoreFormat.CLASS_SCORES_ONLY,
            scoreActivation = YoloScoreActivation.NONE,
            coordinateUnits = YoloCoordinateUnits.NORMALIZED,
            confidenceThreshold = 0.25f,
            iouThreshold = 0.45f,
            maxDetections = MAX_SAMPLES,
            classAwareNms = true,
        )
    )

    fun run(context: Context, shouldStop: () -> Boolean): TestOutcome {
        if (!VulkanYuvPreprocessor.deviceInfo().startsWith("READY | ")) {
            return TestOutcome(TestStatus.SKIP, "Vulkan unavailable; P3 audit requires the shared Vulkan preprocessor")
        }
        val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val summaries = mutableListOf<String>()
        for ((modelName, assetName) in listOf(
            "YOLO11n" to "yolo11n-960-ultralytics-tracker.tflite",
            "YOLO26n" to "yolo26n-960-ultralytics-tracker.tflite",
        )) {
            if (shouldStop()) return TestOutcome(TestStatus.SKIP, "Cancelled before $modelName P3 audit")
            val modelFile = File(context.cacheDir, assetName)
            if (!modelFile.isFile || modelFile.length() == 0L) {
                try {
                    context.assets.open(assetName).use { input ->
                        modelFile.outputStream().use { output -> input.copyTo(output) }
                    }
                } catch (error: Throwable) {
                    return TestOutcome(TestStatus.FAIL, "$modelName P3 asset missing: $assetName; ${error.message}")
                }
            }

            var source: VirtualVideoSource? = null
            try {
                TestLabProgress.report(
                    "$modelName · P3 HTP",
                    "Экспорт с embed=1 · FastRPC one-copy · HTP BURST · VTCM MAX",
                    if (modelName == "YOLO11n") 1 else 2,
                    2,
                )
                val initStarted = SystemClock.elapsedRealtimeNanos()
                val initReport = VulkanYuvPreprocessor.initializeFastRpcReducedCopyHtpSessionWithP3(
                    modelPath = modelFile.absolutePath,
                    nativeLibraryDir = context.applicationInfo.nativeLibraryDir,
                    inputSize = INPUT_SIZE,
                    vtcmSizeMb = -1,
                )
                val initMs = elapsedMs(initStarted)
                check(
                    initReport.startsWith("PASS | ") &&
                        initReport.contains("nonCpuFullyAccelerated=yes") &&
                        initReport.contains("inputType=FastRPC") &&
                        initReport.contains("htpPerformanceMode=BURST") &&
                        initReport.contains("vtcmSizeMb=MAX") &&
                        initReport.contains("p3Enabled=yes")
                ) { "$modelName P3 HTP initialization not proven: $initReport" }
                val channels = Regex("p3Channels=(\\d+)").find(initReport)
                    ?.groupValues?.get(1)?.toIntOrNull()
                    ?: error("$modelName P3 channel count missing: $initReport")
                check(channels > 0) { "$modelName P3 channel count is invalid: $channels" }

                source = VirtualVideoSource(context)
                val output = FloatArray((CLASS_COUNT + 4) * CANDIDATES)
                val e2eTimes = ArrayList<Double>(MEASURED)
                val p3LockTimes = ArrayList<Double>(MEASURED)
                val p3SampleTimes = ArrayList<Double>(MEASURED)
                var sampledDetections = 0L
                var sampleCount = 0L

                for (index in 0 until WARMUP + MEASURED) {
                    if (shouldStop()) return TestOutcome(TestStatus.SKIP, "Cancelled during $modelName P3 audit at frame $index")
                    val thermal = if (android.os.Build.VERSION.SDK_INT >= 29) power.currentThermalStatus else -1
                    if (thermal >= 3) {
                        return TestOutcome(TestStatus.SKIP, "Thermal stop during $modelName P3 audit at frame $index: $thermal")
                    }
                    val frame = source.nextFrame()
                    try {
                        check(frame.pixelFormat == ru.dronegcs.ai.core.PixelFormat.NV21 && frame.planes.size == 1) {
                            "P3 audit requires packed NV21 frames"
                        }
                        val plane = frame.planes.single()
                        val input = plane.buffer
                        check(input.isDirect) { "P3 audit NV21 input must be direct" }
                        val inferenceStarted = SystemClock.elapsedRealtimeNanos()
                        val nativeReport = VulkanYuvPreprocessor.runReducedCopyNv21Htp(
                            input = input,
                            inputOffset = input.position(),
                            inputLimit = input.limit(),
                            rowStride = plane.rowStride,
                            width = frame.width,
                            height = frame.height,
                            rotationDegrees = frame.rotationDegrees,
                            outputSize = INPUT_SIZE,
                            output = output,
                        )
                        check(
                            nativeReport.startsWith("PASS | ") &&
                                nativeReport.contains("inputType=FastRPC") &&
                                nativeReport.contains("nonCpuFullyAccelerated=yes") &&
                                nativeReport.contains("copiesToHtpInput=1")
                        ) { "$modelName P3 HTP inference failed: $nativeReport" }

                        val decoded = decoder.decodeProfiled(
                            YoloOutputTensor(intArrayOf(1, CLASS_COUNT + 4, CANDIDATES), output),
                            transform(frame.width, frame.height, frame.rotationDegrees),
                        )
                        val detections = decoded.detections.take(MAX_SAMPLES)
                        val inferenceMs = elapsedMs(inferenceStarted)
                        val points = samplePoints(
                            detections,
                            frame.width,
                            frame.height,
                            frame.rotationDegrees,
                        )
                        val sampledCount = points.size / 8
                        val features = FloatArray(sampledCount * 4 * channels)
                        val sampleStarted = SystemClock.elapsedRealtimeNanos()
                        val sampleReport = VulkanYuvPreprocessor.sampleP3Features(points, features)
                        val sampleWallMs = elapsedMs(sampleStarted)
                        check(sampleReport.startsWith("PASS | ")) {
                            "$modelName P3 sampling failed: $sampleReport"
                        }
                        check(features.all { it.isFinite() }) { "$modelName P3 descriptors contain non-finite values" }
                        normalizeUltralyticsFeatureVectors(features, channels)

                        if (index >= WARMUP) {
                            e2eTimes += inferenceMs
                            p3LockTimes += parseMetric(sampleReport, "p3LockMs")
                            p3SampleTimes += sampleWallMs
                            sampledDetections += detections.size
                            sampleCount += sampledCount
                        }
                        TestLabProgress.report(
                            "$modelName · P3 HTP",
                            "P3 channels=$channels · detections=${detections.size} · samples=$sampledCount",
                            if (modelName == "YOLO11n") 1 else 2,
                            2,
                            index + 1,
                            WARMUP + MEASURED,
                        )
                    } finally {
                        frame.close()
                    }
                }

                summaries += buildString {
                    append("$modelName: initMs=${fmt(initMs)}; p3Channels=$channels; ")
                    append("P3Lock p50/p95=${fmt(percentile(p3LockTimes, 0.50))}/${fmt(percentile(p3LockTimes, 0.95))}ms; ")
                    append("P3 sample total p50/p95=${fmt(percentile(p3SampleTimes, 0.50))}/${fmt(percentile(p3SampleTimes, 0.95))}ms; ")
                    append("HTP pipeline p50/p95=${fmt(percentile(e2eTimes, 0.50))}/${fmt(percentile(e2eTimes, 0.95))}ms; ")
                    append("P3Bytes=${channels * 120 * 120 * 4}; detectionsMeasured=$sampledDetections; descriptors=$sampleCount")
                }
            } catch (error: Throwable) {
                return TestOutcome(TestStatus.FAIL, "$modelName P3 HTP audit failed: ${error.message}\n${summaries.joinToString("\n")}")
            } finally {
                source?.close()
                VulkanYuvPreprocessor.shutdown()
            }
        }
        return TestOutcome(TestStatus.PASS, summaries.joinToString("\n"))
    }

    private fun samplePoints(
        detections: List<Detection>,
        width: Int,
        height: Int,
        rotationDegrees: Int,
    ): FloatArray {
        if (detections.isEmpty()) return floatArrayOf(59.5f, 59.5f, 60.5f, 59.5f, 59.5f, 60.5f, 60.5f, 60.5f)
        val rotation = ((rotationDegrees % 360) + 360) % 360
        val sourceWidth = if (rotation == 90 || rotation == 270) height else width
        val sourceHeight = if (rotation == 90 || rotation == 270) width else height
        val scale = minOf(INPUT_SIZE.toFloat() / sourceWidth, INPUT_SIZE.toFloat() / sourceHeight)
        val resizedWidth = (sourceWidth * scale).roundToInt().coerceIn(1, INPUT_SIZE)
        val resizedHeight = (sourceHeight * scale).roundToInt().coerceIn(1, INPUT_SIZE)
        val scaleX = resizedWidth.toFloat() / sourceWidth
        val scaleY = resizedHeight.toFloat() / sourceHeight
        // Match the native Vulkan letterbox: odd padding leaves the extra pixel on right/bottom.
        val padLeft = ((INPUT_SIZE - resizedWidth) / 2).toFloat()
        val padTop = ((INPUT_SIZE - resizedHeight) / 2).toFloat()
        val points = FloatArray(detections.size * 8)
        detections.forEachIndexed { index, detection ->
            val left = padLeft + detection.box.left * sourceWidth * scaleX
            val top = padTop + detection.box.top * sourceHeight * scaleY
            val right = padLeft + detection.box.right * sourceWidth * scaleX
            val bottom = padTop + detection.box.bottom * sourceHeight * scaleY
            val xs = floatArrayOf(left + (right - left) * 0.25f, left + (right - left) * 0.75f)
            val ys = floatArrayOf(top + (bottom - top) * 0.25f, top + (bottom - top) * 0.75f)
            val offset = index * 8
            points[offset] = xs[0] / 8f - 0.5f
            points[offset + 1] = ys[0] / 8f - 0.5f
            points[offset + 2] = xs[1] / 8f - 0.5f
            points[offset + 3] = ys[0] / 8f - 0.5f
            points[offset + 4] = xs[0] / 8f - 0.5f
            points[offset + 5] = ys[1] / 8f - 0.5f
            points[offset + 6] = xs[1] / 8f - 0.5f
            points[offset + 7] = ys[1] / 8f - 0.5f
        }
        return points
    }

    /**
     * Match Ultralytics Inference's detector-native embed contract:
     * normalize each of four 64-channel P3 samples, then L2-normalize
     * the concatenated 4*C vector for each detection.
     */
    private fun normalizeUltralyticsFeatureVectors(features: FloatArray, channels: Int) {
        require(channels == 64) { "Ultralytics Tracker expects 64 P3 channels, got $channels" }
        val pointSize = channels
        val vectorSize = pointSize * 4
        require(features.size % vectorSize == 0) {
            "P3 feature buffer is not a sequence of four-point descriptors"
        }
        var offset = 0
        while (offset < features.size) {
            var vectorNorm2 = 0.0
            for (point in 0 until 4) {
                var pointNorm2 = 0.0
                val pointOffset = offset + point * pointSize
                for (channel in 0 until pointSize) {
                    val value = features[pointOffset + channel].toDouble()
                    check(value.isFinite()) { "P3 descriptor contains a non-finite value" }
                    pointNorm2 += value * value
                }
                check(pointNorm2 == 0.0 || kotlin.math.abs(sqrt(pointNorm2) - 1.0) < 0.02) {
                    "P3 point descriptor is not L2-normalized: norm=${sqrt(pointNorm2)}"
                }
                vectorNorm2 += pointNorm2
            }
            val vectorNorm = sqrt(vectorNorm2)
            if (vectorNorm > 1e-12) {
                for (index in 0 until vectorSize) {
                    features[offset + index] = (features[offset + index] / vectorNorm).toFloat()
                }
                var normalizedNorm2 = 0.0
                for (index in 0 until vectorSize) {
                    val value = features[offset + index].toDouble()
                    normalizedNorm2 += value * value
                }
                check(kotlin.math.abs(sqrt(normalizedNorm2) - 1.0) < 0.002) {
                    "Ultralytics feature vector is not L2-normalized: norm=${sqrt(normalizedNorm2)}"
                }
            }
            offset += vectorSize
        }
    }

    private fun transform(width: Int, height: Int, rotationDegrees: Int): LetterboxTransform {
        val rotation = ((rotationDegrees % 360) + 360) % 360
        require(rotation == 0 || rotation == 90 || rotation == 180 || rotation == 270)
        val sourceWidth = if (rotation == 90 || rotation == 270) height else width
        val sourceHeight = if (rotation == 90 || rotation == 270) width else height
        val scale = minOf(INPUT_SIZE.toFloat() / sourceWidth, INPUT_SIZE.toFloat() / sourceHeight)
        val resizedWidth = (sourceWidth * scale).roundToInt().coerceIn(1, INPUT_SIZE)
        val resizedHeight = (sourceHeight * scale).roundToInt().coerceIn(1, INPUT_SIZE)
        return LetterboxTransform(
            sourceWidth = sourceWidth,
            sourceHeight = sourceHeight,
            targetWidth = INPUT_SIZE,
            targetHeight = INPUT_SIZE,
            resizedWidth = resizedWidth,
            resizedHeight = resizedHeight,
            scaleX = resizedWidth.toFloat() / sourceWidth,
            scaleY = resizedHeight.toFloat() / sourceHeight,
            padLeft = (INPUT_SIZE - resizedWidth) / 2,
            padTop = (INPUT_SIZE - resizedHeight) / 2,
        )
    }

    private fun parseMetric(report: String, key: String): Double =
        Regex("$key=([0-9.]+)").find(report)?.groupValues?.get(1)?.toDoubleOrNull()
            ?: error("Missing $key in P3 sampling report: $report")

    private fun elapsedMs(startedNs: Long): Double =
        (SystemClock.elapsedRealtimeNanos() - startedNs) / 1_000_000.0

    private fun percentile(values: List<Double>, quantile: Double): Double {
        check(values.isNotEmpty())
        val sorted = values.sorted()
        return sorted[((sorted.size - 1) * quantile).roundToInt().coerceIn(0, sorted.lastIndex)]
    }

    private fun fmt(value: Double) = "%.3f".format(Locale.US, value)
}
