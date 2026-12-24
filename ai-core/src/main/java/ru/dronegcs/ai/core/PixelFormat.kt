package ru.dronegcs.ai.core

/** Pixel layouts accepted by the AI frame pipeline. */
enum class PixelFormat {
    /** Three independently-strided Y, U, and V planes. */
    YUV_420_888,
    /**
     * Packed YUYV 4:2:2 (Y0 U0 Y1 V0) from a raw UVC transport callback.
     * A frame uses one plane with rowStride >= width * 2 and pixelStride = 2.
     * The callback-owned memory must be copied/retained before its callback returns.
     */
    YUYV,
    /**
     * Generic single-plane Y + interleaved VU layout for utility readers/tests.
     * This remains supported by Yuv420Reader but is not emitted by active AI sources.
     */
    NV21,
}
