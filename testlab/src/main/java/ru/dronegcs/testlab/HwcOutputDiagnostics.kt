package ru.dronegcs.testlab

import android.app.Activity
import android.graphics.PixelFormat
import android.hardware.HardwareBuffer
import android.hardware.SyncFence
import android.os.Build
import android.os.SystemClock
import android.view.SurfaceControl
import java.util.Collections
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
    private val buffersAwaitingSafeRelease =
        Collections.synchronizedList(mutableListOf<HardwareBuffer>())

    private val nativeLibraryLoaded by lazy {
        System.loadLibrary("dronegcs_testlab_hwc")
        true
    }

    private data class FormatCase(val name: String, val format: Int)

    private external fun nativeFillHardwareBuffer(
        buffer: HardwareBuffer,
        width: Int,
        height: Int,
    ): String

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
        lines += "LIMITATION | Java HardwareBuffer API does not expose vendor allocation stride; the SurfaceControl probe reports NDK stride."
        lines += "DISPLAY | ${context.resources.displayMetrics.widthPixels}x${context.resources.displayMetrics.heightPixels};density=${String.format(Locale.US, "%.2f", context.resources.displayMetrics.density)}"
        return lines.joinToString("\n")
    }

    /**
     * Allocate an RGBA buffer with the exact composer/GPU/CPU-write usage,
     * fill it through public AHardwareBuffer_lock(), and submit it to a child
     * SurfaceControl. The CPU unlock fence is waited before submission. The
     * compositor release callback then gates closing the HardwareBuffer.
     */
    fun runSurfaceControlSubmission(activity: Activity, onLayerReady: (String) -> Unit = {}): String {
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
        var buffer: HardwareBuffer? = null
        var child: SurfaceControl? = null
        var submitted = false
        val releaseDone = CountDownLatch(1)
        val releaseState = AtomicReference("pending")
        val callbackStarted = AtomicBoolean(false)

        try {
            val parent = decor.rootSurfaceControl
                ?: return "HWC_SURFACECONTROL_PROBE | failed;reason=rootSurfaceControl-null"
            val supported = HardwareBuffer.isSupported(width, height, HardwareBuffer.RGBA_8888, 1, usage)
            if (!supported) {
                return "HWC_SURFACECONTROL_PROBE | unsupported-buffer-combination;size=${width}x${height};format=RGBA_8888;usage=CPU_WRITE_OFTEN+GPU_SAMPLED_IMAGE+COMPOSER_OVERLAY"
            }

            val allocatedBuffer = HardwareBuffer.create(width, height, HardwareBuffer.RGBA_8888, 1, usage)
            buffer = allocatedBuffer
            check(nativeLibraryLoaded) { "Test Lab HWC JNI library unavailable" }
            val fillReport = nativeFillHardwareBuffer(allocatedBuffer, width, height)
            if (!fillReport.startsWith("fill=RGBA8;")) error(fillReport)

            val probeLayer = SurfaceControl.Builder()
                .setName(layerName)
                .setFormat(PixelFormat.RGBA_8888)
                .build()
            child = probeLayer
            // AttachedSurfaceControl is not itself a SurfaceControl parent.
            // Use its public reparent transaction to attach the new child layer.
            checkNotNull(parent.buildReparentTransaction(probeLayer)) {
                "Unable to create SurfaceControl reparent transaction"
            }.apply()

            val releaseCallback = Consumer<SyncFence> { fence ->
                if (callbackStarted.compareAndSet(false, true)) {
                    Thread({
                        var safeToClose = false
                        try {
                            safeToClose = fence?.let { it.awaitForever() } ?: true
                            releaseState.set(if (safeToClose) "released-and-fence-signaled" else "release-fence-error-buffer-retained")
                        } catch (error: Throwable) {
                            releaseState.set("release-fence-error-buffer-retained:${error.javaClass.simpleName}:${error.message}")
                        } finally {
                            runCatching { fence?.close() }
                            if (safeToClose) {
                                runCatching { allocatedBuffer.close() }
                            } else {
                                // A failed wait is not permission to recycle the buffer.
                                buffersAwaitingSafeRelease.add(allocatedBuffer)
                            }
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
                .setVisibility(probeLayer, true)
                .setBuffer(probeLayer, allocatedBuffer, null, releaseCallback)
                .apply()
            submitted = true
            // Notify Test Lab while the layer is live so RootCore can capture SurfaceFlinger.
            onLayerReady(layerName)
            // Keep the layer visible throughout the privileged capture window.
            SystemClock.sleep(500L)

            // Replacing the buffer with null asks SurfaceFlinger to release it.
            // The release callback waits its fence before closing the buffer.
            SurfaceControl.Transaction().setBuffer(probeLayer, null, null).apply()
            val callbackArrived = releaseDone.await(8L, TimeUnit.SECONDS)
            SurfaceControl.Transaction().setVisibility(probeLayer, false).reparent(probeLayer, null).apply()
            probeLayer.release()
            child = null
            buffer = null

            return buildString {
                append("HWC_SURFACECONTROL_PROBE | ")
                append("layer=$layerName;api=${Build.VERSION.SDK_INT};")
                append("buffer=${width}x${height}/RGBA_8888;usage=CPU_WRITE_OFTEN+GPU_SAMPLED_IMAGE+COMPOSER_OVERLAY;")
                append("fill=$fillReport;submitted=yes;")
                append("releaseCallback=${if (callbackArrived) "received" else "timeout"};")
                append("releaseState=${releaseState.get()};")
                append("composition=not-readable-from-app-api;inspect=SurfaceFlinger+Perfetto")
            }
        } catch (error: Throwable) {
            return "HWC_SURFACECONTROL_PROBE | failed;layer=$layerName;submitted=$submitted;error=${error.javaClass.simpleName}:${error.message}"
        } finally {
            // After submission, only the release callback may close the buffer.
            if (!submitted) runCatching { buffer?.close() }
            child?.let { runCatching { SurfaceControl.Transaction().setVisibility(it, false).reparent(it, null).apply() }; runCatching { it.release() } }
        }
    }

    fun captureInstructions(): String = """
        Test Lab captures the complete, unfiltered read-only dumpsys SurfaceFlinger output
        through the existing RootCore/KernelSU privileged session while the generated
        DroneGCS probe layer is visible. The full dump is stored as surfaceflinger-dump.txt
        in the Test Lab ZIP; compressed transport is decoded before analysis.
        
        The analyzer checks the exact probe-layer rows and explicit per-layer composition
        fields. Results are DEVICE_COMPOSITION_CONFIRMED, CLIENT_COMPOSITION_CONFIRMED,
        MIXED_COMPOSITION, OTHER_COMPOSITION, or an explicit INCONCLUSIVE result.
        
        HardwareBuffer allocation and SurfaceControl submission alone do not prove
        DEVICE composition. For production video, repeat the capture while the actual
        1920x1080 production layer is active; the synthetic probe result is not production
        video evidence. Use the HWC button inside the active CameraAiTestActivity while
        the video is playing to capture its actual SurfaceView/SurfaceControl layer rows.
        Perfetto SurfaceFlinger/FrameTimeline/HWC tracks can add per-frame correlation
        when dumpsys does not expose a composition field.
    """.trimIndent()
}
