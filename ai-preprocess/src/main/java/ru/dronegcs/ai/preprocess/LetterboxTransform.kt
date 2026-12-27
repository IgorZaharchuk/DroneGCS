package ru.dronegcs.ai.preprocess

import kotlin.math.roundToInt

/**
 * Geometry mapping between the source frame and the model canvas.
 * Contains no pixel conversion or CPU image-preprocessing implementation.
 */
data class LetterboxTransform(
    val sourceWidth: Int,
    val sourceHeight: Int,
    val targetWidth: Int,
    val targetHeight: Int,
    val resizedWidth: Int,
    val resizedHeight: Int,
    val scaleX: Float,
    val scaleY: Float,
    val padLeft: Int,
    val padTop: Int,
) {
    /** Maps target-canvas coordinates back to normalized source coordinates. */
    fun toSourceNormalized(x: Float, y: Float): Pair<Float, Float> {
        val sourceX = ((x - padLeft) / scaleX / sourceWidth).coerceIn(0f, 1f)
        val sourceY = ((y - padTop) / scaleY / sourceHeight).coerceIn(0f, 1f)
        return sourceX to sourceY
    }

    companion object {
        /** Computes aspect-fit geometry only; pixels remain in the Vulkan pipeline. */
        fun fit(sourceWidth: Int, sourceHeight: Int, targetWidth: Int, targetHeight: Int): LetterboxTransform {
            require(sourceWidth > 0 && sourceHeight > 0 && targetWidth > 0 && targetHeight > 0)
            val scale = minOf(targetWidth.toFloat() / sourceWidth, targetHeight.toFloat() / sourceHeight)
            val resizedWidth = (sourceWidth * scale).roundToInt().coerceIn(1, targetWidth)
            val resizedHeight = (sourceHeight * scale).roundToInt().coerceIn(1, targetHeight)
            val padLeft = (targetWidth - resizedWidth) / 2
            val padTop = (targetHeight - resizedHeight) / 2
            return LetterboxTransform(
                sourceWidth, sourceHeight, targetWidth, targetHeight,
                resizedWidth, resizedHeight,
                resizedWidth.toFloat() / sourceWidth,
                resizedHeight.toFloat() / sourceHeight,
                padLeft, padTop,
            )
        }
    }
}
