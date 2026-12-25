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
 * Returns only the source-frame rotation for the display shader.
 *
 * Android/Vulkan applies the swapchain currentTransform at presentation. Do not
 * pre-apply the same Surface rotation in Kotlin: native presentation composes
 * this source rotation with currentTransform once for viewport/overlay geometry.
 * Source and AI frame metadata remain untouched.
 */
internal fun resolveLandscapePresentationRotationDegrees(
    sourceRotationDegrees: Int,
    surfaceTransformRotationDegrees: Int,
): Int {
    // Kept as an argument to make the two coordinate spaces explicit at callsites.
    // Surface transform is applied by the swapchain, not by the source shader.
    @Suppress("UNUSED_VARIABLE")
    val surfaceTransform = normalizeVideoRotationDegrees(surfaceTransformRotationDegrees)
    return normalizeVideoRotationDegrees(sourceRotationDegrees)
}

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
