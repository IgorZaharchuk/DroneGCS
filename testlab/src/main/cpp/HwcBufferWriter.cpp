#include <jni.h>
#include <android/hardware_buffer.h>
#include <android/hardware_buffer_jni.h>

#include <cerrno>
#include <cstdint>
#include <poll.h>
#include <string>
#include <unistd.h>

namespace {

jstring ToJavaString(JNIEnv* env, const std::string& value) {
    return env->NewStringUTF(value.c_str());
}

}  // namespace

extern "C" JNIEXPORT jstring JNICALL
Java_ru_dronegcs_testlab_HwcOutputDiagnostics_nativeFillHardwareBuffer(
    JNIEnv* env,
    jobject /* thiz */,
    jobject hardware_buffer,
    jint width,
    jint height) {
    AHardwareBuffer* buffer = AHardwareBuffer_fromHardwareBuffer(env, hardware_buffer);
    if (buffer == nullptr) return ToJavaString(env, "error=AHardwareBuffer_fromHardwareBuffer-null");

    AHardwareBuffer_Desc desc{};
    AHardwareBuffer_describe(buffer, &desc);
    if (desc.width != static_cast<uint32_t>(width) ||
        desc.height != static_cast<uint32_t>(height) ||
        desc.format != AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM) {
        return ToJavaString(env, "error=unexpected-buffer-description");
    }

    void* pixels = nullptr;
    const int lock_result = AHardwareBuffer_lock(
        buffer,
        AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN,
        -1,
        nullptr,
        &pixels);
    if (lock_result != 0 || pixels == nullptr) {
        return ToJavaString(env, "error=AHardwareBuffer_lock:" + std::to_string(lock_result));
    }

    auto* bytes = static_cast<uint8_t*>(pixels);
    const uint32_t stride = desc.stride;
    for (uint32_t y = 0; y < desc.height; ++y) {
        auto* row = bytes + static_cast<size_t>(y) * stride * 4u;
        for (uint32_t x = 0; x < desc.width; ++x) {
            uint8_t* pixel = row + static_cast<size_t>(x) * 4u;
            if (x < desc.width / 2u && y < desc.height / 2u) {
                pixel[0] = 229; pixel[1] = 57;  pixel[2] = 53;
            } else if (x >= desc.width / 2u && y < desc.height / 2u) {
                pixel[0] = 67;  pixel[1] = 160; pixel[2] = 71;
            } else if (x < desc.width / 2u) {
                pixel[0] = 30;  pixel[1] = 136; pixel[2] = 229;
            } else {
                pixel[0] = 255; pixel[1] = 193; pixel[2] = 7;
            }
            pixel[3] = 255;
        }
    }

    int release_fence_fd = -1;
    const int unlock_result = AHardwareBuffer_unlock(buffer, &release_fence_fd);
    if (unlock_result != 0) {
        if (release_fence_fd >= 0) close(release_fence_fd);
        return ToJavaString(env, "error=AHardwareBuffer_unlock:" + std::to_string(unlock_result));
    }

    bool fence_signaled = true;
    if (release_fence_fd >= 0) {
        pollfd fence_poll{};
        fence_poll.fd = release_fence_fd;
        fence_poll.events = POLLIN;
        int poll_result;
        do {
            poll_result = poll(&fence_poll, 1, -1);
        } while (poll_result < 0 && errno == EINTR);
        fence_signaled = poll_result > 0 && (fence_poll.revents & (POLLIN | POLLERR | POLLHUP)) != 0;
        close(release_fence_fd);
    }
    if (!fence_signaled) return ToJavaString(env, "error=CPU-write-release-fence");

    return ToJavaString(
        env,
        "fill=RGBA8;stridePixels=" + std::to_string(stride) +
        ";format=" + std::to_string(desc.format) +
        ";cpuWriteFence=signaled");
}
