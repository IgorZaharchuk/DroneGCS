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

    fun start(onUpdate: (status: String, snapshot: String?) -> Unit) {
        executor.execute {
            if (closed) return@execute
            try {
                val policy = RootCorePolicy.builder().allowCreate().allowInvoke().build()
                val opened = RootCore.open(appContext, policy, 15_000L)
                session = opened
                val uid = opened.ping()
                if (uid != 0) {
                    onUpdate("RootCore: подключён, но UID=$uid (ожидался 0)", null)
                    return@execute
                }
                val remoteProbe = opened.createObject(RootTelemetryProbe::class.java)
                probe = remoteProbe
                onUpdate("RootCore: UID 0, расширенная телеметрия активна", null)
                executor.scheduleAtFixedRate({
                    if (closed) return@scheduleAtFixedRate
                    try {
                        val raw = remoteProbe.invoke("snapshot", String::class.java, RootCoreArguments.empty())
                        onUpdate("RootCore: UID 0 · снимок обновлён", raw)
                    } catch (error: Throwable) {
                        onUpdate("RootCore ошибка: ${error.javaClass.simpleName}: ${error.message}", null)
                    }
                }, 0L, 1L, TimeUnit.SECONDS)
            } catch (error: Throwable) {
                onUpdate("RootCore недоступен/отказ: ${error.javaClass.simpleName}: ${error.message}", null)
            }
        }
    }

    override fun close() {
        closed = true
        val currentProbe = probe
        val currentSession = session
        probe = null
        session = null
        executor.execute {
            runCatching { currentProbe?.close() }
            runCatching { currentSession?.close() }
        }
        executor.shutdown()
    }
}
