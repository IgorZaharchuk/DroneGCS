package ru.dronegcs.ai.preprocess

/**
 * Vulkan capability discovery for the native compute backend.
 *
 * This probe only verifies that Android exposes a physical Vulkan device
 * with a compute queue. It does not claim that a preprocessing shader has
 * been dispatched; the production Vulkan path remains opt-in until its
 * compute implementation passes parity and full-cost Lab benchmarks.
 */
object VulkanComputeBackend {
    val available: Boolean
        get() = NativeYuvPreprocessor.available && nativeSupportsCompute()

    fun deviceInfo(): String =
        if (NativeYuvPreprocessor.available) nativeDeviceInfo()
        else "Native preprocessing library unavailable"

    external fun nativeSupportsCompute(): Boolean
    external fun nativeDeviceInfo(): String
}
