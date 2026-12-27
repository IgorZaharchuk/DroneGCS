package ru.dronegcs.ai.backend.litert

import ru.dronegcs.ai.core.Detection
import ru.dronegcs.ai.core.TrackerClassMapping
import ru.dronegcs.ai.core.TrackClassHistory
import ru.dronegcs.ai.core.NormalizedBox
import ru.dronegcs.ai.core.matchRecoverySourceClass
import java.io.Closeable

data class NativeTrackedDetection(
    val detectionIndex: Int,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val trackId: Long,
    val confidence: Float,
    /** Tracker-side class ID: canonical when classGroupIds was supplied, otherwise source class. */
    val classId: Int,
    /** Original VisDrone source class for matched detections; null for predictions without history. */
    val sourceClassId: Int? = null,
    /** Canonical association class when a source-to-canonical mapping was supplied. */
    val canonicalClassId: Int? = null,
    /** Bounded source-class transition history for this stable track identity. */
    val sourceClassHistory: List<Int> = emptyList(),
)

/** Owns one serialized native Ultralytics tracker session. */
class UltralyticsTrackerSession(
    confidenceThreshold: Float = 0.25f,
) : Closeable {
    private val sourceClassHistory = TrackClassHistory()
    private var lastPtsNs: Long? = null
    private var lastSequenceNumber: Long? = null
    private var handle: Long = UltralyticsTrackerNative.nativeCreate(confidenceThreshold).also {
        check(it != 0L) { "Native Ultralytics tracker creation failed" }
    }

    @Synchronized
    fun update(
        ptsNs: Long,
        frameWidth: Int,
        frameHeight: Int,
        detections: List<Detection>,
        recoveryCandidates: List<Detection> = emptyList(),
        p3Descriptors: FloatArray? = null,
        gmcFlowRows: FloatArray,
        /** Maps each source class ID to its canonical association group without mutating detections. */
        classGroupIds: List<Int>? = null,
        sequenceNumber: Long = 0L,
    ): List<NativeTrackedDetection> {
        check(handle != 0L) { "Tracker session is closed" }
        require(frameWidth > 0 && frameHeight > 0)
        require(sequenceNumber >= 0L) { "Frame sequence number must be non-negative" }
        if (sequenceNumber > 0L && lastSequenceNumber != null) {
            check(sequenceNumber > lastSequenceNumber!!) {
                "Tracker received non-increasing frame sequence: $sequenceNumber after $lastSequenceNumber"
            }
        }
        if (lastPtsNs != null && ptsNs <= lastPtsNs!!) {
            // The native tracker starts a new epoch on non-increasing source PTS.
            sourceClassHistory.clear()
        }
        // The native GMC ABI may append 1600 LK iteration counters after the
        // 400 x 5 flow records. Rust receives only the compact flow prefix.
        val trackerGmcFlowRows = if (gmcFlowRows.size > 2000) gmcFlowRows.copyOf(2000) else gmcFlowRows
        require(trackerGmcFlowRows.size <= 2000 && trackerGmcFlowRows.size % 5 == 0) {
            "GPU GMC flow must contain up to 400 five-float records"
        }
        if (classGroupIds != null) {
            require(classGroupIds.isNotEmpty() && classGroupIds.all { it >= 0 }) {
                "Canonical class mapping must contain non-negative group IDs"
            }
        }
        fun trackerClassId(sourceClassId: Int): Int =
            TrackerClassMapping.toTrackerClassId(sourceClassId, classGroupIds)

        val rows = FloatArray(detections.size * 6)
        detections.forEachIndexed { index, detection ->
            val base = index * 6
            rows[base] = detection.box.left * frameWidth
            rows[base + 1] = detection.box.top * frameHeight
            rows[base + 2] = detection.box.right * frameWidth
            rows[base + 3] = detection.box.bottom * frameHeight
            rows[base + 4] = detection.confidence
            rows[base + 5] = trackerClassId(detection.classId).toFloat()
        }
        val recoveryRows = FloatArray(recoveryCandidates.size * 6)
        recoveryCandidates.forEachIndexed { index, detection ->
            val base = index * 6
            recoveryRows[base] = detection.box.left * frameWidth
            recoveryRows[base + 1] = detection.box.top * frameHeight
            recoveryRows[base + 2] = detection.box.right * frameWidth
            recoveryRows[base + 3] = detection.box.bottom * frameHeight
            recoveryRows[base + 4] = detection.confidence
            recoveryRows[base + 5] = trackerClassId(detection.classId).toFloat()
        }
        val features = p3Descriptors ?: FloatArray(0)
        val outputRows = FloatArray(maxOf(detections.size, 100) * 7)
        val outputIds = LongArray(maxOf(detections.size, 100))
        val count = UltralyticsTrackerNative.nativeUpdate(
            handle, ptsNs, sequenceNumber, frameWidth, frameHeight, rows, recoveryRows, features, trackerGmcFlowRows, outputRows, outputIds,
        )
        check(count >= 0) { "Native Ultralytics tracker update failed" }
        lastPtsNs = ptsNs
        if (sequenceNumber > 0L) lastSequenceNumber = sequenceNumber
        return List(count) { index ->
            val base = index * 7
            val detectionIndex = outputRows[base].toInt()
            val nativeClassId = outputRows[base + 6].toInt()
            val trackId = outputIds[index]
            val recoveredSourceClassId = if (classGroupIds != null && detectionIndex < 0) {
                val outputBox = runCatching {
                    NormalizedBox(
                        (outputRows[base + 1] / frameWidth).coerceIn(0f, 1f),
                        (outputRows[base + 2] / frameHeight).coerceIn(0f, 1f),
                        (outputRows[base + 3] / frameWidth).coerceIn(0f, 1f),
                        (outputRows[base + 4] / frameHeight).coerceIn(0f, 1f),
                    )
                }.getOrNull()
                outputBox?.let {
                    matchRecoverySourceClass(
                        outputBox = it,
                        outputConfidence = outputRows[base + 5],
                        canonicalClassId = nativeClassId,
                        recoveryCandidates = recoveryCandidates,
                        classGroupIds = classGroupIds,
                    )
                }
            } else {
                null
            }
            val metadata = if (classGroupIds == null) {
                null
            } else if (detectionIndex >= 0) {
                val sourceClassId = detections.getOrNull(detectionIndex)?.classId
                    ?: error("Tracker returned out-of-range detection index: $detectionIndex")
                val expectedCanonicalId = trackerClassId(sourceClassId)
                check(expectedCanonicalId == nativeClassId) {
                    "Tracker class $nativeClassId does not match canonical class $expectedCanonicalId"
                }
                sourceClassHistory.observe(trackId, sourceClassId, nativeClassId)
            } else if (recoveredSourceClassId != null) {
                sourceClassHistory.observe(trackId, recoveredSourceClassId, nativeClassId)
            } else {
                sourceClassHistory.get(trackId)
            }
            NativeTrackedDetection(
                detectionIndex, outputRows[base + 1], outputRows[base + 2],
                outputRows[base + 3], outputRows[base + 4], trackId,
                outputRows[base + 5], nativeClassId,
                sourceClassId = if (detectionIndex >= 0 && classGroupIds != null) {
                    detections[detectionIndex].classId
                } else {
                    metadata?.sourceClassHistory?.lastOrNull()
                },
                canonicalClassId = metadata?.canonicalClassId,
                sourceClassHistory = metadata?.sourceClassHistory.orEmpty(),
            )
        }
    }

    @Synchronized
    fun lastTimingInfo(): String {
        check(handle != 0L) { "Tracker session is closed" }
        return UltralyticsTrackerNative.nativeGetLastTimingInfo(handle)
    }

    @Synchronized
    fun reset() {
        check(handle != 0L) { "Tracker session is closed" }
        UltralyticsTrackerNative.nativeReset(handle)
        sourceClassHistory.clear()
        lastPtsNs = null
        lastSequenceNumber = null
    }

    @Synchronized
    override fun close() {
        val current = handle
        if (current != 0L) {
            handle = 0L
            sourceClassHistory.clear()
            lastPtsNs = null
            lastSequenceNumber = null
            UltralyticsTrackerNative.nativeDestroy(current)
        }
    }
}
