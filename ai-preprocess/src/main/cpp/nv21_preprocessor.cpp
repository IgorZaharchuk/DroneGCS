#include <jni.h>
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <limits>
#include <vector>
#if defined(__aarch64__) && defined(__ARM_NEON)
#include <arm_neon.h>
#endif

namespace {
inline uint8_t at(const uint8_t* p, int index) { return p[index]; }
inline float lerp(float a, float b, float t) { return a + (b - a) * t; }
inline float bilerp(float a, float b, float c, float d, float x, float y) {
    return lerp(lerp(a, b, x), lerp(c, d, x), y);
}
inline int clampRound(float value) {
    return std::max(0, std::min(255, static_cast<int>(std::floor(value + 0.5f))));
}
struct Point { int x; int y; };
struct Axis { int first; int second; float weight; };
struct AxisMap { Point first; Point second; float weight; };
inline Axis axisMap(int index, int sourceSize, int outputSize) {
    const float p = std::max(0.0f, std::min(static_cast<float>(sourceSize - 1),
        (index + 0.5f) * sourceSize / outputSize - 0.5f));
    const int first = static_cast<int>(p);
    return {first, std::min(first + 1, sourceSize - 1), p - first};
}
struct Yuv { float y; float u; float v; };
inline Yuv readYuv(const uint8_t* data, int offset, int stride, int width, int x, int y) {
    const int yIndex = offset + y * stride + x;
    const int uvIndex = offset + width * stride + (y / 2) * stride + (x & ~1);
    return {static_cast<float>(at(data, yIndex)),
            static_cast<float>(at(data, uvIndex + 1)),
            static_cast<float>(at(data, uvIndex))};
}
inline Yuv bilinearYuv(const uint8_t* data, int offset, int stride, int width,
                       Point p00, Point p10, Point p01, Point p11, float wx, float wy) {
    const Yuv a = readYuv(data, offset, stride, width, p00.x, p00.y);
    const Yuv b = readYuv(data, offset, stride, width, p10.x, p10.y);
    const Yuv c = readYuv(data, offset, stride, width, p01.x, p01.y);
    const Yuv d = readYuv(data, offset, stride, width, p11.x, p11.y);
    return {bilerp(a.y,b.y,c.y,d.y,wx,wy),
            bilerp(a.u,b.u,c.u,d.u,wx,wy),
            bilerp(a.v,b.v,c.v,d.v,wx,wy)};
}
inline void rgb(const Yuv& p, float& r, float& g, float& b) {
    const float c = std::max(0.0f, p.y - 16.0f);
    const float d = p.u - 128.0f, e = p.v - 128.0f;
    r = clampRound((298.0f*c + 409.0f*e) / 256.0f) / 255.0f;
    g = clampRound((298.0f*c - 100.0f*d - 208.0f*e) / 256.0f) / 255.0f;
    b = clampRound((298.0f*c + 516.0f*d) / 256.0f) / 255.0f;
}
}

extern "C" JNIEXPORT jboolean JNICALL
Java_ru_dronegcs_ai_preprocess_NativeYuvPreprocessor_processNv21(
    JNIEnv* env, jobject, jbyteArray inputArray, jint inputOffset, jint inputLimit,
    jint rowStride, jint width, jint height, jint rotation,
    jfloatArray outputArray, jint targetWidth, jint targetHeight, jfloat pad,
    jboolean useNeon) {
    if (!inputArray || !outputArray || width <= 0 || height <= 0 ||
        (width & 1) || (height & 1) || rowStride < width ||
        targetWidth <= 0 || targetHeight <= 0 ||
        (rotation != 0 && rotation != 90 && rotation != 180 && rotation != 270) ||
        !std::isfinite(pad) || pad < 0.0f || pad > 1.0f) return JNI_FALSE;

    const jlong required = static_cast<jlong>(inputOffset) +
        static_cast<jlong>(height) * rowStride +
        static_cast<jlong>(height / 2 - 1) * rowStride + width;
    const jlong capacity = env->GetArrayLength(inputArray);
    const jlong pixels64 = static_cast<jlong>(targetWidth) * targetHeight;
    if (inputOffset < 0 || inputLimit < inputOffset || inputLimit > capacity ||
        required > inputLimit || pixels64 <= 0 ||
        pixels64 > std::numeric_limits<jint>::max() / 3 ||
        env->GetArrayLength(outputArray) != pixels64 * 3) return JNI_FALSE;

    const int orientedWidth = (rotation == 90 || rotation == 270) ? height : width;
    const int orientedHeight = (rotation == 90 || rotation == 270) ? width : height;
    const float scale = std::min(static_cast<float>(targetWidth) / orientedWidth,
                                 static_cast<float>(targetHeight) / orientedHeight);
    const int resizedWidth = std::max(1, std::min(targetWidth,
        static_cast<int>(std::floor(orientedWidth * scale + 0.5f))));
    const int resizedHeight = std::max(1, std::min(targetHeight,
        static_cast<int>(std::floor(orientedHeight * scale + 0.5f))));
    const int left = (targetWidth - resizedWidth) / 2;
    const int top = (targetHeight - resizedHeight) / 2;
    const int pixels = static_cast<int>(pixels64);

    jbyte* bytes = env->GetByteArrayElements(inputArray, nullptr);
    if (!bytes) return JNI_FALSE;
    jboolean copied = JNI_FALSE;
    jfloat* output = env->GetFloatArrayElements(outputArray, &copied);
    if (!output) {
        env->ReleaseByteArrayElements(inputArray, bytes, JNI_ABORT);
        return JNI_FALSE;
    }
    std::fill(output, output + pixels * 3, pad);
    const auto* data = reinterpret_cast<const uint8_t*>(bytes);

    // Precompute source coordinates and interpolation weights once. The previous
    // implementation repeated divisions and rotation mapping for every output pixel,
    // including each NEON lane. This is especially costly for the USB NV21 path.
    auto makePoint = [&](int coordinate, bool horizontalAxis) -> Point {
        switch (rotation) {
            case 90:
                return horizontalAxis ? Point{0, height - 1 - coordinate}
                                      : Point{coordinate, 0};
            case 180:
                return horizontalAxis ? Point{width - 1 - coordinate, 0}
                                      : Point{0, height - 1 - coordinate};
            case 270:
                return horizontalAxis ? Point{0, coordinate}
                                      : Point{width - 1 - coordinate, 0};
            default:
                return horizontalAxis ? Point{coordinate, 0}
                                      : Point{0, coordinate};
        }
    };
    auto buildAxisMaps = [&](int outputSize, int sourceSize, bool horizontalAxis) {
        std::vector<AxisMap> maps;
        maps.reserve(outputSize);
        for (int i = 0; i < outputSize; ++i) {
            const Axis axis = axisMap(i, sourceSize, outputSize);
            maps.push_back({
                makePoint(axis.first, horizontalAxis),
                makePoint(axis.second, horizontalAxis),
                axis.weight,
            });
        }
        return maps;
    };
    const auto xMaps = buildAxisMaps(resizedWidth, orientedWidth, true);
    const auto yMaps = buildAxisMaps(resizedHeight, orientedHeight, false);

    auto pixel = [&](const AxisMap& xm, const AxisMap& ym, float& r, float& g, float& b) {
        const Point p00{xm.first.x + ym.first.x, xm.first.y + ym.first.y};
        const Point p10{xm.second.x + ym.first.x, xm.second.y + ym.first.y};
        const Point p01{xm.first.x + ym.second.x, xm.first.y + ym.second.y};
        const Point p11{xm.second.x + ym.second.x, xm.second.y + ym.second.y};
        rgb(bilinearYuv(data, inputOffset, rowStride, width, p00, p10, p01, p11,
                        xm.weight, ym.weight), r, g, b);
    };

#if defined(__aarch64__) && defined(__ARM_NEON)
    if (useNeon == JNI_TRUE) {
        const float32x4_t zero = vdupq_n_f32(0.0f);
        const float32x4_t half = vdupq_n_f32(0.5f);
        auto lerp4 = [](float32x4_t a, float32x4_t b, float32x4_t t) {
            return vaddq_f32(a, vmulq_f32(vsubq_f32(b, a), t));
        };
        auto bilerp4 = [&](float32x4_t a, float32x4_t b, float32x4_t c, float32x4_t d,
                           float32x4_t x, float32x4_t y) {
            return lerp4(lerp4(a,b,x), lerp4(c,d,x), y);
        };
        auto convert4 = [&](float32x4_t yy, float32x4_t uu, float32x4_t vv,
                            float32x4_t* rr, float32x4_t* gg, float32x4_t* bb) {
            const float32x4_t c = vmaxq_f32(zero, vsubq_f32(yy, vdupq_n_f32(16.0f)));
            const float32x4_t d = vsubq_f32(uu, vdupq_n_f32(128.0f));
            const float32x4_t e = vsubq_f32(vv, vdupq_n_f32(128.0f));
            float32x4_t r = vmulq_n_f32(vaddq_f32(vmulq_n_f32(c,298.0f),
                                                  vmulq_n_f32(e,409.0f)), 1.0f/256.0f);
            float32x4_t g = vmulq_n_f32(vsubq_f32(vsubq_f32(vmulq_n_f32(c,298.0f),
                vmulq_n_f32(d,100.0f)), vmulq_n_f32(e,208.0f)), 1.0f/256.0f);
            float32x4_t b = vmulq_n_f32(vaddq_f32(vmulq_n_f32(c,298.0f),
                                                  vmulq_n_f32(d,516.0f)), 1.0f/256.0f);
            auto normalize = [&](float32x4_t value) {
                int32x4_t q = vcvtq_s32_f32(vrndmq_f32(vaddq_f32(value, half)));
                q = vmaxq_s32(q, vdupq_n_s32(0));
                q = vminq_s32(q, vdupq_n_s32(255));
                return vmulq_n_f32(vcvtq_f32_s32(q), 1.0f/255.0f);
            };
            *rr = normalize(r); *gg = normalize(g); *bb = normalize(b);
        };
        for (int dy = 0; dy < resizedHeight; ++dy) {
            int dx = 0;
            for (; dx + 4 <= resizedWidth; dx += 4) {
                float fxValues[4], y00[4], y10[4], y01[4], y11[4];
                float u00[4], u10[4], u01[4], u11[4];
                float v00[4], v10[4], v01[4], v11[4];
                const AxisMap& ay = yMaps[dy];
                for (int lane = 0; lane < 4; ++lane) {
                    const AxisMap& ax = xMaps[dx + lane];
                    const Point p00{ax.first.x + ay.first.x, ax.first.y + ay.first.y};
                    const Point p10{ax.second.x + ay.first.x, ax.second.y + ay.first.y};
                    const Point p01{ax.first.x + ay.second.x, ax.first.y + ay.second.y};
                    const Point p11{ax.second.x + ay.second.x, ax.second.y + ay.second.y};
                    const Yuv a = readYuv(data,inputOffset,rowStride,width,p00.x,p00.y);
                    const Yuv b = readYuv(data,inputOffset,rowStride,width,p10.x,p10.y);
                    const Yuv c = readYuv(data,inputOffset,rowStride,width,p01.x,p01.y);
                    const Yuv d = readYuv(data,inputOffset,rowStride,width,p11.x,p11.y);
                    fxValues[lane]=ax.weight;
                    y00[lane]=a.y; y10[lane]=b.y; y01[lane]=c.y; y11[lane]=d.y;
                    u00[lane]=a.u; u10[lane]=b.u; u01[lane]=c.u; u11[lane]=d.u;
                    v00[lane]=a.v; v10[lane]=b.v; v01[lane]=c.v; v11[lane]=d.v;
                }
                const float32x4_t fx = vld1q_f32(fxValues);
                const float32x4_t fy = vdupq_n_f32(ay.weight);
                const float32x4_t yy = bilerp4(vld1q_f32(y00),vld1q_f32(y10),vld1q_f32(y01),vld1q_f32(y11),fx,fy);
                const float32x4_t uu = bilerp4(vld1q_f32(u00),vld1q_f32(u10),vld1q_f32(u01),vld1q_f32(u11),fx,fy);
                const float32x4_t vv = bilerp4(vld1q_f32(v00),vld1q_f32(v10),vld1q_f32(v01),vld1q_f32(v11),fx,fy);
                float32x4_t r,g,b;
                convert4(yy,uu,vv,&r,&g,&b);
                const int index = (top + dy) * targetWidth + left + dx;
                vst1q_f32(output + index, r);
                vst1q_f32(output + pixels + index, g);
                vst1q_f32(output + 2*pixels + index, b);
            }
            for (; dx < resizedWidth; ++dx) {
                float r,g,b; pixel(xMaps[dx],yMaps[dy],r,g,b);
                const int index=(top+dy)*targetWidth+left+dx;
                output[index]=r; output[pixels+index]=g; output[2*pixels+index]=b;
            }
        }
    } else
#endif
    {
        for (int dy = 0; dy < resizedHeight; ++dy) {
            for (int dx = 0; dx < resizedWidth; ++dx) {
                float r,g,b; pixel(xMaps[dx],yMaps[dy],r,g,b);
                const int index=(top+dy)*targetWidth+left+dx;
                output[index]=r; output[pixels+index]=g; output[2*pixels+index]=b;
            }
        }
    }
    env->ReleaseFloatArrayElements(outputArray, output, 0);
    env->ReleaseByteArrayElements(inputArray, bytes, JNI_ABORT);
    return JNI_TRUE;
}
