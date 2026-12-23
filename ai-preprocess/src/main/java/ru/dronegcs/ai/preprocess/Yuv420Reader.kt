package ru.dronegcs.ai.preprocess

import ru.dronegcs.ai.core.FramePlane
import ru.dronegcs.ai.core.PixelFormat
import ru.dronegcs.ai.core.VideoFrame
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Stride-aware YUV420 reader.
 *
 * Supports Android YUV_420_888 (three planes) and NV21 (one Y+VU plane).
 * No Bitmap or packed intermediate image is created.
 */
enum class YuvColorMatrix {
    BT601_LIMITED,
    BT709_LIMITED,
}

/**
 * Color conversion is explicit because HDMI/UVC and phone-camera sources may
 * use different YUV matrices. The default matches common camera YUV output.
 */
class Yuv420Reader(
    private val colorMatrix: YuvColorMatrix = YuvColorMatrix.BT601_LIMITED,
) {
    internal val supportsNativeBt601: Boolean get() = colorMatrix == YuvColorMatrix.BT601_LIMITED

    fun toRgbTensor(frame: VideoFrame): RgbTensor {
        require(frame.width > 0 && frame.height > 0) { "Invalid frame dimensions" }
        require(frame.width <= Int.MAX_VALUE / frame.height / 3) {
            "Frame is too large for an RGB float tensor"
        }
        validatePlanes(frame)

        val width = frame.width
        val height = frame.height
        val pixelCount = width * height
        val output = FloatArray(pixelCount * 3)

        for (y in 0 until height) {
            for (x in 0 until width) {
                val rgb = readRgb(frame, x, y)
                val r = (rgb ushr 16) and 0xFF
                val g = (rgb ushr 8) and 0xFF
                val b = rgb and 0xFF

                val index = y * width + x
                output[index] = r / 255f
                output[pixelCount + index] = g / 255f
                output[2 * pixelCount + index] = b / 255f
            }
        }
        return RgbTensor(width, height, output)
    }

    internal fun validateFrame(frame: VideoFrame) {
        require(frame.width > 0 && frame.height > 0) { "Invalid frame dimensions" }
        validatePlanes(frame)
    }

    /** Packed RGB value, avoiding per-pixel object allocation. */
    internal fun readRgb(frame: VideoFrame, x: Int, y: Int): Int =
        yuvToRgb(readYuv(frame, x, y))

    /**
     * Bilinearly interpolates Y, U and V before one RGB conversion.
     *
     * YUV-to-RGB is linear apart from output clipping/rounding, so this avoids
     * four separate RGB conversions for every resized model pixel.
     */
    internal fun readBilinearRgb(
        frame: VideoFrame,
        x0: Int,
        y0: Int,
        x1: Int,
        y1: Int,
        wx: Float,
        wy: Float,
    ): Int {
        val yuv00 = readYuv(frame, x0, y0)
        val yuv10 = readYuv(frame, x1, y0)
        val yuv01 = readYuv(frame, x0, y1)
        val yuv11 = readYuv(frame, x1, y1)

        val yy = bilinear(
            (yuv00 ushr 16) and 0xFF,
            (yuv10 ushr 16) and 0xFF,
            (yuv01 ushr 16) and 0xFF,
            (yuv11 ushr 16) and 0xFF,
            wx,
            wy,
        )
        val u = bilinear(
            (yuv00 ushr 8) and 0xFF,
            (yuv10 ushr 8) and 0xFF,
            (yuv01 ushr 8) and 0xFF,
            (yuv11 ushr 8) and 0xFF,
            wx,
            wy,
        )
        val v = bilinear(
            yuv00 and 0xFF,
            yuv10 and 0xFF,
            yuv01 and 0xFF,
            yuv11 and 0xFF,
            wx,
            wy,
        )
        return yuvToRgb(yy, u, v)
    }

    /** Packs Y, U, V into one Int to avoid per-pixel object allocation. */
    private fun readYuv(frame: VideoFrame, x: Int, y: Int): Int {
        val yy: Int
        val u: Int
        val v: Int
        when (frame.pixelFormat) {
            PixelFormat.NV21 -> {
                val plane = frame.planes[0]
                yy = sample(plane, x, y)
                val chromaX = x and -2
                val chromaY = y / 2
                val chromaBase = plane.buffer.position() +
                    frame.height * plane.rowStride +
                    chromaY * plane.rowStride + chromaX
                v = absoluteUnsigned(plane, chromaBase)
                u = absoluteUnsigned(plane, chromaBase + 1)
            }
            PixelFormat.YUV_420_888 -> {
                yy = sample(frame.planes[0], x, y)
                u = sample(frame.planes[1], x / 2, y / 2)
                v = sample(frame.planes[2], x / 2, y / 2)
            }
            PixelFormat.YUYV -> {
                val plane = frame.planes[0]
                val rowBase = plane.buffer.position() + y * plane.rowStride
                val pairBase = rowBase + (x and -2) * 2
                yy = absoluteUnsigned(plane, rowBase + x * 2)
                u = absoluteUnsigned(plane, pairBase + 1)
                v = absoluteUnsigned(plane, pairBase + 3)
            }
        }
        return (yy shl 16) or (u shl 8) or v
    }

    private fun yuvToRgb(packedYuv: Int): Int {
        val yy = (packedYuv ushr 16) and 0xFF
        val u = (packedYuv ushr 8) and 0xFF
        val v = packedYuv and 0xFF
        val c = max(0, yy - 16)
        val d = u - 128
        val e = v - 128
        val r: Int
        val g: Int
        val b: Int
        when (colorMatrix) {
            YuvColorMatrix.BT601_LIMITED -> {
                r = clamp8((298 * c + 409 * e + 128) shr 8)
                g = clamp8((298 * c - 100 * d - 208 * e + 128) shr 8)
                b = clamp8((298 * c + 516 * d + 128) shr 8)
            }
            YuvColorMatrix.BT709_LIMITED -> {
                r = clamp8((298 * c + 459 * e + 128) shr 8)
                g = clamp8((298 * c - 55 * d - 136 * e + 128) shr 8)
                b = clamp8((298 * c + 541 * d + 128) shr 8)
            }
        }
        return (r shl 16) or (g shl 8) or b
    }

    private fun yuvToRgb(y: Float, u: Float, v: Float): Int {
        val c = max(0f, y - 16f)
        val d = u - 128f
        val e = v - 128f
        val r: Int
        val g: Int
        val b: Int
        when (colorMatrix) {
            YuvColorMatrix.BT601_LIMITED -> {
                r = clamp8(((298f * c + 409f * e) / 256f).roundToInt())
                g = clamp8(((298f * c - 100f * d - 208f * e) / 256f).roundToInt())
                b = clamp8(((298f * c + 516f * d) / 256f).roundToInt())
            }
            YuvColorMatrix.BT709_LIMITED -> {
                r = clamp8(((298f * c + 459f * e) / 256f).roundToInt())
                g = clamp8(((298f * c - 55f * d - 136f * e) / 256f).roundToInt())
                b = clamp8(((298f * c + 541f * d) / 256f).roundToInt())
            }
        }
        return (r shl 16) or (g shl 8) or b
    }

    private fun bilinear(
        p00: Int,
        p10: Int,
        p01: Int,
        p11: Int,
        wx: Float,
        wy: Float,
    ): Float {
        val top = p00 + (p10 - p00) * wx
        val bottom = p01 + (p11 - p01) * wx
        return top + (bottom - top) * wy
    }

    private fun validatePlanes(frame: VideoFrame) {
        val expected = if (frame.pixelFormat == PixelFormat.YUV_420_888) 3 else 1
        require(frame.planes.size == expected) {
            "${frame.pixelFormat} requires $expected plane(s), got ${frame.planes.size}"
        }
        if (frame.pixelFormat == PixelFormat.NV21) {
            require(frame.width % 2 == 0 && frame.height % 2 == 0) {
                "NV21 requires even frame dimensions"
            }
            require(frame.planes[0].pixelStride == 1) {
                "NV21 luma/chroma plane must have pixelStride=1"
            }
            require(frame.planes[0].rowStride >= frame.width) {
                "NV21 rowStride must be at least the frame width"
            }
        } else if (frame.pixelFormat == PixelFormat.YUYV) {
            require(frame.width % 2 == 0) { "YUYV requires an even frame width" }
            require(frame.planes[0].pixelStride == 2) {
                "YUYV pixelStride must be 2"
            }
            require(frame.width <= Int.MAX_VALUE / 2 &&
                frame.planes[0].rowStride >= frame.width * 2) {
                "YUYV rowStride must be at least width * 2"
            }
        } else {
            require(frame.planes[0].rowStride >= frame.width) {
                "Y plane rowStride must be at least the frame width"
            }
        }
    }

    private fun sample(plane: FramePlane, x: Int, y: Int): Int {
        val index = plane.buffer.position() + y * plane.rowStride + x * plane.pixelStride
        return absoluteUnsigned(plane, index)
    }

    private fun absoluteUnsigned(plane: FramePlane, index: Int): Int {
        val buffer = plane.buffer
        require(index >= buffer.position() && index < buffer.limit()) {
            "Plane buffer underflow: index=$index, position=${buffer.position()}, limit=${buffer.limit()}"
        }
        return buffer.get(index).toInt() and 0xFF
    }

    private fun clamp8(value: Int): Int = value.coerceIn(0, 255)
}
