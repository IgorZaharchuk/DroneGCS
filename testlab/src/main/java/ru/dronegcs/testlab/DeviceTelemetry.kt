package ru.dronegcs.testlab

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.Debug
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import java.io.File
import java.util.Locale
import kotlin.math.abs

/**
 * Best-effort read-only telemetry.
 *
 * App CPU comes from Android's Process API. Whole-device CPU comes from Linux
 * /proc/stat when readable. GPU/NPU utilization is driver-dependent and is
 * never fabricated when counters are unavailable.
 */
internal class DeviceTelemetry(private val context: Context) {
    private data class CpuCounters(val total: Long, val idle: Long)
    private data class CpuSample(val appCorePercent: Double?, val systemPercent: Double?)
    private data class DevfreqCounter(val name: String, val busy: File, val total: File)
    private data class CounterSample(val busy: Long, val total: Long)

    private val coreCount = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
    private var previousWallMs = 0L
    private var previousAppCpuMs = 0L
    private var previousCpu: CpuCounters? = null
    private val devfreqCounters: List<DevfreqCounter> = discoverDevfreqCounters()
    private val previousDevfreq = mutableMapOf<String, CounterSample>()

    @Synchronized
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
                ?.let { fmt(it.toDouble()) }
                ?: "N/A"
        } else {
            "N/A"
        }
        val memory = memoryUsage()
        val battery = batteryInfo()

        return buildString {
            append("ТЕПЛОВОЙ РЕЖИМ  ").append(thermal)
                .append(" · headroom ").append(headroom).append('\n')
            append("CPU app  ")
                .append(cpu.appCorePercent?.let { "${fmt(it)}% одного ядра" } ?: "N/A (ожидание второго замера)")
                .append(" · system  ").append(cpu.systemPercent?.let(::percent) ?: "N/A (/proc/stat недоступен)")
                .append(" · cores ").append(coreCount).append('\n')
            append("GPU  ").append(gpu?.let(::percent) ?: "N/A (счётчик драйвера недоступен)")
                .append(" · NPU/HTP  ").append(npu?.let(::percent) ?: "N/A (счётчик драйвера недоступен)").append('\n')
            append("RAM app PSS  ").append(memory.appPssMb?.let { "${fmt(it)} MB" } ?: "N/A")
                .append(" · native ").append(memory.nativePssMb?.let { "${fmt(it)} MB" } ?: "N/A")
                .append(" · Java heap ").append(memory.javaHeapMb?.let { "${fmt(it)} MB" } ?: "N/A").append('\n')
            append("RAM system available  ").append(memory.availableSystemMb?.let { "${fmt(it)} MB" } ?: "N/A")
                .append(" / ").append(memory.totalSystemMb?.let { "${fmt(it)} MB" } ?: "N/A").append('\n')
            append("Температуры  ")
            append("CPU ").append(temperatures["cpu"]?.let(::celsius) ?: "N/A")
            append(" · GPU ").append(temperatures["gpu"]?.let(::celsius) ?: "N/A")
            append(" · SoC ").append(temperatures["soc"]?.let(::celsius) ?: "N/A")
            append(" · батарея ").append(battery.temperatureC?.let(::celsius) ?: "N/A").append('\n')
            append("Батарея  ").append(battery.status)
                .append(" · ").append(battery.currentMa?.let { "${fmt(it)} mA" } ?: "ток N/A")
                .append(" · ").append(battery.voltageV?.let { "${fmt(it)} V" } ?: "напряжение N/A")
                .append(" · ").append(battery.levelPercent?.let { "${it}%" } ?: "заряд N/A")
        }
    }

    private fun cpuUsage(): CpuSample {
        val wallMs = SystemClock.elapsedRealtime()
        val appCpuMs = Process.getElapsedCpuTime()
        val appPercent = if (previousWallMs == 0L || wallMs <= previousWallMs) {
            null
        } else {
            val deltaWall = wallMs - previousWallMs
            val deltaCpu = (appCpuMs - previousAppCpuMs).coerceAtLeast(0L)
            deltaCpu * 100.0 / deltaWall
        }
        previousWallMs = wallMs
        previousAppCpuMs = appCpuMs

        val system = readSystemCpuCounters()
        val systemPercent = if (system != null && previousCpu != null) {
            val totalDelta = system.total - previousCpu!!.total
            val idleDelta = system.idle - previousCpu!!.idle
            if (totalDelta > 0L && idleDelta >= 0L) {
                ((totalDelta - idleDelta).toDouble() / totalDelta * 100.0).coerceIn(0.0, 100.0)
            } else null
        } else null
        previousCpu = system
        return CpuSample(appPercent, systemPercent)
    }

    private fun readSystemCpuCounters(): CpuCounters? {
        val line = runCatching {
            File("/proc/stat").useLines { lines -> lines.firstOrNull() }
        }.getOrNull() ?: return null
        val values = line.trim().split(Regex("\\s+")).drop(1).mapNotNull { it.toLongOrNull() }
        if (values.size < 5) return null
        return CpuCounters(values.take(8).sum(), values[3] + values[4])
    }

    private data class MemorySample(
        val appPssMb: Double?,
        val nativePssMb: Double?,
        val javaHeapMb: Double?,
        val availableSystemMb: Double?,
        val totalSystemMb: Double?,
    )

    private fun memoryUsage(): MemorySample {
        val debug = runCatching {
            Debug.MemoryInfo().also { Debug.getMemoryInfo(it) }
        }.getOrNull()
        val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val system = ActivityManager.MemoryInfo()
        val systemRead = runCatching { activityManager.getMemoryInfo(system) }.isSuccess
        val runtime = Runtime.getRuntime()
        return MemorySample(
            appPssMb = debug?.totalPss?.toDouble()?.div(1024.0),
            nativePssMb = debug?.nativePss?.toDouble()?.div(1024.0),
            javaHeapMb = (runtime.totalMemory() - runtime.freeMemory()).toDouble() / 1_048_576.0,
            availableSystemMb = if (systemRead) system.availMem.toDouble() / 1_048_576.0 else null,
            totalSystemMb = if (systemRead) system.totalMem.toDouble() / 1_048_576.0 else null,
        )
    }

    private data class BatterySample(
        val status: String,
        val temperatureC: Double?,
        val currentMa: Double?,
        val voltageV: Double?,
        val levelPercent: Int?,
    )

    private fun batteryInfo(): BatterySample {
        val intent = runCatching {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        val statusCode = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN)
            ?: BatteryManager.BATTERY_STATUS_UNKNOWN
        val status = when (statusCode) {
            BatteryManager.BATTERY_STATUS_CHARGING -> "заряжается"
            BatteryManager.BATTERY_STATUS_FULL -> "полная"
            BatteryManager.BATTERY_STATUS_DISCHARGING -> "разряжается"
            BatteryManager.BATTERY_STATUS_NOT_CHARGING -> "не заряжается"
            else -> "неизвестно"
        }
        val batteryManager = context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        val currentUa = runCatching {
            batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
        }.getOrNull()?.takeUnless { it == Int.MIN_VALUE }
        val temperature = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
            ?.takeIf { it != Int.MIN_VALUE && it > 0 }?.div(10.0)
        val voltage = intent?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, Int.MIN_VALUE)
            ?.takeIf { it != Int.MIN_VALUE && it > 0 }?.div(1000.0)
        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        return BatterySample(
            status = status,
            temperatureC = temperature,
            currentMa = currentUa?.div(1000.0),
            voltageV = voltage,
            levelPercent = if (level >= 0 && scale > 0) (level * 100 / scale) else null,
        )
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

    private fun readLong(file: File): Long? =
        runCatching { file.readText().trim().toLongOrNull() }.getOrNull()

    private fun percent(value: Double) = "${fmt(value)}%"
    private fun fmt(value: Double) = String.format(Locale.US, "%.1f", value)
    private fun celsius(value: Double) = "${fmt(value)}°C"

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
