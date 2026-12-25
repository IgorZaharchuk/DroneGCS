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
 * Converts a source's upright rotation into the fixed landscape video coordinate
 * system, then into the current Surface display coordinates. Used by video and
 * its overlay only; AI preprocessing keeps the original source rotation.
 */
internal fun resolveLandscapePresentationRotationDegrees(
    sourceRotationDegrees: Int,
    landscapeTargetRotationDegrees: Int,
    surfaceDisplayRotationDegrees: Int,
): Int {
    // The Activity is already locked to landscape. Applying the device's natural
    // display rotation again rotates landscape frames sideways (90/270 degrees).
    // Keep source/container rotation and apply only the requested 180° image flip.
    return normalizeVideoRotationDegrees(sourceRotationDegrees + 180)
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
