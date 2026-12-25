package ru.dronegcs.ai.preprocess

/**
 * NEON-accelerated best-class reduction for YOLO channels-first output.
 * The native implementation scans class planes across candidates, so each
 * SIMD load is contiguous in the original [1, attributes, candidates] tensor.
 */
object NativeYoloScoreReducer {
    val available: Boolean = try {
        System.loadLibrary("dronegcs_yuv_preprocess")
        true
    } catch (_: UnsatisfiedLinkError) {
        false
    } catch (_: SecurityException) {
        false
    }

    /**
     * Writes only accepted candidates into caller-owned arrays and returns count.
     * Returns -1 if the native path cannot be used.
     */
    fun reduceChannelsFirst(
        tensor: FloatArray,
        candidateCount: Int,
        classCount: Int,
        threshold: Float,
        candidateIndices: IntArray,
        bestClasses: IntArray,
        confidences: FloatArray,
    ): Int {
        if (!available || candidateCount <= 0 || classCount <= 0 ||
            tensor.size != (classCount + 4) * candidateCount ||
            candidateIndices.size < candidateCount ||
            bestClasses.size < candidateCount ||
            confidences.size < candidateCount
        ) return -1
        return nativeReduce(
            tensor, candidateCount, classCount, threshold,
            candidateIndices, bestClasses, confidences,
        )
    }

    private external fun nativeReduce(
        tensor: FloatArray,
        candidateCount: Int,
        classCount: Int,
        threshold: Float,
        candidateIndices: IntArray,
        bestClasses: IntArray,
        confidences: FloatArray,
    ): Int
}
