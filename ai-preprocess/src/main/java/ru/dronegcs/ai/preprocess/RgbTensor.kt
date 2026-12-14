package ru.dronegcs.ai.preprocess

/**
 * RGB image tensor in planar CHW layout, values normalized to [0, 1].
 * The channel planes are contiguous: R, then G, then B.
 */
data class RgbTensor(
    val width: Int,
    val height: Int,
    val data: FloatArray,
) {
    init {
        require(width > 0 && height > 0)
        require(data.size.toLong() == width.toLong() * height * 3L)
    }

    fun red(x: Int, y: Int): Float = data[y * width + x]
    fun green(x: Int, y: Int): Float = data[width * height + y * width + x]
    fun blue(x: Int, y: Int): Float = data[2 * width * height + y * width + x]
}
