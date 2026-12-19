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

/** Same-model, same-frame comparison of production allocator selection and strict FastRPC. */
internal object Yolo11nAllocatorBenchmark {
    private const val INPUT_SIZE = 960
    private const val CLASS_COUNT = 80
    private const val WARMUP = 30
    private const val MEASURED = 300
    private const val EVALUATION_START_US = 20_000_000L
    private const val MATCH_IOU = 0.50

    private data class PassResult(
        val allocator: String,
        val initMs: Double,
        val initReport: String,
        val detections: List<List<Detection>>,
        val e2e: List<Double>,
        val prep: List<Double>,
        val transfer: List<Double>,
        val htp: List<Double>,
        val readback: List<Double>,
        val decode: List<Double>,
        val frameSize: String,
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
            return TestOutcome(TestStatus.SKIP, "Vulkan unavailable; allocator A/B requires the shared Vulkan NV21 preprocessor")
        }
        val model = File(context.cacheDir, "testlab-yolo11n-allocator-960.tflite")
        if (!model.isFile || model.length() == 0L) {
            context.assets.open("yolo11n-960.tflite").use { input ->
                model.outputStream().use { output -> input.copyTo(output) }
            }
        }
        val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val thermalBefore = thermalStatus(power)
        val checksums = ArrayList<Long>(MEASURED)
        try {
            val productionCompatible = runPass(
                context, model, "production-compatible", requireFastRpc = false,
                checksums = checksums, shouldStop = shouldStop, power = power, profileIndex = 1,
            )
            val thermalAfterProduction = thermalStatus(power)
            if (thermalAfterProduction >= 3) {
                return TestOutcome(TestStatus.SKIP, "Thermal stop after production-compatible pass: ${thermalName(thermalAfterProduction)}")
            }
            val fastRpc = runPass(
                context, model, "strict-FastRPC", requireFastRpc = true,
                checksums = checksums, shouldStop = shouldStop, power = power, profileIndex = 2,
            )
            check(checksums.size == MEASURED) { "Missing baseline CRC32 values: ${checksums.size}/$MEASURED" }
            check(productionCompatible.detections.size == MEASURED && fastRpc.detections.size == MEASURED) {
                "Incomplete A/B: production=${productionCompatible.detections.size}/$MEASURED FastRPC=${fastRpc.detections.size}/$MEASURED"
            }
            check(productionCompatible.frameSize == fastRpc.frameSize) {
                "Decoded frame dimensions differ: ${productionCompatible.frameSize} vs ${fastRpc.frameSize}"
            }
            val agreement = agreement(productionCompatible.detections, fastRpc.detections)
            val thermalAfter = thermalStatus(power)
            val productionType = productionCompatible.allocator
            val report = buildString {
                append("benchmark=YOLO11n-production-allocator-vs-FastRPC; model=YOLO11n-COCO-FP32-960; source=testvideo-v1.mp4; decodedFrame=${productionCompatible.frameSize}; ")
                append("sameFrames=yes; frameChecksum=CRC32-matched-all-measured-frames; warmup=$WARMUP-per-profile; measured=$MEASURED-per-profile; input=960x960; ")
                append("execution=sequential-single-HTP-session; backend=HTP-BURST-VTCM-MAX; cpuFallback=forbidden; ")
                append("productionCompatibleInputType=$productionType; productionInitMs=${fmt(productionCompatible.initMs)}; productionInitReport={${productionCompatible.initReport}}; ")
                append("fastRpcInputType=${fastRpc.allocator}; fastRpcInitMs=${fmt(fastRpc.initMs)}; fastRpcInitReport={${fastRpc.initReport}}; ")
                append("productionE2E[p50/p95/max]=${stats(productionCompatible.e2e)}; fastRpcE2E[p50/p95/max]=${stats(fastRpc.e2e)}; ")
                append("productionHTP[p50/p95/max]=${stats(productionCompatible.htp)}; fastRpcHTP[p50/p95/max]=${stats(fastRpc.htp)}; ")
                append("productionPrep[p50/p95/max]=${stats(productionCompatible.prep)}; fastRpcPrep[p50/p95/max]=${stats(fastRpc.prep)}; ")
                append("productionTransfer[p50/p95/max]=${stats(productionCompatible.transfer)}; fastRpcTransfer[p50/p95/max]=${stats(fastRpc.transfer)}; ")
                append("productionReadback[p50/p95/max]=${stats(productionCompatible.readback)}; fastRpcReadback[p50/p95/max]=${stats(fastRpc.readback)}; ")
                append("productionDecode[p50/p95/max]=${stats(productionCompatible.decode)}; fastRpcDecode[p50/p95/max]=${stats(fastRpc.decode)}; ")
                append("productionDetections=${productionCompatible.detections.sumOf { it.size }}; fastRpcDetections=${fastRpc.detections.sumOf { it.size }}; ")
                append("agreementIoU50Precision=${fmt(agreement.first * 100.0)}%; agreementIoU50Recall=${fmt(agreement.second * 100.0)}%; ")
                append("thermal=${thermalName(thermalBefore)}->production:${thermalName(thermalAfterProduction)}->FastRPC:${thermalName(thermalAfter)}; ")
                append("note=offline same-frame replay; production-compatible initializer reproduces production allocator policy; allocator choice is reported, not assumed")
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

    private fun runPass(
        context: Context,
        model: File,
        label: String,
        requireFastRpc: Boolean,
        checksums: MutableList<Long>,
        shouldStop: () -> Boolean,
        power: PowerManager,
        profileIndex: Int,
    ): PassResult {
        val initStarted = SystemClock.elapsedRealtimeNanos()
        val init = if (requireFastRpc) {
            VulkanYuvPreprocessor.initializeFastRpcReducedCopyHtpSession(
                model.absolutePath, context.applicationInfo.nativeLibraryDir, INPUT_SIZE, -1,
            )
        } else {
            VulkanYuvPreprocessor.initializeReducedCopyHtpSession(
                model.absolutePath, context.applicationInfo.nativeLibraryDir, INPUT_SIZE, -1,
            )
        }
        val initMs = elapsedMs(initStarted)
        val inputType = Regex("""\binputType=(FastRPC|DmaBuf)\b""").find(init)?.groupValues?.get(1)
            ?: error("$label allocator selection is not reported: $init")
        check(
            init.startsWith("PASS | ") &&
                init.contains("nonCpuFullyAccelerated=yes") &&
                init.contains("sharedInputAddressMatch=yes") &&
                init.contains("sharedInputFdValid=yes") &&
                init.contains("htpPerformanceMode=BURST") &&
                init.contains("vtcmSizeMb=MAX") &&
                init.contains("outputElements=${(CLASS_COUNT + 4) * candidateCount(INPUT_SIZE)}") &&
                (!requireFastRpc || (init.contains("requireFastRpc=yes") && inputType == "FastRPC"))
        ) { "$label HTP allocator contract failed (init ${fmt(initMs)}ms): $init" }

        val source = VirtualVideoSource(context, EVALUATION_START_US)
        val detections = ArrayList<List<Detection>>(MEASURED)
        val e2e = ArrayList<Double>(MEASURED)
        val prep = ArrayList<Double>(MEASURED)
        val transfer = ArrayList<Double>(MEASURED)
        val htp = ArrayList<Double>(MEASURED)
        val readback = ArrayList<Double>(MEASURED)
        val decode = ArrayList<Double>(MEASURED)
        val output = FloatArray((CLASS_COUNT + 4) * candidateCount(INPUT_SIZE))
        val shape = intArrayOf(1, CLASS_COUNT + 4, candidateCount(INPUT_SIZE))
        var frameSize = "unknown"
        try {
            TestLabProgress.report(
                if (requireFastRpc) "YOLO11n · strict FastRPC" else "YOLO11n · production allocator",
                "inputType=$inputType · HTP BURST · VTCM MAX · прогрев $WARMUP · измерение $MEASURED",
                profileIndex, 2, 0, WARMUP + MEASURED,
            )
            for (index in 0 until WARMUP + MEASURED) {
                if (shouldStop()) error("Cancelled during $label at frame $index")
                val thermal = thermalStatus(power)
                if (thermal >= 3) error("Thermal stop during $label at frame $index: ${thermalName(thermal)}")
                val frame = source.nextFrame()
                try {
                    check(frame.pixelFormat == ru.dronegcs.ai.core.PixelFormat.NV21 && frame.planes.size == 1)
                    val plane = frame.planes.single()
                    val input = plane.buffer
                    check(input.isDirect) { "NV21 frame buffer must be direct" }
                    if (frameSize == "unknown") frameSize = "${frame.width}x${frame.height}"
                    val checksum = frameChecksum(frame)
                    if (index >= WARMUP) {
                        if (requireFastRpc) {
                            check(checksum == checksums[index - WARMUP]) {
                                "Same-frame replay mismatch at measured frame ${index - WARMUP}: $checksum vs ${checksums[index - WARMUP]}"
                            }
                        } else {
                            checksums += checksum
                        }
                    }
                    val started = SystemClock.elapsedRealtimeNanos()
                    val native = VulkanYuvPreprocessor.runReducedCopyNv21Htp(
                        input, input.position(), input.limit(), plane.rowStride,
                        frame.width, frame.height, frame.rotationDegrees, INPUT_SIZE, output,
                    )
                    val nativeWall = elapsedMs(started)
                    check(
                        native.startsWith("PASS | ") &&
                            native.contains("inputType=$inputType") &&
                            native.contains("persistentSession=yes") &&
                            native.contains("nonCpuFullyAccelerated=yes") &&
                            native.contains("copiesToHtpInput=1")
                    ) { "$label inference allocator mismatch/failure: init=$init; run=$native" }

                    val decodeStarted = SystemClock.elapsedRealtimeNanos()
                    val decoded = decoder.decodeProfiled(
                        YoloOutputTensor(shape, output),
                        transform(frame.width, frame.height, frame.rotationDegrees),
                    )
                    val decodeMs = elapsedMs(decodeStarted)
                    if (index >= WARMUP) {
                        detections += decoded.detections
                        e2e += nativeWall + decodeMs
                        prep += stageMs(native, "prep")
                        transfer += stageMs(native, "write")
                        htp += stageMs(native, "run")
                        readback += stageMs(native, "read")
                        decode += decodeMs
                    }
                    if (index == WARMUP - 1 || (index >= WARMUP && ((index - WARMUP + 1) % 10 == 0 || index == WARMUP + MEASURED - 1))) {
                        val completed = if (index < WARMUP) index + 1 else index - WARMUP + 1
                        val total = if (index < WARMUP) WARMUP else MEASURED
                        TestLabProgress.report(label, "inputType=$inputType · frame $completed/$total", profileIndex, 2, completed, total)
                    }
                } finally {
                    frame.close()
                }
            }
        } finally {
            source.close()
            VulkanYuvPreprocessor.shutdown()
        }
        check(detections.size == MEASURED) { "$label incomplete: ${detections.size}/$MEASURED" }
        return PassResult(inputType, initMs, init, detections, e2e, prep, transfer, htp, readback, decode, frameSize)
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

    private fun stageMs(report: String, key: String): Double {
        val value = Regex("""\b${Regex.escape(key)}=([0-9]+(?:\.[0-9]+)?)""").find(report)?.groupValues?.get(1)
            ?: error("Missing '$key' timing in native report: $report")
        return value.toDouble()
    }

    private fun stats(values: List<Double>) = "${fmt(percentile(values, .50))}/${fmt(percentile(values, .95))}/${fmt(values.maxOrNull() ?: 0.0)}"
    private fun percentile(values: List<Double>, fraction: Double): Double {
        if (values.isEmpty()) return 0.0
        val sorted = values.sorted()
        return sorted[((sorted.size - 1) * fraction).roundToInt().coerceIn(0, sorted.lastIndex)]
    }
    private fun candidateCount(size: Int) = (size / 8) * (size / 8) + (size / 16) * (size / 16) + (size / 32) * (size / 32)
    private fun thermalStatus(power: PowerManager) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) power.currentThermalStatus else -1
    private fun thermalName(status: Int) = when (status) {
        0 -> "NONE"; 1 -> "LIGHT"; 2 -> "MODERATE"; 3 -> "SEVERE"
        4 -> "CRITICAL"; 5 -> "EMERGENCY"; 6 -> "SHUTDOWN"; else -> "UNKNOWN($status)"
    }
    private fun elapsedMs(started: Long) = (SystemClock.elapsedRealtimeNanos() - started) / 1_000_000.0
    private fun fmt(value: Double) = "%.2f".format(Locale.US, value)
}
