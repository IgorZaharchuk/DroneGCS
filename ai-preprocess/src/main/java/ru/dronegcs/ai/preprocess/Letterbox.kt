package ru.dronegcs.ai.preprocess

import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Resizes an RGB CHW tensor into a fixed model canvas while preserving aspect
 * ratio. Padding is filled with the configured RGB value (YOLO commonly uses
 * 114/255). Bilinear interpolation is performed directly from the source
 * tensor; no Bitmap or packed image is created.
 */
class Letterbox(
    private val padValue: Float = 114f / 255f,
) {
    init {
        require(padValue in 0f..1f)
    }

    fun apply(source: RgbTensor, targetWidth: Int, targetHeight: Int): LetterboxedTensor {
        require(targetWidth > 0 && targetHeight > 0)
        require(targetWidth <= Int.MAX_VALUE / targetHeight / 3) {
            "Target tensor is too large"
        }

        val scale = minOf(
            targetWidth.toFloat() / source.width,
            targetHeight.toFloat() / source.height,
        )
        val resizedWidth = (source.width * scale).roundToInt().coerceIn(1, targetWidth)
        val resizedHeight = (source.height * scale).roundToInt().coerceIn(1, targetHeight)
        val padLeft = (targetWidth - resizedWidth) / 2
        val padTop = (targetHeight - resizedHeight) / 2
        val outputPixels = targetWidth * targetHeight
        val output = FloatArray(outputPixels * 3) { padValue }

        for (dy in 0 until resizedHeight) {
            // Half-pixel centers provide conventional bilinear resize behavior.
            val sourceY = ((dy + 0.5f) * source.height / resizedHeight - 0.5f)
                .coerceIn(0f, (source.height - 1).toFloat())
            val y0 = sourceY.toInt()
            val y1 = minOf(y0 + 1, source.height - 1)
            val wy = sourceY - y0

            for (dx in 0 until resizedWidth) {
                val sourceX = ((dx + 0.5f) * source.width / resizedWidth - 0.5f)
                    .coerceIn(0f, (source.width - 1).toFloat())
                val x0 = sourceX.toInt()
                val x1 = minOf(x0 + 1, source.width - 1)
                val wx = sourceX - x0
                val targetIndex = (padTop + dy) * targetWidth + padLeft + dx

                for (channel in 0..2) {
                    val channelOffset = channel * source.width * source.height
                    val p00 = source.data[channelOffset + y0 * source.width + x0]
                    val p10 = source.data[channelOffset + y0 * source.width + x1]
                    val p01 = source.data[channelOffset + y1 * source.width + x0]
                    val p11 = source.data[channelOffset + y1 * source.width + x1]
                    val top = p00 + (p10 - p00) * wx
                    val bottom = p01 + (p11 - p01) * wx
                    output[channel * outputPixels + targetIndex] =
                        top + (bottom - top) * wy
                }
            }
        }

        val transform = LetterboxTransform(
            sourceWidth = source.width,
            sourceHeight = source.height,
            targetWidth = targetWidth,
            targetHeight = targetHeight,
            resizedWidth = resizedWidth,
            resizedHeight = resizedHeight,
            scaleX = resizedWidth.toFloat() / source.width,
            scaleY = resizedHeight.toFloat() / source.height,
            padLeft = padLeft,
            padTop = padTop,
        )
        return LetterboxedTensor(RgbTensor(targetWidth, targetHeight, output), transform)
    }
}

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
}

data class LetterboxedTensor(
    val tensor: RgbTensor,
    val transform: LetterboxTransform,
)
