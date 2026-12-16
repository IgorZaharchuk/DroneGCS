package ru.dronegcs.ai.preprocess

import java.nio.ByteBuffer

/**
 * Vulkan compute preprocessing for Camera2 YUV_420_888 and UVC NV21.
 * Input upload, dispatch, synchronization and CHW tensor readback are included
 * in each call. Native buffers, descriptor sets and pipeline are persistent.
 */
object VulkanYuvPreprocessor {
    fun deviceInfo(): String = if (NativeYuvPreprocessor.available) nativeInfo() else "Native preprocessing library unavailable"

    fun ahwbLiteRtInputInfo(modelPath: String, nativeLibraryDir: String): String =
        if (NativeYuvPreprocessor.available) nativeAhwbLiteRtInputInfo(modelPath, nativeLibraryDir)
        else "Native preprocessing library unavailable"

    fun dmaBufHeapVulkanInfo(): String =
        if (NativeYuvPreprocessor.available) nativeDmaBufHeapVulkanInfo()
        else "Native preprocessing library unavailable"

    fun fastRpcLiteRtInferenceInfo(modelPath: String, nativeLibraryDir: String): String =
        if (NativeYuvPreprocessor.available) nativeFastRpcLiteRtInferenceInfo(modelPath, nativeLibraryDir)
        else "Native preprocessing library unavailable"

    fun managedTensorBufferQualificationInfo(modelPath: String, nativeLibraryDir: String, inputSize: Int): String =
        if (NativeYuvPreprocessor.available) nativeManagedTensorBufferQualificationInfo(modelPath, nativeLibraryDir, inputSize)
        else "Native preprocessing library unavailable"

    val available: Boolean
        get() = deviceInfo().startsWith("READY | ")

    fun processYuv420(
        yBuffer: ByteBuffer, yPosition: Int, yLimit: Int, yRowStride: Int, yPixelStride: Int,
        uBuffer: ByteBuffer, uPosition: Int, uLimit: Int, uRowStride: Int, uPixelStride: Int,
        vBuffer: ByteBuffer, vPosition: Int, vLimit: Int, vRowStride: Int, vPixelStride: Int,
        width: Int, height: Int, rotationDegrees: Int,
        output: FloatArray, targetWidth: Int, targetHeight: Int, padValue: Float,
    ): Boolean = nativeProcessYuv420(
        yBuffer,yPosition,yLimit,yRowStride,yPixelStride,
        uBuffer,uPosition,uLimit,uRowStride,uPixelStride,
        vBuffer,vPosition,vLimit,vRowStride,vPixelStride,
        width,height,rotationDegrees,output,targetWidth,targetHeight,padValue,
    )

    fun processNv21(
        input: ByteArray, inputOffset: Int, inputLimit: Int, rowStride: Int,
        width: Int, height: Int, rotationDegrees: Int,
        output: FloatArray, targetWidth: Int, targetHeight: Int, padValue: Float,
    ): Boolean = nativeProcessNv21(
        input,inputOffset,inputLimit,rowStride,width,height,rotationDegrees,
        output,targetWidth,targetHeight,padValue,
    )

    @Synchronized
    fun shutdown() = nativeShutdown()

    private external fun nativeInfo(): String
    private external fun nativeAhwbLiteRtInputInfo(modelPath: String, nativeLibraryDir: String): String
    private external fun nativeDmaBufHeapVulkanInfo(): String
    private external fun nativeFastRpcLiteRtInferenceInfo(modelPath: String, nativeLibraryDir: String): String
    private external fun nativeManagedTensorBufferQualificationInfo(modelPath: String, nativeLibraryDir: String, inputSize: Int): String
    private external fun nativeProcessYuv420(
        yBuffer: ByteBuffer, yPosition: Int, yLimit: Int, yRowStride: Int, yPixelStride: Int,
        uBuffer: ByteBuffer, uPosition: Int, uLimit: Int, uRowStride: Int, uPixelStride: Int,
        vBuffer: ByteBuffer, vPosition: Int, vLimit: Int, vRowStride: Int, vPixelStride: Int,
        width: Int, height: Int, rotationDegrees: Int,
        output: FloatArray, targetWidth: Int, targetHeight: Int, padValue: Float,
    ): Boolean
    private external fun nativeProcessNv21(
        input: ByteArray, inputOffset: Int, inputLimit: Int, rowStride: Int,
        width: Int, height: Int, rotationDegrees: Int,
        output: FloatArray, targetWidth: Int, targetHeight: Int, padValue: Float,
    ): Boolean
    private external fun nativeShutdown()
}
