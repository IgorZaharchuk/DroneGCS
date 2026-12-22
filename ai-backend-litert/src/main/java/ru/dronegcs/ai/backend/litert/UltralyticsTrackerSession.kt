package ru.dronegcs.ai.backend.litert

import ru.dronegcs.ai.core.Detection
import ru.dronegcs.ai.core.TrackerClassMapping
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
)

/** Owns one serialized native Ultralytics tracker session. */
class UltralyticsTrackerSession(
    confidenceThreshold: Float = 0.25f,
) : Closeable {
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
    ): List<NativeTrackedDetection> {
        check(handle != 0L) { "Tracker session is closed" }
        require(frameWidth > 0 && frameHeight > 0)
        require(gmcFlowRows.size <= 2000 && gmcFlowRows.size % 5 == 0) {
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
            handle, ptsNs, frameWidth, frameHeight, rows, recoveryRows, features, gmcFlowRows, outputRows, outputIds,
        )
        check(count >= 0) { "Native Ultralytics tracker update failed" }
        return List(count) { index ->
            val base = index * 7
            NativeTrackedDetection(
                outputRows[base].toInt(), outputRows[base + 1], outputRows[base + 2],
                outputRows[base + 3], outputRows[base + 4], outputIds[index],
                outputRows[base + 5], outputRows[base + 6].toInt(),
            )
        }
    }

    @Synchronized
    fun reset() {
        check(handle != 0L) { "Tracker session is closed" }
        UltralyticsTrackerNative.nativeReset(handle)
    }

    @Synchronized
    override fun close() {
        val current = handle
        if (current != 0L) {
            handle = 0L
            UltralyticsTrackerNative.nativeDestroy(current)
        }
    }
}
