#!/usr/bin/env python3
"""Parse UVC VS_COLORFORMAT descriptors and forward colorimetry to Test Lab."""
from pathlib import Path

ROOT = Path("uvc")

def edit(rel, transform):
    path = ROOT / rel
    source = path.read_text()
    updated = transform(source)
    if updated != source:
        path.write_text(updated)

def once(source, old, new, label):
    count = source.count(old)
    if count == 0 and new in source:
        return source
    if count != 1:
        raise SystemExit(f"{label}: expected one anchor, found {count}")
    return source.replace(old, new)

def patch_public_header(s):
    anchor = "  uint8_t bVariableSize;\n"
    fields = (
        anchor
        + "  /** UVC VS_COLORFORMAT descriptor values; present flag distinguishes absent metadata. */\n"
        + "  uint8_t bColorMatchingDescriptorPresent;\n"
        + "  uint8_t bColorPrimaries;\n"
        + "  uint8_t bTransferCharacteristics;\n"
        + "  uint8_t bMatrixCoefficients;\n"
    )
    return once(s, anchor, fields, "uvc_format_desc colorimetry fields")

def patch_device_parser(s):
    anchor = "\tcase UVC_VS_FRAME_FRAME_BASED:\n\t\tret = uvc_parse_vs_frame_frame(stream_if, block, block_size );\n\t\tbreak;\n"
    case = (
        anchor
        + "\tcase UVC_VS_COLORFORMAT: {\n"
        + "\t\tuvc_format_desc_t *format = stream_if ? stream_if->format_descs : NULL;\n"
        + "\t\tif (block_size < 6) { ret = UVC_ERROR_INVALID_PARAM; break; }\n"
        + "\t\twhile (format && format->next) format = format->next;\n"
        + "\t\tif (!format) { LOGW(\"UVC color matching descriptor has no preceding format\"); break; }\n"
        + "\t\tformat->bColorPrimaries = block[3];\n"
        + "\t\tformat->bTransferCharacteristics = block[4];\n"
        + "\t\tformat->bMatrixCoefficients = block[5];\n"
        + "\t\tformat->bColorMatchingDescriptorPresent = 1;\n"
        + "\t\tbreak;\n"
        + "\t}\n"
    )
    commented = (
        "\tcase UVC_VS_FRAME_FRAME_BASED:\n\t\tret = uvc_parse_vs_frame_frame(stream_if, block, block_size );\n\t\tbreak;\n"
        "//\tcase UVC_VS_COLORFORMAT:\t// FIXME unsupported now\n//\t\tbreak;\n"
    )
    if commented in s:
        return once(s, commented, case, "UVC color descriptor parser switch")
    return once(s, anchor, case, "UVC color descriptor parser switch")

def patch_preview_header(s):
    anchor = "\tjmethodID rawFrameCallbackMethod;\n"
    fields = (
        anchor
        + "\tint mNegotiatedColorPrimaries;\n"
        + "\tint mNegotiatedTransferCharacteristics;\n"
        + "\tint mNegotiatedMatrixCoefficients;\n"
    )
    return once(s, anchor, fields, "UVCPreview color metadata fields")

def patch_preview_cpp(s):
    init_anchor = "\trawFrameCallbackMethod(NULL),\n"
    init = (
        init_anchor
        + "\tmNegotiatedColorPrimaries(-1),\n"
        + "\tmNegotiatedTransferCharacteristics(-1),\n"
        + "\tmNegotiatedMatrixCoefficients(-1),\n"
    )
    s = once(s, init_anchor, init, "UVCPreview color metadata initialization")

    negotiation = (
        "\t\tresult = uvc_get_stream_ctrl_format_size_fps(mDeviceHandle, &ctrl,\n"
        "\t\t\t!requestMode ? UVC_FRAME_FORMAT_YUYV : UVC_FRAME_FORMAT_MJPEG,\n"
        "\t\t\trequestWidth, requestHeight, requestMinFps, requestMaxFps);\n"
    )
    replacement = negotiation + (
        "\t\tmNegotiatedColorPrimaries = -1;\n"
        "\t\tmNegotiatedTransferCharacteristics = -1;\n"
        "\t\tmNegotiatedMatrixCoefficients = -1;\n"
        "\t\tif (result == UVC_SUCCESS && mDeviceHandle && mDeviceHandle->info) {\n"
        "\t\t\tuvc_streaming_interface_t *streamIf = mDeviceHandle->info->stream_ifs;\n"
        "\t\t\twhile (streamIf) {\n"
        "\t\t\t\tif (streamIf->bInterfaceNumber == ctrl.bInterfaceNumber) {\n"
        "\t\t\t\t\tuvc_format_desc_t *format = streamIf->format_descs;\n"
        "\t\t\t\t\twhile (format) {\n"
        "\t\t\t\t\t\tif (format->bFormatIndex == ctrl.bFormatIndex && format->bColorMatchingDescriptorPresent) {\n"
        "\t\t\t\t\t\t\tmNegotiatedColorPrimaries = format->bColorPrimaries;\n"
        "\t\t\t\t\t\t\tmNegotiatedTransferCharacteristics = format->bTransferCharacteristics;\n"
        "\t\t\t\t\t\t\tmNegotiatedMatrixCoefficients = format->bMatrixCoefficients;\n"
        "\t\t\t\t\t\t\tbreak;\n"
        "\t\t\t\t\t\t}\n"
        "\t\t\t\t\t\tformat = format->next;\n"
        "\t\t\t\t\t}\n"
        "\t\t\t\t\tbreak;\n"
        "\t\t\t\t}\n"
        "\t\t\t\tstreamIf = streamIf->next;\n"
        "\t\t\t}\n"
        "\t\t}\n"
    )
    s = once(s, negotiation, replacement, "UVCPreview selected format color metadata lookup")

    signature = '"onFrame", "(Ljava/nio/ByteBuffer;IIIJIIII)V");'
    old_signature = '"onFrame", "(Ljava/nio/ByteBuffer;IIIJI)V");'
    s = once(s, old_signature, signature, "raw callback extended signature")

    call = (
        "\t\tenv->CallVoidMethod(callback, method, buffer, format,\n"
        "\t\t\tstatic_cast<jint>(frame->width), static_cast<jint>(frame->height),\n"
        "\t\t\ttimestampNs, static_cast<jint>(frame->actual_bytes));\n"
    )
    call_new = (
        "\t\tenv->CallVoidMethod(callback, method, buffer, format,\n"
        "\t\t\tstatic_cast<jint>(frame->width), static_cast<jint>(frame->height),\n"
        "\t\t\ttimestampNs, static_cast<jint>(frame->actual_bytes),\n"
        "\t\t\tstatic_cast<jint>(mNegotiatedColorPrimaries),\n"
        "\t\t\tstatic_cast<jint>(mNegotiatedTransferCharacteristics),\n"
        "\t\t\tstatic_cast<jint>(mNegotiatedMatrixCoefficients));\n"
    )
    return once(s, call, call_new, "raw callback color metadata arguments")

def patch_callback_interface(s):
    old = (
        "    void onFrame(ByteBuffer data, int format, int width, int height, long timestampNs, int actualBytes);\n"
    )
    new = (
        "    /** Color values are the raw UVC VS_COLORFORMAT descriptor bytes; -1 means unavailable. */\n"
        "    void onFrame(ByteBuffer data, int format, int width, int height, long timestampNs,\n"
        "                 int actualBytes, int colorPrimaries, int transferCharacteristics,\n"
        "                 int matrixCoefficients);\n"
    )
    return once(s, old, new, "IRawFrameCallback color metadata API")

edit("libuvc/src/main/jni/libuvc/include/libuvc/libuvc.h", patch_public_header)
edit("libuvc/src/main/jni/libuvc/src/device.c", patch_device_parser)
edit("libuvc/src/main/jni/UVCCamera/UVCPreview.h", patch_preview_header)
edit("libuvc/src/main/jni/UVCCamera/UVCPreview.cpp", patch_preview_cpp)
edit("libuvc/src/main/java/com/jiangdg/uvc/IRawFrameCallback.java", patch_callback_interface)
print("Patched UVC color matching descriptor parsing and callback metadata.")
