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
        val times: List<Double>,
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
                            "recovery_candidates,p3_descriptors,gmc_valid_pairs,thermal,track_event,track_id," +
                            "source_class_id,source_class,canonical_class_id,source_class_history,confidence," +
                            "left,top,right,bottom,camera_scale,camera_angle_deg,camera_shift_x,camera_shift_y," +
                            "gt_delta_scale,gt_delta_angle_deg,gt_delta_tx,gt_delta_ty,observed_track_age_frames,gap_frames_since_previous_observation"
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
                    "; noTrackFrames=" + s.noTrackFrames + "; detector p50/p95/max=" + stats(s.times) + " ms"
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
        val lastSeen = HashMap<Long, Int>()
        val firstSeen = HashMap<Long, Int>()
        var observations = 0
        var reappeared = 0
        var noTrackFrames = 0
        var measured = 0
        VirtualVideoSource(context).use { source ->
            require(source.sourceWidth >= 1024 && source.sourceHeight >= 1024) {
                "Intersection video too small for 1024-square input: " + source.sourceWidth + "x" + source.sourceHeight
            }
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
                require(decoded.width == source.sourceWidth && decoded.height == source.sourceHeight) {
                    "Decoded video dimensions differ from MediaFormat metadata"
                }
                val pose = scenario.pose(frameNo, decoded.width, decoded.height)
                val plane = decoded.planes.single()
                val warpStarted = SystemClock.elapsedRealtimeNanos()
                val warped = warpNv21(
                    plane.buffer, decoded.width, decoded.height, plane.rowStride, pose, decoded.timestampNs,
                )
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
                if (frameNo >= WARMUP) {
                    measured++
                    times += detectorMs
                    val delta = previous?.let { pose.delta(it) }
                    val diagnostics = result.diagnostics.orEmpty()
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
                                metric(diagnostics, "gmcValidPairs"), thermalStatus.toString(), event,
                                trackId?.toString().orEmpty(), detection?.classId?.toString().orEmpty(),
                                csv(detection?.label.orEmpty()), detection?.canonicalClassId?.toString().orEmpty(),
                                csv(detection?.sourceClassHistory?.joinToString("|").orEmpty()),
                                detection?.confidence?.let(::fmt).orEmpty(),
                                detection?.box?.left?.let(::fmt).orEmpty(), detection?.box?.top?.let(::fmt).orEmpty(),
                                detection?.box?.right?.let(::fmt).orEmpty(), detection?.box?.bottom?.let(::fmt).orEmpty(),
                                fmt(pose.scale), fmt(Math.toDegrees(pose.angle)), fmt(pose.shiftX), fmt(pose.shiftY),
                                delta?.get(0)?.let(::fmt).orEmpty(), delta?.get(1)?.let(::fmt).orEmpty(),
                                delta?.get(2)?.let(::fmt).orEmpty(), delta?.get(3)?.let(::fmt).orEmpty(),
                                observedAge?.toString().orEmpty(), gapFrames?.toString().orEmpty(),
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
        return Summary(scenario.name, measured, observations, lastSeen.size, reappeared, noTrackFrames, times)
    }

    /**
     * The offline decoder yields NV21. Convert to direct Y/U/V buffers and warp
     * all planes consistently. VisDroneDetector receives YUV_420_888 and follows
     * its normal Vulkan preprocessing, HTP inference, NMS, P3 and Rust tracker path.
     */
    private fun warpNv21(
        input: ByteBuffer, width: Int, height: Int, rowStride: Int,
        pose: Pose, timestampNs: Long,
    ): VideoFrame {
        require(width % 2 == 0 && height % 2 == 0 && rowStride >= width)
        val source = input.duplicate()
        val y = ByteBuffer.allocateDirect(width * height)
        val u = ByteBuffer.allocateDirect(width * height / 4)
        val v = ByteBuffer.allocateDirect(width * height / 4)
        val chromaBase = rowStride * height
        for (row in 0 until height) for (column in 0 until width) {
            val (sx, sy) = pose.inverse(column.toDouble(), row.toDouble())
            val ix = sx.roundToInt()
            val iy = sy.roundToInt()
            val value = if (ix in 0 until width && iy in 0 until height) {
                source.get(iy * rowStride + ix).toInt() and 0xff
            } else 16
            y.put(row * width + column, value.toByte())
        }
        for (row in 0 until height / 2) for (column in 0 until width / 2) {
            val (sx, sy) = pose.inverse((column * 2).toDouble(), (row * 2).toDouble())
            val ix = (sx / 2.0).roundToInt()
            val iy = (sy / 2.0).roundToInt()
            val valid = ix in 0 until width / 2 && iy in 0 until height / 2
            val base = chromaBase + iy * rowStride + ix * 2
            val vv = if (valid) source.get(base).toInt() and 0xff else 128
            val uu = if (valid) source.get(base + 1).toInt() and 0xff else 128
            v.put(row * (width / 2) + column, vv.toByte())
            u.put(row * (width / 2) + column, uu.toByte())
        }
        return object : VideoFrame {
            override val width = width
            override val height = height
            override val pixelFormat = PixelFormat.YUV_420_888
            override val timestampNs = timestampNs
            override val receivedAtNs = SystemClock.elapsedRealtimeNanos()
            override val planes = listOf(
                FramePlane(y, width, 1), FramePlane(u, width / 2, 1), FramePlane(v, width / 2, 1),
            )
            override fun close() = Unit
        }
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
    private fun csv(value: String) = "\"" + value.replace("\"", "\"\"") + "\""
    private fun stats(values: List<Double>): String {
        if (values.isEmpty()) return "n/a"
        val sorted = values.sorted()
        fun percentile(p: Double) = sorted[((sorted.size - 1) * p).roundToInt()]
        return "p50=" + fmt(percentile(.50)) + "/p95=" + fmt(percentile(.95)) + "/max=" + fmt(sorted.last())
    }
}
