package ru.dronegcs.ai.preprocess

import ru.dronegcs.ai.core.NormalizedBox

/**
 * Pixel crop expressed in the coordinate system of the unrotated source frame.
 * The initial VisDrone Test Lab profile uses a bottom-centred square so the
 * complete lower edge of a landscape FPV frame remains visible.
 */
data class SourcePixelCrop(
    val sourceWidth: Int,
    val sourceHeight: Int,
    val left: Int,
    val top: Int,
    val width: Int,
    val height: Int,
) {
    init {
        require(sourceWidth > 0 && sourceHeight > 0)
        require(width > 0 && height > 0)
        require(left >= 0 && top >= 0)
        require(left + width <= sourceWidth)
        require(top + height <= sourceHeight)
        require(left % 2 == 0 && top % 2 == 0 && width % 2 == 0 && height % 2 == 0) {
            "4:2:0 and packed YUYV crop coordinates must be even"
        }
    }

    /** Byte offset to the crop origin in a packed YUYV plane. */
    fun yuyvByteOffset(rowStride: Int): Int =
        checkedOffset(top.toLong() * rowStride + left.toLong() * 2L, rowStride > 0)

    /** Byte offset to the crop origin in the full-resolution Y plane. */
    fun yPlaneByteOffset(rowStride: Int, pixelStride: Int): Int =
        checkedOffset(top.toLong() * rowStride + left.toLong() * pixelStride, rowStride > 0 && pixelStride > 0)

    /** Byte offset to the crop origin in either half-resolution U or V plane. */
    fun chromaPlaneByteOffset(rowStride: Int, pixelStride: Int): Int =
        checkedOffset((top / 2L) * rowStride + (left / 2L) * pixelStride, rowStride > 0 && pixelStride > 0)

    /**
     * Convert a crop-local normalized box to the full source-frame coordinates.
     * [rotationDegrees] is the clockwise rotation applied by preprocessing after
     * the crop; the inverse transform is applied before adding the crop origin.
     */
    fun toSource(box: NormalizedBox, rotationDegrees: Int = 0): NormalizedBox {
        val unrotated = when (rotationDegrees) {
            0 -> box
            90 -> NormalizedBox(box.top, 1f - box.right, box.bottom, 1f - box.left)
            180 -> NormalizedBox(1f - box.right, 1f - box.bottom, 1f - box.left, 1f - box.top)
            270 -> NormalizedBox(1f - box.bottom, box.left, 1f - box.top, box.right)
            else -> throw IllegalArgumentException("Rotation must be 0, 90, 180 or 270 degrees")
        }
        return NormalizedBox(
            ((left + unrotated.left * width) / sourceWidth.toFloat()).coerceIn(0f, 1f),
            ((top + unrotated.top * height) / sourceHeight.toFloat()).coerceIn(0f, 1f),
            ((left + unrotated.right * width) / sourceWidth.toFloat()).coerceIn(0f, 1f),
            ((top + unrotated.bottom * height) / sourceHeight.toFloat()).coerceIn(0f, 1f),
        )
    }

    /**
     * Preserve the VisDrone training field of view when the source stream is not
     * the canonical 1920x1080 video size. The crop is scaled in source pixels,
     * then Vulkan resizes that square to the fixed 1024x1024 model input.
     */
    fun visDroneProfileCrop(
        sourceWidth: Int,
        sourceHeight: Int,
        modelInputSize: Int = 1024,
        referenceWidth: Int = 1920,
        referenceHeight: Int = 1080,
    ): SourcePixelCrop {
        require(sourceWidth > 0 && sourceHeight > 0)
        require(modelInputSize > 0 && modelInputSize % 2 == 0)
        require(referenceWidth > 0 && referenceHeight > 0)
        require(sourceWidth % 2 == 0 && sourceHeight % 2 == 0) {
            "4:2:0 source dimensions must be even"
        }
        val scale = minOf(
            sourceWidth.toDouble() / referenceWidth,
            sourceHeight.toDouble() / referenceHeight,
        )
        val maxCrop = minOf(sourceWidth, sourceHeight) and -2
        val scaledCrop = (modelInputSize * scale).toInt() and -2
        val cropSize = scaledCrop.coerceAtMost(maxCrop)
        require(cropSize >= 2) { "Source is too small for a chroma-aligned VisDrone crop" }
        return bottomCenteredSquare(sourceWidth, sourceHeight, cropSize)
    }

    private fun checkedOffset(value: Long, validStrides: Boolean): Int {
        require(validStrides) { "Plane strides must be positive" }
        require(value in 0..Int.MAX_VALUE.toLong()) { "Crop byte offset exceeds the supported range" }
        return value.toInt()
    }

    companion object {
        /** Build a square crop centred horizontally and anchored to the bottom. */
        fun bottomCenteredSquare(sourceWidth: Int, sourceHeight: Int, size: Int = 1024): SourcePixelCrop {
            require(sourceWidth > 0 && sourceHeight > 0)
            require(size > 0 && size % 2 == 0) { "Crop size must be positive and even" }
            require(sourceWidth % 2 == 0 && sourceHeight % 2 == 0) {
                "4:2:0 source dimensions must be even"
            }
            require(size <= sourceWidth && size <= sourceHeight) {
                "Crop does not fit source " + sourceWidth + "x" + sourceHeight
            }
            val left = ((sourceWidth - size) / 2) and -2
            val top = (sourceHeight - size) and -2
            return SourcePixelCrop(sourceWidth, sourceHeight, left, top, size, size)
        }
    }
}
