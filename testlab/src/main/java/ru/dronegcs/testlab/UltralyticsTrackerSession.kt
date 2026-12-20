package ru.dronegcs.testlab

import ru.dronegcs.ai.core.Detection
import ru.dronegcs.ai.preprocess.VulkanYuvPreprocessor
import java.nio.ByteBuffer
import java.io.Closeable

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
) : Closeable {
    private var lastPtsNs: Long? = null
    private var gpuGmcActive = false
    private var handle: Long = UltralyticsTrackerNative.nativeCreate(confidenceThreshold).also {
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
        gmcFlow: FloatArray? = null,
    ): List<NativeTrackedDetection> {
        check(handle != 0L) { "Tracker session is closed" }
        require(frameWidth > 0 && frameHeight > 0 && lumaStride >= frameWidth)
        require(lumaBuffer.isDirect && lumaBuffer.remaining() >= lumaStride * frameHeight)
        require(gmcFlow == null || gmcFlow.size == 2000) { "GPU GMC flow must contain 400 five-float records" }
        val luma = lumaBuffer.slice()
        var effectiveGmcFlow = gmcFlow
        val previousPts = lastPtsNs
        if (previousPts != null && ptsNs <= previousPts) {
            if (gpuGmcActive) VulkanYuvPreprocessor.resetGmcHistory()
            gpuGmcActive = false
            effectiveGmcFlow = null
        }
        if (effectiveGmcFlow == null && gpuGmcActive) {
            VulkanYuvPreprocessor.resetGmcHistory()
            gpuGmcActive = false
        } else if (effectiveGmcFlow != null) {
            gpuGmcActive = true
        }
        lastPtsNs = ptsNs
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
        val recoveryRows = FloatArray(recoveryCandidates.size * 6)
        recoveryCandidates.forEachIndexed { index, detection ->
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
            effectiveGmcFlow ?: FloatArray(0),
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
        VulkanYuvPreprocessor.resetGmcHistory()
        gpuGmcActive = false
        lastPtsNs = null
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
