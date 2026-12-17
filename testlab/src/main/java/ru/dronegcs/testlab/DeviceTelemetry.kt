package ru.dronegcs.testlab

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.PowerManager
import java.io.File
import java.util.Locale
import kotlin.math.abs

/**
 * Best-effort, read-only device telemetry for Test Lab.
 *
 * CPU utilization is calculated from /proc/stat deltas. GPU/NPU utilization is
 * shown only when the kernel exposes readable counters; missing counters stay N/A.
 */
internal class DeviceTelemetry(private val context: Context) {
    private data class CpuCounters(val total: Long, val idle: Long)
    private data class DevfreqCounter(val name: String, val busy: File, val total: File)
    private data class CounterSample(val busy: Long, val total: Long)

    private var previousCpu: CpuCounters? = null
    private val devfreqCounters: List<DevfreqCounter> = discoverDevfreqCounters()
    private val previousDevfreq = mutableMapOf<String, CounterSample>()

    fun render(): String {
        val cpu = cpuUsage()
        val gpu = gpuUsage()
        val npu = npuUsage()
        val temperatures = temperatures()
        val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val thermal = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            thermalName(runCatching { power.currentThermalStatus }.getOrDefault(-1))
        } else {
            "API недоступен"
        }
        val headroom = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { power.getThermalHeadroom(0) }
                .getOrNull()
                ?.takeIf { it.isFinite() && it >= 0f }
                ?.let { String.format(Locale.US, "%.2f", it) }
                ?: "N/A"
        } else {
            "N/A"
        }

        return buildString {
            append("ТЕПЛОВОЙ РЕЖИМ  ").append(thermal)
                .append(" · headroom ").append(headroom).append('\n')
            append("CPU  ").append(cpu?.let { percent(it) } ?: "N/A")
            append("     GPU  ").append(gpu?.let { percent(it) } ?: "N/A").append('\n')
            append("NPU/HTP  ").append(npu?.let { percent(it) } ?: "N/A")
            if (npu == null) append(" (счётчик драйвера недоступен)")
            append('\n')
            append("Температуры  ")
            append("CPU ").append(temperatures["cpu"]?.let(::celsius) ?: "N/A")
            append(" · GPU ").append(temperatures["gpu"]?.let(::celsius) ?: "N/A")
            append(" · SoC ").append(temperatures["soc"]?.let(::celsius) ?: "N/A")
            append(" · батарея ").append(batteryTemperature()?.let(::celsius) ?: "N/A")
        }
    }

    private fun cpuUsage(): Double? {
        val line = runCatching { File("/proc/stat").useLines { lines -> lines.firstOrNull() } }.getOrNull()
            ?: return null
        val values = line.trim().split(Regex("\\s+")).drop(1).mapNotNull { it.toLongOrNull() }
        if (values.size < 5) return null
        val total = values.take(8).sum()
        val idle = values[3] + values[4]
        val current = CpuCounters(total, idle)
        val previous = previousCpu
        previousCpu = current
        if (previous == null) return null
        val totalDelta = current.total - previous.total
        val idleDelta = current.idle - previous.idle
        if (totalDelta <= 0L || idleDelta < 0L) return null
        return ((totalDelta - idleDelta).toDouble() / totalDelta * 100.0).coerceIn(0.0, 100.0)
    }

    private fun gpuUsage(): Double? {
        val directPaths = listOf(
            "/sys/class/kgsl/kgsl-3d0/gpu_busy_percentage",
            "/sys/class/kgsl/kgsl-3d0/devfreq/gpu_busy_percentage",
            "/sys/devices/platform/kgsl-3d0.0/gpu_busy_percentage",
        )
        directPaths.forEach { path ->
            readPercent(File(path))?.let { return it }
        }
        return devfreqUsage { it.contains("gpu") || it.contains("kgsl") || it.contains("adreno") }
    }

    private fun npuUsage(): Double? = devfreqUsage {
        (it.contains("cdsp") || it.contains("npu") || it.contains("compute") || it.contains("dsp")) &&
            !it.contains("gpu") && !it.contains("cpu")
    }

    private fun devfreqUsage(matches: (String) -> Boolean): Double? {
        val candidates = devfreqCounters.filter { matches(it.name.lowercase(Locale.US)) }
        for (counter in candidates) {
            val current = readCounter(counter) ?: continue
            val previous = previousDevfreq.put(counter.name, current) ?: continue
            val busyDelta = current.busy - previous.busy
            val totalDelta = current.total - previous.total
            if (busyDelta >= 0L && totalDelta > 0L) {
                return (busyDelta.toDouble() / totalDelta * 100.0).coerceIn(0.0, 100.0)
            }
        }
        return null
    }

    private fun discoverDevfreqCounters(): List<DevfreqCounter> {
        val root = File("/sys/class/devfreq")
        return runCatching {
            root.listFiles().orEmpty().mapNotNull { directory ->
                val busy = File(directory, "busy_time")
                val total = File(directory, "total_time")
                if (busy.canRead() && total.canRead()) {
                    DevfreqCounter(directory.name, busy, total)
                } else null
            }
        }.getOrDefault(emptyList())
    }

    private fun readCounter(counter: DevfreqCounter): CounterSample? {
        val busy = readLong(counter.busy) ?: return null
        val total = readLong(counter.total) ?: return null
        return CounterSample(busy, total)
    }

    private fun readPercent(file: File): Double? {
        val raw = runCatching { file.readText().trim() }.getOrNull() ?: return null
        val match = Regex("-?\\d+(?:\\.\\d+)?").find(raw) ?: return null
        return match.value.toDoubleOrNull()?.takeIf { it in 0.0..100.0 }
    }

    private fun temperatures(): Map<String, Double> {
        val result = mutableMapOf<String, Double>()
        val zones = File("/sys/class/thermal")
        val zoneFiles = runCatching {
            zones.listFiles().orEmpty().filter { it.name.startsWith("thermal_zone") }
        }.getOrDefault(emptyList())
        for (zone in zoneFiles) {
            val type = runCatching { File(zone, "type").readText().trim().lowercase(Locale.US) }.getOrNull()
                ?: continue
            val raw = readLong(File(zone, "temp")) ?: continue
            val celsius = when {
                abs(raw) >= 1000L -> raw / 1000.0
                abs(raw) >= 100L -> raw / 10.0
                else -> raw.toDouble()
            }
            if (celsius !in -10.0..125.0) continue
            val key = when {
                type.contains("gpu") || type.contains("g3d") -> "gpu"
                type.contains("cpu") || type.contains("apss") || type.contains("cluster") -> "cpu"
                type.contains("soc") || type.contains("ap-therm") -> "soc"
                else -> null
            } ?: continue
            val previous = result[key]
            if (previous == null || celsius > previous) result[key] = celsius
        }
        return result
    }

    private fun batteryTemperature(): Double? {
        val intent = runCatching {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull() ?: return null
        val deciCelsius = intent.getIntExtra("temperature", Int.MIN_VALUE)
        return if (deciCelsius == Int.MIN_VALUE || deciCelsius <= 0) null else deciCelsius / 10.0
    }

    private fun readLong(file: File): Long? =
        runCatching { file.readText().trim().toLongOrNull() }.getOrNull()

    private fun percent(value: Double) = String.format(Locale.US, "%.0f%%", value)
    private fun celsius(value: Double) = String.format(Locale.US, "%.1f°C", value)

    private fun thermalName(status: Int) = when (status) {
        0 -> "NONE"
        1 -> "LIGHT"
        2 -> "MODERATE"
        3 -> "SEVERE"
        4 -> "CRITICAL"
        5 -> "EMERGENCY"
        6 -> "SHUTDOWN"
        else -> "UNKNOWN"
    }
}
