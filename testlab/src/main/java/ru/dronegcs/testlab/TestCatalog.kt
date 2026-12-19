package ru.dronegcs.testlab

import android.content.Context
import android.os.Build
import android.os.PowerManager
import java.io.File
import java.security.MessageDigest

internal enum class TestStatus { PASS, FAIL, SKIP }
internal data class TestOutcome(val status: TestStatus, val details: String)
internal data class LabTest(
    val id: String,
    val category: String,
    val description: String,
    val run: (Context, () -> Boolean) -> TestOutcome,
)

internal object TestCatalog {
    val tests: List<LabTest> = listOf(
        LabTest("device", "Device", "Device, ABI, thermal state and native library fingerprint") { context, _ ->
            val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            val thermal = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) power.currentThermalStatus else -1
            val nativeFile = File(context.applicationInfo.nativeLibraryDir, "libdronegcs_yuv_preprocess.so")
            val digest = if (nativeFile.isFile) sha256(nativeFile) else "not found"
            TestOutcome(
                TestStatus.PASS,
                "device=${Build.MANUFACTURER} ${Build.MODEL}; android=${Build.VERSION.RELEASE} API ${Build.VERSION.SDK_INT}; " +
                    "abis=${Build.SUPPORTED_ABIS.joinToString()}; cores=${Runtime.getRuntime().availableProcessors()}; " +
                    "thermal=${thermalLabel(thermal)}; nativeLib=${nativeFile.exists()}; sha256=$digest",
            )
        },
        LabTest("rootcore-capability-audit", "RootCore", "Read-only inventory of CPU, GPU, HTP, DMA-BUF, thermal and scheduler interfaces") { context, shouldStop ->
            if (shouldStop()) TestOutcome(TestStatus.SKIP, "Cancelled before RootCore audit")
            else RootCoreCapabilityAudit.run(context)
        },
        LabTest(
            "yolo11n-vs-yolo26n",
            "AI model comparison",
            "Same 960 measured frames: production YOLO11n vs YOLO26n FP32 HTP BURST/VTCM MAX, both FastRPC one-copy",
        ) { context, shouldStop ->
            Yolo26ComparisonBenchmark.run(context, shouldStop)
        },
        LabTest(
            "yolo11n-allocator-ab",
            "AI memory allocator",
            "Production-compatible LiteRT allocator (SDK-selected FastRPC/DMA-BUF) vs strict FastRPC; same YOLO11n FP32 960 frames",
        ) { context, shouldStop ->
            Yolo11nAllocatorBenchmark.run(context, shouldStop)
        },
        LabTest(
            "yolo26n-quantization",
            "AI quantization",
            "YOLO26n precision profiles plus INT8 class, size, confidence, geometry and temporal-loss diagnostics on held-out intersection video",
        ) { context, shouldStop ->
            Yolo26QuantizationBenchmark.run(context, shouldStop)
        },
    )

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(16 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun thermalLabel(status: Int) = when (status) {
        0 -> "NONE"; 1 -> "LIGHT"; 2 -> "MODERATE"; 3 -> "SEVERE"
        4 -> "CRITICAL"; 5 -> "EMERGENCY"; 6 -> "SHUTDOWN"
        else -> "UNKNOWN($status)"
    }
}
