package ru.dronegcs.testlab

import android.content.Context
import android.os.Debug
import android.os.PowerManager
import android.os.SystemClock
import ru.dronegcs.ai.backend.litert.Yolo11nLiteRtDetector
import ru.dronegcs.ai.core.InferenceResult
import ru.dronegcs.ai.core.PixelFormat
import kotlin.math.ceil

/**
 * End-to-end baseline using the same persistent production detector as the app.
 * The demo source is the only substituted component. No checksum/hash work is
 * performed in the measured frame loop.
 */
internal object VirtualVideoPipelineTest {
    private const val INPUT_SIZE = 960
    private const val WARMUP_FRAMES = 30
    private const val MEASURED_FRAMES = 60

    fun run(context: Context, shouldStop: () -> Boolean): TestOutcome {
        val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        if (power.currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE) return TestOutcome(TestStatus.SKIP, "Thermal status is SEVERE or higher")
        val source = try { VirtualVideoSource(context) } catch (error: Throwable) {
            return TestOutcome(TestStatus.SKIP, "Demo source unavailable: ${error.message}")
        }
        source.use {
            val detector = Yolo11nLiteRtDetector(context = context, inputSize = INPUT_SIZE, useVulkanPreprocessing = true)
            val initStart = SystemClock.elapsedRealtimeNanos()
            try { detector.initialize() } catch (error: Throwable) {
                detector.close()
                return TestOutcome(TestStatus.FAIL, "Persistent HTP initialization failed: ${error.javaClass.simpleName}: ${error.message}")
            }
            val initMs = (SystemClock.elapsedRealtimeNanos() - initStart) / 1_000_000.0
            val format = PixelFormat.NV21
            val pipelineTimes = ArrayList<Double>(MEASURED_FRAMES)
            val sourceTimes = ArrayList<Double>(MEASURED_FRAMES)
            val preprocessTimes = ArrayList<Double>(MEASURED_FRAMES)
            val inferenceTimes = ArrayList<Double>(MEASURED_FRAMES)
            val cpuTimes = ArrayList<Double>(MEASURED_FRAMES)
            val stageTotals = DoubleArray(6)
            var stageSamples = 0
            var totalDetections = 0
            var busDetections = 0
            var personDetections = 0
            var framesWithDetections = 0
            var frameIndex = 0
            val thermalStart = power.currentThermalStatus
            val perfStart = cpuFrequencySnapshot()
            try {
                repeat(WARMUP_FRAMES) {
                    if (shouldStop()) return TestOutcome(TestStatus.SKIP, "Stopped during warm-up")
                    runFrame(source, detector, frameIndex++, format, null)
                }
                repeat(MEASURED_FRAMES) { measuredIndex ->
                    if (shouldStop()) return TestOutcome(TestStatus.SKIP, "Stopped after $measuredIndex measured frames")
                    val metrics = FrameMetrics()
                    val result = runFrame(source, detector, frameIndex++, format, metrics)
                    sourceTimes += metrics.sourceMs
                    pipelineTimes += metrics.pipelineMs
                    preprocessTimes += metrics.preprocessMs
                    inferenceTimes += metrics.inferenceMs
                    cpuTimes += metrics.cpuMs
                    totalDetections += result.detections.size
                    busDetections += result.detections.count { it.classId == 5 }
                    personDetections += result.detections.count { it.classId == 0 }
                    if (result.detections.isNotEmpty()) framesWithDetections++
                    val parsedStages = parseStages(result.diagnostics.orEmpty())
                        ?: return TestOutcome(TestStatus.FAIL, "Missing or malformed production stage timings at frame=$measuredIndex; diagnostics=${result.diagnostics}")
                    for (i in parsedStages.indices) stageTotals[i] += parsedStages[i]
                    stageSamples++
                    if (!result.diagnostics.orEmpty().contains("Preprocess backend: Vulkan")) return TestOutcome(TestStatus.FAIL, "Production detector did not select Vulkan at frame=$measuredIndex")
                    if (result.detections.any {
                        !it.confidence.isFinite() || it.confidence !in 0f..1f ||
                        !it.box.left.isFinite() || !it.box.top.isFinite() || !it.box.right.isFinite() || !it.box.bottom.isFinite() ||
                        it.box.left < 0f || it.box.top < 0f || it.box.right > 1f || it.box.bottom > 1f ||
                        it.box.right <= it.box.left || it.box.bottom <= it.box.top
                    }) return TestOutcome(TestStatus.FAIL, "Invalid decoded detection at frame=$measuredIndex")
                }
            } catch (error: Throwable) {
                return TestOutcome(TestStatus.FAIL, "Frame pipeline failed: ${error.javaClass.simpleName}: ${error.message}")
            } finally { detector.close() }

            val thermalEnd = power.currentThermalStatus
            if (stageSamples != MEASURED_FRAMES || stageTotals[2] <= 0.0 || stageTotals[4] + stageTotals[5] <= 0.0) {
                return TestOutcome(TestStatus.FAIL, "Incomplete stage instrumentation: samples=$stageSamples/${MEASURED_FRAMES}; htpRunTotalMs=${stageTotals[2]}; decodeNmsTotalMs=${stageTotals[4] + stageTotals[5]}")
            }
            val frames = pipelineTimes.size.coerceAtLeast(1)
            val avgStages = stageTotals.map { it / frames }
            val p95 = percentile(pipelineTimes, .95)
            val summary = buildString {
                append("source=synthetic photographic demo stream 1920x1080; format=NV21; input=${INPUT_SIZE}x$INPUT_SIZE; backend=Vulkan; ")
                append("persistent LiteRT Qualcomm HTP; path=Vulkan→FloatArray→TensorBuffer baseline; reducedCopy=false; warmup=$WARMUP_FRAMES; measured=${pipelineTimes.size}; modelInitMs=${fmt(initMs)}; ")
                append("sourceFrameMs[p50/p95]=${fmt(percentile(sourceTimes, .50))}/${fmt(percentile(sourceTimes, .95))}; ")
                append("pipelineMs[p50/p95/max]=${fmt(percentile(pipelineTimes, .50))}/${fmt(p95)}/${fmt(pipelineTimes.maxOrNull() ?: 0.0)}; ")
                append("preprocessMs[p50/p95]=${fmt(percentile(preprocessTimes, .50))}/${fmt(percentile(preprocessTimes, .95))}; ")
                append("inference+decodeMs[p50/p95]=${fmt(percentile(inferenceTimes, .50))}/${fmt(percentile(inferenceTimes, .95))}; cpuMs/frame=${fmt(cpuTimes.average())}; ")
                append("stageAvgMs[prep/transfer/HTP/read/decodeWithoutNMS/NMS]=${avgStages.joinToString("/") { fmt(it) }}; ")
                append("detections=$totalDetections framesWithDetections=$framesWithDetections bus=$busDetections person=$personDetections; ")
                append("thermal=${thermalLabel(thermalStart)}→${thermalLabel(thermalEnd)}; cpuFreqKHz(start/end)=$perfStart/${cpuFrequencySnapshot()}; pipelineP95Target50ms=${if (p95 <= 50.0) "UNDER_50MS_PIPELINE_ONLY_NOT_END_TO_END" else "NOT_MET"}")
            }
            if (pipelineTimes.size != MEASURED_FRAMES) return TestOutcome(TestStatus.FAIL, "Incomplete measured run: ${pipelineTimes.size}/$MEASURED_FRAMES; $summary")
            if (totalDetections == 0 || busDetections == 0 || personDetections == 0) return TestOutcome(TestStatus.FAIL, "Expected bus and person detections were not both produced; $summary")
            return TestOutcome(TestStatus.PASS, summary)
        }
    }

    private class FrameMetrics {
        var sourceMs = 0.0; var preprocessMs = 0.0; var inferenceMs = 0.0; var pipelineMs = 0.0; var cpuMs = 0.0
    }

    private fun runFrame(source: VirtualVideoSource, detector: Yolo11nLiteRtDetector, index: Int, format: PixelFormat, metrics: FrameMetrics?): InferenceResult {
        val sourceStart = SystemClock.elapsedRealtimeNanos()
        val frame = source.frame(index, format)
        val sourceMs = (SystemClock.elapsedRealtimeNanos() - sourceStart) / 1_000_000.0
        val cpuStart = Debug.threadCpuTimeNanos()
        val pipelineStart = SystemClock.elapsedRealtimeNanos()
        try {
            val prepStart = SystemClock.elapsedRealtimeNanos()
            val prepared = detector.preprocess(frame) ?: throw IllegalStateException("Detector staging slot unavailable")
            val preprocessMs = (SystemClock.elapsedRealtimeNanos() - prepStart) / 1_000_000.0
            try {
                val inferenceStart = SystemClock.elapsedRealtimeNanos()
                val result = detector.detectPrepared(prepared)
                val inferenceMs = (SystemClock.elapsedRealtimeNanos() - inferenceStart) / 1_000_000.0
                if (metrics != null) {
                    metrics.sourceMs = sourceMs; metrics.preprocessMs = preprocessMs; metrics.inferenceMs = inferenceMs
                    metrics.pipelineMs = (SystemClock.elapsedRealtimeNanos() - pipelineStart) / 1_000_000.0
                    metrics.cpuMs = (Debug.threadCpuTimeNanos() - cpuStart) / 1_000_000.0
                }
                return result
            } finally { prepared.close() }
        } finally { frame.close() }
    }

    private fun parseStages(diagnostics: String): DoubleArray? {
        val stageMatch = Regex("Stages ms: prep=([0-9]+(?:\\.[0-9]+)?) write=([0-9]+(?:\\.[0-9]+)?) run=([0-9]+(?:\\.[0-9]+)?) read=([0-9]+(?:\\.[0-9]+)?) decode=([0-9]+(?:\\.[0-9]+)?)").find(diagnostics) ?: return null
        val decodeMatch = Regex("Decode ms: scores=([0-9]+(?:\\.[0-9]+)?) boxes=([0-9]+(?:\\.[0-9]+)?) nms=([0-9]+(?:\\.[0-9]+)?) candidates=([0-9]+)/([0-9]+)").find(diagnostics) ?: return null
        val stage = (1..5).map { stageMatch.groupValues[it].toDoubleOrNull() ?: return null }
        val scores = decodeMatch.groupValues[1].toDoubleOrNull() ?: return null
        val boxes = decodeMatch.groupValues[2].toDoubleOrNull() ?: return null
        val nms = decodeMatch.groupValues[3].toDoubleOrNull() ?: return null
        val above = decodeMatch.groupValues[4].toIntOrNull() ?: return null
        val scanned = decodeMatch.groupValues[5].toIntOrNull() ?: return null
        val all = stage + listOf(scores, boxes, nms)
        if (all.any { !it.isFinite() || it < 0.0 } || stage[2] <= 0.0 ||
            (scores + boxes + nms) <= 0.0 || scanned <= 0 || above !in 0..scanned) return null
        // Kotlin decoder's decode stage includes score scan, box mapping and NMS.
        val decodeTotal = stage[4]
        val componentTotal = scores + boxes + nms
        if (kotlin.math.abs(decodeTotal - componentTotal) > maxOf(0.25, decodeTotal * 0.20)) return null
        return doubleArrayOf(stage[0], stage[1], stage[2], stage[3], scores + boxes, nms)
    }

    private fun percentile(values: List<Double>, quantile: Double): Double {
        if (values.isEmpty()) return 0.0
        val sorted = values.sorted()
        return sorted[ceil((sorted.size - 1) * quantile).toInt().coerceIn(0, sorted.lastIndex)]
    }
    private fun fmt(value: Double) = "%.2f".format(java.util.Locale.US, value)
    private fun cpuFrequencySnapshot() = listOf(0, 3, 6, 7).joinToString(",") { cpu ->
        val path = "/sys/devices/system/cpu/cpu$cpu/cpufreq/scaling_cur_freq"
        "$cpu:${runCatching { java.io.File(path).readText().trim() }.getOrDefault("na")}"
    }
    private fun thermalLabel(status: Int) = when (status) {
        0 -> "NONE"; 1 -> "LIGHT"; 2 -> "MODERATE"; 3 -> "SEVERE"
        4 -> "CRITICAL"; 5 -> "EMERGENCY"; 6 -> "SHUTDOWN"
        else -> "UNKNOWN($status)"
    }
}
