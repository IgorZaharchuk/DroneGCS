package ru.dronegcs

/**
 * Converts a CameraX rotation (defined relative to ImageAnalysis.targetRotation)
 * into the rotation required by the actual video Surface display.
 *
 * The AI frame contract remains untouched; this helper is only for Vulkan video
 * presentation and its matching detection overlay.
 */
internal fun resolveCameraPresentationRotationDegrees(
    sourceRotationDegrees: Int,
    analysisTargetRotationDegrees: Int,
    surfaceDisplayRotationDegrees: Int,
): Int = normalizeVideoRotationDegrees(
    sourceRotationDegrees + analysisTargetRotationDegrees - surfaceDisplayRotationDegrees,
)

internal fun normalizeVideoRotationDegrees(rotationDegrees: Int): Int =
    ((rotationDegrees % 360) + 360) % 360
