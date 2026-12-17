package ru.dronegcs.ai.core

/** Pixel layouts accepted by the AI frame pipeline. */
enum class PixelFormat {
    /** One interleaved Y+VU plane. */
    NV21,
    /** Three independently-strided Y, U, and V planes. */
    YUV_420_888,
}
