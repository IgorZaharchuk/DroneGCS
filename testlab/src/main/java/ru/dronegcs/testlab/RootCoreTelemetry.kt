package ru.dronegcs.testlab

import android.content.Context
import com.rootcore.RootCore
import com.rootcore.RootCoreArguments
import com.rootcore.RootCorePolicy
import com.rootcore.RootCoreSession
import com.rootcore.RootObject
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/** Optional privileged backend; only the app-owned read-only probe is invoked. */
internal class RootCoreTelemetry(context: Context) : AutoCloseable {
    private val appContext = context.applicationContext
    private val executor: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "RootCore-Telemetry").apply { isDaemon = true }
        }

    @Volatile private var session: RootCoreSession? = null
    @Volatile private var probe: RootObject<RootTelemetryProbe>? = null
    @Volatile private var closed = false
    private var nextConnectAttemptAtMs = 0L
    private var lastFailureStatus: String? = null

    fun start(onUpdate: (status: String, snapshot: String?) -> Unit) {
        executor.scheduleWithFixedDelay({ poll(onUpdate) }, 0L, ROOT_POLL_INTERVAL_MS, TimeUnit.MILLISECONDS)
    }

    private fun poll(onUpdate: (status: String, snapshot: String?) -> Unit) {
        if (closed) return

        val currentProbe = probe
        if (session == null || currentProbe == null || currentProbe.isClosed) {
            if (System.nanoTime() / 1_000_000L < nextConnectAttemptAtMs) return
            if (!connect(onUpdate)) return
        }

        if (closed) return
        val activeProbe = probe ?: return
        try {
            val raw = activeProbe.invoke("snapshot", String::class.java, RootCoreArguments.empty())
            lastFailureStatus = null
            onUpdate("RootCore: UID 0 · снимок обновлён", raw)
        } catch (error: Throwable) {
            invalidateSession()
            nextConnectAttemptAtMs = System.nanoTime() / 1_000_000L + RECONNECT_DELAY_MS
            val status = "RootCore: Binder-сессия потеряна (${error.javaClass.simpleName}: ${error.message}); переподключение через ${RECONNECT_DELAY_MS / 1000} с"
            if (status != lastFailureStatus) {
                lastFailureStatus = status
                onUpdate(status, null)
            }
        }
    }

    private fun connect(onUpdate: (status: String, snapshot: String?) -> Unit): Boolean {
        var candidateSession: RootCoreSession? = null
        var candidateProbe: RootObject<RootTelemetryProbe>? = null
        return try {
            val policy = RootCorePolicy.builder().allowCreate().allowInvoke().build()
            val opened = RootCore.open(appContext, policy, 15_000L)
            candidateSession = opened
            if (closed) {
                runCatching { opened.close() }
                return false
            }

            val uid = opened.ping()
            if (uid != 0) {
                runCatching { opened.close() }
                nextConnectAttemptAtMs = System.nanoTime() / 1_000_000L + DENIED_RETRY_DELAY_MS
                onUpdate("RootCore: подключён, но UID=$uid (ожидался 0)", null)
                return false
            }

            val createdProbe = opened.createObject(RootTelemetryProbe::class.java)
            candidateProbe = createdProbe
            if (closed) {
                runCatching { createdProbe.close() }
                runCatching { opened.close() }
                return false
            }

            session = opened
            probe = createdProbe
            candidateSession = null
            candidateProbe = null
            nextConnectAttemptAtMs = 0L
            lastFailureStatus = null
            onUpdate("RootCore: UID 0, расширенная телеметрия активна", null)
            true
        } catch (error: Throwable) {
            runCatching { candidateProbe?.close() }
            runCatching { candidateSession?.close() }
            session = null
            probe = null
            nextConnectAttemptAtMs = System.nanoTime() / 1_000_000L + DENIED_RETRY_DELAY_MS
            val status = "RootCore недоступен/отказ: ${error.javaClass.simpleName}: ${error.message}; повторная проверка через ${DENIED_RETRY_DELAY_MS / 1000} с"
            if (status != lastFailureStatus) {
                lastFailureStatus = status
                onUpdate(status, null)
            }
            false
        }
    }

    /**
     * On-demand, read-only KGSL/sysfs/debugfs inventory for GPU scheduler research.
     * Runs on the same serialized RootCore executor as periodic telemetry.
     */
    fun gpuDriverAudit(): String {
        val future = executor.submit<String> {
            if (closed) return@submit "ROOTCORE_GPU_AUDIT_UNAVAILABLE | telemetry closed"
            if (session == null || probe == null || probe?.isClosed == true) {
                var connectStatus = "RootCore: соединение не установлено"
                val connected = connect { status, _ -> connectStatus = status }
                if (!connected) return@submit "ROOTCORE_GPU_AUDIT_UNAVAILABLE | $connectStatus"
            }
            val activeProbe = probe ?: return@submit "ROOTCORE_GPU_AUDIT_UNAVAILABLE | probe unavailable"
            activeProbe.invoke("audit", String::class.java, RootCoreArguments.empty())
        }
        return try {
            future.get(20L, TimeUnit.SECONDS)
        } catch (error: Throwable) {
            "ROOTCORE_GPU_AUDIT_ERROR | ${error.javaClass.simpleName}: ${error.message}"
        }
    }

    /** One read-only KGSL sample, serialized with all other RootCore calls. */
    fun gpuLoadSample(): String {
        val future = executor.submit<String> {
            if (closed) return@submit "ROOTCORE_GPU_SAMPLE_UNAVAILABLE | telemetry closed"
            if (session == null || probe == null || probe?.isClosed == true) {
                var connectStatus = "RootCore: соединение не установлено"
                val connected = connect { status, _ -> connectStatus = status }
                if (!connected) return@submit "ROOTCORE_GPU_SAMPLE_UNAVAILABLE | $connectStatus"
            }
            val activeProbe = probe ?: return@submit "ROOTCORE_GPU_SAMPLE_UNAVAILABLE | probe unavailable"
            activeProbe.invoke("gpuLoadSample", String::class.java, RootCoreArguments.empty())
        }
        return try {
            future.get(5L, TimeUnit.SECONDS)
        } catch (error: Throwable) {
            "ROOTCORE_GPU_SAMPLE_ERROR | ${error.javaClass.simpleName}: ${error.message}"
        }
    }

    /** One bounded SurfaceFlinger snapshot through the existing UID-0 RootCore session. */
    fun surfaceFlingerSnapshot(): String {
        val future = executor.submit<String> {
            if (closed) return@submit "ROOTCORE_SURFACEFLINGER_UNAVAILABLE | telemetry closed"
            if (session == null || probe == null || probe?.isClosed == true) {
                var connectStatus = "RootCore: соединение не установлено"
                val connected = connect { status, _ -> connectStatus = status }
                if (!connected) return@submit "ROOTCORE_SURFACEFLINGER_UNAVAILABLE | $connectStatus"
            }
            val activeProbe = probe ?: return@submit "ROOTCORE_SURFACEFLINGER_UNAVAILABLE | probe unavailable"
            activeProbe.invoke("surfaceFlingerSnapshot", String::class.java, RootCoreArguments.empty())
        }
        return try {
            future.get(12L, TimeUnit.SECONDS)
        } catch (error: Throwable) {
            "ROOTCORE_SURFACEFLINGER_ERROR | ${error.javaClass.simpleName}: ${error.message}"
        }
    }

    private fun invalidateSession() {
        val oldProbe = probe
        val oldSession = session
        probe = null
        session = null
        runCatching { oldProbe?.close() }
        runCatching { oldSession?.close() }
    }

    override fun close() {
        closed = true
        executor.shutdownNow()
        invalidateSession()
    }

    private companion object {
        // Refresh privileged /proc/stat often enough for short benchmark sampling windows.
        const val ROOT_POLL_INTERVAL_MS = 250L
        const val RECONNECT_DELAY_MS = 2_000L
        const val DENIED_RETRY_DELAY_MS = 10_000L
    }
}
