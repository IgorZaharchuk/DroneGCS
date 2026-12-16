package ru.dronegcs.testlab

import android.content.Context
import android.os.SystemClock
import ru.dronegcs.ai.backend.litert.Yolo11CocoLabels
import ru.dronegcs.ai.core.PixelFormat
import ru.dronegcs.ai.preprocess.LetterboxTransform
import ru.dronegcs.ai.preprocess.VulkanYuvPreprocessor
import ru.dronegcs.ai.yolo.*
import java.io.File
import kotlin.math.roundToInt

internal object ReducedCopyE2eTest {
    private const val SIZE = 960
    private const val CLASSES = 80
    private const val CANDIDATES = 18_900
    private const val WARMUP = 30
    private const val MEASURED = 60
    private const val PAD = 114f / 255f

    private data class Stages(val prep: Double, val write: Double, val run: Double, val read: Double)
    private data class DecodeTotals(var scores: Double = 0.0, var boxes: Double = 0.0, var nms: Double = 0.0, var wall: Double = 0.0)

    fun run(context: Context, shouldStop: () -> Boolean): TestOutcome {
        val modelFile = File(context.cacheDir, "reduced-copy-yolo11n-960.tflite")
        try {
            if (!modelFile.isFile || modelFile.length() == 0L) {
                context.assets.open("yolo11n-960.tflite").use { input ->
                    modelFile.outputStream().use { output -> input.copyTo(output) }
                }
            }
            val device = VulkanYuvPreprocessor.deviceInfo()
            check(device.startsWith("READY | ")) { "Vulkan unavailable: $device" }
            val init = VulkanYuvPreprocessor.initializeReducedCopyHtpSession(
                modelFile.absolutePath, context.applicationInfo.nativeLibraryDir, SIZE,
            )
            check(init.startsWith("PASS | ") && init.contains("nonCpuFullyAccelerated=yes") &&
                init.contains("sharedInputAddressMatch=yes")) { "HTP session qualification failed: $init" }

            val decoder = YoloDecoder(YoloDecoderConfig(
                classCount = CLASSES,
                classNames = Yolo11CocoLabels.names,
                outputLayout = YoloOutputLayout.CHANNELS_FIRST,
                boxFormat = YoloBoxFormat.CENTER_XY_WIDTH_HEIGHT,
                scoreFormat = YoloScoreFormat.CLASS_SCORES_ONLY,
                scoreActivation = YoloScoreActivation.NONE,
                coordinateUnits = YoloCoordinateUnits.NORMALIZED,
                confidenceThreshold = 0.25f,
                iouThreshold = 0.45f,
                maxDetections = 100,
                classAwareNms = true,
            ))
            val output = FloatArray((CLASSES + 4) * CANDIDATES)
            val source = VirtualVideoSource(context)
            val e2e = ArrayList<Double>(MEASURED)
            val sourceMs = ArrayList<Double>(MEASURED)
            val nativeStages = ArrayList<Stages>(MEASURED)
            val decode = DecodeTotals()
            var framesWithDetections = 0
            var detections = 0
            var completed = 0
            try {
                for (index in 0 until WARMUP + MEASURED) {
                    if (shouldStop()) return TestOutcome(TestStatus.SKIP, "Stopped after $completed measured frames")
                    val sourceStart = SystemClock.elapsedRealtimeNanos()
                    val frame = source.frame(index, PixelFormat.NV21)
                    val sourceDuration = elapsedMs(sourceStart)
                    try {
                        val plane = frame.planes.single()
                        check(frame.pixelFormat == PixelFormat.NV21 && plane.buffer.isDirect) {
                            "Test input must be a direct NV21 buffer"
                        }
                        val started = SystemClock.elapsedRealtimeNanos()
                        val native = VulkanYuvPreprocessor.runReducedCopyNv21Htp(
                            plane.buffer, plane.buffer.position(), plane.buffer.limit(), plane.rowStride,
                            frame.width, frame.height, frame.rotationDegrees, SIZE, output, PAD,
                        )
                        check(native.startsWith("PASS | ")) { "Reduced-copy native path failed: $native" }
                        val stages = parseStages(native) ?: error("Missing native stage timings: $native")
                        val decodeStart = SystemClock.elapsedRealtimeNanos()
                        val profile = decoder.decodeProfiled(
                            YoloOutputTensor(intArrayOf(1, CLASSES + 4, CANDIDATES), output),
                            transform(frame.width, frame.height),
                        )
                        val decodeWall = elapsedMs(decodeStart)
                        val total = elapsedMs(started)
                        if (index >= WARMUP) {
                            e2e += total
                            sourceMs += sourceDuration
                            nativeStages += stages
                            completed++
                            if (profile.detections.isNotEmpty()) framesWithDetections++
                            detections += profile.detections.size
                            decode.scores += profile.scoreScanMs
                            decode.boxes += profile.boxMapMs
                            decode.nms += profile.nmsMs
                            decode.wall += decodeWall
                        }
                    } finally {
                        frame.close()
                    }
                }
            } finally {
                source.close()
            }
            check(completed == MEASURED) { "Incomplete measured run: $completed/$MEASURED" }
            check(framesWithDetections > 0) { "YOLO produced no detections in measured frames" }
            val report = buildString {
                append("path=NV21->VulkanCHWFP32->oneMemcpy->LiteRT-DmaBuf/FastRPC->QualcommHTP->YOLO-decode+NMS; ")
                append("input=${SIZE}x${SIZE}; source=1920x1080 NV21 synthetic; warmup=$WARMUP; measured=$completed; ")
                append("modelInit={$init}; ")
                append("e2eMs[p50/p95/max]=${fmt(p(e2e,.50))}/${fmt(p(e2e,.95))}/${fmt(e2e.maxOrNull() ?: 0.0)}; ")
                append("sourceGenerationMs[p50/p95]=${fmt(p(sourceMs,.50))}/${fmt(p(sourceMs,.95))}; ")
                append("vulkanPreprocessMs[p50/p95]=${fmt(p(nativeStages.map { it.prep },.50))}/${fmt(p(nativeStages.map { it.prep },.95))}; ")
                append("htpInputTransferMs[p50/p95]=${fmt(p(nativeStages.map { it.write },.50))}/${fmt(p(nativeStages.map { it.write },.95))}; ")
                append("htpRunMs[p50/p95]=${fmt(p(nativeStages.map { it.run },.50))}/${fmt(p(nativeStages.map { it.run },.95))}; ")
                append("htpOutputReadMs[p50/p95]=${fmt(p(nativeStages.map { it.read },.50))}/${fmt(p(nativeStages.map { it.read },.95))}; ")
                append("decodeMsAvg[score/boxes/nms]=${fmt(decode.scores/completed)}/${fmt(decode.boxes/completed)}/${fmt(decode.nms/completed)}; ")
                append("decodeWallMsAvg=${fmt(decode.wall/completed)}; framesWithDetections=$framesWithDetections/$completed; ")
                append("detections=$detections; copiesToHtpInput=1; inputPathFloatArray=false; cpuFallback=false")
            }
            return TestOutcome(TestStatus.PASS, report)
        } catch (error: Throwable) {
            return TestOutcome(TestStatus.FAIL, "${error.javaClass.simpleName}: ${error.message}")
        } finally {
            VulkanYuvPreprocessor.shutdown()
        }
    }

    private fun transform(width: Int, height: Int): LetterboxTransform {
        val scale = minOf(SIZE.toFloat()/width, SIZE.toFloat()/height)
        val rw = (width*scale).roundToInt().coerceIn(1,SIZE)
        val rh = (height*scale).roundToInt().coerceIn(1,SIZE)
        val left = (SIZE-rw)/2
        val top = (SIZE-rh)/2
        return LetterboxTransform(width,height,SIZE,SIZE,rw,rh,rw.toFloat()/width,rh.toFloat()/height,left,top)
    }

    private fun parseStages(report: String): Stages? {
        val m = Regex("""Stages ms: prep=([0-9]+(?:\.[0-9]+)?) write=([0-9]+(?:\.[0-9]+)?) run=([0-9]+(?:\.[0-9]+)?) read=([0-9]+(?:\.[0-9]+)?)""").find(report) ?: return null
        val v = m.groupValues.drop(1).map { it.toDoubleOrNull() ?: return null }
        if (v.size != 4 || v.any { !it.isFinite() || it <= 0.0 }) return null
        return Stages(v[0],v[1],v[2],v[3])
    }
    private fun elapsedMs(start: Long) = (SystemClock.elapsedRealtimeNanos()-start)/1_000_000.0
    private fun p(values: List<Double>, fraction: Double): Double {
        if (values.isEmpty()) return 0.0
        val sorted = values.sorted()
        return sorted[((sorted.size-1)*fraction).roundToInt().coerceIn(0,sorted.lastIndex)]
    }
    private fun fmt(value: Double) = "%.2f".format(java.util.Locale.US,value)
}
