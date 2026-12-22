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
    }

    /** Convert a crop-local normalized box to the full source-frame coordinates. */
    fun toSource(box: NormalizedBox): NormalizedBox = NormalizedBox(
        ((left + box.left * width) / sourceWidth.toFloat()).coerceIn(0f, 1f),
        ((top + box.top * height) / sourceHeight.toFloat()).coerceIn(0f, 1f),
        ((left + box.right * width) / sourceWidth.toFloat()).coerceIn(0f, 1f),
        ((top + box.bottom * height) / sourceHeight.toFloat()).coerceIn(0f, 1f),
    )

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
