#include <jni.h>
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstddef>
#include <limits>
#include <vector>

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

    struct AxisPoint { int sx; int sy; };
    struct AxisMap { AxisPoint first; AxisPoint second; float weight; };
    auto makePoint = [&](int coordinate, bool horizontalAxis) -> AxisPoint {
        switch (rotation) {
            case 90:
                return horizontalAxis ? AxisPoint{0, height - 1 - coordinate}
                                      : AxisPoint{coordinate, 0};
            case 180:
                return horizontalAxis ? AxisPoint{width - 1 - coordinate, 0}
                                      : AxisPoint{0, height - 1 - coordinate};
            case 270:
                return horizontalAxis ? AxisPoint{0, coordinate}
                                      : AxisPoint{width - 1 - coordinate, 0};
            default:
                return horizontalAxis ? AxisPoint{coordinate, 0}
                                      : AxisPoint{0, coordinate};
        }
    };
    auto buildAxisMap = [&](int outputSize, int sourceSize, bool horizontalAxis) {
        std::vector<AxisMap> maps;
        maps.reserve(outputSize);
        for (int i = 0; i < outputSize; ++i) {
            const float source = std::max(0.0f, std::min(static_cast<float>(sourceSize - 1),
                (i + 0.5f) * sourceSize / outputSize - 0.5f));
            const int first = static_cast<int>(source);
            const int second = std::min(first + 1, sourceSize - 1);
            maps.push_back({makePoint(first, horizontalAxis), makePoint(second, horizontalAxis), source - first});
        }
        return maps;
    };
    // Coordinate transforms and resize weights are invariant across rows/columns.
    // Precompute them once instead of repeating four rotation maps and divisions per pixel.
    const auto xMaps = buildAxisMap(rw, orientedWidth, true);
    const auto yMaps = buildAxisMap(rh, orientedHeight, false);

    for (int dy = 0; dy < rh; ++dy) {
        const AxisMap& ym = yMaps[dy];
        const float fy = ym.weight;
        for (int dx = 0; dx < rw; ++dx) {
            const AxisMap& xm = xMaps[dx];
            const float fx = xm.weight;
            const int rx00 = xm.first.sx + ym.first.sx;
            const int ry00 = xm.first.sy + ym.first.sy;
            const int rx10 = xm.second.sx + ym.first.sx;
            const int ry10 = xm.second.sy + ym.first.sy;
            const int rx01 = xm.first.sx + ym.second.sx;
            const int ry01 = xm.first.sy + ym.second.sy;
            const int rx11 = xm.second.sx + ym.second.sx;
            const int ry11 = xm.second.sy + ym.second.sy;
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
