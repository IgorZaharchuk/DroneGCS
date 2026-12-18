package ru.dronegcs.testlab

import android.content.Context
import android.os.SystemClock
import ru.dronegcs.ai.backend.litert.Yolo11nReducedCopyDetector
import ru.dronegcs.ai.backend.ncnn.NcnnVulkanRuntime
import ru.dronegcs.ai.preprocess.YuvLetterboxPreprocessor
import ru.dronegcs.ai.yolo.YoloDecoder
import ru.dronegcs.ai.yolo.YoloDecoderConfig
import ru.dronegcs.ai.yolo.YoloOutputLayout
import ru.dronegcs.ai.yolo.YoloOutputTensor
import ru.dronegcs.ai.yolo.YoloScoreActivation
import ru.dronegcs.ai.yolo.YoloScoreFormat
import ru.dronegcs.ai.yolo.YoloBoxFormat
import ru.dronegcs.ai.yolo.YoloCoordinateUnits
import ru.dronegcs.ai.core.Detection
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

/** Full Adreno Vulkan YOLO11n inference qualification against production HTP BURST. */
internal object NcnnVulkanBenchmark {
    private const val INPUT_SIZE = 960
    private const val CANDIDATES = 18900
    private const val WARMUP = 30
    private const val MEASURED = 300

    fun run(context: Context, shouldStop: () -> Boolean): TestOutcome {
        val root = RootCoreTelemetry(context)
        val rootSnapshot = AtomicReference<String?>(null)
        root.start { _, snapshot -> if (snapshot != null) rootSnapshot.set(snapshot) }
        try {
            val reference = runHtpReference(context, shouldStop) ?: return TestOutcome(TestStatus.SKIP, "HTP reference pass stopped")
            val runtime = NcnnVulkanRuntime()
            val source = VirtualVideoSource(context)
            val preprocessor = YuvLetterboxPreprocessor(preferVulkan = true)
            val input = FloatArray(3 * INPUT_SIZE * INPUT_SIZE)
            val decoder = YoloDecoder(
                YoloDecoderConfig(
                    classCount = 80,
                    classNames = ru.dronegcs.ai.backend.litert.Yolo11CocoLabels.names,
                    outputLayout = YoloOutputLayout.CHANNELS_FIRST,
                    boxFormat = YoloBoxFormat.CENTER_XY_WIDTH_HEIGHT,
                    scoreFormat = YoloScoreFormat.CLASS_SCORES_ONLY,
                    scoreActivation = YoloScoreActivation.NONE,
                    // NCNN YOLO11 exports raw xywh in 960x960 model-canvas pixels; unlike LiteRT export it is not normalized.\n                    coordinateUnits = YoloCoordinateUnits.MODEL_PIXELS,
                    confidenceThreshold = 0.25f,
                    iouThreshold = 0.45f,
                    maxDetections = 100,
                    classAwareNms = true,
                )
            )
            val samples = ArrayList<Double>(MEASURED)
            val preprocessSamples = ArrayList<Double>(MEASURED)
            val inferenceSamples = ArrayList<Double>(MEASURED)
            val decodeSamples = ArrayList<Double>(MEASURED)
            val detections = ArrayList<List<Detection>>(MEASURED)
            val cpu = ArrayList<Double>()
            val gpu = ArrayList<Double>()
            val htp = ArrayList<Double>()
            val thermal = ArrayList<String>()
            val temperatures = ArrayList<Double>()
            val telemetry = DeviceTelemetry(context)
            try {
                val initStarted = SystemClock.elapsedRealtimeNanos()
                val status = runtime.initialize(context.assets)
                val initMs = elapsedMs(initStarted)
                check(status.contains("device=Adreno") && status.contains("nonVulkanLayers=0")) {
                    "Expected Adreno GPU and Vulkan-only graph; got: $status"
                }
                for (index in 0 until WARMUP + MEASURED) {
                    if (shouldStop()) return TestOutcome(TestStatus.SKIP, "NCNN Vulkan stopped at frame $index")
                    val frame = source.nextFrame()
                    try {
                        val started = SystemClock.elapsedRealtimeNanos()
                        val prepStart = SystemClock.elapsedRealtimeNanos()
                        val letterboxed = preprocessor.process(frame, INPUT_SIZE, INPUT_SIZE, input)
                        val prepMs = elapsedMs(prepStart)
                        check(preprocessor.lastBackend == "Vulkan") {
                            "Vulkan preprocessing unavailable; actual=${preprocessor.lastBackend}"
                        }
                        val inferenceStart = SystemClock.elapsedRealtimeNanos()
                        val raw = runtime.run(input)
                        val inferenceMs = elapsedMs(inferenceStart)
                        val decodeStart = SystemClock.elapsedRealtimeNanos()
                        val decoded = decoder.decodeProfiled(
                            YoloOutputTensor(intArrayOf(1, 84, CANDIDATES), raw),
                            letterboxed.transform,
                        )
                        val decodeMs = elapsedMs(decodeStart)
                        val wallMs = elapsedMs(started)
                        if (index >= WARMUP) {
                            samples += wallMs
                            preprocessSamples += prepMs
                            inferenceSamples += inferenceMs
                            decodeSamples += decodeMs
                            detections += decoded.detections
                        }
                        if (index >= WARMUP && index % 10 == 0) {
                            val snapshot = telemetry.render(rootSnapshot.get())
                            Regex("""CPU app\s+([0-9]+(?:\.[0-9]+)?)%""").find(snapshot)
                                ?.groupValues?.get(1)?.toDoubleOrNull()?.let(cpu::add)
                            Regex("""GPU\s+([0-9]+(?:\.[0-9]+)?)%""").find(snapshot)
                                ?.groupValues?.get(1)?.toDoubleOrNull()?.let(gpu::add)
                            Regex("""NPU/HTP\s+([0-9]+(?:\.[0-9]+)?)%""").find(snapshot)
                                ?.groupValues?.get(1)?.toDoubleOrNull()?.let(htp::add)
                            Regex("""ТЕПЛОВОЙ РЕЖИМ\s+([A-Z_]+)""").find(snapshot)
                                ?.groupValues?.get(1)?.let(thermal::add)
                            Regex("""SoC\s+(-?[0-9]+(?:\.[0-9]+)?)°C""").find(snapshot)
                                ?.groupValues?.get(1)?.toDoubleOrNull()?.let(temperatures::add)
                        }
                    } finally {
                        frame.close()
                    }
                }
                check(samples.size == MEASURED) { "NCNN incomplete: ${samples.size}/$MEASURED" }
                val parity = agreement(reference, detections)
                val passed = parity.first >= 99.0 && parity.second >= 99.0
                val runStatus = runtime.status()
                return TestOutcome(
                    if (passed) TestStatus.PASS else TestStatus.FAIL,
                    buildString {
                        append(status).append("; initMs=").append(fmt(initMs)).append("; ")
                        append("path=NV21->Vulkan-CHW-FP32->NCNN-Adreno-Vulkan->readback->YOLO-decode-NMS; ")
                        append("reference=production-HTP-BURST; input=960; warmup=$WARMUP; measured=$MEASURED; ")
                        append("e2e[p50/p95/max]=").append(fmt(p(samples,.50))).append("/")
                            .append(fmt(p(samples,.95))).append("/").append(fmt(samples.maxOrNull() ?: Double.NaN))
                        append("; preprocess[p50/p95]=").append(fmt(p(preprocessSamples,.50))).append("/")
                            .append(fmt(p(preprocessSamples,.95)))
                        append("; ncnnVulkanInference[p50/p95]=").append(fmt(p(inferenceSamples,.50))).append("/")
                            .append(fmt(p(inferenceSamples,.95)))
                        append("; decodeNms[p50/p95]=").append(fmt(p(decodeSamples,.50))).append("/")
                            .append(fmt(p(decodeSamples,.95)))
                        append("; detectionPrecision=").append(fmt(parity.first))
                        append("; detectionRecall=").append(fmt(parity.second))
                        append("; qualityGate99Percent=").append(passed)
                        append("; cpuAppAvgMax=").append(avg(cpu)).append("/")
                            .append(fmt(cpu.maxOrNull() ?: Double.NaN))
                        append("; gpuUtilAvg=").append(avg(gpu)).append("; htpUtilAvg=").append(avg(htp))
                        append("; socTempAvgMaxC=").append(avg(temperatures)).append("/")
                            .append(fmt(temperatures.maxOrNull() ?: Double.NaN))
                        append("; thermalStartEnd=").append(thermal.firstOrNull() ?: "N/A").append("/")
                            .append(thermal.lastOrNull() ?: "N/A")
                        append("; energyPerFrame=N/A (no validated battery discharge measurement)")
                        append("; runtime=").append(runStatus)
                    },
                )
            } finally {
                source.close()
                runtime.close()
            }
        } finally {
            root.close()
        }
    }

    private fun runHtpReference(context: Context, shouldStop: () -> Boolean): List<List<Detection>>? {
        val detector = Yolo11nReducedCopyDetector(context, inputSize = INPUT_SIZE, htpVtcmSizeMb = 0)
        val source = VirtualVideoSource(context)
        val output = ArrayList<List<Detection>>(MEASURED)
        try {
            detector.initialize()
            for (index in 0 until WARMUP + MEASURED) {
                if (shouldStop()) return null
                val frame = source.nextFrame()
                try {
                    val result = detector.detect(frame)
                    if (index >= WARMUP) output += result.detections
                } finally {
                    frame.close()
                }
            }
            return output
        } finally {
            source.close()
            detector.close()
        }
    }

    private fun agreement(reference: List<List<Detection>>, candidate: List<List<Detection>>): Pair<Double, Double> {
        var matched = 0
        var refTotal = 0
        var candidateTotal = 0
        for (i in reference.indices) {
            val a = reference[i]
            val b = candidate.getOrNull(i).orEmpty()
            refTotal += a.size
            candidateTotal += b.size
            val used = BooleanArray(b.size)
            for (det in a) {
                val match = b.indices.filter { !used[it] && b[it].classId == det.classId }
                    .maxByOrNull { iou(det, b[it]) }
                if (match != null && iou(det, b[match]) >= 0.5f) { used[match] = true; matched++ }
            }
        }
        return (if (candidateTotal == 0) 0.0 else matched * 100.0 / candidateTotal) to
            (if (refTotal == 0) 0.0 else matched * 100.0 / refTotal)
    }

    private fun iou(a: Detection, b: Detection): Float {
        val left=maxOf(a.box.left,b.box.left); val top=maxOf(a.box.top,b.box.top)
        val right=minOf(a.box.right,b.box.right); val bottom=minOf(a.box.bottom,b.box.bottom)
        val intersection=maxOf(0f,right-left)*maxOf(0f,bottom-top)
        val union=(a.box.right-a.box.left)*(a.box.bottom-a.box.top)+
            (b.box.right-b.box.left)*(b.box.bottom-b.box.top)-intersection
        return if(union<=0f) 0f else intersection/union
    }
    private fun p(v:List<Double>,f:Double):Double { if(v.isEmpty())return Double.NaN; val s=v.sorted(); return s[((s.size-1)*f).roundToInt().coerceIn(0,s.lastIndex)] }
    private fun avg(v:List<Double>)=if(v.isEmpty())"N/A" else fmt(v.average())
    private fun fmt(v:Double)=if(v.isFinite())"%.2f".format(Locale.US,v) else "N/A"
    private fun elapsedMs(start:Long)=(SystemClock.elapsedRealtimeNanos()-start)/1_000_000.0
}
