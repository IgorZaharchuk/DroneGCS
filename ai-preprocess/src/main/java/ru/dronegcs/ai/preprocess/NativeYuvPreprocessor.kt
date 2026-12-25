package ru.dronegcs.ai.preprocess

/**
 * Loads the shared native Vulkan/HTP runtime.
 *
 * YUV conversion and model preprocessing are implemented only by Vulkan.
 * This object intentionally exposes no scalar CPU or NEON preprocessing API.
 */
object NativeYuvPreprocessor {
    val available: Boolean = try {
        System.loadLibrary("dronegcs_yuv_preprocess")
        true
    } catch (error: UnsatisfiedLinkError) {
        false
    } catch (error: SecurityException) {
        false
    }
}
