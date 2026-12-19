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
            "ultralytics-tracker-native-input",
            "AI tracking research",
            "Non-empty JNI detections plus row-aligned 256-value P3 descriptors; verify stable track IDs and reject malformed descriptor lengths",
        ) { _, shouldStop ->
            if (shouldStop()) {
                TestOutcome(TestStatus.SKIP, "Cancelled before native tracker input test")
            } else {
                runCatching {
                    fun detection(left: Float, top: Float, right: Float, bottom: Float) =
                        ru.dronegcs.ai.core.Detection(
                            classId = 2,
                            label = "car",
                            confidence = 0.96f,
                            box = ru.dronegcs.ai.core.NormalizedBox(
                                left = left / 640f,
                                top = top / 480f,
                                right = right / 640f,
                                bottom = bottom / 480f,
                            ),
                        )

                    fun descriptors(): FloatArray {
                        val values = FloatArray(2 * 256)
                        for (point in 0 until 4) {
                            values[point * 64] = 1f
                            values[256 + point * 64 + 4] = 1f
                        }
                        return values
                    }

                    UltralyticsTrackerSession().use { tracker ->
                        val first = tracker.update(
                            2_000_000_000L,
                            640,
                            480,
                            listOf(
                                detection(100f, 100f, 150f, 200f),
                                detection(300f, 180f, 360f, 280f),
                            ),
                            descriptors(),
                        )
                        check(first.size == 2) { "Expected two tracked detections on first frame, got ${first.size}" }
                        val firstIds = first.associate { it.detectionIndex to it.trackId }
                        check(firstIds.keys == setOf(0, 1)) { "Unexpected first-frame detection indices: ${firstIds.keys}" }
                        check(firstIds.values.all { it > 0L } && firstIds.values.toSet().size == 2) {
                            "Tracker did not assign two distinct positive IDs: $firstIds"
                        }

                        val second = tracker.update(
                            2_033_333_333L,
                            640,
                            480,
                            listOf(
                                detection(104f, 100f, 154f, 200f),
                                detection(304f, 180f, 364f, 280f),
                            ),
                            descriptors(),
                        )
                        val secondIds = second.associate { it.detectionIndex to it.trackId }
                        check(secondIds.keys == setOf(0, 1)) {
                            "Expected both detections on second frame, got indices=${secondIds.keys}, ids=$secondIds"
                        }
                        check(secondIds == firstIds) { "Track IDs changed between adjacent frames: first=$firstIds second=$secondIds" }

                        val malformedRejected = runCatching {
                            tracker.update(
                                2_066_666_666L,
                                640,
                                480,
                                listOf(detection(108f, 100f, 158f, 200f)),
                                FloatArray(255),
                            )
                        }.isFailure
                        check(malformedRejected) { "Malformed 255-value descriptor row was not rejected" }

                        tracker.reset()
                        check(
                            tracker.update(
                                3_000_000_000L,
                                640,
                                480,
                                emptyList(),
                                FloatArray(0),
                            ).isEmpty()
                        )
                        "firstIds=$firstIds; secondIds=$secondIds; malformedP3=rejected; reset=passed"
                    }
                }.fold(
                    onSuccess = { TestOutcome(TestStatus.PASS, "JNI non-empty detections/P3 and stable IDs passed; $it") },
                    onFailure = { TestOutcome(TestStatus.FAIL, "JNI native-input test failed: ${it.message ?: it.javaClass.simpleName}") },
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
