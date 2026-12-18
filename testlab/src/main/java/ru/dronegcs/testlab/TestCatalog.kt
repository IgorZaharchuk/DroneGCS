package ru.dronegcs.testlab

import android.content.Context
import android.os.Build
import android.os.PowerManager
import ru.dronegcs.ai.preprocess.NativeYoloScoreReducer
import ru.dronegcs.ai.preprocess.NativeYuvPreprocessor
import ru.dronegcs.ai.preprocess.VulkanYuvPreprocessor
import java.io.File
import java.security.MessageDigest

internal enum class TestStatus { PASS, FAIL, SKIP }
internal data class TestOutcome(val status: TestStatus, val details: String)
internal data class LabTest(val id: String, val category: String, val description: String, val run: (Context, () -> Boolean) -> TestOutcome)

internal object TestCatalog {
    val tests: List<LabTest> = listOf(
        LabTest("device", "Device", "Device, ABI, thermal state and native library fingerprint") { context, _ ->
            val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            val thermal = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) power.currentThermalStatus else -1
            val nativeFile = File(context.applicationInfo.nativeLibraryDir, "libdronegcs_yuv_preprocess.so")
            val digest = if (nativeFile.isFile) sha256(nativeFile) else "not found"
            TestOutcome(TestStatus.PASS, "device=${Build.MANUFACTURER} ${Build.MODEL}; android=${Build.VERSION.RELEASE} API ${Build.VERSION.SDK_INT}; " +
                "abis=${Build.SUPPORTED_ABIS.joinToString()}; cores=${Runtime.getRuntime().availableProcessors()}; thermal=${thermalLabel(thermal)}; nativeLib=${nativeFile.exists()}; sha256=$digest")
        },
        LabTest("runtime-readiness", "Runtime", "Native preprocessing, score reducer and Vulkan compute readiness") { _, _ ->
            val nativeReady = NativeYoloScoreReducer.available && NativeYuvPreprocessor.available
            val vulkanInfo = VulkanYuvPreprocessor.deviceInfo()
            if (nativeReady) {
                TestOutcome(TestStatus.PASS, "nativePreprocess=READY; scoreReducer=READY; $vulkanInfo")
            } else {
                TestOutcome(TestStatus.FAIL, "nativePreprocess=${NativeYuvPreprocessor.available}; scoreReducer=${NativeYoloScoreReducer.available}; $vulkanInfo")
            }
        },

        LabTest("rootcore-capability-audit", "RootCore", "Read-only inventory of CPU, GPU, HTP, DMA-BUF, thermal and scheduler interfaces") { context, shouldStop ->
            if (shouldStop()) TestOutcome(TestStatus.SKIP, "Cancelled before RootCore audit")
            else RootCoreCapabilityAudit.run(context)
        },
        LabTest("reduced-copy-e2e", "End-to-end AI", "NV21 → Vulkan → one-copy HTP → YOLO decode/NMS") { context, shouldStop ->
            ReducedCopyE2eTest.run(context, shouldStop)
        },
        LabTest("ncnn-adreno-vulkan", "AI optimization", "Full YOLO11n FP32 inference on Adreno Vulkan versus production HTP BURST; strict no-CPU-fallback gate") { context, shouldStop ->
            NcnnVulkanBenchmark.run(context, shouldStop)
        },
        LabTest("htp-production-burst-vtcm", "AI optimization", "Compare BURST and VTCM-8 through production FastRPC one-copy with CPU/GPU/HTP and thermal telemetry") { context, shouldStop ->
            HtpTuningIsolatedRunner.run(context, shouldStop, mode = "production-fast-rpc")
        },
        LabTest("htp-tuning-matrix", "AI optimization", "Compare a compact HTP performance-mode matrix on identical video frames (FloatArray diagnostic path)") { context, shouldStop ->
            HtpTuningIsolatedRunner.run(context, shouldStop)
        },
        LabTest("model-resolution-matrix", "AI optimization", "Compare FP32/W8A16/W8A32 YOLO11n at 960/1280; 640 excluded by accuracy gate") { context, shouldStop ->
            ModelPrecisionBenchmark.run(context, shouldStop)
        },

    )

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(16 * 1024)
            while (true) { val read = input.read(buffer); if (read < 0) break; digest.update(buffer, 0, read) }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun thermalLabel(status: Int) = when (status) {
        0 -> "NONE"; 1 -> "LIGHT"; 2 -> "MODERATE"; 3 -> "SEVERE"
        4 -> "CRITICAL"; 5 -> "EMERGENCY"; 6 -> "SHUTDOWN"
        else -> "UNKNOWN($status)"
    }
}
