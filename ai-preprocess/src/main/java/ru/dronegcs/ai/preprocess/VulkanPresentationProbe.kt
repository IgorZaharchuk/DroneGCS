package ru.dronegcs.ai.preprocess

import android.view.Surface

/**
 * Qualification-only entry point for the Android Vulkan presentation path.
 *
 * This verifies Android surface creation, a graphics+present queue, surface
 * capabilities and swapchain creation. It does not submit draw commands or
 * replace the current video renderer.
 */
object VulkanPresentationProbe {
    val available: Boolean = try {
        System.loadLibrary("dronegcs_yuv_preprocess")
        true
    } catch (_: UnsatisfiedLinkError) {
        false
    } catch (_: SecurityException) {
        false
    }

    fun qualifySurface(surface: Surface): String {
        if (!available) return "UNSUPPORTED | Native Vulkan library unavailable"
        if (!surface.isValid) return "INVALID | Surface is not valid"
        return nativeQualifySurface(surface)
    }

    private external fun nativeQualifySurface(surface: Surface): String
}
