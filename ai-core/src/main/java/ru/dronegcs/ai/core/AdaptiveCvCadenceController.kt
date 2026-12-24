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
    private var detectorRunCount = 0L
    private var detectorSkipCount = 0L
    private var forcedDetectorCount = 0L
    private var lastDetectorDecision = "initial_forced"
    private var lastTrackingResetReason = "initial"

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
        if (timestampNs <= 0L) {
            detectorRunCount++
            lastDetectorDecision = "invalid_or_zero_timestamp_run"
            return true
        }
        if (forceDetectorOnNextFrame) {
            forceDetectorOnNextFrame = false
            lastDetectionNs = timestampNs
            detectorRunCount++
            forcedDetectorCount++
            lastDetectorDecision = "forced_reacquisition"
            return true
        }
        if (lastDetectionNs != 0L && timestampNs <= lastDetectionNs) {
            lastDetectionNs = 0L
            lastDetectorDecision = "timestamp_reset"
        }
        val stableMode = stableTracking && timestampNs >= boostUntilNs
        val interval = if (stableMode) stableDetectorIntervalNs else searchDetectorIntervalNs
        if (lastDetectionNs != 0L && timestampNs - lastDetectionNs < interval) {
            detectorSkipCount++
            lastDetectorDecision = if (stableMode) "stable_interval_skip" else "search_interval_skip"
            return false
        }
        lastDetectionNs = timestampNs
        detectorRunCount++
        lastDetectorDecision = if (stableMode) "stable_interval_elapsed" else "search_interval_elapsed"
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
            lastTrackingResetReason = "gmc_motion_boost"
        }
        val activeTracks = trackIdsByClass.filterValues { it.isNotEmpty() }
        if (detectorExecuted && yoloCandidateClassIds.any { it !in activeTracks }) {
            // A detector candidate without a corresponding track is evidence that
            // association is weak for that class; do not lower detector cadence.
            stableSinceNs = 0L
            stableTracking = false
            forceDetectorOnNextFrame = true
            lastTrackingResetReason = "yolo_candidate_without_track"
        }
        if (activeTracks.isEmpty()) {
            stableSinceNs = 0L
            lastTrackIdsByClass = emptyMap()
            stableTracking = false
            forceDetectorOnNextFrame = true
            lastTrackingResetReason = "no_active_tracks"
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
            lastTrackingResetReason = "track_id_or_class_continuity_lost"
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
        detectorRunCount = 0L
        detectorSkipCount = 0L
        forcedDetectorCount = 0L
        lastDetectorDecision = "initial_forced"
        lastTrackingResetReason = "reset"
    }

    @Synchronized
    fun diagnosticsSnapshot(timestampNs: Long): String {
        val stableMode = stableTracking && timestampNs >= boostUntilNs
        val trackerInterval = if (stableMode) stableTrackerIntervalNs else searchTrackerIntervalNs
        val detectorInterval = if (stableMode) stableDetectorIntervalNs else searchDetectorIntervalNs
        return "tracker_interval_ms=%.2f;detector_interval_ms=%.2f;stable=$stableTracking;forced_next_detector=$forceDetectorOnNextFrame;boost_remaining_ms=%.1f;detector_runs=$detectorRunCount;detector_skips=$detectorSkipCount;detector_forced=$forcedDetectorCount;detector_last_decision=$lastDetectorDecision;tracking_reset_reason=$lastTrackingResetReason".format(
            java.util.Locale.US,
            trackerInterval / 1_000_000.0,
            detectorInterval / 1_000_000.0,
            (boostUntilNs - timestampNs).coerceAtLeast(0L) / 1_000_000.0,
        )
    }

    fun isStableTracking(): Boolean = stableTracking
}
