package ru.dronegcs.ai.backend.litert

import ru.dronegcs.ai.core.Detector
import ru.dronegcs.ai.core.InferenceResult
import ru.dronegcs.ai.core.VideoFrame
import ru.dronegcs.ai.yolo.VisDroneLabels

/**
 * Explicit VisDrone runtime gate.
 *
 * The previous COCO detector/export path is intentionally removed. A VisDrone
 * checkpoint must first pass safe export, tensor-contract, preprocessing,
 * P3/descriptor and Qualcomm HTP validation before inference is enabled here.
 * This class prevents Test Lab from silently falling back to a COCO model.
 */
class VisDroneDetector(
    private val onInitializationStage: (String) -> Unit = {},
) : Detector {
    private var closed = false

    override val backendName: String =
        "VisDrone-DET / 10 source classes / validated LiteRT-HTP model pending"

    override fun initialize() {
        check(!closed) { "VisDrone detector is closed" }
        onInitializationStage("VisDrone: waiting for validated checkpoint and LiteRT/P3/HTP export")
        error(
            "VisDrone model is not staged yet. COCO fallback is disabled; " +
                "inference will be enabled only after the VisDrone export contract is validated. " +
                "Expected source classes: ${VisDroneLabels.names.joinToString()}"
        )
    }

    override fun detect(frame: VideoFrame): InferenceResult =
        error("VisDrone detector has no validated model loaded")

    override fun close() {
        closed = true
    }
}
