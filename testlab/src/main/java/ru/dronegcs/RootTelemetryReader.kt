package ru.dronegcs

import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.InputStreamReader
import java.util.Locale

/**
 * Root-side, read-only telemetry reader.
 *
 * RootCore invokes this class in its UID-0 process. It deliberately exposes
 * no path/command parameters: every file and directory below is fixed here.
 */
class RootTelemetryReader {
    fun readSnapshot(): String {
        val out = StringBuilder(8192)
        fun emit(key: String, file: File) {
            if (out.length >= MAX_OUTPUT_CHARS || !file.isFile || !file.canRead()) return
            val value = runCatching {
                BufferedReader(InputStreamReader(FileInputStream(file), Charsets.UTF_8)).use {
                    it.readText().trim().replace('\n', ',').replace('\r', ',')
                }
            }.getOrNull()?.take(MAX_VALUE_CHARS) ?: return
            if (value.isNotEmpty()) out.append(key).append('=').append(value).append('\n')
        }
        fun emitDirectory(prefix: String, directory: File, names: List<String>) {
            names.forEach { name ->
                emit("${prefix}_${name}", File(directory, name))
            }
        }

        emit("proc_stat", File("/proc/stat"))
        emit("proc_meminfo", File("/proc/meminfo"))

        val cpuRoot = File("/sys/devices/system/cpu")
        cpuRoot.listFiles()
            ?.filter { it.isDirectory && CPU_DIRECTORY.matches(it.name) }
            ?.sortedBy { it.name }
            ?.forEach { cpu ->
                emit("${cpu.name}_scaling_cur_freq", File(cpu, "cpufreq/scaling_cur_freq"))
                emit("${cpu.name}_cpuinfo_cur_freq", File(cpu, "cpufreq/cpuinfo_cur_freq"))
            }
        val cpufreqRoot = File("/sys/devices/system/cpu/cpufreq")
        cpufreqRoot.listFiles()
            ?.filter { it.isDirectory && POLICY_DIRECTORY.matches(it.name) }
            ?.sortedBy { it.name }
            ?.forEach { policy ->
                emit("${policy.name}_scaling_cur_freq", File(policy, "scaling_cur_freq"))
                emit("${policy.name}_scaling_max_freq", File(policy, "scaling_max_freq"))
                emit("${policy.name}_scaling_min_freq", File(policy, "scaling_min_freq"))
                emit("${policy.name}_scaling_governor", File(policy, "scaling_governor"))
            }

        val kgsl = File("/sys/class/kgsl/kgsl-3d0")
        emitDirectory(
            "kgsl",
            kgsl,
            listOf(
                "gpu_busy_percentage", "gpuclk", "max_gpuclk",
                "gpubusy", "gpu_model", "min_clock", "max_clock", "gpu_clock_stats",
                "gpu_throttling", "throttling", "gpu_pwrlevel", "num_pwrlevels", "thermal_pwrlevel",
            ),
        )
        emitDirectory(
            "kgsl_devfreq",
            File(kgsl, "devfreq"),
            listOf("cur_freq", "target_freq", "min_freq", "max_freq", "busy_time", "total_time", "available_frequencies", "governor"),
        )

        val devfreqRoot = File("/sys/class/devfreq")
        devfreqRoot.listFiles()
            ?.filter { it.isDirectory && DEVFREQ_DEVICE.containsMatchIn(it.name.lowercase(Locale.ROOT)) }
            ?.sortedBy { it.name }
            ?.take(MAX_DEVFREQ_DEVICES)
            ?.forEach { device ->
                val prefix = "devfreq_${safeKey(device.name)}"
                emit("${prefix}_cur_freq", File(device, "cur_freq"))
                emit("${prefix}_target_freq", File(device, "target_freq"))
                emit("${prefix}_min_freq", File(device, "min_freq"))
                emit("${prefix}_max_freq", File(device, "max_freq"))
                emit("${prefix}_busy_time", File(device, "busy_time"))
                emit("${prefix}_total_time", File(device, "total_time"))
                emit("${prefix}_available_frequencies", File(device, "available_frequencies"))
                emit("${prefix}_governor", File(device, "governor"))
                emit("${prefix}_load", File(device, "load"))
                emit("${prefix}_gpu_busy_percentage", File(device, "gpu_busy_percentage"))
            }

        val thermalRoot = File("/sys/class/thermal")
        thermalRoot.listFiles()
            ?.filter { it.isDirectory && THERMAL_ZONE.matches(it.name) }
            ?.sortedBy { it.name }
            ?.take(MAX_THERMAL_ZONES)
            ?.forEach { zone ->
                val prefix = zone.name
                emit("${prefix}_type", File(zone, "type"))
                emit("${prefix}_temp", File(zone, "temp"))
            }

        return out.toString().take(MAX_OUTPUT_CHARS)
    }

    private fun safeKey(value: String): String =
        value.map { if (it.isLetterOrDigit()) it else '_' }.joinToString("").take(64)

    private companion object {
        const val MAX_OUTPUT_CHARS = 24 * 1024
        const val MAX_VALUE_CHARS = 2048
        const val MAX_DEVFREQ_DEVICES = 32
        const val MAX_THERMAL_ZONES = 64
        val CPU_DIRECTORY = Regex("cpu[0-9]+")
        val POLICY_DIRECTORY = Regex("policy[0-9]+")
        val THERMAL_ZONE = Regex("thermal_zone[0-9]+")
        val DEVFREQ_DEVICE = Regex(".*(gpu|kgsl|adreno|cdsp|htp|npu|qcom).*")
    }
}
