package ru.dronegcs.testlab

import android.content.Context
import android.os.Build
import android.os.PowerManager
import ru.dronegcs.ai.preprocess.NativeYoloScoreReducer
import java.io.File
import java.security.MessageDigest
import kotlin.system.measureNanoTime

internal enum class TestStatus { PASS, FAIL, SKIP }

internal data class TestOutcome(
    val status: TestStatus,
    val details: String,
)

internal data class LabTest(
    val id: String,
    val category: String,
    val description: String,
    val run: (Context, () -> Boolean) -> TestOutcome,
)

internal object TestCatalog {
    val tests: List<LabTest> = listOf(
        LabTest("device", "Device", "Android, SoC ABI, thermal state and native library fingerprint") { context, _ ->
            val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            val thermal = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) power.currentThermalStatus else -1
            val nativeFile = File(context.applicationInfo.nativeLibraryDir, "libdronegcs_yuv_preprocess.so")
            val digest = if (nativeFile.isFile) sha256(nativeFile) else "not found"
            TestOutcome(
                TestStatus.PASS,
                "device=${Build.MANUFACTURER} ${Build.MODEL}; android=${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}); " +
                    "abis=${Build.SUPPORTED_ABIS.joinToString()}; cores=${Runtime.getRuntime().availableProcessors()}; " +
                    "thermal=${thermalLabel(thermal)}; nativeLib=${nativeFile.exists()}; sha256=$digest"
            )
        },
        LabTest("jni-load", "JNI / NEON", "Load the production preprocessing library") { _, _ ->
            if (NativeYoloScoreReducer.available) {
                TestOutcome(TestStatus.PASS, "NativeYoloScoreReducer.available=true")
            } else {
                TestOutcome(TestStatus.FAIL, "Native preprocessing library failed to load")
            }
        },
        LabTest("jni-parity", "JNI / NEON", "Compare native reducer with Kotlin reference, including NaN/Inf and ties") { _, _ ->
            if (!NativeYoloScoreReducer.available) return@LabTest TestOutcome(TestStatus.SKIP, "Native library unavailable")
            val candidates = 7
            val classes = 3
            val tensor = FloatArray((classes + 4) * candidates)
            val scores = arrayOf(
                floatArrayOf(0.1f, 0.25f, Float.NaN, 0.8f, 1.5f, -0.5f, 0.1f),
                floatArrayOf(0.2f, 0.1f, Float.POSITIVE_INFINITY, 0.8f, 0.1f, -0.2f, 0.7f),
                floatArrayOf(0f, 0f, Float.NEGATIVE_INFINITY, 0.1f, 0.2f, -0.1f, 0.2f),
            )
            scores.forEachIndexed { classIndex, plane ->
                plane.forEachIndexed { candidate, score -> tensor[(4 + classIndex) * candidates + candidate] = score }
            }
            val expected = reference(tensor, candidates, classes, 0.25f)
            val indices = IntArray(candidates) { -1 }
            val bestClasses = IntArray(candidates) { -1 }
            val confidences = FloatArray(candidates)
            val count = NativeYoloScoreReducer.reduceChannelsFirst(
                tensor, candidates, classes, 0.25f, indices, bestClasses, confidences
            )
            if (count != expected.size || expected.indices.any {
                    indices[it] != expected[it].first ||
                        bestClasses[it] != expected[it].second ||
                        kotlin.math.abs(confidences[it] - expected[it].third) > 1e-6f
                }) {
                TestOutcome(TestStatus.FAIL, "Parity mismatch: nativeCount=$count expected=${expected.size}")
            } else {
                TestOutcome(TestStatus.PASS, "7 candidates incl. scalar tail; indices=${expected.map { it.first }}; classes=${expected.map { it.second }}")
            }
        },
        LabTest("jni-repeat", "Stability", "Repeat JNI calls and validate invalid-threshold handling (100 iterations)") { context, shouldStop ->
            if (!NativeYoloScoreReducer.available) return@LabTest TestOutcome(TestStatus.SKIP, "Native library unavailable")
            if (isThermalRestricted(context)) return@LabTest TestOutcome(TestStatus.SKIP, "Thermal status is SEVERE or higher; repeated test not started")
            val tensor = FloatArray(7 * 7)
            for (i in 0 until 3) for (j in 0 until 7) tensor[(4 + i) * 7 + j] = ((i + j) % 10) / 10f
            val indices = IntArray(7)
            val classes = IntArray(7)
            val confidences = FloatArray(7)
            repeat(100) {
                if (shouldStop()) return@LabTest TestOutcome(TestStatus.SKIP, "Stopped by user after $it iterations")
                val count = NativeYoloScoreReducer.reduceChannelsFirst(tensor, 7, 3, 0.25f, indices, classes, confidences)
                if (count < 0) return@LabTest TestOutcome(TestStatus.FAIL, "Native call returned $count at iteration $it")
            }
            val invalid = NativeYoloScoreReducer.reduceChannelsFirst(
                tensor, 7, 3, Float.NaN, indices, classes, confidences
            )
            if (invalid != -1) TestOutcome(TestStatus.FAIL, "NaN threshold returned $invalid, expected -1")
            else TestOutcome(TestStatus.PASS, "100 repeated JNI calls + NaN threshold guard passed")
        },
        LabTest("large-shape", "Performance", "YOLO11n [1,84,8400] reducer smoke test; bounded to 5 runs") { context, shouldStop ->
            if (!NativeYoloScoreReducer.available) return@LabTest TestOutcome(TestStatus.SKIP, "Native library unavailable")
            if (isThermalRestricted(context)) return@LabTest TestOutcome(TestStatus.SKIP, "Thermal status is SEVERE or higher; performance test not started")
            val candidates = 8400
            val classes = 80
            val tensor = FloatArray((classes + 4) * candidates)
            for (c in 0 until classes) {
                val offset = (4 + c) * candidates
                for (i in 0 until candidates) tensor[offset + i] = ((i + c) % 100) / 100f
            }
            val indices = IntArray(candidates)
            val bestClasses = IntArray(candidates)
            val confidences = FloatArray(candidates)
            var lastCount = 0
            val elapsed = measureNanoTime {
                repeat(5) {
                    if (shouldStop()) return@LabTest TestOutcome(TestStatus.SKIP, "Stopped by user")
                    lastCount = NativeYoloScoreReducer.reduceChannelsFirst(
                        tensor, candidates, classes, 0.25f, indices, bestClasses, confidences
                    )
                    if (lastCount < 0) return@LabTest TestOutcome(TestStatus.FAIL, "Native reducer returned $lastCount")
                }
            }
            TestOutcome(TestStatus.PASS, "shape=[1,84,8400]; runs=5; avg=${"%.3f".format(elapsed / 5.0 / 1_000_000.0)} ms; accepted=$lastCount")
        },
    )

    private fun isThermalRestricted(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        val power = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
        return power.currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE
    }

    private fun reference(
        tensor: FloatArray,
        candidateCount: Int,
        classCount: Int,
        threshold: Float,
    ): List<Triple<Int, Int, Float>> {
        val result = ArrayList<Triple<Int, Int, Float>>()
        for (candidate in 0 until candidateCount) {
            var best = Float.NEGATIVE_INFINITY
            var bestClass = -1
            for (classIndex in 0 until classCount) {
                val value = tensor[(4 + classIndex) * candidateCount + candidate]
                if (value.isFinite() && value > best) {
                    best = value
                    bestClass = classIndex
                }
            }
            if (bestClass >= 0 && best >= threshold) result += Triple(candidate, bestClass, best.coerceIn(0f, 1f))
        }
        return result
    }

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

    private fun thermalLabel(status: Int): String = when (status) {
        0 -> "NONE"
        1 -> "LIGHT"
        2 -> "MODERATE"
        3 -> "SEVERE"
        4 -> "CRITICAL"
        5 -> "EMERGENCY"
        6 -> "SHUTDOWN"
        else -> "UNKNOWN($status)"
    }
}