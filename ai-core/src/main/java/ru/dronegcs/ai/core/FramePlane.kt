package ru.dronegcs.ai.core

import java.nio.ByteBuffer

/**
 * Read-only view of one image plane. Strides are expressed in bytes.
 * The buffer's current position and limit define the accessible region.
 */
data class FramePlane(
    val buffer: ByteBuffer,
    val rowStride: Int,
    val pixelStride: Int,
) {
    init {
        require(rowStride > 0) { "rowStride must be positive" }
        require(pixelStride > 0) { "pixelStride must be positive" }
    }
}
