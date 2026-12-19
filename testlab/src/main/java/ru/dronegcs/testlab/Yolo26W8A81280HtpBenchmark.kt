package ru.dronegcs.testlab

import android.content.Context
import android.os.Build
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
import java.util.zip.CRC32
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** On-device qualification of the research-only YOLO26n W8A8 1280 HTP/P3 model. */
internal object Yolo26W8A81280HtpBenchmark {
    private const val INPUT_SIZE = 1280
    private const val CLASS_COUNT = 80
    private const val CANDIDATES = 33_600
    private const val P3_CHANNELS = 64
    private const val P3_GRID = 160
    private const val WARMUP = 30
    private const val MEASURED = 300
    private const val MAX_DETECTIONS = 100
    private const val EXPECTED_OUTPUT_ELEMENTS = (CLASS_COUNT + 4) * CANDIDATES
    private const val EXPECTED_P3_ELEMENTS = P3_CHANNELS * P3_GRID * P3_GRID
    private const val ASSET = "yolo26n-1280-w8a8-ultralytics-tracker.tflite"

    private data class Timings(
        val prep: Double,
        val transfer: Double,
        val htp: Double,
        val readback: Double,
        val decode: Double,
        val p3Lock: Double,
        val p3Sample: Double,
    )

    private class StopBenchmark(message: String) : RuntimeException(message)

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
            maxDetections = MAX_DETECTIONS,
            classAwareNms = true,
        ),
    )

    fun run(context: Context, shouldStop: () -> Boolean): TestOutcome {
        if (!VulkanYuvPreprocessor.deviceInfo().startsWith("READY | ")) {
            return TestOutcome(TestStatus.SKIP, "Vulkan unavailable; W8A8 1280 qualification requires the shared Vulkan NV21 preprocessor")
        }
        val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val modelFile = File(context.cacheDir, ASSET)
        val csvFile = File(context.filesDir, "yolo26-w8a8-1280-htp.csv")
        csvFile.delete()
        var source: VirtualVideoSource? = null
        try {
            if (!modelFile.isFile || modelFile.length() == 0L) {
                context.assets.open(ASSET).use { input ->
                    modelFile.outputStream().use { output -> input.copyTo(output) }
                }
            }
            check(modelFile.length() > 0L) { "W8A8 1280 model asset is empty" }
            TestLabProgress.report(
                "YOLO26n W8A8 · HTP 1280",
                "Strict FastRPC one-copy · HTP BURST · VTCM MAX · INT8 P3",
                1,
                1,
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
                    initReport.contains("requireFastRpc=yes") &&
                    initReport.contains("inputType=FastRPC") &&
                    initReport.contains("htpPerformanceMode=BURST") &&
                    initReport.contains("vtcmSizeMb=MAX") &&
                    initReport.contains("sharedInputAddressMatch=yes") &&
                    initReport.contains("sharedInputFdValid=yes") &&
                    initReport.contains("p3Enabled=yes"),
            ) { "W8A8 HTP initialization/CPU-fallback contract not proven: $initReport" }
            check(initReport.contains("p3Quantization=INT8")) {
                "Runtime HTP P3 output is not INT8: $initReport"
            }
            check(initReport.contains("p3OutputType=")) { "HTP P3 output buffer type missing: $initReport" }
            check(initReport.contains("p3Elements=$EXPECTED_P3_ELEMENTS")) {
                "Unexpected P3 element count; expected $EXPECTED_P3_ELEMENTS: $initReport"
            }
            check(initReport.contains("p3Channels=$P3_CHANNELS") && initReport.contains("p3Grid=${P3_GRID}x$P3_GRID")) {
                "Unexpected P3 channel/grid shape; expected [1,64,160,160]: $initReport"
            }
            check(initReport.contains("outputElements=$EXPECTED_OUTPUT_ELEMENTS")) {
                "Unexpected detection output size; expected $EXPECTED_OUTPUT_ELEMENTS: $initReport"
            }
            val p3Scale = metric(initReport, "p3Scale")
            val p3ZeroPoint = metric(initReport, "p3ZeroPoint").toInt()
            check(p3Scale > 0.0 && p3Scale.isFinite() && p3ZeroPoint in -128..127) {
                "Invalid INT8 P3 quantization parameters: scale=$p3Scale zeroPoint=$p3ZeroPoint"
            }

            source = VirtualVideoSource(context)
            val output = FloatArray(EXPECTED_OUTPUT_ELEMENTS)
            val outputShape = intArrayOf(1, CLASS_COUNT + 4, CANDIDATES)
            val prepTimes = ArrayList<Double>(MEASURED)
            val transferTimes = ArrayList<Double>(MEASURED)
            val htpTimes = ArrayList<Double>(MEASURED)
            val readbackTimes = ArrayList<Double>(MEASURED)
            val decodeTimes = ArrayList<Double>(MEASURED)
            val p3LockTimes = ArrayList<Double>(MEASURED)
            val p3SampleTimes = ArrayList<Double>(MEASURED)
            var detectionTotal = 0L
            var descriptorTotal = 0L
            var nonZeroDescriptorTotal = 0L
            var checksumAggregate = 0L
            var frameWidth = 0
            var frameHeight = 0

            csvFile.bufferedWriter().use { csv ->
                csv.appendLine("frame_index,pts_ns,crc32,detections,p3_descriptors,p3_nonzero_descriptors,prep_ms,fastrpc_write_ms,htp_run_ms,readback_ms,decode_ms,p3_lock_ms,p3_sample_wall_ms")
                for (index in 0 until WARMUP + MEASURED) {
                    if (shouldStop()) throw StopBenchmark("Cancelled at decoded frame $index")
                    val thermal = thermalStatus(power)
                    if (thermal >= 3) throw StopBenchmark("Thermal stop at frame $index: ${thermalName(thermal)}")
                    val frame = source.nextFrame()
                    try {
                        check(frame.pixelFormat == ru.dronegcs.ai.core.PixelFormat.NV21 && frame.planes.size == 1) {
                            "W8A8 benchmark requires packed NV21 frames"
                        }
                        val plane = frame.planes.single()
                        val input = plane.buffer
                        check(input.isDirect) { "W8A8 NV21 input must be a direct buffer" }
                        if (frameWidth == 0) {
                            frameWidth = frame.width
                            frameHeight = frame.height
                        }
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
                                nativeReport.contains("copiesToHtpInput=1"),
                        ) { "W8A8 HTP inference/one-copy contract failed at frame $index: $nativeReport" }

                        val decodeStarted = SystemClock.elapsedRealtimeNanos()
                        val decoded = decoder.decodeProfiled(
                            YoloOutputTensor(outputShape, output),
                            transform(frame.width, frame.height, frame.rotationDegrees),
                        )
                        val detections = decoded.detections.take(MAX_DETECTIONS)
                        val decodeMs = elapsedMs(decodeStarted)

                        var p3LockMs = 0.0
                        var p3SampleMs = 0.0
                        var descriptorCount = 0
                        var nonZeroDescriptors = 0
                        if (detections.isNotEmpty()) {
                            val points = samplePoints(detections, frame.width, frame.height, frame.rotationDegrees)
                            val features = FloatArray(detections.size * 4 * P3_CHANNELS)
                            val sampleStarted = SystemClock.elapsedRealtimeNanos()
                            val sampleReport = VulkanYuvPreprocessor.sampleP3Features(points, features)
                            p3SampleMs = elapsedMs(sampleStarted)
                            check(sampleReport.startsWith("PASS | ")) {
                                "INT8 P3 readback/dequantization failed at frame $index: $sampleReport"
                            }
                            check(features.size == detections.size * 256 && features.all(Float::isFinite)) {
                                "Invalid dequantized P3 descriptor buffer at frame $index"
                            }
                            nonZeroDescriptors = normalizeAndValidateDescriptors(features)
                            descriptorCount = features.size / 256
                            p3LockMs = metric(sampleReport, "p3LockMs")
                        }

                        if (index >= WARMUP) {
                            val checksum = frameChecksum(frame)
                            checksumAggregate = (checksumAggregate * 31L + checksum) and 0x7fff_ffff_ffff_ffffL
                            val timings = Timings(
                                prep = metric(nativeReport, "prep"),
                                transfer = metric(nativeReport, "write"),
                                htp = metric(nativeReport, "run"),
                                readback = metric(nativeReport, "read"),
                                decode = decodeMs,
                                p3Lock = p3LockMs,
                                p3Sample = p3SampleMs,
                            )
                            prepTimes += timings.prep
                            transferTimes += timings.transfer
                            htpTimes += timings.htp
                            readbackTimes += timings.readback
                            decodeTimes += timings.decode
                            p3LockTimes += timings.p3Lock
                            p3SampleTimes += timings.p3Sample
                            detectionTotal += detections.size
                            descriptorTotal += descriptorCount
                            nonZeroDescriptorTotal += nonZeroDescriptors
                            csv.append((index - WARMUP).toString()).append(',')
                                .append(frame.timestampNs.toString()).append(',')
                                .append(checksum.toString()).append(',')
                                .append(detections.size.toString()).append(',')
                                .append(descriptorCount.toString()).append(',')
                                .append(nonZeroDescriptors.toString()).append(',')
                                .append(fmt(timings.prep)).append(',')
                                .append(fmt(timings.transfer)).append(',')
                                .append(fmt(timings.htp)).append(',')
                                .append(fmt(timings.readback)).append(',')
                                .append(fmt(timings.decode)).append(',')
                                .append(fmt(timings.p3Lock)).append(',')
                                .appendLine(fmt(timings.p3Sample))
                        }
                        TestLabProgress.report(
                            "YOLO26n W8A8 · HTP 1280",
                            "frame=${index + 1}/${WARMUP + MEASURED} · detections=${detections.size} · P3 descriptors=$descriptorCount",
                            1,
                            1,
                            index + 1,
                            WARMUP + MEASURED,
                        )
                    } finally {
                        frame.close()
                    }
                }
            }
            check(prepTimes.size == MEASURED) { "Incomplete measurement: ${prepTimes.size}/$MEASURED frames" }
            check(detectionTotal > 0L) { "YOLO26n W8A8 produced no detections over $MEASURED measured frames" }
            check(descriptorTotal > 0L && nonZeroDescriptorTotal > 0L) {
                "INT8 P3 sampling produced no usable descriptors: total=$descriptorTotal nonZero=$nonZeroDescriptorTotal"
            }
            val finalThermal = thermalStatus(power)
            val report = buildString {
                append("benchmark=YOLO26n-W8A8-1280-HTP-P3; source=testvideo-v1.mp4; ")
                append("warmup=$WARMUP; measured=$MEASURED; frameSize=${frameWidth}x$frameHeight; ")
                append("modelBytes=${modelFile.length()}; initMs=${fmt(initMs)}; ")
                append("input=NCHW-FP32-1280; detectionOutput=[1,84,$CANDIDATES]-FP32; ")
                append("P3=[1,64,$P3_GRID,$P3_GRID]-INT8-dequantized-to-FP32; ")
                append("P3Scale=${fmt(p3Scale)}; P3ZeroPoint=$p3ZeroPoint; ")
                append("FastRPC=one-copy; HTP=BURST; VTCM=MAX; cpuFallback=forbidden; ")
                append("frameChecksumAggregate=$checksumAggregate; detections=$detectionTotal; ")
                append("P3Descriptors=$descriptorTotal; P3NonZeroDescriptors=$nonZeroDescriptorTotal; ")
                append("PrepMs[p50/p95/max]=${stats(prepTimes)}; FastRPCWriteMs[p50/p95/max]=${stats(transferTimes)}; ")
                append("HTPRunMs[p50/p95/max]=${stats(htpTimes)}; OutputReadbackMs[p50/p95/max]=${stats(readbackTimes)}; ")
                append("DecodeMs[p50/p95/max]=${stats(decodeTimes)}; P3LockMs[p50/p95/max]=${stats(p3LockTimes)}; ")
                append("P3SampleWallMs[p50/p95/max]=${stats(p3SampleTimes)}; ")
                append("thermalEnd=${thermalName(finalThermal)}; csv=yolo26-w8a8-1280-htp.csv")
            }
            return if (finalThermal < 3) TestOutcome(TestStatus.PASS, report)
            else TestOutcome(TestStatus.SKIP, report)
        } catch (stop: StopBenchmark) {
            return TestOutcome(TestStatus.SKIP, "${stop.message}; W8A8 1280 qualification incomplete")
        } catch (error: Throwable) {
            return TestOutcome(
                if (shouldStop()) TestStatus.SKIP else TestStatus.FAIL,
                "${error.javaClass.simpleName}: ${error.message}\n" + error.stackTraceToString().take(6_000),
            )
        } finally {
            source?.close()
            VulkanYuvPreprocessor.shutdown()
        }
    }

    private fun samplePoints(detections: List<Detection>, width: Int, height: Int, rotationDegrees: Int): FloatArray {
        val rotation = ((rotationDegrees % 360) + 360) % 360
        require(rotation == 0 || rotation == 90 || rotation == 180 || rotation == 270)
        val sourceWidth = if (rotation == 90 || rotation == 270) height else width
        val sourceHeight = if (rotation == 90 || rotation == 270) width else height
        val scale = minOf(INPUT_SIZE.toFloat() / sourceWidth, INPUT_SIZE.toFloat() / sourceHeight)
        val resizedWidth = (sourceWidth * scale).roundToInt().coerceIn(1, INPUT_SIZE)
        val resizedHeight = (sourceHeight * scale).roundToInt().coerceIn(1, INPUT_SIZE)
        val scaleX = resizedWidth.toFloat() / sourceWidth
        val scaleY = resizedHeight.toFloat() / sourceHeight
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

    private fun normalizeAndValidateDescriptors(features: FloatArray): Int {
        val vectorSize = P3_CHANNELS * 4
        require(features.size % vectorSize == 0)
        var nonZero = 0
        var offset = 0
        while (offset < features.size) {
            var vectorNorm2 = 0.0
            for (point in 0 until 4) {
                var pointNorm2 = 0.0
                val pointOffset = offset + point * P3_CHANNELS
                for (channel in 0 until P3_CHANNELS) {
                    val value = features[pointOffset + channel].toDouble()
                    check(value.isFinite())
                    pointNorm2 += value * value
                }
                check(pointNorm2 == 0.0 || kotlin.math.abs(sqrt(pointNorm2) - 1.0) < 0.02) {
                    "Dequantized P3 point descriptor is not L2-normalized: ${sqrt(pointNorm2)}"
                }
                if (pointNorm2 > 1e-12) nonZero++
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
                    "Combined 256-value Ultralytics descriptor is not normalized"
                }
            }
            offset += vectorSize
        }
        return nonZero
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
            sourceWidth, sourceHeight, INPUT_SIZE, INPUT_SIZE, resizedWidth, resizedHeight,
            resizedWidth.toFloat() / sourceWidth, resizedHeight.toFloat() / sourceHeight,
            (INPUT_SIZE - resizedWidth) / 2, (INPUT_SIZE - resizedHeight) / 2,
        )
    }

    private fun frameChecksum(frame: ru.dronegcs.ai.core.VideoFrame): Long {
        val buffer = frame.planes.single().buffer.duplicate()
        buffer.position(0)
        return CRC32().apply { update(buffer) }.value
    }

    private fun metric(report: String, key: String): Double {
        val value = Regex("""\b${Regex.escape(key)}=(-?[0-9]+(?:\.[0-9]+)?)""")
            .find(report)?.groupValues?.get(1)
            ?: error("Missing '$key' in native report: $report")
        return value.toDouble()
    }

    private fun stats(values: List<Double>): String =
        "${fmt(percentile(values, 0.50))}/${fmt(percentile(values, 0.95))}/${fmt(values.maxOrNull() ?: 0.0)}"

    private fun percentile(values: List<Double>, quantile: Double): Double {
        check(values.isNotEmpty())
        val sorted = values.sorted()
        return sorted[((sorted.size - 1) * quantile).roundToInt().coerceIn(0, sorted.lastIndex)]
    }

    private fun thermalStatus(power: PowerManager): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) power.currentThermalStatus else -1

    private fun thermalName(status: Int): String = when (status) {
        0 -> "NONE"; 1 -> "LIGHT"; 2 -> "MODERATE"; 3 -> "SEVERE"
        4 -> "CRITICAL"; 5 -> "EMERGENCY"; 6 -> "SHUTDOWN"
        else -> "UNKNOWN($status)"
    }

    private fun elapsedMs(startedNs: Long): Double =
        (SystemClock.elapsedRealtimeNanos() - startedNs) / 1_000_000.0

    private fun fmt(value: Double): String = "%.3f".format(Locale.US, value)
}
