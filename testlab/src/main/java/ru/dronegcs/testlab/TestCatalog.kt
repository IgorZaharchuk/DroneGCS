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
        ) { _, shouldStop ->
            val samples = ArrayList<GpuSample>(30)
            var cancelled = false
            repeat(30) { index ->
                if (shouldStop()) {
                    cancelled = true
                    return@repeat
                }
                val sample = readGpuSample()
                if (sample != null) samples += sample
                if (index < 29 && !shouldStop()) Thread.sleep(1_000L)
            }
            if (cancelled || shouldStop()) {
                TestOutcome(
                    TestStatus.SKIP,
                    "Cancelled after ${samples.size}/30 samples; partial=${summarizeGpuSamples(samples)}",
                )
            } else if (samples.size < 10) {
                TestOutcome(
                    TestStatus.SKIP,
                    "Insufficient readable KGSL samples (${samples.size}/30). Check RootCore/root access and sysfs paths.",
                )
            } else {
                val summary = summarizeGpuSamples(samples)
                TestOutcome(
                    TestStatus.PASS,
                    "samples=${samples.size}/30; ${summary}; source=KGSL/devfreq; " +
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
    )

    private fun readGpuSample(): GpuSample? {
        fun readLong(vararg paths: String): Long? {
            for (path in paths) {
                val value = runCatching { File(path).readText().trim().toLongOrNull() }.getOrNull()
                if (value != null && value >= 0L) return value
            }
            return null
        }
        fun readPercent(): Double? {
            val value = runCatching {
                File("/sys/class/kgsl/kgsl-3d0/gpu_busy_percentage").readText().trim().toDoubleOrNull()
            }.getOrNull()
            return value?.takeIf { it.isFinite() && it in 0.0..100.0 }
        }
        val current = readLong(
            "/sys/class/kgsl/kgsl-3d0/devfreq/cur_freq",
            "/sys/class/kgsl/kgsl-3d0/gpuclk",
        )
        val maximum = readLong(
            "/sys/class/kgsl/kgsl-3d0/devfreq/max_freq",
            "/sys/class/kgsl/kgsl-3d0/max_gpuclk",
        )
        val busyTime = readLong("/sys/class/kgsl/kgsl-3d0/devfreq/busy_time")
        val totalTime = readLong("/sys/class/kgsl/kgsl-3d0/devfreq/total_time")
        val busy = readPercent()
        if (current == null && busyTime == null && busy == null) return null
        return GpuSample(current, maximum, busy, busyTime, totalTime)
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
            "counterBusyPct=$counterBusyPercent;frequencyHistogram={$frequencyHistogram};" +
            "devfreqCounterPairs=${counterPairs.size}"
    }

}
