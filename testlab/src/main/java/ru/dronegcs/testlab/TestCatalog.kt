package ru.dronegcs.testlab

import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONArray
import org.json.JSONObject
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
        LabTest("device", "Equipment", "Device identity, ABI, thermal state and native library fingerprint") { context, _ ->
            val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            val thermal = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) power.currentThermalStatus else -1
            val nativeFile = File(context.applicationInfo.nativeLibraryDir, "libdronegcs_yuv_preprocess.so")
            val digest = if (nativeFile.isFile) sha256(nativeFile) else "not found"
            TestOutcome(TestStatus.PASS, "device=${Build.MANUFACTURER} ${Build.MODEL}; android=${Build.VERSION.RELEASE} API ${Build.VERSION.SDK_INT}; " +
                "abis=${Build.SUPPORTED_ABIS.joinToString()}; cores=${Runtime.getRuntime().availableProcessors()}; " +
                "thermal=${thermalLabel(thermal)}; nativeLib=${nativeFile.exists()}; sha256=$digest")
        },
        LabTest("device-hardware-qualification", "Equipment", "MediaCodec hardware decoders, Vulkan runtime and Android HardwareBuffer capability inventory") { _, shouldStop ->
            if (shouldStop()) TestOutcome(TestStatus.SKIP, "Cancelled before hardware inventory")
            else DeviceHardwareQualification.run()
        },
        LabTest(
            "gpu-steady-state",
            "Performance",
            "Sample KGSL GPU frequency and busy counters for 30 seconds; export frequency distribution for GMC A/B comparison",
        ) { context, shouldStop ->
            val samples = java.util.Collections.synchronizedList(ArrayList<GpuSample>(30))
            val latch = CountDownLatch(30)
            val lastSampleAt = AtomicLong(0L)
            val rootTelemetry = RootCoreTelemetry(context)
            try {
                rootTelemetry.start { _, snapshot ->
                    if (snapshot != null) {
                        val now = SystemClock.elapsedRealtime()
                        val previous = lastSampleAt.get()
                        if (now - previous >= 1_000L && lastSampleAt.compareAndSet(previous, now)) {
                            val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
                            val thermal = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) power.currentThermalStatus else -1
                            parseGpuSample(snapshot, thermal)?.let {
                                samples.add(it)
                                latch.countDown()
                            }
                        }
                    }
                }
                val deadline = SystemClock.elapsedRealtime() + 47_000L
                while (latch.count > 0L && !shouldStop() && SystemClock.elapsedRealtime() < deadline) {
                    Thread.sleep(100L)
                }
            } finally {
                rootTelemetry.close()
            }
            val stableSamples = synchronized(samples) { samples.toList() }
            if (shouldStop()) {
                TestOutcome(
                    TestStatus.SKIP,
                    "Cancelled after ${stableSamples.size}/30 samples; partial=${summarizeGpuSamples(stableSamples)}",
                )
            } else if (stableSamples.size < 30) {
                TestOutcome(
                    TestStatus.SKIP,
                    "Incomplete RootCore KGSL sample set (${stableSamples.size}/30). Confirm RootCore UID 0 and KGSL/devfreq access; rerun for a complete 30-second window.",
                )
            } else {
                val summary = summarizeGpuSamples(stableSamples)
                TestOutcome(
                    TestStatus.PASS,
                    "samples=${stableSamples.size}/30; ${summary}; source=RootCore UID0 → KGSL/devfreq; " +
                        "note=run separately for each Present×cadence condition; PASS means telemetry captured, not GMC performance passed",
                )
            }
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
    private data class GpuSample(
        val currentHz: Long?,
        val maxHz: Long?,
        val busyPercent: Double?,
        val busyTime: Long?,
        val totalTime: Long?,
        val thermalStatus: Int,
    )

    private fun parseGpuSample(raw: String, thermalStatus: Int): GpuSample? {
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        val kgsl = root.optJSONObject("kgsl")
        fun longValue(value: String?): Long? = value?.trim()?.toLongOrNull()?.takeIf { it >= 0L }
        val current = longValue(kgsl?.optString("devfreq/cur_freq"))
            ?: longValue(kgsl?.optString("gpuclk"))
        val maximum = longValue(kgsl?.optString("devfreq/max_freq"))
            ?: longValue(kgsl?.optString("max_gpuclk"))
        val busy = kgsl?.optString("gpu_busy_percentage")?.toDoubleOrNull()
            ?.takeIf { it.isFinite() && it in 0.0..100.0 }
        var busyTime: Long? = null
        var totalTime: Long? = null
        val devices = root.optJSONArray("devfreq") ?: JSONArray()
        for (index in 0 until devices.length()) {
            val item = devices.optJSONObject(index) ?: continue
            val name = item.optString("name").lowercase()
            if (!name.contains("gpu") && !name.contains("kgsl") && !name.contains("adreno")) continue
            busyTime = longValue(item.optString("busyTime"))
            totalTime = longValue(item.optString("totalTime"))
            if (current == null) {
                val parsed = longValue(item.optString("curFreq"))
                if (parsed != null) return GpuSample(parsed, maximum ?: longValue(item.optString("maxFreq")), busy, busyTime, totalTime, thermalStatus)
            }
            break
        }
        if (current == null && busyTime == null && busy == null) return null
        return GpuSample(current, maximum, busy, busyTime, totalTime, thermalStatus)
    }

    private fun summarizeGpuSamples(samples: List<GpuSample>): String {
        if (samples.isEmpty()) return "no_gpu_samples"
        fun percentile(values: List<Long>, fraction: Double): Long? {
            if (values.isEmpty()) return null
            val sorted = values.sorted()
            return sorted[((sorted.size - 1) * fraction).toInt().coerceIn(0, sorted.lastIndex)]
        }
        val frequencies = samples.mapNotNull { it.currentHz }
        val maxima = samples.mapNotNull { it.maxHz }
        val busy = samples.mapNotNull { it.busyPercent }
        val frequencyHistogram = frequencies.groupingBy { it }.eachCount().entries
            .sortedBy { it.key }
            .joinToString(",") { "${it.key}Hz:${it.value}" }
        val busySummary = if (busy.isEmpty()) "n/a" else {
            val sorted = busy.sorted()
            "p50=${"%.1f".format(java.util.Locale.US, sorted[(sorted.size - 1) / 2])}%;max=${"%.1f".format(java.util.Locale.US, sorted.last())}%"
        }
        val currentSummary = if (frequencies.isEmpty()) "n/a" else {
            "min=${frequencies.minOrNull()};p50=${percentile(frequencies, 0.5)};max=${frequencies.maxOrNull()}"
        }
        val maxSummary = maxima.maxOrNull()?.toString() ?: "n/a"
        val thermalHistogram = samples.groupingBy { thermalLabel(it.thermalStatus) }.eachCount().entries
            .sortedBy { it.key }
            .joinToString(",") { "${it.key}:${it.value}" }
        val counterPairs = samples.mapNotNull { sample ->
            val busyTime = sample.busyTime
            val totalTime = sample.totalTime
            if (busyTime == null || totalTime == null) null else busyTime to totalTime
        }
        val counterBusyPercent = if (counterPairs.size >= 2) {
            val busyDelta = (counterPairs.last().first - counterPairs.first().first).coerceAtLeast(0L)
            val totalDelta = (counterPairs.last().second - counterPairs.first().second).coerceAtLeast(0L)
            if (totalDelta > 0L) "%.1f%%".format(java.util.Locale.US, busyDelta * 100.0 / totalDelta) else "n/a"
        } else "n/a"
        return "curFreqHz[$currentSummary];maxFreqHz=$maxSummary;busyPct[$busySummary];" +
            "counterBusyPct=$counterBusyPercent;frequencyHistogram={$frequencyHistogram};thermalHistogram={$thermalHistogram};" +
            "devfreqCounterPairs=${counterPairs.size}"
    }

}
