package ru.dronegcs.testlab

import android.content.Context
import android.os.SystemClock
import ru.dronegcs.ai.backend.litert.Yolo11nReducedCopyDetector
import ru.dronegcs.ai.core.Detection
import ru.dronegcs.ai.core.PixelFormat
import java.util.Locale
import kotlin.math.roundToInt
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject

/**
 * Compares BURST and VTCM-8 through the exact production FastRPC one-copy path.
 * Each profile gets a fresh detector/session and a fresh pass over the same clip.
 */
internal object HtpProductionProfileBenchmark {
    private const val WARMUP = 30
    private const val MEASURED = 300
    private const val TELEMETRY_EVERY = 10

    private data class ProfileResult(
        val id: String,
        val samples: List<Double>,
        val prep: List<Double>,
        val transfer: List<Double>,
        val inference: List<Double>,
        val readback: List<Double>,
        val detections: List<List<Detection>>,
        val cpu: List<Double>,
        val thermal: List<String>,
        val gpu: List<Double>,
        val htp: List<Double>,
        val cpuTemp: List<Double>,
        val gpuTemp: List<Double>,
        val socTemp: List<Double>,
        val frequencies: List<String>,
        val initMs: Double,
    )

    fun run(context: Context, shouldStop: () -> Boolean): TestOutcome {
        val results = ArrayList<ProfileResult>(2)
        val rootTelemetry = RootCoreTelemetry(context)
        val rootSnapshot = AtomicReference<String?>(null)
        rootTelemetry.start { _, snapshot -> if (snapshot != null) rootSnapshot.set(snapshot) }
        try {
        for ((profileIndex, vtcm) in listOf(0, 8).withIndex()) {
            if (shouldStop()) return TestOutcome(TestStatus.SKIP, "Stopped before profile $vtcm")
            val id = if (vtcm == 0) "BURST" else "VTCM-8"
            val detector = Yolo11nReducedCopyDetector(context, inputSize = 960, htpVtcmSizeMb = vtcm)
            val source = VirtualVideoSource(context)
            val samples = ArrayList<Double>(MEASURED)
            val prep = ArrayList<Double>(MEASURED)
            val transfer = ArrayList<Double>(MEASURED)
            val inference = ArrayList<Double>(MEASURED)
            val readback = ArrayList<Double>(MEASURED)
            val detections = ArrayList<List<Detection>>(MEASURED)
            val cpu = ArrayList<Double>()
            val thermal = ArrayList<String>()
            val gpu = ArrayList<Double>()
            val htp = ArrayList<Double>()
            val telemetry = DeviceTelemetry(context)
            val cpuTemp = ArrayList<Double>()
            val gpuTemp = ArrayList<Double>()
            val socTemp = ArrayList<Double>()
            val frequencies = ArrayList<String>()
            var initMs = 0.0
            try {
                TestLabProgress.report("Компиляция HTP", "$id · production FastRPC one-copy", profileIndex, 2)
                val initStarted = SystemClock.elapsedRealtimeNanos()
                detector.initialize()
                initMs = elapsedMs(initStarted)
                TestLabProgress.report("Прогрев HTP", "$id · $WARMUP кадров", profileIndex, 2)
                for (index in 0 until WARMUP + MEASURED) {
                    if (shouldStop()) return TestOutcome(TestStatus.SKIP, "$id stopped at frame $index")
                    if (index == WARMUP) source.resetTimingStats()
                    if (index % TELEMETRY_EVERY == 0) {
                        TestLabProgress.report(
                            "Измерение HTP",
                            "$id · кадр ${index.coerceAtMost(MEASURED)}/$MEASURED",
                            profileIndex, 2, index, WARMUP + MEASURED,
                        )
                    }
                    val frame = source.nextFrame()
                    try {
                        check(frame.pixelFormat == PixelFormat.NV21 && frame.planes.single().buffer.isDirect) {
                            "Expected direct NV21 production input"
                        }
                        val started = SystemClock.elapsedRealtimeNanos()
                        val result = detector.detect(frame)
                        val wallMs = elapsedMs(started)
                        val diag = result.diagnostics.orEmpty()
                        check(diag.contains("copiesToHtpInput=1") &&
                            diag.contains("inputPathFloatArray=false") &&
                            diag.contains("cpuFallback=false") &&
                            diag.contains("sharedInputAddressMatch=yes") &&
                            diag.contains("sharedInputFdValid=yes")
                        ) { "$id did not prove production FastRPC contract: $diag" }
                        val stages = parseStages(diag) ?: error("Missing native stage timings: $diag")
                        if (index >= WARMUP) {
                            samples += wallMs
                            prep += stages[0]
                            transfer += stages[1]
                            inference += stages[2]
                            readback += stages[3]
                            detections += result.detections
                        }
                        if (index >= WARMUP && index % TELEMETRY_EVERY == 0) {
                            val snapshot = telemetry.render(rootSnapshot.get())
                            Regex("""CPU app\s+([0-9]+(?:\.[0-9]+)?)%""").find(snapshot)
                                ?.groupValues?.get(1)?.toDoubleOrNull()?.let(cpu::add)
                            Regex("""ТЕПЛОВОЙ РЕЖИМ\s+([A-Z_]+)""").find(snapshot)
                                ?.groupValues?.get(1)?.let(thermal::add)
                            Regex("""GPU\s+([0-9]+(?:\.[0-9]+)?)%""").find(snapshot)
                                ?.groupValues?.get(1)?.toDoubleOrNull()?.let(gpu::add)
                            Regex("""NPU/HTP\s+([0-9]+(?:\.[0-9]+)?)%""").find(snapshot)
                                ?.groupValues?.get(1)?.toDoubleOrNull()?.let(htp::add)
                            Regex("""Температуры\s+CPU\s+(-?[0-9]+(?:\.[0-9]+)?)°C""").find(snapshot)
                                ?.groupValues?.get(1)?.toDoubleOrNull()?.let(cpuTemp::add)
                            Regex("""GPU\s+(-?[0-9]+(?:\.[0-9]+)?)°C""").find(snapshot.substringAfter("Температуры", ""))
                                ?.groupValues?.get(1)?.toDoubleOrNull()?.let(gpuTemp::add)
                            Regex("""SoC\s+(-?[0-9]+(?:\.[0-9]+)?)°C""").find(snapshot)
                                ?.groupValues?.get(1)?.toDoubleOrNull()?.let(socTemp::add)
                            frequencySummary(rootSnapshot.get())?.let(frequencies::add)
                        }
                    } finally {
                        frame.close()
                    }
                }
                check(samples.size == MEASURED) { "$id incomplete: ${samples.size}/$MEASURED" }
                check(detections.any { it.isNotEmpty() }) { "$id produced no detections" }
                results += ProfileResult(id, samples, prep, transfer, inference, readback, detections,
                    cpu, thermal, gpu, htp, cpuTemp, gpuTemp, socTemp, frequencies, initMs)
            } finally {
                source.close()
                detector.close()
            }
        }

        val burst = results[0]
        val vtcm = results[1]
        val precision = agreement(burst.detections, vtcm.detections)
        val qualityGatePassed = precision.first >= 99.0 && precision.second >= 99.0
        val report = buildString {
            append("path=production-NV21->Vulkan-preprocess->FastRPC-one-copy->LiteRT-HTP->YOLO-decode+NMS; ")
            append("model=YOLO11n-FP32-960; warmup=$WARMUP; measured=$MEASURED; ")
            results.forEach { r ->
                append(r.id).append("{initMs=").append(fmt(r.initMs))
                append(";e2e[p50/p95/max]=").append(fmt(p(r.samples, .50))).append("/")
                    .append(fmt(p(r.samples, .95))).append("/").append(fmt(r.samples.maxOrNull() ?: 0.0))
                append(";vulkanPrep[p50/p95]=").append(fmt(p(r.prep, .50))).append("/").append(fmt(p(r.prep, .95)))
                append(";htpTransfer[p50/p95]=").append(fmt(p(r.transfer, .50))).append("/").append(fmt(p(r.transfer, .95)))
                append(";htpInference[p50/p95]=").append(fmt(p(r.inference, .50))).append("/").append(fmt(p(r.inference, .95)))
                append(";htpReadback[p50/p95]=").append(fmt(p(r.readback, .50))).append("/").append(fmt(p(r.readback, .95)))
                append(";cpuApp[avg/max]=").append(avg(r.cpu)).append("/").append(fmt(r.cpu.maxOrNull() ?: Double.NaN))
                append(";gpuUtil=").append(avg(r.gpu)).append(";htpUtil=").append(avg(r.htp))
                append(";temperatureCpuAvgMaxC=").append(avg(r.cpuTemp)).append("/").append(fmt(r.cpuTemp.maxOrNull() ?: Double.NaN))
                append(";temperatureGpuAvgMaxC=").append(avg(r.gpuTemp)).append("/").append(fmt(r.gpuTemp.maxOrNull() ?: Double.NaN))
                append(";temperatureSocAvgMaxC=").append(avg(r.socTemp)).append("/").append(fmt(r.socTemp.maxOrNull() ?: Double.NaN))
                append(";frequencyStart=").append(r.frequencies.firstOrNull() ?: "N/A")
                append(";frequencyEnd=").append(r.frequencies.lastOrNull() ?: "N/A")
                append(";thermalStartEnd=").append(r.thermal.firstOrNull() ?: "N/A").append("/")
                    .append(r.thermal.lastOrNull() ?: "N/A")
                append(";thermalSamples=").append(r.thermal.groupingBy { it }.eachCount())
                append(";cpuSamples=").append(r.cpu.size).append(";gpuSamples=").append(r.gpu.size)
                append(";htpSamples=").append(r.htp.size).append("}; ")
            }
            append("VTCM8-vs-BURST-p95DeltaPercent=")
                .append(fmt((p(vtcm.samples, .95) / p(burst.samples, .95) - 1.0) * 100.0))
            append("; detectionAgreementPrecision=").append(fmt(precision.first))
            append("; detectionAgreementRecall=").append(fmt(precision.second))
            append("; qualityGate99Percent=").append(qualityGatePassed)
            append("; energyPerFrame=N/A (no validated battery-discharge power integration; charging state not assumed)")
            append("; cpuPercent=app cores normalized; unavailable GPU/HTP counters remain N/A")
        }
        return TestOutcome(if (qualityGatePassed) TestStatus.PASS else TestStatus.FAIL, report)
        } finally {
            rootTelemetry.close()
        }
    }

    private fun frequencySummary(raw: String?): String? = runCatching {
        val root = JSONObject(raw ?: return null)
        val cpu = root.optJSONArray("cpuPolicies")
        val cpuText = (0 until (cpu?.length() ?: 0)).mapNotNull { i ->
            val item = cpu?.optJSONObject(i) ?: return@mapNotNull null
            val freq = item.optString("scalingCurFreq").toLongOrNull() ?: return@mapNotNull null
            "${item.optString("policy")}=${freq / 1000}MHz"
        }.joinToString(",")
        val devices = root.optJSONArray("devfreq")
        val deviceText = (0 until (devices?.length() ?: 0)).mapNotNull { i ->
            val item = devices?.optJSONObject(i) ?: return@mapNotNull null
            val freq = item.optString("curFreq").toLongOrNull() ?: return@mapNotNull null
            "${item.optString("name")}=${freq / 1_000_000}MHz"
        }.joinToString(",")
        val kgsl = root.optJSONObject("kgsl")
        val gpu = (kgsl?.optString("gpuclk") ?: "")
        listOf(cpuText, deviceText, gpu.takeIf { it.isNotBlank() }?.let { "kgsl=$it" }.orEmpty())
            .filter { it.isNotBlank() }.joinToString(";").takeIf { it.isNotBlank() }
    }.getOrNull()

    private fun parseStages(text: String): List<Double>? {
        val match = Regex("""Stages ms: prep=([0-9]+(?:\.[0-9]+)?) write=([0-9]+(?:\.[0-9]+)?) run=([0-9]+(?:\.[0-9]+)?) read=([0-9]+(?:\.[0-9]+)?)""")
            .find(text) ?: return null
        return match.groupValues.drop(1).map { it.toDoubleOrNull() ?: return null }
            .takeIf { it.size == 4 && it.all { v -> v.isFinite() && v >= 0.0 } }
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
                val match = b.indices
                    .filter { !used[it] && b[it].classId == det.classId }
                    .maxByOrNull { intersectionOverUnion(det, b[it]) }
                if (match != null && intersectionOverUnion(det, b[match]) >= 0.5f) {
                    used[match] = true
                    matched++
                }
            }
        }
        return (if (candidateTotal == 0) 0.0 else matched * 100.0 / candidateTotal) to
            (if (refTotal == 0) 0.0 else matched * 100.0 / refTotal)
    }

    private fun intersectionOverUnion(a: Detection, b: Detection): Float {
        val left = maxOf(a.box.left, b.box.left)
        val top = maxOf(a.box.top, b.box.top)
        val right = minOf(a.box.right, b.box.right)
        val bottom = minOf(a.box.bottom, b.box.bottom)
        val intersection = maxOf(0f, right - left) * maxOf(0f, bottom - top)
        val areaA = (a.box.right - a.box.left) * (a.box.bottom - a.box.top)
        val areaB = (b.box.right - b.box.left) * (b.box.bottom - b.box.top)
        val union = areaA + areaB - intersection
        return if (union <= 0f) 0f else intersection / union
    }

    private fun p(values: List<Double>, fraction: Double): Double {
        if (values.isEmpty()) return Double.NaN
        val sorted = values.sorted()
        return sorted[((sorted.size - 1) * fraction).roundToInt().coerceIn(0, sorted.lastIndex)]
    }

    private fun avg(values: List<Double>) = if (values.isEmpty()) "N/A" else fmt(values.average())
    private fun fmt(value: Double) = if (value.isFinite()) "%.2f".format(Locale.US, value) else "N/A"
    private fun elapsedMs(start: Long) = (SystemClock.elapsedRealtimeNanos() - start) / 1_000_000.0
}
