package ru.dronegcs.ai.core

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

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
