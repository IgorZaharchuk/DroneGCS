package ru.dronegcs.testlab

import android.content.Context
import android.os.SystemClock
import ru.dronegcs.ai.backend.litert.Yolo11nReducedCopyDetector
import ru.dronegcs.ai.core.PixelFormat
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Runs the exact production reduced-copy detector against deterministic NV21 frames.
 * This keeps the Lab and UVC application on the same detector/session/decoder code.
 */
internal object ReducedCopyE2eTest {
    private const val WARMUP = 30
    private const val MEASURED = 60

    private data class Stages(
        val prep: Double,
        val write: Double,
        val run: Double,
        val read: Double,
    )

    private data class Decode(
        val scores: Double,
        val boxes: Double,
        val nms: Double,
        val wall: Double,
    )

    fun run(context: Context, shouldStop: () -> Boolean): TestOutcome {
        val detector = Yolo11nReducedCopyDetector(context, inputSize = 960)
        val source = VirtualVideoSource(context)
        val e2e = ArrayList<Double>(MEASURED)
        val sourceMs = ArrayList<Double>(MEASURED)
        val nativeStages = ArrayList<Stages>(MEASURED)
        var decodeScores = 0.0
        var decodeBoxes = 0.0
        var decodeNms = 0.0
        var decodeWall = 0.0
        var framesWithDetections = 0
        var detections = 0
        var completed = 0
        var modelInit = "not reported"

        try {
            detector.initialize()
            for (index in 0 until WARMUP + MEASURED) {
                if (shouldStop()) {
                    return TestOutcome(TestStatus.SKIP, "Stopped after $completed measured frames")
                }

                val sourceStart = SystemClock.elapsedRealtimeNanos()
                val frame = source.frame(index, PixelFormat.NV21)
                val sourceDuration = elapsedMs(sourceStart)
                try {
                    val plane = frame.planes.single()
                    check(frame.pixelFormat == PixelFormat.NV21 && plane.buffer.isDirect) {
                        "Test input must be a direct NV21 buffer"
                    }

                    val inferenceStart = SystemClock.elapsedRealtimeNanos()
                    val result = detector.detect(frame)
                    val inferenceDuration = elapsedMs(inferenceStart)
                    val diagnostics = result.diagnostics.orEmpty()
                    check(diagnostics.contains("nonCpuFullyAccelerated=yes") &&
                        diagnostics.contains("sharedInputAddressMatch=yes") &&
                        diagnostics.contains("sharedInputFdValid=yes") &&
                        diagnostics.contains("copiesToHtpInput=1") &&
                        diagnostics.contains("inputPathFloatArray=false") &&
                        diagnostics.contains("cpuFallback=false")
                    ) { "Production detector did not prove the reduced-copy HTP contract: $diagnostics" }

                    if (modelInit == "not reported") {
                        modelInit = diagnostics.lineSequence()
                            .firstOrNull { it.startsWith("HTP session: ") }
                            ?.removePrefix("HTP session: ")
                            ?: error("Missing HTP session diagnostics")
                        check(modelInit.contains("outputElements=1587600")) {
                            "Unexpected YOLO11n output contract: $modelInit"
                        }
                    }

                    val stages = parseStages(diagnostics)
                        ?: error("Missing native stage timings: $diagnostics")
                    val decode = parseDecode(diagnostics)
                        ?: error("Missing production decoder timings: $diagnostics")

                    if (index >= WARMUP) {
                        e2e += inferenceDuration
                        sourceMs += sourceDuration
                        nativeStages += stages
                        completed++
                        if (result.detections.isNotEmpty()) framesWithDetections++
                        detections += result.detections.size
                        decodeScores += decode.scores
                        decodeBoxes += decode.boxes
                        decodeNms += decode.nms
                        decodeWall += decode.wall
                    }
                } finally {
                    frame.close()
                }
            }

            check(completed == MEASURED) { "Incomplete measured run: $completed/$MEASURED" }
            check(framesWithDetections > 0) { "YOLO produced no detections in measured frames" }

            val report = buildString {
                append("path=NV21->VulkanCHWFP32->oneMemcpy->LiteRT-FastRPC/DmaBuf->QualcommHTP->production-YOLO-decode+NMS; ")
                append("input=960x960; source=1920x1080 NV21 synthetic; warmup=$WARMUP; measured=$completed; ")
                append("modelInit={$modelInit}; ")
                append("e2eMs[p50/p95/max]=${fmt(p(e2e, .50))}/${fmt(p(e2e, .95))}/${fmt(e2e.maxOrNull() ?: 0.0)}; ")
                append("sourceGenerationMs[p50/p95]=${fmt(p(sourceMs, .50))}/${fmt(p(sourceMs, .95))}; ")
                append("vulkanPreprocessMs[p50/p95]=${fmt(p(nativeStages.map { it.prep }, .50))}/${fmt(p(nativeStages.map { it.prep }, .95))}; ")
                append("htpInputTransferMs[p50/p95]=${fmt(p(nativeStages.map { it.write }, .50))}/${fmt(p(nativeStages.map { it.write }, .95))}; ")
                append("htpRunMs[p50/p95]=${fmt(p(nativeStages.map { it.run }, .50))}/${fmt(p(nativeStages.map { it.run }, .95))}; ")
                append("htpOutputReadMs[p50/p95]=${fmt(p(nativeStages.map { it.read }, .50))}/${fmt(p(nativeStages.map { it.read }, .95))}; ")
                append("decodeMsAvg[score/boxes/nms]=${fmt(decodeScores / completed)}/${fmt(decodeBoxes / completed)}/${fmt(decodeNms / completed)}; ")
                append("decodeWallMsAvg=${fmt(decodeWall / completed)}; framesWithDetections=$framesWithDetections/$completed; ")
                append("detections=$detections; copiesToHtpInput=1; inputPathFloatArray=false; cpuFallback=false")
            }
            return TestOutcome(TestStatus.PASS, report)
        } catch (error: Throwable) {
            return TestOutcome(TestStatus.FAIL, "${error.javaClass.simpleName}: ${error.message}")
        } finally {
            source.close()
            detector.close()
        }
    }

    private fun parseStages(diagnostics: String): Stages? {
        val match = Regex(
            """Stages ms: prep=([0-9]+(?:\\.[0-9]+)?) write=([0-9]+(?:\\.[0-9]+)?) run=([0-9]+(?:\\.[0-9]+)?) read=([0-9]+(?:\\.[0-9]+)?)"""
        ).find(diagnostics) ?: return null
        val values = match.groupValues.drop(1).map { it.toDoubleOrNull() ?: return null }
        if (values.size != 4 || values.any { !it.isFinite() || it <= 0.0 }) return null
        return Stages(values[0], values[1], values[2], values[3])
    }

    private fun parseDecode(diagnostics: String): Decode? {
        val match = Regex(
            """Decode ms: scores=([0-9]+(?:\\.[0-9]+)?) boxes=([0-9]+(?:\\.[0-9]+)?) nms=([0-9]+(?:\\.[0-9]+)?) wall=([0-9]+(?:\\.[0-9]+)?)"""
        ).find(diagnostics) ?: return null
        val values = match.groupValues.drop(1).map { it.toDoubleOrNull() ?: return null }
        if (values.size != 4 || values.any { !it.isFinite() || it < 0.0 }) return null
        return Decode(values[0], values[1], values[2], values[3])
    }

    private fun elapsedMs(start: Long) =
        (SystemClock.elapsedRealtimeNanos() - start) / 1_000_000.0

    private fun p(values: List<Double>, fraction: Double): Double {
        if (values.isEmpty()) return 0.0
        val sorted = values.sorted()
        return sorted[((sorted.size - 1) * fraction).roundToInt().coerceIn(0, sorted.lastIndex)]
    }

    private fun fmt(value: Double) = "%.2f".format(Locale.US, value)
}
