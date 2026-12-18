package ru.dronegcs.testlab

import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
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
import java.util.zip.CRC32
import kotlin.math.roundToInt

/**
 * Sequential same-frame comparison:
 * production YOLO11n FastRPC one-copy, then YOLO26n FP32 FastRPC one-copy.
 * Only one persistent HTP session is active at a time.
 */
internal object Yolo26ComparisonBenchmark {
    private const val INPUT_SIZE = 960
    private const val CLASS_COUNT = 80
    private const val WARMUP = 30
    private const val MEASURED = 960
    private const val PAD = 114f / 255f
    private const val MATCH_IOU = 0.50

    private data class CandidateTiming(
        val e2eMs: Double,
        val preprocessMs: Double,
        val transferMs: Double,
        val htpMs: Double,
        val readbackMs: Double,
        val decodeMs: Double,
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
            return TestOutcome(
                TestStatus.SKIP,
                "Vulkan unavailable; both profiles require the shared Vulkan NV21 preprocessor",
            )
        }

        val modelFile = File(context.cacheDir, "testlab-yolo26n-fast-rpc-960.tflite")
        if (!modelFile.isFile || modelFile.length() == 0L) {
            context.assets.open("yolo26n-960.tflite").use { input ->
                modelFile.outputStream().use { output -> input.copyTo(output) }
            }
        }

        val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val thermalBefore = thermalStatus(power)
        var source: VirtualVideoSource? = null
        var baselineDetector: Yolo11nReducedCopyDetector? = null
        try {
            TestLabProgress.report(
                "Подготовка сравнения",
                "Последовательные HTP-сессии · YOLO11n и YOLO26n · 960×960",
                0,
                2,
            )

            // Pass 1: unchanged production YOLO11n profile.
            val baseline = Yolo11nReducedCopyDetector(
                context = context,
                inputSize = INPUT_SIZE,
                htpVtcmSizeMb = -1,
                modelAsset = "yolo11n-960.tflite",
            )
            baselineDetector = baseline
            val baselineInitStarted = SystemClock.elapsedRealtimeNanos()
            baseline.initialize()
            val baselineInitMs = elapsedMs(baselineInitStarted)

            val baselineSource = VirtualVideoSource(context)
            source = baselineSource
            val baselineDetections = ArrayList<List<Detection>>(MEASURED)
            val frameChecksums = ArrayList<Long>(MEASURED)
            val baselineE2e = ArrayList<Double>(MEASURED)
            var frameSize = "unknown"

            TestLabProgress.report(
                "YOLO11n · контрольный проход",
                "FastRPC one-copy · прогрев $WARMUP · измерение $MEASURED",
                1,
                2,
                0,
                WARMUP + MEASURED,
            )
            for (index in 0 until WARMUP + MEASURED) {
                if (shouldStop()) return TestOutcome(TestStatus.SKIP, "Cancelled during YOLO11n pass at frame $index")
                val thermalNow = thermalStatus(power)
                if (thermalNow >= 3) {
                    return TestOutcome(TestStatus.SKIP, "Thermal stop during YOLO11n pass at frame $index: ${thermalName(thermalNow)}")
                }
                val frame = baselineSource.nextFrame()
                try {
                    check(frame.pixelFormat == ru.dronegcs.ai.core.PixelFormat.NV21 && frame.planes.size == 1) {
                        "Test video must decode to one-plane NV21"
                    }
                    val plane = frame.planes.single()
                    check(plane.buffer.isDirect) { "Test video NV21 buffer must be direct" }
                    if (frameSize == "unknown") frameSize = "${frame.width}x${frame.height}"

                    val checksum = frameChecksum(frame)
                    val started = SystemClock.elapsedRealtimeNanos()
                    val result = baseline.detect(frame)
                    val e2eMs = elapsedMs(started)

                    if (index == 0) {
                        val diagnostics = result.diagnostics.orEmpty()
                        check(
                            diagnostics.contains("nonCpuFullyAccelerated=yes") &&
                                diagnostics.contains("sharedInputAddressMatch=yes") &&
                                diagnostics.contains("sharedInputFdValid=yes") &&
                                diagnostics.contains("inputType=FastRPC") &&
                                diagnostics.contains("copiesToHtpInput=1") &&
                                diagnostics.contains("cpuFallback=false")
                        ) { "YOLO11n production FastRPC one-copy contract not proven: $diagnostics" }
                        val session = diagnostics.lineSequence()
                            .firstOrNull { it.startsWith("HTP session: ") }.orEmpty()
                        check(session.contains("htpPerformanceMode=BURST")) { "YOLO11n expected BURST: $session" }
                        check(session.contains("vtcmSizeMb=MAX")) { "YOLO11n expected VTCM MAX: $session" }
                    }

                    if (index >= WARMUP) {
                        frameChecksums += checksum
                        baselineDetections += result.detections
                        baselineE2e += e2eMs
                    }
                    reportProgress("YOLO11n", index, 1)
                } finally {
                    frame.close()
                }
            }

            baselineSource.close()
            source = null
            baseline.close()
            baselineDetector = null
            val thermalAfterBaseline = thermalStatus(power)
            if (thermalAfterBaseline >= 3) {
                return TestOutcome(
                    TestStatus.SKIP,
                    "Thermal stop after YOLO11n pass: ${thermalName(thermalAfterBaseline)}; YOLO26n pass not started",
                )
            }

            // Destroy the YOLO11n session before allocating YOLO26n: the native backend owns one HTP session.
            TestLabProgress.report(
                "Подготовка YOLO26n",
                "FP32 960 · HTP BURST · VTCM MAX · strict FastRPC allocation · CPU fallback forbidden",
                2,
                2,
            )
            val candidateInitStarted = SystemClock.elapsedRealtimeNanos()
            val candidateInit = VulkanYuvPreprocessor.initializeFastRpcReducedCopyHtpSession(
                modelPath = modelFile.absolutePath,
                nativeLibraryDir = context.applicationInfo.nativeLibraryDir,
                inputSize = INPUT_SIZE,
                vtcmSizeMb = -1,
            )
            val candidateInitMs = elapsedMs(candidateInitStarted)
            check(
                candidateInit.startsWith("PASS | ") &&
                    candidateInit.contains("nonCpuFullyAccelerated=yes") &&
                    candidateInit.contains("sharedInputAddressMatch=yes") &&
                    candidateInit.contains("sharedInputFdValid=yes") &&
                    candidateInit.contains("requireFastRpc=yes") &&
                    candidateInit.contains("inputType=FastRPC") &&
                    candidateInit.contains("htpPerformanceMode=BURST") &&
                    candidateInit.contains("vtcmSizeMb=MAX") &&
                    candidateInit.contains("outputElements=${(CLASS_COUNT + 4) * candidateCount(INPUT_SIZE)}")
            ) { "YOLO26n strict FastRPC HTP session was not proven: $candidateInit" }

            val candidateSource = VirtualVideoSource(context)
            source = candidateSource
            val candidateDetections = ArrayList<List<Detection>>(MEASURED)
            val candidateE2e = ArrayList<Double>(MEASURED)
            val preprocessTimes = ArrayList<Double>(MEASURED)
            val transferTimes = ArrayList<Double>(MEASURED)
            val htpTimes = ArrayList<Double>(MEASURED)
            val readbackTimes = ArrayList<Double>(MEASURED)
            val decodeTimes = ArrayList<Double>(MEASURED)
            val output = FloatArray((CLASS_COUNT + 4) * candidateCount(INPUT_SIZE))
            val outputShape = intArrayOf(1, CLASS_COUNT + 4, candidateCount(INPUT_SIZE))
            val outputShapeLabel = outputShape.joinToString(prefix = "[", postfix = "]")

            TestLabProgress.report(
                "YOLO26n · FastRPC one-copy",
                "Тот же testvideo-v1.mp4 · CRC32-проверка каждого измеряемого кадра",
                2,
                2,
                0,
                WARMUP + MEASURED,
            )
            for (index in 0 until WARMUP + MEASURED) {
                if (shouldStop()) return TestOutcome(TestStatus.SKIP, "Cancelled during YOLO26n pass at frame $index")
                val thermalNow = thermalStatus(power)
                if (thermalNow >= 3) {
                    return TestOutcome(TestStatus.SKIP, "Thermal stop during YOLO26n pass at frame $index: ${thermalName(thermalNow)}")
                }
                val frame = candidateSource.nextFrame()
                try {
                    check(frame.pixelFormat == ru.dronegcs.ai.core.PixelFormat.NV21 && frame.planes.size == 1) {
                        "Test video must decode to one-plane NV21"
                    }
                    val plane = frame.planes.single()
                    val input = plane.buffer
                    check(input.isDirect) { "Test video NV21 buffer must be direct" }
                    if (index == 0) check("${frame.width}x${frame.height}" == frameSize) {
                        "Decoded frame dimensions differ between passes: $frameSize vs ${frame.width}x${frame.height}"
                    }

                    if (index >= WARMUP) {
                        val checksum = frameChecksum(frame)
                        check(checksum == frameChecksums[index - WARMUP]) {
                            "Same-frame replay mismatch at measured frame ${index - WARMUP}: CRC32 $checksum vs ${frameChecksums[index - WARMUP]}"
                        }
                    }

                    val nativeStarted = SystemClock.elapsedRealtimeNanos()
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
                    val nativeWallMs = elapsedMs(nativeStarted)
                    check(
                        nativeReport.startsWith("PASS | ") &&
                            nativeReport.contains("inputType=FastRPC") &&
                            nativeReport.contains("persistentSession=yes") &&
                            nativeReport.contains("nonCpuFullyAccelerated=yes") &&
                            nativeReport.contains("copiesToHtpInput=1")
                    ) { "YOLO26n FastRPC one-copy inference failed: $nativeReport" }

                    val decodeStarted = SystemClock.elapsedRealtimeNanos()
                    val decoded = decoder.decodeProfiled(
                        YoloOutputTensor(outputShape, output),
                        transform(frame.width, frame.height, frame.rotationDegrees),
                    )
                    val decodeMs = elapsedMs(decodeStarted)
                    val timing = CandidateTiming(
                        e2eMs = nativeWallMs + decodeMs,
                        preprocessMs = stageMs(nativeReport, "prep"),
                        transferMs = stageMs(nativeReport, "write"),
                        htpMs = stageMs(nativeReport, "run"),
                        readbackMs = stageMs(nativeReport, "read"),
                        decodeMs = decodeMs,
                    )

                    if (index >= WARMUP) {
                        candidateDetections += decoded.detections
                        candidateE2e += timing.e2eMs
                        preprocessTimes += timing.preprocessMs
                        transferTimes += timing.transferMs
                        htpTimes += timing.htpMs
                        readbackTimes += timing.readbackMs
                        decodeTimes += timing.decodeMs
                    }
                    reportProgress("YOLO26n FastRPC", index, 2)
                } finally {
                    frame.close()
                }
            }

            check(baselineDetections.size == MEASURED && candidateDetections.size == MEASURED) {
                "Incomplete sequential same-frame comparison: baseline=${baselineDetections.size}/$MEASURED; candidate=${candidateDetections.size}/$MEASURED"
            }
            check(frameChecksums.size == MEASURED) { "Missing baseline frame checksums" }
            check(baselineDetections.any { it.isNotEmpty() }) { "YOLO11n baseline produced no detections" }
            check(candidateDetections.any { it.isNotEmpty() }) { "YOLO26n produced no detections" }

            val agreement = agreement(baselineDetections, candidateDetections)
            val thermalAfterCandidate = thermalStatus(power)
            val report = buildString {
                append("benchmark=TestLab-YOLO11n-vs-YOLO26n; source=testvideo-v1.mp4; decodedFrame=$frameSize; ")
                append("sameFrames=yes; frameChecksum=CRC32-matched-all-measured-frames; warmup=$WARMUP-per-model; measured=$MEASURED-per-model; input=960x960; ")
                append("execution=sequential-single-HTP-session; ")
                append("baseline=YOLO11n-COCO-FP32-BURST-VTCM-MAX-FastRPC-one-copy; baselineInitMs=${fmt(baselineInitMs)}; ")
                append("candidate=YOLO26n-COCO-FP32-BURST-VTCM-MAX-FastRPC-one-copy; candidateInput=NCHW-FP32; candidateOutput=$outputShapeLabel; ")
                append("candidateModelBytes=${modelFile.length()}; candidateInitMs=${fmt(candidateInitMs)}; cpuFallback=forbidden; ")
                append("baselineE2E[p50/p95/max]=${stats(baselineE2e)}; ")
                append("candidateE2E[p50/p95/max]=${stats(candidateE2e)}; ")
                append("candidateHTP[p50/p95/max]=${stats(htpTimes)}; ")
                append("candidatePreprocess[p50/p95/max]=${stats(preprocessTimes)}; ")
                append("candidateFastRpcTransfer[p50/p95/max]=${stats(transferTimes)}; ")
                append("candidateReadback[p50/p95/max]=${stats(readbackTimes)}; ")
                append("candidateDecode[p50/p95/max]=${stats(decodeTimes)}; ")
                append("baselineDetections=${baselineDetections.sumOf { it.size }}; candidateDetections=${candidateDetections.sumOf { it.size }}; ")
                append("agreementIoU50Precision=${fmt(agreement.first * 100.0)}%; agreementIoU50Recall=${fmt(agreement.second * 100.0)}%; ")
                append("thermal=${thermalName(thermalBefore)}->baseline:${thermalName(thermalAfterBaseline)}->candidate:${thermalName(thermalAfterCandidate)}; ")
                append("preprocess=Vulkan-NV21-to-CHW-FP32; candidateTransport=FastRPC-one-copy; ")
                append("note=offline same-frame replay, not live USB FPS; agreement is a consistency proxy, not ground-truth mAP")
            }
            return if (thermalAfterCandidate < 3) TestOutcome(TestStatus.PASS, report)
            else TestOutcome(TestStatus.SKIP, report)
        } catch (error: Throwable) {
            return TestOutcome(
                if (shouldStop()) TestStatus.SKIP else TestStatus.FAIL,
                "${error.javaClass.simpleName}: ${error.message}\n" + error.stackTraceToString().take(8_000),
            )
        } finally {
            source?.close()
            baselineDetector?.close()
            VulkanYuvPreprocessor.shutdown()
        }
    }

    private fun reportProgress(model: String, index: Int, stage: Int) {
        val warmup = index < WARMUP
        val completed = if (warmup) index + 1 else index - WARMUP + 1
        val total = if (warmup) WARMUP else MEASURED
        if (index == WARMUP - 1 || (!warmup && (completed % 10 == 0 || completed == MEASURED))) {
            TestLabProgress.report(
                if (warmup) "Прогрев" else "Измерение",
                "$model · $completed/$total",
                stage,
                2,
                completed,
                total,
            )
        }
    }

    private fun frameChecksum(frame: ru.dronegcs.ai.core.VideoFrame): Long {
        val buffer = frame.planes.single().buffer.duplicate()
        buffer.position(0)
        return CRC32().apply { update(buffer) }.value
    }

    private fun stageMs(report: String, key: String): Double {
        val value = Regex("""\\b${Regex.escape(key)}=([0-9]+(?:\\.[0-9]+)?)""")
            .find(report)?.groupValues?.get(1)
            ?: error("Missing '$key' stage timing in native report: $report")
        return value.toDouble()
    }

    private fun agreement(
        baseline: List<List<Detection>>,
        candidate: List<List<Detection>>,
    ): Pair<Double, Double> {
        var expectedCount = 0
        var actualCount = 0
        var matched = 0
        for (frameIndex in baseline.indices) {
            val references = baseline[frameIndex]
            val candidates = candidate[frameIndex]
            expectedCount += references.size
            actualCount += candidates.size
            val used = BooleanArray(candidates.size)
            for (reference in references) {
                var best = -1
                var bestIou = MATCH_IOU
                for (index in candidates.indices) {
                    val detection = candidates[index]
                    if (used[index] || detection.classId != reference.classId) continue
                    val overlap = iou(reference, detection)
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
