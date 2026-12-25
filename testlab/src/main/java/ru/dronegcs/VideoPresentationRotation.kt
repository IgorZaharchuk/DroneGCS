package ru.dronegcs

import android.util.Size

/**
 * Selects a landscape-only video target. When the physical display is portrait,
 * retain the last landscape direction (or default to landscape-left on startup).
 */
internal fun resolveLandscapeVideoTargetRotationDegrees(
    surfaceDisplayRotationDegrees: Int,
    previousLandscapeRotationDegrees: Int,
): Int {
    val surface = normalizeVideoRotationDegrees(surfaceDisplayRotationDegrees)
    if (surface == 90 || surface == 270) return surface
    val previous = normalizeVideoRotationDegrees(previousLandscapeRotationDegrees)
    return if (previous == 90 || previous == 270) previous else 90
}

/**
 * Returns only the source-frame rotation for the display shader.
 *
 * Android/Vulkan applies the swapchain currentTransform at presentation. Do not
 * pre-apply the same Surface rotation in Kotlin: native presentation composes
 * this source rotation with currentTransform once for viewport/overlay geometry.
 * Source and AI frame metadata remain untouched.
 */
internal fun resolveLandscapePresentationRotationDegrees(sourceRotationDegrees: Int): Int =
    normalizeVideoRotationDegrees(sourceRotationDegrees)

internal fun normalizeVideoRotationDegrees(rotationDegrees: Int): Int =
    ((rotationDegrees % 360) + 360) % 360

/**
 * The SDR display shader supports BT.601 and BT.709 only. Keep source metadata
 * untouched for AI; choose a deterministic SDR display matrix when a source
 * reports an unsupported/unspecified matrix.
 */
internal fun resolveSdrPresentationColorStandard(sourceStandard: Int, width: Int, height: Int): Int {
    if (sourceStandard == 0 || sourceStandard == 1) return sourceStandard
    return if (width >= 1280 || height >= 720) 1 else 0
}

/**
 * Select the largest advertised Camera2 YUV_420_888 output by pixel area.
 * The caller requests this exact size from CameraX with no resolution fallback.
 */
internal fun selectMaximumYuv420OutputSize(sizes: Array<Size>): Size {
    require(sizes.isNotEmpty()) { "Camera does not advertise a YUV_420_888 output size" }
    return sizes
        .filter { it.width > 0 && it.height > 0 }
        .maxWithOrNull(
            compareBy<Size> { it.width.toLong() * it.height.toLong() }
                .thenBy { it.width }
                .thenBy { it.height }
        ) ?: error("Camera does not advertise a valid YUV_420_888 output size")
}
