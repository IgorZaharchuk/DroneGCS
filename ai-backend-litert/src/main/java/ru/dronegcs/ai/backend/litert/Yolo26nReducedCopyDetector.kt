package ru.dronegcs.ai.backend.litert

import android.content.Context
import ru.dronegcs.ai.core.Detector

/**
 * Production-compatible YOLO26n FP32 profile.
 *
 * YOLO26n is exported with end2end=false and has the same verified
 * [1,84,18900] FP32 output contract as the YOLO11n 960 profile.
 */
class Yolo26nReducedCopyDetector(
    context: Context,
    inputSize: Int = 960,
    htpVtcmSizeMb: Int = -1,
) : Detector by Yolo11nReducedCopyDetector(
    context = context,
    inputSize = inputSize,
    htpVtcmSizeMb = htpVtcmSizeMb,
    modelAsset = "yolo26n-960.tflite",
)
