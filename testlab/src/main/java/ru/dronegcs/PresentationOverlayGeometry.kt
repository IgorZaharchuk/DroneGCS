package ru.dronegcs

import ru.dronegcs.ai.core.NormalizedBox

/**
 * Exact SurfaceView viewport geometry reported by the SurfaceControl buffer output
 * after applying source rotation.
 */
internal data class PresentationViewportGeometry(
    val sourceWidth: Int,
    val sourceHeight: Int,
    val composedRotationDegrees: Int,
    val surfaceViewWidth: Int,
    val surfaceViewHeight: Int,
    val viewportX: Float,
    val viewportY: Float,
    val viewportWidth: Float,
    val viewportHeight: Float,
)

/** Clipped rectangle in DetectionOverlayView coordinates. */
internal data class PresentationOverlayRect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
)

/**
 * Maps source-normalized detection coordinates through the same rotation and
 * oversized CENTER_CROP viewport used by SurfaceControl buffer output, then clips to the visible view.
 *
 * Detection.box is always normalized against the original, unrotated source frame.
 */
internal fun mapDetectionBoxToPresentationViewport(
    box: NormalizedBox,
    geometry: PresentationViewportGeometry,
    sourceWidth: Int,
    sourceHeight: Int,
    viewWidth: Int,
    viewHeight: Int,
): PresentationOverlayRect? {
    if (sourceWidth <= 0 || sourceHeight <= 0 || viewWidth <= 0 || viewHeight <= 0) return null
    if (geometry.sourceWidth != sourceWidth || geometry.sourceHeight != sourceHeight) return null
    if (geometry.surfaceViewWidth <= 0 || geometry.surfaceViewHeight <= 0 ||
        !geometry.viewportX.isFinite() || !geometry.viewportY.isFinite() ||
        !geometry.viewportWidth.isFinite() || !geometry.viewportHeight.isFinite() ||
        geometry.viewportWidth <= 0f || geometry.viewportHeight <= 0f
    ) return null

    val rotation = ((geometry.composedRotationDegrees % 360) + 360) % 360
    if (rotation != 0 && rotation != 90 && rotation != 180 && rotation != 270) return null
    val rotated = rotation == 90 || rotation == 270
    val frameWidth = (if (rotated) sourceHeight else sourceWidth).toFloat()
    val frameHeight = (if (rotated) sourceWidth else sourceHeight).toFloat()

    val mapped = when (rotation) {
        90 -> floatArrayOf(1f - box.bottom, box.left, 1f - box.top, box.right)
        180 -> floatArrayOf(1f - box.right, 1f - box.bottom, 1f - box.left, 1f - box.top)
        270 -> floatArrayOf(box.top, 1f - box.right, box.bottom, 1f - box.left)
        else -> floatArrayOf(box.left, box.top, box.right, box.bottom)
    }

    val viewScaleX = viewWidth.toFloat() / geometry.surfaceViewWidth
    val viewScaleY = viewHeight.toFloat() / geometry.surfaceViewHeight
    val scaleX = geometry.viewportWidth / frameWidth * viewScaleX
    val scaleY = geometry.viewportHeight / frameHeight * viewScaleY
    val offsetX = geometry.viewportX * viewScaleX
    val offsetY = geometry.viewportY * viewScaleY

    val left = (offsetX + mapped[0] * frameWidth * scaleX).coerceIn(0f, viewWidth.toFloat())
    val top = (offsetY + mapped[1] * frameHeight * scaleY).coerceIn(0f, viewHeight.toFloat())
    val right = (offsetX + mapped[2] * frameWidth * scaleX).coerceIn(0f, viewWidth.toFloat())
    val bottom = (offsetY + mapped[3] * frameHeight * scaleY).coerceIn(0f, viewHeight.toFloat())
    if (right <= left || bottom <= top) return null
    return PresentationOverlayRect(left, top, right, bottom)
}
