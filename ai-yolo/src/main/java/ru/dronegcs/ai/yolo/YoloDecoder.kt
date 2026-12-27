package ru.dronegcs.ai.yolo

import ru.dronegcs.ai.core.Detection
import ru.dronegcs.ai.core.NormalizedBox
import ru.dronegcs.ai.preprocess.LetterboxTransform
import ru.dronegcs.ai.preprocess.NativeYoloScoreReducer
import kotlin.math.exp

/** How candidate rows are arranged in the model output tensor. */
enum class YoloOutputLayout {
    /** [1, attributes, candidates] or [attributes, candidates], common in YOLOv8 exports. */
    CHANNELS_FIRST,

    /** [1, candidates, attributes] or [candidates, attributes], common in YOLOv5 exports. */
    CANDIDATES_FIRST,
}

/** Coordinate encoding used by the first four values of each candidate. */
enum class YoloBoxFormat {
    CENTER_XY_WIDTH_HEIGHT,
    LEFT_TOP_RIGHT_BOTTOM,
}

/** Whether candidate scores contain class scores only or objectness followed by class scores. */
enum class YoloScoreFormat {
    CLASS_SCORES_ONLY,
    OBJECTNESS_AND_CLASS_SCORES,
}

/** Some exports expose probabilities, while others expose logits. */
enum class YoloScoreActivation {
    NONE,
    SIGMOID,
}

/** Whether box coordinates are expressed in model-canvas pixels or in [0, 1]. */
enum class YoloCoordinateUnits {
    MODEL_PIXELS,
    NORMALIZED,
}

/**
 * A raw, row-major model output. Supports rank-2 tensors and rank-3 tensors
 * with a single batch. Backend adapters should preserve the original values
 * and shape and must not apply NMS before passing the output here.
 */
data class YoloOutputTensor(
    val shape: IntArray,
    val values: FloatArray,
)

/** Explicit model-export contract; no assumptions are made from model names. */
data class YoloDecoderConfig(
    val classCount: Int,
    val classNames: List<String> = emptyList(),
    val outputLayout: YoloOutputLayout = YoloOutputLayout.CANDIDATES_FIRST,
    val boxFormat: YoloBoxFormat = YoloBoxFormat.CENTER_XY_WIDTH_HEIGHT,
    val scoreFormat: YoloScoreFormat = YoloScoreFormat.CLASS_SCORES_ONLY,
    val scoreActivation: YoloScoreActivation = YoloScoreActivation.NONE,
    val coordinateUnits: YoloCoordinateUnits = YoloCoordinateUnits.MODEL_PIXELS,
    val confidenceThreshold: Float = 0.25f,
    /** Lower score floor for tracker association and its loose-NMS recovery candidate set. */
    val candidateConfidenceThreshold: Float = confidenceThreshold,
    val recoveryIouThreshold: Float = 0.8f,
    val maxRecoveryCandidates: Int = 300,
    val iouThreshold: Float = 0.45f,
    val maxDetections: Int = 100,
    val classAwareNms: Boolean = true,
    /** Optional grouping for NMS; Detection.classId always remains the source class. */
    val classGroupIds: List<Int>? = null,
    /** Active production profiles require native score reduction and never fall back to Kotlin scanning. */
    internal val allowGenericScoreFallbackForTests: Boolean = false,
) {
    init {
        require(classCount > 0) { "classCount must be positive" }
        require(classGroupIds == null || classGroupIds.size == classCount) {
            "classGroupIds must contain exactly classCount entries"
        }
        require(classNames.isEmpty() || classNames.size == classCount) {
            "classNames must be empty or contain exactly classCount entries"
        }
        require(confidenceThreshold in 0f..1f)
        require(candidateConfidenceThreshold in 0f..confidenceThreshold)
        require(recoveryIouThreshold in 0f..1f)
        require(maxRecoveryCandidates > 0)
        require(iouThreshold in 0f..1f)
        require(maxDetections > 0)
    }
}

/**
 * Decodes common YOLO detection heads into the app-wide Detection contract.
 *
 * The decoder handles layout, optional objectness, score activation, box
 * conversion, inverse letterbox mapping, clipping, and NMS. Model-specific
 * output tensor creation remains the responsibility of each inference backend.
 */
data class YoloDecodeProfile(
    val detections: List<Detection>,
    /** NMS-filtered rows down to the tracker low-score floor, with P3 row alignment. */
    val trackerCandidates: List<Detection>,
    /** Loose-NMS rows from the low-score candidate set, for upstream lost-box recovery. */
    val recoveryCandidates: List<Detection>,
    val scoreScanMs: Double,
    val boxMapMs: Double,
    val nmsMs: Double,
    val candidatesScanned: Int,
    val candidatesAboveThreshold: Int,
)

/**
 * Decodes common YOLO detection heads into the app-wide Detection contract.
 */
class YoloDecoder(
    private val config: YoloDecoderConfig,
) {
    fun decode(
        output: YoloOutputTensor,
        transform: LetterboxTransform,
    ): List<Detection> = decodeProfiled(output, transform).detections

    /**
     * Profiled two-pass decoder. The score pass scans the 80 class channels once;
     * the geometry pass touches only candidates that passed the confidence gate.
     * Tensor shape is validated once by TensorView, so hot-loop reads are unchecked.
     */
    fun decodeProfiled(
        output: YoloOutputTensor,
        transform: LetterboxTransform,
    ): YoloDecodeProfile {
        require(transform.targetWidth > 0 && transform.targetHeight > 0)
        val tensor = TensorView(output, config)
        val candidateIndices = IntArray(tensor.candidateCount)
        val bestClasses = IntArray(tensor.candidateCount)
        val confidences = FloatArray(tensor.candidateCount)
        var acceptedCount = 0

        val scoreStartedNs = System.nanoTime()
        val nativeEligible =
            config.outputLayout == YoloOutputLayout.CHANNELS_FIRST &&
            config.scoreFormat == YoloScoreFormat.CLASS_SCORES_ONLY &&
            config.scoreActivation == YoloScoreActivation.NONE
        if (nativeEligible) {
            acceptedCount = NativeYoloScoreReducer.reduceChannelsFirst(
                output.values,
                tensor.candidateCount,
                config.classCount,
                config.candidateConfidenceThreshold,
                candidateIndices,
                bestClasses,
                confidences,
            )
        }
        if (!config.allowGenericScoreFallbackForTests) {
            check(nativeEligible) {
                "Production YOLO decoding requires channels-first class-score output for native score reduction"
            }
            check(acceptedCount >= 0) {
                "Required native YOLO score reducer is unavailable or failed; Kotlin score fallback is disabled"
            }
        } else if (!nativeEligible || acceptedCount < 0) {
            acceptedCount = 0
            for (candidateIndex in 0 until tensor.candidateCount) {
                val objectness = if (config.scoreFormat == YoloScoreFormat.OBJECTNESS_AND_CLASS_SCORES) {
                    activate(tensor.value(candidateIndex, 4))
                } else {
                    1f
                }
                if (!objectness.isFinite() || objectness <= 0f) continue

                var bestClass = -1
                var bestClassScore = Float.NEGATIVE_INFINITY
                for (classIndex in 0 until config.classCount) {
                    val scoreIndex = if (config.scoreFormat == YoloScoreFormat.OBJECTNESS_AND_CLASS_SCORES) {
                        5 + classIndex
                    } else {
                        4 + classIndex
                    }
                    val score = activate(tensor.value(candidateIndex, scoreIndex))
                    if (score.isFinite() && score > bestClassScore) {
                        bestClassScore = score
                        bestClass = classIndex
                    }
                }

                val confidence = objectness * bestClassScore
                if (bestClass >= 0 && confidence.isFinite() && confidence >= config.candidateConfidenceThreshold) {
                    candidateIndices[acceptedCount] = candidateIndex
                    bestClasses[acceptedCount] = bestClass
                    confidences[acceptedCount] = confidence.coerceIn(0f, 1f)
                    acceptedCount++
                }
            }
        }
        val scoreScanMs = (System.nanoTime() - scoreStartedNs) / 1_000_000.0

        val candidates = ArrayList<Detection>(acceptedCount)
        val boxStartedNs = System.nanoTime()
        val scaleX = if (config.coordinateUnits == YoloCoordinateUnits.NORMALIZED) {
            transform.targetWidth.toFloat()
        } else {
            1f
        }
        val scaleY = if (config.coordinateUnits == YoloCoordinateUnits.NORMALIZED) {
            transform.targetHeight.toFloat()
        } else {
            1f
        }
        val contentLeft = transform.padLeft.toFloat()
        val contentTop = transform.padTop.toFloat()
        val contentRight = (transform.padLeft + transform.resizedWidth).toFloat()
        val contentBottom = (transform.padTop + transform.resizedHeight).toFloat()

        for (acceptedIndex in 0 until acceptedCount) {
            val candidateIndex = candidateIndices[acceptedIndex]
            val raw0 = tensor.value(candidateIndex, 0)
            val raw1 = tensor.value(candidateIndex, 1)
            val raw2 = tensor.value(candidateIndex, 2)
            val raw3 = tensor.value(candidateIndex, 3)
            if (!raw0.isFinite() || !raw1.isFinite() || !raw2.isFinite() || !raw3.isFinite()) continue

            val left: Float
            val top: Float
            val right: Float
            val bottom: Float
            when (config.boxFormat) {
                YoloBoxFormat.CENTER_XY_WIDTH_HEIGHT -> {
                    val centerX = raw0 * scaleX
                    val centerY = raw1 * scaleY
                    val width = raw2 * scaleX
                    val height = raw3 * scaleY
                    if (width <= 0f || height <= 0f) continue
                    left = centerX - width / 2f
                    top = centerY - height / 2f
                    right = centerX + width / 2f
                    bottom = centerY + height / 2f
                }
                YoloBoxFormat.LEFT_TOP_RIGHT_BOTTOM -> {
                    left = raw0 * scaleX
                    top = raw1 * scaleY
                    right = raw2 * scaleX
                    bottom = raw3 * scaleY
                    if (right <= left || bottom <= top) continue
                }
            }

            val clippedLeft = maxOf(left, contentLeft)
            val clippedTop = maxOf(top, contentTop)
            val clippedRight = minOf(right, contentRight)
            val clippedBottom = minOf(bottom, contentBottom)
            if (clippedRight <= clippedLeft || clippedBottom <= clippedTop) continue

            val sourceTopLeft = transform.toSourceNormalized(clippedLeft, clippedTop)
            val sourceBottomRight = transform.toSourceNormalized(clippedRight, clippedBottom)
            val box = NormalizedBox(
                left = sourceTopLeft.first,
                top = sourceTopLeft.second,
                right = sourceBottomRight.first,
                bottom = sourceBottomRight.second,
            )
            if (box.right <= box.left || box.bottom <= box.top) continue

            val bestClass = bestClasses[acceptedIndex]
            candidates += Detection(
                classId = bestClass,
                label = config.classNames.getOrNull(bestClass) ?: bestClass.toString(),
                confidence = confidences[acceptedIndex],
                box = box,
            )
        }
        val boxMapMs = (System.nanoTime() - boxStartedNs) / 1_000_000.0

        val nmsStartedNs = System.nanoTime()
        val recoveryCandidates = NonMaximumSuppression.apply(
            detections = candidates,
            iouThreshold = config.recoveryIouThreshold,
            maxDetections = config.maxRecoveryCandidates,
            classAware = config.classAwareNms,
            classGroupIds = config.classGroupIds,
        )
        val trackerCandidates = NonMaximumSuppression.apply(
            detections = candidates,
            iouThreshold = config.iouThreshold,
            maxDetections = config.maxDetections,
            classAware = config.classAwareNms,
            classGroupIds = config.classGroupIds,
        )
        val detections = trackerCandidates.filter { it.confidence >= config.confidenceThreshold }
        val nmsMs = (System.nanoTime() - nmsStartedNs) / 1_000_000.0

        return YoloDecodeProfile(
            detections = detections,
            trackerCandidates = trackerCandidates,
            recoveryCandidates = recoveryCandidates,
            scoreScanMs = scoreScanMs,
            boxMapMs = boxMapMs,
            nmsMs = nmsMs,
            candidatesScanned = tensor.candidateCount,
            candidatesAboveThreshold = acceptedCount,
        )
    }

    private fun activate(value: Float): Float = when (config.scoreActivation) {
        YoloScoreActivation.NONE -> value
        YoloScoreActivation.SIGMOID -> {
            val result = if (value >= 0f) {
                1.0 / (1.0 + exp(-value.toDouble()))
            } else {
                val expValue = exp(value.toDouble())
                expValue / (1.0 + expValue)
            }
            result.toFloat()
        }
    }

    private class TensorView(
        output: YoloOutputTensor,
        config: YoloDecoderConfig,
    ) {
        private val data = output.values
        val candidateCount: Int
        private val attributeCount: Int
        private val channelsFirst: Boolean

        init {
            val shape = output.shape
            require(shape.size == 2 || shape.size == 3) {
                "YOLO output must be rank 2 or rank 3 with batch size 1"
            }
            if (shape.size == 3) {
                require(shape[0] == 1) { "Only batch size 1 is supported" }
            }
            val rows = shape[shape.size - 2]
            val columns = shape[shape.size - 1]
            require(rows > 0 && columns > 0)
            val expectedAttributes = 4 + config.classCount +
                if (config.scoreFormat == YoloScoreFormat.OBJECTNESS_AND_CLASS_SCORES) 1 else 0

            channelsFirst = config.outputLayout == YoloOutputLayout.CHANNELS_FIRST
            attributeCount = if (channelsFirst) rows else columns
            candidateCount = if (channelsFirst) columns else rows
            require(attributeCount == expectedAttributes) {
                "Expected $expectedAttributes attributes, got $attributeCount; check classCount and output layout"
            }
            val expectedSize = shape.fold(1L) { total, dimension ->
                Math.multiplyExact(total, dimension.toLong())
            }
            require(expectedSize == data.size.toLong()) {
                "Tensor shape contains $expectedSize values, but data contains ${data.size}"
            }
        }

        fun value(candidate: Int, attribute: Int): Float {
            // Callers iterate only within dimensions validated in TensorView.init.
            val index = if (channelsFirst) {
                attribute * candidateCount + candidate
            } else {
                candidate * attributeCount + attribute
            }
            return data[index]
        }
    }
}
