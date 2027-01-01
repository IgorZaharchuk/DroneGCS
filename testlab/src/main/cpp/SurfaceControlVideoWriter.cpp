#include <jni.h>
#include <android/hardware_buffer.h>
#include <android/hardware_buffer_jni.h>

#include <algorithm>
#include <cerrno>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <poll.h>
#include <string>
#include <unistd.h>

namespace {
jstring ToJavaString(JNIEnv* env, const std::string& value) {
    return env->NewStringUTF(value.c_str());
}

const uint8_t* DirectBytes(JNIEnv* env, jobject buffer, jint position, jint limit) {
    if (buffer == nullptr || position < 0 || limit < position) return nullptr;
    auto* base = static_cast<const uint8_t*>(env->GetDirectBufferAddress(buffer));
    const jlong capacity = env->GetDirectBufferCapacity(buffer);
    if (base == nullptr || capacity < limit) return nullptr;
    return base + position;
}

inline uint8_t ClampInt(int value) {
    return static_cast<uint8_t>(std::clamp(value, 0, 255));
}

void ConvertPixel(int y, int u, int v, bool bt709, bool fullRange,
                  uint8_t* out) {
    const int yy = fullRange ? y * 256 : std::max(0, y - 16) * 298;
    const int cb = u - 128;
    const int cr = v - 128;
    int red, green, blue;
    if (fullRange && bt709) {
        red = yy + 403 * cr; green = yy - 48 * cb - 120 * cr; blue = yy + 475 * cb;
    } else if (fullRange) {
        red = yy + 359 * cr; green = yy - 88 * cb - 183 * cr; blue = yy + 454 * cb;
    } else if (bt709) {
        red = yy + 459 * cr; green = yy - 55 * cb - 136 * cr; blue = yy + 541 * cb;
    } else {
        red = yy + 409 * cr; green = yy - 100 * cb - 208 * cr; blue = yy + 516 * cb;
    }
    out[0] = ClampInt((red + 128) >> 8);
    out[1] = ClampInt((green + 128) >> 8);
    out[2] = ClampInt((blue + 128) >> 8);
    out[3] = 255;
}

}  // namespace

extern "C" JNIEXPORT jstring JNICALL
Java_ru_dronegcs_testlab_SurfaceControlVideoOutput_nativeConvertHardwareBuffer(
    JNIEnv* env, jobject, jobject hardware_buffer,
    jobject y_buffer, jint y_position, jint y_limit, jint y_row_stride, jint y_pixel_stride,
    jobject u_buffer, jint u_position, jint u_limit, jint u_row_stride, jint u_pixel_stride,
    jobject v_buffer, jint v_position, jint v_limit, jint v_row_stride, jint v_pixel_stride,
    jint pixel_format, jint width, jint height, jint rotation,
    jint color_standard, jboolean full_range) {
    AHardwareBuffer* buffer = AHardwareBuffer_fromHardwareBuffer(env, hardware_buffer);
    if (buffer == nullptr) return ToJavaString(env, "FAIL | hardware_buffer_null");
    if (width <= 0 || height <= 0 || (rotation != 0 && rotation != 90 && rotation != 180 && rotation != 270)) {
        return ToJavaString(env, "FAIL | invalid_dimensions_or_rotation");
    }
    const uint8_t* y = DirectBytes(env, y_buffer, y_position, y_limit);
    const uint8_t* u = pixel_format == 0 ? DirectBytes(env, u_buffer, u_position, u_limit) : nullptr;
    const uint8_t* v = pixel_format == 0 ? DirectBytes(env, v_buffer, v_position, v_limit) : nullptr;
    if (y == nullptr || (pixel_format == 0 && (u == nullptr || v == nullptr))) {
        return ToJavaString(env, "FAIL | source_plane_not_direct_or_out_of_bounds");
    }
    if (pixel_format != 0 && pixel_format != 1) return ToJavaString(env, "FAIL | unsupported_pixel_format");
    if (y_row_stride <= 0 || y_pixel_stride <= 0 ||
        (pixel_format == 0 && (u_row_stride <= 0 || v_row_stride <= 0 || u_pixel_stride <= 0 || v_pixel_stride <= 0))) {
        return ToJavaString(env, "FAIL | invalid_plane_stride");
    }
    const size_t y_required = static_cast<size_t>(height - 1) * static_cast<size_t>(y_row_stride) +
        (pixel_format == 1 ? static_cast<size_t>((width + 1) / 2) * 4u
                           : static_cast<size_t>(width - 1) * static_cast<size_t>(y_pixel_stride) + 1u);
    if (static_cast<size_t>(y_limit - y_position) < y_required) {
        return ToJavaString(env, "FAIL | luma_plane_too_small");
    }
    if (pixel_format == 0) {
        const size_t chroma_width = static_cast<size_t>((width + 1) / 2);
        const size_t chroma_height = static_cast<size_t>((height + 1) / 2);
        const size_t u_required = (chroma_height - 1u) * static_cast<size_t>(u_row_stride) +
            (chroma_width - 1u) * static_cast<size_t>(u_pixel_stride) + 1u;
        const size_t v_required = (chroma_height - 1u) * static_cast<size_t>(v_row_stride) +
            (chroma_width - 1u) * static_cast<size_t>(v_pixel_stride) + 1u;
        if (static_cast<size_t>(u_limit - u_position) < u_required ||
            static_cast<size_t>(v_limit - v_position) < v_required) {
            return ToJavaString(env, "FAIL | chroma_plane_too_small");
        }
    }

    AHardwareBuffer_Desc desc{};
    AHardwareBuffer_describe(buffer, &desc);
    const uint32_t output_width = (rotation == 90 || rotation == 270) ? static_cast<uint32_t>(height) : static_cast<uint32_t>(width);
    const uint32_t output_height = (rotation == 90 || rotation == 270) ? static_cast<uint32_t>(width) : static_cast<uint32_t>(height);
    if (desc.width != output_width || desc.height != output_height ||
        desc.format != AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM) {
        return ToJavaString(env, "FAIL | unexpected_output_buffer_description");
    }

    void* pixels = nullptr;
    const int lock_result = AHardwareBuffer_lock(buffer, AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN, -1, nullptr, &pixels);
    if (lock_result != 0 || pixels == nullptr) {
        return ToJavaString(env, "FAIL | AHardwareBuffer_lock:" + std::to_string(lock_result));
    }

    auto* dst = static_cast<uint8_t*>(pixels);
    const bool bt709 = color_standard == 1;
    const bool is_full = full_range == JNI_TRUE;
    for (uint32_t dy = 0; dy < output_height; ++dy) {
        auto* row = dst + static_cast<size_t>(dy) * desc.stride * 4u;
        for (uint32_t dx = 0; dx < output_width; ++dx) {
            int sx = 0, sy = 0;
            switch (rotation) {
                case 90:  sx = static_cast<int>(dy); sy = height - 1 - static_cast<int>(dx); break;
                case 180: sx = width - 1 - static_cast<int>(dx); sy = height - 1 - static_cast<int>(dy); break;
                case 270: sx = width - 1 - static_cast<int>(dy); sy = static_cast<int>(dx); break;
                default:  sx = static_cast<int>(dx); sy = static_cast<int>(dy); break;
            }
            int yy = 0, uu = 128, vv = 128;
            if (pixel_format == 1) {
                const uint8_t* pair = y + static_cast<size_t>(sy) * y_row_stride + static_cast<size_t>(sx / 2) * 4u;
                yy = pair[(sx & 1) ? 2 : 0];
                uu = pair[1];
                vv = pair[3];
            } else {
                yy = y[static_cast<size_t>(sy) * y_row_stride + static_cast<size_t>(sx) * y_pixel_stride];
                uu = u[static_cast<size_t>(sy / 2) * u_row_stride + static_cast<size_t>(sx / 2) * u_pixel_stride];
                vv = v[static_cast<size_t>(sy / 2) * v_row_stride + static_cast<size_t>(sx / 2) * v_pixel_stride];
            }
            ConvertPixel(yy, uu, vv, bt709, is_full, row + static_cast<size_t>(dx) * 4u);
        }
    }

    int release_fence_fd = -1;
    const int unlock_result = AHardwareBuffer_unlock(buffer, &release_fence_fd);
    if (unlock_result != 0) {
        if (release_fence_fd >= 0) close(release_fence_fd);
        return ToJavaString(env, "FAIL | AHardwareBuffer_unlock:" + std::to_string(unlock_result));
    }
    if (release_fence_fd >= 0) {
        pollfd fence_poll{release_fence_fd, POLLIN, 0};
        int poll_result;
        do { poll_result = poll(&fence_poll, 1, -1); } while (poll_result < 0 && errno == EINTR);
        close(release_fence_fd);
        if (poll_result <= 0 || (fence_poll.revents & POLLIN) == 0) {
            return ToJavaString(env, "FAIL | cpu_write_release_fence");
        }
    }
    return ToJavaString(env, "CONVERTED | format=RGBA_8888;stridePixels=" +
        std::to_string(desc.stride) + ";rotation=" + std::to_string(rotation) +
        ";matrix=" + (bt709 ? "BT709" : "BT601") +
        ";range=" + (is_full ? "FULL" : "LIMITED") + ";cpuWriteFence=signaled");
}
