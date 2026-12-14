package ru.dronegcs.ai.preprocess

import java.nio.ByteBuffer

/** Native fused YUV420/NV21 -> RGB CHW + letterbox implementation. */
internal object NativeYuvPreprocessor {
    val available: Boolean = try {
        System.loadLibrary("dronegcs_yuv_preprocess")
        true
    } catch (_: UnsatisfiedLinkError) {
        false
    } catch (_: SecurityException) {
        false
    }

    external fun process(
        yBuffer: ByteBuffer, yPosition: Int, yRowStride: Int, yPixelStride: Int,
        uBuffer: ByteBuffer?, uPosition: Int, uRowStride: Int, uPixelStride: Int,
        vBuffer: ByteBuffer?, vPosition: Int, vRowStride: Int, vPixelStride: Int,
        width: Int, height: Int, format: Int,
        output: FloatArray, targetWidth: Int, targetHeight: Int, padValue: Float,
    ): Boolean
}
