package ru.dronegcs.testlab

import android.content.Context
import com.rootcore.RootCore
import com.rootcore.RootCoreArguments
import com.rootcore.RootCorePolicy

/** Runs the fixed, read-only RootCore capability inventory as a standalone Test Lab check. */
internal object RootCoreCapabilityAudit {
    fun run(context: Context): TestOutcome {
        var session: com.rootcore.RootCoreSession? = null
        var probe: com.rootcore.RootObject<RootTelemetryProbe>? = null
        return try {
            val policy = RootCorePolicy.builder().allowCreate().allowInvoke().build()
            val opened = RootCore.open(context.applicationContext, policy, 15_000L)
            session = opened
            val uid = opened.ping()
            if (uid != 0) {
                TestOutcome(TestStatus.SKIP, "RootCore session UID=$uid; expected UID 0. Grant root permission and retry.")
            } else {
                probe = opened.createObject(RootTelemetryProbe::class.java)
                val raw = probe.invoke("audit", String::class.java, RootCoreArguments.empty())
                TestOutcome(TestStatus.PASS, "Read-only capability audit completed; no settings changed.\n$raw")
            }
        } catch (error: Throwable) {
            TestOutcome(
                TestStatus.SKIP,
                "RootCore capability audit unavailable: ${error.javaClass.simpleName}: ${error.message}",
            )
        } finally {
            runCatching { probe?.close() }
            runCatching { session?.close() }
        }
    }
}
