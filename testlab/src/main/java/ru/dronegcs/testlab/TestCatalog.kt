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
            "Same 960 frames: per-frame YOLO11n vs YOLO26n object differences, class totals and CSV export; FP32 HTP BURST/VTCM MAX",
        ) { context, shouldStop ->
            Yolo26ComparisonBenchmark.run(context, shouldStop)
        },
        LabTest(
            "ultralytics-tracker-jni-smoke",
            "AI tracking research",
            "Load the Test Lab-only arm64 Rust tracker through JNI and exercise create, update, reset and destroy",
        ) { _, shouldStop ->
            if (shouldStop()) {
                TestOutcome(TestStatus.SKIP, "Cancelled before native tracker smoke test")
            } else {
                runCatching {
                    UltralyticsTrackerSession().use { tracker ->
                        check(tracker.update(1_000_000_000L, 640, 480, emptyList(), FloatArray(0)).isEmpty())
                        tracker.reset()
                        check(tracker.update(1_033_333_333L, 640, 480, emptyList(), FloatArray(0)).isEmpty())
                    }
                }.fold(
                    onSuccess = { TestOutcome(TestStatus.PASS, "JNI tracker create/update/reset/destroy passed") },
                    onFailure = { TestOutcome(TestStatus.FAIL, "JNI tracker smoke failed: ${it.message ?: it.javaClass.simpleName}") },
                )
            }
        },
        LabTest(
            "ultralytics-p3-htp-audit",
            "AI tracking research",
            "YOLO11n/YOLO26n detector-native P3 outputs on HTP FastRPC; sampled descriptors, lock/readback and latency",
        ) { context, shouldStop ->
            UltralyticsP3HtpAudit.run(context, shouldStop)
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
