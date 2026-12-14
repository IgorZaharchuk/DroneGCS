#include <jni.h>
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstddef>
#include <limits>

namespace {
inline uint8_t sample(const uint8_t* p, int row, int pixel, int x, int y) {
    return p[static_cast<ptrdiff_t>(y) * row + static_cast<ptrdiff_t>(x) * pixel];
}
inline float lerp(float a, float b, float t) { return a + (b - a) * t; }
inline float bilerp(float a, float b, float c, float d, float x, float y) {
    return lerp(lerp(a, b, x), lerp(c, d, x), y);
}
inline int clamp8(float value) {
    return std::max(0, std::min(255, static_cast<int>(std::floor(value + 0.5f))));
}
inline bool planeFits(jint position, jint limit, jlong capacity,
                      jint width, jint height, jint rowStride, jint pixelStride) {
    if (position < 0 || limit < position || static_cast<jlong>(limit) > capacity ||
        width <= 0 || height <= 0 || rowStride <= 0 || pixelStride <= 0) return false;
    const jlong rowExtent = static_cast<jlong>(width - 1) * pixelStride + 1;
    if (rowExtent > rowStride) return false;
    const jlong last = static_cast<jlong>(position) +
        static_cast<jlong>(height - 1) * rowStride + rowExtent - 1;
    return last >= position && last < limit;
}
}

inline void mapToSource(int x, int y, int width, int height, int rotation, int& sx, int& sy) {
    switch (rotation) {
        case 90: sx = y; sy = height - 1 - x; break;
        case 180: sx = width - 1 - x; sy = height - 1 - y; break;
        case 270: sx = width - 1 - y; sy = x; break;
        default: sx = x; sy = y; break;
    }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_ru_dronegcs_ai_preprocess_NativeYuvPreprocessor_process(
    JNIEnv* env, jobject,
    jobject yBuffer, jint yPosition, jint yLimit, jint yRow, jint yPixel,
    jobject uBuffer, jint uPosition, jint uLimit, jint uRow, jint uPixel,
    jobject vBuffer, jint vPosition, jint vLimit, jint vRow, jint vPixel,
    jint width, jint height, jint format, jint rotation,
    jfloatArray outputArray, jint targetWidth, jint targetHeight, jfloat pad) {

    // Native acceleration is deliberately limited to three-plane YUV_420_888.
    // NV21 remains on the bounds-checked Kotlin path until its producer layout
    // is represented explicitly rather than inferred from the luma row stride.
    if (format != 1 || !yBuffer || !uBuffer || !vBuffer ||
        width <= 0 || height <= 0 || targetWidth <= 0 || targetHeight <= 0 ||
        (rotation != 0 && rotation != 90 && rotation != 180 && rotation != 270) ||
        !std::isfinite(pad) || pad < 0.0f || pad > 1.0f) return JNI_FALSE;

    auto* yBase = static_cast<uint8_t*>(env->GetDirectBufferAddress(yBuffer));
    auto* uBase = static_cast<uint8_t*>(env->GetDirectBufferAddress(uBuffer));
    auto* vBase = static_cast<uint8_t*>(env->GetDirectBufferAddress(vBuffer));
    const jlong yCapacity = env->GetDirectBufferCapacity(yBuffer);
    const jlong uCapacity = env->GetDirectBufferCapacity(uBuffer);
    const jlong vCapacity = env->GetDirectBufferCapacity(vBuffer);
    if (!yBase || !uBase || !vBase ||
        !planeFits(yPosition, yLimit, yCapacity, width, height, yRow, yPixel) ||
        !planeFits(uPosition, uLimit, uCapacity, (width + 1) / 2, (height + 1) / 2, uRow, uPixel) ||
        !planeFits(vPosition, vLimit, vCapacity, (width + 1) / 2, (height + 1) / 2, vRow, vPixel)) {
        return JNI_FALSE;
    }

    const int orientedWidth = (rotation == 90 || rotation == 270) ? height : width;
    const int orientedHeight = (rotation == 90 || rotation == 270) ? width : height;
    const jlong pixels64 = static_cast<jlong>(targetWidth) * targetHeight;
    if (pixels64 <= 0 || pixels64 > std::numeric_limits<jint>::max() / 3 ||
        !outputArray || env->GetArrayLength(outputArray) != pixels64 * 3) return JNI_FALSE;
    const int pixels = static_cast<int>(pixels64);

    const uint8_t* yp = yBase + yPosition;
    const uint8_t* up = uBase + uPosition;
    const uint8_t* vp = vBase + vPosition;

    jboolean copied = JNI_FALSE;
    auto* out = env->GetFloatArrayElements(outputArray, &copied);
    if (!out) return JNI_FALSE;
    std::fill(out, out + pixels * 3, pad);

    const float scale = std::min(static_cast<float>(targetWidth) / orientedWidth,
                                 static_cast<float>(targetHeight) / orientedHeight);
    const int rw = std::max(1, std::min(targetWidth, static_cast<int>(std::floor(orientedWidth * scale + 0.5f))));
    const int rh = std::max(1, std::min(targetHeight, static_cast<int>(std::floor(orientedHeight * scale + 0.5f))));
    const int left = (targetWidth - rw) / 2;
    const int top = (targetHeight - rh) / 2;

    for (int dy = 0; dy < rh; ++dy) {
        const float sy = std::max(0.0f, std::min(static_cast<float>(orientedHeight - 1),
            (dy + 0.5f) * orientedHeight / rh - 0.5f));
        const int y0 = static_cast<int>(sy), y1 = std::min(y0 + 1, orientedHeight - 1);
        const float fy = sy - y0;
        for (int dx = 0; dx < rw; ++dx) {
            const float sx = std::max(0.0f, std::min(static_cast<float>(orientedWidth - 1),
                (dx + 0.5f) * orientedWidth / rw - 0.5f));
            const int x0 = static_cast<int>(sx), x1 = std::min(x0 + 1, orientedWidth - 1);
            const float fx = sx - x0;

            int rx00, ry00, rx10, ry10, rx01, ry01, rx11, ry11;
            mapToSource(x0,y0,width,height,rotation,rx00,ry00);
            mapToSource(x1,y0,width,height,rotation,rx10,ry10);
            mapToSource(x0,y1,width,height,rotation,rx01,ry01);
            mapToSource(x1,y1,width,height,rotation,rx11,ry11);
            const float yy = bilerp(sample(yp,yRow,yPixel,rx00,ry00), sample(yp,yRow,yPixel,rx10,ry10),
                                    sample(yp,yRow,yPixel,rx01,ry01), sample(yp,yRow,yPixel,rx11,ry11), fx, fy);
            const int cx0=rx00/2, cx1=rx10/2, cy0=ry00/2, cy1=ry10/2;
            const int cx2=rx01/2, cx3=rx11/2, cy2=ry01/2, cy3=ry11/2;
            const float uu = bilerp(sample(up,uRow,uPixel,cx0,cy0),sample(up,uRow,uPixel,cx1,cy1),
                                    sample(up,uRow,uPixel,cx2,cy2),sample(up,uRow,uPixel,cx3,cy3),fx,fy);
            const float vv = bilerp(sample(vp,vRow,vPixel,cx0,cy0),sample(vp,vRow,vPixel,cx1,cy1),
                                    sample(vp,vRow,vPixel,cx2,cy2),sample(vp,vRow,vPixel,cx3,cy3),fx,fy);

            const float c = std::max(0.0f, yy - 16.0f), d = uu - 128.0f, e = vv - 128.0f;
            const float r = clamp8((298.0f*c + 409.0f*e) / 256.0f) / 255.0f;
            const float g = clamp8((298.0f*c - 100.0f*d - 208.0f*e) / 256.0f) / 255.0f;
            const float b = clamp8((298.0f*c + 516.0f*d) / 256.0f) / 255.0f;
            const int index = (top + dy) * targetWidth + left + dx;
            out[index] = r; out[pixels + index] = g; out[2*pixels + index] = b;
        }
    }
    env->ReleaseFloatArrayElements(outputArray, out, 0);
    return JNI_TRUE;
}
