package ru.dronegcs.testlab

import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import ru.dronegcs.ai.backend.litert.Yolo11CocoLabels
import ru.dronegcs.ai.core.Detection
import ru.dronegcs.ai.preprocess.LetterboxTransform
import ru.dronegcs.ai.preprocess.VulkanYuvPreprocessor
import ru.dronegcs.ai.yolo.YoloBoxFormat
import ru.dronegcs.ai.yolo.YoloCoordinateUnits
import ru.dronegcs.ai.yolo.YoloDecoder
import ru.dronegcs.ai.yolo.YoloDecoderConfig
import ru.dronegcs.ai.yolo.YoloOutputLayout
import ru.dronegcs.ai.yolo.YoloOutputTensor
import ru.dronegcs.ai.yolo.YoloScoreActivation
import ru.dronegcs.ai.yolo.YoloScoreFormat
import java.io.File
import java.util.Locale
import java.util.zip.CRC32
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Runs the real detector-native P3 -> Rust tracker path on identical source frames.
 * Test Lab only: production detector, capture and guidance paths are not touched.
 */
internal object UltralyticsTrackerVideoBenchmark {
    private const val CLASS_COUNT = 80
    private const val MAX_DETECTIONS = 100
    private data class Profile(val name:String,val asset:String,val inputSize:Int,val candidates:Int,val p3Type:String)
    private val profiles = listOf(
        Profile("YOLO11n-FP32-960","yolo11n-960-ultralytics-tracker.tflite",960,18_900,"FP32"),
        Profile("YOLO26n-FP32-960","yolo26n-960-ultralytics-tracker.tflite",960,18_900,"FP32"),
        Profile("YOLO26n-FP32-1280","yolo26n-1280-ultralytics-tracker.tflite",1280,33_600,"FP32"),
        Profile("YOLO26n-W8A8-960","yolo26n-960-w8a8-ultralytics-tracker.tflite",960,18_900,"INT8"),
        Profile("YOLO26n-W8A8-1280","yolo26n-1280-w8a8-ultralytics-tracker.tflite",1280,33_600,"INT8"),
    )

    private data class TrackLife(
        val firstFrame: Int,
        var lastFrame: Int,
        var observedFrames: Int,
        var gapCount: Int,
        var maxGapFrames: Int,
        val classId: Int,
    )

    private data class PassResult(
        val model: String,
        val checksums: List<Long>,
        val ptsNs: List<Long>,
        val csvRows: List<String>,
        val inputSize: Int,
        val htpRunMs: List<Double>,
        val decodeMs: List<Double>,
        val p3LockMs: List<Double>,
        val p3SampleMs: List<Double>,
        val trackerMs: List<Double>,
        val detections: Long,
        val trackedDetections: Long,
        val lives: Map<Long, TrackLife>,
        val maxActive: Int,
        val channels: Int,
        val initMs: Double,
        val processCpuMs: Long,
        val wallMs: Long,
        val finalThermal: Int,
    )

    private class BenchmarkStop(message: String) : RuntimeException(message)

    private val decoder = YoloDecoder(
        YoloDecoderConfig(
            classCount = CLASS_COUNT,
            classNames = Yolo11CocoLabels.names,
            outputLayout = YoloOutputLayout.CHANNELS_FIRST,
            boxFormat = YoloBoxFormat.CENTER_XY_WIDTH_HEIGHT,
            scoreFormat = YoloScoreFormat.CLASS_SCORES_ONLY,
            scoreActivation = YoloScoreActivation.NONE,
            coordinateUnits = YoloCoordinateUnits.NORMALIZED,
            confidenceThreshold = 0.25f,
            candidateConfidenceThreshold = 0.065f,
            iouThreshold = 0.45f,
            maxDetections = MAX_DETECTIONS,
            classAwareNms = true,
        )
    )

    fun run(context: Context, shouldStop: () -> Boolean): TestOutcome {
        if (!VulkanYuvPreprocessor.deviceInfo().startsWith("READY | ")) {
            return TestOutcome(TestStatus.SKIP, "Vulkan unavailable; real P3 tracker test requires the shared Vulkan preprocessor")
        }
        val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val expectedChecksums = mutableListOf<Long>()
        val results = mutableListOf<PassResult>()
        val outputFile = File(context.filesDir, "ultralytics-tracker-video.csv")
        outputFile.delete()
        try {
            profiles.forEachIndexed { modelIndex, profile ->
                if (shouldStop()) throw BenchmarkStop("Cancelled before ${profile.name}")
                val result = runModel(context, power, profile, modelIndex + 1,
                    if (modelIndex == 0) null else expectedChecksums, shouldStop)
                if (modelIndex == 0) expectedChecksums += result.checksums
                results += result
                if (result.finalThermal >= 3) throw BenchmarkStop("Thermal stop after ${profile.name}: ${thermalName(result.finalThermal)}")
            }
            check(results.size == profiles.size)
            results.drop(1).forEach { pass ->
                check(pass.checksums == results.first().checksums) { "${pass.model} frame CRC32 mismatch" }
                check(pass.ptsNs == results.first().ptsNs) { "${pass.model} source PTS mismatch" }
            }
            outputFile.bufferedWriter().use { writer ->
                writer.appendLine("model,input_size,row_type,frame_index,pts_ns,frame_crc32,detections_count,tracked_count,detection_index,track_id,class_id,class,confidence,left_px,top_px,right_px,bottom_px,htp_ms,decode_ms,p3_lock_ms,p3_sample_ms,tracker_ms")
                results.forEach { pass -> pass.csvRows.forEach(writer::appendLine) }
            }
            val report = results.joinToString("\n") { pass ->
                val durations = pass.lives.values.map { it.lastFrame - it.firstFrame + 1 }
                "model=${pass.model}; input=${pass.inputSize}; initMs=${fmt(pass.initMs)}; p3Channels=${pass.channels}; " +
                    "frames=${pass.checksums.size}; detections=${pass.detections}; trackedDetections=${pass.trackedDetections}; " +
                    "uniqueTrackIds=${pass.lives.size}; maxSimultaneousTracks=${pass.maxActive}; " +
                    "trackGapCount=${pass.lives.values.sumOf { it.gapCount }}; maxTrackGapFrames=${pass.lives.values.maxOfOrNull { it.maxGapFrames } ?: 0}; " +
                    "trackSpanFrames[p50/p95/max]=${stats(durations.map(Int::toDouble))}; " +
                    "HTPRunMs[p50/p95/max]=${stats(pass.htpRunMs)}; " +
                    "YOLODecodeWallMs[p50/p95/max]=${stats(pass.decodeMs)}; " +
                    "P3LockMs[p50/p95/max]=${stats(pass.p3LockMs)}; " +
                    "P3SampleWallMs[p50/p95/max]=${stats(pass.p3SampleMs)}; " +
                    "TrackerUpdateMs[p50/p95/max]=${stats(pass.trackerMs)}; " +
                    "processCpuMs=${pass.processCpuMs}; wallMs=${pass.wallMs}; avgCpuCores=${if (pass.wallMs > 0) fmt(pass.processCpuMs.toDouble() / pass.wallMs) else "n/a"}; " +
                    "thermalEnd=${thermalName(pass.finalThermal)}"
            }
            return TestOutcome(
                TestStatus.PASS,
                "benchmark=full-video-five-profile-HTP-P3-UltralyticsTracker; source=testvideo-v1.mp4; " +
                    "sameFrames=yes; samePTS=yes; frameCRC32=matched; warmup=none; " +
                    "profiles=YOLO11n-FP32-960|YOLO26n-FP32-960|YOLO26n-FP32-1280|YOLO26n-W8A8-960|YOLO26n-W8A8-1280; " +
                    "transport=FastRPC-one-copy; P3=four-point-256-f32-after-INT8-dequantization; " +
                    "tracker=Ultralytics-pinned-Rust-no-separate-ReID; cameraMotionWarp=sparseOptFlow-Y-plane; lowScoreNms=0.065; recoveryNms=0.8/max300; " +
                    "csv=ultralytics-tracker-video.csv (Test Lab files)\n$report",
            )
        } catch (stop: BenchmarkStop) {
            return TestOutcome(TestStatus.SKIP, "${stop.message}\nCompleted models=${results.size}")
        } catch (error: Throwable) {
            return TestOutcome(
                if (shouldStop()) TestStatus.SKIP else TestStatus.FAIL,
                "${error.javaClass.simpleName}: ${error.message}\n" +
                    error.stackTraceToString().take(5000) +
                    if (results.isEmpty()) "" else "\nCompleted models:\n" + results.joinToString("\n") { it.model },
            )
        } finally {
            VulkanYuvPreprocessor.shutdown()
        }
    }

    fun runAblation(context: Context, shouldStop: () -> Boolean): TestOutcome {
        if (!VulkanYuvPreprocessor.deviceInfo().startsWith("READY | ")) {
            return TestOutcome(TestStatus.SKIP, "Vulkan unavailable; tracker feature ablation requires the shared Vulkan preprocessor")
        }
        val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val profile = profiles.single { it.name == "YOLO26n-W8A8-1280" }
        data class Variant(val name: String, val mask: Int)
        val variants = listOf(
            Variant("baseline", TrackerFeatureSet.BASELINE_MASK),
            Variant("full", TrackerFeatureSet.FULL_MASK),
            Variant("without-p3", TrackerFeatureSet.FULL_MASK and TrackerFeatureSet.P3_APPEARANCE.inv()),
            Variant("without-gmc", TrackerFeatureSet.FULL_MASK and TrackerFeatureSet.GMC.inv()),
            Variant("without-low-score", TrackerFeatureSet.FULL_MASK and TrackerFeatureSet.LOW_SCORE_ASSOCIATION.inv()),
            Variant("without-recovery", TrackerFeatureSet.FULL_MASK and TrackerFeatureSet.RECOVERY.inv()),
        )
        val results = mutableListOf<PassResult>()
        val expectedChecksums = mutableListOf<Long>()
        val outputFile = File(context.filesDir, "tracker-feature-ablation.csv")
        outputFile.delete()
        try {
            variants.forEachIndexed { index, variant ->
                if (shouldStop()) throw BenchmarkStop("Cancelled before ${variant.name}")
                val result = runModel(context, power, profile, index + 1,
                    if (index == 0) null else expectedChecksums, shouldStop,
                    variant.mask, variant.name, variants.size)
                if (index == 0) expectedChecksums += result.checksums
                results += result
                if (result.finalThermal >= 3) throw BenchmarkStop("Thermal stop after ${variant.name}: ${thermalName(result.finalThermal)}")
            }
            check(results.size == variants.size)
            results.drop(1).forEach { pass ->
                check(pass.checksums == results.first().checksums) { "${pass.model} frame CRC32 mismatch" }
                check(pass.ptsNs == results.first().ptsNs) { "${pass.model} source PTS mismatch" }
            }
            outputFile.bufferedWriter().use { writer ->
                writer.appendLine("variant,input_size,row_type,frame_index,pts_ns,frame_crc32,detections_count,tracked_count,detection_index,track_id,class_id,class,confidence,left_px,top_px,right_px,bottom_px,htp_ms,decode_ms,p3_lock_ms,p3_sample_ms,tracker_ms")
                results.forEach { pass -> pass.csvRows.forEach(writer::appendLine) }
            }
            val report = results.joinToString("\n") { pass ->
                val durations = pass.lives.values.map { it.lastFrame - it.firstFrame + 1 }
                "variant=${pass.model}; frames=${pass.checksums.size}; detections=${pass.detections}; tracked=${pass.trackedDetections}; " +
                    "uniqueTrackIds=${pass.lives.size}; maxActive=${pass.maxActive}; gaps=${pass.lives.values.sumOf { it.gapCount }}; " +
                    "trackSpan[p50/p95/max]=${stats(durations.map(Int::toDouble))}; HTP[p50/p95/max]=${stats(pass.htpRunMs)}; " +
                    "decode=${stats(pass.decodeMs)}; P3sample=${stats(pass.p3SampleMs)}; tracker=${stats(pass.trackerMs)}; " +
                    "processCpuMs=${pass.processCpuMs}; wallMs=${pass.wallMs}; avgCpuCores=${if (pass.wallMs > 0) fmt(pass.processCpuMs.toDouble() / pass.wallMs) else "n/a"}; " +
                    "thermalEnd=${thermalName(pass.finalThermal)}"
            }
            return TestOutcome(TestStatus.PASS,
                "benchmark=tracker-feature-ablation; model=YOLO26n-W8A8-1280; source=testvideo-v1.mp4; " +
                    "sameFrames=yes; samePTS=yes; CRC32=matched; transport=FastRPC-one-copy; detectorOutputs=unchanged; " +
                    "warmup=none; variants=baseline|full|without-p3|without-gmc|without-low-score|without-recovery; " +
                    "CSV=tracker-feature-ablation.csv (Test Lab files)\n$report")
        } catch (stop: BenchmarkStop) {
            return TestOutcome(TestStatus.SKIP, "${stop.message}\nCompleted variants=${results.size}")
        } catch (error: Throwable) {
            return TestOutcome(if (shouldStop()) TestStatus.SKIP else TestStatus.FAIL,
                "${error.javaClass.simpleName}: ${error.message}\n" + error.stackTraceToString().take(5000))
        } finally {
            VulkanYuvPreprocessor.shutdown()
        }
    }
    private fun runModel(
        context: Context,
        power: PowerManager,
        profile: Profile,
        modelIndex: Int,
        expectedChecksums: List<Long>?,
        shouldStop: () -> Boolean,
        featureMask: Int = TrackerFeatureSet.FULL_MASK,
        runLabel: String = "full",
        totalRuns: Int = profiles.size,
    ): PassResult {
        val modelName = "${profile.name}-${runLabel}"
        val inputSize = profile.inputSize
        val candidates = profile.candidates
        val modelFile = File(context.cacheDir, profile.asset)
        if (!modelFile.isFile || modelFile.length() == 0L) {
            context.assets.open(profile.asset).use { input ->
                modelFile.outputStream().use { output -> input.copyTo(output) }
            }
        }

        var source: VirtualVideoSource? = null
        var tracker: UltralyticsTrackerSession? = null
        try {
            TestLabProgress.report(
                "$modelName · HTP + P3 + Tracker",
                "FastRPC one-copy · HTP BURST · VTCM MAX · P3 ${profile.p3Type}",
                modelIndex,
                totalRuns,
                0,
                0,
            )
            val initStarted = SystemClock.elapsedRealtimeNanos()
            val initReport = VulkanYuvPreprocessor.initializeFastRpcReducedCopyHtpSessionWithP3(
                modelPath = modelFile.absolutePath,
                nativeLibraryDir = context.applicationInfo.nativeLibraryDir,
                inputSize = inputSize,
                vtcmSizeMb = -1,
            )
            val initMs = elapsedMs(initStarted)
            check(
                initReport.startsWith("PASS | ") &&
                    initReport.contains("nonCpuFullyAccelerated=yes") &&
                    initReport.contains("inputType=FastRPC") &&
                    initReport.contains("htpPerformanceMode=BURST") &&
                    initReport.contains("vtcmSizeMb=MAX") &&
                    initReport.contains("requireFastRpc=yes") &&
                    initReport.contains("p3Enabled=yes")
            ) { "$modelName P3 HTP initialization not proven: $initReport" }
            val p3Type = Regex("p3Quantization=([A-Z0-9]+)").find(initReport)?.groupValues?.get(1)
                ?: error("$modelName P3 quantization missing: $initReport")
            check(p3Type == profile.p3Type) { "$modelName expected P3 ${profile.p3Type}, got $p3Type" }
            check(initReport.contains("p3Grid=${inputSize/8}x${inputSize/8}")) { "$modelName P3 grid mismatch: $initReport" }
            if (p3Type == "INT8") {
                val scale = Regex("p3Scale=([0-9.eE+-]+)").find(initReport)?.groupValues?.get(1)?.toDoubleOrNull()
                    ?: error("INT8 P3 scale missing")
                val zero = Regex("p3ZeroPoint=(-?\\d+)").find(initReport)?.groupValues?.get(1)?.toIntOrNull()
                    ?: error("INT8 P3 zero point missing")
                check(scale > 0.0 && scale.isFinite() && zero in -128..127) { "Invalid INT8 P3 quantization" }
            }
            val channels = Regex("p3Channels=(\\d+)").find(initReport)
                ?.groupValues?.get(1)?.toIntOrNull()
                ?: error("$modelName P3 channel count missing: $initReport")
            check(channels == 64) { "Ultralytics tracker requires 64 P3 channels, got $channels" }

            source = VirtualVideoSource(context)
            tracker = UltralyticsTrackerSession(featureMask = featureMask)
            val output = FloatArray((CLASS_COUNT + 4) * candidates)
            val shape = intArrayOf(1, CLASS_COUNT + 4, candidates)
            val checksums = ArrayList<Long>()
            val ptsValues = ArrayList<Long>()
            val csvRows = ArrayList<String>()
            val htpRunTimes = ArrayList<Double>()
            val decodeTimes = ArrayList<Double>()
            val p3LockTimes = ArrayList<Double>()
            val p3SampleTimes = ArrayList<Double>()
            val trackerTimes = ArrayList<Double>()
            val lives = linkedMapOf<Long, TrackLife>()
            var detectionTotal = 0L
            var trackedTotal = 0L
            var maxActive = 0
            var measuredFrame = 0
            // Exclude model/session initialization; measure the active video-processing interval only.
            val passWallStartedMs = SystemClock.elapsedRealtime()
            val passCpuStartedMs = Process.getElapsedCpuTime()

            while (true) {
                if (shouldStop()) throw BenchmarkStop("Cancelled during $modelName at decoded frame ${checksums.size}")
                val thermal = thermalStatus(power)
                if (thermal >= 3) throw BenchmarkStop("Thermal stop during $modelName at frame ${checksums.size}: ${thermalName(thermal)}")
                val frame = source.nextFrameOrNull() ?: break
                try {
                    check(frame.pixelFormat == ru.dronegcs.ai.core.PixelFormat.NV21 && frame.planes.size == 1) {
                        "Tracker benchmark requires packed NV21 frames"
                    }
                    val plane = frame.planes.single()
                    val input = plane.buffer
                    check(input.isDirect) { "Tracker benchmark NV21 input must be direct" }
                    val lumaBuffer = input.slice()
                    val nativeReport = VulkanYuvPreprocessor.runReducedCopyNv21Htp(
                        input = input,
                        inputOffset = input.position(),
                        inputLimit = input.limit(),
                        rowStride = plane.rowStride,
                        width = frame.width,
                        height = frame.height,
                        rotationDegrees = frame.rotationDegrees,
                        outputSize = inputSize,
                        output = output,
                    )
                    check(
                        nativeReport.startsWith("PASS | ") &&
                            nativeReport.contains("inputType=FastRPC") &&
                            nativeReport.contains("nonCpuFullyAccelerated=yes") &&
                            nativeReport.contains("copiesToHtpInput=1")
                    ) { "$modelName HTP inference failed: $nativeReport" }

                    val htpRunMs = parseMetric(nativeReport, "run")
                    val decodeStarted = SystemClock.elapsedRealtimeNanos()
                    val decoded = decoder.decodeProfiled(
                        YoloOutputTensor(shape, output),
                        transform(frame.width, frame.height, frame.rotationDegrees, inputSize),
                    )
                    val detections = decoded.trackerCandidates.take(MAX_DETECTIONS)
                    val decodeMs = elapsedMs(decodeStarted)
                    val features: FloatArray
                    val p3LockMs: Double
                    val p3SampleMs: Double
                    if (detections.isEmpty() || (featureMask and TrackerFeatureSet.P3_APPEARANCE) == 0) {
                        features = FloatArray(0)
                        p3LockMs = 0.0
                        p3SampleMs = 0.0
                    } else {
                        val points = samplePoints(detections, frame.width, frame.height, frame.rotationDegrees, inputSize)
                        features = FloatArray(detections.size * 4 * channels)
                        val sampleStarted = SystemClock.elapsedRealtimeNanos()
                        val sampleReport = VulkanYuvPreprocessor.sampleP3Features(points, features)
                        p3SampleMs = elapsedMs(sampleStarted)
                        check(sampleReport.startsWith("PASS | ")) { "$modelName P3 sample failed: $sampleReport" }
                        check(features.size == detections.size * 256 && features.all(Float::isFinite)) {
                            "$modelName produced invalid row-aligned P3 descriptors"
                        }
                        normalizeUltralyticsFeatureVectors(features, channels)
                        p3LockMs = parseMetric(sampleReport, "p3LockMs")
                    }

                    val trackedStarted = SystemClock.elapsedRealtimeNanos()
                    val tracked = checkNotNull(tracker).update(
                        ptsNs = frame.timestampNs,
                        frameWidth = frame.width,
                        frameHeight = frame.height,
                        lumaBuffer = lumaBuffer,
                        lumaStride = plane.rowStride,
                        detections = detections,
                        recoveryCandidates = decoded.recoveryCandidates,
                        p3Descriptors = if ((featureMask and TrackerFeatureSet.P3_APPEARANCE) != 0) features else null,
                    )
                    val trackerMs = elapsedMs(trackedStarted)

                    val checksum = frameChecksum(frame)
                        if (expectedChecksums != null) {
                            val expected = expectedChecksums[measuredFrame]
                            check(checksum == expected) {
                                "Same-frame replay mismatch at $measuredFrame: CRC32 $checksum vs $expected"
                            }
                        }
                        checksums += checksum
                        ptsValues += frame.timestampNs
                        htpRunTimes += htpRunMs
                        decodeTimes += decodeMs
                        p3LockTimes += p3LockMs
                        p3SampleTimes += p3SampleMs
                        trackerTimes += trackerMs
                        detectionTotal += detections.size
                        trackedTotal += tracked.size
                        maxActive = maxOf(maxActive, tracked.size)
                        tracked.forEach { item ->
                            val life = lives[item.trackId]
                            if (life == null) {
                                lives[item.trackId] = TrackLife(measuredFrame, measuredFrame, 1, 0, 0, item.classId)
                            } else {
                                val gap = measuredFrame - life.lastFrame - 1
                                if (gap > 0) {
                                    life.gapCount++
                                    life.maxGapFrames = maxOf(life.maxGapFrames, gap)
                                }
                                life.lastFrame = measuredFrame
                                life.observedFrames++
                                check(life.classId == item.classId) {
                                    "Track ${item.trackId} changed class ${life.classId}->${item.classId}"
                                }
                            }
                            val label = Yolo11CocoLabels.names.getOrNull(item.classId) ?: "class-${item.classId}"
                            csvRows += listOf(
                                modelName, inputSize.toString(), "TRACK", measuredFrame.toString(),
                                frame.timestampNs.toString(), checksum.toString(),
                                detections.size.toString(), tracked.size.toString(),
                                item.detectionIndex.toString(),
                                item.trackId.toString(),
                                item.classId.toString(),
                                csv(label),
                                fmt(item.confidence.toDouble()),
                                fmt(item.left.toDouble()),
                                fmt(item.top.toDouble()),
                                fmt(item.right.toDouble()),
                                fmt(item.bottom.toDouble()),
                                fmt(htpRunMs),
                                fmt(decodeMs),
                                fmt(p3LockMs),
                                fmt(p3SampleMs),
                                fmt(trackerMs),
                            ).joinToString(",")
                        }
                    csvRows += listOf(
                        modelName, inputSize.toString(), "FRAME", measuredFrame.toString(),
                        frame.timestampNs.toString(), checksum.toString(),
                        detections.size.toString(), tracked.size.toString(),
                        "", "", "", "", "", "", "", "", "",
                        fmt(htpRunMs), fmt(decodeMs), fmt(p3LockMs), fmt(p3SampleMs), fmt(trackerMs),
                    ).joinToString(",")
                    measuredFrame++

                    TestLabProgress.report(
                        "$modelName · HTP + P3 + Tracker",
                        "detections=${detections.size} · tracks=${tracked.size} · P3=${features.size / 256}×256",
                        modelIndex,
                        totalRuns,
                        measuredFrame,
                        0,
                    )
                } finally {
                    frame.close()
                }
            }
            check(checksums.isNotEmpty()) { "$modelName decoded no frames" }
            check(checksums.size == ptsValues.size && checksums.size == htpRunTimes.size) { "$modelName frame/timing count mismatch" }
            return PassResult(
                modelName, checksums, ptsValues, csvRows, inputSize, htpRunTimes, decodeTimes, p3LockTimes, p3SampleTimes,
                trackerTimes, detectionTotal, trackedTotal, lives, maxActive, channels, initMs,
                Process.getElapsedCpuTime() - passCpuStartedMs,
                SystemClock.elapsedRealtime() - passWallStartedMs,
                thermalStatus(power),
            )
        } finally {
            tracker?.close()
            source?.close()
            VulkanYuvPreprocessor.shutdown()
        }
    }

    private fun samplePoints(detections: List<Detection>, width: Int, height: Int, rotationDegrees: Int, inputSize: Int): FloatArray {
        val rotation = ((rotationDegrees % 360) + 360) % 360
        val sourceWidth = if (rotation == 90 || rotation == 270) height else width
        val sourceHeight = if (rotation == 90 || rotation == 270) width else height
        val scale = minOf(inputSize.toFloat() / sourceWidth, inputSize.toFloat() / sourceHeight)
        val resizedWidth = (sourceWidth * scale).roundToInt().coerceIn(1, inputSize)
        val resizedHeight = (sourceHeight * scale).roundToInt().coerceIn(1, inputSize)
        val scaleX = resizedWidth.toFloat() / sourceWidth
        val scaleY = resizedHeight.toFloat() / sourceHeight
        val padLeft = ((inputSize - resizedWidth) / 2).toFloat()
        val padTop = ((inputSize - resizedHeight) / 2).toFloat()
        val points = FloatArray(detections.size * 8)
        detections.forEachIndexed { index, detection ->
            val left = padLeft + detection.box.left * sourceWidth * scaleX
            val top = padTop + detection.box.top * sourceHeight * scaleY
            val right = padLeft + detection.box.right * sourceWidth * scaleX
            val bottom = padTop + detection.box.bottom * sourceHeight * scaleY
            val xs = floatArrayOf(left + (right - left) * 0.25f, left + (right - left) * 0.75f)
            val ys = floatArrayOf(top + (bottom - top) * 0.25f, top + (bottom - top) * 0.75f)
            val offset = index * 8
            points[offset] = xs[0] / 8f - 0.5f
            points[offset + 1] = ys[0] / 8f - 0.5f
            points[offset + 2] = xs[1] / 8f - 0.5f
            points[offset + 3] = ys[0] / 8f - 0.5f
            points[offset + 4] = xs[0] / 8f - 0.5f
            points[offset + 5] = ys[1] / 8f - 0.5f
            points[offset + 6] = xs[1] / 8f - 0.5f
            points[offset + 7] = ys[1] / 8f - 0.5f
        }
        return points
    }

    private fun normalizeUltralyticsFeatureVectors(features: FloatArray, channels: Int) {
        require(channels == 64)
        val vectorSize = channels * 4
        require(features.size % vectorSize == 0)
        var offset = 0
        while (offset < features.size) {
            var vectorNorm2 = 0.0
            for (point in 0 until 4) {
                var pointNorm2 = 0.0
                val pointOffset = offset + point * channels
                for (channel in 0 until channels) {
                    val value = features[pointOffset + channel].toDouble()
                    check(value.isFinite())
                    pointNorm2 += value * value
                }
                check(pointNorm2 == 0.0 || kotlin.math.abs(sqrt(pointNorm2) - 1.0) < 0.02) {
                    "P3 point descriptor is not normalized: ${sqrt(pointNorm2)}"
                }
                vectorNorm2 += pointNorm2
            }
            val vectorNorm = sqrt(vectorNorm2)
            if (vectorNorm > 1e-12) {
                for (index in 0 until vectorSize) {
                    features[offset + index] = (features[offset + index] / vectorNorm).toFloat()
                }
            }
            offset += vectorSize
        }
    }

    private fun transform(width: Int, height: Int, rotationDegrees: Int, inputSize: Int): LetterboxTransform {
        val rotation = ((rotationDegrees % 360) + 360) % 360
        require(rotation == 0 || rotation == 90 || rotation == 180 || rotation == 270)
        val sourceWidth = if (rotation == 90 || rotation == 270) height else width
        val sourceHeight = if (rotation == 90 || rotation == 270) width else height
        val scale = minOf(inputSize.toFloat() / sourceWidth, inputSize.toFloat() / sourceHeight)
        val resizedWidth = (sourceWidth * scale).roundToInt().coerceIn(1, inputSize)
        val resizedHeight = (sourceHeight * scale).roundToInt().coerceIn(1, inputSize)
        return LetterboxTransform(
            sourceWidth, sourceHeight, inputSize, inputSize, resizedWidth, resizedHeight,
            resizedWidth.toFloat() / sourceWidth, resizedHeight.toFloat() / sourceHeight,
            (inputSize - resizedWidth) / 2, (inputSize - resizedHeight) / 2,
        )
    }

    private fun frameChecksum(frame: ru.dronegcs.ai.core.VideoFrame): Long {
        val buffer = frame.planes.single().buffer.duplicate()
        val bytes = ByteArray(buffer.remaining())
        buffer.get(bytes)
        return CRC32().apply { update(bytes) }.value
    }

    private fun parseMetric(report: String, key: String): Double =
        Regex("$key=([0-9.]+)").find(report)?.groupValues?.get(1)?.toDoubleOrNull()
            ?: error("Missing $key in P3 sampling report: $report")

    private fun thermalStatus(power: PowerManager) =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) power.currentThermalStatus else -1

    private fun thermalName(status: Int) = when (status) {
        0 -> "NONE"; 1 -> "LIGHT"; 2 -> "MODERATE"; 3 -> "SEVERE"
        4 -> "CRITICAL"; 5 -> "EMERGENCY"; 6 -> "SHUTDOWN"
        else -> "UNKNOWN($status)"
    }

    private fun elapsedMs(startedNs: Long) =
        (SystemClock.elapsedRealtimeNanos() - startedNs) / 1_000_000.0

    private fun stats(values: List<Double>): String {
        if (values.isEmpty()) return "n/a"
        val sorted = values.sorted()
        fun percentile(fraction: Double) = sorted[((sorted.size - 1) * fraction).roundToInt().coerceIn(0, sorted.lastIndex)]
        return "${fmt(percentile(.50))}/${fmt(percentile(.95))}/${fmt(sorted.last())}"
    }

    private fun fmt(value: Double) = "%.3f".format(Locale.US, value)

    private fun csv(value: String) = "\"" + value.replace("\"", "\"\"") + "\""
}
