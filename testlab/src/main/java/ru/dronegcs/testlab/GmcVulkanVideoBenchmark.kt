package ru.dronegcs.testlab

import android.content.Context
import android.os.Build
import android.os.Debug
import android.os.PowerManager
import android.os.SystemClock
import ru.dronegcs.ai.core.PixelFormat
import ru.dronegcs.ai.preprocess.VulkanYuvPreprocessor
import java.io.File
import java.util.Locale
import java.util.zip.CRC32
import kotlin.math.hypot
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Test Lab-only validation of the GPU GMC image pyramid, corner selection and
 * sparse LK stages against the fixed reference video. The production tracker
 * continues to run its CPU GMC reference independently.
 */
internal object GmcVulkanVideoBenchmark {
    private class Stop(message: String) : RuntimeException(message)

    fun run(context: Context, shouldStop: () -> Boolean): TestOutcome {
        val device = VulkanYuvPreprocessor.deviceInfo()
        if (!device.startsWith("READY | ")) {
            return TestOutcome(TestStatus.SKIP, "Vulkan unavailable: $device")
        }
        val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        var source: VirtualVideoSource? = null
        val corners = FloatArray(1200)
        val flow = FloatArray(2000)
        val timings = ArrayList<Double>()
        val cornerCounts = ArrayList<Double>()
        val flowCounts = ArrayList<Double>()
        val displacements = ArrayList<Double>()
        val cpuTimings = ArrayList<Double>()
        val thermalStart = thermalStatus(power)
        var thermalEnd = thermalStart
        val csv = File(context.filesDir, "vulkan-gmc-video.csv")
        csv.delete()
        var frames = 0
        var syntheticSummary = "not-run"
        try {
            syntheticSummary = runSyntheticTranslation()
            VulkanYuvPreprocessor.resetGmcHistory()
            source = VirtualVideoSource(context)
            csv.bufferedWriter().use { writer ->
                writer.appendLine("frame,pts_ns,frame_crc32,gmc_wall_ms,caller_cpu_ms,corners,valid_flow,mean_flow_px")
                while (true) {
                    if (shouldStop()) throw Stop("Cancelled at frame $frames")
                    val thermal = thermalStatus(power)
                    thermalEnd = thermal
                    if (thermal >= 3) throw Stop("Thermal stop at frame $frames: ${thermalName(thermal)}")
                    val frame = checkNotNull(source).nextFrameOrNull() ?: break
                    try {
                        check(frame.pixelFormat == PixelFormat.NV21 && frame.planes.size == 1) {
                            "GMC benchmark requires packed NV21 source frames"
                        }
                        val plane = frame.planes.single()
                        val input = plane.buffer
                        check(input.isDirect) { "GMC luma input must be a direct buffer" }
                        val cpuStarted = Debug.threadCpuTimeNanos()
                        val started = SystemClock.elapsedRealtimeNanos()
                        val count = VulkanYuvPreprocessor.processGmcFrameDirect(
                            luma = input,
                            offset = input.position(),
                            limit = input.limit(),
                            rowStride = plane.rowStride,
                            width = frame.width,
                            height = frame.height,
                            cornersOutput = corners,
                            flowOutput = flow,
                        )
                        val elapsed = (SystemClock.elapsedRealtimeNanos() - started) / 1_000_000.0
                        val cpuEnded = Debug.threadCpuTimeNanos()
                        val cpuElapsed = if (cpuStarted >= 0L && cpuEnded >= cpuStarted) (cpuEnded - cpuStarted) / 1_000_000.0 else 0.0
                        check(count in 0..400) {
                            "GPU GMC frame failed (count=$count): ${VulkanYuvPreprocessor.gmcStatus()}"
                        }
                        val halfWidth = frame.width / 2
                        val halfHeight = frame.height / 2
                        for (i in 0 until count) {
                            val x = corners[i * 3]
                            val y = corners[i * 3 + 1]
                            val score = corners[i * 3 + 2]
                            check(x.isFinite() && y.isFinite() && score.isFinite() &&
                                x >= 0f && x < halfWidth && y >= 0f && y < halfHeight && score > 0f) {
                                "Invalid GPU corner at frame=$frames index=$i: ($x,$y,$score)"
                            }
                        }
                        var validFlow = 0
                        var displacementSum = 0.0
                        for (i in 0 until 400) {
                            val base = i * 5
                            if (flow[base + 4] > 0.5f) {
                                val sx = flow[base]
                                val sy = flow[base + 1]
                                val dx = flow[base + 2]
                                val dy = flow[base + 3]
                                check(sx.isFinite() && sy.isFinite() && dx.isFinite() && dy.isFinite()) {
                                    "Non-finite LK correspondence at frame=$frames index=$i"
                                }
                                displacementSum += hypot((dx - sx).toDouble(), (dy - sy).toDouble())
                                validFlow++
                            }
                        }
                        val meanFlow = if (validFlow > 0) displacementSum / validFlow else 0.0
                        val checksum = frameChecksum(frame)
                        writer.appendLine(
                            listOf(
                                frames.toString(), frame.timestampNs.toString(), checksum.toString(),
                                fmt(elapsed), fmt(cpuElapsed), count.toString(), validFlow.toString(), fmt(meanFlow),
                            ).joinToString(","),
                        )
                        timings += elapsed
                        cpuTimings += cpuElapsed
                        cornerCounts += count.toDouble()
                        flowCounts += validFlow.toDouble()
                        if (validFlow > 0) displacements += meanFlow
                        frames++
                        TestLabProgress.report(
                            "Vulkan GMC · pyramid + corners + LK",
                            "corners=$count · LK=$validFlow · ${fmt(elapsed)} ms",
                            1, 1, frames, 0,
                        )
                    } finally {
                        frame.close()
                    }
                }
            }
            check(frames > 1) { "Reference video decoded fewer than two frames; LK was not exercised" }
            check(flowCounts.drop(1).any { it > 0.0 }) { "GPU LK produced no valid correspondences after the first frame" }
            val status = VulkanYuvPreprocessor.gmcStatus()
            check(status.startsWith("READY | ")) { "GMC runtime did not remain ready: $status" }
            return TestOutcome(
                TestStatus.PASS,
                "benchmark=vulkan-gmc-video; source=testvideo-v1.mp4; frames=$frames; " +
                    "gmcStatus=$status; syntheticShift=$syntheticSummary; " +
                    "gmcWallMs[p50/p95/max]=${stats(timings)}; " +
                    "corners[p50/p95/max]=${stats(cornerCounts)}; " +
                    "validLK[p50/p95/max]=${stats(flowCounts)}; " +
                    "meanFlowPx[p50/p95/max]=${stats(displacements)}; " +
                    "callerCpuMs[p50/p95/max]=${stats(cpuTimings)}; thermalStart=${thermalName(thermalStart)}; thermalEnd=${thermalName(thermalEnd)}; " +
                    "csv=vulkan-gmc-video.csv (Test Lab files)",
            )
        } catch (stop: Stop) {
            return TestOutcome(TestStatus.SKIP, "${stop.message}; completedFrames=$frames")
        } catch (error: Throwable) {
            return TestOutcome(
                if (shouldStop()) TestStatus.SKIP else TestStatus.FAIL,
                "${error.javaClass.simpleName}: ${error.message}\n" + error.stackTraceToString().take(5000) +
                    "\ncompletedFrames=$frames",
            )
        } finally {
            source?.close()
            VulkanYuvPreprocessor.shutdown()
        }
    }

    private fun runSyntheticTranslation(): String {
        val width = 320
        val height = 240
        fun frame(shift: Int): java.nio.ByteBuffer {
            val buffer = java.nio.ByteBuffer.allocateDirect(width * height)
            for (y in 0 until height) {
                for (x in 0 until width) {
                    val sx = (x + width - shift % width) % width
                    val value = ((sx / 7 * 37 + y / 5 * 91 + (sx * y) % 13) % 256)
                    buffer.put(value.toByte())
                }
            }
            buffer.flip()
            return buffer
        }
        val corners = FloatArray(1200)
        val flow = FloatArray(2000)
        val first = frame(0)
        val firstCount = VulkanYuvPreprocessor.processGmcFrameDirect(
            first, 0, first.limit(), width, width, height, corners, flow,
        )
        check(firstCount > 4) { "Synthetic GMC frame produced too few corners: $firstCount" }
        val moved = frame(6)
        val secondCount = VulkanYuvPreprocessor.processGmcFrameDirect(
            moved, 0, moved.limit(), width, width, height, corners, flow,
        )
        check(secondCount > 4) { "Shifted synthetic GMC frame produced too few corners: $secondCount" }
        val dx = ArrayList<Double>()
        val dy = ArrayList<Double>()
        for (i in 0 until 400) {
            val base = i * 5
            if (flow[base + 4] > 0.5f) {
                dx += (flow[base + 2] - flow[base]).toDouble()
                dy += (flow[base + 3] - flow[base + 1]).toDouble()
            }
        }
        check(dx.size > 4) { "Synthetic LK returned too few valid correspondences: ${dx.size}" }
        fun median(values: List<Double>): Double {
            val sorted = values.sorted()
            return sorted[sorted.size / 2]
        }
        val medianDx = median(dx)
        val medianDy = median(dy)
        check(abs(medianDx - 3.0) < 1.0 && abs(medianDy) < 1.0) {
            "Synthetic +6px luma shift should produce about +3px half-res flow; observed dx=$medianDx dy=$medianDy"
        }
        return "corners=$firstCount/$secondCount,validLK=${dx.size},medianHalfFlow=${fmt(medianDx)}/${fmt(medianDy)}"
    }

    private fun frameChecksum(frame: ru.dronegcs.ai.core.VideoFrame): Long {
        val buffer = frame.planes.single().buffer.duplicate()
        val bytes = ByteArray(buffer.remaining())
        buffer.get(bytes)
        return CRC32().apply { update(bytes) }.value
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

    private fun fmt(value: Double) = "%.3f".format(Locale.US, value)
}
