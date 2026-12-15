package ru.dronegcs.ai.preprocess

import java.nio.ByteBuffer

/**
 * OpenGL ES 3.1 compute preprocessing. Input upload, shader execution and
 * tensor readback are all included in process*() wall time.
 *
 * The backend is deliberately opt-in until Test Lab proves a benefit on the
 * target device; a supported GLES context alone does not imply it is faster.
 */
object GpuYuvPreprocessor {
    val available: Boolean
        get() = NativeYuvPreprocessor.available && nativeSupportsCompute()

    fun rendererInfo(): String =
        if (NativeYuvPreprocessor.available) nativeRendererInfo() else "Native preprocessing library unavailable"

    external fun nativeSupportsCompute(): Boolean
    external fun nativeRendererInfo(): String

    external fun processYuv420(
        yBuffer: ByteBuffer, yPosition: Int, yLimit: Int, yRowStride: Int, yPixelStride: Int,
        uBuffer: ByteBuffer, uPosition: Int, uLimit: Int, uRowStride: Int, uPixelStride: Int,
        vBuffer: ByteBuffer, vPosition: Int, vLimit: Int, vRowStride: Int, vPixelStride: Int,
        width: Int, height: Int, rotationDegrees: Int,
        output: FloatArray, targetWidth: Int, targetHeight: Int, padValue: Float,
    ): Boolean

    external fun processNv21(
        input: ByteArray, inputOffset: Int, inputLimit: Int, rowStride: Int,
        width: Int, height: Int, rotationDegrees: Int,
        output: FloatArray, targetWidth: Int, targetHeight: Int, padValue: Float,
    ): Boolean
}
