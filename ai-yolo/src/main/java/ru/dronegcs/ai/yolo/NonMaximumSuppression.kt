package ru.dronegcs.ai.yolo

import ru.dronegcs.ai.core.Detection

/** Deterministic greedy non-maximum suppression over normalized source-frame boxes. */
object NonMaximumSuppression {
    fun apply(
        detections: List<Detection>,
        iouThreshold: Float,
        maxDetections: Int = 100,
        classAware: Boolean = true,
        classGroupIds: List<Int>? = null,
    ): List<Detection> {
        require(classGroupIds == null || detections.all { it.classId in classGroupIds.indices }) {
            "classGroupIds must cover every detection classId"
        }
        require(iouThreshold in 0f..1f)
        require(maxDetections > 0)
        if (detections.isEmpty()) return emptyList()

        val sorted = detections.withIndex()
            .sortedWith(
                compareByDescending<IndexedValue<Detection>> { it.value.confidence }
                    .thenBy { it.index },
            )
        val kept = ArrayList<Detection>(minOf(sorted.size, maxDetections))

        for ((_, candidate) in sorted) {
            val suppressed = kept.any { accepted ->
                (!classAware || if (classGroupIds == null) {
                    accepted.classId == candidate.classId
                } else {
                    classGroupIds[accepted.classId] == classGroupIds[candidate.classId]
                }) &&
                    intersectionOverUnion(accepted, candidate) > iouThreshold
            }
            if (!suppressed) {
                kept += candidate
                if (kept.size == maxDetections) break
            }
        }
        return kept
    }

    fun intersectionOverUnion(first: Detection, second: Detection): Float {
        val left = maxOf(first.box.left, second.box.left)
        val top = maxOf(first.box.top, second.box.top)
        val right = minOf(first.box.right, second.box.right)
        val bottom = minOf(first.box.bottom, second.box.bottom)
        val intersectionWidth = (right - left).coerceAtLeast(0f)
        val intersectionHeight = (bottom - top).coerceAtLeast(0f)
        val intersection = intersectionWidth * intersectionHeight
        if (intersection <= 0f) return 0f

        val firstArea = (first.box.right - first.box.left) * (first.box.bottom - first.box.top)
        val secondArea = (second.box.right - second.box.left) * (second.box.bottom - second.box.top)
        val union = firstArea + secondArea - intersection
        return if (union > 0f) intersection / union else 0f
    }
}
