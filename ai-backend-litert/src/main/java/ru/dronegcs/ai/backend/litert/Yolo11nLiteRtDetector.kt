package ru.dronegcs.ai.backend.litert

import android.content.Context
import android.os.SystemClock
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.BuiltinNpuAcceleratorProvider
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
 * YOLO11n COCO detector using LiteRT CompiledModel with Qualcomm NPU first and CPU fallback.
 *
 * The CI export check pins the model contract to float32 NCHW RGB input
 * [1,3,640,640] and raw YOLO output [1,84,8400]. The shared preprocessor
 * already produces contiguous CHW planes, so no layout conversion is needed.
 * All lifecycle and inference calls run on LatestFrameProcessor's worker.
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
    private val chwInput = FloatArray(INPUT_ELEMENTS)

    override val backendName: String = "LiteRT NPU (Qualcomm HTP requested) -> CPU fallback / YOLO11n COCO"

    override fun initialize() {
        check(compiledModel == null) { "Detector is already initialized" }

        val options = CompiledModel.Options(Accelerator.NPU, Accelerator.CPU).apply {
            cpuOptions = CompiledModel.CpuOptions(numThreads = cpuThreads)
            qualcommOptions = CompiledModel.QualcommOptions(
                htpPerformanceMode = CompiledModel.QualcommOptions.HtpPerformanceMode.BURST,
                profiling = CompiledModel.QualcommOptions.Profiling.BASIC,
            )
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
            inputBuffers[0].writeFloat(chwInput)
            model.run(inputBuffers, outputBuffers)
            val warmupOutput = outputBuffers[0].readFloat()
            check(warmupOutput.size == OUTPUT_ELEMENTS) {
                "Unexpected YOLO11n output size: " + warmupOutput.size + "; expected " + OUTPUT_ELEMENTS
            }
        } catch (error: Throwable) {
            close()
            throw error
        }
    }

    override fun detect(frame: ru.dronegcs.ai.core.VideoFrame): InferenceResult {
        checkNotNull(compiledModel) { "Detector is not initialized" }
        val startedNs = SystemClock.elapsedRealtimeNanos()

        var stageStartedNs = SystemClock.elapsedRealtimeNanos()
        val letterboxed = preprocessor.process(frame, INPUT_SIZE, INPUT_SIZE)
        val preprocessMs = elapsedMs(stageStartedNs)

        // The preprocessor already returns the exact contiguous CHW tensor.
        // Pass it directly to LiteRT instead of copying another 4.9 MB per frame.
        val modelInput = letterboxed.tensor.data
        val copyMs = 0.0

        var inputStats = ""
        var inputStatsMs = 0.0
        if (ENABLE_TENSOR_DIAGNOSTICS) {
            stageStartedNs = SystemClock.elapsedRealtimeNanos()
            inputStats = summarizeInput(chwInput)
            inputStatsMs = elapsedMs(stageStartedNs)
        }

        stageStartedNs = SystemClock.elapsedRealtimeNanos()
        inputBuffers[0].writeFloat(modelInput)
        val inputWriteMs = elapsedMs(stageStartedNs)

        stageStartedNs = SystemClock.elapsedRealtimeNanos()
        compiledModel!!.run(inputBuffers, outputBuffers)
        val modelRunMs = elapsedMs(stageStartedNs)
        val nativeExecutionMs = compiledModel!!.lastNativeInferenceDurationNanoseconds / 1_000_000.0

        stageStartedNs = SystemClock.elapsedRealtimeNanos()
        val rawOutput = outputBuffers[0].readFloat()
        check(rawOutput.size == OUTPUT_ELEMENTS) {
            "Unexpected YOLO11n output size: " + rawOutput.size + "; expected " + OUTPUT_ELEMENTS
        }
        val outputReadMs = elapsedMs(stageStartedNs)

        var outputStats = ""
        var outputStatsMs = 0.0
        if (ENABLE_TENSOR_DIAGNOSTICS) {
            stageStartedNs = SystemClock.elapsedRealtimeNanos()
            outputStats = summarizeOutput(rawOutput)
            outputStatsMs = elapsedMs(stageStartedNs)
        }

        stageStartedNs = SystemClock.elapsedRealtimeNanos()
        val detections = decoder.decode(
            YoloOutputTensor(
                shape = intArrayOf(1, 84, 8400),
                values = rawOutput,
            ),
            letterboxed.transform,
        )
        val decodeMs = elapsedMs(stageStartedNs)

        val completedNs = SystemClock.elapsedRealtimeNanos()
        val timings = "Stages ms: prep=%.1f write=%.1f run=%.1f native=%.1f read=%.1f decode=%.1f".format(
            preprocessMs, inputWriteMs, modelRunMs, nativeExecutionMs, outputReadMs, decodeMs,
        )
        val runtimeStatus = RuntimeEnvironment.status
        val diagnostics = if (ENABLE_TENSOR_DIAGNOSTICS) {
            "$runtimeStatus\n$timings\n$inputStats\n$outputStats"
        } else {
            "$runtimeStatus\n$timings"
        }
        return InferenceResult(
            frameTimestampNs = frame.timestampNs,
            inferenceStartedNs = startedNs,
            inferenceCompletedNs = completedNs,
            detections = detections,
            sourceWidth = frame.width,
            sourceHeight = frame.height,
            sourceRotationDegrees = frame.rotationDegrees,
            diagnostics = diagnostics,
        )
    }

    private fun elapsedMs(startedNs: Long): Double =
        (SystemClock.elapsedRealtimeNanos() - startedNs) / 1_000_000.0

    private fun summarizeInput(values: FloatArray): String {
        var min = Float.POSITIVE_INFINITY
        var max = Float.NEGATIVE_INFINITY
        var sum = 0.0
        var finite = 0
        for (value in values) {
            if (!value.isFinite()) continue
            min = minOf(min, value)
            max = maxOf(max, value)
            sum += value
            finite++
        }
        val mean = if (finite > 0) sum / finite else Double.NaN
        return "Input RGB: min=%.3f max=%.3f mean=%.3f finite=%d/%d".format(
            min, max, mean, finite, values.size
        )
    }

    private fun summarizeOutput(values: FloatArray): String {
        var outputMin = Float.POSITIVE_INFINITY
        var outputMax = Float.NEGATIVE_INFINITY
        var outputFinite = 0
        var scoreMin = Float.POSITIVE_INFINITY
        var scoreMax = Float.NEGATIVE_INFINITY
        val bestScores = FloatArray(CANDIDATE_COUNT) { Float.NEGATIVE_INFINITY }
        val bestClasses = IntArray(CANDIDATE_COUNT) { -1 }

        for (value in values) {
            if (value.isFinite()) {
                outputMin = minOf(outputMin, value)
                outputMax = maxOf(outputMax, value)
                outputFinite++
            }
        }
        for (classId in 0 until CLASS_COUNT) {
            val channelOffset = (4 + classId) * CANDIDATE_COUNT
            for (candidate in 0 until CANDIDATE_COUNT) {
                val score = values[channelOffset + candidate]
                if (!score.isFinite()) continue
                scoreMin = minOf(scoreMin, score)
                scoreMax = maxOf(scoreMax, score)
                if (score > bestScores[candidate]) {
                    bestScores[candidate] = score
                    bestClasses[candidate] = classId
                }
            }
        }

        val above001 = bestScores.count { it >= 0.01f }
        val above010 = bestScores.count { it >= 0.10f }
        val above025 = bestScores.count { it >= 0.25f }
        val top = bestScores.indices
            .filter { bestScores[it].isFinite() }
            .sortedByDescending { bestScores[it] }
            .take(5)
            .joinToString(" | ") { candidate ->
                val classId = bestClasses[candidate]
                val label = Yolo11CocoLabels.names.getOrNull(classId) ?: "class-$classId"
                val boxOffset = candidate
                val x = values[boxOffset]
                val y = values[CANDIDATE_COUNT + boxOffset]
                val w = values[2 * CANDIDATE_COUNT + boxOffset]
                val h = values[3 * CANDIDATE_COUNT + boxOffset]
                "$label#$candidate:%.3f xywh=%.3f,%.3f,%.3f,%.3f".format(
                    bestScores[candidate], x, y, w, h
                )
            }
            .ifEmpty { "none (no finite class scores)" }

        return buildString {
            append("Output: min=%.3f max=%.3f finite=%d/%d".format(
                outputMin, outputMax, outputFinite, values.size
            ))
            append("\nClass scores: min=%.3f max=%.3f".format(scoreMin, scoreMax))
            append("\nCandidates best-class >= .01/.10/.25: $above001/$above010/$above025")
            append("\nTop candidates: $top")
        }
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
                    status = "NPU deviceSupported=$supported libraryReady=$ready; NPU requested, CPU fallback enabled"
                    val environment = if (supported && ready) {
                        Environment.create(appContext, provider)
                    } else {
                        Environment.create(appContext)
                    }
                    instance = environment
                    environment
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
        const val CANDIDATE_COUNT = 8400
        const val ENABLE_TENSOR_DIAGNOSTICS = false
    }
}
