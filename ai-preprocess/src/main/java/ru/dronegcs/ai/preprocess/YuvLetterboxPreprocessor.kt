package ru.dronegcs.ai.preprocess

import ru.dronegcs.ai.core.PixelFormat
import ru.dronegcs.ai.core.VideoFrame
import kotlin.math.roundToInt

/**
 * Fused YUV/NV21 -> RGB -> resize/letterbox path.
 * Uses the native implementation for direct BT.601 buffers and keeps the
 * stride-aware Kotlin implementation as a portable correctness fallback.
 */
class YuvLetterboxPreprocessor(
    private val reader: Yuv420Reader = Yuv420Reader(),
    private val padValue: Float = 114f / 255f,
) {
    init { require(padValue in 0f..1f) }

    fun process(frame: VideoFrame, targetWidth: Int, targetHeight: Int): LetterboxedTensor {
        reader.validateFrame(frame)
        require(targetWidth > 0 && targetHeight > 0)
        require(targetWidth <= Int.MAX_VALUE / targetHeight / 3) { "Target tensor is too large" }

        val scale = minOf(targetWidth.toFloat() / frame.width, targetHeight.toFloat() / frame.height)
        val resizedWidth = (frame.width * scale).roundToInt().coerceIn(1, targetWidth)
        val resizedHeight = (frame.height * scale).roundToInt().coerceIn(1, targetHeight)
        val padLeft = (targetWidth - resizedWidth) / 2
        val padTop = (targetHeight - resizedHeight) / 2
        val targetPixels = targetWidth * targetHeight
        val output = FloatArray(targetPixels * 3)

        val nativeDone = if (
            NativeYuvPreprocessor.available &&
            reader.supportsNativeBt601 &&
            frame.planes.all { it.buffer.isDirect }
        ) {
            val y = frame.planes[0]
            if (frame.pixelFormat == PixelFormat.NV21) {
                NativeYuvPreprocessor.process(
                    y.buffer, y.buffer.position(), y.rowStride, y.pixelStride,
                    null, 0, 0, 0, null, 0, 0, 0,
                    frame.width, frame.height, 0, output, targetWidth, targetHeight, padValue,
                )
            } else {
                val u = frame.planes[1]
                val v = frame.planes[2]
                NativeYuvPreprocessor.process(
                    y.buffer, y.buffer.position(), y.rowStride, y.pixelStride,
                    u.buffer, u.buffer.position(), u.rowStride, u.pixelStride,
                    v.buffer, v.buffer.position(), v.rowStride, v.pixelStride,
                    frame.width, frame.height, 1, output, targetWidth, targetHeight, padValue,
                )
            }
        } else false

        if (!nativeDone) {
            output.fill(padValue)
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
                    val rgb = reader.readBilinearRgb(frame, x0, y0, x1, y1, wx, wy)
                    val index = (padTop + dy) * targetWidth + padLeft + dx
                    output[index] = ((rgb ushr 16) and 0xFF) / 255f
                    output[targetPixels + index] = ((rgb ushr 8) and 0xFF) / 255f
                    output[2 * targetPixels + index] = (rgb and 0xFF) / 255f
                }
            }
        }

        val transform = LetterboxTransform(
            sourceWidth = frame.width, sourceHeight = frame.height,
            targetWidth = targetWidth, targetHeight = targetHeight,
            resizedWidth = resizedWidth, resizedHeight = resizedHeight,
            scaleX = resizedWidth.toFloat() / frame.width,
            scaleY = resizedHeight.toFloat() / frame.height,
            padLeft = padLeft, padTop = padTop,
        )
        return LetterboxedTensor(RgbTensor(targetWidth, targetHeight, output), transform)
    }
}
