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
 * Source rotation is already expressed relative to the active landscape
 * presentation target: CameraX is configured with that target, while UVC and
 * file frames carry their own source/container rotation. Do not add the
 * absolute Android display rotation again; doing so turns landscape frames
 * into portrait geometry before Vulkan computes FIT_CENTER.
 *
 * This transform is presentation-only. AI continues to use source metadata.
 */
/** Do not add the absolute display target: it is not a source-frame rotation. */
internal fun resolveLandscapePresentationRotationDegrees(
    sourceRotationDegrees: Int,
): Int = normalizeVideoRotationDegrees(sourceRotationDegrees)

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
