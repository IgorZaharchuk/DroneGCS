package ru.dronegcs.ai.core

/**
 * Separates camera cadence from CV cadence. After a continuous track is acquired,
 * tracker and detector intervals ramp independently and linearly from search to
 * stable cadence. Camera capture/presentation remains outside this controller.
 */
class AdaptiveCvCadenceController(
    private val searchTrackerIntervalNs: Long = 50_000_000L,
    private val stableTrackerIntervalNs: Long = 66_666_667L,
    private val searchDetectorIntervalNs: Long = 100_000_000L,
    private val stableDetectorIntervalNs: Long = 200_000_000L,
    private val stableRampDurationNs: Long = 2_000_000_000L,
    private val motionBoostThresholdPx: Float = 8f,
    private val motionBoostHoldNs: Long = 1_000_000_000L,
    /** Disabled only by the isolated fixed-rate A/B reference run. */
    private val forceReacquisitionOnTrackLoss: Boolean = true,
    /** Number of consecutive result updates allowed to miss a prior class/ID set. */
    private val continuityMissGraceResults: Int = 1,
    /** Optional fixed-rate reference cadence. When set, timestamp credit is accumulated
     * across source frames so fractional frame ratios (e.g. 20 Hz on a 30 fps source)
     * are represented without quantizing every 50 ms target to every second frame.
     */
    private val fixedTrackerIntervalNs: Long? = null,
    private val fixedDetectorIntervalNs: Long? = null,
) {
    private var lastSubmittedNs = Long.MIN_VALUE
    private var lastTrackerInputNs = Long.MIN_VALUE
    private var trackerCreditNs = 0L
    private var lastDetectorInputNs = Long.MIN_VALUE
    private var detectorCreditNs = 0L
    private val fixedRateMode = fixedTrackerIntervalNs != null && fixedDetectorIntervalNs != null
    private var lastDetectionNs = Long.MIN_VALUE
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
    private var noTrackSearchMode = false
    private var lastUntrackedYoloCandidateClassCount = 0

    init {
        require(searchTrackerIntervalNs > 0L && stableTrackerIntervalNs >= searchTrackerIntervalNs)
        require(searchDetectorIntervalNs > 0L && stableDetectorIntervalNs >= searchDetectorIntervalNs)
        require(stableRampDurationNs > 0L && motionBoostThresholdPx > 0f && motionBoostHoldNs > 0L)
        require(continuityMissGraceResults >= 0)
        require((fixedTrackerIntervalNs == null) == (fixedDetectorIntervalNs == null)) {
            "Fixed tracker and detector intervals must be supplied together"
        }
        require(fixedTrackerIntervalNs == null || fixedTrackerIntervalNs > 0L)
        require(fixedDetectorIntervalNs == null || fixedDetectorIntervalNs > 0L)
    }

    @Synchronized
    fun shouldSubmitFrame(timestampNs: Long): Boolean {
        if (timestampNs < 0L) return false
        if (lastTrackerInputNs != Long.MIN_VALUE && timestampNs <= lastTrackerInputNs) resetLocked()
        val previousInputNs = lastTrackerInputNs
        lastTrackerInputNs = timestampNs
        if (fixedRateMode) {
            val interval = fixedTrackerIntervalNs!!
            if (previousInputNs == Long.MIN_VALUE) {
                lastSubmittedNs = timestampNs
                return true
            }
            val accumulated = trackerCreditNs + (timestampNs - previousInputNs)
            if (accumulated < interval) {
                trackerCreditNs = accumulated
                return false
            }
            trackerCreditNs = accumulated % interval
            lastSubmittedNs = timestampNs
            return true
        }
        val interval = interpolatedInterval(
            searchTrackerIntervalNs,
            stableTrackerIntervalNs,
            cadenceProgress(timestampNs),
        )
        if (lastSubmittedNs != Long.MIN_VALUE && timestampNs - lastSubmittedNs < interval) return false
        lastSubmittedNs = timestampNs
        return true
    }

    @Synchronized
    fun shouldRunDetector(timestampNs: Long): Boolean {
        if (timestampNs < 0L) {
            detectorRunCount++
            lastDetectorDecision = "invalid_timestamp_run"
            return true
        }
        if (lastDetectorInputNs != Long.MIN_VALUE && timestampNs <= lastDetectorInputNs) {
            lastDetectorInputNs = Long.MIN_VALUE
            detectorCreditNs = 0L
            lastDetectionNs = Long.MIN_VALUE
            forceDetectorOnNextFrame = true
            lastDetectorDecision = "timestamp_reset"
        }
        val previousInputNs = lastDetectorInputNs
        lastDetectorInputNs = timestampNs
        if (forceDetectorOnNextFrame) {
            forceDetectorOnNextFrame = false
            lastDetectionNs = timestampNs
            detectorCreditNs = 0L
            detectorRunCount++
            forcedDetectorCount++
            lastDetectorDecision = "forced_reacquisition"
            return true
        }
        if (fixedRateMode) {
            val interval = fixedDetectorIntervalNs!!
            val deltaNs = if (previousInputNs == Long.MIN_VALUE) 0L else timestampNs - previousInputNs
            val accumulated = detectorCreditNs + deltaNs
            if (accumulated < interval) {
                detectorCreditNs = accumulated
                detectorSkipCount++
                lastDetectorDecision = "fixed_interval_skip"
                return false
            }
            detectorCreditNs = accumulated % interval
            lastDetectionNs = timestampNs
            detectorRunCount++
            lastDetectorDecision = "fixed_interval_elapsed"
            return true
        }
        if (lastDetectionNs != Long.MIN_VALUE && timestampNs <= lastDetectionNs) {
            lastDetectionNs = Long.MIN_VALUE
            lastDetectorDecision = "timestamp_reset"
        }
        val progress = cadenceProgress(timestampNs)
        val interval = interpolatedInterval(
            searchDetectorIntervalNs,
            stableDetectorIntervalNs,
            progress,
        )
        if (lastDetectionNs != Long.MIN_VALUE && timestampNs - lastDetectionNs < interval) {
            detectorSkipCount++
            lastDetectorDecision = if (progress >= 1f) "stable_interval_skip"
                else if (progress > 0f) "ramp_interval_skip" else "search_interval_skip"
            return false
        }
        lastDetectionNs = timestampNs
        detectorRunCount++
        lastDetectorDecision = if (progress >= 1f) "stable_interval_elapsed"
            else if (progress > 0f) "ramp_interval_elapsed" else "search_interval_elapsed"
        return true
    }

    @Synchronized
    fun onTrackingResult(
        timestampNs: Long,
        trackIdsByClass: Map<Int, Set<Long>>,
        motionMagnitudePx: Float = 0f,
        detectorExecuted: Boolean = true,
        yoloCandidateClassIds: Set<Int> = emptySet(),
        exitedTrackIds: Set<Long> = emptySet(),
        reassignedTrackIds: Map<Long, Long> = emptyMap(),
    ) {
        if (motionMagnitudePx.isFinite() && motionMagnitudePx >= motionBoostThresholdPx) {
            boostUntilNs = maxOf(boostUntilNs, timestampNs + motionBoostHoldNs)
            stableSinceNs = 0L
            stableTracking = false
            continuityMissStreak = 0
            forceDetectorOnNextFrame = forceReacquisitionOnTrackLoss
            lastTrackingResetReason = "gmc_motion_boost"
        }
        val activeTracks = trackIdsByClass.filterValues { it.isNotEmpty() }
        // Unmatched YOLO candidates are diagnostic only: a raw candidate is not
        // proof that an existing tracked object was lost.
        lastUntrackedYoloCandidateClassCount = if (detectorExecuted) {
            yoloCandidateClassIds.count { it !in activeTracks }
        } else 0

        if (activeTracks.isEmpty()) {
            val wasAlreadySearching = noTrackSearchMode
            val previousIds = lastTrackIdsByClass.values.flatten().toSet()
            val allPreviousTracksExited = previousIds.isNotEmpty() &&
                previousIds.all { it in exitedTrackIds }
            stableSinceNs = 0L
            lastTrackIdsByClass = emptyMap()
            stableTracking = false
            continuityMissStreak = 0
            noTrackSearchMode = true
            forceDetectorOnNextFrame = when {
                allPreviousTracksExited -> false
                previousIds.isNotEmpty() -> forceReacquisitionOnTrackLoss
                else -> forceReacquisitionOnTrackLoss && !wasAlreadySearching && lastDetectionNs == Long.MIN_VALUE
            }
            lastTrackingResetReason = when {
                allPreviousTracksExited -> "all_tracks_exited_fov_scan"
                previousIds.isNotEmpty() -> "tracks_lost_inside_fov"
                else -> "searching_for_new_tracks"
            }
            return
        }
        noTrackSearchMode = false
        if (timestampNs < boostUntilNs) {
            stableSinceNs = 0L
            stableTracking = false
            continuityMissStreak = 0
            lastTrackIdsByClass = activeTracks
            return
        }

        val previousTrackIdsByClass = lastTrackIdsByClass.mapValues { (_, ids) ->
            ids.filterNot { it in exitedTrackIds }
                .map { reassignedTrackIds[it] ?: it }
                .toSet()
        }.filterValues { it.isNotEmpty() }
        val hasPreviousTracks = previousTrackIdsByClass.isNotEmpty()
        val continuous = hasPreviousTracks &&
            previousTrackIdsByClass.all { (classId, previousIds) ->
                val currentIds = activeTracks[classId].orEmpty()
                currentIds.isNotEmpty() && previousIds.intersect(currentIds).isNotEmpty()
            }
        if (hasPreviousTracks && !continuous) {
            continuityMissStreak++
            if (continuityMissStreak <= continuityMissGraceResults) {
                lastTrackingResetReason = "continuity_miss_grace"
                return
            }
            forceDetectorOnNextFrame = forceReacquisitionOnTrackLoss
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
        } else {
            stableTracking = timestampNs - stableSinceNs >= stableRampDurationNs
        }
        lastTrackIdsByClass = activeTracks
    }

    @Synchronized
    fun reset() = resetLocked()

    private fun cadenceProgress(timestampNs: Long): Float {
        if (stableSinceNs == 0L || timestampNs < boostUntilNs) return 0f
        return ((timestampNs - stableSinceNs).toDouble() / stableRampDurationNs)
            .coerceIn(0.0, 1.0).toFloat()
    }

    private fun interpolatedInterval(searchNs: Long, stableNs: Long, progress: Float): Long =
        (searchNs + (stableNs - searchNs) * progress).toLong().coerceAtLeast(searchNs)

    private fun resetLocked() {
        lastSubmittedNs = Long.MIN_VALUE
        lastTrackerInputNs = Long.MIN_VALUE
        trackerCreditNs = 0L
        lastDetectorInputNs = Long.MIN_VALUE
        detectorCreditNs = 0L
        lastDetectionNs = Long.MIN_VALUE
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
        noTrackSearchMode = false
        lastUntrackedYoloCandidateClassCount = 0
    }

    @Synchronized
    fun diagnosticsSnapshot(timestampNs: Long): String {
        val progress = cadenceProgress(timestampNs)
        val trackerInterval = fixedTrackerIntervalNs
            ?: interpolatedInterval(searchTrackerIntervalNs, stableTrackerIntervalNs, progress)
        val detectorInterval = fixedDetectorIntervalNs
            ?: interpolatedInterval(searchDetectorIntervalNs, stableDetectorIntervalNs, progress)
        val trackerTargetHz = if (fixedRateMode) 1_000_000_000.0 / trackerInterval else Double.NaN
        val detectorTargetHz = if (fixedRateMode) 1_000_000_000.0 / detectorInterval else Double.NaN
        return "cadence_mode=${if (fixedRateMode) "fixed" else "adaptive"};tracker_target_hz=${"%.2f".format(java.util.Locale.US, trackerTargetHz)};detector_target_hz=${"%.2f".format(java.util.Locale.US, detectorTargetHz)};tracker_interval_ms=%.2f;detector_interval_ms=%.2f;stable=$stableTracking;cadence_ramp=%.3f;forced_next_detector=$forceDetectorOnNextFrame;boost_remaining_ms=%.1f;detector_runs=$detectorRunCount;detector_skips=$detectorSkipCount;detector_forced=$forcedDetectorCount;detector_last_decision=$lastDetectorDecision;tracking_reset_reason=$lastTrackingResetReason;continuity_miss_streak=$continuityMissStreak;untracked_yolo_candidate_classes=$lastUntrackedYoloCandidateClassCount".format(
            java.util.Locale.US,
            trackerInterval / 1_000_000.0,
            detectorInterval / 1_000_000.0,
            progress,
            (boostUntilNs - timestampNs).coerceAtLeast(0L) / 1_000_000.0,
        )
    }

    fun isStableTracking(): Boolean = stableTracking
}
