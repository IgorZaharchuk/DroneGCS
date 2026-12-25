package ru.dronegcs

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
 * Converts source-upright coordinates into the Vulkan swapchain's pre-transformed
 * coordinate system. Android/Vulkan applies the surface transform at presentation;
 * the shader must counter-rotate by its inverse. CameraX, UVC and file sources all
 * use this same composition, while their AI/source metadata remains untouched.
 */
internal fun resolveLandscapePresentationRotationDegrees(
    sourceRotationDegrees: Int,
    surfaceTransformRotationDegrees: Int,
): Int = normalizeVideoRotationDegrees(
    normalizeVideoRotationDegrees(sourceRotationDegrees) -
        normalizeVideoRotationDegrees(surfaceTransformRotationDegrees)
)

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
