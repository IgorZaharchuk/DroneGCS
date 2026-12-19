package ru.dronegcs.testlab

import ru.dronegcs.ai.core.Detection
import java.nio.ByteBuffer
import java.io.Closeable

/** Bit flags understood by the Test Lab-only native tracker constructor. */
internal object TrackerFeatureSet {
    const val P3_APPEARANCE = 1
    const val GMC = 2
    const val LOW_SCORE_ASSOCIATION = 4
    const val RECOVERY = 8
    const val FULL_MASK = P3_APPEARANCE or GMC or LOW_SCORE_ASSOCIATION or RECOVERY
    const val BASELINE_MASK = 0
}


internal data class NativeTrackedDetection(
    val detectionIndex: Int,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val trackId: Long,
    val confidence: Float,
    val classId: Int,
)

/** Test Lab adapter. All boxes passed to Rust are in source-frame pixel coordinates. */
internal class UltralyticsTrackerSession(
    confidenceThreshold: Float = 0.25f,
    private val featureMask: Int = TrackerFeatureSet.FULL_MASK,
) : Closeable {
    init { require(featureMask in 0..15) }
    private var handle: Long = UltralyticsTrackerNative.nativeCreateConfigured(confidenceThreshold, featureMask).also {
        check(it != 0L) { "Native Ultralytics tracker creation failed" }
    }

    @Synchronized
    fun update(
        ptsNs: Long,
        frameWidth: Int,
        frameHeight: Int,
        lumaBuffer: ByteBuffer,
        lumaStride: Int,
        detections: List<Detection>,
        recoveryCandidates: List<Detection> = emptyList(),
        p3Descriptors: FloatArray? = null,
    ): List<NativeTrackedDetection> {
        check(handle != 0L) { "Tracker session is closed" }
        require(frameWidth > 0 && frameHeight > 0 && lumaStride >= frameWidth)
        require(lumaBuffer.isDirect && lumaBuffer.remaining() >= lumaStride * frameHeight)
        val luma = lumaBuffer.slice()
        val rows = FloatArray(detections.size * 6)
        detections.forEachIndexed { index, detection ->
            val base = index * 6
            rows[base] = detection.box.left * frameWidth
            rows[base + 1] = detection.box.top * frameHeight
            rows[base + 2] = detection.box.right * frameWidth
            rows[base + 3] = detection.box.bottom * frameHeight
            rows[base + 4] = detection.confidence
            rows[base + 5] = detection.classId.toFloat()
        }
        val activeRecoveryCandidates = if ((featureMask and TrackerFeatureSet.RECOVERY) != 0) recoveryCandidates else emptyList()
        val recoveryRows = FloatArray(activeRecoveryCandidates.size * 6)
        activeRecoveryCandidates.forEachIndexed { index, detection ->
            val base = index * 6
            recoveryRows[base] = detection.box.left * frameWidth
            recoveryRows[base + 1] = detection.box.top * frameHeight
            recoveryRows[base + 2] = detection.box.right * frameWidth
            recoveryRows[base + 3] = detection.box.bottom * frameHeight
            recoveryRows[base + 4] = detection.confidence
            recoveryRows[base + 5] = detection.classId.toFloat()
        }
        val features = p3Descriptors ?: FloatArray(0)
        val outputRows = FloatArray(maxOf(detections.size, 100) * 7)
        val outputIds = LongArray(maxOf(detections.size, 100))
        val count = UltralyticsTrackerNative.nativeUpdate(
            handle,
            ptsNs,
            frameWidth,
            frameHeight,
            luma,
            lumaStride,
            rows,
            recoveryRows,
            features,
            outputRows,
            outputIds,
        )
        check(count >= 0) { "Native Ultralytics tracker update failed" }
        return List(count) { index ->
            val base = index * 7
            NativeTrackedDetection(
                detectionIndex = outputRows[base].toInt(),
                left = outputRows[base + 1],
                top = outputRows[base + 2],
                right = outputRows[base + 3],
                bottom = outputRows[base + 4],
                trackId = outputIds[index],
                confidence = outputRows[base + 5],
                classId = outputRows[base + 6].toInt(),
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
