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
    /** Number of consecutive result updates allowed to miss a prior class/ID set. */
    private val continuityMissGraceResults: Int = 1,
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
    private var continuityMissStreak = 0
    private var lastUntrackedYoloCandidateClassCount = 0
    @Volatile private var diagnosticTrackerIntervalNs: Long? = null
    @Volatile private var diagnosticDetectorIntervalNs: Long? = null

    init {
        require(searchTrackerIntervalNs > 0L && stableTrackerIntervalNs >= searchTrackerIntervalNs)
        require(searchDetectorIntervalNs > 0L && stableDetectorIntervalNs >= searchDetectorIntervalNs)
        require(stableAfterNs > 0L && motionBoostThresholdPx > 0f && motionBoostHoldNs > 0L)
        require(continuityMissGraceResults >= 0)
    }

    @Synchronized
    fun shouldSubmitFrame(timestampNs: Long): Boolean {
        if (timestampNs < 0L) return false
        if (lastSubmittedNs != Long.MIN_VALUE && timestampNs <= lastSubmittedNs) {
            resetLocked()
        }
        val interval = diagnosticTrackerIntervalNs
            ?: if (stableTracking && timestampNs >= boostUntilNs) stableTrackerIntervalNs else searchTrackerIntervalNs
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
        if (forceDetectorOnNextFrame &&
            (diagnosticDetectorIntervalNs == null || lastDetectionNs == 0L)
        ) {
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
        val interval = diagnosticDetectorIntervalNs ?: if (stableMode) stableDetectorIntervalNs else searchDetectorIntervalNs
        if (lastDetectionNs != 0L && timestampNs - lastDetectionNs < interval) {
            detectorSkipCount++
            lastDetectorDecision = if (stableMode) "stable_interval_skip" else "search_interval_skip"
            return false
        }
        lastDetectionNs = timestampNs
        if (diagnosticDetectorIntervalNs != null) forceDetectorOnNextFrame = false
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
            continuityMissStreak = 0
            forceDetectorOnNextFrame = true
            lastTrackingResetReason = "gmc_motion_boost"
        }
        val activeTracks = trackIdsByClass.filterValues { it.isNotEmpty() }
        // YOLO candidates are reported before Rust association. An unmatched
        // candidate is not a lost track: it may be a duplicate, low-quality box,
        // or a background object in a dense scene. Keep it as diagnostic data,
        // but never force the next detector run from this signal alone.
        lastUntrackedYoloCandidateClassCount = if (detectorExecuted) {
            yoloCandidateClassIds.count { it !in activeTracks }
        } else {
            0
        }
        if (activeTracks.isEmpty()) {
            stableSinceNs = 0L
            lastTrackIdsByClass = emptyMap()
            stableTracking = false
            continuityMissStreak = 0
            forceDetectorOnNextFrame = true
            lastTrackingResetReason = "no_active_tracks"
            return
        }
        if (timestampNs < boostUntilNs) {
            stableSinceNs = 0L
            stableTracking = false
            continuityMissStreak = 0
            lastTrackIdsByClass = activeTracks
            return
        }
        // A single missing class/ID update can be caused by occlusion or a
        // short tracker hand-off. Keep the previous identity snapshot during
        // this grace result; only persistent loss triggers detector reacquisition.
        val hasPreviousTracks = lastTrackIdsByClass.isNotEmpty()
        val continuous = hasPreviousTracks &&
            lastTrackIdsByClass.all { (classId, previousIds) ->
                val currentIds = activeTracks[classId].orEmpty()
                currentIds.isNotEmpty() && previousIds.intersect(currentIds).isNotEmpty()
            }
        if (hasPreviousTracks && !continuous) {
            continuityMissStreak++
            if (continuityMissStreak <= continuityMissGraceResults) {
                lastTrackingResetReason = "continuity_miss_grace"
                return
            }
            forceDetectorOnNextFrame = true
            lastTrackingResetReason = "track_id_or_class_continuity_lost"
            stableSinceNs = timestampNs
            stableTracking = false
            continuityMissStreak = 0
            lastTrackIdsByClass = activeTracks
            return
        }
        continuityMissStreak = 0
        if (!continuous || stableSinceNs == 0L || timestampNs <= stableSinceNs) {
            stableSinceNs = timestampNs
            stableTracking = false
        } else if (timestampNs - stableSinceNs >= stableAfterNs) {
            stableTracking = true
        }
        lastTrackIdsByClass = activeTracks
    }

    /**
     * Diagnostic-only fixed cadence override for controlled GMC A/B runs.
     * 20 Hz tracker pairs with 10 Hz detector; 15 Hz pairs with 5 Hz.
     * Passing null restores the normal adaptive controller.
     */
    @Synchronized
    fun setDiagnosticCadence(trackerHz: Int?, detectorHz: Int?) {
        require((trackerHz == null) == (detectorHz == null))
        if (trackerHz == null) {
            diagnosticTrackerIntervalNs = null
            diagnosticDetectorIntervalNs = null
        } else {
            val resolvedDetectorHz = requireNotNull(detectorHz)
            require(trackerHz in 1..60 && resolvedDetectorHz in 1..30)
            diagnosticTrackerIntervalNs = 1_000_000_000L / trackerHz
            diagnosticDetectorIntervalNs = 1_000_000_000L / resolvedDetectorHz
        }
        resetLocked()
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
        continuityMissStreak = 0
        lastUntrackedYoloCandidateClassCount = 0
    }

    @Synchronized
    fun diagnosticsSnapshot(timestampNs: Long): String {
        val stableMode = stableTracking && timestampNs >= boostUntilNs
        val trackerInterval = diagnosticTrackerIntervalNs
            ?: if (stableMode) stableTrackerIntervalNs else searchTrackerIntervalNs
        val detectorInterval = diagnosticDetectorIntervalNs
            ?: if (stableMode) stableDetectorIntervalNs else searchDetectorIntervalNs
        return "tracker_interval_ms=%.2f;detector_interval_ms=%.2f;stable=$stableTracking;forced_next_detector=$forceDetectorOnNextFrame;boost_remaining_ms=%.1f;detector_runs=$detectorRunCount;detector_skips=$detectorSkipCount;detector_forced=$forcedDetectorCount;detector_last_decision=$lastDetectorDecision;tracking_reset_reason=$lastTrackingResetReason;continuity_miss_streak=$continuityMissStreak;untracked_yolo_candidate_classes=$lastUntrackedYoloCandidateClassCount".format(
            java.util.Locale.US,
            trackerInterval / 1_000_000.0,
            detectorInterval / 1_000_000.0,
            (boostUntilNs - timestampNs).coerceAtLeast(0L) / 1_000_000.0,
        )
    }

    fun isStableTracking(): Boolean = stableTracking
}
