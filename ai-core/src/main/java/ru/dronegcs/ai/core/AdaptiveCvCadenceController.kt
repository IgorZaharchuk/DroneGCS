package ru.dronegcs.ai.core

import kotlin.math.sqrt

/**
 * Independent adaptive schedules for confirmed-track updates and YOLO reacquisition.
 * New/unconfirmed detector candidates are diagnostics only and never affect either
 * schedule. Track urgency is derived exclusively from confirmed track motion,
 * confidence and measurements from the existing GMC/LK rows.
 */
class AdaptiveCvCadenceController(
    private val searchTrackerIntervalNs: Long = 50_000_000L,
    private val stableTrackerIntervalNs: Long = 66_666_667L,
    private val searchDetectorIntervalNs: Long = 100_000_000L,
    private val stableDetectorIntervalNs: Long = 200_000_000L,
    private val stableRampDurationNs: Long = 2_000_000_000L,
    private val highTrackSpeedNormalizedPerSecond: Float = 0.15f,
    private val uncertainConfidenceThreshold: Float = 0.50f,
    private val minimumTrackLkSupport: Int = 2,
    private val minimumTrackLkCoherence: Float = 0.30f,
    private val detectorUrgencyHoldNs: Long = 250_000_000L,
    private val forceReacquisitionOnTrackLoss: Boolean = true,
    private val continuityMissGraceResults: Int = 1,
) {
    private data class TrackSample(val x: Float, val y: Float, val timestampNs: Long)

    private var lastSubmittedNs = Long.MIN_VALUE
    private var lastTrackerInputNs = Long.MIN_VALUE
    private var lastDetectorInputNs = Long.MIN_VALUE
    private var lastDetectionNs = Long.MIN_VALUE
    private var stableSinceNs = 0L
    private var lastTrackIdsByClass: Map<Int, Set<Long>> = emptyMap()
    private val previousTrackSamples = HashMap<Long, TrackSample>()
    @Volatile private var stableTracking = false
    @Volatile private var confirmedTrackUrgency = false
    private var detectorUrgentUntilNs = 0L
    private var forceDetectorOnNextFrame = true
    private var detectorRunCount = 0L
    private var detectorSkipCount = 0L
    private var forcedDetectorCount = 0L
    private var lastDetectorDecision = "initial_forced"
    private var lastTrackingResetReason = "initial"
    private var continuityMissStreak = 0
    private var noTrackSearchMode = false
    private var lastUntrackedYoloCandidateClassCount = 0
    private var lastTrackSpeed = 0f
    private var lastTrackLkSupport = 0
    private var lastTrackLkCoherence = 0f

    init {
        require(searchTrackerIntervalNs > 0L && stableTrackerIntervalNs >= searchTrackerIntervalNs)
        require(searchDetectorIntervalNs > 0L && stableDetectorIntervalNs >= searchDetectorIntervalNs)
        require(stableRampDurationNs > 0L && highTrackSpeedNormalizedPerSecond > 0f)
        require(uncertainConfidenceThreshold in 0f..1f)
        require(minimumTrackLkSupport >= 0 && minimumTrackLkCoherence in 0f..1f)
        require(detectorUrgencyHoldNs > 0L && continuityMissGraceResults >= 0)
    }

    @Synchronized
    fun shouldSubmitFrame(timestampNs: Long): Boolean {
        if (timestampNs < 0L) return false
        if (lastTrackerInputNs != Long.MIN_VALUE && timestampNs <= lastTrackerInputNs) resetLocked()
        lastTrackerInputNs = timestampNs
        if (confirmedTrackUrgency) {
            lastSubmittedNs = timestampNs
            return true
        }
        val interval = interpolatedInterval(
            searchTrackerIntervalNs, stableTrackerIntervalNs, cadenceProgress(timestampNs),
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
            lastDetectionNs = Long.MIN_VALUE
            forceDetectorOnNextFrame = true
            lastDetectorDecision = "timestamp_reset"
        }
        lastDetectorInputNs = timestampNs
        if (forceDetectorOnNextFrame) {
            forceDetectorOnNextFrame = false
            lastDetectionNs = timestampNs
            detectorRunCount++
            forcedDetectorCount++
            lastDetectorDecision = "forced_reacquisition"
            return true
        }
        val baseInterval = interpolatedInterval(
            searchDetectorIntervalNs, stableDetectorIntervalNs, cadenceProgress(timestampNs),
        )
        val interval = if (timestampNs < detectorUrgentUntilNs) {
            minOf(baseInterval, searchDetectorIntervalNs / 2L)
        } else baseInterval
        if (lastDetectionNs != Long.MIN_VALUE && timestampNs - lastDetectionNs < interval) {
            detectorSkipCount++
            lastDetectorDecision = when {
                timestampNs < detectorUrgentUntilNs -> "track_quality_interval_skip"
                cadenceProgress(timestampNs) >= 1f -> "stable_interval_skip"
                cadenceProgress(timestampNs) > 0f -> "ramp_interval_skip"
                else -> "search_interval_skip"
            }
            return false
        }
        lastDetectionNs = timestampNs
        detectorRunCount++
        lastDetectorDecision = if (timestampNs < detectorUrgentUntilNs) {
            "track_quality_interval_elapsed"
        } else if (cadenceProgress(timestampNs) >= 1f) {
            "stable_interval_elapsed"
        } else if (cadenceProgress(timestampNs) > 0f) {
            "ramp_interval_elapsed"
        } else "search_interval_elapsed"
        return true
    }

    @Synchronized
    fun onTrackingResult(
        timestampNs: Long,
        trackIdsByClass: Map<Int, Set<Long>>,
        trackDetections: List<Detection> = emptyList(),
        detectorExecuted: Boolean = true,
        yoloCandidateClassIds: Set<Int> = emptySet(),
        exitedTrackIds: Set<Long> = emptySet(),
        reassignedTrackIds: Map<Long, Long> = emptyMap(),
    ) {
        val activeTracks = trackIdsByClass.filterValues { it.isNotEmpty() }
        lastUntrackedYoloCandidateClassCount = if (detectorExecuted) {
            yoloCandidateClassIds.count { it !in activeTracks }
        } else 0

        val samples = trackDetections.mapNotNull { detection ->
            val id = detection.trackId ?: return@mapNotNull null
            val x = (detection.box.left + detection.box.right) * 0.5f
            val y = (detection.box.top + detection.box.bottom) * 0.5f
            id to (detection to TrackSample(x, y, timestampNs))
        }.toMap()
        var maxSpeed = 0f
        var qualityUrgent = activeTracks.isNotEmpty() && samples.isEmpty()
        var detectorUrgent = activeTracks.isNotEmpty() && samples.isEmpty()
        var support = Int.MAX_VALUE
        var coherence = 1f
        samples.forEach { (id, pair) ->
            val detection = pair.first
            val sample = pair.second
            val previous = previousTrackSamples[id]
            if (previous != null && timestampNs > previous.timestampNs) {
                val dt = (timestampNs - previous.timestampNs) / 1_000_000_000f
                val speed = sqrt(
                    (sample.x - previous.x) * (sample.x - previous.x) +
                        (sample.y - previous.y) * (sample.y - previous.y),
                ) / dt
                if (speed.isFinite()) maxSpeed = maxOf(maxSpeed, speed)
            }
            val lkDegraded = detection.lkSupport < minimumTrackLkSupport ||
                detection.lkCoherence < minimumTrackLkCoherence
            if (lkDegraded) {
                qualityUrgent = true
                detectorUrgent = true
            }
            if (detection.confidence < uncertainConfidenceThreshold) detectorUrgent = true
            support = minOf(support, detection.lkSupport)
            coherence = minOf(coherence, detection.lkCoherence)
        }
        previousTrackSamples.clear()
        previousTrackSamples.putAll(samples.mapValues { it.value.second })
        lastTrackSpeed = maxSpeed
        lastTrackLkSupport = if (support == Int.MAX_VALUE) 0 else support
        lastTrackLkCoherence = if (samples.isEmpty()) 0f else coherence
        confirmedTrackUrgency = activeTracks.isNotEmpty() && (
            maxSpeed >= highTrackSpeedNormalizedPerSecond || qualityUrgent || detectorUrgent
        )
        if (confirmedTrackUrgency) {
            lastTrackingResetReason = when {
                maxSpeed >= highTrackSpeedNormalizedPerSecond -> "confirmed_track_motion"
                detectorUrgent -> "confirmed_track_confidence"
                else -> "confirmed_track_lk_quality"
            }
            stableSinceNs = 0L
            stableTracking = false
        }
        if (detectorUrgent) detectorUrgentUntilNs = maxOf(
            detectorUrgentUntilNs, timestampNs + detectorUrgencyHoldNs,
        )

        if (activeTracks.isEmpty()) {
            val wasAlreadySearching = noTrackSearchMode
            val previousIds = lastTrackIdsByClass.values.flatten().toSet()
            val allPreviousTracksExited = previousIds.isNotEmpty() &&
                previousIds.all { it in exitedTrackIds }
            stableSinceNs = 0L
            lastTrackIdsByClass = emptyMap()
            stableTracking = false
            confirmedTrackUrgency = false
            previousTrackSamples.clear()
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

        val previousTrackIdsByClass = lastTrackIdsByClass.mapValues { (_, ids) ->
            ids.filterNot { it in exitedTrackIds }
                .map { reassignedTrackIds[it] ?: it }
                .toSet()
        }.filterValues { it.isNotEmpty() }
        val hasPreviousTracks = previousTrackIdsByClass.isNotEmpty()
        val continuous = hasPreviousTracks && previousTrackIdsByClass.all { (classId, previousIds) ->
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
        if (stableSinceNs == 0L) return 0f
        return ((timestampNs - stableSinceNs).toDouble() / stableRampDurationNs)
            .coerceIn(0.0, 1.0).toFloat()
    }

    private fun interpolatedInterval(searchNs: Long, stableNs: Long, progress: Float): Long =
        (searchNs + (stableNs - searchNs) * progress).toLong().coerceAtLeast(searchNs)

    private fun resetLocked() {
        lastSubmittedNs = Long.MIN_VALUE
        lastTrackerInputNs = Long.MIN_VALUE
        lastDetectorInputNs = Long.MIN_VALUE
        lastDetectionNs = Long.MIN_VALUE
        stableSinceNs = 0L
        stableTracking = false
        confirmedTrackUrgency = false
        lastTrackIdsByClass = emptyMap()
        previousTrackSamples.clear()
        detectorUrgentUntilNs = 0L
        forceDetectorOnNextFrame = true
        detectorRunCount = 0L
        detectorSkipCount = 0L
        forcedDetectorCount = 0L
        lastDetectorDecision = "initial_forced"
        lastTrackingResetReason = "reset"
        continuityMissStreak = 0
        noTrackSearchMode = false
        lastUntrackedYoloCandidateClassCount = 0
        lastTrackSpeed = 0f
        lastTrackLkSupport = 0
        lastTrackLkCoherence = 0f
    }

    @Synchronized
    fun diagnosticsSnapshot(timestampNs: Long): String {
        val progress = cadenceProgress(timestampNs)
        val trackerInterval = if (confirmedTrackUrgency) 0L else interpolatedInterval(
            searchTrackerIntervalNs, stableTrackerIntervalNs, progress,
        )
        val detectorInterval = interpolatedInterval(
            searchDetectorIntervalNs, stableDetectorIntervalNs, progress,
        )
        val trackerTargetHz = if (trackerInterval == 0L) "source_rate" else
            "%.2f".format(java.util.Locale.US, 1_000_000_000.0 / trackerInterval)
        val detectorTargetHz = "%.2f".format(java.util.Locale.US, 1_000_000_000.0 / detectorInterval)
        return (
            "cadence_mode=adaptive;tracker_target_hz=$trackerTargetHz;detector_target_hz=$detectorTargetHz;" +
                "tracker_interval_ms=${if (trackerInterval == 0L) 0.0 else trackerInterval / 1_000_000.0};" +
                "detector_interval_ms=%.2f;stable=$stableTracking;cadence_ramp=%.3f;confirmed_track_urgent=$confirmedTrackUrgency;" +
                "confirmed_track_speed_norm_s=%.4f;confirmed_track_lk_support=$lastTrackLkSupport;" +
                "confirmed_track_lk_coherence=%.3f;forced_next_detector=$forceDetectorOnNextFrame;" +
                "detector_urgent_remaining_ms=%.1f;detector_runs=$detectorRunCount;detector_skips=$detectorSkipCount;" +
                "detector_forced=$forcedDetectorCount;detector_last_decision=$lastDetectorDecision;" +
                "tracking_reset_reason=$lastTrackingResetReason;continuity_miss_streak=$continuityMissStreak;" +
                "untracked_yolo_candidate_classes=$lastUntrackedYoloCandidateClassCount"
            ).format(
                java.util.Locale.US,
                detectorInterval / 1_000_000.0,
                progress,
                lastTrackSpeed,
                lastTrackLkCoherence,
                (detectorUrgentUntilNs - timestampNs).coerceAtLeast(0L) / 1_000_000.0,
            )
    }

    fun isStableTracking(): Boolean = stableTracking
}
