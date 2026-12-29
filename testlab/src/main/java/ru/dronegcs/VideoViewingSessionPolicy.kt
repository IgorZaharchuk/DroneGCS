package ru.dronegcs

/**
 * Monotonic-clock policy for one Test Lab video test/preview phase.
 * Each phase gets an independent budget of strictly less than one minute.
 */
internal object VideoViewingSessionPolicy {
    const val MAX_DURATION_MS = 60_000L

    fun hasTimeRemaining(startedAtElapsedMs: Long, nowElapsedMs: Long): Boolean =
        startedAtElapsedMs > 0L &&
            nowElapsedMs >= startedAtElapsedMs &&
            nowElapsedMs - startedAtElapsedMs < MAX_DURATION_MS
}
