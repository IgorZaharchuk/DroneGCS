package ru.dronegcs.testlab

import android.content.Context
import android.os.SystemClock
import ru.dronegcs.ai.backend.litert.Yolo11nReducedCopyDetector
import ru.dronegcs.ai.core.PixelFormat
import java.util.Locale
import kotlin.math.roundToInt

/** Runs the production reduced-copy detector on the same recorded people/vehicles clip. */
internal object ReducedCopyE2eTest {
    private const val WARMUP = 30
    private const val MEASURED = 960 // Covers approximately the full 30 s, 33 FPS release clip
    private const val PROGRESS_INTERVAL = 10

    private data class Stages(val prep: Double, val write: Double, val run: Double, val read: Double)
    private data class Decode(val scores: Double, val boxes: Double, val nms: Double, val wall: Double)

    fun run(context: Context, shouldStop: () -> Boolean): TestOutcome {
        val detector = Yolo11nReducedCopyDetector(context, inputSize = 960)
        var source: VirtualVideoSource? = null
        val e2e = ArrayList<Double>(MEASURED)
        val nativeStages = ArrayList<Stages>(MEASURED)
        var decodeScores = 0.0
        var decodeBoxes = 0.0
        var decodeNms = 0.0
        var decodeWall = 0.0
        var framesWithDetections = 0
        var detections = 0
        var completed = 0
        var modelInit = "not reported"
        var modelInitWallMs = 0.0
        var decodedFrameSize = "not reported"

        try {
            TestLabProgress.report("Подготовка видео", "Открытие Testvideo и декодера", 0, 1)
            val activeSource = VirtualVideoSource(context)
            source = activeSource

            TestLabProgress.report("Инициализация HTP", "Загрузка модели и создание Qualcomm HTP-сессии; компиляция может занять время", 0, 1)
            val initStart = SystemClock.elapsedRealtimeNanos()
            detector.initialize()
            modelInitWallMs = elapsedMs(initStart)
            TestLabProgress.report("Прогрев HTP", "Инициализация завершена за ${fmt(modelInitWallMs)} мс", 0, 1)

            for (index in 0 until WARMUP + MEASURED) {
                if (shouldStop()) {
                    return TestOutcome(TestStatus.SKIP, "Stopped after $completed measured frames")
                }
                if (index % PROGRESS_INTERVAL == 0) {
                    val phase = if (index < WARMUP) "Прогрев" else "Измерение"
                    val measuredDone = (index - WARMUP).coerceIn(0, MEASURED)
                    TestLabProgress.report(
                        "Reduced-copy E2E",
                        "$phase · кадр ${index + 1}/${WARMUP + MEASURED}",
                        0,
                        1,
                        index,
                        WARMUP + MEASURED,
                    )
                }
                if (index == WARMUP) activeSource.resetTimingStats()
                val frame = activeSource.nextFrame()
                try {
                    check(frame.pixelFormat == PixelFormat.NV21 && frame.planes.single().buffer.isDirect) {
                        "Test input must be a direct NV21 buffer"
                    }
                    if (decodedFrameSize == "not reported") {
                        decodedFrameSize = "${frame.width}x${frame.height}"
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
                    ) { "Reduced-copy HTP contract not proven: $diagnostics" }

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

            TestLabProgress.report("Формирование отчёта", "Обработано $completed измерительных кадров", 0, 1, WARMUP + MEASURED, WARMUP + MEASURED)
            check(completed == MEASURED) { "Incomplete measured run: $completed/$MEASURED" }
            check(framesWithDetections > 0) { "YOLO produced no detections in measured clip frames" }

            val report = buildString {
                append("path=release-MP4->MediaCodec->NV21-direct->VulkanCHWFP32->oneMemcpy->LiteRT-HTP->YOLO-decode+NMS; ")
                append("source=Testvideo-v1; sourceResolution=${activeSource.sourceWidth}x${activeSource.sourceHeight}; decodedFrame=$decodedFrameSize; ")
                append("warmup=$WARMUP; measured=$completed; decodedFrames=${activeSource.decodedFrames}; ")
                append("modelInitWallMs=${fmt(modelInitWallMs)}; modelInit={$modelInit}; ")
                val sourceFrames = activeSource.timedFrameCount.coerceAtLeast(1L)
                val sourceTotalMs = activeSource.nextFrameWallNs / 1_000_000.0
                val conversionMs = activeSource.conversionWallNs / 1_000_000.0
                append("sourceNextFrameMsAvg=${fmt(sourceTotalMs / sourceFrames)}; ")
                append("yuvToNv21MsAvg=${fmt(conversionMs / sourceFrames)}; ")
                append("sourceDecodeWaitMsAvg=${fmt(((sourceTotalMs - conversionMs).coerceAtLeast(0.0)) / sourceFrames)}; ")
                append("sourceTimingFrames=${activeSource.timedFrameCount}; ")
                append("e2eMs[p50/p95/max]=${fmt(p(e2e, .50))}/${fmt(p(e2e, .95))}/${fmt(e2e.maxOrNull() ?: 0.0)}; ")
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
            val stack = error.stackTraceToString().take(12_000)
            return if (shouldStop()) {
                TestOutcome(
                    TestStatus.SKIP,
                    "Stop requested; operation ended with ${error.javaClass.simpleName}: ${error.message}\n$stack",
                )
            } else {
                TestOutcome(
                    TestStatus.FAIL,
                    "${error.javaClass.simpleName}: ${error.message}\n$stack",
                )
            }
        } finally {
            source?.close()
            detector.close()
        }
    }

    private fun parseStages(diagnostics: String): Stages? {
        val match = Regex(
            """Stages ms: prep=([0-9]+(?:\.[0-9]+)?) write=([0-9]+(?:\.[0-9]+)?) run=([0-9]+(?:\.[0-9]+)?) read=([0-9]+(?:\.[0-9]+)?)"""
        ).find(diagnostics) ?: return null
        val values = match.groupValues.drop(1).map { it.toDoubleOrNull() ?: return null }
        if (values.size != 4 || values.any { !it.isFinite() || it <= 0.0 }) return null
        return Stages(values[0], values[1], values[2], values[3])
    }

    private fun parseDecode(diagnostics: String): Decode? {
        val match = Regex(
            """Decode ms: scores=([0-9]+(?:\.[0-9]+)?) boxes=([0-9]+(?:\.[0-9]+)?) nms=([0-9]+(?:\.[0-9]+)?) wall=([0-9]+(?:\.[0-9]+)?)"""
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
