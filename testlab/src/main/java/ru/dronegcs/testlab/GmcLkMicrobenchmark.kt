package ru.dronegcs.testlab

import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import ru.dronegcs.ai.preprocess.VulkanYuvPreprocessor
import java.io.File
import java.util.Locale
import kotlin.math.sqrt

/**
 * Test Lab-only LK microbenchmark. Replays identical decoded frames per profile.
 * The bundled fixed-camera clip measures implementation cost/parity, not flight quality.
 */
internal object GmcLkMicrobenchmark {
    private const val WARMUP = 30
    private const val MEASURE = 200
    private const val POINTS = 400
    private const val STRIDE = 5
    private const val FLOW_SIZE = 3600 // enables native per-level LK iteration counters

    private data class Profile(val name: String, val workgroup: Int, val earlyExit: Boolean)
    private data class Sample(val flow: FloatArray, val wall: Double, val gpuLk: Double, val valid: Int, val iterations: Double)
    private data class Summary(
        val profile: Profile, val wall: List<Double>, val lk: List<Double>,
        val valid: List<Double>, val iterations: List<Double>,
        val maskAgreement: Double, val endpointMae: Double, val common: Int,
    )

    private val profiles = listOf(
        Profile("baseline-wg128-full30", 128, false),
        Profile("early-exit-wg128", 128, true),
        Profile("wg32-full30", 32, false),
        Profile("wg64-full30", 64, false),
        Profile("wg128-full30-repeat", 128, false),
    )

    fun run(context: Context, shouldStop: () -> Boolean): TestOutcome {
        val device = VulkanYuvPreprocessor.deviceInfo()
        if (!device.startsWith("READY | ")) return TestOutcome(TestStatus.SKIP, "Vulkan unavailable: $device")
        val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val csv = File(context.filesDir, "gmc-lk-microbenchmark.csv")
        val baseline = ArrayList<Sample>(MEASURE)
        val summaries = ArrayList<Summary>()
        var complete = false
        try {
            csv.writeText("profile,frame,wall_ms,gpu_lk_ms,valid_lk,avg_iterations,thermal,mask_agreement,endpoint_mae_px,common_points\n")
            profiles.forEachIndexed { index, profile ->
                if (shouldStop()) return TestOutcome(TestStatus.SKIP, "Cancelled before " + profile.name)
                val thermal = thermal(power)
                if (thermal >= 3) return TestOutcome(TestStatus.SKIP, "Thermal guard before " + profile.name + ": " + thermalName(thermal))
                check(VulkanYuvPreprocessor.setGmcLkTileMode(3))
                check(VulkanYuvPreprocessor.setGmcLkVectorizedLoads(false))
                check(VulkanYuvPreprocessor.setGmcLkWorkgroupSize(profile.workgroup))
                check(VulkanYuvPreprocessor.setGmcLkEarlyExit(profile.earlyExit))
                VulkanYuvPreprocessor.resetGmcHistory()
                val result = runProfile(context, power, profile, index, shouldStop, if (index == 0) null else baseline, csv)
                if (index == 0) baseline.addAll(result.second)
                summaries.add(result.first)
                if (thermal(power) >= 3) return TestOutcome(TestStatus.SKIP, "Thermal guard stopped run; partial CSV retained")
            }
            complete = true
            val detail = summaries.joinToString(" | ") { s ->
                s.profile.name + ": wall p50/p95/max=" + stats(s.wall) +
                    " ms; GPU-LK p50/p95/max=" + stats(s.lk) +
                    " ms; validLK p50=" + fmt(pct(s.valid, .50)) +
                    "; iterAvg=" + fmt(s.iterations.average()) +
                    "; mask=" + fmt(s.maskAgreement * 100.0) + "%; endpointMAE=" +
                    fmt(s.endpointMae) + " px; common=" + s.common
            }
            return TestOutcome(
                TestStatus.PASS,
                "GMC_LK_MICROBENCHMARK device=" + Build.MODEL +
                    "; source=testvideo-v1.mp4 (fixed camera, not flight qualification); " +
                    "warmup=" + WARMUP + "; measured=" + MEASURE + "/profile; tileMode=3; " +
                    "vectorizedLoads=false; CSV=" + csv.name + "; " + detail,
            )
        } catch (e: Throwable) {
            return TestOutcome(TestStatus.FAIL, e.javaClass.simpleName + ": " + e.message + "; partial CSV=" + csv.name)
        } finally {
            runCatching { VulkanYuvPreprocessor.setGmcLkEarlyExit(false) }
            runCatching { VulkanYuvPreprocessor.setGmcLkWorkgroupSize(128) }
            runCatching { VulkanYuvPreprocessor.setGmcLkTileMode(3) }
            runCatching { VulkanYuvPreprocessor.setGmcLkVectorizedLoads(false) }
            runCatching { VulkanYuvPreprocessor.shutdown() }
            if (!complete) TestLabProgress.report("GMC LK", "Interrupted; partial CSV retained", profiles.size, profiles.size)
        }
    }

    private fun runProfile(
        context: Context, power: PowerManager, profile: Profile, index: Int,
        shouldStop: () -> Boolean, baseline: List<Sample>?, csv: File,
    ): Pair<Summary, List<Sample>> {
        val wall = ArrayList<Double>(MEASURE)
        val lk = ArrayList<Double>(MEASURE)
        val valid = ArrayList<Double>(MEASURE)
        val iterations = ArrayList<Double>(MEASURE)
        val baselineFrames = ArrayList<Sample>(if (baseline == null) MEASURE else 0)
        var maskSame = 0L
        var maskTotal = 0L
        var endpointError = 0.0
        var common = 0
        VirtualVideoSource(context).use { source ->
            for (frameNo in 0 until WARMUP + MEASURE) {
                if (shouldStop()) error("Cancelled in " + profile.name)
                if (thermal(power) >= 3) error("Thermal guard: " + thermalName(thermal(power)))
                val frame = source.nextFrameOrNull() ?: error("Video ended at frame " + frameNo)
                try {
                    val plane = frame.planes.single()
                    val luma = plane.buffer.slice()
                    val flow = FloatArray(FLOW_SIZE)
                    val start = SystemClock.elapsedRealtimeNanos()
                    val selected = VulkanYuvPreprocessor.processGmcFrameDirect(
                        luma, luma.position(), luma.limit(), plane.rowStride, frame.width, frame.height, flow,
                    )
                    val wallMs = (SystemClock.elapsedRealtimeNanos() - start) / 1_000_000.0
                    check(selected >= 0) { "GMC failed: " + VulkanYuvPreprocessor.gmcStatus() }
                    val timing = VulkanYuvPreprocessor.gmcTimingInfo()
                    val gpuMs = Regex("(?:^|[,;])lk:([0-9]+\\.[0-9]+)").find(timing)
                        ?.groupValues?.get(1)?.toDoubleOrNull() ?: error("Missing GPU LK timestamp: " + timing)
                    val count = (0 until POINTS).count { flow[it * STRIDE + 4] > .5f }
                    var iterSum = 0.0
                    var iterN = 0
                    for (p in 0 until POINTS) for (level in 0 until 4) {
                        val v = flow[2000 + p * 4 + level]
                        if (v > 0f && v.isFinite()) { iterSum += v; iterN++ }
                    }
                    val avgIter = if (iterN == 0) 0.0 else iterSum / iterN
                    if (frameNo >= WARMUP) {
                        val measured = frameNo - WARMUP
                        val sample = Sample(flow.copyOf(POINTS * STRIDE), wallMs, gpuMs, count, avgIter)
                        if (baseline == null) baselineFrames.add(sample) else {
                            val ref = baseline.getOrNull(measured) ?: error("Missing baseline frame " + measured)
                            for (p in 0 until POINTS) {
                                val o = p * STRIDE
                                val same = (ref.flow[o + 4] > .5f) == (flow[o + 4] > .5f)
                                if (same) maskSame++
                                maskTotal++
                                if (ref.flow[o + 4] > .5f && flow[o + 4] > .5f) {
                                    val dx = ref.flow[o + 2] - flow[o + 2]
                                    val dy = ref.flow[o + 3] - flow[o + 3]
                                    endpointError += sqrt(dx * dx + dy * dy)
                                    common++
                                }
                            }
                        }
                        wall.add(wallMs); lk.add(gpuMs); valid.add(count.toDouble()); iterations.add(avgIter)
                        csv.appendText(
                            profile.name + "," + measured + "," + fmt(wallMs) + "," + fmt(gpuMs) +
                                "," + count + "," + fmt(avgIter) + "," + thermal(power) + "," +
                                (if (baseline == null) "" else fmt(maskSame.toDouble() / maskTotal.coerceAtLeast(1))) +
                                "," + (if (baseline == null) "" else fmt(endpointError / common.coerceAtLeast(1))) +
                                "," + common + "\n",
                        )
                    }
                } finally { frame.close() }
                if (frameNo % 10 == 0) TestLabProgress.report(
                    "GMC LK · " + profile.name,
                    "wall=" + fmt(wall.lastOrNull() ?: 0.0) + " ms; GPU LK=" +
                        fmt(lk.lastOrNull() ?: 0.0) + " ms; thermal=" + thermalName(thermal(power)),
                    index + 1, profiles.size, frameNo + 1, WARMUP + MEASURE,
                )
            }
        }
        check(wall.size == MEASURE) { "Incomplete profile " + profile.name + ": " + wall.size + "/" + MEASURE }
        val summary = Summary(
            profile, wall, lk, valid, iterations,
            if (baseline == null) 1.0 else maskSame.toDouble() / maskTotal.coerceAtLeast(1),
            if (baseline == null || common == 0) 0.0 else endpointError / common,
            if (baseline == null) MEASURE * POINTS else common,
        )
        return summary to baselineFrames
    }

    private fun thermal(power: PowerManager): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) power.currentThermalStatus else -1
    private fun thermalName(v: Int): String = when (v) {
        0 -> "NONE"; 1 -> "LIGHT"; 2 -> "MODERATE"; 3 -> "SEVERE"
        4 -> "CRITICAL"; 5 -> "EMERGENCY"; 6 -> "SHUTDOWN"; else -> "UNKNOWN(" + v + ")"
    }
    private fun pct(v: List<Double>, q: Double): Double {
        if (v.isEmpty()) return 0.0
        val sorted = v.sorted()
        return sorted[((sorted.size - 1) * q).toInt().coerceIn(0, sorted.lastIndex)]
    }
    private fun stats(v: List<Double>) = fmt(pct(v, .50)) + "/" + fmt(pct(v, .95)) + "/" + fmt(v.maxOrNull() ?: 0.0)
    private fun fmt(v: Double) = String.format(Locale.US, "%.3f", v)
}
