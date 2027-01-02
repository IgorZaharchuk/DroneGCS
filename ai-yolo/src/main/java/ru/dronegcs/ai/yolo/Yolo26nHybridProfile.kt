package ru.dronegcs.ai.yolo

import ru.dronegcs.ai.core.Detection
import ru.dronegcs.ai.preprocess.LetterboxTransform

/**
 * Runtime ABI for the pinned YOLO26n Hybrid 10-class W8A8 export.
 * Source class IDs and labels are preserved; association grouping is auxiliary.
 */
object Yolo26nHybridProfile {
    const val INPUT_SIZE = 1024
    const val W8A8_PROFILE_ID = "yolo26n-hybrid-10class-1024-w8a8"
    const val SOURCE_CHECKPOINT_SHA256 =
        "e8c71ca6321f3bd5eb46e2a4c29e94522e7461a4d60b1e527baab396d55dc5ff"
    const val MODEL_SHA256 =
        "4c4b23909c3052a7596280fab2f735c5f00c26dcdf6a5902a74cfdadcc1d9feb"
    const val DETECTION_ATTRIBUTES = 14
    const val DETECTION_CANDIDATES = 21_504
    const val P3_STRIDE = 8
    const val P3_CHANNELS = 64
    const val P3_GRID_SIZE = 128
    const val DESCRIPTOR_VALUES_PER_DETECTION = 4 * P3_CHANNELS

    val CLASS_NAMES = listOf(
        "person",
        "car",
        "bus",
        "truck",
        "two_three_wheeler",
        "airplane",
        "bird",
        "train",
        "boat",
        "animal",
    )

    // Keep source IDs intact in Detection metadata. Only association/NMS uses these groups:
    // person; light vehicle; road vehicles; airplane; bird; train; boat; animal.
    val CANONICAL_GROUP_IDS = listOf(0, 2, 2, 2, 1, 3, 4, 5, 6, 7)

    val decoderConfig: YoloDecoderConfig
        get() = YoloDecoderConfig(
            classCount = CLASS_NAMES.size,
            classNames = CLASS_NAMES,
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
            classGroupIds = CANONICAL_GROUP_IDS,
        )

    fun createDecoder(): YoloDecoder = YoloDecoder(decoderConfig)

    fun validateDetectionOutput(output: YoloOutputTensor) {
        require(output.shape.contentEquals(intArrayOf(1, DETECTION_ATTRIBUTES, DETECTION_CANDIDATES))) {
            "YOLO26n Hybrid detection output must be [1,14,21504], got ${output.shape.contentToString()}"
        }
        require(output.values.size == DETECTION_ATTRIBUTES * DETECTION_CANDIDATES) {
            "YOLO26n Hybrid detection tensor value count does not match [1,14,21504]"
        }
    }

    /** Restore W8A8 normalized xyxy planes to the model-pixel decoder contract. */
    fun restoreNormalizedDetectionCoordinates(values: FloatArray) {
        require(values.size == DETECTION_ATTRIBUTES * DETECTION_CANDIDATES) {
            "YOLO26n Hybrid detection buffer does not match [1,14,21504]"
        }
        for (channel in 0 until 4) {
            val offset = channel * DETECTION_CANDIDATES
            for (candidate in 0 until DETECTION_CANDIDATES) {
                val value = values[offset + candidate]
                if (value.isFinite()) values[offset + candidate] = value * INPUT_SIZE
            }
        }
    }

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

    /** Four quarter-box points in the stride-8 P3 grid, point-major. */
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
