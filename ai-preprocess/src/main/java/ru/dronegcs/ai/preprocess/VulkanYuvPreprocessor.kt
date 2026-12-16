package ru.dronegcs.ai.preprocess

import java.nio.ByteBuffer

/**
 * Vulkan compute preprocessing for Camera2 YUV_420_888 and UVC NV21.
 * Input upload, dispatch, synchronization and CHW tensor readback are included
 * in each call. Native buffers, descriptor sets and pipeline are persistent.
 */
object VulkanYuvPreprocessor {
    fun deviceInfo(): String = if (NativeYuvPreprocessor.available) nativeInfo() else "Native preprocessing library unavailable"

    fun managedTensorBufferInferenceInfo(
        modelPath: String,
        nativeLibraryDir: String,
        inputSize: Int,
        inputTensor: FloatArray,
    ): String = if (NativeYuvPreprocessor.available) {
        nativeManagedTensorBufferInferenceInfo(modelPath, nativeLibraryDir, inputSize, inputTensor)
    } else {
        "Native preprocessing library unavailable"
    }


    fun externalDmaBufTensorBufferInferenceInfo(
        modelPath: String, nativeLibraryDir: String, inputSize: Int,
        yBuffer: ByteBuffer, yPosition: Int, yLimit: Int, yRowStride: Int, yPixelStride: Int,
        uBuffer: ByteBuffer, uPosition: Int, uLimit: Int, uRowStride: Int, uPixelStride: Int,
        vBuffer: ByteBuffer, vPosition: Int, vLimit: Int, vRowStride: Int, vPixelStride: Int,
        width: Int, height: Int, rotationDegrees: Int, padValue: Float,
    ): String = if (NativeYuvPreprocessor.available) nativeExternalDmaBufTensorBufferInferenceInfo(
        modelPath, nativeLibraryDir, inputSize,
        yBuffer, yPosition, yLimit, yRowStride, yPixelStride,
        uBuffer, uPosition, uLimit, uRowStride, uPixelStride,
        vBuffer, vPosition, vLimit, vRowStride, vPixelStride,
        width, height, rotationDegrees, padValue,
    ) else "Native preprocessing library unavailable"

    fun managedYuv420BufferInferenceInfo(
        modelPath:String,nativeLibraryDir:String,inputSize:Int,inputBufferType:String,
        yBuffer:ByteBuffer,yPosition:Int,yLimit:Int,yRowStride:Int,yPixelStride:Int,
        uBuffer:ByteBuffer,uPosition:Int,uLimit:Int,uRowStride:Int,uPixelStride:Int,
        vBuffer:ByteBuffer,vPosition:Int,vLimit:Int,vRowStride:Int,vPixelStride:Int,
        width:Int,height:Int,rotationDegrees:Int,padValue:Float,
    ):String=if(NativeYuvPreprocessor.available) nativeManagedYuv420BufferInferenceInfo(
        modelPath,nativeLibraryDir,inputSize,inputBufferType,yBuffer,yPosition,yLimit,yRowStride,yPixelStride,
        uBuffer,uPosition,uLimit,uRowStride,uPixelStride,vBuffer,vPosition,vLimit,vRowStride,vPixelStride,
        width,height,rotationDegrees,padValue) else "Native preprocessing library unavailable"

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


    fun vulkanDmaBufImportCapabilityInfo(
        modelPath: String,
        nativeLibraryDir: String,
        inputSize: Int = 960,
    ): String = if (NativeYuvPreprocessor.available) {
        nativeVulkanDmaBufImportCapabilityInfo(modelPath, nativeLibraryDir, inputSize)
    } else {
        "UNSUPPORTED | Native preprocessing library unavailable"
    }

    private external fun nativeVulkanDmaBufImportCapabilityInfo(
        modelPath: String,
        nativeLibraryDir: String,
        inputSize: Int,
    ): String

    private external fun nativeInfo(): String
    private external fun nativeExternalDmaBufTensorBufferInferenceInfo(
        modelPath: String, nativeLibraryDir: String, inputSize: Int,
        yBuffer: ByteBuffer, yPosition: Int, yLimit: Int, yRowStride: Int, yPixelStride: Int,
        uBuffer: ByteBuffer, uPosition: Int, uLimit: Int, uRowStride: Int, uPixelStride: Int,
        vBuffer: ByteBuffer, vPosition: Int, vLimit: Int, vRowStride: Int, vPixelStride: Int,
        width: Int, height: Int, rotationDegrees: Int, padValue: Float,
    ): String
    private external fun nativeManagedTensorBufferInferenceInfo(
        modelPath: String, nativeLibraryDir: String, inputSize: Int, inputTensor: FloatArray,
    ): String

    fun managedVulkanYuv420BufferInferenceInfo(
        modelPath:String,nativeLibraryDir:String,inputSize:Int,route:Int,inputBufferType:String,
        yBuffer:ByteBuffer,yPosition:Int,yLimit:Int,yRowStride:Int,yPixelStride:Int,
        uBuffer:ByteBuffer,uPosition:Int,uLimit:Int,uRowStride:Int,uPixelStride:Int,
        vBuffer:ByteBuffer,vPosition:Int,vLimit:Int,vRowStride:Int,vPixelStride:Int,
        width:Int,height:Int,rotationDegrees:Int,padValue:Float,
    ):String=if(NativeYuvPreprocessor.available) nativeManagedVulkanYuv420BufferInferenceInfo(
        modelPath,nativeLibraryDir,inputSize,route,inputBufferType,yBuffer,yPosition,yLimit,yRowStride,yPixelStride,
        uBuffer,uPosition,uLimit,uRowStride,uPixelStride,vBuffer,vPosition,vLimit,vRowStride,vPixelStride,
        width,height,rotationDegrees,padValue) else "Native preprocessing library unavailable"

    private external fun nativeManagedVulkanYuv420BufferInferenceInfo(
        modelPath:String,nativeLibraryDir:String,inputSize:Int,route:Int,inputBufferType:String,
        yBuffer:ByteBuffer,yPosition:Int,yLimit:Int,yRowStride:Int,yPixelStride:Int,
        uBuffer:ByteBuffer,uPosition:Int,uLimit:Int,uRowStride:Int,uPixelStride:Int,
        vBuffer:ByteBuffer,vPosition:Int,vLimit:Int,vRowStride:Int,vPixelStride:Int,
        width:Int,height:Int,rotationDegrees:Int,padValue:Float,
    ):String
    private external fun nativeManagedYuv420BufferInferenceInfo(
        modelPath:String,nativeLibraryDir:String,inputSize:Int,inputBufferType:String,
        yBuffer:ByteBuffer,yPosition:Int,yLimit:Int,yRowStride:Int,yPixelStride:Int,
        uBuffer:ByteBuffer,uPosition:Int,uLimit:Int,uRowStride:Int,uPixelStride:Int,
        vBuffer:ByteBuffer,vPosition:Int,vLimit:Int,vRowStride:Int,vPixelStride:Int,
        width:Int,height:Int,rotationDegrees:Int,padValue:Float,
    ):String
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
