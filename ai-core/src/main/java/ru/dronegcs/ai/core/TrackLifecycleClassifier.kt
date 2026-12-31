package ru.dronegcs.ai.core

/**
 * Classifies tracked-object lifecycle from source-frame boxes and monotonic timestamps.
 * A boundary exit requires outward motion; a single missing result is treated as grace.
 */
internal class TrackLifecycleClassifier(
    private val missingGraceResults: Int = 1,
    private val lostRetentionNs: Long = 2_000_000_000L,
    private val edgeMarginPx: Float = 12f,
    private val minimumMotionPx: Float = 4f,
    private val cameraMotionThresholdPx: Float = 8f,
) {
    data class Event(
        val kind: String,
        val trackId: Long,
        val classId: Int,
        val detail: String,
    )

    data class Update(
        val effectiveTrackIdsByClass: Map<Int, Set<Long>>,
        val exitedTrackIds: Set<Long>,
        val events: List<Event>,
        val reassignedTrackIds: Map<Long, Long> = emptyMap(),
    )

    private data class TrackState(
        var classId: Int,
        var box: NormalizedBox,
        var timestampNs: Long,
        var velocityX: Float = 0f,
        var velocityY: Float = 0f,
        var misses: Int = 0,
        var lossReported: Boolean = false,
    )

    private val tracks = LinkedHashMap<Long, TrackState>()
    private val exitedUntilNs = HashMap<Long, Long>()
    private var lastTimestampNs = 0L

    init {
        require(missingGraceResults >= 0)
        require(lostRetentionNs > 0L)
        require(edgeMarginPx > 0f && minimumMotionPx > 0f && cameraMotionThresholdPx > 0f)
    }

    @Synchronized
    fun update(
        timestampNs: Long,
        detections: List<Detection>,
        sourceWidth: Int,
        sourceHeight: Int,
        cameraMotionMagnitudePx: Float = 0f,
    ): Update {
        if (timestampNs <= 0L) return Update(emptyMap(), emptySet(), emptyList())
        if (sourceWidth <= 0 || sourceHeight <= 0) {
            val passthrough = detections.mapNotNull { detection ->
                detection.trackId?.let { (detection.canonicalClassId ?: detection.classId) to it }
            }.groupBy({ it.first }, { it.second }).mapValues { it.value.toSet() }
            return Update(passthrough, emptySet(), emptyList())
        }
        if (lastTimestampNs > 0L && timestampNs <= lastTimestampNs) resetLocked()
        lastTimestampNs = timestampNs
        exitedUntilNs.entries.removeAll { it.value < timestampNs }

        val cameraMoving = cameraMotionMagnitudePx.isFinite() &&
            cameraMotionMagnitudePx >= cameraMotionThresholdPx
        val current = detections.mapNotNull { detection ->
            detection.trackId?.let { it to detection }
        }.toMap()
        val currentIds = current.keys
        val events = ArrayList<Event>()
        val exited = LinkedHashSet<Long>()
        val reassignedTrackIds = LinkedHashMap<Long, Long>()
        val grace = LinkedHashMap<Int, MutableSet<Long>>()

        current.forEach { (trackId, detection) ->
            val classId = detection.canonicalClassId ?: detection.classId
            val existingState = tracks[trackId]
            if (existingState == null) {
                val newCenter = center(detection.box)
                val replacement = tracks.entries
                    .filter { (oldId, old) ->
                        oldId !in currentIds &&
                            old.classId == classId &&
                            timestampNs - old.timestampNs in 0L..500_000_000L &&
                            distance(newCenter, center(old.box)) <= 0.025f
                    }
                    .minByOrNull { (_, old) -> distance(newCenter, center(old.box)) }
                if (replacement != null) {
                    val oldId = replacement.key
                    val replacementState = replacement.value
                    tracks.remove(oldId)
                    replacementState.box = detection.box
                    replacementState.timestampNs = timestampNs
                    replacementState.misses = 0
                    replacementState.lossReported = false
                    replacementState.classId = classId
                    tracks[trackId] = replacementState
                    reassignedTrackIds[oldId] = trackId
                    events += Event(
                        "track_id_reassigned", trackId, classId,
                        "previous_id=$oldId;nearby_box_match=true",
                    )
                } else {
                    tracks[trackId] = TrackState(classId, detection.box, timestampNs)
                    val recentlyExited = exitedUntilNs.remove(trackId) != null
                    events += Event(
                        if (recentlyExited) "new_track_after_exit" else "new_track_acquired",
                        trackId,
                        classId,
                        "confirmed_tracker_id=true",
                    )
                    boundaryName(detection.box, sourceWidth, sourceHeight)?.let { edge ->
                        events += Event(
                            "object_entered_fov", trackId, classId,
                            "edge=$edge;new_track_first_observed_at_boundary=true",
                        )
                    }
                }
            } else {
                val state = existingState
                val oldCenter = center(state.box)
                val newCenter = center(detection.box)
                val dx = newCenter.first - oldCenter.first
                val dy = newCenter.second - oldCenter.second
                if (!cameraMoving && crossesBoundary(
                        state.box, detection.box, dx, dy, sourceWidth, sourceHeight
                    )
                ) {
                    exited += trackId
                    exitedUntilNs[trackId] = timestampNs + lostRetentionNs
                    events += Event(
                        "exited_fov", trackId, classId,
                        "boundary_crossing=true;outward_motion=true",
                    )
                    tracks.remove(trackId)
                    return@forEach
                }
                if (state.misses > 0) {
                    events += Event("track_reacquired", trackId, classId, "missed_results=${state.misses}")
                }
                val dtSeconds = ((timestampNs - state.timestampNs).coerceAtLeast(1L)) / 1_000_000_000f
                if (dtSeconds > 0f) {
                    state.velocityX = dx / dtSeconds
                    state.velocityY = dy / dtSeconds
                }
                state.box = detection.box
                state.timestampNs = timestampNs
                state.misses = 0
                state.lossReported = false
                state.classId = classId
            }
        }

        val iterator = tracks.entries.iterator()
        while (iterator.hasNext()) {
            val (trackId, state) = iterator.next()
            if (trackId in currentIds) continue
            state.misses++
            if (state.misses <= missingGraceResults) {
                grace.getOrPut(state.classId) { LinkedHashSet() }.add(trackId)
                continue
            }
            if (!cameraMoving && movingOutOfFrame(state, sourceWidth, sourceHeight)) {
                exited += trackId
                exitedUntilNs[trackId] = timestampNs + lostRetentionNs
                events += Event(
                    "exited_fov", trackId, state.classId,
                    "last_box_at_boundary=true;predicted_outward_motion=true;missing_results=${state.misses}",
                )
                iterator.remove()
                continue
            }
            if (!state.lossReported) {
                events += Event(
                    "temporarily_lost", trackId, state.classId,
                    "inside_fov_or_occluded=true;missing_results=${state.misses}",
                )
                state.lossReported = true
            }
            if (timestampNs - state.timestampNs > lostRetentionNs) iterator.remove()
        }

        val effective = LinkedHashMap<Int, MutableSet<Long>>()
        current.forEach { (trackId, detection) ->
            if (trackId !in exited) {
                val classId = detection.canonicalClassId ?: detection.classId
                effective.getOrPut(classId) { LinkedHashSet() }.add(trackId)
            }
        }
        grace.forEach { (classId, ids) -> effective.getOrPut(classId) { LinkedHashSet() }.addAll(ids) }
        return Update(effective.mapValues { it.value.toSet() }, exited, events, reassignedTrackIds)
    }

    @Synchronized
    fun reset() = resetLocked()

    private fun resetLocked() {
        tracks.clear()
        exitedUntilNs.clear()
        lastTimestampNs = 0L
    }

    private fun center(box: NormalizedBox): Pair<Float, Float> =
        ((box.left + box.right) * 0.5f) to ((box.top + box.bottom) * 0.5f)

    private fun distance(a: Pair<Float, Float>, b: Pair<Float, Float>): Float {
        val dx = a.first - b.first
        val dy = a.second - b.second
        return kotlin.math.sqrt(dx * dx + dy * dy)
    }

    private fun boundaryName(box: NormalizedBox, width: Int, height: Int): String? {
        val xMargin = edgeMarginPx / width
        val yMargin = edgeMarginPx / height
        return when {
            box.left <= xMargin -> "left"
            box.right >= 1f - xMargin -> "right"
            box.top <= yMargin -> "top"
            box.bottom >= 1f - yMargin -> "bottom"
            else -> null
        }
    }

    private fun crossesBoundary(
        previous: NormalizedBox,
        current: NormalizedBox,
        dx: Float,
        dy: Float,
        width: Int,
        height: Int,
    ): Boolean {
        val xEdge = edgeMarginPx / width
        val yEdge = edgeMarginPx / height
        val minDx = minimumMotionPx / width
        val minDy = minimumMotionPx / height
        return (current.left <= xEdge && dx <= -minDx && previous.left > current.left) ||
            (current.right >= 1f - xEdge && dx >= minDx && previous.right < current.right) ||
            (current.top <= yEdge && dy <= -minDy && previous.top > current.top) ||
            (current.bottom >= 1f - yEdge && dy >= minDy && previous.bottom < current.bottom)
    }

    private fun movingOutOfFrame(state: TrackState, width: Int, height: Int): Boolean {
        val xEdge = edgeMarginPx / width
        val yEdge = edgeMarginPx / height
        val minVx = minimumMotionPx / width
        val minVy = minimumMotionPx / height
        return (state.box.left <= xEdge && state.velocityX < -minVx) ||
            (state.box.right >= 1f - xEdge && state.velocityX > minVx) ||
            (state.box.top <= yEdge && state.velocityY < -minVy) ||
            (state.box.bottom >= 1f - yEdge && state.velocityY > minVy)
    }
}
