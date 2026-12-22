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
