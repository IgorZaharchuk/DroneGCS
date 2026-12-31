package ru.dronegcs.testlab

import android.app.Activity
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.hardware.HardwareBuffer
import android.hardware.SyncFence
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.SystemClock
import android.view.SurfaceControl
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.function.Consumer

/**
 * Test-Lab-only capability and SurfaceControl probe.
 *
 * A successful buffer allocation or submission does not prove HWC DEVICE
 * composition. The actual composition type must be read from SurfaceFlinger
 * / Perfetto on the target device.
 */
object HwcOutputDiagnostics {
    private data class FormatCase(val name: String, val format: Int)

    fun run(context: Activity): String {
        val formats = buildList {
            add(FormatCase("RGBA_8888", HardwareBuffer.RGBA_8888))
            add(FormatCase("RGBX_8888", HardwareBuffer.RGBX_8888))
            if (Build.VERSION.SDK_INT >= 30) {
                add(FormatCase("YCBCR_420_888", HardwareBuffer.YCBCR_420_888))
            }
            if (Build.VERSION.SDK_INT >= 33) {
                add(FormatCase("YCBCR_P010", HardwareBuffer.YCBCR_P010))
                add(FormatCase("YCBCR_P210", HardwareBuffer.YCBCR_P210))
            }
        }
        val overlayUsage = HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE or
            HardwareBuffer.USAGE_COMPOSER_OVERLAY
        val cpuWritableUsage = overlayUsage or HardwareBuffer.USAGE_CPU_WRITE_OFTEN
        val dimensions = listOf(1920 to 1080, 1280 to 720)
        val lines = mutableListOf<String>()
        lines += "HWC_BUFFER_PROBE | api=${Build.VERSION.SDK_INT};device=${Build.MANUFACTURER} ${Build.MODEL};publicApiOnly=true"
        for ((width, height) in dimensions) {
            for (format in formats) {
                for ((usageName, usage) in listOf(
                    "GPU_SAMPLED+COMPOSER_OVERLAY" to overlayUsage,
                    "GPU_SAMPLED+COMPOSER_OVERLAY+CPU_WRITE_OFTEN" to cpuWritableUsage,
                )) {
                    val supported = runCatching {
                        HardwareBuffer.isSupported(width, height, format.format, 1, usage)
                    }.getOrElse { false }
                    var allocation = "not-attempted"
                    var actual = "n/a"
                    if (supported) {
                        allocation = runCatching {
                            HardwareBuffer.create(width, height, format.format, 1, usage).use { buffer ->
                                actual = "format=${buffer.format};width=${buffer.width};height=${buffer.height};layers=${buffer.layers};usage=0x${java.lang.Long.toHexString(buffer.usage)}"
                                "success"
                            }
                        }.getOrElse { "failed:${it.javaClass.simpleName}:${it.message}" }
                    }
                    lines += "CASE | size=${width}x${height};format=${format.name};usage=${usageName};isSupported=${supported};allocation=${allocation};actual=${actual}"
                }
            }
        }
        lines += "LIMITATION | HardwareBuffer support/allocation does not prove HWC DEVICE composition."
        lines += "LIMITATION | Java HardwareBuffer API does not expose vendor allocation stride; collect SurfaceFlinger/Perfetto evidence."
        lines += "DISPLAY | ${context.resources.displayMetrics.widthPixels}x${context.resources.displayMetrics.heightPixels};density=${String.format(Locale.US, "%.2f", context.resources.displayMetrics.density)}"
        return lines.joinToString("\n")
    }

    /**
     * Submit one CPU-painted RGBA test frame to an isolated child SurfaceControl.
     * API 33's release callback is used; the Image is retained until its release
     * fence signals. If release is delayed, the callback retains the resources
     * rather than freeing a buffer still owned by the compositor.
     */
    fun runSurfaceControlSubmission(activity: Activity): String {
        if (Build.VERSION.SDK_INT < 33) {
            return "HWC_SURFACECONTROL_PROBE | unsupported;requiresApi=33;api=${Build.VERSION.SDK_INT}"
        }
        val decor = activity.window.decorView
        if (!decor.isAttachedToWindow) {
            return "HWC_SURFACECONTROL_PROBE | failed;reason=decorView-not-attached"
        }

        val width = 640
        val height = 360
        val usage = HardwareBuffer.USAGE_CPU_WRITE_OFTEN or
            HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE or
            HardwareBuffer.USAGE_COMPOSER_OVERLAY
        val layerName = "DroneGCS-HWC-Probe-${SystemClock.elapsedRealtime()}"
        var reader: ImageReader? = null
        var image: Image? = null
        var child: SurfaceControl? = null
        var submitted = false
        val releaseDone = CountDownLatch(1)
        val releaseState = AtomicReference("pending")
        val callbackStarted = AtomicBoolean(false)

        try {
            val parent = decor.rootSurfaceControl
                ?: return "HWC_SURFACECONTROL_PROBE | failed;reason=rootSurfaceControl-null"
            val activeReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2, usage)
            reader = activeReader
            val producerSurface = activeReader.surface
            val canvas: Canvas = producerSurface.lockCanvas(null)
            try {
                val paint = Paint(Paint.ANTI_ALIAS_FLAG)
                canvas.drawColor(0xFF202830.toInt())
                paint.color = 0xFFE53935.toInt()
                canvas.drawRect(0f, 0f, width / 2f, height / 2f, paint)
                paint.color = 0xFF43A047.toInt()
                canvas.drawRect(width / 2f, 0f, width.toFloat(), height / 2f, paint)
                paint.color = 0xFF1E88E5.toInt()
                canvas.drawRect(0f, height / 2f, width / 2f, height.toFloat(), paint)
                paint.color = 0xFFFFC107.toInt()
                canvas.drawRect(width / 2f, height / 2f, width.toFloat(), height.toFloat(), paint)
                paint.color = 0xFFFFFFFF.toInt()
                paint.textSize = 26f
                canvas.drawText("DroneGCS HWC probe", 18f, height / 2f + 18f, paint)
            } finally {
                producerSurface.unlockCanvasAndPost(canvas)
            }

            val deadline = SystemClock.elapsedRealtime() + 1500L
            while (image == null && SystemClock.elapsedRealtime() < deadline) {
                image = activeReader.acquireLatestImage()
                if (image == null) SystemClock.sleep(10L)
            }
            val submittedImage = image
                ?: error("ImageReader did not produce a frame")
            val buffer = submittedImage.hardwareBuffer
                ?: error("Image.hardwareBuffer unavailable")
            val probeLayer = SurfaceControl.Builder()
                .setName(layerName)
                .setParent(parent)
                .setFormat(PixelFormat.RGBA_8888)
                .build()
            child = probeLayer

            val retainedImage = submittedImage
            val retainedReader = activeReader
            val releaseCallback = Consumer<SyncFence> { fence ->
                if (callbackStarted.compareAndSet(false, true)) {
                    Thread({
                        try {
                            val signaled = fence?.let { it.awaitForever() } ?: true
                            releaseState.set(if (signaled) "released-and-fence-signaled" else "release-fence-error")
                        } catch (error: Throwable) {
                            releaseState.set("release-fence-error:${error.javaClass.simpleName}:${error.message}")
                        } finally {
                            runCatching { fence?.close() }
                            runCatching { retainedImage.close() }
                            runCatching { retainedReader.close() }
                            releaseDone.countDown()
                        }
                    }, "DroneGCS-HWC-release-fence").start()
                } else {
                    runCatching { fence?.close() }
                }
            }

            SurfaceControl.Transaction()
                .setLayer(probeLayer, 10_000)
                .setPosition(probeLayer, 16f, 120f)
                .show(probeLayer)
                .setBuffer(probeLayer, buffer, null, releaseCallback)
                .apply()
            submitted = true
            SystemClock.sleep(1500L)

            // Replacing the buffer with null asks SurfaceFlinger to release the
            // submitted buffer. Reuse/close is still gated by the release callback.
            SurfaceControl.Transaction().setBuffer(probeLayer, null, null).apply()
            val callbackArrived = releaseDone.await(8L, TimeUnit.SECONDS)
            SurfaceControl.Transaction().remove(probeLayer).apply()
            probeLayer.release()
            child = null

            return buildString {
                append("HWC_SURFACECONTROL_PROBE | ")
                append("layer=$layerName;api=${Build.VERSION.SDK_INT};")
                append("buffer=${width}x${height}/RGBA_8888;usage=CPU_WRITE_OFTEN+GPU_SAMPLED_IMAGE+COMPOSER_OVERLAY;")
                append("submitted=yes;releaseCallback=${if (callbackArrived) "received" else "timeout"};")
                append("releaseState=${releaseState.get()};")
                append("composition=not-readable-from-app-api;inspect=SurfaceFlinger+Perfetto")
            }
        } catch (error: Throwable) {
            return "HWC_SURFACECONTROL_PROBE | failed;layer=$layerName;submitted=$submitted;error=${error.javaClass.simpleName}:${error.message}"
        } finally {
            // Before submission, the producer still owns the Image and can close it.
            // After submission, only the release callback may close it.
            if (!submitted) {
                runCatching { image?.close() }
                runCatching { reader?.close() }
            }
            child?.let { runCatching { SurfaceControl.Transaction().remove(it).apply() }; runCatching { it.release() } }
        }
    }

    fun captureInstructions(): String = """
        # SurfaceFlinger layer inventory
        adb shell dumpsys SurfaceFlinger --list
        adb shell dumpsys SurfaceFlinger > surfaceflinger.txt

        # Find the exact layer name reported by HWC_SURFACECONTROL_PROBE.
        # Inspect its composition type (DEVICE vs CLIENT/MIXED), format, crop,
        # transform, z-order, and any reported buffer/plane details.

        # Perfetto: record a system trace from the Perfetto UI on the phone.
        # Enable SurfaceFlinger, FrameTimeline, GPU, HWC and scheduling/frequency tracks.
        # Save the trace and attach it with the Test Lab ZIP.

        # Repeat separately on the Fold 7 cover display and inner display.
        # Keep the same 1920x1080 UVC source, scene, UI overlays, capture cadence,
        # AI workload, and thermal starting point for each A/B run.

        # A successful allocation/submission is not acceptance. Only actual DEVICE
        # composition on the diagnostic layer demonstrates HWC offload.
    """.trimIndent()
}
