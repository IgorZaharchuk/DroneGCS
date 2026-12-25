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
 * Rotates source pixels into the Activity's active landscape direction.
 * The target is 90° (landscape-left) or 270° (landscape-right). This is used
 * only for display and its overlay; AI keeps the original source rotation.
 */
internal fun resolveLandscapePresentationRotationDegrees(
    sourceRotationDegrees: Int,
    landscapeTargetRotationDegrees: Int,
    surfaceDisplayRotationDegrees: Int,
): Int {
    // The Activity is locked to SENSOR_LANDSCAPE. Match the selected landscape
    // direction instead of adding a fixed 180° flip or subtracting Surface again.
    val target = normalizeVideoRotationDegrees(landscapeTargetRotationDegrees)
        .let { if (it == 90 || it == 270) it else 90 }
    return normalizeVideoRotationDegrees(sourceRotationDegrees + target)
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
