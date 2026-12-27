package ru.dronegcs.ai.backend.litert;


/** JNI entry points for the pinned Ultralytics tracker used by production AI profiles. */
public final class UltralyticsTrackerNative {
    static { System.loadLibrary("dronegcs_ultralytics_tracker"); }
    private UltralyticsTrackerNative() {}
    public static native long nativeCreate(float confidenceThreshold);
    public static native void nativeReset(long handle);
    public static native void nativeDestroy(long handle);
    public static native String nativeGetLastTimingInfo(long handle);
    public static native int nativeUpdate(
            long handle, long ptsNs, long sequenceNumber, int frameWidth, int frameHeight,
            float[] detectionRows, float[] recoveryRows, float[] p3Descriptors, float[] gmcFlowRows, float[] outputRows, long[] outputIds);
    /** Test Lab only: output [ok,inliers,a,b,tx,ty,meanErrorPx,pairCount]. */
    public static native int nativeEstimateGmc(float[] flowRows, float[] output);
}
