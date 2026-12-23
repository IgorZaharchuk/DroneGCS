package ru.dronegcs.ai.core

/**
 * Separates camera cadence from CV cadence. Starts in search mode (20 Hz tracker,
 * 10 Hz detector) and reduces work after a sustained period with live tracks
 * (15 Hz tracker, 5 Hz detector). Losing all tracks immediately restores search
 * cadence. All decisions use source monotonic timestamps.
 */
class AdaptiveCvCadenceController(
    private val searchTrackerIntervalNs: Long = 50_000_000L,
    private val stableTrackerIntervalNs: Long = 66_666_667L,
    private val searchDetectorIntervalNs: Long = 100_000_000L,
    private val stableDetectorIntervalNs: Long = 200_000_000L,
    private val stableAfterNs: Long = 2_000_000_000L,
    private val motionBoostThresholdPx: Float = 8f,
    private val motionBoostHoldNs: Long = 1_000_000_000L,
) {
    private var lastSubmittedNs = Long.MIN_VALUE
    private var lastDetectionNs = 0L
    private var stableSinceNs = 0L
    private var lastTrackIdsByClass: Map<Int, Set<Long>> = emptyMap()
    @Volatile private var stableTracking = false
    private var boostUntilNs = 0L
    private var forceDetectorOnNextFrame = true

    init {
        require(searchTrackerIntervalNs > 0L && stableTrackerIntervalNs >= searchTrackerIntervalNs)
        require(searchDetectorIntervalNs > 0L && stableDetectorIntervalNs >= searchDetectorIntervalNs)
        require(stableAfterNs > 0L && motionBoostThresholdPx > 0f && motionBoostHoldNs > 0L)
    }

    @Synchronized
    fun shouldSubmitFrame(timestampNs: Long): Boolean {
        if (timestampNs < 0L) return false
        if (lastSubmittedNs != Long.MIN_VALUE && timestampNs <= lastSubmittedNs) {
            resetLocked()
        }
        val interval = if (stableTracking && timestampNs >= boostUntilNs) stableTrackerIntervalNs else searchTrackerIntervalNs
        if (lastSubmittedNs != Long.MIN_VALUE && timestampNs - lastSubmittedNs < interval) return false
        lastSubmittedNs = timestampNs
        return true
    }

    @Synchronized
    fun shouldRunDetector(timestampNs: Long): Boolean {
        if (timestampNs <= 0L) return true
        if (forceDetectorOnNextFrame) {
            forceDetectorOnNextFrame = false
            lastDetectionNs = timestampNs
            return true
        }
        if (lastDetectionNs != 0L && timestampNs <= lastDetectionNs) {
            lastDetectionNs = 0L
        }
        val interval = if (stableTracking && timestampNs >= boostUntilNs) stableDetectorIntervalNs else searchDetectorIntervalNs
        if (lastDetectionNs != 0L && timestampNs - lastDetectionNs < interval) return false
        lastDetectionNs = timestampNs
        return true
    }

    @Synchronized
    fun onTrackingResult(
        timestampNs: Long,
        trackIdsByClass: Map<Int, Set<Long>>,
        motionMagnitudePx: Float = 0f,
        detectorExecuted: Boolean = true,
        yoloCandidateClassIds: Set<Int> = emptySet(),
    ) {
        if (motionMagnitudePx.isFinite() && motionMagnitudePx >= motionBoostThresholdPx) {
            boostUntilNs = maxOf(boostUntilNs, timestampNs + motionBoostHoldNs)
            stableSinceNs = 0L
            stableTracking = false
            forceDetectorOnNextFrame = true
        }
        val activeTracks = trackIdsByClass.filterValues { it.isNotEmpty() }
        if (detectorExecuted && yoloCandidateClassIds.any { it !in activeTracks }) {
            // A detector candidate without a corresponding track is evidence that
            // association is weak for that class; do not lower detector cadence.
            stableSinceNs = 0L
            stableTracking = false
            forceDetectorOnNextFrame = true
        }
        if (activeTracks.isEmpty()) {
            stableSinceNs = 0L
            lastTrackIdsByClass = emptyMap()
            stableTracking = false
            forceDetectorOnNextFrame = true
            return
        }
        if (timestampNs < boostUntilNs) {
            stableSinceNs = 0L
            stableTracking = false
            lastTrackIdsByClass = activeTracks
            return
        }
        // Every class that was previously represented must retain at least one
        // identity. A stable car track must not hide a lost people track.
        val continuous = lastTrackIdsByClass.isNotEmpty() &&
            lastTrackIdsByClass.all { (classId, previousIds) ->
                val currentIds = activeTracks[classId].orEmpty()
                currentIds.isNotEmpty() && previousIds.intersect(currentIds).isNotEmpty()
            }
        if (!continuous && lastTrackIdsByClass.isNotEmpty()) {
            forceDetectorOnNextFrame = true
        }
        if (!continuous || stableSinceNs == 0L || timestampNs <= stableSinceNs) {
            stableSinceNs = timestampNs
            stableTracking = false
        } else if (timestampNs - stableSinceNs >= stableAfterNs) {
            stableTracking = true
        }
        lastTrackIdsByClass = activeTracks
    }

    @Synchronized
    fun reset() = resetLocked()

    private fun resetLocked() {
        lastSubmittedNs = Long.MIN_VALUE
        lastDetectionNs = 0L
        stableSinceNs = 0L
        stableTracking = false
        lastTrackIdsByClass = emptyMap()
        boostUntilNs = 0L
        forceDetectorOnNextFrame = true
    }

    fun isStableTracking(): Boolean = stableTracking
}
