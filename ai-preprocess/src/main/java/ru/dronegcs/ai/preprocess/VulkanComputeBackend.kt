package ru.dronegcs.ai.preprocess

/**
 * Vulkan runtime bootstrap for the native compute backend.
 *
 * Initialization creates a VkInstance/VkDevice, selects a compute queue and
 * prepares a three-slot command-buffer/fence ring. No preprocessing shader is
 * dispatched yet; production selection stays disabled until shader parity,
 * transfer cost and sustained full-pipeline benchmarks pass on target devices.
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
