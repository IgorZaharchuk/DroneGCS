package ru.dronegcs.testlab

import android.graphics.PixelFormat
import android.hardware.HardwareBuffer
import android.hardware.SyncFence
import android.os.Build
import android.os.SystemClock
import android.view.SurfaceControl
import android.view.SurfaceView
import ru.dronegcs.ai.core.PixelFormat as VideoPixelFormat
import ru.dronegcs.ai.core.VideoFrame
import java.util.ArrayDeque
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import java.util.function.Consumer
import kotlin.math.max

/** Experimental Test Lab renderer backed by pooled public RGBA AHardwareBuffers. */
class SurfaceControlVideoOutput(
    private val surfaceView: SurfaceView,
) : AutoCloseable {
    companion object {
        private const val POOL_SIZE = 3
        private const val FORMAT_YUV420 = 0
        private const val FORMAT_YUYV = 1
        private val nativeLoaded by lazy { System.loadLibrary("dronegcs_testlab_hwc"); true }
    }

    private external fun nativeConvertHardwareBuffer(
        buffer: HardwareBuffer,
        y: java.nio.ByteBuffer, yPosition: Int, yLimit: Int, yRowStride: Int, yPixelStride: Int,
        u: java.nio.ByteBuffer?, uPosition: Int, uLimit: Int, uRowStride: Int, uPixelStride: Int,
        v: java.nio.ByteBuffer?, vPosition: Int, vLimit: Int, vRowStride: Int, vPixelStride: Int,
        pixelFormat: Int, width: Int, height: Int, rotation: Int,
        colorStandard: Int, fullRange: Boolean,
    ): String

    private val lock = Any()
    private val available = ArrayDeque<HardwareBuffer>()
    private val releaseExecutor = Executors.newSingleThreadExecutor()
    private val presented = AtomicLong(0L)
    private val dropped = AtomicLong(0L)
    private val failed = AtomicLong(0L)
    private val released = AtomicLong(0L)
    private val usage = HardwareBuffer.USAGE_CPU_WRITE_OFTEN or
        HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE or HardwareBuffer.USAGE_COMPOSER_OVERLAY
    private val parent = surfaceView.surfaceControl
    private val layer: SurfaceControl
    private var poolWidth = 0
    private var poolHeight = 0
    private var generation = 0L
    private var poolAllocated = 0
    private var allocationFailure: String? = null
    private var inFlight = 0
    @Volatile private var closed = false
    @Volatile private var rawLandscapeOutput = false

    /** Test-only geometry mode: preserve source pixel dimensions and skip display rotation/scaling. */
    fun setRawLandscapeOutput(enabled: Boolean) {
        rawLandscapeOutput = enabled
    }

    init {
        check(Build.VERSION.SDK_INT >= 33) { "SurfaceControl.Transaction.setBuffer requires API 33" }
        check(surfaceView.isAttachedToWindow && parent.isValid) { "SurfaceView SurfaceControl is not attached" }
        check(nativeLoaded)
        layer = SurfaceControl.Builder()
            .setName("DroneGCS-TestLab-BufferVideo")
            .setFormat(PixelFormat.RGBA_8888)
            .setParent(parent)
            .build()
        SurfaceControl.Transaction().setLayer(layer, 1).setOpaque(layer, true).setVisibility(layer, true).apply()
    }

    fun submitFrame(frame: VideoFrame, rotation: Int, colorStandard: Int): String {
        val submitStartedNs = SystemClock.elapsedRealtimeNanos()
        if (closed || !layer.isValid) return "FAIL | buffer_renderer_closed"
        if (Build.VERSION.SDK_INT < 33) return "FAIL | requires_api_33"
        val rawMode = rawLandscapeOutput
        val effectiveRotation = if (rawMode) 0 else rotation
        val outputWidth = if (effectiveRotation == 90 || effectiveRotation == 270) frame.height else frame.width
        val outputHeight = if (effectiveRotation == 90 || effectiveRotation == 270) frame.width else frame.height
        if (outputWidth <= 0 || outputHeight <= 0) return "FAIL | invalid_frame_dimensions"
        val buffer = acquire(outputWidth, outputHeight)
            ?: run {
                val allocationError = synchronized(lock) { allocationFailure }
                if (allocationError != null) {
                    failed.incrementAndGet()
                    return "FAIL | buffer_allocation:$allocationError"
                }
                dropped.incrementAndGet()
                return "DROPPED | reason=buffer_pool_exhausted;pool=3;inFlightReleasePending"
            }
        try {
            val planes = frame.planes
            val format = when (frame.pixelFormat) {
                VideoPixelFormat.YUYV -> FORMAT_YUYV
                VideoPixelFormat.YUV_420_888 -> FORMAT_YUV420
                else -> {
                    returnBuffer(buffer)
                    return "FAIL | unsupported_pixel_format"
                }
            }
            if ((format == FORMAT_YUYV && planes.size != 1) ||
                (format == FORMAT_YUV420 && planes.size != 3)) {
                returnBuffer(buffer)
                return "FAIL | invalid_plane_count;format=${frame.pixelFormat};planes=${planes.size}"
            }
            val y = planes[0]
            val u = if (format == FORMAT_YUV420) planes[1] else null
            val v = if (format == FORMAT_YUV420) planes[2] else null
            val conversionStartedNs = SystemClock.elapsedRealtimeNanos()
            val conversion = nativeConvertHardwareBuffer(
                buffer,
                y.buffer, y.buffer.position(), y.buffer.limit(), y.rowStride, y.pixelStride,
                u?.buffer, u?.buffer?.position() ?: 0, u?.buffer?.limit() ?: 0,
                u?.rowStride ?: 0, u?.pixelStride ?: 0,
                v?.buffer, v?.buffer?.position() ?: 0, v?.buffer?.limit() ?: 0,
                v?.rowStride ?: 0, v?.pixelStride ?: 0,
                format, frame.width, frame.height, effectiveRotation, colorStandard, frame.fullRange,
            )
            val conversionCompletedNs = SystemClock.elapsedRealtimeNanos()
            if (!conversion.startsWith("CONVERTED")) {
                failed.incrementAndGet()
                returnBuffer(buffer)
                return "$conversion;convert_ms=${(conversionCompletedNs - conversionStartedNs).coerceAtLeast(0L) / 1_000_000.0}"
            }

            val viewportWidth = surfaceView.width.coerceAtLeast(1)
            val viewportHeight = surfaceView.height.coerceAtLeast(1)
            val scale = if (rawMode) 1f else max(viewportWidth.toFloat() / outputWidth, viewportHeight.toFloat() / outputHeight)
            val scaledWidth = outputWidth * scale
            val scaledHeight = outputHeight * scale
            val x = (viewportWidth - scaledWidth) * 0.5f
            val yPosition = (viewportHeight - scaledHeight) * 0.5f
            val callbackGeneration = synchronized(lock) { generation }
            synchronized(lock) { inFlight++ }
            val callback = Consumer<SyncFence> { fence ->
                releaseExecutor.execute {
                    var safe = false
                    try { safe = fence?.awaitForever() ?: true } catch (_: Throwable) { safe = false }
                    finally {
                        runCatching { fence?.close() }
                        released.incrementAndGet()
                        synchronized(lock) {
                            inFlight = (inFlight - 1).coerceAtLeast(0)
                            if (safe && !closed && callbackGeneration == generation) {
                                available.addLast(buffer)
                            } else {
                                runCatching { buffer.close() }
                                if (callbackGeneration == generation) poolAllocated = (poolAllocated - 1).coerceAtLeast(0)
                            }
                            if (closed && inFlight == 0) releaseExecutor.shutdown()
                        }
                    }
                }
            }
            val submitStartedNs = SystemClock.elapsedRealtimeNanos()
            try {
                SurfaceControl.Transaction()
                    .setPosition(layer, x, yPosition)
                    .setScale(layer, scale, scale)
                    .setBuffer(layer, buffer, null, callback)
                    .apply()
            } catch (error: Throwable) {
                synchronized(lock) { inFlight = (inFlight - 1).coerceAtLeast(0) }
                returnBuffer(buffer)
                failed.incrementAndGet()
                return "FAIL | SurfaceControl_submit:${error.javaClass.simpleName}:${error.message}"
            }

            val submitCompletedNs = SystemClock.elapsedRealtimeNanos()
            val count = presented.incrementAndGet()
            val convertMs = (conversionCompletedNs - conversionStartedNs).coerceAtLeast(0L) / 1_000_000.0
            val submitMs = (submitCompletedNs - submitStartedNs).coerceAtLeast(0L) / 1_000_000.0
            val totalMs = (submitCompletedNs - submitStartedNs).coerceAtLeast(0L) / 1_000_000.0
            return "DISPLAY_SUBMITTED | source=${frame.width}x${frame.height};surfaceView=${viewportWidth}x${viewportHeight};" +
                "viewport=${scaledWidth}x${scaledHeight};viewport_origin=${x},${yPosition};" +
                "composed_display_rotation=${effectiveRotation};fit=${if (rawMode) "RAW_1_TO_1" else "CENTER_CROP"};raw_landscape=${rawMode};backend=SurfaceControl;buffer=RGBA_8888;" +
                "convert_ms=${"%.3f".format(java.util.Locale.US, convertMs)};submit_ms=${"%.3f".format(java.util.Locale.US, submitMs)};submit_call_ms=${"%.3f".format(java.util.Locale.US, totalMs)};" +
                "converted=${conversion};frames=${count};dropped=${dropped.get()};released=${released.get()}"
        } catch (error: Throwable) {
            failed.incrementAndGet()
            returnBuffer(buffer)
            return "FAIL | buffer_output_exception:${error.javaClass.simpleName}:${error.message}"
        }
    }

    private fun acquire(width: Int, height: Int): HardwareBuffer? = synchronized(lock) {
        if (closed) return@synchronized null
        if (poolWidth != width || poolHeight != height) {
            generation++
            while (available.isNotEmpty()) runCatching { available.removeFirst().close() }
            poolAllocated = 0
            allocationFailure = null
            poolWidth = width
            poolHeight = height
        }
        if (available.isEmpty() && poolAllocated < POOL_SIZE) {
            val supported = runCatching {
                HardwareBuffer.isSupported(width, height, HardwareBuffer.RGBA_8888, 1, usage)
            }.getOrDefault(false)
            if (!supported) {
                allocationFailure = "HardwareBuffer.isSupported=false;size=${width}x${height};usage=CPU_WRITE+GPU_SAMPLED+COMPOSER_OVERLAY"
                return@synchronized null
            }
            val created = runCatching {
                HardwareBuffer.create(width, height, HardwareBuffer.RGBA_8888, 1, usage)
            }.getOrElse {
                allocationFailure = "${it.javaClass.simpleName}:${it.message}"
                return@synchronized null
            }
            poolAllocated++
            allocationFailure = null
            available.addLast(created)
        }
        if (available.isEmpty()) null else available.removeFirst()
    }

    private fun returnBuffer(buffer: HardwareBuffer) {
        synchronized(lock) {
            if (closed) runCatching { buffer.close() } else available.addLast(buffer)
        }
    }

    fun diagnostics(): String =
        "backend=SurfaceControl;presented=${presented.get()};dropped=${dropped.get()};failed=${failed.get()};released=${released.get()};pool=3"

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            while (available.isNotEmpty()) runCatching { available.removeFirst().close() }
            poolAllocated = 0
        }
        runCatching { SurfaceControl.Transaction().setBuffer(layer, null, null).setVisibility(layer, false).reparent(layer, null).apply() }
        runCatching { layer.release() }
        synchronized(lock) { if (inFlight == 0) releaseExecutor.shutdown() }
    }
}
