package ru.dronegcs.ai.preprocess

import ru.dronegcs.ai.core.PixelFormat
import ru.dronegcs.ai.core.VideoFrame
import kotlin.math.roundToInt

/**
 * Fused YUV -> RGB -> resize/letterbox path.
 * Native acceleration supports direct YUV_420_888 planes and array-backed NV21.
 * Both native paths retain the bounds-checked Kotlin implementation as fallback.
 */
class YuvLetterboxPreprocessor(
    private val reader: Yuv420Reader = Yuv420Reader(),
    private val padValue: Float = 114f / 255f,
    private val preferVulkan: Boolean = false,
) {
    @Volatile
    var lastBackend: String = "Not run"
        private set

    init { require(padValue in 0f..1f) }

    fun process(
        frame: VideoFrame,
        targetWidth: Int,
        targetHeight: Int,
        outputBuffer: FloatArray? = null,
    ): LetterboxedTensor {
        reader.validateFrame(frame)
        require(targetWidth > 0 && targetHeight > 0)
        require(targetWidth <= Int.MAX_VALUE / targetHeight / 3) { "Target tensor is too large" }

        val rotation = ((frame.rotationDegrees % 360) + 360) % 360
        require(rotation == 0 || rotation == 90 || rotation == 180 || rotation == 270) { "Unsupported frame rotation: $rotation" }
        val sourceWidth = if (rotation == 90 || rotation == 270) frame.height else frame.width
        val sourceHeight = if (rotation == 90 || rotation == 270) frame.width else frame.height
        val scale = minOf(targetWidth.toFloat() / sourceWidth, targetHeight.toFloat() / sourceHeight)
        val resizedWidth = (sourceWidth * scale).roundToInt().coerceIn(1, targetWidth)
        val resizedHeight = (sourceHeight * scale).roundToInt().coerceIn(1, targetHeight)
        val padLeft = (targetWidth - resizedWidth) / 2
        val padTop = (targetHeight - resizedHeight) / 2
        val targetPixels = targetWidth * targetHeight
        val output = outputBuffer ?: FloatArray(targetPixels * 3)
        require(output.size == targetPixels * 3) {
            "Output tensor buffer has ${output.size} elements; expected ${targetPixels * 3}"
        }

        // Vulkan is the production GPU backend. It is attempted before NEON;
        // failures fall through to the native CPU path without blocking preview.
        val vulkanDone = if (preferVulkan && VulkanYuvPreprocessor.available && reader.supportsNativeBt601) {
            when (frame.pixelFormat) {
                PixelFormat.YUV_420_888 -> if (frame.planes.all { it.buffer.isDirect }) {
                    val y = frame.planes[0]; val u = frame.planes[1]; val v = frame.planes[2]
                    VulkanYuvPreprocessor.processYuv420(
                        y.buffer, y.buffer.position(), y.buffer.limit(), y.rowStride, y.pixelStride,
                        u.buffer, u.buffer.position(), u.buffer.limit(), u.rowStride, u.pixelStride,
                        v.buffer, v.buffer.position(), v.buffer.limit(), v.rowStride, v.pixelStride,
                        frame.width, frame.height, rotation, output, targetWidth, targetHeight, padValue,
                    )
                } else false
                PixelFormat.NV21 -> {
                    val plane = frame.planes[0]; val buffer = plane.buffer
                    when {
                        buffer.isDirect -> VulkanYuvPreprocessor.processNv21Direct(
                            buffer, buffer.position(), buffer.limit(), plane.rowStride,
                            frame.width, frame.height, rotation, output, targetWidth, targetHeight, padValue,
                        )
                        buffer.hasArray() -> VulkanYuvPreprocessor.processNv21(
                            buffer.array(), buffer.arrayOffset() + buffer.position(),
                            buffer.arrayOffset() + buffer.limit(), plane.rowStride,
                            frame.width, frame.height, rotation, output, targetWidth, targetHeight, padValue,
                        )
                        else -> false
                    }
                }
                PixelFormat.YUYV -> false
            }
        } else false

        val nativeDone = vulkanDone || if (!NativeYuvPreprocessor.available || !reader.supportsNativeBt601) {
            false
        } else when (frame.pixelFormat) {
            PixelFormat.YUV_420_888 -> if (frame.planes.all { it.buffer.isDirect }) {
                val y = frame.planes[0]
                val u = frame.planes[1]
                val v = frame.planes[2]
                NativeYuvPreprocessor.process(
                    y.buffer, y.buffer.position(), y.buffer.limit(), y.rowStride, y.pixelStride,
                    u.buffer, u.buffer.position(), u.buffer.limit(), u.rowStride, u.pixelStride,
                    v.buffer, v.buffer.position(), v.buffer.limit(), v.rowStride, v.pixelStride,
                    frame.width, frame.height, 1, rotation, output, targetWidth, targetHeight, padValue,
                    useNeon = NativeYuvPreprocessor.neonAvailable(),
                )
            } else false
            PixelFormat.NV21 -> {
                val plane = frame.planes[0]
                val buffer = plane.buffer
                if (buffer.hasArray()) {
                    NativeYuvPreprocessor.processNv21(
                        buffer.array(), buffer.arrayOffset() + buffer.position(),
                        buffer.arrayOffset() + buffer.limit(), plane.rowStride,
                        frame.width, frame.height, rotation, output, targetWidth, targetHeight, padValue,
                        useNeon = NativeYuvPreprocessor.neonAvailable(),
                    )
                } else false
            }
            PixelFormat.YUYV -> false
        }

        lastBackend = when {
            vulkanDone -> "Vulkan"
            nativeDone -> "NEON"
            else -> "Kotlin"
        }

        if (!nativeDone) {
            output.fill(padValue)
            for (dy in 0 until resizedHeight) {
                val sourceY = ((dy + 0.5f) * sourceHeight / resizedHeight - 0.5f)
                    .coerceIn(0f, (sourceHeight - 1).toFloat())
                val y0 = sourceY.toInt()
                val y1 = minOf(y0 + 1, sourceHeight - 1)
                val wy = sourceY - y0
                for (dx in 0 until resizedWidth) {
                    val sourceX = ((dx + 0.5f) * sourceWidth / resizedWidth - 0.5f)
                        .coerceIn(0f, (sourceWidth - 1).toFloat())
                    val x0 = sourceX.toInt()
                    val x1 = minOf(x0 + 1, sourceWidth - 1)
                    val wx = sourceX - x0
                    val rgb = readRotatedBilinearRgb(frame, x0, y0, x1, y1, wx, wy, rotation)
                    val index = (padTop + dy) * targetWidth + padLeft + dx
                    output[index] = ((rgb ushr 16) and 0xFF) / 255f
                    output[targetPixels + index] = ((rgb ushr 8) and 0xFF) / 255f
                    output[2 * targetPixels + index] = (rgb and 0xFF) / 255f
                }
            }
        }

        val transform = LetterboxTransform(
            sourceWidth = sourceWidth, sourceHeight = sourceHeight,
            targetWidth = targetWidth, targetHeight = targetHeight,
            resizedWidth = resizedWidth, resizedHeight = resizedHeight,
            scaleX = resizedWidth.toFloat() / sourceWidth,
            scaleY = resizedHeight.toFloat() / sourceHeight,
            padLeft = padLeft, padTop = padTop,
        )
        return LetterboxedTensor(RgbTensor(targetWidth, targetHeight, output), transform)
    }
    private fun readRotatedBilinearRgb(
        frame: VideoFrame, x0: Int, y0: Int, x1: Int, y1: Int,
        wx: Float, wy: Float, rotation: Int,
    ): Int {
        fun packed(x: Int, y: Int): Long {
            val sx: Int
            val sy: Int
            when (rotation) {
                90 -> { sx = y; sy = frame.height - 1 - x }
                180 -> { sx = frame.width - 1 - x; sy = frame.height - 1 - y }
                270 -> { sx = frame.width - 1 - y; sy = x }
                else -> { sx = x; sy = y }
            }
            return (sx.toLong() shl 32) or (sy.toLong() and 0xFFFFFFFFL)
        }
        fun read(x: Int, y: Int): Int {
            val p = packed(x, y)
            return reader.readRgb(frame, (p ushr 32).toInt(), p.toInt())
        }
        val c00 = read(x0, y0); val c10 = read(x1, y0)
        val c01 = read(x0, y1); val c11 = read(x1, y1)
        fun channel(shift: Int): Int {
            val a = (c00 ushr shift) and 255; val b = (c10 ushr shift) and 255
            val c = (c01 ushr shift) and 255; val d = (c11 ushr shift) and 255
            val top = a + (b - a) * wx
            val bottom = c + (d - c) * wx
            return (top + (bottom - top) * wy).roundToInt().coerceIn(0, 255)
        }
        return (channel(16) shl 16) or (channel(8) shl 8) or channel(0)
    }

}
