package ru.dronegcs.ai.core

/**
 * Converts detector source IDs to tracker association IDs while leaving the
 * source Detection objects untouched.
 */
object TrackerClassMapping {
    fun toTrackerClassId(sourceClassId: Int, classGroupIds: List<Int>?): Int {
        require(sourceClassId >= 0) { "Source class ID must be non-negative" }
        if (classGroupIds == null) return sourceClassId
        require(classGroupIds.isNotEmpty()) { "Canonical class mapping must not be empty" }
        return classGroupIds.getOrNull(sourceClassId)
            ?: throw IllegalArgumentException("No canonical group for source class ID: $sourceClassId")
    }
}

/** Source-class history for a stable canonical tracker identity. */
data class TrackClassMetadata(
    val canonicalClassId: Int,
    val sourceClassHistory: List<Int>,
)

/**
 * Keeps source taxonomy separate from the canonical ID used for association.
 * Both track count and per-track transition history are bounded for long sessions.
 */
class TrackClassHistory(
    private val maxTracks: Int = 2048,
    private val maxClassHistoryPerTrack: Int = 32,
) {
    private val tracks = LinkedHashMap<Long, TrackClassMetadata>(16, 0.75f, true)

    init {
        require(maxTracks > 0) { "maxTracks must be positive" }
        require(maxClassHistoryPerTrack > 0) { "maxClassHistoryPerTrack must be positive" }
    }

    @Synchronized
    fun observe(trackId: Long, sourceClassId: Int, canonicalClassId: Int): TrackClassMetadata {
        require(trackId > 0L) { "Track ID must be positive" }
        require(sourceClassId >= 0 && canonicalClassId >= 0) {
            "Source and canonical class IDs must be non-negative"
        }
        val previous = tracks[trackId]
        require(previous == null || previous.canonicalClassId == canonicalClassId) {
            "Canonical class changed for track $trackId"
        }
        val history = when {
            previous == null -> listOf(sourceClassId)
            previous.sourceClassHistory.lastOrNull() == sourceClassId -> previous.sourceClassHistory
            else -> (previous.sourceClassHistory + sourceClassId).takeLast(maxClassHistoryPerTrack)
        }
        val metadata = TrackClassMetadata(canonicalClassId, history)
        tracks[trackId] = metadata
        while (tracks.size > maxTracks) {
            val oldest = tracks.entries.iterator()
            oldest.next()
            oldest.remove()
        }
        return metadata
    }

    @Synchronized
    fun get(trackId: Long): TrackClassMetadata? = tracks[trackId]

    @Synchronized
    fun clear() {
        tracks.clear()
    }
}

/**
 * Resolves the original source subclass for a tracker hit recovered from pre-NMS
 * candidates. The native tracker reports the recovered box but intentionally
 * has no regular-detection index. Confidence must match the candidate score and
 * the best geometric match must be unambiguous; otherwise no class transition
 * is inferred.
 */
fun matchRecoverySourceClass(
    outputBox: NormalizedBox,
    outputConfidence: Float,
    canonicalClassId: Int,
    recoveryCandidates: List<Detection>,
    classGroupIds: List<Int>,
    minimumIou: Float = 0.25f,
    minimumIouMargin: Float = 0.05f,
): Int? {
    require(outputConfidence.isFinite() && outputConfidence in 0f..1f)
    require(canonicalClassId >= 0)
    require(minimumIou in 0f..1f && minimumIouMargin in 0f..1f)
    val ranked = recoveryCandidates.asSequence()
        .filter { kotlin.math.abs(it.confidence - outputConfidence) <= 1e-4f }
        .filter { TrackerClassMapping.toTrackerClassId(it.classId, classGroupIds) == canonicalClassId }
        .map { candidate -> candidate.classId to boxIou(outputBox, candidate.box) }
        .filter { it.second >= minimumIou }
        .sortedByDescending { it.second }
        .take(2)
        .toList()
    val best = ranked.firstOrNull() ?: return null
    val second = ranked.getOrNull(1)
    if (second != null && best.second - second.second < minimumIouMargin) return null
    return best.first
}

private fun boxIou(first: NormalizedBox, second: NormalizedBox): Float {
    val left = maxOf(first.left, second.left)
    val top = maxOf(first.top, second.top)
    val right = minOf(first.right, second.right)
    val bottom = minOf(first.bottom, second.bottom)
    val intersection = (right - left).coerceAtLeast(0f) * (bottom - top).coerceAtLeast(0f)
    val firstArea = (first.right - first.left) * (first.bottom - first.top)
    val secondArea = (second.right - second.left) * (second.bottom - second.top)
    val union = firstArea + secondArea - intersection
    return if (union > 0f) intersection / union else 0f
}
