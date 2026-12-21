package ru.dronegcs.testlab

import android.content.Context
import android.hardware.HardwareBuffer
import android.media.MediaCodecList
import android.os.Build
import android.os.SystemClock
import ru.dronegcs.ai.preprocess.VulkanYuvPreprocessor
import java.util.Locale

/**
 * Read-only device capability inventory. This test never changes the active
 * camera, Vulkan runtime configuration, HTP session, or production pipeline.
 *
 * SUPPORTED means an API/driver advertises a capability. It does not mean
 * that a CameraX HardwareBuffer was imported or that a frame was processed.
 */
internal object DeviceHardwareQualification {
    fun run(context: Context): TestOutcome {
        val startedAt = SystemClock.elapsedRealtime()
        val report = buildString {
            appendLine("deviceHardwareQualificationSchema=1")
            appendLine("device=${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine("android=${Build.VERSION.RELEASE} API ${Build.VERSION.SDK_INT}")
            appendLine("abis=${Build.SUPPORTED_ABIS.joinToString()}")
            appendLine("classification=read-only capability inventory; no production path modified")
            appendLine()
            appendLine("[MEDIA_CODECS]")
            append(codecReport())
            appendLine()
            appendLine("[VULKAN]")
            appendLine(VulkanYuvPreprocessor.deviceInfo())
            appendLine()
            appendLine("[ANDROID_HARDWARE_BUFFER]")
            append(hardwareBufferReport())
            appendLine()
            appendLine("[QUALIFICATION_LIMITS]")
            appendLine("cameraHardwareBufferImport=NOT_TESTED")
            appendLine("vulkanExternalMemoryImport=NOT_TESTED_BY_THIS_TEST")
            appendLine("cameraFrameExecution=NOT_TESTED")
            appendLine("htpFastRpc=NOT_TESTED")
            appendLine("rootCorePrivilegedTelemetry=collected_separately_in_telemetry.jsonl")
            appendLine("elapsedMs=${SystemClock.elapsedRealtime() - startedAt}")
        }
        return TestOutcome(TestStatus.PASS, report)
    }

    private fun codecReport(): String = buildString {
        val codecs = runCatching { MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos }
            .getOrElse {
                appendLine("codecInventory=ERROR:${it.javaClass.simpleName}:${it.message}")
                return@buildString
            }
        var decoderCount = 0
        codecs.filterNot { it.isEncoder }.forEach { codec ->
            val videoTypes = codec.supportedTypes
                .filter { it.startsWith("video/", ignoreCase = true) }
                .sorted()
            if (videoTypes.isEmpty()) return@forEach
            decoderCount++
            appendLine("codec=${codec.name}; hardware=${safeFlag { codec.isHardwareAccelerated }}; " +
                "software=${safeFlag { codec.isSoftwareOnly }}; vendor=${safeFlag { codec.isVendor }}; " +
                "types=${videoTypes.joinToString(",")}")
            videoTypes.forEach typeLoop@{ mime ->
                val caps = runCatching { codec.getCapabilitiesForType(mime).videoCapabilities }.getOrNull()
                    ?: return@typeLoop
                val supports1080p60 = runCatching { caps.areSizeAndRateSupported(1920, 1080, 60.0) }
                    .getOrDefault(false)
                val supports1080p30 = runCatching { caps.areSizeAndRateSupported(1920, 1080, 30.0) }
                    .getOrDefault(false)
                appendLine("  type=$mime; width=${caps.supportedWidths}; height=${caps.supportedHeights}; " +
                    "1080p30=$supports1080p30; 1080p60=$supports1080p60; " +
                    "bitrate=${caps.bitrateRange}")
            }
        }
        appendLine("videoDecoderCount=$decoderCount")
        appendLine("note=codec capability declarations do not prove a specific USB camera format is negotiated or hardware-decoded")
    }

    private fun hardwareBufferReport(): String = buildString {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            appendLine("status=UNSUPPORTED; requires API 29+")
            return@buildString
        }
        val usage = HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE
        val formats = listOf(
            "RGBA_8888" to HardwareBuffer.RGBA_8888,
            "RGBX_8888" to HardwareBuffer.RGBX_8888,
            "Y8Cb8Cr8_420" to HardwareBuffer.Y8Cb8Cr8_420,
        )
        formats.forEach { (name, format) ->
            val supported = runCatching {
                HardwareBuffer.isSupported(1920, 1080, format, usage)
            }.getOrDefault(false)
            appendLine("format=$name; size=1920x1080; usage=GPU_SAMPLED_IMAGE; supported=$supported")
        }
        appendLine("status=SUPPORTED means Android reports an allocatable buffer configuration only")
        appendLine("cameraUsageCompatibility=NOT_PROVEN")
        appendLine("vulkanImport=NOT_PROVEN")
    }

    private inline fun safeFlag(read: () -> Boolean): String =
        runCatching { read().toString().lowercase(Locale.US) }.getOrDefault("unknown")
}
