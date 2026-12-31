package ru.dronegcs.testlab

import android.content.Context
import android.hardware.HardwareBuffer
import android.os.Build
import java.util.Locale

/**
 * Test-Lab-only capability probe. This checks public HardwareBuffer allocation
 * support; it deliberately does not claim that SurfaceFlinger selected HWC DEVICE.
 */
object HwcOutputDiagnostics {
    private data class FormatCase(val name: String, val format: Int)

    fun run(context: Context): String {
        val formats = buildList {
            add(FormatCase("RGBA_8888", HardwareBuffer.RGBA_8888))
            add(FormatCase("RGBX_8888", HardwareBuffer.RGBX_8888))
            if (Build.VERSION.SDK_INT >= 30) {\n                add(FormatCase("YCBCR_420_888", HardwareBuffer.YCBCR_420_888))\n            }
            if (Build.VERSION.SDK_INT >= 33) {
                add(FormatCase("YCBCR_P010", HardwareBuffer.YCBCR_P010))
            }
            if (Build.VERSION.SDK_INT >= 33) {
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
        lines += "LIMITATION | HardwareBuffer support/allocation does not prove HWC DEVICE composition; no SurfaceControl layer submitted by this probe."
        lines += "LIMITATION | Java HardwareBuffer API does not expose the vendor allocation stride; collect SurfaceFlinger/Perfetto evidence on-device."
        lines += "DISPLAY | ${context.resources.displayMetrics.widthPixels}x${context.resources.displayMetrics.heightPixels};density=${String.format(Locale.US, "%.2f", context.resources.displayMetrics.density)}"
        return lines.joinToString("\\n")
    }

    fun captureInstructions(): String = """
        # SurfaceFlinger layer inventory
        adb shell dumpsys SurfaceFlinger --list
        adb shell dumpsys SurfaceFlinger > surfaceflinger.txt

        # Perfetto: record a system trace from the Perfetto UI on the phone.
        # Enable SurfaceFlinger, FrameTimeline, GPU, and scheduling/frequency tracks.
        # Save the trace and attach it with the Test Lab ZIP.

        # Repeat separately on the Fold 7 cover display and inner display.
        # Keep the same 1920x1080 UVC source, scene, UI overlays, capture cadence,
        # AI workload, and thermal starting point for each A/B run.

        # Acceptance: find the named HWC diagnostic layer and verify DEVICE rather
        # than CLIENT/MIXED composition. A successful allocation is not acceptance.
    """.trimIndent()
}
