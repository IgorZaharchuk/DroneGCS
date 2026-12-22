package ru.dronegcs

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Process
import android.os.SystemClock
import android.os.PowerManager
import java.io.BufferedReader
import java.io.FileReader
import java.util.Locale

/**
 * Lightweight, best-effort device telemetry for the diagnostic screen.
 * CPU percentages are normalized to total logical-core capacity.
 */
internal class DeviceDiagnostics(context: Context) {
    private val appContext = context.applicationContext
    private val coreCount = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)

    private var previousWallMs = 0L
    private var previousAppCpuMs = 0L
    private var previousSystemCpu: CpuCounters? = null

    @Synchronized
    fun snapshot(): String {
        val wallMs = SystemClock.elapsedRealtime()
        val appCpuMs = Process.getElapsedCpuTime()
        val appUsage = if (previousWallMs == 0L || wallMs <= previousWallMs) {
            null
        } else {
            ((appCpuMs - previousAppCpuMs).coerceAtLeast(0L) * 100.0 /
                ((wallMs - previousWallMs) * coreCount)).coerceIn(0.0, 100.0)
        }
        previousWallMs = wallMs
        previousAppCpuMs = appCpuMs

        val systemCounters = readSystemCpuCounters()
        val systemUsage = if (systemCounters != null && previousSystemCpu != null) {
            val totalDelta = systemCounters.total - previousSystemCpu!!.total
            val idleDelta = systemCounters.idle - previousSystemCpu!!.idle
            if (totalDelta > 0) {
                ((totalDelta - idleDelta).coerceAtLeast(0L) * 100.0 / totalDelta)
                    .coerceIn(0.0, 100.0)
            } else null
        } else null
        previousSystemCpu = systemCounters

        val thermalStatus = runCatching {
            val powerManager = appContext.getSystemService(PowerManager::class.java)
            powerManager?.currentThermalStatus
        }.getOrNull()

        val battery = appContext.registerReceiver(
            null,
            IntentFilter(Intent.ACTION_BATTERY_CHANGED),
        )
        val batteryStatus = battery?.getIntExtra(
            BatteryManager.EXTRA_STATUS,
            BatteryManager.BATTERY_STATUS_UNKNOWN,
        ) ?: BatteryManager.BATTERY_STATUS_UNKNOWN
        val charging = when (batteryStatus) {
            BatteryManager.BATTERY_STATUS_CHARGING -> "charging"
            BatteryManager.BATTERY_STATUS_FULL -> "full"
            BatteryManager.BATTERY_STATUS_DISCHARGING -> "discharging"
            else -> "unknown"
        }
        val batteryTemp = battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1) ?: -1
        val batteryTempText = if (batteryTemp > 0) {
            "%.1f°C".format(Locale.US, batteryTemp / 10.0)
        } else {
            "n/a"
        }

        val appText = appUsage?.let { "%.1f%%".format(Locale.US, it) } ?: "sampling"
        val systemText = systemUsage?.let { "%.1f%%".format(Locale.US, it) } ?: "n/a"
        val thermalText = thermalStatus?.let(::thermalStatusName) ?: "n/a"

        return "DEVICE\n" +
            "CPU App: $appText  |  System: $systemText\n" +
            "CPU cores: $coreCount  |  Thermal: $thermalText\n" +
            "Battery: $charging  |  Temp: $batteryTempText"
    }

    private fun readSystemCpuCounters(): CpuCounters? = runCatching {
        BufferedReader(FileReader("/proc/stat")).use { reader ->
            val fields = reader.readLine().trim().split(Regex("\\s+"))
            check(fields.firstOrNull() == "cpu" && fields.size >= 5)
            val values = fields.drop(1).map(String::toLong)
            val total = values.sum()
            val idle = values[3] + (values.getOrNull(4) ?: 0L)
            CpuCounters(total, idle)
        }
    }.getOrNull()

    private fun thermalStatusName(status: Int): String = when (status) {
        PowerManager.THERMAL_STATUS_NONE -> "NONE (0)"
        PowerManager.THERMAL_STATUS_LIGHT -> "LIGHT (1)"
        PowerManager.THERMAL_STATUS_MODERATE -> "MODERATE (2)"
        PowerManager.THERMAL_STATUS_SEVERE -> "SEVERE (3)"
        PowerManager.THERMAL_STATUS_CRITICAL -> "CRITICAL (4)"
        PowerManager.THERMAL_STATUS_EMERGENCY -> "EMERGENCY (5)"
        PowerManager.THERMAL_STATUS_SHUTDOWN -> "SHUTDOWN (6)"
        else -> "UNKNOWN ($status)"
    }

    private data class CpuCounters(
        val total: Long,
        val idle: Long,
    )
}
