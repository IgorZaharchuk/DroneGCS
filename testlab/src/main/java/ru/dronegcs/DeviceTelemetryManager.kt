package ru.dronegcs

import android.app.ActivityManager
import android.content.Context
import android.os.Debug
import android.os.Process
import android.os.SystemClock
import android.util.Log
import com.rootcore.RootCore
import com.rootcore.RootCoreArguments
import com.rootcore.RootCorePolicy
import com.rootcore.RootCoreSession
import com.rootcore.RootObject
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * One-second Test Lab device telemetry sampler.
 *
 * Android APIs provide process/RAM/thermal status. RootCore is used only for
 * the bundled read-only RootTelemetryReader, which has no caller-controlled
 * path or command input.
 */
object DeviceTelemetryManager {
    private const val TAG = "DeviceTelemetry"
    private const val SAMPLE_INTERVAL_SECONDS = 1L
    private const val ROOT_RETRY_INTERVAL_MS = 30_000L
    private const val SURFACEFLINGER_INTERVAL_MS = 10_000L

    private val lock = Any()
    private var executor: ScheduledExecutorService? = null
    @Volatile private var active = false
    private var context: Context? = null
    private var rootSession: RootCoreSession? = null
    private var rootReader: RootObject<RootTelemetryReader>? = null
    private var nextRootAttemptAtMs = 0L
    private var lastCpuSnapshot: CpuSnapshot? = null
    private var lastAppCpuMs = 0L
    private var lastSampleAtMs = 0L
    private var previousDevfreqCounters = mutableMapOf<String, Pair<Long, Long>>()
    private var lastSurfaceFlingerSampleAtMs = 0L

    fun start(context: Context) {
        val appContext = context.applicationContext
        synchronized(lock) {
            this.context = appContext
            active = true
            lastCpuSnapshot = null
            lastAppCpuMs = Process.getElapsedCpuTime()
            lastSampleAtMs = SystemClock.elapsedRealtime()
            previousDevfreqCounters.clear()
            lastSurfaceFlingerSampleAtMs = 0L
            if (executor == null || executor?.isShutdown == true || executor?.isTerminated == true) {
                executor = Executors.newSingleThreadScheduledExecutor { runnable ->
                    Thread(runnable, "dronegcs-device-telemetry").apply { isDaemon = true }
                }.also { worker ->
                    worker.scheduleWithFixedDelay(
                        { sampleSafely() },
                        0L,
                        SAMPLE_INTERVAL_SECONDS,
                        TimeUnit.SECONDS,
                    )
                }
            }
        }
        AppFileLogger.log(appContext, "device_telemetry", "sampler=started;interval_s=$SAMPLE_INTERVAL_SECONDS")
    }

    fun stop() {
        val worker: ScheduledExecutorService?
        val appContext: Context?
        synchronized(lock) {
            active = false
            worker = executor
            appContext = context
        }
        if (worker == null) return
        worker.execute {
            if (appContext != null) {
                AppFileLogger.log(appContext, "device_telemetry", "sampler=stopped")
            }
        }
        // Keep the single sampler/session reusable across Activity recreation.
        // Close the root Binder session after a grace period only if still idle.
        worker.schedule(
            { if (!active) closeRoot() },
            ROOT_RETRY_INTERVAL_MS,
            TimeUnit.MILLISECONDS,
        )
    }

    private fun sampleSafely() {
        if (!active) return
        val appContext = context ?: return
        if (!AppFileLogger.isEnabled(appContext)) return
        try {
            val now = SystemClock.elapsedRealtime()
            val rootData = readRootSnapshot(now)
            val surfaceFlingerSnapshot = if (
                now - lastSurfaceFlingerSampleAtMs >= SURFACEFLINGER_INTERVAL_MS
            ) {
                lastSurfaceFlingerSampleAtMs = now
                readSurfaceFlingerLayerSnapshot()
            } else null
            val cpu = parseCpu(rootData["proc_stat"].orEmpty())
            val cpuText = cpu?.let { formatCpu(it, lastCpuSnapshot) } ?: "cpu_pct=unavailable"
            lastCpuSnapshot = cpu

            val appCpuNow = Process.getElapsedCpuTime()
            val elapsedMs = (now - lastSampleAtMs).coerceAtLeast(1L)
            val appCpuDelta = (appCpuNow - lastAppCpuMs).coerceAtLeast(0L)
            val appCpuPct = appCpuDelta * 100.0 / (elapsedMs * Runtime.getRuntime().availableProcessors().coerceAtLeast(1))
            lastAppCpuMs = appCpuNow
            lastSampleAtMs = now

            val memory = appContext.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val memoryInfo = ActivityManager.MemoryInfo()
            memory.getMemoryInfo(memoryInfo)
            val processMemory = Debug.MemoryInfo()
            Debug.getMemoryInfo(processMemory)

            val parts = mutableListOf(
                "interval_s=$SAMPLE_INTERVAL_SECONDS",
                "sample_elapsed_realtime_ms=$now",
                "sample_uptime_ms=${SystemClock.uptimeMillis()}",
                "root_uid=${if (rootData.isEmpty()) "UNAVAILABLE" else "0"};root_telemetry_access=READ_ONLY;sysfs_writes=NONE",
                cpuText,
                "app_cpu_pct_device=${fmt(appCpuPct)}",
                "app_pss_kb=${processMemory.totalPss}",
                "ram_total_kb=${memoryInfo.totalMem / 1024L}",
                "ram_available_kb=${memoryInfo.availMem / 1024L}",
                "ram_low_memory=${memoryInfo.lowMemory}",
            )
            parts += formatRootMetrics(rootData)
            AppFileLogger.log(appContext, "device_telemetry", parts.joinToString(";"))
            surfaceFlingerSnapshot?.let { snapshot ->
                AppFileLogger.log(
                    appContext,
                    "surfaceflinger_layer",
                    "sample_elapsed_realtime_ms=$now;interval_ms=$SURFACEFLINGER_INTERVAL_MS;read_only=true;$snapshot",
                    if (snapshot.contains("composition=CLIENT") || snapshot.contains("composition=MIXED")) "WARN" else "INFO",
                )
            }
        } catch (error: Throwable) {
            Log.e(TAG, "Telemetry sample failed", error)
            AppFileLogger.log(
                appContext,
                "device_telemetry_error",
                "type=${error.javaClass.simpleName};message=${clean(error.message ?: "unknown")}",
                "WARN",
            )
        }
    }

    private fun readRootSnapshot(nowMs: Long): Map<String, String> {
        val appContext = context ?: return emptyMap()
        if (rootReader == null && nowMs >= nextRootAttemptAtMs) {
            nextRootAttemptAtMs = nowMs + ROOT_RETRY_INTERVAL_MS
            try {
                val policy = RootCorePolicy.builder()
                    .allowCreate()
                    .allowInvoke()
                    .build()
                val session = RootCore.open(appContext, policy, 15_000L)
                val uid = session.ping()
                check(uid == 0) { "RootCore peer UID was $uid, expected 0" }
                val reader = session.createObject(
                    RootTelemetryReader::class.java,
                    RootCoreArguments.empty(),
                )
                rootSession = session
                rootReader = reader
                AppFileLogger.log(appContext, "root_telemetry", "status=connected;uid=0;reader=read_only_allowlist")
            } catch (error: Throwable) {
                closeRoot()
                AppFileLogger.log(
                    appContext,
                    "root_telemetry",
                    "status=unavailable;retry_s=${ROOT_RETRY_INTERVAL_MS / 1000};reason=${clean(error.message ?: error.javaClass.simpleName)}",
                    "WARN",
                )
            }
        }
        val reader = rootReader ?: return emptyMap()
        return try {
            val raw = reader.invoke(
                "readSnapshot",
                String::class.java,
                RootCoreArguments.empty(),
            ).orEmpty()
            parseRootLines(raw)
        } catch (error: Throwable) {
            closeRoot()
            AppFileLogger.log(
                appContext,
                "root_telemetry",
                "status=read_failed;reason=${clean(error.message ?: error.javaClass.simpleName)}",
                "WARN",
            )
            emptyMap()
        }
    }

    /** SurfaceFlinger is sampled read-only every 10 seconds through the fixed RootCore probe method. */
    private fun readSurfaceFlingerLayerSnapshot(): String {
        val reader = rootReader ?: return "status=ROOTCORE_UNAVAILABLE;layer=DroneGCS-TestLab-BufferVideo"
        return runCatching {
            reader.invoke(
                "readSurfaceFlingerLayerSnapshot",
                String::class.java,
                RootCoreArguments.empty(),
            ).orEmpty()
        }.getOrElse {
            "status=READ_FAILED;type=${it.javaClass.simpleName};message=${clean(it.message ?: "unknown")}"
        }
    }

    private fun parseRootLines(raw: String): Map<String, String> =
        raw.lineSequence().mapNotNull { line ->
            val separator = line.indexOf('=')
            if (separator <= 0) null
            else line.substring(0, separator) to line.substring(separator + 1)
        }.toMap()

    private fun formatRootMetrics(data: Map<String, String>): List<String> {
        val result = mutableListOf<String>()
        val cpuFrequencies = data.filterKeys {
            it.endsWith("_scaling_cur_freq") || it.endsWith("_cpuinfo_cur_freq")
        }.entries.joinToString(",") { "${it.key}=${clean(it.value)}" }
        val cpuPolicies = data.filterKeys { it.endsWith("_scaling_governor") || it.endsWith("_scaling_min_freq") || it.endsWith("_scaling_max_freq") }
            .entries.joinToString(",") { "${it.key}=${clean(it.value)}" }
        result += "cpu_freq_khz=${cpuFrequencies.ifBlank { "UNAVAILABLE" }}"
        result += "cpu_policy=${cpuPolicies.ifBlank { "UNAVAILABLE" }}"

        result += "gpu_model=${data["kgsl_gpu_model"]?.let(::clean) ?: "UNAVAILABLE"}"
        val gpuDirectRaw = data.entries.firstOrNull {
            it.key == "kgsl_gpu_busy_percentage" || it.key.endsWith("_gpu_busy_percentage")
        }?.value
        val gpuDirect = gpuDirectRaw?.toDoubleOrNull()?.takeIf { it in 0.0..100.0 }
        val gpuBusyPair = parseCounterPair(data["kgsl_gpubusy"])
        val previousGpuBusyPair = gpuBusyPair?.let { previousDevfreqCounters["kgsl_gpubusy"] }
        val gpuBusyDelta = if (gpuBusyPair != null && previousGpuBusyPair != null) {
            "${(gpuBusyPair.first - previousGpuBusyPair.first).coerceAtLeast(0L)},${(gpuBusyPair.second - previousGpuBusyPair.second).coerceAtLeast(0L)}"
        } else if (gpuBusyPair == null) "UNAVAILABLE" else "WARMING_UP"
        val gpuBusy = counterUtil("kgsl_gpubusy", gpuBusyPair)
        val gpuDevfreqEntry = data.entries.firstOrNull { entry ->
            entry.key.endsWith("_busy_time") &&
                (entry.key == "kgsl_devfreq_busy_time" ||
                    (entry.key.startsWith("devfreq_") &&
                        (entry.key.contains("gpu") || entry.key.contains("kgsl") || entry.key.contains("adreno"))))
        }
        val gpuDevfreqDevice = gpuDevfreqEntry?.key?.removeSuffix("_busy_time")
        val gpuDevfreqBusy = gpuDevfreqEntry?.value?.toLongOrNull()
        val gpuDevfreqTotal = gpuDevfreqDevice?.let { data["${it}_total_time"]?.toLongOrNull() }
        val gpuDevfreqPair = if (gpuDevfreqBusy != null && gpuDevfreqTotal != null)
            gpuDevfreqBusy to gpuDevfreqTotal else null
        val previousGpuDevfreqPair = gpuDevfreqDevice?.let { previousDevfreqCounters[it] }
        val gpuDevfreqDelta = if (gpuDevfreqPair != null && previousGpuDevfreqPair != null) {
            "${(gpuDevfreqPair.first - previousGpuDevfreqPair.first).coerceAtLeast(0L)},${(gpuDevfreqPair.second - previousGpuDevfreqPair.second).coerceAtLeast(0L)}"
        } else if (gpuDevfreqPair == null) "UNAVAILABLE" else "WARMING_UP"
        val gpuDevfreq = if (gpuDevfreqDevice != null && gpuDevfreqPair != null)
            counterUtil(gpuDevfreqDevice, gpuDevfreqPair) else null
        val gpuUtil = gpuDirect?.let(::fmt) ?: gpuBusy ?: gpuDevfreq ?: "UNAVAILABLE"
        result += "gpu_util_pct=$gpuUtil"
        result += "gpu_busy_raw=${data["kgsl_gpubusy"]?.let(::clean) ?: "UNAVAILABLE"}"
        result += "gpu_busy_delta=$gpuBusyDelta"
        result += "gpu_busy_percentage_raw=${gpuDirectRaw?.let(::clean) ?: "UNAVAILABLE"}"
        result += "gpu_devfreq_busy_raw=${gpuDevfreqBusy?.toString() ?: "UNAVAILABLE"}"
        result += "gpu_devfreq_total_raw=${gpuDevfreqTotal?.toString() ?: "UNAVAILABLE"}"
        result += "gpu_devfreq_delta=$gpuDevfreqDelta"
        result += "gpu_util_source=${when {
            gpuDirect != null -> "kgsl_gpu_busy_percentage"
            gpuBusy != null -> "kgsl_gpubusy_delta"
            gpuDevfreq != null -> "kgsl_devfreq_busy_time_delta"
            else -> "UNAVAILABLE"
        }}"
        val gpuFreq = data["kgsl_gpuclk"] ?: data["kgsl_devfreq_cur_freq"]
            ?: data.entries.firstOrNull {
                it.key.startsWith("devfreq_") &&
                    (it.key.contains("gpu") || it.key.contains("kgsl") || it.key.contains("adreno")) &&
                    it.key.endsWith("_cur_freq")
            }?.value
        val gpuTargetFreq = data["kgsl_devfreq_target_freq"] ?: data.entries.firstOrNull {
            it.key.startsWith("devfreq_") &&
                (it.key.contains("gpu") || it.key.contains("kgsl") || it.key.contains("adreno")) &&
                it.key.endsWith("_target_freq")
        }?.value
        val gpuMinFreq = data["kgsl_devfreq_min_freq"] ?: data["kgsl_min_clock"]
            ?: data.entries.firstOrNull {
                it.key.startsWith("devfreq_") &&
                    (it.key.contains("gpu") || it.key.contains("kgsl") || it.key.contains("adreno")) &&
                    it.key.endsWith("_min_freq")
            }?.value
        val gpuMaxFreq = data["kgsl_max_gpuclk"] ?: data["kgsl_devfreq_max_freq"] ?: data["kgsl_max_clock"]
            ?: data.entries.firstOrNull {
                it.key.startsWith("devfreq_") &&
                    (it.key.contains("gpu") || it.key.contains("kgsl") || it.key.contains("adreno")) &&
                    it.key.endsWith("_max_freq")
            }?.value
        val currentHz = gpuFreq?.toLongOrNull()?.takeIf { it > 0L }
        val targetHz = gpuTargetFreq?.toLongOrNull()?.takeIf { it > 0L }
        val minHz = gpuMinFreq?.toLongOrNull()?.takeIf { it > 0L }
        val maxHz = gpuMaxFreq?.toLongOrNull()?.takeIf { it > 0L }
        val gpuGovernor = data["kgsl_devfreq_governor"] ?: data.entries.firstOrNull {
            it.key.startsWith("devfreq_") &&
                (it.key.contains("gpu") || it.key.contains("kgsl") || it.key.contains("adreno")) &&
                it.key.endsWith("_governor")
        }?.value
        val gpuAvailableFreq = data["kgsl_devfreq_available_frequencies"] ?: data.entries.firstOrNull {
            it.key.startsWith("devfreq_") &&
                (it.key.contains("gpu") || it.key.contains("kgsl") || it.key.contains("adreno")) &&
                it.key.endsWith("_available_frequencies")
        }?.value
        val gpuThrottle = data["kgsl_gpu_throttling"] ?: data["kgsl_throttling"]
        val gpuPowerLevel = data["kgsl_gpu_pwrlevel"] ?: data["kgsl_pwrlevel"]
        val gpuThermalPowerLevel = data["kgsl_thermal_pwrlevel"]
        val gpuNumPowerLevels = data["kgsl_num_pwrlevels"]
        val gpuThermalZones = data.keys.filter { it.startsWith("thermal_zone") && it.endsWith("_type") }
            .mapNotNull { typeKey ->
                val type = data[typeKey].orEmpty()
                if (type.contains("gpu", true) || type.contains("adreno", true) || type.contains("kgsl", true)) {
                    val zone = typeKey.removeSuffix("_type")
                    "${zone}=${clean(type)}:${clean(data["${zone}_temp"] ?: "UNAVAILABLE")}"
                } else null
            }.joinToString(",")
        result += "gpu_freq_raw=${gpuFreq?.let(::clean) ?: "UNAVAILABLE"}"
        result += "gpu_freq_hz=${currentHz?.toString() ?: "UNAVAILABLE"}"
        result += "gpu_target_freq_hz=${targetHz?.toString() ?: "UNAVAILABLE"}"
        result += "gpu_min_freq_hz=${minHz?.toString() ?: "UNAVAILABLE"}"
        result += "gpu_max_freq_hz=${maxHz?.toString() ?: "UNAVAILABLE"}"
        result += "gpu_governor=${gpuGovernor?.let(::clean) ?: "UNAVAILABLE"}"
        result += "gpu_available_frequencies=${gpuAvailableFreq?.let(::clean) ?: "UNAVAILABLE"}"
        result += "gpu_throttling=${gpuThrottle?.let(::clean) ?: "UNAVAILABLE"}"
        result += "gpu_power_level=${gpuPowerLevel?.let(::clean) ?: "UNAVAILABLE"}"
        result += "gpu_thermal_power_level=${gpuThermalPowerLevel?.let(::clean) ?: "UNAVAILABLE"}"
        result += "gpu_num_power_levels=${gpuNumPowerLevels?.let(::clean) ?: "UNAVAILABLE"}"
        result += "gpu_thermal_zones=${gpuThermalZones.ifBlank { "UNAVAILABLE" }}"
        result += "gpu_clock_stats=${data["kgsl_gpu_clock_stats"]?.let(::clean) ?: "UNAVAILABLE"}"
        result += "gpu_freq_pct_of_max=${if (currentHz != null && maxHz != null) fmt(currentHz.toDouble() * 100.0 / maxHz) else "UNAVAILABLE"}"
        result += "gpu_freq_source=${if (gpuFreq == null) "UNAVAILABLE" else "sysfs_devfreq_or_kgsl"}"

        var htpFound = false
        var htpUtilFound = false
        data.filterKeys { it.startsWith("devfreq_") && (it.contains("cdsp") || it.contains("htp") || it.contains("npu")) }
            .forEach { (key, value) ->
                htpFound = true
                result += "${key}=${clean(value)}"
                if (key.endsWith("_busy_time")) {
                    val device = key.removeSuffix("_busy_time")
                    val busy = value.toLongOrNull()
                    val total = data["${device}_total_time"]?.toLongOrNull()
                    if (busy != null && total != null) {
                        val utilization = counterUtil(device, busy to total)
                        if (utilization != null) {
                            result += "${device}_util_pct=$utilization"
                            htpUtilFound = true
                        }
                    }
                }
            }
        result += "htp_devfreq=${if (htpFound) "present" else "unavailable"}"
        result += "htp_util_pct=${if (htpUtilFound) "available" else "unavailable"}"

        val zones = data.filterKeys { it.startsWith("thermal_zone") }
            .entries.joinToString(",") { "${it.key}=${clean(it.value)}" }
        result += "thermal_sysfs=${zones.ifBlank { "unavailable" }}"

        val memInfo = data["proc_meminfo"].orEmpty()
        val memTotal = Regex("MemTotal:\\s*(\\d+)").find(memInfo)?.groupValues?.getOrNull(1)
        val memAvailable = Regex("MemAvailable:\\s*(\\d+)").find(memInfo)?.groupValues?.getOrNull(1)
        result += "proc_mem_total_kb=${memTotal ?: "unavailable"}"
        result += "proc_mem_available_kb=${memAvailable ?: "unavailable"}"
        result += "root_metrics=${if (data.isEmpty()) "unavailable" else "available"}"
        return result
    }

    private data class CpuSnapshot(val total: Long, val idle: Long, val cores: Map<String, Pair<Long, Long>>)

    private fun parseCpu(raw: String): CpuSnapshot? {
        if (raw.isBlank()) return null
        val rows = raw.split(Regex(",(?=cpu[0-9 ]|cpu )"))
        var total: Long? = null
        var idle: Long? = null
        val cores = linkedMapOf<String, Pair<Long, Long>>()
        rows.forEach { row ->
            val tokens = row.trim().split(Regex("\\s+"))
            val name = tokens.firstOrNull() ?: return@forEach
            if (name != "cpu" && !name.matches(Regex("cpu[0-9]+"))) return@forEach
            val values = tokens.drop(1).mapNotNull { it.toLongOrNull() }
            if (values.size < 4) return@forEach
            val all = values.take(8).sum()
            val idleValue = values[3] + (values.getOrNull(4) ?: 0L)
            if (name == "cpu") {
                total = all
                idle = idleValue
            } else cores[name] = all to idleValue
        }
        return if (total != null && idle != null) CpuSnapshot(total!!, idle!!, cores) else null
    }

    private fun formatCpu(current: CpuSnapshot, previous: CpuSnapshot?): String {
        if (previous == null) return "cpu_pct=warming_up;cpu_core_pct=warming_up"
        fun pct(now: Pair<Long, Long>, before: Pair<Long, Long>): String {
            val totalDelta = (now.first - before.first).coerceAtLeast(0L)
            val idleDelta = (now.second - before.second).coerceAtLeast(0L)
            return if (totalDelta == 0L) "unavailable"
            else fmt((totalDelta - idleDelta).coerceIn(0L, totalDelta) * 100.0 / totalDelta)
        }
        val overall = pct(current.total to current.idle, previous.total to previous.idle)
        val perCore = current.cores.mapNotNull { (name, counters) ->
            previous.cores[name]?.let { "$name=${pct(counters, it)}" }
        }.joinToString(",").ifBlank { "unavailable" }
        return "cpu_pct=$overall;cpu_core_pct=$perCore"
    }

    private fun parseCounterPair(raw: String?): Pair<Long, Long>? {
        val values = raw?.trim()?.split(Regex("\\s+"))?.mapNotNull { it.toLongOrNull() }
        return if (values != null && values.size >= 2) values[0] to values[1] else null
    }

    private fun counterUtil(key: String, current: Pair<Long, Long>?): String? {
        if (current == null) return null
        val previous = previousDevfreqCounters.put(key, current) ?: return null
        val busyDelta = (current.first - previous.first).coerceAtLeast(0L)
        val totalDelta = (current.second - previous.second).coerceAtLeast(0L)
        if (totalDelta == 0L) return null
        return fmt(busyDelta.coerceAtMost(totalDelta) * 100.0 / totalDelta)
    }

    private fun closeRoot() {
        runCatching { rootReader?.close() }
        rootReader = null
        runCatching { rootSession?.close() }
        rootSession = null
    }

    private fun clean(value: String): String =
        value.replace(';', '_').replace(',', '_').replace('\n', '_').replace('\r', '_').take(2048)

    private fun fmt(value: Double): String = String.format(Locale.US, "%.1f", value)
}
