package ru.dronegcs.testlab

import android.content.Context
import android.os.Build
import android.os.Debug
import android.os.PowerManager
import android.os.SystemClock
import ru.dronegcs.ai.core.PixelFormat
import ru.dronegcs.ai.preprocess.VulkanYuvPreprocessor
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.zip.CRC32
import kotlin.math.hypot
import kotlin.math.roundToInt

/** Test Lab-only same-frame A/B of workgroup-tree and subgroup-arithmetic LK reductions. */
internal object GmcLkAblationBenchmark {
    private data class FrameSample(
        val checksum: Long,
        val ptsNs: Long,
        val flowCrc: Long,
        val flow: FloatArray,
        val wallMs: Double,
        val cpuMs: Double,
        val lkMs: Double,
        val valid: Int,
        val thermal: Int,
    )
    private data class ModeResult(val label: String, val frames: List<FrameSample>)

    fun run(context: Context, shouldStop: () -> Boolean): TestOutcome {
        val device = VulkanYuvPreprocessor.deviceInfo()
        if (!device.startsWith("READY | ")) return TestOutcome(TestStatus.SKIP, "Vulkan unavailable: $device")
        val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US)
            .format(java.util.Date())
        val csv = File(context.filesDir, "gmc-lk-ablation-$stamp.csv")
        val results = ArrayList<ModeResult>()
        try {
            for ((mode, label) in listOf(0 to "shared-tree", 1 to "subgroup-arithmetic")) {
                if (shouldStop()) return TestOutcome(TestStatus.SKIP, "Cancelled before $label")
                if (!VulkanYuvPreprocessor.setGmcLkMode(mode)) {
                    return if (mode == 1) TestOutcome(
                        TestStatus.SKIP,
                        "Subgroup arithmetic LK is not supported by this Vulkan compute device",
                    ) else TestOutcome(TestStatus.FAIL, "Unable to select LK mode=$mode: ${VulkanYuvPreprocessor.gmcStatus()}")
                }
                VulkanYuvPreprocessor.resetGmcHistory()
                val source = VirtualVideoSource(context)
                val frames = ArrayList<FrameSample>()
                try {
                    while (true) {
                        if (shouldStop()) return TestOutcome(TestStatus.SKIP, "Cancelled during $label at frame ${frames.size}")
                        val thermal = thermalStatus(power)
                        if (thermal >= 3) return TestOutcome(TestStatus.SKIP, "Thermal stop during $label: ${thermalName(thermal)}")
                        val frame = source.nextFrameOrNull() ?: break
                        try {
                            check(frame.pixelFormat == PixelFormat.NV21 && frame.planes.size == 1) {
                                "LK ablation requires packed NV21 frames"
                            }
                            val plane = frame.planes.single()
                            val input = plane.buffer
                            check(input.isDirect) { "GMC luma input must be direct" }
                            val cpuStart = Debug.threadCpuTimeNanos()
                            val wallStart = SystemClock.elapsedRealtimeNanos()
                            val flow = FloatArray(2000)
                            val count = VulkanYuvPreprocessor.processGmcFrameDirect(
                                input, input.position(), input.limit(), plane.rowStride,
                                frame.width, frame.height, flow,
                            )
                            val wallMs = (SystemClock.elapsedRealtimeNanos() - wallStart) / 1e6
                            val cpuEnd = Debug.threadCpuTimeNanos()
                            val cpuMs = if (cpuStart >= 0L && cpuEnd >= cpuStart) (cpuEnd - cpuStart) / 1e6 else 0.0
                            check(count in 0..400) {
                                "$label GMC failed at frame=${frames.size}: ${VulkanYuvPreprocessor.gmcStatus()}"
                            }
                            val valid = (0 until 400).count { flow[it * 5 + 4] > 0.5f }
                            val timing = VulkanYuvPreprocessor.gmcTimingInfo()
                            val lkMs = Regex("lk:([0-9.]+)").find(timing)
                                ?.groupValues?.get(1)?.toDoubleOrNull() ?: Double.NaN
                            frames += FrameSample(
                                checksum(frame), frame.timestampNs, flowChecksum(flow), flow,
                                wallMs, cpuMs, lkMs, valid, thermal,
                            )
                        } finally {
                            frame.close()
                        }
                    }
                } finally {
                    source.close()
                }
                check(frames.size > 1) { "$label decoded fewer than two frames" }
                check(frames.drop(1).any { it.valid > 4 }) { "$label produced insufficient LK flow" }
                results += ModeResult(label, frames)
            }

            val reference = results[0].frames
            val candidate = results[1].frames
            check(reference.size == candidate.size) { "LK modes decoded different frame counts" }
            var validMismatch = 0
            var comparedPoints = 0
            var sumDelta = 0.0
            var maxDelta = 0.0
            var frameFlowMismatches = 0
            for (i in reference.indices) {
                val a = reference[i]
                val b = candidate[i]
                check(a.checksum == b.checksum && a.ptsNs == b.ptsNs) {
                    "LK modes received different source frame/PTS at frame=$i"
                }
                var frameMismatch = false
                for (point in 0 until 400) {
                    val base = point * 5
                    val av = a.flow[base + 4] > 0.5f
                    val bv = b.flow[base + 4] > 0.5f
                    if (av != bv) {
                        validMismatch++
                        frameMismatch = true
                    }
                    if (av && bv) {
                        val delta = hypot(
                            (a.flow[base + 2] - b.flow[base + 2]).toDouble(),
                            (a.flow[base + 3] - b.flow[base + 3]).toDouble(),
                        )
                        sumDelta += delta
                        maxDelta = maxOf(maxDelta, delta)
                        comparedPoints++
                    }
                }
                if (frameMismatch) frameFlowMismatches++
            }
            val meanDelta = if (comparedPoints > 0) sumDelta / comparedPoints else Double.POSITIVE_INFINITY
            csv.bufferedWriter().use { writer ->
                writer.appendLine("mode,frame,pts_ns,frame_crc32,flow_crc32,gmc_wall_ms,caller_cpu_ms,lk_gpu_ms,valid_flow,thermal_status,mean_flow_delta_px,max_flow_delta_px")
                for (i in reference.indices) {
                    val a = reference[i]
                    val b = candidate[i]
                    val frameMean = frameMeanDelta(a.flow, b.flow)
                    val frameMax = frameMaxDelta(a.flow, b.flow)
                    for ((label, sample) in listOf(results[0].label to a, results[1].label to b)) {
                        writer.appendLine(
                            listOf(
                                label, i.toString(), sample.ptsNs.toString(), sample.checksum.toString(),
                                sample.flowCrc.toString(), fmt(sample.wallMs), fmt(sample.cpuMs),
                                fmt(sample.lkMs), sample.valid.toString(), sample.thermal.toString(),
                                fmt(frameMean), fmt(frameMax),
                            ).joinToString(","),
                        )
                    }
                }
            }
            check(validMismatch == 0 && meanDelta <= 0.02 && maxDelta <= 0.25) {
                "Subgroup LK flow parity exceeded tolerance: validMismatch=$validMismatch meanPx=$meanDelta maxPx=$maxDelta; CSV=${csv.name}"
            }

            val report = results.joinToString("\n") { result ->
                "mode=${result.label}; frames=${result.frames.size}; " +
                    "lkGpuMs[p50/p95/max]=${stats(result.frames.map { it.lkMs }.filter { it.isFinite() })}; " +
                    "gmcWallMs[p50/p95/max]=${stats(result.frames.map { it.wallMs })}; " +
                    "callerCpuMs[p50/p95/max]=${stats(result.frames.map { it.cpuMs })}; " +
                    "validLK[p50/p95/max]=${stats(result.frames.map { it.valid.toDouble() })}"
            }
            return TestOutcome(
                TestStatus.PASS,
                "benchmark=gmc-lk-ablation; source=testvideo-v1.mp4; sameFrameCRC=yes; " +
                    "modes=shared-tree|subgroup-arithmetic; subgroupStatus=${VulkanYuvPreprocessor.gmcStatus()}; " +
                    "flowParity=PASS; validMismatch=$validMismatch; meanFlowDeltaPx=${fmt(meanDelta)}; " +
                    "maxFlowDeltaPx=${fmt(maxDelta)}; comparedPoints=$comparedPoints; " +
                    "csv=${csv.name} (included in diagnostic ZIP)\n$report",
            )
        } catch (error: Throwable) {
            return TestOutcome(
                if (shouldStop()) TestStatus.SKIP else TestStatus.FAIL,
                "${error.javaClass.simpleName}: ${error.message}\n" + error.stackTraceToString().take(4000),
            )
        } finally {
            VulkanYuvPreprocessor.resetGmcHistory()
            VulkanYuvPreprocessor.shutdown()
        }
    }

    private fun frameMeanDelta(a: FloatArray, b: FloatArray): Double {
        var sum = 0.0
        var count = 0
        for (i in 0 until 400) {
            val p = i * 5
            if (a[p + 4] > 0.5f && b[p + 4] > 0.5f) {
                sum += hypot((a[p + 2] - b[p + 2]).toDouble(), (a[p + 3] - b[p + 3]).toDouble())
                count++
            }
        }
        return if (count == 0) 0.0 else sum / count
    }

    private fun frameMaxDelta(a: FloatArray, b: FloatArray): Double {
        var max = 0.0
        for (i in 0 until 400) {
            val p = i * 5
            if (a[p + 4] > 0.5f && b[p + 4] > 0.5f) {
                max = maxOf(max, hypot((a[p + 2] - b[p + 2]).toDouble(), (a[p + 3] - b[p + 3]).toDouble()))
            }
        }
        return max
    }

    private fun checksum(frame: ru.dronegcs.ai.core.VideoFrame): Long {
        val buffer = frame.planes.single().buffer.duplicate()
        val bytes = ByteArray(buffer.remaining())
        buffer.get(bytes)
        return CRC32().apply { update(bytes) }.value
    }

    private fun flowChecksum(flow: FloatArray): Long {
        val bytes = ByteBuffer.allocate(flow.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        flow.forEach { bytes.putInt(java.lang.Float.floatToIntBits(it)) }
        return CRC32().apply { update(bytes.array()) }.value
    }

    private fun thermalStatus(power: PowerManager) =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) power.currentThermalStatus else -1

    private fun thermalName(status: Int) = when (status) {
        0 -> "NONE"; 1 -> "LIGHT"; 2 -> "MODERATE"; 3 -> "SEVERE"
        4 -> "CRITICAL"; 5 -> "EMERGENCY"; 6 -> "SHUTDOWN"
        else -> "UNKNOWN($status)"
    }

    private fun stats(values: List<Double>): String {
        if (values.isEmpty()) return "n/a"
        val sorted = values.sorted()
        fun percentile(fraction: Double) =
            sorted[((sorted.size - 1) * fraction).roundToInt().coerceIn(0, sorted.lastIndex)]
        return "${fmt(percentile(.50))}/${fmt(percentile(.95))}/${fmt(sorted.last())}"
    }

    private fun fmt(value: Double) = if (value.isFinite()) "%.4f".format(Locale.US, value) else "n/a"
}
