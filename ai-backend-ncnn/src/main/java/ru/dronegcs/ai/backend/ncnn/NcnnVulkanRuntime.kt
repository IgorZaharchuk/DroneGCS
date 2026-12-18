package ru.dronegcs.ai.backend.ncnn

import android.content.res.AssetManager

/**
 * Strict NCNN Vulkan runtime. Model execution is rejected if any graph layer
 * lacks a Vulkan implementation; no CPU fallback is accepted for qualification.
 */
class NcnnVulkanRuntime {
    @Volatile private var initialized = false

    fun initialize(
        assets: AssetManager,
        paramAsset: String = "yolo11n-960.ncnn.param",
        modelAsset: String = "yolo11n-960.ncnn.bin",
        inputSize: Int = 960,
    ): String {
        check(!initialized) { "NCNN Vulkan runtime is already initialized" }
        val result = nativeInitialize(assets, paramAsset, modelAsset, inputSize)
        check(result.startsWith("READY | backend=NCNN-Vulkan") &&
            result.contains("vulkanCompute=enabled") &&
            result.contains("nonVulkanLayers=0")
        ) { result }
        initialized = true
        return result
    }

    fun run(chwRgbFp32: FloatArray): FloatArray {
        check(initialized) { "NCNN Vulkan runtime is not initialized" }
        require(chwRgbFp32.size == 3 * INPUT_SIZE * INPUT_SIZE) { "Expected 960x960 CHW FP32 input" }
        return checkNotNull(nativeRun(chwRgbFp32)) { nativeStatus() }
    }

    fun status(): String = nativeStatus()

    fun close() {
        if (initialized) nativeClose()
        initialized = false
    }

    private external fun nativeInitialize(
        assets: AssetManager, paramAsset: String, modelAsset: String, inputSize: Int,
    ): String
    private external fun nativeRun(input: FloatArray): FloatArray?
    private external fun nativeStatus(): String
    private external fun nativeClose()

    companion object {
        const val INPUT_SIZE = 960
        init { System.loadLibrary("dronegcs_ncnn_vulkan") }
    }
}
