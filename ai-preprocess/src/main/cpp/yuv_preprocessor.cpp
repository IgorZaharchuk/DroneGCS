#include <jni.h>
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstddef>

namespace {
inline uint8_t sample(const uint8_t* p, int row, int pixel, int x, int y) {
    return p[static_cast<ptrdiff_t>(y) * row + static_cast<ptrdiff_t>(x) * pixel];
}
inline float lerp(float a, float b, float t) { return a + (b - a) * t; }
inline float bilerp(float a, float b, float c, float d, float x, float y) {
    return lerp(lerp(a, b, x), lerp(c, d, x), y);
}
inline float clamp8(float v) { return std::max(0.0f, std::min(255.0f, v)); }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_ru_dronegcs_ai_preprocess_NativeYuvPreprocessor_process(
    JNIEnv* env, jobject,
    jobject yBuffer, jint yPosition, jint yRow, jint yPixel,
    jobject uBuffer, jint uPosition, jint uRow, jint uPixel,
    jobject vBuffer, jint vPosition, jint vRow, jint vPixel,
    jint width, jint height, jint format,
    jfloatArray outputArray, jint targetWidth, jint targetHeight, jfloat pad) {

    auto* yBase = static_cast<uint8_t*>(env->GetDirectBufferAddress(yBuffer));
    auto* uBase = uBuffer ? static_cast<uint8_t*>(env->GetDirectBufferAddress(uBuffer)) : nullptr;
    auto* vBase = vBuffer ? static_cast<uint8_t*>(env->GetDirectBufferAddress(vBuffer)) : nullptr;
    if (!yBase || (format == 1 && (!uBase || !vBase)) ||
        width <= 0 || height <= 0 || targetWidth <= 0 || targetHeight <= 0) return JNI_FALSE;

    const uint8_t* yp = yBase + yPosition;
    const uint8_t* up = uBase ? uBase + uPosition : nullptr;
    const uint8_t* vp = vBase ? vBase + vPosition : nullptr;
    const int pixels = targetWidth * targetHeight;
    if (pixels <= 0 || static_cast<jlong>(pixels) * 3 != env->GetArrayLength(outputArray)) return JNI_FALSE;

    jboolean copied = JNI_FALSE;
    auto* out = env->GetFloatArrayElements(outputArray, &copied);
    if (!out) return JNI_FALSE;
    std::fill(out, out + pixels * 3, pad);

    const float scale = std::min(static_cast<float>(targetWidth) / width,
                                 static_cast<float>(targetHeight) / height);
    const int rw = std::max(1, std::min(targetWidth, static_cast<int>(std::lround(width * scale))));
    const int rh = std::max(1, std::min(targetHeight, static_cast<int>(std::lround(height * scale))));
    const int left = (targetWidth - rw) / 2;
    const int top = (targetHeight - rh) / 2;

    for (int dy = 0; dy < rh; ++dy) {
        const float sy = std::max(0.0f, std::min(static_cast<float>(height - 1),
            (dy + 0.5f) * height / rh - 0.5f));
        const int y0 = static_cast<int>(sy), y1 = std::min(y0 + 1, height - 1);
        const float fy = sy - y0;
        for (int dx = 0; dx < rw; ++dx) {
            const float sx = std::max(0.0f, std::min(static_cast<float>(width - 1),
                (dx + 0.5f) * width / rw - 0.5f));
            const int x0 = static_cast<int>(sx), x1 = std::min(x0 + 1, width - 1);
            const float fx = sx - x0;

            const float yy = bilerp(sample(yp,yRow,yPixel,x0,y0), sample(yp,yRow,yPixel,x1,y0),
                                    sample(yp,yRow,yPixel,x0,y1), sample(yp,yRow,yPixel,x1,y1), fx, fy);
            float uu, vv;
            if (format == 1) {
                const int cx0=x0/2, cx1=x1/2, cy0=y0/2, cy1=y1/2;
                uu = bilerp(sample(up,uRow,uPixel,cx0,cy0),sample(up,uRow,uPixel,cx1,cy0),
                            sample(up,uRow,uPixel,cx0,cy1),sample(up,uRow,uPixel,cx1,cy1),fx,fy);
                vv = bilerp(sample(vp,vRow,vPixel,cx0,cy0),sample(vp,vRow,vPixel,cx1,cy0),
                            sample(vp,vRow,vPixel,cx0,cy1),sample(vp,vRow,vPixel,cx1,cy1),fx,fy);
            } else {
                const int cx0=(x0 & ~1), cx1=(x1 & ~1), cy0=y0/2, cy1=y1/2;
                const int chromaBase = height * yRow;
                const auto vu = [&](int cx, int cy, int component) -> float {
                    return yp[chromaBase + cy*yRow + cx + component];
                };
                vv = bilerp(vu(cx0,cy0,0),vu(cx1,cy0,0),vu(cx0,cy1,0),vu(cx1,cy1,0),fx,fy);
                uu = bilerp(vu(cx0,cy0,1),vu(cx1,cy0,1),vu(cx0,cy1,1),vu(cx1,cy1,1),fx,fy);
            }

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
