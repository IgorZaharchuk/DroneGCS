from pathlib import Path

def patch(path, before, after):
    p = Path(path); s = p.read_text(); n = s.count(before)
    if n != 1: raise SystemExit(f"{path}: expected one anchor, found {n}")
    p.write_text(s.replace(before, after))

patch('uvc/libuvc/src/main/java/com/jiangdg/uvc/UVCCamera.java',
      '\tpublic int getCurrentHeight() {\n\t\treturn mCurrentHeight;\n\t}\n',
      '\tpublic int getCurrentHeight() {\n\t\treturn mCurrentHeight;\n\t}\n'
      '\tpublic String getNegotiatedStreamInfo() {\n'
      '\t\treturn mNativePtr != 0 ? nativeGetNegotiatedStreamInfo(mNativePtr) : null;\n\t}\n')
patch('uvc/libuvc/src/main/java/com/jiangdg/uvc/UVCCamera.java',
      '\tprivate static final native String nativeGetSupportedSize(final long id_camera);\n',
      '\tprivate static final native String nativeGetSupportedSize(final long id_camera);\n'
      '\tprivate static final native String nativeGetNegotiatedStreamInfo(final long id_camera);\n')
patch('uvc/libuvc/src/main/jni/UVCCamera/UVCPreview.h', '\tuvc_device_handle_t *mDeviceHandle;\n',
      '\tuvc_device_handle_t *mDeviceHandle;\n'
      '\tvolatile int mProbeSucceeded, mStreamStartSucceeded, mStreamStartError;\n'
      '\tuint8_t mNegotiatedFormatIndex, mNegotiatedFrameIndex;\n'
      '\tuint32_t mNegotiatedFrameInterval, mNegotiatedMaxFrameSize, mNegotiatedMaxPayloadSize;\n')
patch('uvc/libuvc/src/main/jni/UVCCamera/UVCPreview.h',
      '\tint setPreviewSize(int width, int height, int min_fps, int max_fps, int mode, float bandwidth = 1.0f);\n',
      '\tint setPreviewSize(int width, int height, int min_fps, int max_fps, int mode, float bandwidth = 1.0f);\n'
      '\tvoid getNegotiatedStreamInfo(char *buffer, size_t bufferSize) const;\n')
patch('uvc/libuvc/src/main/jni/UVCCamera/UVCPreview.cpp', ':\tmPreviewWindow(NULL),',
      ':\tmDeviceHandle(devh),\n'
      '\tmProbeSucceeded(0), mStreamStartSucceeded(0), mStreamStartError(0),\n'
      '\tmNegotiatedFormatIndex(0), mNegotiatedFrameIndex(0),\n'
      '\tmNegotiatedFrameInterval(0), mNegotiatedMaxFrameSize(0), mNegotiatedMaxPayloadSize(0),\n'
      '\tmPreviewWindow(NULL),')
patch('uvc/libuvc/src/main/jni/UVCCamera/UVCPreview.cpp', '\tmCaptureWindow(NULL),\n\tmDeviceHandle(devh),\n', '\tmCaptureWindow(NULL),\n')
patch('uvc/libuvc/src/main/jni/UVCCamera/UVCPreview.cpp',
      '\tif (LIKELY(!result)) {\n#if LOCAL_DEBUG\n\t\tuvc_print_stream_ctrl(ctrl, stderr);',
      '\tif (LIKELY(!result)) {\n'
      '\t\tmNegotiatedFormatIndex = ctrl->bFormatIndex;\n'
      '\t\tmNegotiatedFrameIndex = ctrl->bFrameIndex;\n'
      '\t\tmNegotiatedFrameInterval = ctrl->dwFrameInterval;\n'
      '\t\tmNegotiatedMaxFrameSize = ctrl->dwMaxVideoFrameSize;\n'
      '\t\tmNegotiatedMaxPayloadSize = ctrl->dwMaxPayloadTransferSize;\n'
      '\t\tmProbeSucceeded = 1;\n'
      '#if LOCAL_DEBUG\n\t\tuvc_print_stream_ctrl(ctrl, stderr);')
patch('uvc/libuvc/src/main/jni/UVCCamera/UVCPreview.cpp',
      '\tuvc_error_t result = uvc_start_streaming_bandwidth(\n\t\tmDeviceHandle, ctrl, uvc_preview_frame_callback, (void *)this, requestBandwidth, 0);\n',
      '\tuvc_error_t result = uvc_start_streaming_bandwidth(\n\t\tmDeviceHandle, ctrl, uvc_preview_frame_callback, (void *)this, requestBandwidth, 0);\n'
      '\tmStreamStartError = result;\n\tmStreamStartSucceeded = (result == UVC_SUCCESS) ? 1 : 0;\n')
patch('uvc/libuvc/src/main/jni/UVCCamera/UVCPreview.cpp', 'void UVCPreview::do_preview(uvc_stream_ctrl_t *ctrl) {',
      'void UVCPreview::getNegotiatedStreamInfo(char *info, size_t infoSize) const {\n'
      '\n'
      '\tif (!info || infoSize == 0) return;\n\tif (!mProbeSucceeded) { snprintf(info, infoSize, "PROBE: not completed"); return; }\n'
      '\tconst double fps = mNegotiatedFrameInterval > 0 ? 10000000.0 / mNegotiatedFrameInterval : 0.0;\n'
      '\tsnprintf(info, sizeof(info), "PROBE: OK; format index: %u; frame index: %u; interval: %u x100ns (%.2f fps); max frame: %u B; max payload: %u B; COMMIT/start: %s (code %d)",\n'
      '\t\t(unsigned)mNegotiatedFormatIndex, (unsigned)mNegotiatedFrameIndex,\n'
      '\t\t(unsigned)mNegotiatedFrameInterval, fps, (unsigned)mNegotiatedMaxFrameSize,\n'
      '\t\t(unsigned)mNegotiatedMaxPayloadSize,\n'
      '\t\tmStreamStartSucceeded ? "OK" : (mStreamStartError == 0 ? "pending" : "failed"), mStreamStartError);\n'
      '\t\n}\n\n'
      'void UVCPreview::do_preview(uvc_stream_ctrl_t *ctrl) {')
patch('uvc/libuvc/src/main/jni/UVCCamera/UVCCamera.h',
      '\tint setPreviewSize(int width, int height, int min_fps, int max_fps, int mode, float bandwidth = DEFAULT_BANDWIDTH);\n',
      '\tint setPreviewSize(int width, int height, int min_fps, int max_fps, int mode, float bandwidth);\n'
      '\tvoid getNegotiatedStreamInfo(char *buffer, size_t bufferSize) const;\n')
patch('uvc/libuvc/src/main/jni/UVCCamera/UVCCamera.cpp',
      'int UVCCamera::setPreviewDisplay(ANativeWindow *preview_window) {',
      'void UVCCamera::getNegotiatedStreamInfo(char *buffer, size_t bufferSize) const {\n'
      '\tif (mPreview) mPreview->getNegotiatedStreamInfo(buffer, bufferSize);\n\telse if (buffer && bufferSize > 0) snprintf(buffer, bufferSize, "UVC preview unavailable");\n}\n\n'
      'int UVCCamera::setPreviewDisplay(ANativeWindow *preview_window) {')
patch('uvc/libuvc/src/main/jni/UVCCamera/serenegiant_usb_UVCCamera.cpp',
      'static jint nativeStartPreview(JNIEnv *env, jobject thiz,',
      'static jstring nativeGetNegotiatedStreamInfo(JNIEnv *env, jobject thiz, ID_TYPE id_camera) {\n'
      '\tUVCCamera *camera = reinterpret_cast<UVCCamera *>(id_camera);\n'
      '\tif (!camera) return NULL;\n'
      '\tchar info[256] = {};\n\tcamera->getNegotiatedStreamInfo(info, sizeof(info));\n'
      '\treturn env->NewStringUTF(info);\n}\n\n'
      'static jint nativeStartPreview(JNIEnv *env, jobject thiz,')
patch('uvc/libuvc/src/main/jni/UVCCamera/serenegiant_usb_UVCCamera.cpp',
      '\t{ "nativeGetSupportedSize",\t\t\t"(J)Ljava/lang/String;", (void *) nativeGetSupportedSize },\n',
      '\t{ "nativeGetSupportedSize",\t\t\t"(J)Ljava/lang/String;", (void *) nativeGetSupportedSize },\n'
      '\t{ "nativeGetNegotiatedStreamInfo",\t"(J)Ljava/lang/String;", (void *) nativeGetNegotiatedStreamInfo },\n')
patch('uvc/libausbc/src/main/java/com/jiangdg/ausbc/camera/CameraUVC.kt',
      '    fun getNegotiatedPreviewInfo(): String? {',
      '    fun getNegotiatedStreamInfo(): String? = mUvcCamera?.negotiatedStreamInfo\n\n'
      '    fun getNegotiatedPreviewInfo(): String? {')
print('Patched UVC Probe/Commit telemetry')