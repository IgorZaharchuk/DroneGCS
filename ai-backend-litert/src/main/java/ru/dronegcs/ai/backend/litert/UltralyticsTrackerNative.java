package ru.dronegcs.ai.backend.litert;

import java.nio.ByteBuffer;

/** JNI entry points for the pinned Ultralytics tracker used by production AI profiles. */
public final class UltralyticsTrackerNative {
    static { System.loadLibrary("dronegcs_ultralytics_tracker"); }
    private UltralyticsTrackerNative() {}
    public static native long nativeCreate(float confidenceThreshold);
    public static native void nativeReset(long handle);
    public static native void nativeDestroy(long handle);
    public static native int nativeUpdate(
            long handle, long ptsNs, int frameWidth, int frameHeight,
            ByteBuffer lumaBuffer, int lumaStride, float[] detectionRows, float[] recoveryRows, float[] p3Descriptors, float[] outputRows, long[] outputIds);
}
