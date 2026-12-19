package ru.dronegcs.testlab;

import java.nio.ByteBuffer;

/** JNI entry points for the Test Lab-only Ultralytics tracker. */
public final class UltralyticsTrackerNative {
    static {
        System.loadLibrary("dronegcs_ultralytics_tracker");
    }

    private UltralyticsTrackerNative() {}

    public static native long nativeCreate(float confidenceThreshold);
    public static native void nativeReset(long handle);
    public static native void nativeDestroy(long handle);

    /**
     * Detection rows are [x1, y1, x2, y2, confidence, classId].
     * Output rows are [detectionIndex, x1, y1, x2, y2, confidence, classId];
     * track IDs are written to the parallel outputIds array.
     */
    public static native int nativeUpdate(
            long handle,
            long ptsNs,
            int frameWidth,
            int frameHeight,
            ByteBuffer lumaBuffer,
            int lumaStride,
            float[] detectionRows,
            float[] recoveryRows,
            float[] p3Descriptors,
            float[] outputRows,
            long[] outputIds);
}
