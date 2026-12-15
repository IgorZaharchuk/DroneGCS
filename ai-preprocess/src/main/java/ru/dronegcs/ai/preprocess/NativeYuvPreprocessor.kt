package ru.dronegcs.ai.preprocess

import java.nio.ByteBuffer

/** Native fused three-plane YUV_420_888 -> RGB CHW + letterbox implementation. */
object NativeYuvPreprocessor {
    val available: Boolean = try {
        System.loadLibrary("dronegcs_yuv_preprocess")
        true
    } catch (_: UnsatisfiedLinkError) {
        false
    } catch (_: SecurityException) {
        false
    }

    external fun process(
        yBuffer: ByteBuffer, yPosition: Int, yLimit: Int, yRowStride: Int, yPixelStride: Int,
        uBuffer: ByteBuffer, uPosition: Int, uLimit: Int, uRowStride: Int, uPixelStride: Int,
        vBuffer: ByteBuffer, vPosition: Int, vLimit: Int, vRowStride: Int, vPixelStride: Int,
        width: Int, height: Int, format: Int, rotationDegrees: Int,
        output: FloatArray, targetWidth: Int, targetHeight: Int, padValue: Float,
        useNeon: Boolean,
    ): Boolean

    external fun processNv21(
        input: ByteArray, inputOffset: Int, inputLimit: Int, rowStride: Int,
        width: Int, height: Int, rotationDegrees: Int,
        output: FloatArray, targetWidth: Int, targetHeight: Int, padValue: Float,
        useNeon: Boolean,
    ): Boolean

    external fun neonAvailable(): Boolean
}
