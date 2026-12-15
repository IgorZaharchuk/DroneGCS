package ru.dronegcs.ai.preprocess

/**
 * Vulkan runtime bootstrap for the native compute backend.
 *
 * Initialization creates a VkInstance/VkDevice, selects a compute queue,
 * prepares a three-slot command-buffer/fence ring and executes a small SPIR-V
 * dispatch/readback smoke test. This validates compute execution and mapped
 * storage-buffer visibility, not YUV preprocessing or production readiness.
 */
object VulkanComputeBackend {
    @Volatile
    private var cachedDiagnostic: String? = null

    @Synchronized
    fun initialize(): String {
        if (!NativeYuvPreprocessor.available) {
            return "Native preprocessing library unavailable"
        }
        cachedDiagnostic?.let { return it }
        return nativeInitialize().also { cachedDiagnostic = it }
    }

    val available: Boolean
        get() = initialize().startsWith("READY | ")

    fun deviceInfo(): String = initialize()

    @Synchronized
    fun shutdown() {
        if (cachedDiagnostic?.startsWith("READY | ") == true) {
            nativeShutdown()
        }
        cachedDiagnostic = null
    }

    external fun nativeSupportsCompute(): Boolean
    external fun nativeInitialize(): String
    external fun nativeDeviceInfo(): String
    external fun nativeShutdown()
}
