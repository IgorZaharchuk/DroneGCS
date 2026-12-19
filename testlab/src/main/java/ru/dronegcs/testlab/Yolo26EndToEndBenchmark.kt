package ru.dronegcs.testlab

import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import ru.dronegcs.ai.backend.litert.Yolo11CocoLabels
import ru.dronegcs.ai.core.Detection
import ru.dronegcs.ai.core.NormalizedBox
import ru.dronegcs.ai.preprocess.LetterboxTransform
import ru.dronegcs.ai.preprocess.VulkanYuvPreprocessor
import ru.dronegcs.ai.yolo.YoloBoxFormat
import ru.dronegcs.ai.yolo.YoloDecoder
import ru.dronegcs.ai.yolo.YoloDecoderConfig
import ru.dronegcs.ai.yolo.YoloCoordinateUnits
import ru.dronegcs.ai.yolo.YoloOutputLayout
import ru.dronegcs.ai.yolo.YoloOutputTensor
import ru.dronegcs.ai.yolo.YoloScoreActivation
import ru.dronegcs.ai.yolo.YoloScoreFormat
import java.io.File
import java.util.Locale
import java.util.zip.CRC32
import kotlin.math.roundToInt

/** Same-frame FP32 comparison of YOLO26 one-to-many+NMS and native end2end output. */
internal object Yolo26EndToEndBenchmark {
    private const val INPUT_SIZE = 960
    private const val CLASS_COUNT = 80
    private const val END2END_MAX_DETECTIONS = 1000
    private const val WARMUP = 30
    private const val MEASURED = 300
    private const val EVALUATION_START_US = 20_000_000L
    private const val CONFIDENCE = 0.25f
    private const val MATCH_IOU = 0.50

    private val rawDecoder = YoloDecoder(
        YoloDecoderConfig(
            classCount = CLASS_COUNT,
            classNames = Yolo11CocoLabels.names,
            outputLayout = YoloOutputLayout.CHANNELS_FIRST,
            boxFormat = YoloBoxFormat.CENTER_XY_WIDTH_HEIGHT,
            scoreFormat = YoloScoreFormat.CLASS_SCORES_ONLY,
            scoreActivation = YoloScoreActivation.NONE,
            coordinateUnits = YoloCoordinateUnits.NORMALIZED,
            confidenceThreshold = CONFIDENCE,
            iouThreshold = 0.45f,
            maxDetections = 100,
            classAwareNms = true,
        )
    )

    fun run(context: Context, shouldStop: () -> Boolean): TestOutcome {
        if (!VulkanYuvPreprocessor.deviceInfo().startsWith("READY | ")) {
            return TestOutcome(TestStatus.SKIP, "Vulkan unavailable; YOLO26 end2end test requires the shared Vulkan preprocessor")
        }
        val rawFile = copyAsset(context, "yolo26n-960.tflite", "testlab-yolo26-raw-e2e.tflite")
        val end2endFile = copyAsset(context, "yolo26n-960-end2end.tflite", "testlab-yolo26-end2end.tflite")
        val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val thermalBefore = thermalStatus(power)
        try {
            checksumsSink.clear()
            val rawDetections = ArrayList<List<Detection>>(MEASURED)
            val end2endDetections = ArrayList<List<Detection>>(MEASURED)
            val rawE2e = ArrayList<Double>(MEASURED)
            val end2endE2e = ArrayList<Double>(MEASURED)
            val rawHtp = ArrayList<Double>(MEASURED)
            val end2endHtp = ArrayList<Double>(MEASURED)
            val rawDecode = ArrayList<Double>(MEASURED)
            val end2endDecode = ArrayList<Double>(MEASURED)
            var frameSize = "unknown"
            var outputCoordinateUnits = "undetermined"

            runProfile(
                context, rawFile, "YOLO26n one-to-many",
                (CLASS_COUNT + 4) * candidateCount(INPUT_SIZE), shouldStop, power,
            ) { frame, output, nativeReport, wallMs, index ->
                if (frameSize == "unknown") frameSize = "${frame.width}x${frame.height}"
                val started = SystemClock.elapsedRealtimeNanos()
                val detections = rawDecoder.decode(
                    YoloOutputTensor(intArrayOf(1, CLASS_COUNT + 4, candidateCount(INPUT_SIZE)), output),
                    transform(frame.width, frame.height, frame.rotationDegrees),
                )
                val decodeMs = elapsedMs(started)
                if (index >= WARMUP) {
                    rawDetections += detections
                    rawE2e += wallMs + decodeMs
                    rawHtp += stageMs(nativeReport, "run")
                    rawDecode += decodeMs
                }
            }

            check(checksumsSink.size == MEASURED) { "Missing raw-profile frame checksums: " + checksumsSink.size + "/$MEASURED" }
            val thermalAfterRaw = thermalStatus(power)
            if (thermalAfterRaw >= 3) {
                return TestOutcome(TestStatus.SKIP, "Thermal stop after one-to-many pass: ${thermalName(thermalAfterRaw)}")
            }

            runProfile(
                context, end2endFile, "YOLO26n end2end", END2END_MAX_DETECTIONS * 6,
                shouldStop, power,
            ) { frame, output, nativeReport, wallMs, index ->
                val started = SystemClock.elapsedRealtimeNanos()
                val decoded = decodeEnd2End(output, transform(frame.width, frame.height, frame.rotationDegrees))
                val decodeMs = elapsedMs(started)
                if (outputCoordinateUnits == "undetermined") outputCoordinateUnits = decoded.second
                if (index >= WARMUP) {
                    val checksum = frameChecksum(frame)
                    check(checksum == checksumsSink[index - WARMUP]) {
                        "YOLO26 end2end frame mismatch at ${index - WARMUP}: CRC32 $checksum vs ${checksumsSink[index - WARMUP]}"
                    }
                    end2endDetections += decoded.first
                    end2endE2e += wallMs + decodeMs
                    end2endHtp += stageMs(nativeReport, "run")
                    end2endDecode += decodeMs
                }
            }

            check(rawDetections.size == MEASURED && end2endDetections.size == MEASURED) {
                "Incomplete same-frame comparison: raw=${rawDetections.size}/$MEASURED end2end=${end2endDetections.size}/$MEASURED"
            }
            val agreement = agreement(rawDetections, end2endDetections)
            val thermalAfter = thermalStatus(power)
            val report = buildString {
                append("benchmark=YOLO26n-one-to-many-vs-end2end; source=testvideo-v1.mp4; decodedFrame=$frameSize; ")
                append("sameFrames=yes; frameChecksum=CRC32-matched; warmup=$WARMUP-per-profile; measured=$MEASURED-per-profile; input=960x960; ")
                append("execution=sequential-single-HTP-session; backend=HTP-BURST-VTCM-MAX-FastRPC-one-copy; cpuFallback=forbidden; ")
                append("rawOutput=[1,84,18900]; end2endOutput=[1,$END2END_MAX_DETECTIONS,6]; end2endCoordinates=$outputCoordinateUnits; ")
                append("rawE2E[p50/p95/max]=${stats(rawE2e)}; end2endE2E[p50/p95/max]=${stats(end2endE2e)}; ")
                append("rawHTP[p50/p95/max]=${stats(rawHtp)}; end2endHTP[p50/p95/max]=${stats(end2endHtp)}; ")
                append("rawDecode[p50/p95/max]=${stats(rawDecode)}; end2endDecode[p50/p95/max]=${stats(end2endDecode)}; ")
                append("rawDetections=${rawDetections.sumOf { it.size }}; end2endDetections=${end2endDetections.sumOf { it.size }}; ")
                append("agreementIoU50Precision=${fmt(agreement.first * 100.0)}%; agreementIoU50Recall=${fmt(agreement.second * 100.0)}%; ")
                append("thermal=${thermalName(thermalBefore)}->oneToMany:${thermalName(thermalAfterRaw)}->end2end:${thermalName(thermalAfter)}; ")
                append("note=offline same-frame replay; agreement is a consistency proxy, not ground-truth mAP")
            }
            return if (thermalAfter < 3) TestOutcome(TestStatus.PASS, report) else TestOutcome(TestStatus.SKIP, report)
        } catch (error: Throwable) {
            return TestOutcome(
                if (shouldStop() || error.message.orEmpty().contains("Thermal stop")) TestStatus.SKIP else TestStatus.FAIL,
                "${error.javaClass.simpleName}: ${error.message}\n" + error.stackTraceToString().take(8_000),
            )
        } finally {
            VulkanYuvPreprocessor.shutdown()
        }
    }

    private fun runProfile(
        context: Context,
        modelFile: File,
        label: String,
        outputElements: Int,
        shouldStop: () -> Boolean,
        power: PowerManager,
        consume: (ru.dronegcs.ai.core.VideoFrame, FloatArray, String, Double, Int) -> Unit,
    ) {
        val initStarted = SystemClock.elapsedRealtimeNanos()
        val init = VulkanYuvPreprocessor.initializeFastRpcReducedCopyHtpSession(
            modelPath = modelFile.absolutePath,
            nativeLibraryDir = context.applicationInfo.nativeLibraryDir,
            inputSize = INPUT_SIZE,
            vtcmSizeMb = -1,
        )
        val initMs = elapsedMs(initStarted)
        check(
            init.startsWith("PASS | ") &&
                init.contains("nonCpuFullyAccelerated=yes") &&
                init.contains("sharedInputAddressMatch=yes") &&
                init.contains("sharedInputFdValid=yes") &&
                init.contains("requireFastRpc=yes") &&
                init.contains("inputType=FastRPC") &&
                init.contains("htpPerformanceMode=BURST") &&
                init.contains("vtcmSizeMb=MAX") &&
                init.contains("outputElements=$outputElements")
        ) { "$label HTP/FastRPC contract failed (init ${fmt(initMs)}ms): $init" }

        val source = VirtualVideoSource(context, EVALUATION_START_US)
        try {
            val output = FloatArray(outputElements)
            val total = WARMUP + MEASURED
            TestLabProgress.report(label, "FP32 · BURST · VTCM MAX · FastRPC one-copy", 1, 2, 0, total)
            for (index in 0 until total) {
                if (shouldStop()) error("Cancelled during $label at frame $index")
                val thermal = thermalStatus(power)
                if (thermal >= 3) error("Thermal stop during $label at frame $index: ${thermalName(thermal)}")
                val frame = source.nextFrame()
                try {
                    check(frame.pixelFormat == ru.dronegcs.ai.core.PixelFormat.NV21 && frame.planes.size == 1)
                    val plane = frame.planes.single()
                    val buffer = plane.buffer
                    check(buffer.isDirect)
                    val checksum = frameChecksum(frame)
                    if (index >= WARMUP) {
                        if (label == "YOLO26n one-to-many") checksumsSink.add(checksum)
                        else check(checksum == checksumsSink[index - WARMUP]) {
                            "Same-frame replay mismatch at ${index - WARMUP}"
                        }
                    }
                    val started = SystemClock.elapsedRealtimeNanos()
                    val nativeReport = VulkanYuvPreprocessor.runReducedCopyNv21Htp(
                        input = buffer,
                        inputOffset = buffer.position(),
                        inputLimit = buffer.limit(),
                        rowStride = plane.rowStride,
                        width = frame.width,
                        height = frame.height,
                        rotationDegrees = frame.rotationDegrees,
                        outputSize = INPUT_SIZE,
                        output = output,
                    )
                    val wallMs = elapsedMs(started)
                    check(
                        nativeReport.startsWith("PASS | ") &&
                            nativeReport.contains("inputType=FastRPC") &&
                            nativeReport.contains("persistentSession=yes") &&
                            nativeReport.contains("nonCpuFullyAccelerated=yes") &&
                            nativeReport.contains("copiesToHtpInput=1")
                    ) { "$label FastRPC inference failed: $nativeReport" }
                    consume(frame, output, nativeReport, wallMs, index)
                    if (index == WARMUP - 1 || (index >= WARMUP && ((index - WARMUP + 1) % 10 == 0 || index == total - 1))) {
                        val completed = if (index < WARMUP) index + 1 else index - WARMUP + 1
                        val count = if (index < WARMUP) WARMUP else MEASURED
                        TestLabProgress.report(label, "Frame $completed/$count", if (label == "YOLO26n one-to-many") 1 else 2, 2, completed, count)
                    }
                } finally {
                    frame.close()
                }
            }
        } finally {
            source.close()
            VulkanYuvPreprocessor.shutdown()
        }
    }

    private val checksumsSink = ArrayList<Long>(MEASURED)

    private fun decodeEnd2End(values: FloatArray, transform: LetterboxTransform): Pair<List<Detection>, String> {
        require(values.size == END2END_MAX_DETECTIONS * 6) { "Expected ${END2END_MAX_DETECTIONS}x6 end2end output, got ${values.size}" }
        val maxCoordinate = values.asSequence().filterIndexed { index, _ -> index % 6 < 4 }.maxOfOrNull { it } ?: 0f
        val coordinateScale = if (maxCoordinate <= 1.5f) INPUT_SIZE.toFloat() else 1f
        val units = if (coordinateScale == 1f) "model-pixels" else "normalized-0..1"
        val contentLeft = transform.padLeft.toFloat()
        val contentTop = transform.padTop.toFloat()
        val contentRight = (transform.padLeft + transform.resizedWidth).toFloat()
        val contentBottom = (transform.padTop + transform.resizedHeight).toFloat()
        val detections = ArrayList<Detection>(END2END_MAX_DETECTIONS)
        for (index in 0 until END2END_MAX_DETECTIONS) {
            val offset = index * 6
            val confidence = values[offset + 4]
            val classValue = values[offset + 5]
            if (!confidence.isFinite() || confidence < CONFIDENCE || !classValue.isFinite()) continue
            val classId = classValue.roundToInt()
            if (classId !in 0 until CLASS_COUNT || kotlin.math.abs(classValue - classId) > 0.01f) continue
            val left = values[offset] * coordinateScale
            val top = values[offset + 1] * coordinateScale
            val right = values[offset + 2] * coordinateScale
            val bottom = values[offset + 3] * coordinateScale
            if (!left.isFinite() || !top.isFinite() || !right.isFinite() || !bottom.isFinite()) continue
            val clippedLeft = maxOf(left, contentLeft)
            val clippedTop = maxOf(top, contentTop)
            val clippedRight = minOf(right, contentRight)
            val clippedBottom = minOf(bottom, contentBottom)
            if (clippedRight <= clippedLeft || clippedBottom <= clippedTop) continue
            val a = transform.toSourceNormalized(clippedLeft, clippedTop)
            val b = transform.toSourceNormalized(clippedRight, clippedBottom)
            if (b.first <= a.first || b.second <= a.second) continue
            detections += Detection(
                classId, Yolo11CocoLabels.names.getOrElse(classId) { classId.toString() },
                confidence.coerceIn(0f, 1f),
                NormalizedBox(a.first, a.second, b.first, b.second),
            )
        }
        return detections to units
    }

    private fun copyAsset(context: Context, asset: String, name: String): File {
        val file = File(context.cacheDir, name)
        if (!file.isFile || file.length() == 0L) {
            context.assets.open(asset).use { input -> file.outputStream().use { input.copyTo(it) } }
        }
        return file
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

    private fun agreement(a: List<List<Detection>>, b: List<List<Detection>>): Pair<Double, Double> {
        var countA = 0
        var countB = 0
        var matched = 0
        for (frame in a.indices) {
            countA += a[frame].size
            countB += b[frame].size
            val used = BooleanArray(b[frame].size)
            for (reference in a[frame]) {
                var best = -1
                var bestIou = MATCH_IOU
                for (index in b[frame].indices) {
                    val candidate = b[frame][index]
                    if (used[index] || candidate.classId != reference.classId) continue
                    val overlap = iou(reference, candidate)
                    if (overlap >= bestIou) { best = index; bestIou = overlap }
                }
                if (best >= 0) { used[best] = true; matched++ }
            }
        }
        return (if (countB == 0) 1.0 else matched.toDouble() / countB) to
            (if (countA == 0) 1.0 else matched.toDouble() / countA)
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

    private fun stageMs(report: String, key: String): Double {
        val value = Regex("""\b${Regex.escape(key)}=([0-9]+(?:\.[0-9]+)?)""").find(report)?.groupValues?.get(1)
            ?: error("Missing '$key' stage timing: $report")
        return value.toDouble()
    }

    private fun stats(values: List<Double>) = "${fmt(percentile(values, .50))}/${fmt(percentile(values, .95))}/${fmt(values.maxOrNull() ?: 0.0)}"
    private fun percentile(values: List<Double>, fraction: Double): Double {
        if (values.isEmpty()) return 0.0
        val sorted = values.sorted()
        return sorted[((sorted.size - 1) * fraction).roundToInt().coerceIn(0, sorted.lastIndex)]
    }
    private fun thermalStatus(power: PowerManager) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) power.currentThermalStatus else -1
    private fun thermalName(status: Int) = when (status) {
        0 -> "NONE"; 1 -> "LIGHT"; 2 -> "MODERATE"; 3 -> "SEVERE"
        4 -> "CRITICAL"; 5 -> "EMERGENCY"; 6 -> "SHUTDOWN"; else -> "UNKNOWN($status)"
    }
    private fun elapsedMs(started: Long) = (SystemClock.elapsedRealtimeNanos() - started) / 1_000_000.0
    private fun fmt(value: Double) = "%.2f".format(Locale.US, value)
    private fun candidateCount(size: Int) = (size / 8) * (size / 8) + (size / 16) * (size / 16) + (size / 32) * (size / 32)
}
