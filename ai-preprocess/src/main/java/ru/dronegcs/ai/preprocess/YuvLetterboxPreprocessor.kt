package ru.dronegcs.ai.preprocess

import ru.dronegcs.ai.core.VideoFrame
import kotlin.math.roundToInt

/**
 * Fused YUV/NV21 -> RGB -> resize/letterbox path.
 *
 * Only the model-sized output tensor is allocated. This avoids creating a
 * full-resolution Float RGB tensor and then allocating a second resized copy.
 */
class YuvLetterboxPreprocessor(
    private val reader: Yuv420Reader = Yuv420Reader(),
    private val padValue: Float = 114f / 255f,
) {
    init {
        require(padValue in 0f..1f)
    }

    fun process(frame: VideoFrame, targetWidth: Int, targetHeight: Int): LetterboxedTensor {
        reader.validateFrame(frame)
        require(targetWidth > 0 && targetHeight > 0)
        require(targetWidth <= Int.MAX_VALUE / targetHeight / 3) {
            "Target tensor is too large"
        }

        val scale = minOf(
            targetWidth.toFloat() / frame.width,
            targetHeight.toFloat() / frame.height,
        )
        val resizedWidth = (frame.width * scale).roundToInt().coerceIn(1, targetWidth)
        val resizedHeight = (frame.height * scale).roundToInt().coerceIn(1, targetHeight)
        val padLeft = (targetWidth - resizedWidth) / 2
        val padTop = (targetHeight - resizedHeight) / 2

        val targetPixels = targetWidth * targetHeight
        val output = FloatArray(targetPixels * 3) { padValue }

        for (dy in 0 until resizedHeight) {
            val sourceY = ((dy + 0.5f) * frame.height / resizedHeight - 0.5f)
                .coerceIn(0f, (frame.height - 1).toFloat())
            val y0 = sourceY.toInt()
            val y1 = minOf(y0 + 1, frame.height - 1)
            val wy = sourceY - y0

            for (dx in 0 until resizedWidth) {
                val sourceX = ((dx + 0.5f) * frame.width / resizedWidth - 0.5f)
                    .coerceIn(0f, (frame.width - 1).toFloat())
                val x0 = sourceX.toInt()
                val x1 = minOf(x0 + 1, frame.width - 1)
                val wx = sourceX - x0

                val rgb00 = reader.readRgb(frame, x0, y0)
                val rgb10 = reader.readRgb(frame, x1, y0)
                val rgb01 = reader.readRgb(frame, x0, y1)
                val rgb11 = reader.readRgb(frame, x1, y1)
                val targetIndex = (padTop + dy) * targetWidth + padLeft + dx

                for (channel in 0..2) {
                    val shift = 16 - channel * 8
                    val p00 = (rgb00 ushr shift) and 0xFF
                    val p10 = (rgb10 ushr shift) and 0xFF
                    val p01 = (rgb01 ushr shift) and 0xFF
                    val p11 = (rgb11 ushr shift) and 0xFF
                    val top = p00 + (p10 - p00) * wx
                    val bottom = p01 + (p11 - p01) * wx
                    output[channel * targetPixels + targetIndex] =
                        (top + (bottom - top) * wy) / 255f
                }
            }
        }

        val transform = LetterboxTransform(
            sourceWidth = frame.width,
            sourceHeight = frame.height,
            targetWidth = targetWidth,
            targetHeight = targetHeight,
            resizedWidth = resizedWidth,
            resizedHeight = resizedHeight,
            scaleX = resizedWidth.toFloat() / frame.width,
            scaleY = resizedHeight.toFloat() / frame.height,
            padLeft = padLeft,
            padTop = padTop,
        )
        return LetterboxedTensor(RgbTensor(targetWidth, targetHeight, output), transform)
    }
}
