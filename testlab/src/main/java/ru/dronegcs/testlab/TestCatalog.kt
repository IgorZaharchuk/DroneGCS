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
        LabTest("jni-load", "JNI", "Load the shared native preprocessing implementation") { _, _ ->
            if (NativeYoloScoreReducer.available && NativeYuvPreprocessor.available) TestOutcome(TestStatus.PASS, "Native preprocessing and score reducer loaded")
            else TestOutcome(TestStatus.FAIL, "Native preprocessing library unavailable")
        },
        LabTest("vulkan-runtime", "Vulkan", "Check persistent Vulkan compute capability") { _, _ ->
            val info = VulkanYuvPreprocessor.deviceInfo()
            if (info.startsWith("READY | ")) TestOutcome(TestStatus.PASS, info) else TestOutcome(TestStatus.FAIL, info)
        },

        LabTest("ahwb-htp-input", "Vulkan / HTP", "Qualify LiteRT HTP input backed by Android Hardware Buffer") { context, _ ->
            val model = File(context.cacheDir, "yolo11n-960-ahwb-qualification.tflite")
            try {
                if (!model.isFile || model.length() == 0L) {
                    context.assets.open("yolo11n-960.tflite").use { input ->
                        model.outputStream().use { output -> input.copyTo(output) }
                    }
                }
                val report = VulkanYuvPreprocessor.ahwbInputQualificationInfo(
                    model.absolutePath,
                    context.applicationInfo.nativeLibraryDir,
                    960,
                )
                val status = when {
                    report.startsWith("PASS | ") -> TestStatus.PASS
                    report.startsWith("UNSUPPORTED | ") -> TestStatus.SKIP
                    else -> TestStatus.FAIL
                }
                TestOutcome(status, report)
            } catch (error: Throwable) {
                TestOutcome(TestStatus.FAIL, "AHWB qualification failed: ${error.javaClass.simpleName}: ${error.message}")
            }
        },
        LabTest("full-video-detection", "End-to-end AI", "Persistent 960x960 Vulkan → Qualcomm HTP → YOLO decode/NMS on demo frames") { context, shouldStop ->
            VirtualVideoPipelineTest.run(context, shouldStop)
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
