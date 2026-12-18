package ru.dronegcs.testlab

import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import ru.dronegcs.ai.backend.litert.Yolo11nReducedCopyDetector
import ru.dronegcs.ai.core.Detection
import ru.dronegcs.ai.core.PixelFormat
import java.util.Locale
import kotlin.math.roundToInt
import java.io.File
import java.security.MessageDigest

internal enum class TestStatus { PASS, FAIL, SKIP }
internal data class TestOutcome(val status: TestStatus, val details: String)
internal data class LabTest(val id: String, val category: String, val description: String, val run: (Context, () -> Boolean) -> TestOutcome)

internal object TestCatalog {
    val tests: List<LabTest> = listOf(
        LabTest("device", "Device", "Device, ABI, thermal state and native library fingerprint") { context, _ ->
            val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            val thermal = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) power.currentThermalStatus else -1
            val nativeFile = File(context.applicationInfo.nativeLibraryDir, "libdronegcs_yuv_preprocess.so")
            val digest = if (nativeFile.isFile) sha256(nativeFile) else "not found"
            TestOutcome(TestStatus.PASS, "device=${Build.MANUFACTURER} ${Build.MODEL}; android=${Build.VERSION.RELEASE} API ${Build.VERSION.SDK_INT}; " +
                "abis=${Build.SUPPORTED_ABIS.joinToString()}; cores=${Runtime.getRuntime().availableProcessors()}; thermal=${thermalLabel(thermal)}; nativeLib=${nativeFile.exists()}; sha256=$digest")
        },

        LabTest("rootcore-capability-audit", "RootCore", "Read-only inventory of CPU, GPU, HTP, DMA-BUF, thermal and scheduler interfaces") { context, shouldStop ->
            if (shouldStop()) TestOutcome(TestStatus.SKIP, "Cancelled before RootCore audit")
            else RootCoreCapabilityAudit.run(context)
        },
        LabTest("video-htp-ab", "Production AI", "Compare FP32 and W16A32 VTCM profiles at 960 and 1280 on the same video through production FastRPC one-copy") { context, shouldStop ->
            ProductionVideoHtpAbTest.run(context, shouldStop)
        },
        LabTest("quantization-research", "Quantization research", "Research W8A16, W8A32 and W16A16 export feasibility; W16A32 also has a production-path test") { context, shouldStop ->
            ModelPrecisionBenchmark.run(context, shouldStop)
        },

    )

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(16 * 1024)
            while (true) { val read = input.read(buffer); if (read < 0) break; digest.update(buffer, 0, read) }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun thermalLabel(status: Int) = when (status) {
        0 -> "NONE"; 1 -> "LIGHT"; 2 -> "MODERATE"; 3 -> "SEVERE"
        4 -> "CRITICAL"; 5 -> "EMERGENCY"; 6 -> "SHUTDOWN"
        else -> "UNKNOWN($status)"
    }
}


/** Production FastRPC one-copy A/B on identical frames from testvideo-v1.mp4.
 * Eight production profiles use YOLO11n FP32/W16A32 at 960 and 1280, Vulkan preprocessing and HTP BURST.
 * W16A32 at both resolutions is measured with VTCM=0 and explicit VTCM=MAX. */
internal object ProductionVideoHtpAbTest {
    private const val WARMUP = 30
    private const val MEASURED = 960
    private const val QUALITY_IOU = 0.95
    private const val QUALITY_MIN_PERCENT = 99.5

    private data class Stages(val prep: Double, val write: Double, val run: Double, val read: Double)
    private data class Decode(val scores: Double, val boxes: Double, val nms: Double, val wall: Double)
    private data class Sample(
        val sourceMs: Double, val detectorMs: Double, val totalMs: Double,
        val stages: Stages, val decode: Decode, val detections: List<Detection>,
    )
    private data class ProfileRun(
        val id: String, val inputSize: Int, val modelAsset: String, val vtcm: Int, val samples: List<Sample>, val init: String,
        val initMs: Double, val sourceTiming: String, val frameSize: String,
        val thermalStart: Int, val thermalEnd: Int,
    )
    private data class Agreement(
        val precision: Double, val recall: Double, val confidenceDelta: Double,
        val matched: Int, val referenceCount: Int, val candidateCount: Int,
    )

    fun run(context: Context, shouldStop: () -> Boolean): TestOutcome {
        if (!ru.dronegcs.ai.preprocess.VulkanYuvPreprocessor.deviceInfo().startsWith("READY | ")) {
            return TestOutcome(TestStatus.SKIP, "Vulkan unavailable; production FastRPC test requires Vulkan YUV preprocessing")
        }
        return try {
            TestLabProgress.report(
                "Production HTP comparison",
                "960x960: FP32/VTCM=0, FP32/VTCM=MAX, W16A32/VTCM=0, W16A32/VTCM=MAX; 1280x1280: FP32/VTCM=0, FP32/VTCM=MAX, W16A32/VTCM=0, W16A32/VTCM=MAX",
                0, 8,
            )
            val a960 = runProfile(context, 960, "A-fp32-burst-vtcm-0", "yolo11n-960.tflite", 0, 0, shouldStop)
                ?: return TestOutcome(TestStatus.SKIP, "960 A profile stopped or thermally aborted")
            if (shouldStop()) return TestOutcome(TestStatus.SKIP, "Stopped after 960 A")
            val b960 = runProfile(context, 960, "B-fp32-burst-vtcm-max", "yolo11n-960.tflite", -1, 1, shouldStop)
                ?: return TestOutcome(TestStatus.SKIP, "960 B profile stopped or thermally aborted")
            if (shouldStop()) return TestOutcome(TestStatus.SKIP, "Stopped after 960 B")
            val c960 = runProfile(context, 960, "C-w16a32-burst-vtcm-0", "yolo11n-960-w16a32.tflite", 0, 2, shouldStop)
                ?: return TestOutcome(TestStatus.SKIP, "960 C profile stopped or thermally aborted")
            if (shouldStop()) return TestOutcome(TestStatus.SKIP, "Stopped after 960 C")
            val d960 = runProfile(context, 960, "D-w16a32-burst-vtcm-max", "yolo11n-960-w16a32.tflite", -1, 3, shouldStop)
                ?: return TestOutcome(TestStatus.SKIP, "960 D profile stopped or thermally aborted")

            if (shouldStop()) return TestOutcome(TestStatus.SKIP, "Stopped before 1280 profiles")
            val a1280 = runProfile(context, 1280, "E-fp32-burst-vtcm-0", "yolo11n-1280.tflite", 0, 4, shouldStop)
                ?: return TestOutcome(TestStatus.SKIP, "1280 E profile stopped or thermally aborted")
            if (shouldStop()) return TestOutcome(TestStatus.SKIP, "Stopped after 1280 E")
            val b1280 = runProfile(context, 1280, "F-fp32-burst-vtcm-max", "yolo11n-1280.tflite", -1, 5, shouldStop)
                ?: return TestOutcome(TestStatus.SKIP, "1280 F profile stopped or thermally aborted")
            if (shouldStop()) return TestOutcome(TestStatus.SKIP, "Stopped after 1280 F")
            val c1280 = runProfile(context, 1280, "G-w16a32-burst-vtcm-0", "yolo11n-1280-w16a32.tflite", 0, 6, shouldStop)
                ?: return TestOutcome(TestStatus.SKIP, "1280 G profile stopped or thermally aborted")
            if (shouldStop()) return TestOutcome(TestStatus.SKIP, "Stopped after 1280 G")
            val d1280 = runProfile(context, 1280, "H-w16a32-burst-vtcm-max", "yolo11n-1280-w16a32.tflite", -1, 7, shouldStop)
                ?: return TestOutcome(TestStatus.SKIP, "1280 H profile stopped or thermally aborted")

            val agreement960B = compare(a960.samples.map { it.detections }, b960.samples.map { it.detections })
            val agreement960C = compare(a960.samples.map { it.detections }, c960.samples.map { it.detections })
            val agreement960D = compare(a960.samples.map { it.detections }, d960.samples.map { it.detections })
            val agreement1280B = compare(a1280.samples.map { it.detections }, b1280.samples.map { it.detections })
            val agreement1280C = compare(a1280.samples.map { it.detections }, c1280.samples.map { it.detections })
            val agreement1280D = compare(a1280.samples.map { it.detections }, d1280.samples.map { it.detections })
            val agreements = listOf(agreement960B, agreement960C, agreement960D, agreement1280B, agreement1280C, agreement1280D)
            val qualityPass = agreements.all {
                it.precision * 100.0 >= QUALITY_MIN_PERCENT &&
                    it.recall * 100.0 >= QUALITY_MIN_PERCENT
            }
            val profiles = listOf(a960, b960, c960, d960, a1280, b1280, c1280, d1280)
            val thermalPass = profiles.all { it.thermalStart in 0..2 && it.thermalEnd in 0..2 }
            val report = buildString {
                append("source=testvideo-v1.mp4; sourcePath=MediaCodec->YUV_420_888->NV21-direct; ")
                append("model=YOLO11n-COCO; resolutions=960x960,1280x1280; preprocess=Vulkan; ")
                append("productionPath=NV21->VulkanCHWFP32->oneMemcpy->FastRPC/HTP->YOLO-decode+NMS; ")
                append("warmup=").append(WARMUP).append("; measured=").append(MEASURED).append(" per profile; ")
                append(profiles.joinToString("; ") { formatProfile(it) }).append("; ")
                append("qualityAgreementVsSameSizeFP32Vtcm0[IoU>=").append(fmt(QUALITY_IOU)).append("]={")
                append("960-FP32-VTCMMAX=").append(formatAgreement(agreement960B)).append("; ")
                append("960-W16A32-VTCM0=").append(formatAgreement(agreement960C)).append("; ")
                append("960-W16A32-VTCMMAX=").append(formatAgreement(agreement960D)).append("; ")
                append("1280-FP32-VTCMMAX=").append(formatAgreement(agreement1280B)).append("; ")
                append("1280-W16A32-VTCM0=").append(formatAgreement(agreement1280C)).append("; ")
                append("1280-W16A32-VTCMMAX=").append(formatAgreement(agreement1280D)).append("}; ")
                append("qualityGate=").append(if (qualityPass) "PASS" else "FAIL")
                    .append("(").append(QUALITY_MIN_PERCENT).append("%); ")
                append("thermalGate=").append(if (thermalPass) "PASS" else "FAIL").append("; ")
                append("note=offline file benchmark, not live-stream FPS or ground-truth mAP; ")
                append("W16A32=FP16-weight-only/FP32-activations")
            }
            if (qualityPass && thermalPass) TestOutcome(TestStatus.PASS, report)
            else TestOutcome(TestStatus.FAIL, report)
        } catch (error: Throwable) {
            val stack = error.stackTraceToString().take(12_000)
            if (shouldStop()) TestOutcome(TestStatus.SKIP, "Stop requested: " + error.javaClass.simpleName + ": " + error.message + "\n" + stack)
            else TestOutcome(TestStatus.FAIL, error.javaClass.simpleName + ": " + error.message + "\n" + stack)
        }
    }

    private fun formatAgreement(agreement: Agreement): String =
        "precision=${fmt(agreement.precision * 100.0)}%,recall=${fmt(agreement.recall * 100.0)}%," +
            "meanConfidenceDelta=${fmt(agreement.confidenceDelta)},matched=${agreement.matched}/" +
            "${agreement.referenceCount}/${agreement.candidateCount}"

    private fun runProfile(
        context: Context, inputSize: Int, id: String, modelAsset: String, vtcm: Int, profileIndex: Int, shouldStop: () -> Boolean,
    ): ProfileRun? {
        val detector = Yolo11nReducedCopyDetector(context, inputSize = inputSize, htpVtcmSizeMb = vtcm, modelAsset = modelAsset)
        var source: VirtualVideoSource? = null
        val samples = ArrayList<Sample>(MEASURED)
        var init = "not reported"
        var initMs = 0.0
        var frameSize = "not reported"
        val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val thermalStart = if (android.os.Build.VERSION.SDK_INT >= 29) power.currentThermalStatus else -1
        try {
            TestLabProgress.report("Подготовка видео", id + " · testvideo-v1.mp4 · MediaCodec", profileIndex, 8)
            val activeSource = VirtualVideoSource(context)
            source = activeSource
            TestLabProgress.report("Инициализация HTP", id + " · " + modelAsset + " · BURST · VTCM=" + vtcmLabel(vtcm) + " · FastRPC", profileIndex, 7)
            val initStarted = SystemClock.elapsedRealtimeNanos()
            detector.initialize()
            initMs = elapsedMs(initStarted)

            for (index in 0 until WARMUP + MEASURED) {
                if (shouldStop()) return null
                val thermalNow = if (android.os.Build.VERSION.SDK_INT >= 29) power.currentThermalStatus else -1
                if (thermalNow >= 3) {
                    TestLabProgress.report("Остановка по температуре", id + " · thermal=" + thermalNow, profileIndex, 8, index, WARMUP + MEASURED)
                    return null
                }
                if (index == WARMUP) activeSource.resetTimingStats()
                if (index % 10 == 0) {
                    val phase = if (index < WARMUP) "Прогрев" else "Измерение"
                    TestLabProgress.report("Production HTP comparison", id + " · " + phase + " · кадр " + (index + 1) + "/" + (WARMUP + MEASURED), profileIndex, 7, index, WARMUP + MEASURED)
                }

                val sourceStarted = SystemClock.elapsedRealtimeNanos()
                val frame = activeSource.nextFrame()
                val sourceMs = elapsedMs(sourceStarted)
                try {
                    check(frame.pixelFormat == PixelFormat.NV21 && frame.planes.single().buffer.isDirect) {
                        "Test input must be a direct NV21 buffer"
                    }
                    if (frameSize == "not reported") frameSize = frame.width.toString() + "x" + frame.height
                    val detectorStarted = SystemClock.elapsedRealtimeNanos()
                    val result = detector.detect(frame)
                    val detectorMs = elapsedMs(detectorStarted)
                    val diagnostics = result.diagnostics.orEmpty()
                    check(
                        diagnostics.contains("nonCpuFullyAccelerated=yes") &&
                            diagnostics.contains("sharedInputAddressMatch=yes") &&
                            diagnostics.contains("sharedInputFdValid=yes") &&
                            diagnostics.contains("inputType=FastRPC") &&
                            diagnostics.contains("copiesToHtpInput=1") &&
                            diagnostics.contains("inputPathFloatArray=false") &&
                            diagnostics.contains("cpuFallback=false")
                    ) { "Production FastRPC one-copy contract not proven: " + diagnostics }

                    if (init == "not reported") {
                        init = diagnostics.lineSequence().firstOrNull { it.startsWith("HTP session: ") }
                            ?.removePrefix("HTP session: ") ?: error("Missing HTP session diagnostics")
                        check(init.contains("htpPerformanceMode=BURST")) { "Expected HTP BURST: " + init }
                        val reportedVtcm = statusField(init, "vtcmSizeMb")
                        val expectedVtcm = if (vtcm == -1) "MAX" else vtcm.toString()
                        check(reportedVtcm == expectedVtcm) {
                            "Expected vtcmSizeMb=$expectedVtcm, got ${reportedVtcm ?: "missing"}: " + init
                        }
                        check(init.contains("inputType=FastRPC")) { "Expected FastRPC: " + init }
                        val expectedOutputElements = 84 * (
                            (inputSize / 8) * (inputSize / 8) +
                                (inputSize / 16) * (inputSize / 16) +
                                (inputSize / 32) * (inputSize / 32)
                            )
                        check(init.contains("outputElements=" + expectedOutputElements)) {
                            "Unexpected YOLO11n " + inputSize + " output contract: " + init
                        }
                    }
                    val stages = parseStages(diagnostics) ?: error("Missing native stage timings: " + diagnostics)
                    val decode = parseDecode(diagnostics) ?: error("Missing production decoder timings: " + diagnostics)
                    if (index >= WARMUP) {
                        samples += Sample(sourceMs, detectorMs, sourceMs + detectorMs, stages, decode, result.detections)
                    }
                } finally {
                    frame.close()
                }
            }

            val thermalEnd = if (android.os.Build.VERSION.SDK_INT >= 29) power.currentThermalStatus else -1
            check(samples.size == MEASURED) { "Incomplete " + id + " run: " + samples.size + "/" + MEASURED }
            check(samples.sumOf { it.detections.size } > 0) { "YOLO produced no detections for " + id }
            return ProfileRun(id, inputSize, modelAsset, vtcm, samples, init, initMs, activeSource.timingSummary(), frameSize, thermalStart, thermalEnd)
        } finally {
            source?.close()
            detector.close()
        }
    }

    private fun statusField(status: String, field: String): String? {
        val prefix = "$field="
        return status.split(';', '\\n')
            .asSequence()
            .map { it.trim() }
            .firstOrNull { it.startsWith(prefix) }
            ?.removePrefix(prefix)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
    }

    private fun vtcmLabel(vtcm: Int): String = when (vtcm) { -1 -> "MAX"; 0 -> "DEFAULT"; else -> vtcm.toString() }

    private fun formatProfile(profile: ProfileRun): String {
        val s = profile.samples
        fun p(selector: (Sample) -> Double, fraction: Double) = percentile(s.map(selector), fraction)
        val detector = s.map { it.detectorMs }
        val total = s.map { it.totalMs }
        return buildString {
            append(profile.id).append("{inputSize=").append(profile.inputSize).append(",modelAsset=").append(profile.modelAsset).append(",htpPerformanceMode=BURST,vtcmSizeMb=").append(vtcmLabel(profile.vtcm))
            append(",modelInitMs=").append(fmt(profile.initMs)).append(",modelInit={").append(profile.init).append("}")
            append(",decodedFrame=").append(profile.frameSize)
            append(",thermal=").append(profile.thermalStart).append("->").append(profile.thermalEnd)
            append(",sourceToDetectionMs[p50/p95/max]=").append(fmt(percentile(total, .50))).append("/")
                .append(fmt(percentile(total, .95))).append("/").append(fmt(total.maxOrNull() ?: 0.0))
            append(",detectorE2eMs[p50/p95/max]=").append(fmt(percentile(detector, .50))).append("/")
                .append(fmt(percentile(detector, .95))).append("/").append(fmt(detector.maxOrNull() ?: 0.0))
            append(",sourceNextFrameMsAvg=").append(fmt(s.map { it.sourceMs }.average()))
            append(",vulkanPreprocessMs[p50/p95]=").append(fmt(p({ it.stages.prep }, .50))).append("/").append(fmt(p({ it.stages.prep }, .95)))
            append(",htpInputTransferMs[p50/p95]=").append(fmt(p({ it.stages.write }, .50))).append("/").append(fmt(p({ it.stages.write }, .95)))
            append(",htpRunMs[p50/p95]=").append(fmt(p({ it.stages.run }, .50))).append("/").append(fmt(p({ it.stages.run }, .95)))
            append(",htpOutputReadMs[p50/p95]=").append(fmt(p({ it.stages.read }, .50))).append("/").append(fmt(p({ it.stages.read }, .95)))
            append(",decodeMsAvg[score/boxes/nms]=").append(fmt(s.map { it.decode.scores }.average())).append("/")
                .append(fmt(s.map { it.decode.boxes }.average())).append("/").append(fmt(s.map { it.decode.nms }.average()))
            append(",decodeWallMs[p50/p95]=").append(fmt(p({ it.decode.wall }, .50))).append("/").append(fmt(p({ it.decode.wall }, .95)))
            append(",framesWithDetections=").append(s.count { it.detections.isNotEmpty() }).append("/").append(MEASURED)
            append(",detections=").append(s.sumOf { it.detections.size })
            append(",source={").append(profile.sourceTiming).append("}")
            append(",inputType=FastRPC,copiesToHtpInput=1,inputPathFloatArray=false,cpuFallback=false}")
        }
    }

    private fun parseStages(diagnostics: String): Stages? {
        val match = Regex("""Stages ms: prep=([0-9]+(?:\.[0-9]+)?) write=([0-9]+(?:\.[0-9]+)?) run=([0-9]+(?:\.[0-9]+)?) read=([0-9]+(?:\.[0-9]+)?)""").find(diagnostics) ?: return null
        val values = match.groupValues.drop(1).map { it.toDoubleOrNull() ?: return null }
        if (values.size != 4 || values.any { !it.isFinite() || it < 0.0 }) return null
        return Stages(values[0], values[1], values[2], values[3])
    }

    private fun parseDecode(diagnostics: String): Decode? {
        val match = Regex("""Decode ms: scores=([0-9]+(?:\.[0-9]+)?) boxes=([0-9]+(?:\.[0-9]+)?) nms=([0-9]+(?:\.[0-9]+)?) wall=([0-9]+(?:\.[0-9]+)?)""").find(diagnostics) ?: return null
        val values = match.groupValues.drop(1).map { it.toDoubleOrNull() ?: return null }
        if (values.size != 4 || values.any { !it.isFinite() || it < 0.0 }) return null
        return Decode(values[0], values[1], values[2], values[3])
    }

    private fun compare(reference: List<List<Detection>>, candidate: List<List<Detection>>): Agreement {
        require(reference.size == candidate.size) { "A/B frame count mismatch: " + reference.size + " vs " + candidate.size }
        var referenceCount = 0
        var candidateCount = 0
        var matched = 0
        var confidenceDelta = 0.0
        for (frameIndex in reference.indices) {
            val expected = reference[frameIndex]
            val actual = candidate[frameIndex]
            referenceCount += expected.size
            candidateCount += actual.size
            val used = BooleanArray(actual.size)
            for (detection in expected) {
                var bestIndex = -1
                var bestIou = QUALITY_IOU
                for (index in actual.indices) {
                    if (used[index] || actual[index].classId != detection.classId) continue
                    val overlap = iou(detection, actual[index])
                    if (overlap >= bestIou) {
                        bestIou = overlap
                        bestIndex = index
                    }
                }
                if (bestIndex >= 0) {
                    used[bestIndex] = true
                    matched++
                    confidenceDelta += kotlin.math.abs(detection.confidence - actual[bestIndex].confidence)
                }
            }
        }
        return Agreement(
            if (candidateCount == 0) 1.0 else matched.toDouble() / candidateCount,
            if (referenceCount == 0) 1.0 else matched.toDouble() / referenceCount,
            if (matched == 0) 0.0 else confidenceDelta / matched,
            matched, referenceCount, candidateCount,
        )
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

    private fun percentile(values: List<Double>, fraction: Double): Double {
        if (values.isEmpty()) return 0.0
        val sorted = values.sorted()
        return sorted[((sorted.size - 1) * fraction).roundToInt().coerceIn(0, sorted.lastIndex)]
    }

    private fun elapsedMs(startedNs: Long) =
        (SystemClock.elapsedRealtimeNanos() - startedNs) / 1_000_000.0

    private fun fmt(value: Double) = "%.2f".format(Locale.US, value)
}
