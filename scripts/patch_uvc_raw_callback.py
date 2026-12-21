#!/usr/bin/env python3
"""Idempotently add a raw UVC transport-frame callback to pinned AUSBC sources."""
from pathlib import Path

ROOT = Path("uvc")

def edit(rel, transform):
    path = ROOT / rel
    source = path.read_text()
    updated = transform(source)
    if updated != source:
        path.write_text(updated)

def replace_once(source, old, new, label):
    count = source.count(old)
    if count == 0 and new in source:
        return source
    if count != 1:
        raise SystemExit(f"{label}: expected one anchor, found {count}")
    return source.replace(old, new)

def patch_header(s):
    s = replace_once(
        s,
        "\tjobject mFrameCallbackObj;\n",
        "\tjobject mFrameCallbackObj;\n"
        "\tpthread_mutex_t rawFrameCallbackMutex;\n"
        "\tjobject rawFrameCallbackObj;\n"
        "\tjmethodID rawFrameCallbackMethod;\n",
        "UVCPreview raw callback fields",
    )
    s = replace_once(
        s,
        "\tvoid do_preview(uvc_stream_ctrl_t *ctrl);\n",
        "\tvoid do_preview(uvc_stream_ctrl_t *ctrl, JNIEnv *env);\n"
        "\tvoid dispatchRawFrame(JNIEnv *env, uvc_frame_t *frame);\n",
        "UVCPreview raw callback methods",
    )
    s = replace_once(
        s,
        "\tint setFrameCallback(JNIEnv *env, jobject frame_callback_obj, int pixel_format);\n",
        "\tint setFrameCallback(JNIEnv *env, jobject frame_callback_obj, int pixel_format);\n"
        "\tint setRawFrameCallback(JNIEnv *env, jobject callback);\n",
        "UVCPreview raw callback setter",
    )
    return s

def patch_preview_cpp(s):
    if "#include <time.h>" not in s:
        anchor = "#include <unistd.h>\n"
        s = replace_once(s, anchor, anchor + "#include <time.h>\n", "UVCPreview time include")
    s = replace_once(
        s,
        "\tmFrameCallbackObj(NULL),\n\tmFrameCallbackFunc(NULL),",
        "\tmFrameCallbackObj(NULL),\n"
        "\trawFrameCallbackObj(NULL),\n"
        "\trawFrameCallbackMethod(NULL),\n"
        "\tmFrameCallbackFunc(NULL),",
        "UVCPreview raw callback constructor",
    )
    s = replace_once(
        s,
        "\tpthread_mutex_init(&capture_mutex, NULL);\n",
        "\tpthread_mutex_init(&capture_mutex, NULL);\n"
        "\tpthread_mutex_init(&rawFrameCallbackMutex, NULL);\n",
        "UVCPreview raw callback mutex init",
    )
    s = replace_once(
        s,
        "\tpthread_mutex_destroy(&capture_mutex);\n",
        "\tpthread_mutex_destroy(&capture_mutex);\n"
        "\tpthread_mutex_destroy(&rawFrameCallbackMutex);\n",
        "UVCPreview raw callback mutex destroy",
    )
    setter_anchor = "\nvoid UVCPreview::callbackPixelFormatChanged() {"
    setter = r"""

int UVCPreview::setRawFrameCallback(JNIEnv *env, jobject callback) {
    jobject global = callback ? env->NewGlobalRef(callback) : NULL;
    if (callback && !global) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return EXIT_FAILURE;
    }

    pthread_mutex_lock(&rawFrameCallbackMutex);
    jobject previous = rawFrameCallbackObj;
    rawFrameCallbackObj = global;
    rawFrameCallbackMethod = NULL;
    if (global) {
        jclass clazz = env->GetObjectClass(global);
        if (clazz) {
            rawFrameCallbackMethod = env->GetMethodID(
                clazz, "onFrame", "(Ljava/nio/ByteBuffer;IIIJI)V");
            env->DeleteLocalRef(clazz);
        }
        if (env->ExceptionCheck()) env->ExceptionClear();
        if (!rawFrameCallbackMethod) {
            rawFrameCallbackObj = NULL;
            env->DeleteGlobalRef(global);
            global = NULL;
        }
    }
    pthread_mutex_unlock(&rawFrameCallbackMutex);

    if (previous) env->DeleteGlobalRef(previous);
    return callback && !global ? EXIT_FAILURE : EXIT_SUCCESS;
}

void UVCPreview::dispatchRawFrame(JNIEnv *env, uvc_frame_t *frame) {
    if (!env || !frame || !frame->data || frame->actual_bytes == 0) return;

    jobject callback = NULL;
    jmethodID method = NULL;
    pthread_mutex_lock(&rawFrameCallbackMutex);
    if (rawFrameCallbackObj && rawFrameCallbackMethod) {
        callback = env->NewLocalRef(rawFrameCallbackObj);
        method = rawFrameCallbackMethod;
    }
    pthread_mutex_unlock(&rawFrameCallbackMutex);
    if (!callback || !method) {
        if (callback) env->DeleteLocalRef(callback);
        return;
    }

    const jint format = frame->frame_format == UVC_FRAME_FORMAT_MJPEG ? 1 :
        (frame->frame_format == UVC_FRAME_FORMAT_YUYV ? 0 : -1);
    const size_t minimumBytes = static_cast<size_t>(frame->width) *
        static_cast<size_t>(frame->height) * 2u;
    if (format < 0 || (format == 0 && frame->actual_bytes < minimumBytes)) {
        env->DeleteLocalRef(callback);
        return;
    }

    jobject buffer = env->NewDirectByteBuffer(
        frame->data, static_cast<jlong>(frame->actual_bytes));
    if (buffer) {
        struct timespec timestamp;
        clock_gettime(CLOCK_MONOTONIC, &timestamp);
        const jlong timestampNs =
            static_cast<jlong>(timestamp.tv_sec) * 1000000000LL + timestamp.tv_nsec;
        env->CallVoidMethod(callback, method, buffer, format,
            static_cast<jint>(frame->width), static_cast<jint>(frame->height),
            timestampNs, static_cast<jint>(frame->actual_bytes));
        if (env->ExceptionCheck()) env->ExceptionClear();
        env->DeleteLocalRef(buffer);
    }
    env->DeleteLocalRef(callback);
}
"""
    s = replace_once(s, setter_anchor, setter + setter_anchor, "UVCPreview raw callback implementation")
    s = replace_once(
        s,
        "void *UVCPreview::preview_thread_func(void *vptr_args) {\n"
        "\tint result;\n\n"
        "\tENTER();\n"
        "\tUVCPreview *preview = reinterpret_cast<UVCPreview *>(vptr_args);\n"
        "\tif (LIKELY(preview)) {\n"
        "\t\tuvc_stream_ctrl_t ctrl;\n"
        "\t\tresult = preview->prepare_preview(&ctrl);\n"
        "\t\tif (LIKELY(!result)) {\n"
        "\t\t\tpreview->do_preview(&ctrl);\n"
        "\t\t}\n"
        "\t}\n"
        "\tPRE_EXIT();\n"
        "\tpthread_exit(NULL);\n"
        "}",
        "void *UVCPreview::preview_thread_func(void *vptr_args) {\n"
        "\tint result;\n"
        "\tJavaVM *vm = getVM();\n"
        "\tJNIEnv *env = NULL;\n"
        "\tconst bool attached = vm && vm->AttachCurrentThread(&env, NULL) == JNI_OK;\n\n"
        "\tENTER();\n"
        "\tUVCPreview *preview = reinterpret_cast<UVCPreview *>(vptr_args);\n"
        "\tif (LIKELY(preview)) {\n"
        "\t\tuvc_stream_ctrl_t ctrl;\n"
        "\t\tresult = preview->prepare_preview(&ctrl);\n"
        "\t\tif (LIKELY(!result)) {\n"
        "\t\t\tpreview->do_preview(&ctrl, attached ? env : NULL);\n"
        "\t\t}\n"
        "\t}\n"
        "\tPRE_EXIT();\n"
        "\tif (attached) vm->DetachCurrentThread();\n"
        "\tpthread_exit(NULL);\n"
        "}",
        "UVCPreview attach raw callback thread",
    )
    s = replace_once(s, "void UVCPreview::do_preview(uvc_stream_ctrl_t *ctrl) {",
                        "void UVCPreview::do_preview(uvc_stream_ctrl_t *ctrl, JNIEnv *env) {",
                        "UVCPreview do_preview signature")
    s = replace_once(
        s,
        "\t\t\t\tif (LIKELY(frame_mjpeg)) {\n"
        "\t\t\t\t\tframe = get_frame(frame_mjpeg->width * frame_mjpeg->height * 2);",
        "\t\t\t\tif (LIKELY(frame_mjpeg)) {\n"
        "\t\t\t\t\tframe = get_frame(frame_mjpeg->width * frame_mjpeg->height * 2);",
        "UVCPreview remove compressed MJPEG callback",
    )
    s = replace_once(
        s,
        "\t\t\t\t\tif (LIKELY(!result)) {\n"
        "\t\t\t\t\t\tframe = draw_preview_one(frame, &mPreviewWindow, uvc_any2rgbx, 4);",
        "\t\t\t\t\tif (LIKELY(!result)) {\n"
        "\t\t\t\t\t\tdispatchRawFrame(env, frame);\n"
        "\t\t\t\t\t\tframe = draw_preview_one(frame, &mPreviewWindow, uvc_any2rgbx, 4);",
        "UVCPreview decoded MJPEG YUYV callback",
    )
    s = replace_once(
        s,
        "\t\t\t\tif (LIKELY(frame)) {\n"
        "\t\t\t\t\tframe = draw_preview_one(frame, &mPreviewWindow, uvc_any2rgbx, 4);",
        "\t\t\t\tif (LIKELY(frame)) {\n"
        "\t\t\t\t\tdispatchRawFrame(env, frame);\n"
        "\t\t\t\t\tframe = draw_preview_one(frame, &mPreviewWindow, uvc_any2rgbx, 4);",
        "UVCPreview YUYV raw callback",
    )
    return s

def patch_camera_header(s):
    return replace_once(
        s,
        "\tint setFrameCallback(JNIEnv *env, jobject frame_callback_obj, int pixel_format);\n",
        "\tint setFrameCallback(JNIEnv *env, jobject frame_callback_obj, int pixel_format);\n"
        "\tint setRawFrameCallback(JNIEnv *env, jobject callback);\n",
        "UVCCamera raw callback declaration",
    )

def patch_camera_cpp(s):
    anchor = "int UVCCamera::startPreview() {"
    method = """
int UVCCamera::setRawFrameCallback(JNIEnv *env, jobject callback) {
    ENTER();
    int result = EXIT_FAILURE;
    if (mPreview) result = mPreview->setRawFrameCallback(env, callback);
    RETURN(result, int);
}

"""
    return replace_once(s, anchor, method + anchor, "UVCCamera raw callback forwarding")

def patch_jni(s):
    anchor = "static jint nativeSetCaptureDisplay(JNIEnv *env, jobject thiz,"
    method = r"""static jint nativeSetRawFrameCallback(JNIEnv *env, jobject thiz,
    ID_TYPE id_camera, jobject callback) {
    jint result = JNI_ERR;
    ENTER();
    UVCCamera *camera = reinterpret_cast<UVCCamera *>(id_camera);
    if (LIKELY(camera)) {
        result = camera->setRawFrameCallback(env, callback);
    }
    RETURN(result, jint);
}

"""
    s = replace_once(s, anchor, method + anchor, "JNI raw callback function")
    anchor = '\t{ "nativeSetFrameCallback",\t\t\t"(JLcom/jiangdg/uvc/IFrameCallback;I)I", (void *) nativeSetFrameCallback },\n'
    return replace_once(
        s, anchor,
        anchor + '\t{ "nativeSetRawFrameCallback",\t\t"(JLcom/jiangdg/uvc/IRawFrameCallback;)I", (void *) nativeSetRawFrameCallback },\n',
        "JNI raw callback registration",
    )

def patch_java(s):
    s = replace_once(
        s,
        "    public void setFrameCallback(final IFrameCallback callback, final int pixelFormat) {\n"
        "    \tif (mNativePtr != 0) {\n"
        "        \tnativeSetFrameCallback(mNativePtr, callback, pixelFormat);\n"
        "    \t}\n"
        "    }\n",
        "    public void setFrameCallback(final IFrameCallback callback, final int pixelFormat) {\n"
        "    \tif (mNativePtr != 0) {\n"
        "        \tnativeSetFrameCallback(mNativePtr, callback, pixelFormat);\n"
        "    \t}\n"
        "    }\n\n"
        "    /** Installs a callback for original MJPEG or packed YUYV transport frames. */\n"
        "    public void setRawFrameCallback(final IRawFrameCallback callback) {\n"
        "        if (mNativePtr != 0) nativeSetRawFrameCallback(mNativePtr, callback);\n"
        "    }\n",
        "UVCCamera raw callback Java API",
    )
    s = replace_once(
        s,
        "    public synchronized void stopPreview() {\n    \tsetFrameCallback(null, 0);",
        "    public synchronized void stopPreview() {\n    \tsetRawFrameCallback(null);\n    \tsetFrameCallback(null, 0);",
        "UVCCamera clear raw callback on stop",
    )
    s = replace_once(
        s,
        "    public synchronized void destroy() {\n    \tclose();",
        "    public synchronized void destroy() {\n    \tsetRawFrameCallback(null);\n    \tclose();",
        "UVCCamera clear raw callback on destroy",
    )
    anchor = "\tprivate static final native int nativeSetFrameCallback(final long mNativePtr, final IFrameCallback callback, final int pixelFormat);\n"
    return replace_once(
        s, anchor,
        anchor + "\tprivate static final native int nativeSetRawFrameCallback(final long id_camera, final IRawFrameCallback callback);\n",
        "UVCCamera raw callback native declaration",
    )

edit("libuvc/src/main/jni/UVCCamera/UVCPreview.h", patch_header)
edit("libuvc/src/main/jni/UVCCamera/UVCPreview.cpp", patch_preview_cpp)
edit("libuvc/src/main/jni/UVCCamera/UVCCamera.h", patch_camera_header)
edit("libuvc/src/main/jni/UVCCamera/UVCCamera.cpp", patch_camera_cpp)
edit("libuvc/src/main/jni/UVCCamera/serenegiant_usb_UVCCamera.cpp", patch_jni)
edit("libuvc/src/main/java/com/jiangdg/uvc/UVCCamera.java", patch_java)

def patch_camera_uvc(s):
    if "import com.jiangdg.uvc.IRawFrameCallback" not in s:
        anchor = "import com.jiangdg.uvc.UVCCamera\n"
        s = replace_once(s, anchor, anchor + "import com.jiangdg.uvc.IRawFrameCallback\n", "CameraUVC raw callback import")
    s = replace_once(s, "import com.jiangdg.uvc.IFrameCallback\n", "", "remove legacy IFrameCallback import")
    s = replace_once(s, "import com.jiangdg.ausbc.callback.IPreviewDataCallBack\n", "", "remove legacy NV21 callback import")

    legacy_callback = """    private val frameCallBack = IFrameCallback { frame ->
        frame?.apply {
            frame.position(0)
            val data = ByteArray(capacity())
            get(data)
            mCameraRequest?.apply {
                if (data.size != previewWidth * previewHeight * 3 / 2) {
                    return@IFrameCallback
                }
                // for preview callback
                mPreviewDataCbList.forEach { cb ->
                    cb?.onPreviewData(data, previewWidth, previewHeight, IPreviewDataCallBack.DataFormat.NV21)
                }
                // for image
                if (mNV21DataQueue.size >= MAX_NV21_DATA) {
                    mNV21DataQueue.removeLast()
                }
                mNV21DataQueue.offerFirst(data)
                // for video
                // avoid preview size changed
                putVideoData(data)
            }
        }
    }

"""
    s = replace_once(s, legacy_callback, "", "remove legacy NV21 frame callback")

    legacy_registration = """        // if not opengl render or opengl render with preview callback
        // there should opened
        if (! isNeedGLESRender || mCameraRequest!!.isRawPreviewData || mCameraRequest!!.isCaptureRawImage) {
            mUvcCamera?.setFrameCallback(frameCallBack, UVCCamera.PIXEL_FORMAT_YUV420SP)
        }
"""
    s = replace_once(s, legacy_registration, "", "remove legacy NV21 callback registration")

    method = """    /** Installs the raw UVC transport callback without AUSBC's NV21 conversion path. */
    fun setRawFrameCallback(callback: IRawFrameCallback?) {
        mUvcCamera?.setRawFrameCallback(callback)
    }

"""
    anchor = "    fun getNegotiatedPreviewInfo(): String? {"
    if method not in s:
        s = replace_once(s, anchor, method + anchor, "CameraUVC raw callback API")
    return s


edit("libausbc/src/main/java/com/jiangdg/ausbc/camera/CameraUVC.kt", patch_camera_uvc)

interface = ROOT / "libuvc/src/main/java/com/jiangdg/uvc/IRawFrameCallback.java"
interface.parent.mkdir(parents=True, exist_ok=True)
contents = """package com.jiangdg.uvc;

import java.nio.ByteBuffer;

/** Original UVC transport frame. The ByteBuffer is valid only during onFrame. */
public interface IRawFrameCallback {
    int FORMAT_YUYV = 0;

    /** Receives a packed YUYV frame; data is valid only during this callback. */
    void onFrame(ByteBuffer data, int format, int width, int height, long timestampNs, int actualBytes);
}
"""
if interface.exists():
    if interface.read_text() != contents:
        raise SystemExit("IRawFrameCallback already exists with unexpected contents")
else:
    interface.write_text(contents)
print("Patched pinned AUSBC with raw UVC transport callback.")
