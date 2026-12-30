package ru.dronegcs.ai.core

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Time-based debounce for newly detected objects.
 *
 * This gate uses only repeated detector observations, class family and box
 * overlap. GMC/LK data is deliberately not accepted here: LK is reserved for
 * cadence control of already-confirmed tracks.
 *
 * Pending candidates are never returned to the tracker or overlay.
 */
class CandidateQuarantine(
    private val capacity: Int = 128,
    private val minimumIndependentObservations: Int = 2,
    private val minimumStableDurationNs: Long = 120_000_000L,
    private val maximumObservationGapNs: Long = 500_000_000L,
    private val minimumConfidence: Float = 0.20f,
) {
    private data class Candidate(
        var detection: Detection,
        val firstSeenNs: Long,
        var observations: Int,
        var lastSeenNs: Long,
        var confidenceEvidence: Float,
    )

    private val pending = ArrayList<Candidate>()
    private var lastTimestampNs = Long.MIN_VALUE
    private var confirmedCount = 0L
    private var rejectedCount = 0L
    private var overflowCount = 0L

    init {
        require(capacity > 0)
        require(minimumIndependentObservations >= 2)
        require(minimumStableDurationNs >= 0L)
        require(maximumObservationGapNs >= minimumStableDurationNs)
        require(minimumConfidence in 0f..1f)
    }

    @Synchronized
    fun update(
        timestampNs: Long,
        detectorExecuted: Boolean,
        detections: List<Detection>,
        confirmedTracks: List<Detection> = emptyList(),
    ): List<Detection> {
        require(timestampNs >= 0L)
        if (lastTimestampNs != Long.MIN_VALUE && timestampNs <= lastTimestampNs) reset()
        lastTimestampNs = timestampNs
        expire(timestampNs)

        if (!detectorExecuted) return emptyList()

        val valid = detections.asSequence()
            .filter { it.confidence.isFinite() && it.confidence >= minimumConfidence }
            .filter { it.box.right > it.box.left && it.box.bottom > it.box.top }
            .sortedByDescending(::evidence)
            .toList()

        val matched = HashSet<Candidate>()
        val admitted = ArrayList<Detection>()
        for (detection in valid) {
            val family = detection.canonicalClassId ?: detection.classId
            val belongsToConfirmedTrack = confirmedTracks.any { known ->
                (known.canonicalClassId ?: known.classId) == family &&
                    iou(known.box, detection.box) >= 0.12f
            }
            if (belongsToConfirmedTrack) {
                admitted += detection
                continue
            }

            val match = pending.asSequence()
                .filter { it !in matched &&
                    (it.detection.canonicalClassId ?: it.detection.classId) == family
                }
                .map { it to iou(it.detection.box, detection.box) }
                .filter { it.second >= 0.10f }
                .maxByOrNull { it.second }
                ?.first

            if (match == null) {
                if (pending.size >= capacity) {
                    val weakest = pending.minByOrNull { evidence(it.detection) }
                    if (weakest != null && evidence(detection) > evidence(weakest.detection)) {
                        pending.remove(weakest)
                        rejectedCount++
                        overflowCount++
                    } else {
                        overflowCount++
                        continue
                    }
                }
                pending += Candidate(
                    detection = detection,
                    firstSeenNs = timestampNs,
                    observations = 1,
                    lastSeenNs = timestampNs,
                    confidenceEvidence = detection.confidence,
                )
                continue
            }

            matched += match
            val gapNs = timestampNs - match.lastSeenNs
            if (gapNs > maximumObservationGapNs) {
                // A long disappearance breaks the debounce continuity. Start a
                // fresh hidden candidate rather than confirming stale evidence.
                match.detection = detection
                match.observations = 1
                match.lastSeenNs = timestampNs
                match.confidenceEvidence = detection.confidence
                pending.remove(match)
                pending += Candidate(
                    detection = detection,
                    firstSeenNs = timestampNs,
                    observations = 1,
                    lastSeenNs = timestampNs,
                    confidenceEvidence = detection.confidence,
                )
                continue
            }

            match.observations++
            match.lastSeenNs = timestampNs
            match.confidenceEvidence =
                (match.confidenceEvidence * 0.55f + detection.confidence * 0.45f).coerceIn(0f, 1f)
            match.detection = detection

            val stableDurationNs = timestampNs - match.firstSeenNs
            if (match.observations >= minimumIndependentObservations &&
                stableDurationNs >= minimumStableDurationNs
            ) {
                admitted += detection
                pending.remove(match)
                confirmedCount++
            }
        }

        expire(timestampNs)
        return admitted
    }

    private fun expire(timestampNs: Long) {
        val iterator = pending.iterator()
        while (iterator.hasNext()) {
            val candidate = iterator.next()
            if (timestampNs - candidate.lastSeenNs > maximumObservationGapNs) {
                iterator.remove()
                rejectedCount++
            }
        }
    }

    private fun evidence(detection: Detection): Float =
        detection.confidence *
            (0.75f + min(
                (detection.box.right - detection.box.left) *
                    (detection.box.bottom - detection.box.top) * 8f,
                0.25f,
            ))

    private fun iou(a: NormalizedBox, b: NormalizedBox): Float {
        val w = max(0f, min(a.right, b.right) - max(a.left, b.left))
        val h = max(0f, min(a.bottom, b.bottom) - max(a.top, b.top))
        val intersection = w * h
        val union = (a.right - a.left) * (a.bottom - a.top) +
            (b.right - b.left) * (b.bottom - b.top) - intersection
        return if (union > 0f) intersection / union else 0f
    }

    @Synchronized
    fun reset() {
        pending.clear()
        confirmedCount = 0L
        rejectedCount = 0L
        overflowCount = 0L
        lastTimestampNs = Long.MIN_VALUE
    }

    @Synchronized
    fun diagnostics(): String =
        "candidate_quarantine_pending=${pending.size};candidate_quarantine_confirmed=$confirmedCount;" +
            "candidate_quarantine_rejected=$rejectedCount;candidate_quarantine_overflow=$overflowCount;" +
            "candidate_debounce_min_presence_ms=${minimumStableDurationNs / 1_000_000.0};" +
            "candidate_debounce_max_gap_ms=${maximumObservationGapNs / 1_000_000.0}"
}

/**
 * Measures existing GMC/LK rows inside confirmed track boxes for cadence
 * decisions. It does not participate in new-object admission.
 */
object ExistingLkFlowQuality {
    data class FlowQuality(val support: Int, val coherence: Float, val dxPx: Float, val dyPx: Float)

    fun measure(box: NormalizedBox, width: Int, height: Int, rows: FloatArray): FlowQuality {
        require(width > 0 && height > 0 && rows.size % 5 == 0)
        val left = box.left * width * 0.5f
        val right = box.right * width * 0.5f
        val top = box.top * height * 0.5f
        val bottom = box.bottom * height * 0.5f
        val dx = ArrayList<Float>()
        val dy = ArrayList<Float>()
        for (i in 0 until rows.size / 5) {
            val base = i * 5
            if (!rows[base + 4].isFinite() || rows[base + 4] <= 0.5f) continue
            val x = rows[base]
            val y = rows[base + 1]
            val currentX = rows[base + 2]
            val currentY = rows[base + 3]
            if (!x.isFinite() || !y.isFinite() || !currentX.isFinite() || !currentY.isFinite()) continue
            if (x >= left && x <= right && y >= top && y <= bottom) {
                dx += currentX - x
                dy += currentY - y
            }
        }
        if (dx.isEmpty()) return FlowQuality(0, 0f, 0f, 0f)
        val medianX = median(dx)
        val medianY = median(dy)
        val deviations = dx.indices.map { abs(dx[it] - medianX) + abs(dy[it] - medianY) }
        val coherence = (1f - median(deviations) / 8f).coerceIn(0f, 1f)
        return FlowQuality(dx.size, coherence, medianX, medianY)
    }

    private fun median(values: List<Float>): Float {
        val sorted = values.sorted()
        return sorted[sorted.size / 2]
    }
}
