package ru.dronegcs.ai.yolo

import ru.dronegcs.ai.core.Detection
import ru.dronegcs.ai.preprocess.LetterboxTransform

/**
 * Runtime contract for the user-exported YOLO26s VisDrone model.
 *
 * The detector output is raw [1,14,21504] FP32: four xyxy pixel coordinates
 * followed by ten sigmoid class probabilities. NMS is performed by YoloDecoder.
 * The second model output is the spatial P3 map [1,128,128,128].
 */
object VisDroneYolo26Profile {
    const val INPUT_SIZE = 1024
    const val W8A8_PROFILE_ID = "visdrone-yolo26s-1024-w8a8"
    const val SOURCE_CHECKPOINT_SHA256 =
        "1695b3de737b5884fb8d1616147124ad7514e19c0fd21968c5eee48bc6b1b679"
    const val DETECTION_ATTRIBUTES = 14
    const val DETECTION_CANDIDATES = 21_504
    const val P3_STRIDE = 8
    const val P3_CHANNELS = 128
    const val P3_GRID_SIZE = 128
    const val DESCRIPTOR_VALUES_PER_DETECTION = 4 * P3_CHANNELS

    val decoderConfig: YoloDecoderConfig
        get() = YoloDecoderConfig(
            classCount = VisDroneLabels.names.size,
            classNames = VisDroneLabels.names,
            outputLayout = YoloOutputLayout.CHANNELS_FIRST,
            boxFormat = YoloBoxFormat.LEFT_TOP_RIGHT_BOTTOM,
            scoreFormat = YoloScoreFormat.CLASS_SCORES_ONLY,
            scoreActivation = YoloScoreActivation.NONE,
            coordinateUnits = YoloCoordinateUnits.MODEL_PIXELS,
            confidenceThreshold = 0.25f,
            candidateConfidenceThreshold = 0.065f,
            recoveryIouThreshold = 0.8f,
            maxRecoveryCandidates = 300,
            iouThreshold = 0.45f,
            maxDetections = 100,
            classAwareNms = true,
            classGroupIds = VisDroneLabels.canonicalGroupIds,
            requireNativeScoreReduction = true,
        )

    fun createDecoder(): YoloDecoder = YoloDecoder(decoderConfig)

    /** Strictly validate the detection tensor before decoding or sampling P3. */
    fun validateDetectionOutput(output: YoloOutputTensor) {
        require(output.shape.contentEquals(intArrayOf(1, DETECTION_ATTRIBUTES, DETECTION_CANDIDATES))) {
            "VisDrone YOLO26s detection output must be [1,14,21504], got ${output.shape.contentToString()}"
        }
        require(output.values.size == DETECTION_ATTRIBUTES * DETECTION_CANDIDATES) {
            "VisDrone YOLO26s detection tensor value count does not match [1,14,21504]"
        }
    }

    /**
     * Restore the W8A8 export's normalized xyxy planes to the model-pixel
     * coordinate contract consumed by YoloDecoder. Scores and P3 are untouched.
     */
    fun restoreNormalizedDetectionCoordinates(values: FloatArray) {
        require(values.size == DETECTION_ATTRIBUTES * DETECTION_CANDIDATES) {
            "VisDrone detection buffer does not match [1,14,21504]"
        }
        for (channel in 0 until 4) {
            val offset = channel * DETECTION_CANDIDATES
            for (candidate in 0 until DETECTION_CANDIDATES) {
                val value = values[offset + candidate]
                if (value.isFinite()) values[offset + candidate] = value * INPUT_SIZE
            }
        }
    }

    /** Identity transform for the exact 1024x1024 source crop used by Test Lab. */
    fun cropTransform(): LetterboxTransform = LetterboxTransform(
        sourceWidth = INPUT_SIZE,
        sourceHeight = INPUT_SIZE,
        targetWidth = INPUT_SIZE,
        targetHeight = INPUT_SIZE,
        resizedWidth = INPUT_SIZE,
        resizedHeight = INPUT_SIZE,
        scaleX = 1f,
        scaleY = 1f,
        padLeft = 0,
        padTop = 0,
    )

    /**
     * Four quarter-box sample points in P3 stride-8 grid coordinates.
     * The order is top-left, top-right, bottom-left, bottom-right; descriptors
     * returned by the native sampler use the same point-major ordering.
     */
    fun p3SamplePoints(detections: List<Detection>): FloatArray {
        val points = FloatArray(detections.size * 8)
        detections.forEachIndexed { index, detection ->
            val box = detection.box
            val left = box.left * INPUT_SIZE
            val top = box.top * INPUT_SIZE
            val width = (box.right - box.left) * INPUT_SIZE
            val height = (box.bottom - box.top) * INPUT_SIZE
            val x1 = (left + width * 0.25f) / P3_STRIDE
            val x2 = (left + width * 0.75f) / P3_STRIDE
            val y1 = (top + height * 0.25f) / P3_STRIDE
            val y2 = (top + height * 0.75f) / P3_STRIDE
            val offset = index * 8
            points[offset] = x1
            points[offset + 1] = y1
            points[offset + 2] = x2
            points[offset + 3] = y1
            points[offset + 4] = x1
            points[offset + 5] = y2
            points[offset + 6] = x2
            points[offset + 7] = y2
        }
        return points
    }
}
