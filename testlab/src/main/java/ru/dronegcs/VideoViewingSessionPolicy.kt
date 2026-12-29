package ru.dronegcs

/**
 * Monotonic-clock policy for the temporary Test Lab video viewing Activity.
 * A session is allowed for strictly less than one minute.
 */
internal object VideoViewingSessionPolicy {
    const val MAX_DURATION_MS = 60_000L

    fun hasTimeRemaining(startedAtElapsedMs: Long, nowElapsedMs: Long): Boolean =
        startedAtElapsedMs > 0L &&
            nowElapsedMs >= startedAtElapsedMs &&
            nowElapsedMs - startedAtElapsedMs < MAX_DURATION_MS
}
