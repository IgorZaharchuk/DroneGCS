package ru.dronegcs.ai.preprocess

import android.view.Surface
import java.nio.ByteBuffer

/**
 * Vulkan compute preprocessing for CameraX/MediaCodec YUV_420_888 and packed UVC YUYV.
 * Input upload, dispatch, synchronization and CHW tensor readback are included
 * in each call. Native buffers, descriptor sets and pipeline are persistent.
 */
object VulkanYuvPreprocessor {
    fun deviceInfo(): String = if (NativeYuvPreprocessor.available) nativeInfo() else "Native preprocessing library unavailable"
    /** Must be called by Test Lab before the first Vulkan runtime/Surface is created. */
    fun requestSynchronizationValidation(): String = if (NativeYuvPreprocessor.available) nativeRequestSynchronizationValidation() else "UNAVAILABLE | Native preprocessing library unavailable"

    fun validationReport(): String = if (NativeYuvPreprocessor.available) nativeValidationReport() else "UNAVAILABLE | Native preprocessing library unavailable"

    /**
     * Attach the current Android Surface to the production Vulkan device.
     * This creates/refreshes its swapchain; presentYuv420Frame/presentYuyvFrame submit source video.
     */
    fun attachPresentationSurface(surface: Surface, width: Int, height: Int): String =
        if (NativeYuvPreprocessor.available) {
            nativeAttachPresentationSurface(surface, width, height)
        } else {
            "UNAVAILABLE | Native Vulkan runtime unavailable"
        }

    fun detachPresentationSurface() {
        if (NativeYuvPreprocessor.available) nativeDetachPresentationSurface()
    }

    /**
     * Uploads YUV_420_888 planes into the bounded native storage buffer and draws
     * the frame through the production Vulkan swapchain. Plane positions/limits
     * are explicit because JNI direct-buffer addresses point at buffer base.
     */
    fun presentYuv420Frame(
        yBuffer: ByteBuffer, yPosition: Int, yLimit: Int, yRowStride: Int, yPixelStride: Int,
        uBuffer: ByteBuffer, uPosition: Int, uLimit: Int, uRowStride: Int, uPixelStride: Int,
        vBuffer: ByteBuffer, vPosition: Int, vLimit: Int, vRowStride: Int, vPixelStride: Int,
        width: Int, height: Int, rotationDegrees: Int = 0, colorStandard: Int = 0, fullRange: Boolean = false,
    ): String = if (NativeYuvPreprocessor.available &&
        yBuffer.isDirect && uBuffer.isDirect && vBuffer.isDirect) {
        nativePresentYuv420Frame(
            yBuffer,yPosition,yLimit,yRowStride,yPixelStride,
            uBuffer,uPosition,uLimit,uRowStride,uPixelStride,
            vBuffer,vPosition,vLimit,vRowStride,vPixelStride,
            width,height,rotationDegrees,colorStandard,if (fullRange) 1 else 0,
        )
    } else "UNAVAILABLE | Vulkan runtime or direct YUV420 buffers unavailable"

    /** Uploads packed Y0-U-Y1-V bytes and draws the frame through the same Vulkan path. */
    fun presentYuyvFrame(
        input: ByteBuffer, position: Int, limit: Int, rowStride: Int,
        width: Int, height: Int, rotationDegrees: Int = 0, colorStandard: Int = 0, fullRange: Boolean = false,
    ): String = if (NativeYuvPreprocessor.available && input.isDirect) {
        nativePresentYuyvFrame(
            input,position,limit,rowStride,width,height,rotationDegrees,colorStandard,if (fullRange) 1 else 0,
        )
    } else "UNAVAILABLE | Vulkan runtime or direct YUYV buffer unavailable"

    private external fun nativePresentYuv420Frame(
        yBuffer: ByteBuffer, yPosition: Int, yLimit: Int, yRowStride: Int, yPixelStride: Int,
        uBuffer: ByteBuffer, uPosition: Int, uLimit: Int, uRowStride: Int, uPixelStride: Int,
        vBuffer: ByteBuffer, vPosition: Int, vLimit: Int, vRowStride: Int, vPixelStride: Int,
        width: Int, height: Int, rotationDegrees: Int, colorStandard: Int, fullRange: Int,
    ): String

    private external fun nativePresentYuyvFrame(
        input: ByteBuffer, position: Int, limit: Int, rowStride: Int,
        width: Int, height: Int, rotationDegrees: Int, colorStandard: Int, fullRange: Int,
    ): String

    /** Exercises the production acquire -> clear-render -> submit -> present path. */
    fun presentClearFrame(): String =
        if (NativeYuvPreprocessor.available) nativePresentClearFrame()
        else "UNAVAILABLE | Native Vulkan runtime unavailable"

    private external fun nativeAttachPresentationSurface(surface: Surface, width: Int, height: Int): String
    private external fun nativeDetachPresentationSurface()
    private external fun nativePresentClearFrame(): String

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

    fun resetGmcHistory() { if (NativeYuvPreprocessor.available) nativeResetGmcHistory() }

    private external fun nativeResetGmcHistory()

    fun gmcStatus(): String = if (NativeYuvPreprocessor.available) nativeGmcStatus() else "UNAVAILABLE | Native preprocessing library unavailable"

    private external fun nativeGmcStatus(): String

    /** Last completed GMC dispatch: GPU timestamp intervals, not CPU wall-clock estimates. */
    fun gmcTimingInfo(): String = if (NativeYuvPreprocessor.available) nativeGmcTimingInfo() else "gpuTimestamp=unavailable"

    private external fun nativeGmcTimingInfo(): String

    /** GMC selector: 0 = reference bitonic; 1 = fused 256-lane workgroup bitonic. */
    fun setGmcSortMode(mode: Int): Boolean = mode in 0..1 && NativeYuvPreprocessor.available && nativeSetGmcSortMode(mode)

    private external fun nativeSetGmcSortMode(mode: Int): Boolean

    /** GMC LK reduction: 0 = shared-tree; 1 = Vulkan subgroup arithmetic. */
    fun setGmcLkMode(mode: Int): Boolean = mode in 0..1 && NativeYuvPreprocessor.available && nativeSetGmcLkMode(mode)

    private external fun nativeSetGmcLkMode(mode: Int): Boolean

    /** GMC tile cache: 1 = full refresh; 2 = same-origin reuse; 3 = reuse plus incremental one-pixel shift. */
    fun setGmcLkTileMode(mode: Int): Boolean =
        mode in 1..3 && NativeYuvPreprocessor.available && nativeSetGmcLkTileMode(mode)

    private external fun nativeSetGmcLkTileMode(mode: Int): Boolean

    /** Select the shared-tree LK workgroup variant. */
    fun setGmcLkWorkgroupSize(size: Int): Boolean =
        size in setOf(32, 64, 128) && NativeYuvPreprocessor.available && nativeSetGmcLkWorkgroupSize(size)

    private external fun nativeSetGmcLkWorkgroupSize(size: Int): Boolean

    /** Enable aligned uvec4 reads while loading the shared LK tile. */
    fun setGmcLkVectorizedLoads(enabled: Boolean): Boolean =
        NativeYuvPreprocessor.available && nativeSetGmcLkVectorizedLoads(enabled)

    private external fun nativeSetGmcLkVectorizedLoads(enabled: Boolean): Boolean

    /** Enable convergence-based LK early exit. */
    fun setGmcLkEarlyExit(enabled: Boolean): Boolean =
        NativeYuvPreprocessor.available && nativeSetGmcLkEarlyExit(enabled)

    private external fun nativeSetGmcLkEarlyExit(enabled: Boolean): Boolean

    /**
     * GPU-only corner top-400 and pyramidal LK. CPU receives only the final
     * compact flow records required by Rust similarity RANSAC.
     * Returns valid flow count, or -1 on failure.
     */
    fun processGmcFrameDirect(
        luma: ByteBuffer, offset: Int, limit: Int, rowStride: Int,
        width: Int, height: Int, flowOutput: FloatArray,
    ): Int = if (NativeYuvPreprocessor.available && luma.isDirect && flowOutput.size >= 2000) {
        nativeProcessGmcFrameDirect(luma, offset, limit, rowStride, width, height, flowOutput)
    } else -1

    /** Packed YUYV GMC path; samples the luma byte at a two-byte pixel stride on GPU. */
    fun processGmcFrameYuyvDirect(
        input: ByteBuffer, offset: Int, limit: Int, rowStride: Int,
        width: Int, height: Int, flowOutput: FloatArray,
    ): Int = if (NativeYuvPreprocessor.available && input.isDirect && flowOutput.size >= 2000) {
        nativeProcessGmcFrameYuyvDirect(input, offset, limit, rowStride, width, height, flowOutput)
    } else -1

    private external fun nativeProcessGmcFrameDirect(
        input: ByteBuffer, offset: Int, limit: Int, rowStride: Int,
        width: Int, height: Int, flowOutput: FloatArray,
    ): Int

    private external fun nativeProcessGmcFrameYuyvDirect(
        input: ByteBuffer, offset: Int, limit: Int, rowStride: Int,
        width: Int, height: Int, flowOutput: FloatArray,
    ): Int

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


    fun ahwbInputQualificationInfo(
        modelPath: String,
        nativeLibraryDir: String,
        inputSize: Int = 960,
    ): String = if (NativeYuvPreprocessor.available) {
        nativeAhwbInputQualificationInfo(modelPath, nativeLibraryDir, inputSize)
    } else {
        "UNSUPPORTED | Native preprocessing library unavailable"
    }

    private external fun nativeAhwbInputQualificationInfo(
        modelPath: String,
        nativeLibraryDir: String,
        inputSize: Int,
    ): String

    /**
     * Initializes and retains one Qualcomm HTP model plus input/output TensorBuffers.
     * Must be called off the UI thread before reduced-copy frame processing.
     */
    fun initializeReducedCopyHtpSession(
        modelPath: String,
        nativeLibraryDir: String,
        inputSize: Int = 960,
        vtcmSizeMb: Int = 0,
    ): String {
        require(vtcmSizeMb == -1 || vtcmSizeMb == 0 || vtcmSizeMb == 8) { "Supported VTCM profiles are MAX, default or 8 MiB" }
        return if (NativeYuvPreprocessor.available) {
            nativeInitReducedCopyHtpSession(modelPath, nativeLibraryDir, inputSize, vtcmSizeMb)
        } else {
            "UNSUPPORTED | Native preprocessing library unavailable"
        }
    }

    /**
     * Initializes a persistent NPU-only HTP session with an explicitly allocated FastRPC input.
     * Unlike the production-compatible initializer, this path never accepts DMA-BUF as a fallback.
     */
    fun initializeFastRpcReducedCopyHtpSession(
        modelPath: String,
        nativeLibraryDir: String,
        inputSize: Int = 960,
        vtcmSizeMb: Int = -1,
    ): String {
        require(vtcmSizeMb == -1 || vtcmSizeMb == 0 || vtcmSizeMb == 8) {
            "Supported VTCM profiles are MAX, default or 8 MiB"
        }
        return if (NativeYuvPreprocessor.available) {
            nativeInitFastRpcReducedCopyHtpSession(modelPath, nativeLibraryDir, inputSize, vtcmSizeMb)
        } else {
            "UNSUPPORTED | Native preprocessing library unavailable"
        }
    }

    /**
     * Initializes a strict FastRPC HTP session for a research model with detection and P3 outputs.
     * This is isolated from the production one-output detector session.
     */
    fun initializeFastRpcReducedCopyHtpSessionWithP3(
        modelPath: String,
        nativeLibraryDir: String,
        inputSize: Int = 960,
        vtcmSizeMb: Int = -1,
    ): String {
        require(vtcmSizeMb == -1 || vtcmSizeMb == 0 || vtcmSizeMb == 8) {
            "Supported VTCM profiles are MAX, default or 8 MiB"
        }
        return if (NativeYuvPreprocessor.available) {
            nativeInitFastRpcReducedCopyHtpSessionWithP3(modelPath, nativeLibraryDir, inputSize, vtcmSizeMb)
        } else {
            "UNSUPPORTED | Native preprocessing library unavailable"
        }
    }

    /**
     * Samples four P3 feature-map points per detection from the most recent HTP inference.
     * Coordinates are in the inputSize/8 stride-8 grid (128x128 for VisDrone 1024); output is [detection, point, channel].
     */
    fun sampleP3Features(points: FloatArray, features: FloatArray): String =
        nativeSampleP3Features(points, features)

    /** Packed UVC YUYV -> Vulkan CHW FP32 -> one FastRPC HTP input copy. */
    fun runReducedCopyYuyvHtp(
        input: ByteBuffer, inputOffset: Int, inputLimit: Int, rowStride: Int,
        width: Int, height: Int, rotationDegrees: Int, outputSize: Int, output: FloatArray,
        padValue: Float = 114f / 255f,
    ): String = if (input.isDirect) {
        nativeRunReducedCopyYuyvHtp(
            input,inputOffset,inputLimit,rowStride,width,height,rotationDegrees,outputSize,padValue,output,
        )
    } else "FAIL | YUYV input must be a direct ByteBuffer"

    /** Three CameraX YUV420 planes -> Vulkan CHW FP32 -> one FastRPC HTP input copy. Plane positions may be advanced to a source crop origin. */
    fun runReducedCopyYuv420Htp(
        yBuffer: ByteBuffer, yPosition: Int, yLimit: Int, yRowStride: Int, yPixelStride: Int,
        uBuffer: ByteBuffer, uPosition: Int, uLimit: Int, uRowStride: Int, uPixelStride: Int,
        vBuffer: ByteBuffer, vPosition: Int, vLimit: Int, vRowStride: Int, vPixelStride: Int,
        width: Int, height: Int, rotationDegrees: Int, outputSize: Int, output: FloatArray,
        padValue: Float = 114f / 255f,
    ): String = if (yBuffer.isDirect && uBuffer.isDirect && vBuffer.isDirect) {
        nativeRunReducedCopyYuv420Htp(
            yBuffer,yPosition,yLimit,yRowStride,yPixelStride,
            uBuffer,uPosition,uLimit,uRowStride,uPixelStride,
            vBuffer,vPosition,vLimit,vRowStride,vPixelStride,
            width,height,rotationDegrees,outputSize,padValue,output,
        )
    } else "FAIL | YUV420 planes must be direct ByteBuffers"

    private external fun nativeInitReducedCopyHtpSession(
        modelPath: String, nativeLibraryDir: String, inputSize: Int, vtcmSizeMb: Int,
    ): String

    private external fun nativeInitFastRpcReducedCopyHtpSession(
        modelPath: String, nativeLibraryDir: String, inputSize: Int, vtcmSizeMb: Int,
    ): String

    private external fun nativeInitFastRpcReducedCopyHtpSessionWithP3(
        modelPath: String, nativeLibraryDir: String, inputSize: Int, vtcmSizeMb: Int,
    ): String

    /** Prepares one frame into a bounded Vulkan slot; null means both slots are currently owned. */
    fun prepareReducedCopyYuyvHtp(
        input: ByteBuffer, inputOffset: Int, inputLimit: Int, rowStride: Int,
        width: Int, height: Int, rotationDegrees: Int, inputSize: Int,
        timestampNs: Long, sequenceNumber: Long, padValue: Float = 114f / 255f,
    ): Long? {
        require(input.isDirect) { "YUYV input must be a direct ByteBuffer" }
        val status = nativePrepareReducedCopyYuyvHtp(input,inputOffset,inputLimit,rowStride,width,height,
            rotationDegrees,inputSize,padValue,timestampNs,sequenceNumber)
        return parsePreparedSlotStatus(status)
    }

    fun prepareReducedCopyYuv420Htp(
        yBuffer: ByteBuffer, yPosition: Int, yLimit: Int, yRowStride: Int, yPixelStride: Int,
        uBuffer: ByteBuffer, uPosition: Int, uLimit: Int, uRowStride: Int, uPixelStride: Int,
        vBuffer: ByteBuffer, vPosition: Int, vLimit: Int, vRowStride: Int, vPixelStride: Int,
        width: Int, height: Int, rotationDegrees: Int, inputSize: Int,
        timestampNs: Long, sequenceNumber: Long, padValue: Float = 114f / 255f,
    ): Long? {
        require(yBuffer.isDirect && uBuffer.isDirect && vBuffer.isDirect) { "YUV420 planes must be direct ByteBuffers" }
        val status = nativePrepareReducedCopyYuv420Htp(
            yBuffer,yPosition,yLimit,yRowStride,yPixelStride,
            uBuffer,uPosition,uLimit,uRowStride,uPixelStride,
            vBuffer,vPosition,vLimit,vRowStride,vPixelStride,
            width,height,rotationDegrees,inputSize,padValue,timestampNs,sequenceNumber,
        )
        return parsePreparedSlotStatus(status)
    }

    private fun parsePreparedSlotStatus(status: String): Long? = when {
        status.startsWith("NO_SLOT | ") -> null
        status.startsWith("READY | token=") -> status.substringAfter("READY | token=").toLong()
        else -> error(status)
    }

    /** Consumes a READY slot, copies its tensor once to FastRPC, frees the slot, then runs HTP. */
    fun runPreparedReducedCopyHtp(token: Long, timestampNs: Long, sequenceNumber: Long, output: FloatArray): String =
        nativeRunPreparedReducedCopyHtp(token,timestampNs,sequenceNumber,output)

    fun releasePreparedPreprocessSlot(token: Long): Boolean =
        NativeYuvPreprocessor.available && nativeReleasePreparedPreprocessSlot(token)
    private external fun nativePrepareReducedCopyYuyvHtp(
        input: ByteBuffer, inputOffset: Int, inputLimit: Int, rowStride: Int,
        width: Int, height: Int, rotationDegrees: Int, inputSize: Int, padValue: Float,
        timestampNs: Long, sequenceNumber: Long,
    ): String

    private external fun nativePrepareReducedCopyYuv420Htp(
        yBuffer: ByteBuffer, yPosition: Int, yLimit: Int, yRowStride: Int, yPixelStride: Int,
        uBuffer: ByteBuffer, uPosition: Int, uLimit: Int, uRowStride: Int, uPixelStride: Int,
        vBuffer: ByteBuffer, vPosition: Int, vLimit: Int, vRowStride: Int, vPixelStride: Int,
        width: Int, height: Int, rotationDegrees: Int, inputSize: Int, padValue: Float,
        timestampNs: Long, sequenceNumber: Long,
    ): String

    private external fun nativeRunPreparedReducedCopyHtp(
        token: Long, timestampNs: Long, sequenceNumber: Long, output: FloatArray,
    ): String

    private external fun nativeReleasePreparedPreprocessSlot(token: Long): Boolean
    private external fun nativeSampleP3Features(
        points: FloatArray, features: FloatArray,
    ): String

    private external fun nativeRunReducedCopyYuyvHtp(
        input: ByteBuffer, inputOffset: Int, inputLimit: Int, rowStride: Int,
        width: Int, height: Int, rotationDegrees: Int, inputSize: Int,
        padValue: Float, output: FloatArray,
    ): String

    private external fun nativeRunReducedCopyYuv420Htp(
        yBuffer: ByteBuffer, yPosition: Int, yLimit: Int, yRowStride: Int, yPixelStride: Int,
        uBuffer: ByteBuffer, uPosition: Int, uLimit: Int, uRowStride: Int, uPixelStride: Int,
        vBuffer: ByteBuffer, vPosition: Int, vLimit: Int, vRowStride: Int, vPixelStride: Int,
        width: Int, height: Int, rotationDegrees: Int, inputSize: Int,
        padValue: Float, output: FloatArray,
    ): String

    private external fun nativeRequestSynchronizationValidation(): String
    private external fun nativeValidationReport(): String
    private external fun nativeInfo(): String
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
    private external fun nativeShutdown()
}
