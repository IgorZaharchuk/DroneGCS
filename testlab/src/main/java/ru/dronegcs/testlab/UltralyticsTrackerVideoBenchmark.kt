package ru.dronegcs.testlab

import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import ru.dronegcs.VisDroneModelStore
import ru.dronegcs.ai.backend.litert.VisDroneDetector
import ru.dronegcs.ai.core.FramePlane
import ru.dronegcs.ai.core.PixelFormat
import ru.dronegcs.ai.core.VideoFrame
import java.io.File
import java.nio.ByteBuffer
import java.util.Locale
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Real VisDrone HTP detector + shared Production Rust tracker over the intersection
 * clip. Only camera motion is synthetic; detections are never injected.
 */
internal object UltralyticsTrackerVideoBenchmark {
    private const val WARMUP = 8
    private const val MEASURE = 80

    private data class Pose(
        val scale: Double, val angle: Double, val shiftX: Double, val shiftY: Double,
        val width: Int, val height: Int,
    ) {
        private val a = scale * cos(angle)
        private val b = scale * sin(angle)
        private val tx = width * .5 + shiftX - a * width * .5 + b * height * .5
        private val ty = height * .5 + shiftY - b * width * .5 - a * height * .5

        fun inverse(x: Double, y: Double): Pair<Double, Double> {
            val dx = x - tx
            val dy = y - ty
            val d = a * a + b * b
            return ((a * dx + b * dy) / d) to ((-b * dx + a * dy) / d)
        }

        fun delta(previous: Pose): DoubleArray {
            val ratio = scale / previous.scale
            val da = ratio * cos(angle - previous.angle)
            val db = ratio * sin(angle - previous.angle)
            val pa = previous.scale * cos(previous.angle)
            val pb = previous.scale * sin(previous.angle)
            val ptx = width * .5 + previous.shiftX - pa * width * .5 + pb * height * .5
            val pty = height * .5 + previous.shiftY - pb * width * .5 - pa * height * .5
            return doubleArrayOf(
                hypot(da, db), atan2(db, da) * 180.0 / PI,
                tx - (da * ptx - db * pty), ty - (db * ptx + da * pty),
            )
        }
    }

    private data class Scenario(val name: String, val pose: (Int, Int, Int) -> Pose)
    private data class Summary(
        val name: String, val frames: Int, val observations: Int,
        val uniqueTracks: Int, val reappeared: Int, val noTrackFrames: Int,
        val times: List<Double>, val gmcTimes: List<Double>,
    )

    private data class GpuGmcEvidence(
        val wallMs: Double,
        val stageTimestamps: String,
        val dispatches: String,
    )

    private val scenarios = listOf(
        Scenario("static-baseline") { _, w, h -> Pose(1.0, 0.0, 0.0, 0.0, w, h) },
        Scenario("pan-sweep") { f, w, h -> Pose(1.0, 0.0, 55.0 * sin(f * .055), 18.0 * sin(f * .035), w, h) },
        Scenario("yaw-roll") { f, w, h -> Pose(1.0, Math.toRadians(f * .12), 0.0, 0.0, w, h) },
        Scenario("zoom-in") { f, w, h -> Pose(1.0 + f * .0015, 0.0, 0.0, 0.0, w, h) },
        Scenario("combined-maneuver") { f, w, h ->
            Pose(1.0 + f * .001 + .008 * sin(f * .07),
                Math.toRadians(f * .07 + .8 * sin(f * .06)),
                f * 1.1 + 12.0 * sin(f * .08), f * .4 + 8.0 * sin(f * .05), w, h)
        },
        Scenario("jitter-reversal") { f, w, h ->
            Pose(1.0 + .012 * sin(f * .11), Math.toRadians(1.4 * sin(f * .15)),
                28.0 * sin(f * .22), 14.0 * sin(f * .17), w, h)
        },
    )

    fun run(context: Context, shouldStop: () -> Boolean): TestOutcome {
        val model = VisDroneModelStore.modelFile(context)
        if (!model.isFile || model.length() == 0L) {
            return TestOutcome(TestStatus.SKIP, "Import the SHA-256-verified VisDrone YOLO26s 1024 .tflite model first.")
        }
        val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        if (thermal(power) >= 3) {
            return TestOutcome(TestStatus.SKIP, "Thermal guard before video benchmark: " + thermalName(thermal(power)))
        }
        val csvFile = File(context.filesDir, "ultralytics-tracker-video.csv")
        val summaries = ArrayList<Summary>()
        var totalObservations = 0
        var totalFrames = 0
        try {
            VisDroneDetector(model.absolutePath, context.applicationInfo.nativeLibraryDir).use { detector ->
                detector.initialize()
                csvFile.bufferedWriter().use { writer ->
                    writer.appendLine(
                        "scenario,frame,pts_ms,video_decode_ms,warp_ms,detector_ms,inference_ms,frame_age_ms,htp_prep_ms,htp_write_ms," +
                            "htp_run_ms,htp_read_ms,decode_ms,decoder_candidates,above_floor,tracker_candidates," +
                            "recovery_candidates,p3_descriptors,gmc_valid_pairs,gmc_wall_ms,gmc_gpu_stage_timestamps,gmc_dispatches," +
                            "thermal,track_event,track_id," +
                            "source_class_id,source_class,canonical_class_id,source_class_history,confidence," +
                            "left,top,right,bottom,camera_scale,camera_angle_deg,camera_shift_x,camera_shift_y," +
                            "gt_delta_scale,gt_delta_angle_deg,gt_delta_tx,gt_delta_ty,observed_track_age_frames,gap_frames_since_previous_observation,diagnostics_raw"
                    )
                    scenarios.forEachIndexed { index, scenario ->
                        if (shouldStop()) throw IllegalStateException("Cancelled before " + scenario.name)
                        if (thermal(power) >= 3) throw IllegalStateException(
                            "Thermal guard before " + scenario.name + ": " + thermalName(thermal(power)),
                        )
                        detector.resetTrackingState()
                        val summary = runScenario(context, power, detector, scenario, index, writer, shouldStop)
                        summaries += summary
                        totalObservations += summary.observations
                        totalFrames += summary.frames
                    }
                }
            }
            val details = summaries.joinToString(" | ") { s ->
                s.name + ": frames=" + s.frames + "; observations=" + s.observations +
                    "; uniqueTracks=" + s.uniqueTracks + "; reappeared=" + s.reappeared +
                    "; noTrackFrames=" + s.noTrackFrames + "; detector p50/p95/p99/max=" + stats(s.times) +
                    " ms; GPU-GMC wall p50/p95/p99/max=" + stats(s.gmcTimes) + " ms"
            }
            return TestOutcome(
                if (totalObservations > 0) TestStatus.PASS else TestStatus.FAIL,
                "VISDRONE_VIRTUAL_CAMERA device=" + Build.MODEL +
                    "; source=testvideo-v1.mp4 (verified Testvideo release); detector=VisDrone-YOLO26s/1024/FP32/HTP; " +
                    "tracker=shared-Production-Rust; camera=known-ground-truth; warmup=" + WARMUP +
                    "; measured=" + MEASURE + "/scenario; scenarios=" + scenarios.joinToString("|") { it.name } +
                    "; frames=" + totalFrames + "; trackObservations=" + totalObservations +
                    "; videoSha256=5fde84dc63832eb28099b0ed3b690896479feca7ce43d69e339b5fe7c1ea3f42" +
                    "; objectGroundTruth=not-provided; IDSW/MOTA/IDF1=not-computed; csv=" + csvFile.name + "\n" + details,
            )
        } catch (error: Throwable) {
            val status = if (
                shouldStop() ||
                error.message?.contains("Cancelled") == true ||
                error.message?.contains("Thermal guard") == true ||
                error is java.io.IOException
            ) TestStatus.SKIP else TestStatus.FAIL
            return TestOutcome(
                status,
                error.javaClass.simpleName + ": " + error.message + "; completed=" +
                    summaries.size + "/" + scenarios.size + "; partialCSV=" + csvFile.name,
            )
        }
    }

    private fun runScenario(
        context: Context, power: PowerManager, detector: VisDroneDetector,
        scenario: Scenario, scenarioIndex: Int, writer: java.io.BufferedWriter,
        shouldStop: () -> Boolean,
    ): Summary {
        val times = ArrayList<Double>(MEASURE)
        val gmcTimes = ArrayList<Double>(MEASURE)
        val lastSeen = HashMap<Long, Int>()
        val firstSeen = HashMap<Long, Int>()
        var observations = 0
        var reappeared = 0
        var noTrackFrames = 0
        var measured = 0
        VirtualVideoSource(context).use { source ->
            var previous: Pose? = null
            for (frameNo in 0 until WARMUP + MEASURE) {
                if (shouldStop()) throw IllegalStateException("Cancelled in " + scenario.name)
                val thermalStatus = thermal(power)
                if (thermalStatus >= 3) throw IllegalStateException(
                    "Thermal guard in " + scenario.name + " frame=" + frameNo + ": " + thermalName(thermalStatus),
                )
                val videoDecodeStarted = SystemClock.elapsedRealtimeNanos()
                val decoded = source.nextFrameOrNull()
                    ?: throw IllegalStateException("Video ended at frame " + frameNo + " in " + scenario.name)
                val videoDecodeMs = (SystemClock.elapsedRealtimeNanos() - videoDecodeStarted) / 1_000_000.0
                require(decoded.width >= 1024 && decoded.height >= 1024) {
                    "Decoded intersection frame too small for 1024-square input: ${decoded.width}x${decoded.height}"
                }
                val pose = scenario.pose(frameNo, decoded.width, decoded.height)
                val warpStarted = SystemClock.elapsedRealtimeNanos()
                val warped = warpYuv420(decoded, pose)
                val warpMs = (SystemClock.elapsedRealtimeNanos() - warpStarted) / 1_000_000.0
                val result: ru.dronegcs.ai.core.InferenceResult
                val detectorStarted = SystemClock.elapsedRealtimeNanos()
                try {
                    result = detector.detect(warped)
                } finally {
                    warped.close()
                    decoded.close()
                }
                val detectorMs = (SystemClock.elapsedRealtimeNanos() - detectorStarted) / 1_000_000.0
                val diagnostics = result.diagnostics.orEmpty()
                val gpuGmc = requireGpuGmcEvidence(diagnostics, frameNo)
                if (frameNo >= WARMUP) {
                    measured++
                    times += detectorMs
                    gmcTimes += gpuGmc.wallMs
                    val delta = previous?.let { pose.delta(it) }
                    val rows = if (result.detections.isEmpty()) listOf(null) else result.detections
                    if (result.detections.isEmpty()) noTrackFrames++
                    rows.forEach { detection ->
                        val trackId = detection?.trackId
                        val priorFrame = trackId?.let { lastSeen.put(it, frameNo) }
                        val firstFrame = trackId?.let { firstSeen.putIfAbsent(it, frameNo) ?: frameNo }
                        val observedAge = if (firstFrame != null) frameNo - firstFrame + 1 else null
                        val gapFrames = if (priorFrame != null) (frameNo - priorFrame - 1).coerceAtLeast(0) else null
                        val event = if (trackId == null) "NO_TRACK" else {
                            observations++
                            when {
                                priorFrame == null -> "NEW"
                                priorFrame == frameNo - 1 -> "CONTINUED"
                                else -> { reappeared++; "REAPPEARED" }
                            }
                        }
                        writer.appendLine(
                            listOf(
                                csv(scenario.name), (frameNo - WARMUP).toString(),
                                fmt(decoded.timestampNs / 1_000_000.0), fmt(videoDecodeMs), fmt(warpMs), fmt(detectorMs),
                                fmt((result.inferenceCompletedNs - result.inferenceStartedNs) / 1_000_000.0),
                                if (result.frameReceivedNs > 0L) fmt((result.inferenceCompletedNs - result.frameReceivedNs) / 1_000_000.0) else "",
                                metric(diagnostics, "prep"), metric(diagnostics, "write"),
                                metric(diagnostics, "run"), metric(diagnostics, "read"),
                                metric(diagnostics, "decodeMs"), metric(diagnostics, "decoderCandidates"),
                                metric(diagnostics, "aboveFloor"), metric(diagnostics, "trackerCandidates"),
                                metric(diagnostics, "recoveryCandidates"), metric(diagnostics, "p3Descriptors"),
                                metric(diagnostics, "gmcValidPairs"), fmt(gpuGmc.wallMs),
                                csv(gpuGmc.stageTimestamps), csv(gpuGmc.dispatches),
                                thermalStatus.toString(), event, trackId?.toString().orEmpty(), detection?.classId?.toString().orEmpty(),
                                csv(detection?.label.orEmpty()), detection?.canonicalClassId?.toString().orEmpty(),
                                csv(detection?.sourceClassHistory?.joinToString("|").orEmpty()),
                                detection?.confidence?.let(::fmt).orEmpty(),
                                detection?.box?.left?.let(::fmt).orEmpty(), detection?.box?.top?.let(::fmt).orEmpty(),
                                detection?.box?.right?.let(::fmt).orEmpty(), detection?.box?.bottom?.let(::fmt).orEmpty(),
                                fmt(pose.scale), fmt(Math.toDegrees(pose.angle)), fmt(pose.shiftX), fmt(pose.shiftY),
                                delta?.get(0)?.let(::fmt).orEmpty(), delta?.get(1)?.let(::fmt).orEmpty(),
                                delta?.get(2)?.let(::fmt).orEmpty(), delta?.get(3)?.let(::fmt).orEmpty(),
                                observedAge?.toString().orEmpty(), gapFrames?.toString().orEmpty(),
                                csv(diagnostics),
                            ).joinToString(","),
                        )
                    }
                }
                previous = pose
                if (frameNo % 4 == 0) {
                    TestLabProgress.report(
                        "VisDrone · " + scenario.name,
                        "detector=" + fmt(detectorMs) + " ms; tracked=" + result.detections.size +
                            "; thermal=" + thermalName(thermalStatus),
                        scenarioIndex + 1, scenarios.size, frameNo + 1, WARMUP + MEASURE,
                    )
                }
            }
        }
        return Summary(scenario.name, measured, observations, lastSeen.size, reappeared, noTrackFrames, times, gmcTimes)
    }

    /**
     * Require proof from the completed Vulkan GMC submission for every decoded frame.
     * READY/device inventory is deliberately insufficient: this checks queue submit,
     * fence completion, GPU timestamps and the actual per-stage dispatch counters.
     */
    private fun requireGpuGmcEvidence(diagnostics: String, frameNo: Int): GpuGmcEvidence {
        val timing = diagnostics.substringAfter("gmcGpuStages=", "")
            .substringBefore("; decodeStagesMs=").trim()
        check(timing.startsWith("gpuSubmit=ok;gpuFence=signaled;gpuTimestampMs=")) {
            "Frame $frameNo has no completed Vulkan GMC submission/fence: $timing"
        }
        check(!timing.contains("unsupported") && !timing.contains("read-failed") &&
            !timing.contains("gpuTimestamp=failed")) {
            "Frame $frameNo has invalid Vulkan GMC timestamp evidence: $timing"
        }
        val timestampText = timing.substringAfter(";gpuTimestampMs=", "").substringBefore(";dispatches=")
        val dispatchText = timing.substringAfter(";dispatches=", "")
        check(timestampText.isNotBlank() && dispatchText.isNotBlank()) {
            "Frame $frameNo is missing Vulkan GMC timestamp/dispatch payload: $timing"
        }
        val dispatchCounts = dispatchText.split(",").mapNotNull { item ->
            val parts = item.split(":", limit = 2)
            if (parts.size == 2) parts[0] to parts[1].toIntOrNull() else null
        }.toMap()
        val requiredStages = mutableListOf("half", "cornerResponse", "compact", "sort", "select", "pyramid", "scharr")
        if (frameNo > 0) requiredStages += "lk"
        requiredStages.forEach { stage ->
            check((dispatchCounts[stage] ?: 0) > 0) {
                "Frame $frameNo Vulkan GMC stage did not dispatch: $stage; $timing"
            }
        }
        val timestampStages = listOf("half", "cornerResponse", "compact", "sorting", "select", "pyramid", "scharr", "lk")
        timestampStages.forEach { stage ->
            val stageMs = Regex("(?:^|[,;]|gpuTimestampMs=)" + stage + ":([0-9]+(?:\\.[0-9]+)?)")
                .find(timing)?.groupValues?.get(1)?.toDoubleOrNull()
            check(stageMs != null && stageMs >= 0.0) {
                "Frame $frameNo is missing GPU timestamp for $stage: $timing"
            }
        }
        val wallMs = metric(diagnostics, "gmcWallMs").toDoubleOrNull()
            ?: error("Frame $frameNo is missing GMC wall time: $diagnostics")
        return GpuGmcEvidence(wallMs, timestampText, dispatchText)
    }

    /**
     * Apply the known virtual camera transform independently to native Y, U and
     * V planes. No NV21 packing, unpacking or Bitmap conversion is involved.
     */
    private fun warpYuv420(input: VideoFrame, pose: Pose): VideoFrame {
        require(input.pixelFormat == PixelFormat.YUV_420_888 && input.planes.size == 3) {
            "Virtual camera expects native YUV_420_888 input"
        }
        val y = warpPlane(input.planes[0], input.width, input.height, pose, 1)
        val u = warpPlane(input.planes[1], input.width / 2, input.height / 2, pose, 2)
        val v = warpPlane(input.planes[2], input.width / 2, input.height / 2, pose, 2)
        return object : VideoFrame {
            override val width = input.width
            override val height = input.height
            override val pixelFormat = PixelFormat.YUV_420_888
            override val timestampNs = input.timestampNs
            override val receivedAtNs = SystemClock.elapsedRealtimeNanos()
            override val planes = listOf(
                FramePlane(y, input.width, 1),
                FramePlane(u, input.width / 2, 1),
                FramePlane(v, input.width / 2, 1),
            )
            override fun close() = Unit
        }
    }

    private fun warpPlane(
        input: FramePlane,
        planeWidth: Int,
        planeHeight: Int,
        pose: Pose,
        lumaScale: Int,
    ): ByteBuffer {
        val source = input.buffer.duplicate()
        val sourceBase = source.position()
        val output = ByteBuffer.allocateDirect(planeWidth * planeHeight)
        for (row in 0 until planeHeight) {
            for (column in 0 until planeWidth) {
                val (sourceX, sourceY) = pose.inverse(
                    (column * lumaScale).toDouble(),
                    (row * lumaScale).toDouble(),
                )
                val x = (sourceX / lumaScale).roundToInt()
                val y = (sourceY / lumaScale).roundToInt()
                val value = if (x in 0 until planeWidth && y in 0 until planeHeight) {
                    source.get(sourceBase + y * input.rowStride + x * input.pixelStride)
                } else if (lumaScale == 1) {
                    16.toByte()
                } else {
                    128.toByte()
                }
                output.put(row * planeWidth + column, value)
            }
        }
        output.position(0)
        output.limit(output.capacity())
        return output
    }

    private fun metric(text: String, key: String): String {
        val aliases = when (key) {
            "prep" -> "prep|prepMs|preprocessMs"
            "write" -> "write|writeMs"
            "run" -> "run|runMs|htpRunMs"
            "read" -> "read|readMs"
            else -> Regex.escape(key)
        }
        return Regex("(?:^|[;,])\\s*(?:$aliases)=([0-9]+(?:\\.[0-9]+)?)")
            .find(text)?.groupValues?.get(1).orEmpty()
    }

    private fun thermal(power: PowerManager) =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) power.currentThermalStatus else -1

    private fun thermalName(value: Int) = when (value) {
        0 -> "NONE"; 1 -> "LIGHT"; 2 -> "MODERATE"; 3 -> "SEVERE"
        4 -> "CRITICAL"; 5 -> "EMERGENCY"; 6 -> "SHUTDOWN"
        else -> "UNKNOWN(" + value + ")"
    }

    private fun fmt(value: Double) = String.format(Locale.US, "%.4f", value)
    private fun fmt(value: Float) = fmt(value.toDouble())
    private fun csv(value: String) = "\"" + value.replace("\"", "\"\"") + "\""
    private fun stats(values: List<Double>): String {
        if (values.isEmpty()) return "n/a"
        val sorted = values.sorted()
        fun percentile(p: Double) = sorted[((sorted.size - 1) * p).roundToInt()]
        return "p50=" + fmt(percentile(.50)) + "/p95=" + fmt(percentile(.95)) +
            "/p99=" + fmt(percentile(.99)) + "/max=" + fmt(sorted.last())
    }
}
