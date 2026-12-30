package ru.dronegcs.ai.core

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Serial, bounded admission gate for new detector objects.
 *
 * It consumes the existing scene-wide GMC/LK rows (prevX, prevY, currX, currY,
 * valid) in half-resolution source coordinates. It never schedules LK work.
 * Pending objects are deliberately not returned to the tracker or overlay.
 */
class CandidateQuarantine(
    private val capacity: Int = 128,
    private val minimumIndependentObservations: Int = 2,
    private val minimumConfidence: Float = 0.20f,
) {
    data class FlowQuality(val support: Int, val coherence: Float, val dxPx: Float, val dyPx: Float)

    private data class Candidate(
        var detection: Detection,
        var observations: Int,
        var confidenceEvidence: Float,
        var lastSeenNs: Long,
        var lkSupport: Int = 0,
        var lkCoherence: Float = 0f,
        var stableAssociation: Float = 0f,
    )

    private val pending = ArrayList<Candidate>()
    private var lastTimestampNs = Long.MIN_VALUE
    private var confirmedCount = 0L
    private var rejectedCount = 0L
    private var overflowCount = 0L

    init {
        require(capacity > 0)
        require(minimumIndependentObservations >= 2)
        require(minimumConfidence in 0f..1f)
    }

    @Synchronized
    fun update(
        timestampNs: Long,
        sourceWidth: Int,
        sourceHeight: Int,
        detectorExecuted: Boolean,
        detections: List<Detection>,
        gmcFlowRows: FloatArray,
        confirmedTracks: List<Detection> = emptyList(),
    ): List<Detection> {
        require(timestampNs >= 0L && sourceWidth > 0 && sourceHeight > 0)
        require(gmcFlowRows.size % 5 == 0 && gmcFlowRows.size <= 2000)
        if (lastTimestampNs != Long.MIN_VALUE && timestampNs <= lastTimestampNs) reset()
        lastTimestampNs = timestampNs

        // Existing LK observations update candidate-local motion estimates. No new
        // flow computation or per-candidate work queue is created here.
        pending.forEach { candidate ->
            val flow = localFlow(candidate.detection.box, sourceWidth, sourceHeight, gmcFlowRows)
            candidate.lkSupport = flow.support
            candidate.lkCoherence = flow.coherence
            if (flow.support >= 2 && flow.coherence >= 0.55f) {
                val dx = flow.dxPx * 2f / sourceWidth
                val dy = flow.dyPx * 2f / sourceHeight
                candidate.detection = candidate.detection.copy(
                    box = translate(candidate.detection.box, dx, dy),
                )
            }
        }

        if (!detectorExecuted) {
            expire(timestampNs)
            return emptyList()
        }

        val valid = detections.asSequence()
            .filter { it.confidence.isFinite() && it.confidence >= minimumConfidence }
            .filter { it.box.right > it.box.left && it.box.bottom > it.box.top }
            .sortedByDescending { evidence(it) }
            .toList()

        val matched = HashSet<Candidate>()
        val admitted = ArrayList<Detection>()
        for (detection in valid) {
            val family = detection.canonicalClassId ?: detection.classId
            val belongsToConfirmedTrack = confirmedTracks.any { known ->
                (known.canonicalClassId ?: known.classId) == family && iou(known.box, detection.box) >= 0.18f
            }
            if (belongsToConfirmedTrack) {
                admitted += detection
                continue
            }
            val match = pending.asSequence()
                .filter { it !in matched && (it.detection.canonicalClassId ?: it.detection.classId) == family }
                .map { it to iou(it.detection.box, detection.box) }
                .filter { it.second >= 0.12f }
                .maxByOrNull { it.second }
                ?.first

            if (match == null) {
                if (pending.size >= capacity) {
                    val weakest = pending.minByOrNull { admissionScore(it) }
                    if (weakest != null && evidence(detection) > admissionScore(weakest)) {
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
                    observations = 1,
                    confidenceEvidence = detection.confidence,
                    lastSeenNs = timestampNs,
                )
                continue
            }

            matched += match
            val overlap = iou(match.detection.box, detection.box)
            match.observations++
            match.confidenceEvidence = (match.confidenceEvidence * 0.55f + detection.confidence * 0.45f)
                .coerceIn(0f, 1f)
            match.stableAssociation = (match.stableAssociation * 0.45f + overlap * 0.55f)
                .coerceIn(0f, 1f)
            match.lastSeenNs = timestampNs
            match.detection = detection

            // Confirmation is evidence-driven, not a frame/time countdown.
            // Two independent detector observations are the hard lower bound;
            // weak/absent LK requires stronger repeated detector consistency.
            val lkEvidence = (match.lkCoherence * (min(match.lkSupport, 8) / 8f))
                .coerceIn(0f, 1f)
            val repeatEvidence = (match.observations - 1).coerceAtLeast(0) /
                (match.observations + 1f)
            val score = 0.45f * match.confidenceEvidence +
                0.30f * match.stableAssociation +
                0.25f * max(lkEvidence, repeatEvidence)
            val robustRepeat = match.observations >= minimumIndependentObservations &&
                match.stableAssociation >= 0.35f &&
                (lkEvidence >= 0.12f || (match.observations >= 3 && match.confidenceEvidence >= 0.72f))
            if (robustRepeat && score >= 0.48f) {
                admitted += detection
                pending.remove(match)
                confirmedCount++
            }
        }

        // A pending candidate missed by a detector pass is not instantly discarded;
        // it remains hidden while LK supports its predicted location. Expiry is
        // evidence/quality based, with a generous age bound only to bound stale state.
        expire(timestampNs)
        return admitted
    }

    private fun expire(timestampNs: Long) {
        val iterator = pending.iterator()
        while (iterator.hasNext()) {
            val candidate = iterator.next()
            val age = (timestampNs - candidate.lastSeenNs).coerceAtLeast(0L)
            val unsupported = candidate.lkSupport == 0 || candidate.lkCoherence < 0.15f
            if (age > 1_500_000_000L && unsupported) {
                iterator.remove()
                rejectedCount++
            }
        }
    }

    fun flowQuality(box: NormalizedBox, width: Int, height: Int, rows: FloatArray): FlowQuality =
        localFlow(box, width, height, rows)

    private fun localFlow(
        box: NormalizedBox,
        width: Int,
        height: Int,
        rows: FloatArray,
    ): FlowQuality {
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

    private fun translate(box: NormalizedBox, dx: Float, dy: Float) = NormalizedBox(
        (box.left + dx).coerceIn(0f, 1f),
        (box.top + dy).coerceIn(0f, 1f),
        (box.right + dx).coerceIn(0f, 1f),
        (box.bottom + dy).coerceIn(0f, 1f),
    )

    private fun iou(a: NormalizedBox, b: NormalizedBox): Float {
        val w = max(0f, min(a.right, b.right) - max(a.left, b.left))
        val h = max(0f, min(a.bottom, b.bottom) - max(a.top, b.top))
        val intersection = w * h
        val union = (a.right - a.left) * (a.bottom - a.top) +
            (b.right - b.left) * (b.bottom - b.top) - intersection
        return if (union > 0f) intersection / union else 0f
    }

    private fun evidence(detection: Detection) = detection.confidence *
        ((detection.box.right - detection.box.left) * (detection.box.bottom - detection.box.top)).coerceAtLeast(0f).let {
            0.75f + min(it * 8f, 0.25f)
        }

    private fun admissionScore(candidate: Candidate): Float =
        evidence(candidate.detection) * 0.55f + candidate.stableAssociation * 0.20f +
            candidate.lkCoherence * (min(candidate.lkSupport, 8) / 8f) * 0.25f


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
            "candidate_quarantine_rejected=$rejectedCount;candidate_quarantine_overflow=$overflowCount"
}
