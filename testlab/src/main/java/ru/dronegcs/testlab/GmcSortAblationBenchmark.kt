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
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import kotlin.math.roundToInt

/** Test Lab-only same-frame comparison of reference and fused GPU bitonic networks. */
internal object GmcSortAblationBenchmark {
    private data class Result(
        val label: String,
        val checksums: List<Long>,
        val ptsNs: List<Long>,
        val flowCrc32: List<Long>,
        val wallMs: List<Double>,
        val cpuMs: List<Double>,
        val sortMs: List<Double>,
        val validFlow: List<Double>,
        val lastStages: String,
        val thermalEnd: Int,
    )

    fun run(context: Context, shouldStop: () -> Boolean): TestOutcome {
        val device = VulkanYuvPreprocessor.deviceInfo()
        if (!device.startsWith("READY | ")) {
            return TestOutcome(TestStatus.SKIP, "Vulkan unavailable: $device")
        }
        val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val runStamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US)
            .format(java.util.Date())
        val csv = File(context.filesDir, "gmc-sort-ablation-$runStamp.csv")
        val results = ArrayList<Result>()
        val flow = FloatArray(2000)
        try {
            csv.bufferedWriter().use { writer ->
                writer.appendLine("sort_mode,frame,pts_ns,frame_crc32,flow_crc32,gmc_wall_ms,caller_cpu_ms,valid_flow,thermal_status,gpu_stage_ms")
                for ((mode, label) in listOf(0 to "reference-bitonic", 1 to "fused-workgroup-bitonic")) {
                    if (shouldStop()) return TestOutcome(TestStatus.SKIP, "Cancelled before $label")
                    check(VulkanYuvPreprocessor.setGmcSortMode(mode)) {
                        "Unable to initialize/select GMC sort mode=$mode: ${VulkanYuvPreprocessor.gmcStatus()}"
                    }
                    VulkanYuvPreprocessor.resetGmcHistory()
                    val source = VirtualVideoSource(context)
                    val checksums = ArrayList<Long>()
                    val ptsNs = ArrayList<Long>()
                    val flowChecksums = ArrayList<Long>()
                    val wall = ArrayList<Double>()
                    val cpu = ArrayList<Double>()
                    val sort = ArrayList<Double>()
                    val valid = ArrayList<Double>()
                    var lastStages = "gpuTimestamp=not-run"
                    var thermalEnd = thermalStatus(power)
                    try {
                        while (true) {
                            if (shouldStop()) return TestOutcome(TestStatus.SKIP, "Cancelled during $label at frame ${checksums.size}")
                            thermalEnd = thermalStatus(power)
                            if (thermalEnd >= 3) return TestOutcome(TestStatus.SKIP, "Thermal stop during $label: ${thermalName(thermalEnd)}")
                            val frame = source.nextFrameOrNull() ?: break
                            try {
                                check(frame.pixelFormat == PixelFormat.NV21 && frame.planes.size == 1) {
                                    "Sort ablation requires packed NV21 frames"
                                }
                                val plane = frame.planes.single()
                                val input = plane.buffer
                                check(input.isDirect) { "GMC luma input must be direct" }
                                val cpuStart = Debug.threadCpuTimeNanos()
                                val wallStart = SystemClock.elapsedRealtimeNanos()
                                val count = VulkanYuvPreprocessor.processGmcFrameDirect(
                                    input, input.position(), input.limit(), plane.rowStride,
                                    frame.width, frame.height, flow,
                                )
                                val elapsed = (SystemClock.elapsedRealtimeNanos() - wallStart) / 1e6
                                val cpuEnd = Debug.threadCpuTimeNanos()
                                val cpuElapsed = if (cpuStart >= 0L && cpuEnd >= cpuStart) (cpuEnd - cpuStart) / 1e6 else 0.0
                                check(count in 0..400) {
                                    "$label GMC failed at frame=${checksums.size}: ${VulkanYuvPreprocessor.gmcStatus()}"
                                }
                                val validCount = (0 until 400).count { flow[it * 5 + 4] > 0.5f }
                                lastStages = VulkanYuvPreprocessor.gmcTimingInfo()
                                val sortMs = Regex("sortSelect:([0-9.]+)").find(lastStages)
                                    ?.groupValues?.get(1)?.toDoubleOrNull() ?: Double.NaN
                                val checksum = checksum(frame)
                                val flowChecksum = flowChecksum(flow)
                                checksums += checksum
                                ptsNs += frame.timestampNs
                                flowChecksums += flowChecksum
                                wall += elapsed
                                cpu += cpuElapsed
                                sort += sortMs
                                valid += validCount.toDouble()
                                writer.appendLine(
                                    listOf(
                                        label, checksums.lastIndex.toString(), frame.timestampNs.toString(),
                                        checksum.toString(), flowChecksum.toString(), fmt(elapsed), fmt(cpuElapsed), validCount.toString(),
                                        thermalEnd.toString(), lastStages.replace(',', '|'),
                                    ).joinToString(","),
                                )
                                writer.flush()
                            } finally {
                                frame.close()
                            }
                        }
                    } finally {
                        source.close()
                    }
                    check(checksums.size > 1) { "$label decoded fewer than two frames" }
                    check(valid.drop(1).any { it > 4.0 }) { "$label produced insufficient LK flow" }
                    results += Result(label, checksums, ptsNs, flowChecksums, wall, cpu, sort, valid, lastStages, thermalEnd)
                }
            }
            check(results.size == 2)
            check(results[0].checksums == results[1].checksums && results[0].ptsNs == results[1].ptsNs &&
                results[0].flowCrc32 == results[1].flowCrc32) {
                "Sort variants differ in source frames, PTS order or resulting 400-point LK flow"
            }
            val report = results.joinToString("\n") { result ->
                "mode=${result.label}; frames=${result.checksums.size}; " +
                    "gmcWallMs[p50/p95/max]=${stats(result.wallMs)}; " +
                    "gpuSortSelectMs[p50/p95/max]=${stats(result.sortMs.filter { it.isFinite() })}; " +
                    "callerCpuMs[p50/p95/max]=${stats(result.cpuMs)}; " +
                    "validLK[p50/p95/max]=${stats(result.validFlow)}; " +
                    "lastGpuStages=${result.lastStages}; thermalEnd=${thermalName(result.thermalEnd)}"
            }
            return TestOutcome(
                TestStatus.PASS,
                "benchmark=gmc-sort-ablation; source=testvideo-v1.mp4; sameFrameCRC=yes; " +
                    "modes=reference-bitonic|fused-workgroup-bitonic; gpuOnlySelection=yes; " +
                    "csv=${csv.name} (Test Lab files; retained across runs and included in diagnostic ZIP)\n$report",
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

    private fun fmt(value: Double) = if (value.isFinite()) "%.3f".format(Locale.US, value) else "n/a"
}