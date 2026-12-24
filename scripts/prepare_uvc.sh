#!/usr/bin/env bash
set -euo pipefail

VERSION="3.6.0"
UPSTREAM_COMMIT="09df386a46e6aef22e4a020105246b2c9805ed05"
WORK_DIR="${RUNNER_TEMP:-/tmp}/android-usb-camera-${VERSION}"
ARCHIVE="${RUNNER_TEMP:-/tmp}/android-usb-camera-${VERSION}.tar.gz"

rm -rf "$WORK_DIR" uvc/libausbc uvc/libuvc uvc/libnative
mkdir -p "$WORK_DIR" uvc
curl --fail --location --silent --show-error \
  "https://github.com/ernestp/AndroidUSBCamera/archive/${UPSTREAM_COMMIT}.tar.gz" \
  --output "$ARCHIVE"
tar -xzf "$ARCHIVE" --strip-components=1 -C "$WORK_DIR"

cp -a "$WORK_DIR/libausbc" uvc/
cp -a "$WORK_DIR/libuvc" uvc/
cp -a "$WORK_DIR/libnative" uvc/

python3 - <<'PY'
from pathlib import Path

camera = Path("uvc/libuvc/src/main/java/com/jiangdg/uvc/UVCCamera.java")
source = camera.read_text()
needle = "\tpublic UsbDevice getDevice() {"
addition = """\t/** Returns the UVC transport format successfully selected by setPreviewSize. */
\tpublic int getCurrentFrameFormat() {
\t\treturn mCurrentFrameFormat;
\t}

\t/** Returns the width successfully selected by setPreviewSize. */
\tpublic int getCurrentWidth() {
\t\treturn mCurrentWidth;
\t}

\t/** Returns the height successfully selected by setPreviewSize. */
\tpublic int getCurrentHeight() {
\t\treturn mCurrentHeight;
\t}

"""
if source.count(needle) != 1:
    raise SystemExit("Could not locate UVCCamera.getDevice insertion point")
camera.write_text(source.replace(needle, addition + needle))

camera_uvc = Path("uvc/libausbc/src/main/java/com/jiangdg/ausbc/camera/CameraUVC.kt")
source = camera_uvc.read_text()
needle = "    private var mUvcCamera: UVCCamera? = null"
addition = """
    /**
     * Reports the transport mode and dimensions accepted by the low-level UVC camera.
     * This is not the decoded pixel format delivered to IPreviewDataCallBack.
     */
    fun getNegotiatedPreviewInfo(): String? {
        val camera = mUvcCamera ?: return null
        val format = when (camera.currentFrameFormat) {
            UVCCamera.FRAME_FORMAT_MJPEG -> "MJPEG"
            UVCCamera.FRAME_FORMAT_YUYV -> "YUYV"
            else -> "unknown"
        }
        return "$format ${camera.currentWidth}x${camera.currentHeight}"
    }
"""
if source.count(needle) != 1:
    raise SystemExit("Could not locate CameraUVC.mUvcCamera insertion point")
camera_uvc.write_text(source.replace(needle, needle + addition))
PY

python3 - <<'PY'
from pathlib import Path
p = Path("uvc/libuvc/src/main/java/com/jiangdg/uvc/UVCCamera.java")
s = p.read_text()
old = '''\t\t\tif (result != 0)
\t\t\t\tthrow new IllegalArgumentException("Failed to set preview size");'''
new = '''\t\t\tif (result != 0)
\t\t\t\tthrow new IllegalArgumentException(
\t\t\t\t\t"Failed to set preview size: " + width + "x" + height +
\t\t\t\t\t", format=" + frameFormat + ", fps=" + min_fps + "-" + max_fps +
\t\t\t\t\t", bandwidth=" + bandwidthFactor + ", nativeResult=" + result);'''
if s.count(old) != 1: raise SystemExit("UVCCamera error anchor not found")
p.write_text(s.replace(old, new))

p = Path("uvc/libausbc/src/main/java/com/jiangdg/ausbc/camera/CameraUVC.kt")
s = p.read_text()
old = '''                Logger.e(TAG, " setPreviewSize failed(format is $previewFormat), try to use other format...")
                mUvcCamera?.setPreviewSize(
                    previewSize.width,
                    previewSize.height,
                    MIN_FS,
                    MAX_FPS,
                    if (previewFormat == UVCCamera.FRAME_FORMAT_YUYV) {
                        UVCCamera.FRAME_FORMAT_MJPEG
                    } else {
                        UVCCamera.FRAME_FORMAT_YUYV
                    },
                    UVCCamera.DEFAULT_BANDWIDTH
                )
            } catch (e: Exception) {
                closeCamera()
                postStateEvent(ICameraStateCallBack.State.ERROR, "err: ${e.localizedMessage}")
                Logger.e(TAG, " setPreviewSize failed, even using yuv format", e)
                return
            }'''
new = '''                val fallbackFormat = if (previewFormat == UVCCamera.FRAME_FORMAT_YUYV) {
                    UVCCamera.FRAME_FORMAT_MJPEG
                } else {
                    UVCCamera.FRAME_FORMAT_YUYV
                }
                Logger.e(TAG, "setPreviewSize failed for format=$previewFormat; retrying $fallbackFormat", e)
                mUvcCamera?.setPreviewSize(
                    previewSize.width, previewSize.height, MIN_FS, MAX_FPS,
                    fallbackFormat, UVCCamera.DEFAULT_BANDWIDTH
                )
            } catch (fallbackError: Exception) {
                val supported = mUvcCamera?.supportedSizeList?.joinToString { "${it.width}x${it.height}" }
                    ?: "unavailable"
                closeCamera()
                val detail = "requested=${previewSize.width}x${previewSize.height}, " +
                    "requestedFormat=$previewFormat, fallbackFormat=" +
                    (if (previewFormat == UVCCamera.FRAME_FORMAT_YUYV) UVCCamera.FRAME_FORMAT_MJPEG else UVCCamera.FRAME_FORMAT_YUYV) + ", " +
                    "firstError=${e.localizedMessage}, fallbackError=${fallbackError.localizedMessage}, " +
                    "advertisedMjpegSizes=$supported"
                postStateEvent(ICameraStateCallBack.State.ERROR, "UVC preview setup failed: $detail")
                Logger.e(TAG, "setPreviewSize failed for both formats: $detail", fallbackError)
                return
            }'''
if s.count(old) != 1: raise SystemExit("CameraUVC fallback anchor not found")
p.write_text(s.replace(old, new))
PY

python3 scripts/patch_uvc_probe.py
python3 scripts/patch_uvc_raw_callback.py
python3 scripts/patch_uvc_color_metadata.py
python3 scripts/patch_uvc_lame_warnings.py
python3 scripts/patch_uvc_android_api.py

python3 - <<'PY'
from pathlib import Path

request = Path("uvc/libausbc/src/main/java/com/jiangdg/ausbc/camera/bean/CameraRequest.kt")
s = request.read_text()
needle = "    var previewHeight: Int = DEFAULT_HEIGHT\n"
addition = """    var previewMinFps: Int = 1
    var previewMaxFps: Int = 31
"""
if s.count(needle) != 1: raise SystemExit("CameraRequest FPS fields anchor not found")
s = s.replace(needle, needle + addition)
needle = """        fun setPreviewHeight(height: Int): Builder {
            mRequest.previewHeight = height
            return this
        }
"""
addition = """
        /** Request an exact UVC frame-rate interval when supported by the device. */
        fun setPreviewFpsRange(minFps: Int, maxFps: Int): Builder {
            require(minFps > 0 && maxFps >= minFps) { "Invalid preview FPS range: $minFps-$maxFps" }
            mRequest.previewMinFps = minFps
            mRequest.previewMaxFps = maxFps
            return this
        }
"""
if s.count(needle) != 1: raise SystemExit("CameraRequest FPS builder anchor not found")
request.write_text(s.replace(needle, needle + addition))

camera = Path("uvc/libausbc/src/main/java/com/jiangdg/ausbc/camera/CameraUVC.kt")
s = camera.read_text()
old = """        var previewSize = getSuitableSize(request.previewWidth, request.previewHeight).apply {
            mCameraRequest!!.previewWidth = width
            mCameraRequest!!.previewHeight = height
        }"""
new = """        val requestedWidth = request.previewWidth
        val requestedHeight = request.previewHeight
        var previewSize = getSuitableSize(requestedWidth, requestedHeight)
        if (previewSize.width != requestedWidth || previewSize.height != requestedHeight) {
            val supported = mUvcCamera?.supportedSizeList?.joinToString { "${it.width}x${it.height}" } ?: "unavailable"
            closeCamera()
            postStateEvent(
                ICameraStateCallBack.State.ERROR,
                "Exact UVC resolution unavailable: requested=${requestedWidth}x${requestedHeight}, selected=${previewSize.width}x${previewSize.height}, advertised=$supported"
            )
            return
        }"""
if s.count(old) != 1: raise SystemExit("CameraUVC exact-resolution anchor not found")
s = s.replace(old, new)
s = s.replace("                MIN_FS,\n                MAX_FPS,\n                previewFormat,", "                request.previewMinFps,\n                request.previewMaxFps,\n                previewFormat,")
s = s.replace("                    previewSize.width, previewSize.height, MIN_FS, MAX_FPS,\n                    fallbackFormat,", "                    previewSize.width, previewSize.height, request.previewMinFps, request.previewMaxFps,\n                    fallbackFormat,")
if "MIN_FS,\n                MAX_FPS,\n                previewFormat," in s or "MIN_FS, MAX_FPS" in s:
    raise SystemExit("CameraUVC still contains hard-coded FPS request")
camera.write_text(s)
PY

echo "Prepared AndroidUSBCamera ${VERSION} with UVC PROBE/COMMIT diagnostics."
