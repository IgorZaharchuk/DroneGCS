package ru.dronegcs.testlab

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import ru.dronegcs.ai.core.FramePlane
import ru.dronegcs.ai.core.PixelFormat
import ru.dronegcs.ai.core.VideoFrame
import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.sin

/**
 * Deterministic 1920x1080 virtual clip built from two photographic COCO scenes.
 * Rendering/format conversion happens before the measured AI stages.
 */
internal class VirtualVideoSource(
    context: Context,
    private val width: Int = 1920,
    private val height: Int = 1080,
) : AutoCloseable {
    private val bus = decode(context, "virtual-video/bus.jpg")
    private val people = decode(context, "virtual-video/zidane.jpg")
    private val baseTimestampNs = SystemClock.elapsedRealtimeNanos()

    fun frame(index: Int, format: PixelFormat): VideoFrame {
        require(index >= 0)
        val scene = if ((index / FRAMES_PER_SCENE) % 2 == 0) bus else people
        val rgb = render(scene, index)
        val timestamp = baseTimestampNs + index * FRAME_PERIOD_NS
        return when (format) {
            PixelFormat.YUV_420_888 -> yuv420Frame(rgb, timestamp)
            PixelFormat.NV21 -> nv21Frame(rgb, timestamp)
        }
    }

    private fun render(source: Bitmap, index: Int): IntArray {
        val frame = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(frame)
        canvas.drawColor(Color.rgb(28, 30, 34))
        val phase = (index % FRAMES_PER_SCENE).toFloat() / (FRAMES_PER_SCENE - 1).coerceAtLeast(1)
        val zoom = 1.0f + 0.012f * (0.5f + 0.5f * sin(phase * 2f * PI.toFloat()))
        val scale = minOf(width.toFloat() / source.width, height.toFloat() / source.height) * zoom
        val panX = sin(phase * 2f * PI.toFloat()) * width * 0.003f
        val panY = sin(phase * 2f * PI.toFloat() + 1f) * height * 0.002f
        val drawWidth = source.width * scale
        val drawHeight = source.height * scale
        val left = (width - drawWidth) / 2f + panX
        val top = (height - drawHeight) / 2f + panY
        canvas.drawBitmap(
            source,
            null,
            RectF(left, top, left + drawWidth, top + drawHeight),
            Paint(Paint.FILTER_BITMAP_FLAG),
        )
        return IntArray(width * height).also {
            frame.getPixels(it, 0, width, 0, 0, width, height)
            frame.recycle()
        }
    }

    private fun yuv420Frame(rgb: IntArray, timestamp: Long): VideoFrame {
        val y = ByteBuffer.allocateDirect(width * height)
        val u = ByteBuffer.allocateDirect(width * height / 4)
        val v = ByteBuffer.allocateDirect(width * height / 4)
        for (row in 0 until height) for (column in 0 until width) {
            y.put(row * width + column, luma(rgb[row * width + column]).toByte())
        }
        for (row in 0 until height step 2) for (column in 0 until width step 2) {
            var r = 0; var g = 0; var b = 0
            for (dy in 0..1) for (dx in 0..1) {
                val pixel = rgb[(row + dy) * width + column + dx]
                r += (pixel shr 16) and 255
                g += (pixel shr 8) and 255
                b += pixel and 255
            }
            r /= 4; g /= 4; b /= 4
            val offset = (row / 2) * (width / 2) + column / 2
            u.put(offset, chromaU(r, g, b).toByte())
            v.put(offset, chromaV(r, g, b).toByte())
        }
        return object : VideoFrame {
            override val width = this@VirtualVideoSource.width
            override val height = this@VirtualVideoSource.height
            override val pixelFormat = PixelFormat.YUV_420_888
            override val timestampNs = timestamp
            override val receivedAtNs = SystemClock.elapsedRealtimeNanos()
            override val planes = listOf(
                FramePlane(y, width, 1),
                FramePlane(u, width / 2, 1),
                FramePlane(v, width / 2, 1),
            )
            override fun close() = Unit
        }
    }

    private fun nv21Frame(rgb: IntArray, timestamp: Long): VideoFrame {
        val data = ByteArray(width * height * 3 / 2)
        for (row in 0 until height) for (column in 0 until width) {
            data[row * width + column] = luma(rgb[row * width + column]).toByte()
        }
        val chromaOffset = width * height
        for (row in 0 until height step 2) for (column in 0 until width step 2) {
            var r = 0; var g = 0; var b = 0
            for (dy in 0..1) for (dx in 0..1) {
                val pixel = rgb[(row + dy) * width + column + dx]
                r += (pixel shr 16) and 255
                g += (pixel shr 8) and 255
                b += pixel and 255
            }
            r /= 4; g /= 4; b /= 4
            val offset = chromaOffset + (row / 2) * width + column
            data[offset] = chromaV(r, g, b).toByte()
            data[offset + 1] = chromaU(r, g, b).toByte()
        }
        val buffer = ByteBuffer.wrap(data)
        return object : VideoFrame {
            override val width = this@VirtualVideoSource.width
            override val height = this@VirtualVideoSource.height
            override val pixelFormat = PixelFormat.NV21
            override val timestampNs = timestamp
            override val receivedAtNs = SystemClock.elapsedRealtimeNanos()
            override val planes = listOf(FramePlane(buffer, width, 1))
            override fun close() = Unit
        }
    }

    private fun luma(pixel: Int): Int {
        val r = (pixel shr 16) and 255
        val g = (pixel shr 8) and 255
        val b = pixel and 255
        return ((66 * r + 129 * g + 25 * b + 128) shr 8) + 16
    }

    private fun chromaU(r: Int, g: Int, b: Int) = (((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128).coerceIn(0, 255)
    private fun chromaV(r: Int, g: Int, b: Int) = (((112 * r - 94 * g - 18 * b + 128) shr 8) + 128).coerceIn(0, 255)

    override fun close() {
        bus.recycle()
        people.recycle()
    }

    private fun decode(context: Context, path: String): Bitmap =
        context.assets.open(path).use { BitmapFactory.decodeStream(it) }
            ?: error("Unable to decode virtual-video asset: $path")

    private companion object {
        const val FRAMES_PER_SCENE = 12
        const val FRAME_PERIOD_NS = 33_333_333L
    }
}
