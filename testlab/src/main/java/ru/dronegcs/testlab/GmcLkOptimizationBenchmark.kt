package ru.dronegcs.testlab

import android.content.Context
import android.os.Build
import android.os.Debug
import android.os.PowerManager
import android.os.SystemClock
import ru.dronegcs.ai.core.PixelFormat
import ru.dronegcs.ai.core.VideoFrame
import ru.dronegcs.ai.preprocess.VulkanYuvPreprocessor
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.zip.CRC32
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/** Test Lab-only interleaved A/B of the five shared-tree LK optimization families. */
internal object GmcLkOptimizationBenchmark {
    private const val FLOW_FLOATS = 2000
    private const val METRIC_FLOATS = 1600
    private const val BLOCK_FRAMES = 8

    private data class Config(
        val label: String,
        val workgroup: Int = 64,
        val tileMode: Int = 1,
        val vectorizedLoads: Boolean = false,
        val earlyExit: Boolean = true,
    )

    private data class Sample(
        val ptsNs: Long,
        val frameCrc: Long,
        val flowCrc: Long,
        val flow: FloatArray,
        val iterations: FloatArray,
        val wallMs: Double,
        val cpuMs: Double,
        val lkMs: Double,
        val valid: Int,
        val thermal: Int,
        val warp: FloatArray,
        val coverage: Int,
    )

    private data class PairQuality(
        val validMismatch: Int,
        val meanFlowDelta: Double,
        val maxFlowDelta: Double,
        val maxSourceDelta: Double,
        val coverageMismatch: Boolean,
        val warpLinearDelta: Double,
        val warpTranslationDelta: Double,
    ) {
        val accepted: Boolean
            get() = validMismatch == 0 && meanFlowDelta <= 0.02 && maxFlowDelta <= 0.25 &&
                maxSourceDelta <= 0.001 && !coverageMismatch &&
                warpLinearDelta <= 0.001 && warpTranslationDelta <= 0.25
    }

    private class Stop(message: String) : RuntimeException(message)

    fun run(context: Context, shouldStop: () -> Boolean): TestOutcome {
        val device = VulkanYuvPreprocessor.deviceInfo()
        if (!device.startsWith("READY | ")) return TestOutcome(TestStatus.SKIP, "Vulkan unavailable: $device")
        val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US).format(java.util.Date())
        val csv = File(context.filesDir, "gmc-lk-optimization-$stamp.csv")
        val baseline = Config("baseline-shared-tree")
        val variants = listOf(
            baseline to Config("tile-reuse", tileMode = 2),
            baseline to Config("workgroup-32", workgroup = 32),
            baseline to Config("workgroup-128", workgroup = 128),
            baseline to Config("vectorized-loads", vectorizedLoads = true),
            baseline to Config("incremental-tile", tileMode = 3),
            Config("full-30-iterations", earlyExit = false) to Config("convergence-early-exit"),
        )
        val summaries = ArrayList<String>()
        var totalFrames = 0
        try {
            configure(baseline)
            val synthetic = runSyntheticTranslation()
            csv.bufferedWriter().use { writer ->
                writer.appendLine(
                    "variant,mode,frame,pts_ns,frame_crc32,flow_crc32,gmc_wall_ms,caller_cpu_ms,lk_gpu_ms," +
                        "valid_flow,thermal_status,iter_l0,iter_l1,iter_l2,iter_l3,flow_mean_delta_px," +
                        "flow_max_delta_px,source_max_delta_px,coverage_cells,warp_a,warp_b,warp_tx,warp_c,warp_d,warp_ty," +
                        "warp_linear_delta,warp_translation_delta,quality",
                )
                variants.forEachIndexed { variantIndex, (referenceConfig, candidateConfig) ->
                    if (shouldStop()) throw Stop("Cancelled before ${candidateConfig.label}")
                    val stats = runInterleavedPair(
                        context, power, referenceConfig, candidateConfig, shouldStop,
                    ) { frameIndex, reference, candidate, quality ->
                        writer.appendLine(csvRow(candidateConfig.label, "reference", frameIndex, reference, quality))
                        writer.appendLine(csvRow(candidateConfig.label, "candidate", frameIndex, candidate, quality))
                        writer.flush()
                        totalFrames = maxOf(totalFrames, frameIndex + 1)
                        TestLabProgress.report(
                            "GMC LK optimization · ${candidateConfig.label}",
                            "frame=${frameIndex + 1} · LK=${fmt(candidate.lkMs)} ms · valid=${candidate.valid}",
                            variantIndex + 1, variants.size, frameIndex + 1, 0,
                        )
                    }
                    val speedup = if (stats.referenceLkMedian > 0.0 && stats.candidateLkMedian.isFinite()) {
                        (1.0 - stats.candidateLkMedian / stats.referenceLkMedian) * 100.0
                    } else Double.NaN
                    summaries += "${candidateConfig.label}: frames=${stats.frames}; " +
                        "LK p50/p95/max ref=${stats.referenceLkDistribution}; candidate=${stats.candidateLkDistribution} ms; " +
                        "speedup=${fmt(speedup)}%; GMC wall p50/p95/max ref=${stats.referenceWallDistribution}; candidate=${stats.candidateWallDistribution} ms; " +
                        "caller CPU p50/p95/max ref=${stats.referenceCpuDistribution}; candidate=${stats.candidateCpuDistribution} ms; " +
                        "iterations L0..L3 ref=${stats.iterationsReference}; candidate=${stats.iterationsCandidate}; " +
                        "flowDelta mean/max=${fmt(stats.meanFlowDelta)}/${fmt(stats.maxFlowDelta)} px; " +
                        "validMismatch=${stats.validMismatch}; sourceMax=${fmt(stats.maxSourceDelta)} px; " +
                        "coverageMismatch=${stats.coverageMismatch}; RANSAC warp linear/translation delta=" +
                        "${fmt(stats.warpLinearDelta)}/${fmt(stats.warpTranslationDelta)}; " +
                        "quality=${if (stats.accepted) "PASS" else "REJECTED"}"
                }
            }
            return TestOutcome(
                TestStatus.PASS,
                "benchmark=gmc-lk-optimization; source=testvideo-v1.mp4; syntheticRansac=${synthetic}; " +
                    "variants=${variants.size}; blockFrames=$BLOCK_FRAMES; interleavedOrder=AB/BA by block; " +
                    "productionPath=unchanged; subgroup=disabled; csv=${csv.name} (included in diagnostic ZIP)\n" +
                    summaries.joinToString("\n"),
            )
        } catch (stop: Stop) {
            return TestOutcome(TestStatus.SKIP, "${stop.message}; completedFrames=$totalFrames; csv=${csv.name}")
        } catch (error: Throwable) {
            return TestOutcome(
                if (shouldStop()) TestStatus.SKIP else TestStatus.FAIL,
                "${error.javaClass.simpleName}: ${error.message}\n" +
                    error.stackTraceToString().take(5000) + "\ncompletedFrames=$totalFrames; csv=${csv.name}",
            )
        } finally {
            VulkanYuvPreprocessor.resetGmcHistory()
            VulkanYuvPreprocessor.shutdown()
        }
    }

    private data class PairStats(
        val frames: Int,
        val referenceLkMedian: Double,
        val candidateLkMedian: Double,
        val referenceWallMedian: Double,
        val candidateWallMedian: Double,
        val referenceLkDistribution: String,
        val candidateLkDistribution: String,
        val referenceWallDistribution: String,
        val candidateWallDistribution: String,
        val referenceCpuDistribution: String,
        val candidateCpuDistribution: String,
        val iterationsReference: String,
        val iterationsCandidate: String,
        val validMismatch: Int,
        val meanFlowDelta: Double,
        val maxFlowDelta: Double,
        val maxSourceDelta: Double,
        val coverageMismatch: Boolean,
        val warpLinearDelta: Double,
        val warpTranslationDelta: Double,
        val accepted: Boolean,
    )

    private fun runInterleavedPair(
        context: Context,
        power: PowerManager,
        referenceConfig: Config,
        candidateConfig: Config,
        shouldStop: () -> Boolean,
        onPair: (Int, Sample, Sample, PairQuality) -> Unit,
    ): PairStats {
        val referenceSource = VirtualVideoSource(context)
        val candidateSource = VirtualVideoSource(context)
        val referenceLk = ArrayList<Double>()
        val candidateLk = ArrayList<Double>()
        val referenceWall = ArrayList<Double>()
        val candidateWall = ArrayList<Double>()
        val referenceCpu = ArrayList<Double>()
        val candidateCpu = ArrayList<Double>()
        val iterationReference = DoubleArray(4)
        val iterationCandidate = DoubleArray(4)
        var validMismatch = 0
        var sumFlowDelta = 0.0
        var compared = 0
        var maxFlowDelta = 0.0
        var maxSourceDelta = 0.0
        var coverageMismatch = false
        var warpLinearDelta = 0.0
        var warpTranslationDelta = 0.0
        var frameIndex = 0
        var blockIndex = 0
        try {
            while (true) {
                if (shouldStop()) throw Stop("Cancelled during ${candidateConfig.label} at frame $frameIndex")
                val aFrames = ArrayList<VideoFrame>(BLOCK_FRAMES)
                val bFrames = ArrayList<VideoFrame>(BLOCK_FRAMES)
                try {
                    var ended = false
                    for (slot in 0 until BLOCK_FRAMES) {
                        if (shouldStop()) throw Stop("Cancelled while decoding ${candidateConfig.label}")
                        val a = referenceSource.nextFrameOrNull()
                        val b = candidateSource.nextFrameOrNull()
                        if (a == null || b == null) {
                            check(a == null && b == null) { "A/B decoders reached different end positions" }
                            ended = true
                            break
                        }
                        check(a.timestampNs == b.timestampNs) {
                            "A/B decoders produced different source PTS at frame=$frameIndex"
                        }
                        aFrames += a
                        bFrames += b
                    }
                    if (aFrames.isEmpty()) break
                    val referenceFirst = blockIndex % 2 == 0
                    val referenceSamples: List<Sample>
                    val candidateSamples: List<Sample>
                    if (referenceFirst) {
                        referenceSamples = processBlock(aFrames, referenceConfig, power, shouldStop)
                        candidateSamples = processBlock(bFrames, candidateConfig, power, shouldStop)
                    } else {
                        candidateSamples = processBlock(bFrames, candidateConfig, power, shouldStop)
                        referenceSamples = processBlock(aFrames, referenceConfig, power, shouldStop)
                    }
                    check(referenceSamples.size == candidateSamples.size)
                    for (i in referenceSamples.indices) {
                        val a = referenceSamples[i]
                        val b = candidateSamples[i]
                        check(a.ptsNs == b.ptsNs && a.frameCrc == b.frameCrc) {
                            "A/B source mismatch at paired frame=$frameIndex"
                        }
                        val quality = compare(a, b)
                        val common = commonValidCount(a.flow, b.flow)
                        validMismatch += quality.validMismatch
                        sumFlowDelta += quality.meanFlowDelta * common
                        compared += common
                        maxFlowDelta = maxOf(maxFlowDelta, quality.maxFlowDelta)
                        maxSourceDelta = maxOf(maxSourceDelta, quality.maxSourceDelta)
                        coverageMismatch = coverageMismatch || quality.coverageMismatch
                        warpLinearDelta = maxOf(warpLinearDelta, quality.warpLinearDelta)
                        warpTranslationDelta = maxOf(warpTranslationDelta, quality.warpTranslationDelta)
                        if (a.lkMs.isFinite()) referenceLk += a.lkMs
                        if (b.lkMs.isFinite()) candidateLk += b.lkMs
                        referenceWall += a.wallMs
                        candidateWall += b.wallMs
                        referenceCpu += a.cpuMs
                        candidateCpu += b.cpuMs
                        for (level in 0..3) {
                            iterationReference[level] += a.iterations[level]
                            iterationCandidate[level] += b.iterations[level]
                        }
                        onPair(frameIndex, a, b, quality)
                        frameIndex++
                    }
                    blockIndex++
                    if (ended) break
                } finally {
                    aFrames.forEach { it.close() }
                    bFrames.forEach { it.close() }
                }
            }
        } finally {
            referenceSource.close()
            candidateSource.close()
        }
        check(frameIndex > 1) { "A/B benchmark decoded fewer than two paired frames" }
        val denominator = frameIndex.toDouble()
        val meanDelta = if (compared > 0) sumFlowDelta / compared else 0.0
        return PairStats(
            frames = frameIndex,
            referenceLkMedian = median(referenceLk),
            candidateLkMedian = median(candidateLk),
            referenceWallMedian = median(referenceWall),
            candidateWallMedian = median(candidateWall),
            referenceLkDistribution = distribution(referenceLk),
            candidateLkDistribution = distribution(candidateLk),
            referenceWallDistribution = distribution(referenceWall),
            candidateWallDistribution = distribution(candidateWall),
            referenceCpuDistribution = distribution(referenceCpu),
            candidateCpuDistribution = distribution(candidateCpu),
            iterationsReference = iterationReference.joinToString("/") { fmt(it / denominator) },
            iterationsCandidate = iterationCandidate.joinToString("/") { fmt(it / denominator) },
            validMismatch = validMismatch,
            meanFlowDelta = meanDelta,
            maxFlowDelta = maxFlowDelta,
            maxSourceDelta = maxSourceDelta,
            coverageMismatch = coverageMismatch,
            warpLinearDelta = warpLinearDelta,
            warpTranslationDelta = warpTranslationDelta,
            accepted = validMismatch == 0 && meanDelta <= 0.02 && maxFlowDelta <= 0.25 &&
                maxSourceDelta <= 0.001 && !coverageMismatch &&
                warpLinearDelta <= 0.001 && warpTranslationDelta <= 0.25,
        )
    }

    private fun processBlock(
        frames: List<VideoFrame>,
        config: Config,
        power: PowerManager,
        shouldStop: () -> Boolean,
    ): List<Sample> {
        configure(config)
        VulkanYuvPreprocessor.resetGmcHistory()
        val results = ArrayList<Sample>(frames.size)
        for ((index, frame) in frames.withIndex()) {
            if (shouldStop()) throw Stop("Cancelled during ${config.label} at block frame=$index")
            val thermal = thermalStatus(power)
            if (thermal >= 3) throw Stop("Thermal stop during ${config.label}: ${thermalName(thermal)}")
            check(frame.pixelFormat == PixelFormat.NV21 && frame.planes.size == 1) {
                "LK optimization benchmark requires packed NV21 frames"
            }
            val plane = frame.planes.single()
            val input = plane.buffer
            check(input.isDirect) { "GMC luma input must be a direct buffer" }
            val flow = FloatArray(FLOW_FLOATS + METRIC_FLOATS)
            val cpuStart = Debug.threadCpuTimeNanos()
            val wallStart = SystemClock.elapsedRealtimeNanos()
            val count = VulkanYuvPreprocessor.processGmcFrameDirect(
                input, input.position(), input.limit(), plane.rowStride, frame.width, frame.height, flow,
            )
            val wallMs = (SystemClock.elapsedRealtimeNanos() - wallStart) / 1e6
            val cpuEnd = Debug.threadCpuTimeNanos()
            val cpuMs = if (cpuStart >= 0L && cpuEnd >= cpuStart) (cpuEnd - cpuStart) / 1e6 else 0.0
            check(count in 0..400) {
                "GMC failed in ${config.label} at block frame=$index: ${VulkanYuvPreprocessor.gmcStatus()}"
            }
            val flowRecords = flow.copyOfRange(0, FLOW_FLOATS)
            val warp = estimateRansacWarp(flowRecords)
            val timing = VulkanYuvPreprocessor.gmcTimingInfo()
            val lkMs = Regex("lk:([0-9.]+)").find(timing)?.groupValues?.get(1)?.toDoubleOrNull() ?: Double.NaN
            val iterationAverages = FloatArray(4) { level ->
                ((0 until 400).sumOf { point -> flow[FLOW_FLOATS + point * 4 + level].toDouble() } / 400.0).toFloat()
            }
            results += Sample(
                ptsNs = frame.timestampNs,
                frameCrc = frameChecksum(frame),
                flowCrc = flowChecksum(flowRecords),
                flow = flowRecords,
                iterations = iterationAverages,
                wallMs = wallMs,
                cpuMs = cpuMs,
                lkMs = lkMs,
                valid = (0 until 400).count { flowRecords[it * 5 + 4] > 0.5f },
                thermal = thermal,
                warp = warp,
                coverage = cornerCoverage(flowRecords, frame.width, frame.height),
            )
        }
        return results
    }

    private fun configure(config: Config) {
        check(VulkanYuvPreprocessor.setGmcLkWorkgroupSize(config.workgroup)) {
            "Cannot select LK workgroup ${config.workgroup}: ${VulkanYuvPreprocessor.gmcStatus()}"
        }
        check(VulkanYuvPreprocessor.setGmcLkTileMode(config.tileMode)) {
            "Cannot select LK tile mode ${config.tileMode}: ${VulkanYuvPreprocessor.gmcStatus()}"
        }
        check(VulkanYuvPreprocessor.setGmcLkVectorizedLoads(config.vectorizedLoads)) {
            "Cannot select LK vectorized loads=${config.vectorizedLoads}: ${VulkanYuvPreprocessor.gmcStatus()}"
        }
        check(VulkanYuvPreprocessor.setGmcLkEarlyExit(config.earlyExit)) {
            "Cannot select LK early exit=${config.earlyExit}: ${VulkanYuvPreprocessor.gmcStatus()}"
        }
    }

    private fun compare(a: Sample, b: Sample): PairQuality {
        var mismatch = 0
        var sum = 0.0
        var count = 0
        var maxDelta = 0.0
        var maxSource = 0.0
        for (i in 0 until 400) {
            val p = i * 5
            val sourceDelta = hypot((a.flow[p] - b.flow[p]).toDouble(), (a.flow[p + 1] - b.flow[p + 1]).toDouble())
            maxSource = maxOf(maxSource, sourceDelta)
            val av = a.flow[p + 4] > 0.5f
            val bv = b.flow[p + 4] > 0.5f
            if (av != bv) mismatch++
            if (av && bv) {
                val delta = hypot((a.flow[p + 2] - b.flow[p + 2]).toDouble(), (a.flow[p + 3] - b.flow[p + 3]).toDouble())
                sum += delta
                maxDelta = maxOf(maxDelta, delta)
                count++
            }
        }
        val warpLinear = maxOf(
            abs(a.warp[0] - b.warp[0]).toDouble(),
            abs(a.warp[1] - b.warp[1]).toDouble(),
            abs(a.warp[3] - b.warp[3]).toDouble(),
            abs(a.warp[4] - b.warp[4]).toDouble(),
        )
        val warpTranslation = maxOf(abs(a.warp[2] - b.warp[2]).toDouble(), abs(a.warp[5] - b.warp[5]).toDouble())
        return PairQuality(
            validMismatch = mismatch,
            meanFlowDelta = if (count > 0) sum / count else 0.0,
            maxFlowDelta = maxDelta,
            maxSourceDelta = maxSource,
            coverageMismatch = a.coverage != b.coverage,
            warpLinearDelta = warpLinear,
            warpTranslationDelta = warpTranslation,
        )
    }

    private fun csvRow(label: String, mode: String, frame: Int, sample: Sample, q: PairQuality): String =
        listOf(
            label, mode, frame.toString(), sample.ptsNs.toString(), sample.frameCrc.toString(), sample.flowCrc.toString(),
            fmt(sample.wallMs), fmt(sample.cpuMs), fmt(sample.lkMs), sample.valid.toString(), sample.thermal.toString(),
            *sample.iterations.map { fmt(it.toDouble()) }.toTypedArray(),
            fmt(q.meanFlowDelta), fmt(q.maxFlowDelta), fmt(q.maxSourceDelta), Integer.bitCount(sample.coverage).toString(),
            *sample.warp.map { fmt(it.toDouble()) }.toTypedArray(),
            fmt(q.warpLinearDelta), fmt(q.warpTranslationDelta), if (q.accepted) "PASS" else "REJECTED",
        ).joinToString(",")

    private fun runSyntheticTranslation(): String {
        val width = 320
        val height = 240
        fun frame(shift: Int): ByteBuffer {
            val buffer = ByteBuffer.allocateDirect(width * height)
            for (y in 0 until height) for (x in 0 until width) {
                val sx = (x + width - shift % width) % width
                buffer.put(((sx / 7 * 37 + y / 5 * 91 + (sx * y) % 13) % 256).toByte())
            }
            buffer.flip()
            return buffer
        }
        VulkanYuvPreprocessor.resetGmcHistory()
        val flow = FloatArray(FLOW_FLOATS + METRIC_FLOATS)
        val first = frame(0)
        check(VulkanYuvPreprocessor.processGmcFrameDirect(first, 0, first.limit(), width, width, height, flow) >= 0)
        val moved = frame(6)
        check(VulkanYuvPreprocessor.processGmcFrameDirect(moved, 0, moved.limit(), width, width, height, flow) > 4)
        val dx = ArrayList<Double>()
        val dy = ArrayList<Double>()
        for (i in 0 until 400) {
            val p = i * 5
            if (flow[p + 4] > 0.5f) {
                dx += (flow[p + 2] - flow[p]).toDouble()
                dy += (flow[p + 3] - flow[p + 1]).toDouble()
            }
        }
        check(dx.size > 4)
        val medianDx = median(dx)
        val medianDy = median(dy)
        val warp = estimateRansacWarp(flow.copyOfRange(0, FLOW_FLOATS))
        check(abs(medianDx - 3.0) < 1.0 && abs(medianDy) < 1.0) {
            "Synthetic +6px shift should produce about +3px half-resolution flow; observed $medianDx/$medianDy"
        }
        check(abs(warp[2] - 6f) < 1.5f && abs(warp[5]) < 1.0f) {
            "CPU RANSAC should recover +6px full-resolution translation; observed tx=${warp[2]} ty=${warp[5]}"
        }
        return "validLK=${dx.size}; medianHalfFlow=${fmt(medianDx)}/${fmt(medianDy)}; " +
            "ransacFullTranslation=${fmt(warp[2].toDouble())}/${fmt(warp[5].toDouble())}"
    }

    private fun estimateRansacWarp(flow: FloatArray): FloatArray {
        val pairs = FloatArray(1600)
        var count = 0
        for (i in 0 until 400) {
            val p = i * 5
            if (flow[p + 4] > 0.5f) {
                val base = count * 4
                pairs[base] = flow[p]
                pairs[base + 1] = flow[p + 1]
                pairs[base + 2] = flow[p + 2]
                pairs[base + 3] = flow[p + 3]
                count++
            }
        }
        val warp = FloatArray(6)
        check(UltralyticsTrackerNative.nativeEstimateGmcWarp(pairs.copyOf(count * 4), warp) == 0) {
            "Rust CPU RANSAC warp estimation failed"
        }
        return warp
    }

    private fun cornerCoverage(flow: FloatArray, width: Int, height: Int): Int {
        var occupiedMask = 0
        val halfWidth = (width / 2f).coerceAtLeast(1f)
        val halfHeight = (height / 2f).coerceAtLeast(1f)
        for (i in 0 until 400) {
            val p = i * 5
            val x = (flow[p] / halfWidth * 4f).toInt().coerceIn(0, 3)
            val y = (flow[p + 1] / halfHeight * 4f).toInt().coerceIn(0, 3)
            occupiedMask = occupiedMask or (1 shl (y * 4 + x))
        }
        return occupiedMask
    }

    private fun commonValidCount(a: FloatArray, b: FloatArray): Int =
        (0 until 400).count { a[it * 5 + 4] > 0.5f && b[it * 5 + 4] > 0.5f }

    private fun frameChecksum(frame: VideoFrame): Long {
        val buffer = frame.planes.single().buffer.duplicate()
        val crc = CRC32()
        val chunk = ByteArray(minOf(16 * 1024, buffer.remaining()))
        while (buffer.hasRemaining()) {
            val count = minOf(chunk.size, buffer.remaining())
            buffer.get(chunk, 0, count)
            crc.update(chunk, 0, count)
        }
        return crc.value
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

    private fun median(values: List<Double>): Double = percentile(values, 0.50)

    private fun percentile(values: List<Double>, fraction: Double): Double {
        if (values.isEmpty()) return Double.NaN
        val sorted = values.sorted()
        return sorted[((sorted.size - 1) * fraction).roundToInt().coerceIn(0, sorted.lastIndex)]
    }

    private fun distribution(values: List<Double>): String =
        "${fmt(percentile(values, 0.50))}/${fmt(percentile(values, 0.95))}/${fmt(values.filter { it.isFinite() }.maxOrNull() ?: Double.NaN)}"

    private fun fmt(value: Double) = if (value.isFinite()) "%.4f".format(Locale.US, value) else "n/a"
}
