package ru.dronegcs.ai.backend.litert

import android.content.Context
import android.os.SystemClock
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.BuiltinNpuAcceleratorProvider
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.Environment
import com.google.ai.edge.litert.TensorBuffer
import ru.dronegcs.ai.core.PipelinedDetector
import ru.dronegcs.ai.core.PreparedAiFrame
import ru.dronegcs.ai.core.VideoFrame
import ru.dronegcs.ai.core.InferenceResult
import ru.dronegcs.ai.preprocess.YuvLetterboxPreprocessor
import ru.dronegcs.ai.preprocess.LetterboxTransform
import java.util.concurrent.atomic.AtomicBoolean
import ru.dronegcs.ai.yolo.YoloDecoder
import ru.dronegcs.ai.yolo.YoloDecoderConfig
import ru.dronegcs.ai.yolo.YoloOutputLayout
import ru.dronegcs.ai.yolo.YoloOutputTensor
import ru.dronegcs.ai.yolo.YoloScoreActivation
import ru.dronegcs.ai.yolo.YoloScoreFormat
import ru.dronegcs.ai.yolo.YoloBoxFormat
import ru.dronegcs.ai.yolo.YoloCoordinateUnits

/**
 * YOLO11n COCO detector using LiteRT CompiledModel with strict Qualcomm HTP.
 *
 * The CI export check pins the model contract to float32 NCHW RGB input
 * The input profile is selected at construction (960 or 1280 square). The shared preprocessor
 * already produces contiguous CHW planes, so no layout conversion is needed.
 * All lifecycle and inference calls run on LatestFrameProcessor's worker.
 */
class Yolo11nLiteRtDetector(
    context: Context,
    private val inputSize: Int = DEFAULT_INPUT_SIZE,
    private val modelAsset: String? = null,
    private val cpuThreads: Int = 4,
    private val useVulkanPreprocessing: Boolean = true,
) : PipelinedDetector {
    private val appContext = context.applicationContext
    private val preprocessor = YuvLetterboxPreprocessor(preferVulkan = useVulkanPreprocessing)
    private val candidateCount = candidatesFor(inputSize)
    private val inputElements = inputSize * inputSize * 3
    private val outputElements = (CLASS_COUNT + 4) * candidateCount
    private val decoder = YoloDecoder(
        YoloDecoderConfig(
            classCount = CLASS_COUNT,
            classNames = Yolo11CocoLabels.names,
            outputLayout = YoloOutputLayout.CHANNELS_FIRST,
            boxFormat = YoloBoxFormat.CENTER_XY_WIDTH_HEIGHT,
            scoreFormat = YoloScoreFormat.CLASS_SCORES_ONLY,
            scoreActivation = YoloScoreActivation.NONE,
            // The exported LiteRT YOLO11n head reports xywh normalized to [0, 1].
            coordinateUnits = YoloCoordinateUnits.NORMALIZED,
            confidenceThreshold = 0.25f,
            iouThreshold = 0.45f,
            maxDetections = 100,
            classAwareNms = true,
        )
    )

    private var compiledModel: CompiledModel? = null
    private var inputBuffers: List<TensorBuffer> = emptyList()
    private var outputBuffers: List<TensorBuffer> = emptyList()

    // Two reusable CHW staging tensors: preprocessing fills one while HTP
    // consumes the other. The processor never schedules more than two live slots.
    private val tensorSlots = Array(2) { FloatArray(inputElements) }
    private val slotInUse = BooleanArray(tensorSlots.size)
    private val slotLock = Any()

    private val modelFamily: String =
        if (modelAsset?.startsWith("yolo26n-") == true) "YOLO26n" else "YOLO11n"

    override val backendName: String =
        "LiteRT Qualcomm HTP NPU-only / $modelFamily COCO ${inputSize}x${inputSize}"

    override fun initialize() {
        check(compiledModel == null) { "Detector is already initialized" }

        val options = CompiledModel.Options(Accelerator.NPU).apply {
            // Accelerator.NPU alone silently adds CPU for fallback/partial delegation.
            // Disable it for this qualification run: failure is preferable to a
            // misleading successful CPU execution.
            disableAutoFallbackToCpu()
            qualcommOptions = CompiledModel.QualcommOptions(
                enableJustInTime = true,
                htpPerformanceMode = CompiledModel.QualcommOptions.HtpPerformanceMode.BURST,
            )
        }
        require(inputSize in SUPPORTED_INPUT_SIZES) {
            "Unsupported YOLO11n input size: $inputSize; supported=$SUPPORTED_INPUT_SIZES"
        }
        val selectedModelAsset = modelAsset ?: "yolo11n-${inputSize}.tflite"
        val model = CompiledModel.create(
            appContext.assets,
            selectedModelAsset,
            options,
            RuntimeEnvironment.get(appContext),
        )
        compiledModel = model

        try {
            inputBuffers = model.createInputBuffers()
            outputBuffers = model.createOutputBuffers()
            check(inputBuffers.size == 1) { "YOLO11n expects one input tensor" }
            check(outputBuffers.size == 1) { "YOLO11n expects one output tensor" }

            // Warm up the runtime away from the camera callback and UI thread.
            val warmupInput = FloatArray(inputElements)
            inputBuffers[0].writeFloat(warmupInput)
            model.run(inputBuffers, outputBuffers)
            val warmupOutput = outputBuffers[0].readFloat()
            check(warmupOutput.size == outputElements) {
                "Unexpected YOLO11n ${inputSize} output size: " + warmupOutput.size + "; expected " + outputElements
            }
        } catch (error: Throwable) {
            close()
            throw error
        }
    }

    override fun preprocess(frame: VideoFrame): PreparedAiFrame? {
        checkNotNull(compiledModel) { "Detector is not initialized" }
        val slotIndex = synchronized(slotLock) {
            slotInUse.indices.firstOrNull { !slotInUse[it] }?.also { slotInUse[it] = true }
        } ?: return null

        val preprocessStartedNs = SystemClock.elapsedRealtimeNanos()
        try {
            val letterboxed = preprocessor.process(
                frame, inputSize, inputSize, outputBuffer = tensorSlots[slotIndex],
            )
            val preprocessMs = elapsedMs(preprocessStartedNs)
            return PreparedYoloFrame(
                slotIndex = slotIndex,
                tensor = tensorSlots[slotIndex],
                transform = letterboxed.transform,
                preprocessMs = preprocessMs,
                preprocessStartedNs = preprocessStartedNs,
                preprocessCompletedNs = SystemClock.elapsedRealtimeNanos(),
                frameTimestampNs = frame.timestampNs,
                frameReceivedNs = frame.receivedAtNs,
                sourceWidth = frame.width,
                sourceHeight = frame.height,
                sourceRotationDegrees = frame.rotationDegrees,
            )
        } catch (error: Throwable) {
            releaseSlot(slotIndex)
            throw error
        }
    }

    override fun detectPrepared(frame: PreparedAiFrame): InferenceResult {
        checkNotNull(compiledModel) { "Detector is not initialized" }
        val prepared = frame as? PreparedYoloFrame
            ?: throw IllegalArgumentException("Prepared frame belongs to a different detector")
        val startedNs = SystemClock.elapsedRealtimeNanos()

        var stageStartedNs = SystemClock.elapsedRealtimeNanos()
        inputBuffers[0].writeFloat(prepared.tensor)
        val inputWriteMs = elapsedMs(stageStartedNs)

        stageStartedNs = SystemClock.elapsedRealtimeNanos()
        compiledModel!!.run(inputBuffers, outputBuffers)
        val modelRunMs = elapsedMs(stageStartedNs)

        stageStartedNs = SystemClock.elapsedRealtimeNanos()
        val rawOutput = outputBuffers[0].readFloat()
        check(rawOutput.size == outputElements) {
            "Unexpected YOLO11n output size: " + rawOutput.size + "; expected " + outputElements
        }
        val outputReadMs = elapsedMs(stageStartedNs)

        stageStartedNs = SystemClock.elapsedRealtimeNanos()
        val decodeProfile = decoder.decodeProfiled(
            YoloOutputTensor(
                shape = intArrayOf(1, CLASS_COUNT + 4, candidateCount),
                values = rawOutput,
            ),
            prepared.transform,
        )
        val decodeMs = elapsedMs(stageStartedNs)
        val detections = decodeProfile.detections

        val completedNs = SystemClock.elapsedRealtimeNanos()
        val timings = (
            "AI tensor: input=%dx%d output=[1,%d,%d]\n".format(
                inputSize, inputSize, CLASS_COUNT + 4, candidateCount,
            ) +
            "Preprocess backend: %s\n".format(preprocessor.lastBackend) +
            "Stages ms: prep=%.1f write=%.1f run=%.1f read=%.1f decode=%.1f\n".format(
                prepared.preprocessMs, inputWriteMs, modelRunMs, outputReadMs, decodeMs,
            ) +
            "Decode ms: scores=%.1f boxes=%.1f nms=%.1f candidates=%d/%d".format(
                decodeProfile.scoreScanMs,
                decodeProfile.boxMapMs,
                decodeProfile.nmsMs,
                decodeProfile.candidatesAboveThreshold,
                decodeProfile.candidatesScanned,
            )
        )
        return InferenceResult(
            frameTimestampNs = prepared.frameTimestampNs,
            inferenceStartedNs = startedNs,
            frameReceivedNs = prepared.frameReceivedNs,
            preprocessStartedNs = prepared.preprocessStartedNs,
            preprocessCompletedNs = prepared.preprocessCompletedNs,
            inferenceCompletedNs = completedNs,
            detections = detections,
            sourceWidth = prepared.sourceWidth,
            sourceHeight = prepared.sourceHeight,
            sourceRotationDegrees = prepared.sourceRotationDegrees,
            diagnostics = "${RuntimeEnvironment.status}\n$timings",
        )
    }

    private fun releaseSlot(index: Int) {
        synchronized(slotLock) { slotInUse[index] = false }
    }

    private inner class PreparedYoloFrame(
        private val slotIndex: Int,
        val tensor: FloatArray,
        val transform: LetterboxTransform,
        val preprocessMs: Double,
        override val preprocessStartedNs: Long,
        override val preprocessCompletedNs: Long,
        override val frameTimestampNs: Long,
        override val frameReceivedNs: Long,
        override val sourceWidth: Int,
        override val sourceHeight: Int,
        override val sourceRotationDegrees: Int,
    ) : PreparedAiFrame {
        private val released = AtomicBoolean(false)

        override fun close() {
            if (released.compareAndSet(false, true)) releaseSlot(slotIndex)
        }
    }

    private fun elapsedMs(startedNs: Long): Double =
        (SystemClock.elapsedRealtimeNanos() - startedNs) / 1_000_000.0

    override fun close() {
        val buffersToClose = inputBuffers + outputBuffers
        inputBuffers = emptyList()
        outputBuffers = emptyList()
        buffersToClose.forEach { buffer ->
            try {
                buffer.close()
            } catch (_: Throwable) {
                // Continue releasing the remaining native resources.
            }
        }
        compiledModel?.let { model ->
            try {
                model.close()
            } finally {
                compiledModel = null
            }
        }
    }

    private object RuntimeEnvironment {
        @Volatile
        private var instance: Environment? = null

        @Volatile
        var status: String = "LiteRT runtime not initialized"
            private set

        fun get(context: Context): Environment {
            instance?.let { return it }
            return synchronized(this) {
                instance ?: run {
                    val appContext = context.applicationContext
                    val provider = BuiltinNpuAcceleratorProvider(appContext)
                    val supported = provider.isDeviceSupported()
                    val ready = provider.isLibraryReady()
                    check(supported) {
                        "Qualcomm HTP NPU is not supported on this device"
                    }
                    check(ready) {
                        "LiteRT Qualcomm NPU provider libraries are not ready"
                    }

                    status = "Qualcomm HTP requested; CPU fallback disabled; JIT enabled; deviceSupported=$supported libraryReady=$ready"
                    // Never construct a default CPU environment in NPU-only mode.
                    Environment.create(appContext, provider).also { instance = it }
                }
            }
        }
    }

    private companion object {
        const val DEFAULT_INPUT_SIZE = 960
        const val CLASS_COUNT = 80
        val SUPPORTED_INPUT_SIZES = setOf(960, 1280)

        private fun candidatesFor(size: Int): Int {
            require(size > 0 && size % 32 == 0) { "YOLO input size must be a positive multiple of 32" }
            val stride8 = size / 8
            val stride16 = size / 16
            val stride32 = size / 32
            return stride8 * stride8 + stride16 * stride16 + stride32 * stride32
        }
    }
}
