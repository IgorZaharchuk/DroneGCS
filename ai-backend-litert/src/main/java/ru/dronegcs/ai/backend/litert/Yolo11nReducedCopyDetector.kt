package ru.dronegcs.ai.backend.litert

import android.content.Context
import android.os.SystemClock
import ru.dronegcs.ai.core.Detector
import ru.dronegcs.ai.core.InferenceResult
import ru.dronegcs.ai.core.VideoFrame
import ru.dronegcs.ai.core.PixelFormat
import ru.dronegcs.ai.preprocess.LetterboxTransform
import ru.dronegcs.ai.preprocess.VulkanYuvPreprocessor
import ru.dronegcs.ai.yolo.YoloDecoder
import ru.dronegcs.ai.yolo.YoloDecoderConfig
import ru.dronegcs.ai.yolo.YoloOutputLayout
import ru.dronegcs.ai.yolo.YoloOutputTensor
import ru.dronegcs.ai.yolo.YoloScoreActivation
import ru.dronegcs.ai.yolo.YoloScoreFormat
import ru.dronegcs.ai.yolo.YoloBoxFormat
import ru.dronegcs.ai.yolo.YoloCoordinateUnits
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Production UVC detector: packed NV21 -> Vulkan CHW FP32 -> one memcpy into
 * persistent LiteRT-managed Qualcomm HTP input -> HTP -> YOLO decode/NMS.
 *
 * The UVC callback owns a pooled direct ByteBuffer until detect() returns.
 * All calls are serialized by LatestFrameProcessor's inference worker.
 */
class Yolo11nReducedCopyDetector(
    context: Context,
    private val inputSize: Int = DEFAULT_INPUT_SIZE,
    private val htpVtcmSizeMb: Int = 0,
    private val modelAsset: String = "yolo11n-$inputSize.tflite",
) : Detector {
    private val appContext = context.applicationContext
    private val modelFile = File(appContext.cacheDir, "yolo11n-reduced-copy-$modelAsset")
    private val candidateCount = candidatesFor(inputSize)
    private var output: FloatArray? = null
    private var initReport: String = "Not initialized"
    private var closed = false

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
            iouThreshold = 0.45f,
            maxDetections = 100,
            classAwareNms = true,
        )
    )

    private val modelFamily: String = if (modelAsset.startsWith("yolo26n-")) "YOLO26n" else "YOLO11n"

    override val backendName: String =
        "Vulkan reduced-copy + LiteRT Qualcomm HTP / $modelFamily ${inputSize}x${inputSize} / ${modelAsset}"

    override fun initialize() {
        check(!closed && initReport == "Not initialized") { "Detector is already initialized or closed" }
        require(inputSize == DEFAULT_INPUT_SIZE || inputSize == 1280) {
            "Unsupported YOLO11n input profile: $inputSize"
        }
        require(htpVtcmSizeMb == -1 || htpVtcmSizeMb == 0 || htpVtcmSizeMb == 8) {
            "Unsupported HTP VTCM profile: ${if (htpVtcmSizeMb == -1) "MAX" else "$htpVtcmSizeMb MiB"}"
        }
        require(
            modelAsset == "yolo11n-$inputSize.tflite" ||
            (modelAsset == "yolo11n-$inputSize-w16a32.tflite" && (inputSize == 960 || inputSize == 1280)) ||
            (modelAsset == "yolo26n-960.tflite" && inputSize == 960)
        ) {
            "Unsupported production model asset: $modelAsset"
        }
        check(VulkanYuvPreprocessor.deviceInfo().startsWith("READY | ")) {
            "Vulkan compute is unavailable: ${VulkanYuvPreprocessor.deviceInfo()}"
        }
        if (!modelFile.isFile || modelFile.length() == 0L) {
            appContext.assets.open(modelAsset).use { source ->
                modelFile.outputStream().use { target -> source.copyTo(target) }
            }
        }
        output = FloatArray((CLASS_COUNT + 4) * candidateCount)
        initReport = VulkanYuvPreprocessor.initializeReducedCopyHtpSession(
            modelFile.absolutePath,
            appContext.applicationInfo.nativeLibraryDir,
            inputSize,
            htpVtcmSizeMb,
        )
        check(initReport.startsWith("PASS | ") &&
            initReport.contains("nonCpuFullyAccelerated=yes") &&
            initReport.contains("sharedInputAddressMatch=yes") &&
            initReport.contains("sharedInputFdValid=yes") &&
            (initReport.contains("inputType=FastRPC") || initReport.contains("inputType=DmaBuf"))
        ) {
            "Qualcomm HTP reduced-copy initialization failed: $initReport"
        }
    }

    override fun detect(frame: VideoFrame): InferenceResult {
        check(initReport.startsWith("PASS | ")) { "Detector is not initialized" }
        require(frame.pixelFormat == PixelFormat.NV21) {
            "Reduced-copy production detector requires packed NV21; got ${frame.pixelFormat}"
        }
        require(frame.planes.size == 1) { "NV21 frame must contain exactly one plane" }
        val plane = frame.planes[0]
        val input = plane.buffer
        require(input.isDirect) { "Reduced-copy NV21 input must be a direct ByteBuffer" }

        val startedNs = SystemClock.elapsedRealtimeNanos()
        val outputTensor = checkNotNull(output) { "Output tensor is not initialized" }
        val nativeReport = VulkanYuvPreprocessor.runReducedCopyNv21Htp(
            input = input,
            inputOffset = input.position(),
            inputLimit = input.limit(),
            rowStride = plane.rowStride,
            width = frame.width,
            height = frame.height,
            rotationDegrees = frame.rotationDegrees,
            outputSize = inputSize,
            output = outputTensor,
        )
        check(nativeReport.startsWith("PASS | ")) {
            "Reduced-copy Vulkan/HTP inference failed: $nativeReport"
        }

        val transform = createTransform(frame.width, frame.height, frame.rotationDegrees)
        val decodeStartedNs = SystemClock.elapsedRealtimeNanos()
        val decoded = decoder.decodeProfiled(
            YoloOutputTensor(intArrayOf(1, CLASS_COUNT + 4, candidateCount), outputTensor),
            transform,
        )
        val decodeWallMs = elapsedMs(decodeStartedNs)
        val completedNs = SystemClock.elapsedRealtimeNanos()

        return InferenceResult(
            frameTimestampNs = frame.timestampNs,
            inferenceStartedNs = startedNs,
            inferenceCompletedNs = completedNs,
            detections = decoded.detections,
            sourceWidth = frame.width,
            sourceHeight = frame.height,
            sourceRotationDegrees = frame.rotationDegrees,
            frameReceivedNs = frame.receivedAtNs,
            diagnostics = buildString {
                append("Backend: Vulkan CHW FP32 → one memcpy → LiteRT Qualcomm HTP\n")
                append("HTP session: $initReport\n")
                append("Stages: $nativeReport\n")
                append(
                    "Decode ms: scores=%.2f boxes=%.2f nms=%.2f wall=%.2f candidates=%d/%d".format(
                        Locale.US,
                        decoded.scoreScanMs,
                        decoded.boxMapMs,
                        decoded.nmsMs,
                        decodeWallMs,
                        decoded.candidatesAboveThreshold,
                        decoded.candidatesScanned,
                    )
                )
                append("\nE2E ms: %.2f".format(Locale.US, elapsedMs(startedNs)))
                append(" | copiesToHtpInput=1 | inputPathFloatArray=false | cpuFallback=false")
            },
        )
    }

    override fun close() {
        if (!closed) {
            closed = true
            initReport = "Closed"
            output = null
            VulkanYuvPreprocessor.shutdown()
        }
    }

    private fun createTransform(width: Int, height: Int, rotationDegrees: Int): LetterboxTransform {
        val rotation = ((rotationDegrees % 360) + 360) % 360
        require(rotation == 0 || rotation == 90 || rotation == 180 || rotation == 270) {
            "Unsupported frame rotation: $rotation"
        }
        val sourceWidth = if (rotation == 90 || rotation == 270) height else width
        val sourceHeight = if (rotation == 90 || rotation == 270) width else height
        val scale = minOf(inputSize.toFloat() / sourceWidth, inputSize.toFloat() / sourceHeight)
        val resizedWidth = (sourceWidth * scale).roundToInt().coerceIn(1, inputSize)
        val resizedHeight = (sourceHeight * scale).roundToInt().coerceIn(1, inputSize)
        return LetterboxTransform(
            sourceWidth = sourceWidth,
            sourceHeight = sourceHeight,
            targetWidth = inputSize,
            targetHeight = inputSize,
            resizedWidth = resizedWidth,
            resizedHeight = resizedHeight,
            scaleX = resizedWidth.toFloat() / sourceWidth,
            scaleY = resizedHeight.toFloat() / sourceHeight,
            padLeft = (inputSize - resizedWidth) / 2,
            padTop = (inputSize - resizedHeight) / 2,
        )
    }

    private fun elapsedMs(startedNs: Long): Double =
        (SystemClock.elapsedRealtimeNanos() - startedNs) / 1_000_000.0

    private companion object {
        const val DEFAULT_INPUT_SIZE = 960
        const val CLASS_COUNT = 80

        fun candidatesFor(size: Int): Int {
            require(size > 0 && size % 32 == 0)
            val s8 = size / 8
            val s16 = size / 16
            val s32 = size / 32
            return s8 * s8 + s16 * s16 + s32 * s32
        }
    }
}
