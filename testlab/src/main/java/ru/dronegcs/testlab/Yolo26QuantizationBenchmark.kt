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

/** Sequential YOLO26n FP32/W16A32/W8A32/W8A16/INT8 comparison on one held-out video interval. */
internal object Yolo26QuantizationBenchmark {
    private const val INPUT_SIZE = 960
    private const val CLASS_COUNT = 80
    private const val WARMUP = 30
    private const val MEASURED = 300
    private const val EVALUATION_START_US = 20_000_000L
    private const val MATCH_IOU = 0.50
    private val DIAGNOSTIC_THRESHOLDS = listOf(0.05f, 0.10f, 0.25f, 0.40f)
    private data class Match(val ref: Detection, val test: Detection, val iou: Double)
    private data class ProxyTrack(
        val classId: Int,
        var last: Detection,
        var missing: Int = 0,
        var gap: Int = 0,
        var longestGap: Int = 0,
    )

    private data class Profile(val id: String, val asset: String)
    private data class Timing(
        val e2e: Double,
        val preprocess: Double,
        val transfer: Double,
        val htp: Double,
        val readback: Double,
        val decode: Double,
    )

    private val profiles = listOf(
        Profile("FP32", "yolo26n-960.tflite"),
        Profile("W16A32", "yolo26n-960-w16a32.tflite"),
        Profile("W8A32", "yolo26n-960-w8a32.tflite"),
        Profile("W8A16", "yolo26n-960-w8a16.tflite"),
        Profile("W8A8", "yolo26n-960-int8.tflite"),
    )

    private fun makeDecoder(threshold: Float, maxDetections: Int = 100) = YoloDecoder(
        YoloDecoderConfig(
            classCount = CLASS_COUNT,
            classNames = Yolo11CocoLabels.names,
            outputLayout = YoloOutputLayout.CHANNELS_FIRST,
            boxFormat = YoloBoxFormat.CENTER_XY_WIDTH_HEIGHT,
            scoreFormat = YoloScoreFormat.CLASS_SCORES_ONLY,
            scoreActivation = YoloScoreActivation.NONE,
            coordinateUnits = YoloCoordinateUnits.NORMALIZED,
            confidenceThreshold = threshold,
            iouThreshold = 0.45f,
            maxDetections = maxDetections,
            classAwareNms = true,
        )
    )
    private val decoder = makeDecoder(0.25f)

    fun run(context: Context, shouldStop: () -> Boolean): TestOutcome {
        if (!VulkanYuvPreprocessor.deviceInfo().startsWith("READY | ")) {
            return TestOutcome(TestStatus.SKIP, "Vulkan unavailable; quantization profiles require Vulkan preprocessing")
        }
        val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val thermalBefore = thermalStatus(power)
        val frameChecksums = ArrayList<Long>(MEASURED)
        var referenceDetections: List<List<Detection>>? = null
        var referenceSweep: Map<Float, List<List<Detection>>>? = null
        val reports = ArrayList<String>(profiles.size)
        var successfulQuantizedProfiles = 0

        try {
            profiles.forEachIndexed { profileIndex, profile ->
                if (shouldStop()) return TestOutcome(TestStatus.SKIP, "Cancelled before ${profile.id}")
                val thermalNow = thermalStatus(power)
                if (thermalNow >= 3) {
                    return TestOutcome(TestStatus.SKIP, "Thermal stop before ${profile.id}: ${thermalName(thermalNow)}")
                }

                val modelFile = File(context.cacheDir, profile.asset)
                if (!modelFile.isFile || modelFile.length() == 0L) {
                    context.assets.open(profile.asset).use { input ->
                        modelFile.outputStream().use { output -> input.copyTo(output) }
                    }
                }

                TestLabProgress.report(
                    "YOLO26n ${profile.id}",
                    "HTP BURST · VTCM MAX · FastRPC one-copy · CPU fallback forbidden",
                    profileIndex,
                    profiles.size,
                    0,
                    WARMUP + MEASURED,
                )
                val initStarted = SystemClock.elapsedRealtimeNanos()
                val init = VulkanYuvPreprocessor.initializeFastRpcReducedCopyHtpSession(
                    modelPath = modelFile.absolutePath,
                    nativeLibraryDir = context.applicationInfo.nativeLibraryDir,
                    inputSize = INPUT_SIZE,
                    vtcmSizeMb = -1,
                )
                val initMs = elapsedMs(initStarted)
                val initValid = init.startsWith("PASS | ") &&
                    init.contains("nonCpuFullyAccelerated=yes") &&
                    init.contains("sharedInputAddressMatch=yes") &&
                    init.contains("sharedInputFdValid=yes") &&
                    init.contains("requireFastRpc=yes") &&
                    init.contains("inputType=FastRPC") &&
                    init.contains("htpPerformanceMode=BURST") &&
                    init.contains("vtcmSizeMb=MAX") &&
                    init.contains("outputElements=${(CLASS_COUNT + 4) * candidateCount(INPUT_SIZE)}")
                if (!initValid) {
                    VulkanYuvPreprocessor.shutdown()
                    if (profileIndex == 0) return TestOutcome(TestStatus.FAIL, "YOLO26n FP32 baseline HTP init failed: $init")
                    reports += "${profile.id}{status=HTP_UNSUPPORTED,detail=${init.take(500)}}"
                    return@forEachIndexed
                }

                try {
                    val source = VirtualVideoSource(context, EVALUATION_START_US)
                    try {
                        val detections = ArrayList<List<Detection>>(MEASURED)
                        val collectSweep = profile.id == "FP32" || profile.id == "W8A8"
                        val sweepDecoders = if (collectSweep) {
                            DIAGNOSTIC_THRESHOLDS.associateWith { makeDecoder(it, 300) }
                        } else emptyMap()
                        val sweep = if (collectSweep) DIAGNOSTIC_THRESHOLDS.associateWith {
                            ArrayList<List<Detection>>(MEASURED)
                        } else null
                        var sourceWidth = 0
                        var sourceHeight = 0
                        val e2e = ArrayList<Double>(MEASURED)
                        val preprocess = ArrayList<Double>(MEASURED)
                        val transfer = ArrayList<Double>(MEASURED)
                        val htp = ArrayList<Double>(MEASURED)
                        val readback = ArrayList<Double>(MEASURED)
                        val decode = ArrayList<Double>(MEASURED)
                        val output = FloatArray((CLASS_COUNT + 4) * candidateCount(INPUT_SIZE))
                        val outputShape = intArrayOf(1, CLASS_COUNT + 4, candidateCount(INPUT_SIZE))
                        var frameSize = "unknown"

                        for (index in 0 until WARMUP + MEASURED) {
                            if (shouldStop()) return TestOutcome(TestStatus.SKIP, "Cancelled during ${profile.id} at frame $index")
                            val currentThermal = thermalStatus(power)
                            if (currentThermal >= 3) {
                                return TestOutcome(TestStatus.SKIP, "Thermal stop during ${profile.id} at frame $index: ${thermalName(currentThermal)}")
                            }
                            val frame = source.nextFrame()
                            try {
                                check(frame.pixelFormat == ru.dronegcs.ai.core.PixelFormat.NV21 && frame.planes.size == 1) {
                                    "Test video must decode to one-plane NV21"
                                }
                                val plane = frame.planes.single()
                                val input = plane.buffer
                                check(input.isDirect) { "Test video NV21 buffer must be direct" }
                                if (frameSize == "unknown") {
                                    frameSize = "${frame.width}x${frame.height}"
                                    sourceWidth = frame.width
                                    sourceHeight = frame.height
                                }

                                val checksum = frameChecksum(frame)
                                if (index >= WARMUP) {
                                    val measuredIndex = index - WARMUP
                                    if (profileIndex == 0) frameChecksums += checksum
                                    else check(checksum == frameChecksums[measuredIndex]) {
                                        "${profile.id}: evaluation frame mismatch at $measuredIndex"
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
                                ) { "${profile.id}: FastRPC one-copy inference failed: $nativeReport" }

                                val decodeStarted = SystemClock.elapsedRealtimeNanos()
                                val outputTensor = YoloOutputTensor(outputShape, output)
                                val frameTransform = transform(frame.width, frame.height, frame.rotationDegrees)
                                val decoded = decoder.decodeProfiled(outputTensor, frameTransform)
                                val decodeMs = elapsedMs(decodeStarted)

                                if (index >= WARMUP) {
                                    detections += decoded.detections
                                    sweep?.forEach { (threshold, frames) ->
                                        frames += sweepDecoders.getValue(threshold).decode(outputTensor, frameTransform)
                                    }
                                    e2e += nativeWallMs + decodeMs
                                    preprocess += stageMs(nativeReport, "prep")
                                    transfer += stageMs(nativeReport, "write")
                                    htp += stageMs(nativeReport, "run")
                                    readback += stageMs(nativeReport, "read")
                                    decode += decodeMs
                                }
                            } finally {
                                frame.close()
                            }
                            if (index == WARMUP - 1 || (index >= WARMUP && ((index - WARMUP + 1) % 25 == 0 || index == WARMUP + MEASURED - 1))) {
                                val completed = if (index < WARMUP) index + 1 else index - WARMUP + 1
                                val total = if (index < WARMUP) WARMUP else MEASURED
                                TestLabProgress.report(
                                    if (index < WARMUP) "Прогрев" else "Измерение",
                                    "${profile.id} · $completed/$total",
                                    profileIndex,
                                    profiles.size,
                                    completed,
                                    total,
                                )
                            }
                        }

                        check(detections.size == MEASURED) { "${profile.id}: incomplete measured frames ${detections.size}/$MEASURED" }
                        check(detections.any { it.isNotEmpty() }) { "${profile.id}: no detections" }
                        if (profileIndex == 0) {
                            referenceDetections = detections
                            referenceSweep = sweep?.mapValues { it.value.toList() }
                            check(frameChecksums.size == MEASURED) { "FP32 frame checksum count mismatch" }
                        }
                        val agreement = if (profileIndex == 0) 1.0 to 1.0
                            else agreement(checkNotNull(referenceDetections), detections)
                        if (profileIndex > 0) successfulQuantizedProfiles++
                        val detail = if (profile.id == "W8A8") int8Diagnostics(
                            checkNotNull(referenceSweep), checkNotNull(sweep).mapValues { it.value.toList() },
                            sourceWidth, sourceHeight,
                        ) else ""
                        reports += "${profile.id}{bytes=${modelFile.length()},initMs=${fmt(initMs)}," +
                            "E2E[p50/p95/max]=${stats(e2e)},HTP[p50/p95/max]=${stats(htp)}," +
                            "prep[p50/p95]=${statsShort(preprocess)},FastRPC[p50/p95]=${statsShort(transfer)}," +
                            "read[p50/p95]=${statsShort(readback)},decode[p50/p95]=${statsShort(decode)}," +
                            "detections=${detections.sumOf { it.size }},agreementIoU50Precision=${fmt(agreement.first * 100)}%," +
                            "agreementIoU50Recall=${fmt(agreement.second * 100)}%$detail}"
                    } finally {
                        source.close()
                    }
                } catch (error: Throwable) {
                    if (profileIndex == 0) return TestOutcome(TestStatus.FAIL, "YOLO26n FP32 baseline failed: ${error.message}")
                    reports += "${profile.id}{status=INFERENCE_FAILED,detail=${error.message?.take(400)}}"
                } finally {
                    VulkanYuvPreprocessor.shutdown()
                }
            }

            val thermalAfter = thermalStatus(power)
            val report = "benchmark=YOLO26n-quantization; source=testvideo-v1.mp4; " +
                "calibration=intersection-video-0..15s; evaluation=intersection-video-from-20s; " +
                "sameFrames=CRC32-matched; warmup=$WARMUP; measured=$MEASURED; input=960x960; " +
                "execution=sequential-single-HTP-session; backend=HTP-BURST-VTCM-MAX-FastRPC-one-copy; " +
                "cpuFallback=forbidden; thermal=${thermalName(thermalBefore)}->${thermalName(thermalAfter)}; " +
                reports.joinToString("; ") +
                "; note=single-scene holdout, not generalization or ground-truth mAP"
            return when {
                thermalAfter >= 3 -> TestOutcome(TestStatus.SKIP, report)
                successfulQuantizedProfiles == 0 -> TestOutcome(TestStatus.SKIP, report)
                else -> TestOutcome(TestStatus.PASS, report)
            }
        } catch (error: Throwable) {
            VulkanYuvPreprocessor.shutdown()
            return TestOutcome(
                if (shouldStop()) TestStatus.SKIP else TestStatus.FAIL,
                "${error.javaClass.simpleName}: ${error.message}\n" + error.stackTraceToString().take(8_000),
            )
        }
    }

    private fun frameChecksum(frame: ru.dronegcs.ai.core.VideoFrame): Long {
        val buffer = frame.planes.single().buffer.duplicate()
        buffer.position(0)
        return CRC32().apply { update(buffer) }.value
    }

    private fun stageMs(report: String, key: String): Double {
        val value = Regex("""\b${Regex.escape(key)}=([0-9]+(?:\.[0-9]+)?)""")
            .find(report)?.groupValues?.get(1) ?: error("Missing '$key' timing: $report")
        return value.toDouble()
    }

    private fun int8Diagnostics(
        baseline: Map<Float, List<List<Detection>>>,
        candidate: Map<Float, List<List<Detection>>>,
        width: Int,
        height: Int,
    ): String {
        val thresholdStats = DIAGNOSTIC_THRESHOLDS.joinToString("|") { threshold ->
            val score = agreement(baseline.getValue(threshold), candidate.getValue(threshold))
            "${fmt(threshold.toDouble())}:${fmt(score.first * 100)}/${fmt(score.second * 100)}"
        }
        val refs = baseline.getValue(0.25f)
        val tests = candidate.getValue(0.25f)
        val classes = Array(CLASS_COUNT) { intArrayOf(0, 0, 0) }
        val sizes = linkedMapOf("small" to intArrayOf(0, 0), "medium" to intArrayOf(0, 0), "large" to intArrayOf(0, 0))
        var matched = 0
        var missing = 0
        var extra = 0
        for (frame in refs.indices) {
            val pairs = match(refs[frame], tests[frame], MATCH_IOU)
            val matchedRefs = pairs.mapTo(HashSet()) { it.ref }
            val matchedTests = pairs.mapTo(HashSet()) { it.test }
            matched += pairs.size
            missing += refs[frame].size - pairs.size
            extra += tests[frame].size - pairs.size
            refs[frame].forEach { detection ->
                val cls = classes[detection.classId]
                cls[0]++
                if (detection in matchedRefs) cls[1]++
                val area = (detection.box.right - detection.box.left) *
                    (detection.box.bottom - detection.box.top) * width * height
                val bucket = when {
                    area < 1024f -> "small"
                    area < 9216f -> "medium"
                    else -> "large"
                }
                sizes.getValue(bucket)[0]++
                if (detection in matchedRefs) sizes.getValue(bucket)[1]++
            }
            tests[frame].filterNot { it in matchedTests }.forEach { classes[it.classId][2]++ }
        }
        val classSummary = classes.mapIndexedNotNull { id, values ->
            if (values.all { it == 0 }) null
            else "${Yolo11CocoLabels.names[id]}:${values[1]}/${values[0]},miss=${values[0] - values[1]},extra=${values[2]}"
        }.joinToString("|")
        val sizeSummary = sizes.entries.joinToString("|") { (name, values) ->
            "$name:${values[1]}/${values[0]},miss=${values[0] - values[1]}"
        }
        val lowThresholdMatches = baseline.getValue(0.05f).indices.flatMap { index ->
            match(baseline.getValue(0.05f)[index], candidate.getValue(0.05f)[index], MATCH_IOU)
        }
        val confidenceDelta = lowThresholdMatches.map { it.test.confidence - it.ref.confidence }
        val overlaps = lowThresholdMatches.map { it.iou }
        val centerShifts = lowThresholdMatches.map { pair ->
            val dx = ((pair.test.box.left + pair.test.box.right) -
                (pair.ref.box.left + pair.ref.box.right)) * 0.5 * width
            val dy = ((pair.test.box.top + pair.test.box.bottom) -
                (pair.ref.box.top + pair.ref.box.bottom)) * 0.5 * height
            kotlin.math.sqrt(dx * dx + dy * dy)
        }
        val temporal = temporalLoss(refs, tests)
        return ";diagnostics={thresholds[precision/recall%]=$thresholdStats;" +
            "default025[matched/missing/extra]=$matched/$missing/$extra;" +
            "classes=$classSummary;sizes=$sizeSummary;matched005=${lowThresholdMatches.size};" +
            "confidenceDelta(INT8-FP32)[p10/p50/p90]=${fmt(percentile(confidenceDelta,.10))}/${fmt(percentile(confidenceDelta,.50))}/${fmt(percentile(confidenceDelta,.90))};" +
            "IoU[p10/p50]=${fmt(percentile(overlaps,.10))}/${fmt(percentile(overlaps,.50))};" +
            "centerShiftPx[p50/p95]=${fmt(percentile(centerShifts,.50))}/${fmt(percentile(centerShifts,.95))};" +
            "temporal[proxyTracks/missedFrames/tracksWithMiss/longestMissRun]=${temporal[0]}/${temporal[1]}/${temporal[2]}/${temporal[3]}}"
    }

    private fun match(refs: List<Detection>, tests: List<Detection>, minimumIou: Double): List<Match> {
        val used = BooleanArray(tests.size)
        val result = ArrayList<Match>()
        for (reference in refs) {
            var bestIndex = -1
            var bestIou = minimumIou
            for (index in tests.indices) {
                val test = tests[index]
                if (used[index] || test.classId != reference.classId) continue
                val overlap = iou(reference, test)
                if (overlap >= bestIou) {
                    bestIndex = index
                    bestIou = overlap
                }
            }
            if (bestIndex >= 0) {
                used[bestIndex] = true
                result += Match(reference, tests[bestIndex], bestIou)
            }
        }
        return result
    }

    /** Links adjacent FP32 detections by class and IoU; INT8 gaps count only while FP32 sees the object. */
    private fun temporalLoss(
        references: List<List<Detection>>,
        candidates: List<List<Detection>>,
    ): List<Int> {
        var previous = emptyList<ProxyTrack>()
        val finished = ArrayList<ProxyTrack>()
        for (frameIndex in references.indices) {
            val currentReferences = references[frameIndex]
            val visibleInInt8 = match(currentReferences, candidates[frameIndex], MATCH_IOU)
                .mapTo(HashSet()) { it.ref }
            val used = BooleanArray(previous.size)
            val current = ArrayList<ProxyTrack>(currentReferences.size)
            for (detection in currentReferences) {
                var best = -1
                var bestIou = 0.30
                for (index in previous.indices) {
                    val track = previous[index]
                    if (used[index] || track.classId != detection.classId) continue
                    val overlap = iou(track.last, detection)
                    if (overlap >= bestIou) {
                        best = index
                        bestIou = overlap
                    }
                }
                val track = if (best >= 0) {
                    used[best] = true
                    previous[best].also { it.last = detection }
                } else {
                    ProxyTrack(detection.classId, detection)
                }
                if (detection in visibleInInt8) {
                    track.gap = 0
                } else {
                    track.missing++
                    track.gap++
                    track.longestGap = maxOf(track.longestGap, track.gap)
                }
                current += track
            }
            previous.forEachIndexed { index, track -> if (!used[index]) finished += track }
            previous = current
        }
        finished += previous
        return listOf(
            finished.size,
            finished.sumOf { it.missing },
            finished.count { it.missing > 0 },
            finished.maxOfOrNull { it.longestGap } ?: 0,
        )
    }

    private fun percentile(values: List<Double>, fraction: Double): Double {
        if (values.isEmpty()) return 0.0
        val sorted = values.sorted()
        return sorted[((sorted.size - 1) * fraction).roundToInt().coerceIn(0, sorted.lastIndex)]
    }

    private fun agreement(
        baseline: List<List<Detection>>,
        candidate: List<List<Detection>>,
    ): Pair<Double, Double> {
        var expected = 0
        var actual = 0
        var matched = 0
        for (frameIndex in baseline.indices) {
            val references = baseline[frameIndex]
            val candidates = candidate[frameIndex]
            expected += references.size
            actual += candidates.size
            val used = BooleanArray(candidates.size)
            for (reference in references) {
                var best = -1
                var bestIou = MATCH_IOU
                for (index in candidates.indices) {
                    val item = candidates[index]
                    if (used[index] || item.classId != reference.classId) continue
                    val overlap = iou(reference, item)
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
        return (if (actual == 0) 1.0 else matched.toDouble() / actual) to
            (if (expected == 0) 1.0 else matched.toDouble() / expected)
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

    private fun stats(values: List<Double>) =
        "${fmt(percentile(values, .50))}/${fmt(percentile(values, .95))}/${fmt(values.maxOrNull() ?: 0.0)}"

    private fun statsShort(values: List<Double>) =
        "${fmt(percentile(values, .50))}/${fmt(percentile(values, .95))}"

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
