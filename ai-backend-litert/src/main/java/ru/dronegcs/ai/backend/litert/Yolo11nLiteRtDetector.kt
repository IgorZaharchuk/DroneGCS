package ru.dronegcs.ai.backend.litert

import android.content.Context
import android.os.SystemClock
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.Environment
import com.google.ai.edge.litert.TensorBuffer
import ru.dronegcs.ai.core.Detector
import ru.dronegcs.ai.core.InferenceResult
import ru.dronegcs.ai.preprocess.YuvLetterboxPreprocessor
import ru.dronegcs.ai.yolo.YoloDecoder
import ru.dronegcs.ai.yolo.YoloDecoderConfig
import ru.dronegcs.ai.yolo.YoloOutputLayout
import ru.dronegcs.ai.yolo.YoloOutputTensor
import ru.dronegcs.ai.yolo.YoloScoreActivation
import ru.dronegcs.ai.yolo.YoloScoreFormat
import ru.dronegcs.ai.yolo.YoloBoxFormat
import ru.dronegcs.ai.yolo.YoloCoordinateUnits

/**
 * YOLO11n COCO detector using LiteRT CompiledModel on CPU.
 *
 * The model contract is checked by scripts/prepare_yolo11n.py before the APK
 * is assembled: float32 NHWC RGB input [1,640,640,3] and raw YOLO output
 * [1,84,8400]. All lifecycle and inference calls are made by
 * LatestFrameProcessor on its single background worker.
 */
class Yolo11nLiteRtDetector(
    context: Context,
    private val modelAsset: String = MODEL_ASSET,
    private val cpuThreads: Int = 4,
) : Detector {
    private val appContext = context.applicationContext
    private val preprocessor = YuvLetterboxPreprocessor()
    private val decoder = YoloDecoder(
        YoloDecoderConfig(
            classCount = CLASS_COUNT,
            classNames = Yolo11CocoLabels.names,
            outputLayout = YoloOutputLayout.CHANNELS_FIRST,
            boxFormat = YoloBoxFormat.CENTER_XY_WIDTH_HEIGHT,
            scoreFormat = YoloScoreFormat.CLASS_SCORES_ONLY,
            scoreActivation = YoloScoreActivation.NONE,
            coordinateUnits = YoloCoordinateUnits.MODEL_PIXELS,
            confidenceThreshold = 0.25f,
            iouThreshold = 0.45f,
            maxDetections = 100,
            classAwareNms = true,
        )
    )

    private var compiledModel: CompiledModel? = null
    private var inputBuffers: List<TensorBuffer> = emptyList()
    private var outputBuffers: List<TensorBuffer> = emptyList()
    private val nhwcInput = FloatArray(INPUT_ELEMENTS)

    override val backendName: String = "LiteRT CPU / YOLO11n COCO"

    override fun initialize() {
        check(compiledModel == null) { "Detector is already initialized" }

        val options = CompiledModel.Options(Accelerator.CPU).apply {
            cpuOptions = CompiledModel.CpuOptions(numThreads = cpuThreads)
        }
        val model = CompiledModel.create(
            appContext.assets,
            modelAsset,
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
            inputBuffers[0].writeFloat(nhwcInput)
            model.run(inputBuffers, outputBuffers)
            val warmupOutput = outputBuffers[0].readFloat()
            check(warmupOutput.size == OUTPUT_ELEMENTS) {
                "Unexpected YOLO11n output size: ${warmupOutput.size}; expected $OUTPUT_ELEMENTS"
            }
        } catch (error: Throwable) {
            close()
            throw error
        }
    }

    override fun detect(frame: ru.dronegcs.ai.core.VideoFrame): InferenceResult {
        val model = checkNotNull(compiledModel) { "Detector is not initialized" }
        val startedNs = SystemClock.elapsedRealtimeNanos()
        val letterboxed = preprocessor.process(frame, INPUT_SIZE, INPUT_SIZE)
        val chw = letterboxed.tensor.data
        val planeSize = INPUT_SIZE * INPUT_SIZE

        // Ultralytics LiteRT export uses NHWC RGB float32 input; the shared
        // preprocessor intentionally keeps its backend-neutral CHW contract.
        for (pixel in 0 until planeSize) {
            nhwcInput[pixel * 3] = chw[pixel]
            nhwcInput[pixel * 3 + 1] = chw[planeSize + pixel]
            nhwcInput[pixel * 3 + 2] = chw[2 * planeSize + pixel]
        }

        inputBuffers[0].writeFloat(nhwcInput)
        model.run(inputBuffers, outputBuffers)
        val rawOutput = outputBuffers[0].readFloat()
        check(rawOutput.size == OUTPUT_ELEMENTS) {
            "Unexpected YOLO11n output size: ${rawOutput.size}; expected $OUTPUT_ELEMENTS"
        }

        val detections = decoder.decode(
            YoloOutputTensor(
                shape = intArrayOf(1, 84, 8400),
                values = rawOutput,
            ),
            letterboxed.transform,
        )
        val completedNs = SystemClock.elapsedRealtimeNanos()
        return InferenceResult(
            frameTimestampNs = frame.timestampNs,
            inferenceStartedNs = startedNs,
            inferenceCompletedNs = completedNs,
            detections = detections,
            sourceWidth = frame.width,
            sourceHeight = frame.height,
        )
    }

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

        fun get(context: Context): Environment {
            instance?.let { return it }
            return synchronized(this) {
                instance ?: Environment.create(context.applicationContext).also {
                    instance = it
                }
            }
        }
    }

    private companion object {
        const val MODEL_ASSET = "yolo11n.tflite"
        const val INPUT_SIZE = 640
        const val CLASS_COUNT = 80
        const val INPUT_ELEMENTS = INPUT_SIZE * INPUT_SIZE * 3
        const val OUTPUT_ELEMENTS = 84 * 8400
    }
}
