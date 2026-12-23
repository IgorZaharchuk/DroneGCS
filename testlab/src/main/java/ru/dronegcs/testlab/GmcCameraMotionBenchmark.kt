package ru.dronegcs.testlab

import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import ru.dronegcs.ai.backend.litert.UltralyticsTrackerNative
import ru.dronegcs.ai.core.Detection
import ru.dronegcs.ai.core.NormalizedBox
import ru.dronegcs.ai.preprocess.VulkanYuvPreprocessor
import java.io.BufferedWriter
import java.io.File
import java.nio.ByteBuffer
import java.util.Locale
import kotlin.math.*

/**
 * Test Lab-only synthetic camera-motion qualification for the GPU LK -> Rust RANSAC path.
 *
 * The source clip remains unchanged. Each decoded Y plane is resampled through a deterministic
 * virtual-camera similarity transform. The exact inter-frame transform is retained as ground truth.
 * This is a controlled affine-motion test, not a substitute for parallax/rolling-shutter flight data.
 */
internal object GmcCameraMotionBenchmark {
    private const val WARMUP = 8
    private const val MEASURE = 80
    private const val TARGET_WIDTH = 1440
    private const val TARGET_HEIGHT = 1080
    private const val POINTS = 400
    private const val FLOW_STRIDE = 5
    private const val FLOW_SIZE = 3600
    private const val FULL_FLOW_SIZE = POINTS * FLOW_STRIDE

    private data class Pose(
        val scale: Double,
        val angle: Double,
        val shiftX: Double,
        val shiftY: Double,
        val width: Int,
        val height: Int,
    ) {
        val a = scale * cos(angle)
        val b = scale * sin(angle)
        val tx = width * 0.5 + shiftX - a * width * 0.5 + b * height * 0.5
        val ty = height * 0.5 + shiftY - b * width * 0.5 - a * height * 0.5

        fun map(x: Double, y: Double): Pair<Double, Double> =
            (a * x - b * y + tx) to (b * x + a * y + ty)

        fun deltaFrom(previous: Pose): GroundTruth {
            val ratio = scale / previous.scale
            val angleDelta = angle - previous.angle
            val da = ratio * cos(angleDelta)
            val db = ratio * sin(angleDelta)
            val dx = tx - (da * previous.tx - db * previous.ty)
            val dy = ty - (db * previous.tx + da * previous.ty)
            return GroundTruth(da, db, dx, dy)
        }
    }

    private data class GroundTruth(val a: Double, val b: Double, val tx: Double, val ty: Double)
    private data class Estimate(
        val inliers: Int, val pairs: Int, val a: Double, val b: Double,
        val tx: Double, val ty: Double, val meanErrorPx: Double,
    )
    private data class Scenario(val name: String, val pose: (Int, Int, Int) -> Pose)
    private data class ScenarioResult(
        val name: String,
        val wall: List<Double>,
        val gpuLk: List<Double>,
        val valid: List<Double>,
        val inlierRatio: List<Double>,
        val inliers: List<Double>,
        val ransacCallMs: List<Double>,
        val trackerUpdateMs: List<Double>,
        val translationError: List<Double>,
        val angleError: List<Double>,
        val scaleError: List<Double>,
        val warpError: List<Double>,
        val ransacSuccess: Int,
        val measuredFrames: Int,
        val trackObserved: Int,
        val trackMisses: Int,
        val trackIdSwitches: Int,
        val finalThermal: Int,
    )

    private class BenchmarkStop(message: String) : RuntimeException(message)

    private val scenarios = listOf(
        Scenario("pan-sweep") { f, w, h ->
            Pose(1.0, 0.0, 55.0 * sin(f * 0.055), 18.0 * sin(f * 0.035), w, h)
        },
        Scenario("fast-pan") { f, w, h ->
            Pose(1.0, 0.0, f * 2.2, f * 0.42, w, h)
        },
        Scenario("yaw-roll") { f, w, h ->
            Pose(1.0, Math.toRadians(f * 0.12), 0.0, 0.0, w, h)
        },
        Scenario("zoom-in") { f, w, h ->
            Pose(1.0 + f * 0.0015, 0.0, 0.0, 0.0, w, h)
        },
        Scenario("combined-maneuver") { f, w, h ->
            Pose(
                1.0 + f * 0.001 + 0.008 * sin(f * 0.07),
                Math.toRadians(f * 0.07 + 0.8 * sin(f * 0.06)),
                f * 1.1 + 12.0 * sin(f * 0.08),
                f * 0.4 + 8.0 * sin(f * 0.05),
                w, h,
            )
        },
        Scenario("jitter-reversal") { f, w, h ->
            Pose(
                1.0 + 0.012 * sin(f * 0.11),
                Math.toRadians(1.4 * sin(f * 0.15)),
                28.0 * sin(f * 0.22),
                14.0 * sin(f * 0.17),
                w, h,
            )
        },
    )

    fun run(context: Context, shouldStop: () -> Boolean): TestOutcome {
        if (!VulkanYuvPreprocessor.deviceInfo().startsWith("READY | ")) {
            return TestOutcome(TestStatus.SKIP, "Vulkan unavailable")
        }
        val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val thermal = thermal(power)
        if (thermal >= 3) {
            return TestOutcome(TestStatus.SKIP, "Thermal guard before synthetic motion test: ${thermalName(thermal)}")
        }
        val csv = File(context.filesDir, "gmc-camera-motion-benchmark.csv")
        val results = ArrayList<ScenarioResult>(scenarios.size)
        var complete = false
        try {
            check(VulkanYuvPreprocessor.setGmcLkTileMode(3))
            check(VulkanYuvPreprocessor.setGmcLkVectorizedLoads(false))
            check(VulkanYuvPreprocessor.setGmcLkWorkgroupSize(128))
            check(VulkanYuvPreprocessor.setGmcLkEarlyExit(false))
            csv.bufferedWriter().use { writer ->
                writer.appendLine(
                    "scenario,frame,warp_cpu_ms,wall_ms,gpu_lk_ms,gpu_pipeline_diagnostics,valid_lk,ransac_ok,ransac_pairs,ransac_inliers,inlier_ratio," +
                        "ransac_mean_inlier_error_px,gt_a,gt_b,gt_tx,gt_ty,est_a,est_b,est_tx,est_ty," +
                        "translation_error_px,angle_error_deg,scale_error_pct,warp_mae_px,ransac_call_ms," +
                        "tracker_update_ms,track_id,track_stable,thermal"
                )
                scenarios.forEachIndexed { index, scenario ->
                    if (shouldStop()) throw BenchmarkStop("Cancelled before ${scenario.name}")
                    if (thermal(power) >= 3) throw BenchmarkStop("Thermal guard before ${scenario.name}: ${thermalName(thermal(power))}")
                    val result = runScenario(context, power, scenario, index, writer, shouldStop)
                    results += result
                    if (result.finalThermal >= 3) throw BenchmarkStop(
                        "Thermal guard after ${scenario.name}: ${thermalName(result.finalThermal)}"
                    )
                }
            }
            complete = true
            val summary = results.joinToString(" | ") { r ->
                "${r.name}: wall p50/p95/max=${stats(r.wall)} ms; GPU-LK=${stats(r.gpuLk)} ms; " +
                    "validLK p50=${fmt(pct(r.valid, .50))}; RANSAC=${r.ransacSuccess}/${r.measuredFrames}; " +
                    "inlierRatio p50=${fmt(pct(r.inlierRatio, .50) * 100.0)}%; " +
                    "inliers p50=${fmt(pct(r.inliers, .50))}; " +
                    "RustRansacDiagnosticCallMs=${stats(r.ransacCallMs)}; " +
                    "TrackerUpdateInclRansacMs=${stats(r.trackerUpdateMs)}; " +
                    "translationError p50/p95=${stats(r.translationError)} px; " +
                    "angleError p50/p95=${stats(r.angleError)} deg; " +
                    "scaleError p50/p95=${stats(r.scaleError)}%; " +
                    "warpMAE p50/p95=${stats(r.warpError)} px; " +
                    "trackObserved=${r.trackObserved}; trackMisses=${r.trackMisses}; IDSwitches=${r.trackIdSwitches}"
            }
            return TestOutcome(
                TestStatus.PASS,
                "GMC_CAMERA_MOTION_BENCHMARK device=${Build.MODEL}; source=testvideo-v1.mp4; " +
                    "virtualCamera=deterministic-similarity; output=1440x1080-center-crop-luma; warmup=$WARMUP; " +
                    "measured=$MEASURE/scenario; scenarios=pan-sweep|fast-pan|yaw-roll|zoom-in|combined-maneuver|jitter-reversal; " +
                    "LK=WG128/tileMode3/scalar/full30; RANSAC=production-Rust-implementation; " +
                    "groundTruth=exact-interframe-similarity; tracker=synthetic-single-object; CSV=${csv.name}\n$summary",
            )
        } catch (stop: BenchmarkStop) {
            return TestOutcome(TestStatus.SKIP, "${stop.message}; completedScenarios=${results.size}; partialCSV=${csv.name}")
        } catch (error: Throwable) {
            return TestOutcome(
                if (shouldStop()) TestStatus.SKIP else TestStatus.FAIL,
                "${error.javaClass.simpleName}: ${error.message}; partialCSV=${csv.name}",
            )
        } finally {
            runCatching { VulkanYuvPreprocessor.setGmcLkEarlyExit(false) }
            runCatching { VulkanYuvPreprocessor.setGmcLkWorkgroupSize(128) }
            runCatching { VulkanYuvPreprocessor.setGmcLkTileMode(3) }
            runCatching { VulkanYuvPreprocessor.setGmcLkVectorizedLoads(false) }
            runCatching { VulkanYuvPreprocessor.shutdown() }
            if (!complete) TestLabProgress.report(
                "GMC camera motion", "Interrupted; partial CSV retained", results.size, scenarios.size,
            )
        }
    }

    private fun runScenario(
        context: Context,
        power: PowerManager,
        scenario: Scenario,
        scenarioIndex: Int,
        writer: BufferedWriter,
        shouldStop: () -> Boolean,
    ): ScenarioResult {
        val wall = ArrayList<Double>(MEASURE)
        val gpuLk = ArrayList<Double>(MEASURE)
        val valid = ArrayList<Double>(MEASURE)
        val inlierRatios = ArrayList<Double>(MEASURE)
        val inlierCounts = ArrayList<Double>(MEASURE)
        val ransacCallTimes = ArrayList<Double>(MEASURE)
        val trackerUpdateTimes = ArrayList<Double>(MEASURE)
        val translationErrors = ArrayList<Double>(MEASURE)
        val angleErrors = ArrayList<Double>(MEASURE)
        val scaleErrors = ArrayList<Double>(MEASURE)
        val warpErrors = ArrayList<Double>(MEASURE)
        var ransacSuccess = 0
        var trackObserved = 0
        var trackMisses = 0
        var trackIdSwitches = 0
        var firstTrackId: Long? = null
        var finalThermal = thermal(power)
        val flow = FloatArray(FLOW_SIZE)
        val ransacOutput = FloatArray(8)
        val compactFlow = FloatArray(FULL_FLOW_SIZE)

        VulkanYuvPreprocessor.resetGmcHistory()
        UltralyticsTrackerSession().use { tracker ->
            VirtualVideoSource(context).use { source ->
                val outWidth = minOf(TARGET_WIDTH, source.sourceWidth)
                val outHeight = minOf(TARGET_HEIGHT, source.sourceHeight)
                require(outWidth == TARGET_WIDTH && outHeight == TARGET_HEIGHT) {
                    "Synthetic GMC requires at least ${TARGET_WIDTH}x${TARGET_HEIGHT}; source is ${source.sourceWidth}x${source.sourceHeight}"
                }
                val warped = ByteBuffer.allocateDirect(outWidth * outHeight)
                var previousPose: Pose? = null
                for (frameNo in 0 until WARMUP + MEASURE) {
                    if (shouldStop()) throw BenchmarkStop("Cancelled in ${scenario.name}")
                    finalThermal = thermal(power)
                    if (finalThermal >= 3) throw BenchmarkStop(
                        "Thermal guard in ${scenario.name} at frame $frameNo: ${thermalName(finalThermal)}"
                    )
                    val frame = source.nextFrameOrNull()
                        ?: throw BenchmarkStop("Video ended during ${scenario.name} at frame $frameNo")
                    try {
                        require(frame.planes.size == 3) {
                            "GMC source must be decoded as YUV_420_888 with Y, U and V planes; got ${frame.planes.size}"
                        }
                        val lumaPlane = frame.planes[0]
                        require(lumaPlane.pixelStride == 1) {
                            "GMC luma plane must have pixelStride=1; got ${lumaPlane.pixelStride}"
                        }
                        val input = lumaPlane.buffer.slice()
                        val pose = scenario.pose(frameNo, outWidth, outHeight)
                        val warpStarted = SystemClock.elapsedRealtimeNanos()
                        warpLuma(
                            input, frame.width, frame.height, lumaPlane.rowStride,
                            warped, outWidth, outHeight, pose,
                        )
                        val warpCpuMs = elapsedMs(warpStarted)
                        java.util.Arrays.fill(flow, 0f)
                        val start = SystemClock.elapsedRealtimeNanos()
                        val selected = VulkanYuvPreprocessor.processGmcFrameDirect(
                            warped, 0, warped.limit(), outWidth, outWidth, outHeight, flow,
                        )
                        val wallMs = elapsedMs(start)
                        check(selected >= 0) { "GPU GMC failed: ${VulkanYuvPreprocessor.gmcStatus()}" }
                        val timing = VulkanYuvPreprocessor.gmcTimingInfo()
                        check(timing.startsWith("gpuSubmit=ok;gpuFence=signaled;gpuTimestampMs=") &&
                            !timing.contains("unsupported") && !timing.contains("read-failed")) {
                            "GPU submit/fence/timestamp evidence unavailable: $timing"
                        }
                        val dispatchText = timing.substringAfter(";dispatches=", "").substringBefore(";")
                        check(dispatchText.isNotBlank()) { "Missing Vulkan dispatch counters: $timing" }
                        val dispatchCounts = dispatchText.split(",").mapNotNull { item ->
                            val parts = item.split(":", limit = 2)
                            if (parts.size == 2) parts[0] to parts[1].toIntOrNull() else null
                        }.toMap()
                        val requiredDispatchStages = if (frameNo == 0) {
                            listOf("cornerResponse", "sort", "pyramid", "scharr")
                        } else {
                            listOf("cornerResponse", "sort", "pyramid", "scharr", "lk")
                        }
                        for (stage in requiredDispatchStages) {
                            check((dispatchCounts[stage] ?: 0) > 0) {
                                "Required Vulkan stage did not dispatch: $stage; $timing"
                            }
                        }
                        for (stage in listOf("cornerResponse", "sorting", "pyramid", "scharr", "lk")) {
                            val stageMs = Regex("(?:^|[,;])" + stage + ":([0-9]+(?:\\.[0-9]+)?)")
                                .find(timing)?.groupValues?.get(1)?.toDoubleOrNull()
                            check(stageMs != null && stageMs >= 0.0) {
                                "Missing GPU timestamp for $stage: $timing"
                            }
                        }
                        val lkMs = Regex("(?:^|[,;])lk:([0-9]+\\.[0-9]+)").find(timing)
                            ?.groupValues?.get(1)?.toDoubleOrNull()
                            ?: error("Missing GPU LK timestamp: $timing")
                        val validCount = (0 until POINTS).count { flow[it * FLOW_STRIDE + 4] > .5f }

                        val truth = previousPose?.let { pose.deltaFrom(it) }
                        val estimateStarted = SystemClock.elapsedRealtimeNanos()
                        System.arraycopy(flow, 0, compactFlow, 0, FULL_FLOW_SIZE)
                        val nativeStatus = UltralyticsTrackerNative.nativeEstimateGmc(compactFlow, ransacOutput)
                        check(nativeStatus == 0) { "Rust GMC RANSAC diagnostics JNI failed: $nativeStatus" }
                        val ransacMs = elapsedMs(estimateStarted)
                        val estimate = if (ransacOutput[0] > .5f) Estimate(
                            inliers = ransacOutput[1].roundToInt(),
                            pairs = ransacOutput[7].roundToInt(),
                            a = ransacOutput[2].toDouble(),
                            b = ransacOutput[3].toDouble(),
                            tx = ransacOutput[4].toDouble(),
                            ty = ransacOutput[5].toDouble(),
                            meanErrorPx = ransacOutput[6].toDouble(),
                        ) else null

                        val detection = syntheticDetection(pose, outWidth, outHeight)
                        val trackerStarted = SystemClock.elapsedRealtimeNanos()
                        val tracks = tracker.update(
                            ptsNs = 1_000_000_000L + frameNo * 33_333_333L,
                            frameWidth = outWidth,
                            frameHeight = outHeight,
                            detections = listOf(detection),
                            p3Descriptors = null,
                            gmcFlowRows = compactFlow,
                        )
                        val trackerMs = elapsedMs(trackerStarted)
                        val trackId = tracks.firstOrNull()?.trackId
                        var stable = false
                        if (trackId != null) {
                            val first = firstTrackId
                            if (first == null) firstTrackId = trackId
                            else if (frameNo >= WARMUP && trackId != first) trackIdSwitches++
                            if (frameNo >= WARMUP) trackObserved++
                            stable = trackId == firstTrackId
                        } else if (frameNo >= WARMUP) {
                            trackMisses++
                        }

                        if (frameNo >= WARMUP) {
                            wall += wallMs
                            gpuLk += lkMs
                            valid += validCount.toDouble()
                            ransacCallTimes += ransacMs
                            trackerUpdateTimes += trackerMs
                            if (estimate != null && truth != null) {
                                ransacSuccess++
                                inlierRatios += estimate.inliers.toDouble() / estimate.pairs.coerceAtLeast(1)
                                inlierCounts += estimate.inliers.toDouble()
                                val translationError = hypot(estimate.tx - truth.tx, estimate.ty - truth.ty)
                                val estimatedAngle = atan2(estimate.b, estimate.a)
                                val truthAngle = atan2(truth.b, truth.a)
                                val angleError = abs(wrapAngle(estimatedAngle - truthAngle)) * 180.0 / PI
                                val estimatedScale = hypot(estimate.a, estimate.b)
                                val truthScale = hypot(truth.a, truth.b)
                                val scaleError = abs(estimatedScale - truthScale) / truthScale.coerceAtLeast(1e-9) * 100.0
                                val warpError = warpMae(estimate, truth, outWidth, outHeight)
                                translationErrors += translationError
                                angleErrors += angleError
                                scaleErrors += scaleError
                                warpErrors += warpError
                            }
                            writer.appendLine(
                                listOf(
                                    scenario.name, frameNo - WARMUP, fmt(warpCpuMs), fmt(wallMs), fmt(lkMs), csv(timing), validCount,
                                    if (estimate == null) 0 else 1,
                                    estimate?.pairs ?: 0, estimate?.inliers ?: 0,
                                    estimate?.let { fmt(it.inliers.toDouble() / it.pairs.coerceAtLeast(1)) } ?: "",
                                    estimate?.let { fmt(it.meanErrorPx) } ?: "",
                                    truth?.let { fmt(it.a) } ?: "", truth?.let { fmt(it.b) } ?: "",
                                    truth?.let { fmt(it.tx) } ?: "", truth?.let { fmt(it.ty) } ?: "",
                                    estimate?.let { fmt(it.a) } ?: "", estimate?.let { fmt(it.b) } ?: "",
                                    estimate?.let { fmt(it.tx) } ?: "", estimate?.let { fmt(it.ty) } ?: "",
                                    if (estimate != null && truth != null) fmt(hypot(estimate.tx - truth.tx, estimate.ty - truth.ty)) else "",
                                    if (estimate != null && truth != null) fmt(abs(wrapAngle(atan2(estimate.b, estimate.a) - atan2(truth.b, truth.a))) * 180.0 / PI) else "",
                                    if (estimate != null && truth != null) fmt(abs(hypot(estimate.a, estimate.b) - hypot(truth.a, truth.b)) / hypot(truth.a, truth.b).coerceAtLeast(1e-9) * 100.0) else "",
                                    if (estimate != null && truth != null) fmt(warpMae(estimate, truth, outWidth, outHeight)) else "",
                                    fmt(ransacMs), fmt(trackerMs), trackId?.toString() ?: "", if (stable) 1 else 0,
                                    finalThermal,
                                ).joinToString(","),
                            )
                        }
                        if (frameNo % 10 == 0) TestLabProgress.report(
                            "GMC motion · ${scenario.name}",
                            "wall=${fmt(wallMs)} ms; validLK=$validCount; " +
                                "RANSAC=${estimate?.inliers ?: 0}/${estimate?.pairs ?: 0}; thermal=${thermalName(finalThermal)}",
                            scenarioIndex + 1, scenarios.size, frameNo + 1, WARMUP + MEASURE,
                        )
                        previousPose = pose
                    } finally {
                        frame.close()
                    }
                }
            }
        }
        check(wall.size == MEASURE) {
            "Incomplete scenario ${scenario.name}: ${wall.size}/$MEASURE measured frames"
        }
        return ScenarioResult(
            scenario.name, wall, gpuLk, valid, inlierRatios, inlierCounts, ransacCallTimes, trackerUpdateTimes,
            translationErrors, angleErrors, scaleErrors, warpErrors, ransacSuccess, MEASURE,
            trackObserved, trackMisses, trackIdSwitches, finalThermal,
        )
    }

    private fun syntheticDetection(pose: Pose, width: Int, height: Int): Detection {
        val left = width * 0.44
        val top = height * 0.43
        val right = width * 0.54
        val bottom = height * 0.52
        val corners = listOf(
            pose.map(left, top), pose.map(right, top), pose.map(right, bottom), pose.map(left, bottom),
        )
        val minX = corners.minOf { it.first }.coerceIn(0.01, 0.97)
        val minY = corners.minOf { it.second }.coerceIn(0.01, 0.97)
        val maxX = corners.maxOf { it.first }.coerceIn(minX + 0.005, 0.99)
        val maxY = corners.maxOf { it.second }.coerceIn(minY + 0.005, 0.99)
        return Detection(
            classId = 2,
            label = "car",
            confidence = 0.95f,
            box = NormalizedBox(
                (minX / width).toFloat(), (minY / height).toFloat(),
                (maxX / width).toFloat(), (maxY / height).toFloat(),
            ),
        )
    }

    private fun warpLuma(
        input: ByteBuffer,
        inputWidth: Int,
        inputHeight: Int,
        inputStride: Int,
        output: ByteBuffer,
        outputWidth: Int,
        outputHeight: Int,
        pose: Pose,
    ) {
        output.clear()
        val determinant = pose.a * pose.a + pose.b * pose.b
        // Fit to output height and take a centered 4:3 crop from the ultra-wide source.
        // This keeps the GMC input at the same 1440x1080 mode negotiated by CameraX on the Fold 7.
        val sourceScale = inputHeight.toDouble() / outputHeight
        val sourceCropWidth = outputWidth * sourceScale
        val cropLeft = (inputWidth - sourceCropWidth) * 0.5
        require(cropLeft >= 0.0) { "Source aspect ratio is narrower than the target GMC frame" }
        val stepX = pose.a / determinant * sourceScale
        val stepY = -pose.b / determinant * sourceScale
        for (y in 0 until outputHeight) {
            val dy = y - pose.ty
            var sourceX = cropLeft + (pose.a * -pose.tx + pose.b * dy) / determinant * sourceScale
            var sourceY = (-pose.b * -pose.tx + pose.a * dy) / determinant * sourceScale
            for (x in 0 until outputWidth) {
                val x0 = floor(sourceX).toInt()
                val y0 = floor(sourceY).toInt()
                val fx = sourceX - x0
                val fy = sourceY - y0
                val x1 = x0 + 1
                val y1 = y0 + 1
                val sx0 = if (x0 >= 0 && x0 < inputWidth) x0 else reflect101(x0, inputWidth)
                val sx1 = if (x1 >= 0 && x1 < inputWidth) x1 else reflect101(x1, inputWidth)
                val sy0 = if (y0 >= 0 && y0 < inputHeight) y0 else reflect101(y0, inputHeight)
                val sy1 = if (y1 >= 0 && y1 < inputHeight) y1 else reflect101(y1, inputHeight)
                val p00 = (input.get(sy0 * inputStride + sx0).toInt() and 0xff).toDouble()
                val p10 = (input.get(sy0 * inputStride + sx1).toInt() and 0xff).toDouble()
                val p01 = (input.get(sy1 * inputStride + sx0).toInt() and 0xff).toDouble()
                val p11 = (input.get(sy1 * inputStride + sx1).toInt() and 0xff).toDouble()
                val top = p00 + (p10 - p00) * fx
                val bottom = p01 + (p11 - p01) * fx
                output.put((top + (bottom - top) * fy).roundToInt().coerceIn(0, 255).toByte())
                sourceX += stepX
                sourceY += stepY
            }
        }
        output.flip()
    }

    private fun reflect101(value: Int, size: Int): Int {
        if (size <= 1) return 0
        val period = 2 * size - 2
        val mod = ((value % period) + period) % period
        return if (mod < size) mod else period - mod
    }

    private fun warpMae(estimate: Estimate, truth: GroundTruth, width: Int, height: Int): Double {
        val points = arrayOf(
            0.2 * width to 0.2 * height,
            0.8 * width to 0.2 * height,
            0.2 * width to 0.8 * height,
            0.8 * width to 0.8 * height,
            0.5 * width to 0.5 * height,
        )
        return points.map { (x, y) ->
            val ex = estimate.a * x - estimate.b * y + estimate.tx
            val ey = estimate.b * x + estimate.a * y + estimate.ty
            val gx = truth.a * x - truth.b * y + truth.tx
            val gy = truth.b * x + truth.a * y + truth.ty
            hypot(ex - gx, ey - gy)
        }.average()
    }

    private fun wrapAngle(value: Double): Double {
        var angle = value
        while (angle > PI) angle -= 2.0 * PI
        while (angle < -PI) angle += 2.0 * PI
        return angle
    }

    private fun elapsedMs(startNs: Long) = (SystemClock.elapsedRealtimeNanos() - startNs) / 1_000_000.0
    private fun wallMsOrZero(values: List<Double>, frameNo: Int, warmup: Int) =
        if (frameNo >= warmup) values.lastOrNull() ?: 0.0 else 0.0

    private fun thermal(power: PowerManager): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) power.currentThermalStatus else -1

    private fun thermalName(value: Int): String = when (value) {
        0 -> "NONE"; 1 -> "LIGHT"; 2 -> "MODERATE"; 3 -> "SEVERE"
        4 -> "CRITICAL"; 5 -> "EMERGENCY"; 6 -> "SHUTDOWN"; else -> "UNKNOWN($value)"
    }

    private fun pct(values: List<Double>, q: Double): Double {
        if (values.isEmpty()) return 0.0
        val sorted = values.sorted()
        return sorted[((sorted.size - 1) * q).toInt().coerceIn(0, sorted.lastIndex)]
    }

    private fun stats(values: List<Double>) =
        "${fmt(pct(values, .50))}/${fmt(pct(values, .95))}/${fmt(values.maxOrNull() ?: 0.0)}"

    private fun csv(value: String) = "\"" + value.replace("\"", "\"\"") + "\""
    private fun fmt(value: Double) = String.format(Locale.US, "%.3f", value)
}
