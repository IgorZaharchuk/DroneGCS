package ru.dronegcs.testlab

import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.Environment
import ru.dronegcs.ai.backend.litert.Yolo11CocoLabels
import ru.dronegcs.ai.backend.litert.Yolo11nReducedCopyDetector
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

/** Same-frame comparison: production YOLO11n FastRPC one-copy vs YOLO26n LiteRT HTP. */
internal object Yolo26ComparisonBenchmark {
    private const val INPUT_SIZE = 960
    private const val CLASS_COUNT = 80
    private const val WARMUP = 30
    private const val MEASURED = 960
    private const val PAD = 114f / 255f
    private const val MATCH_IOU = 0.50

    private data class Sample(
        val baselineMs: Double,
        val preprocessMs: Double,
        val writeMs: Double,
        val runMs: Double,
        val readMs: Double,
        val decodeMs: Double,
        val nativeRunMs: Double,
        val baseline: List<Detection>,
        val candidate: List<Detection>,
    )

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
            maxDetections = 100,
            classAwareNms = true,
        )
    )

    fun run(context: Context, shouldStop: () -> Boolean): TestOutcome {
        if (!VulkanYuvPreprocessor.deviceInfo().startsWith("READY | ")) {
            return TestOutcome(TestStatus.SKIP, "Vulkan unavailable; both profiles require the shared Vulkan NV21 preprocessor")
        }
        val modelFile = File(context.cacheDir, "testlab-yolo26n-960.tflite")
        if (!modelFile.isFile || modelFile.length() == 0L) {
            context.assets.open("yolo26n-960.tflite").use { input ->
                modelFile.outputStream().use { output -> input.copyTo(output) }
            }
        }

        val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val thermalBefore = thermalStatus(power)
        var source: VirtualVideoSource? = null
        var baseline: Yolo11nReducedCopyDetector? = null
        var environment: Environment? = null
        var model: CompiledModel? = null
        var inputs: List<com.google.ai.edge.litert.TensorBuffer> = emptyList()
        var outputs: List<com.google.ai.edge.litert.TensorBuffer> = emptyList()
        try {
            TestLabProgress.report("Подготовка сравнения", "YOLO11n production MAX ↔ YOLO26n FP32 HTP · 960×960", 0, 2)
            val baselineDetector = Yolo11nReducedCopyDetector(
                context = context,
                inputSize = INPUT_SIZE,
                htpVtcmSizeMb = -1,
                modelAsset = "yolo11n-960.tflite",
            )
            baseline = baselineDetector
            val baselineInitStarted = SystemClock.elapsedRealtimeNanos()
            baselineDetector.initialize()
            val baselineInitMs = elapsedMs(baselineInitStarted)

            environment = Environment.create(
                context,
                mapOf(
                    Environment.Option.DispatchLibraryDir to context.applicationInfo.nativeLibraryDir,
                    Environment.Option.CompilerPluginLibraryDir to context.applicationInfo.nativeLibraryDir,
                ),
                true,
            )
            val options = CompiledModel.Options(Accelerator.NPU).apply {
                disableAutoFallbackToCpu()
                qualcommOptions = CompiledModel.QualcommOptions(
                    htpPerformanceMode = CompiledModel.QualcommOptions.HtpPerformanceMode.BURST,
                )
            }
            TestLabProgress.report("Компиляция YOLO26 HTP", "yolo26n-960.tflite · HTP v79 · BURST · CPU fallback disabled", 1, 2)
            val compileStarted = SystemClock.elapsedRealtimeNanos()
            val compiledModel = CompiledModel.create(modelFile.absolutePath, options, environment)
            model = compiledModel
            val compileMs = elapsedMs(compileStarted)
            inputs = compiledModel.createInputBuffers()
            outputs = compiledModel.createOutputBuffers()
            check(inputs.size == 1 && outputs.size == 1) {
                "YOLO26 expected one input/output tensor, got ${inputs.size}/${outputs.size}"
            }

            val tensorElements = 3 * INPUT_SIZE * INPUT_SIZE
            val tensor = FloatArray(tensorElements)
            val expectedOutputElements = (CLASS_COUNT + 4) * candidateCount(INPUT_SIZE)
            val outputShape = intArrayOf(1, CLASS_COUNT + 4, candidateCount(INPUT_SIZE))
            val activeSource = VirtualVideoSource(context)
            source = activeSource
            val samples = ArrayList<Sample>(MEASURED)
            var nv21 = ByteArray(0)
            var frameSize = "unknown"
            var candidateOutputShape = "unknown"

            TestLabProgress.report("Сравнение кадров", "Общий testvideo-v1.mp4 · прогрев $WARMUP · измерение $MEASURED кадров", 0, 2, 0, WARMUP + MEASURED)
            for (index in 0 until WARMUP + MEASURED) {
                if (shouldStop()) return TestOutcome(TestStatus.SKIP, "Stopped at frame $index")
                val thermalNow = thermalStatus(power)
                if (thermalNow >= 3) {
                    return TestOutcome(TestStatus.SKIP, "Thermal stop at frame $index: ${thermalName(thermalNow)}")
                }
                val frame = activeSource.nextFrame()
                try {
                    check(frame.pixelFormat == ru.dronegcs.ai.core.PixelFormat.NV21 && frame.planes.size == 1) {
                        "Test video must decode to one-plane NV21"
                    }
                    val plane = frame.planes.single()
                    check(plane.buffer.isDirect) { "Test video NV21 buffer must be direct" }
                    if (frameSize == "unknown") frameSize = "${frame.width}x${frame.height}"

                    val baselineStarted = SystemClock.elapsedRealtimeNanos()
                    val baselineResult = baselineDetector.detect(frame)
                    val baselineMs = elapsedMs(baselineStarted)
                    if (index == 0) {
                        val diagnostics = baselineResult.diagnostics.orEmpty()
                        check(
                            diagnostics.contains("nonCpuFullyAccelerated=yes") &&
                                diagnostics.contains("sharedInputAddressMatch=yes") &&
                                diagnostics.contains("sharedInputFdValid=yes") &&
                                diagnostics.contains("inputType=FastRPC") &&
                                diagnostics.contains("copiesToHtpInput=1") &&
                                diagnostics.contains("cpuFallback=false")
                        ) { "YOLO11n production FastRPC one-copy contract not proven: $diagnostics" }
                        val session = diagnostics.lineSequence().firstOrNull { it.startsWith("HTP session: ") }.orEmpty()
                        check(session.contains("htpPerformanceMode=BURST")) { "YOLO11n expected BURST: $session" }
                        check(session.contains("vtcmSizeMb=MAX")) { "YOLO11n expected VTCM MAX: $session" }
                    }

                    val expectedNv21Bytes = frame.width * frame.height * 3 / 2
                    if (nv21.isEmpty()) nv21 = ByteArray(expectedNv21Bytes)
                    check(nv21.size == expectedNv21Bytes) { "Test video frame dimensions changed during replay" }
                    val bytes = plane.buffer.duplicate()
                    bytes.position(0)
                    bytes.get(nv21)
                    val preprocessStarted = SystemClock.elapsedRealtimeNanos()
                    check(
                        VulkanYuvPreprocessor.processNv21(
                            nv21, 0, nv21.size, plane.rowStride, frame.width, frame.height,
                            frame.rotationDegrees, tensor, INPUT_SIZE, INPUT_SIZE, PAD,
                        )
                    ) { "YOLO26 Vulkan preprocessing failed" }
                    val preprocessMs = elapsedMs(preprocessStarted)

                    val writeStarted = SystemClock.elapsedRealtimeNanos()
                    inputs[0].writeFloat(tensor)
                    val writeMs = elapsedMs(writeStarted)
                    val runStarted = SystemClock.elapsedRealtimeNanos()
                    compiledModel.run(inputs, outputs)
                    val runMs = elapsedMs(runStarted)
                    val nativeRunMs = compiledModel.lastNativeInferenceDurationNanoseconds.coerceAtLeast(0L) / 1_000_000.0
                    check(nativeRunMs > 0.0) { "YOLO26 HTP native inference duration was not reported" }
                    val readStarted = SystemClock.elapsedRealtimeNanos()
                    val output = outputs[0].readFloat()
                    val readMs = elapsedMs(readStarted)
                    check(output.size == expectedOutputElements) {
                        "YOLO26 output size mismatch: ${output.size}, expected $expectedOutputElements"
                    }
                    candidateOutputShape = outputShape.joinToString(prefix = "[", postfix = "]")
                    val decodeStarted = SystemClock.elapsedRealtimeNanos()
                    val decoded = decoder.decodeProfiled(
                        YoloOutputTensor(outputShape, output),
                        transform(frame.width, frame.height, frame.rotationDegrees),
                    )
                    val decodeMs = elapsedMs(decodeStarted)

                    if (index >= WARMUP) {
                        samples += Sample(
                            baselineMs, preprocessMs, writeMs, runMs, readMs, decodeMs, nativeRunMs,
                            baselineResult.detections, decoded.detections,
                        )
                    }
                    if (index == WARMUP - 1 || index >= WARMUP &&
                        ((index - WARMUP + 1) % 10 == 0 || index == WARMUP + MEASURED - 1)
                    ) {
                        val warmup = index < WARMUP
                        val completed = if (warmup) index + 1 else index - WARMUP + 1
                        TestLabProgress.report(
                            if (warmup) "Прогрев" else "Измерение",
                            "${if (warmup) "YOLO11n + YOLO26" else "YOLO11n + YOLO26"} · $completed/${if (warmup) WARMUP else MEASURED}",
                            1, 2, completed, if (warmup) WARMUP else MEASURED,
                        )
                    }
                } finally {
                    frame.close()
                }
            }

            check(samples.size == MEASURED) { "Incomplete same-frame comparison: ${samples.size}/$MEASURED" }
            check(samples.any { it.baseline.isNotEmpty() }) { "YOLO11n baseline produced no detections" }
            check(samples.any { it.candidate.isNotEmpty() }) { "YOLO26 produced no detections" }
            val agreement = agreement(samples)
            val thermalAfter = thermalStatus(power)
            val report = buildString {
                append("benchmark=TestLab-YOLO11n-vs-YOLO26n; source=testvideo-v1.mp4; decodedFrame=$frameSize; ")
                append("sameFrames=yes; warmup=$WARMUP; measured=$MEASURED; input=960x960; ")
                append("baseline=YOLO11n-COCO-FP32-BURST-VTCM-MAX-FastRPC-one-copy; baselineInitMs=${fmt(baselineInitMs)}; ")
                append("candidate=YOLO26n-COCO-FP32-LiteRT-HTP-BURST; candidateInput=NCHW-FP32; candidateOutput=$candidateOutputShape; ")
                append("candidateModelBytes=${modelFile.length()}; candidateCompileMs=${fmt(compileMs)}; cpuFallback=disabled; ")
                append("baselineE2E[p50/p95/max]=${stats(samples.map { it.baselineMs })}; ")
                append("candidateE2E[p50/p95/max]=${stats(samples.map { it.preprocessMs + it.writeMs + it.runMs + it.readMs + it.decodeMs })}; ")
                append("candidateNativeHtp[p50/p95]=${stats(samples.map { it.nativeRunMs })}; ")
                append("candidatePreprocess[p50/p95]=${stats(samples.map { it.preprocessMs })}; ")
                append("candidateTransfer[p50/p95]=${stats(samples.map { it.writeMs })}; ")
                append("candidateReadback[p50/p95]=${stats(samples.map { it.readMs })}; ")
                append("candidateDecode[p50/p95]=${stats(samples.map { it.decodeMs })}; ")
                append("baselineDetections=${samples.sumOf { it.baseline.size }}; candidateDetections=${samples.sumOf { it.candidate.size }}; ")
                append("agreementIoU50Precision=${fmt(agreement.first * 100.0)}%; agreementIoU50Recall=${fmt(agreement.second * 100.0)}%; ")
                append("thermal=${thermalName(thermalBefore)}->${thermalName(thermalAfter)}; ")
                append("preprocess=Vulkan-NV21-to-CHW-FP32; candidateTransport=LiteRT-TensorBuffer-writeFloat; ")
                append("note=offline same-frame replay, not live USB FPS; agreement is a consistency proxy, not ground-truth mAP")
            }
            return if (thermalAfter < 3) TestOutcome(TestStatus.PASS, report)
            else TestOutcome(TestStatus.SKIP, report)
        } catch (error: Throwable) {
            return TestOutcome(
                if (shouldStop()) TestStatus.SKIP else TestStatus.FAIL,
                "${error.javaClass.simpleName}: ${error.message}\n" + error.stackTraceToString().take(8_000),
            )
        } finally {
            source?.close()
            inputs.forEach { it.close() }
            outputs.forEach { it.close() }
            model?.close()
            environment?.close()
            baseline?.close()
        }
    }

    private fun agreement(samples: List<Sample>): Pair<Double, Double> {
        var expectedCount = 0
        var actualCount = 0
        var matched = 0
        for (sample in samples) {
            expectedCount += sample.baseline.size
            actualCount += sample.candidate.size
            val used = BooleanArray(sample.candidate.size)
            for (reference in sample.baseline) {
                var best = -1
                var bestIou = MATCH_IOU
                for (index in sample.candidate.indices) {
                    val candidate = sample.candidate[index]
                    if (used[index] || candidate.classId != reference.classId) continue
                    val overlap = iou(reference, candidate)
                    if (overlap >= bestIou) {
                        best = index
                        bestIou = overlap
                    }
                }
                if (best >= 0) {
                    used[best] = true
                    matched++
                }
            }
        }
        return (if (actualCount == 0) 1.0 else matched.toDouble() / actualCount) to
            (if (expectedCount == 0) 1.0 else matched.toDouble() / expectedCount)
    }

    private fun iou(a: Detection, b: Detection): Double {
        val left = maxOf(a.box.left, b.box.left)
        val top = maxOf(a.box.top, b.box.top)
        val right = minOf(a.box.right, b.box.right)
        val bottom = minOf(a.box.bottom, b.box.bottom)
        val intersection = maxOf(0f, right - left) * maxOf(0f, bottom - top)
        val areaA = (a.box.right - a.box.left) * (a.box.bottom - a.box.top)
        val areaB = (b.box.right - b.box.left) * (b.box.bottom - b.box.top)
        val union = areaA + areaB - intersection
        return if (union <= 0f) 0.0 else (intersection / union).toDouble()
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

    private fun candidateCount(size: Int) =
        (size / 8) * (size / 8) + (size / 16) * (size / 16) + (size / 32) * (size / 32)

    private fun stats(values: List<Double>): String =
        "${fmt(percentile(values, .50))}/${fmt(percentile(values, .95))}/${fmt(values.maxOrNull() ?: 0.0)}"

    private fun percentile(values: List<Double>, fraction: Double): Double {
        if (values.isEmpty()) return 0.0
        val sorted = values.sorted()
        return sorted[((sorted.size - 1) * fraction).roundToInt().coerceIn(0, sorted.lastIndex)]
    }

    private fun thermalStatus(power: PowerManager) =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) power.currentThermalStatus else -1

    private fun thermalName(status: Int) = when (status) {
        0 -> "NONE"; 1 -> "LIGHT"; 2 -> "MODERATE"; 3 -> "SEVERE"
        4 -> "CRITICAL"; 5 -> "EMERGENCY"; 6 -> "SHUTDOWN"
        else -> "UNKNOWN($status)"
    }

    private fun elapsedMs(startedNs: Long) =
        (SystemClock.elapsedRealtimeNanos() - startedNs) / 1_000_000.0

    private fun fmt(value: Double) = "%.2f".format(Locale.US, value)
}
