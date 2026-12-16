#include <jni.h>
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstddef>
#include <limits>
#include <vector>
#if defined(__aarch64__) && defined(__ARM_NEON)
#include <arm_neon.h>
#endif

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

extern "C" bool dronegcs_preprocess_yuv420(
const uint8_t* yBase,jint yPosition,jint yLimit,jlong yCapacity,jint yRow,jint yPixel,
const uint8_t* uBase,jint uPosition,jint uLimit,jlong uCapacity,jint uRow,jint uPixel,
const uint8_t* vBase,jint vPosition,jint vLimit,jlong vCapacity,jint vRow,jint vPixel,
jint width,jint height,jint rotation,float* out,jint targetWidth,jint targetHeight,float pad,bool useNeon){
if(!yBase||!uBase||!vBase||!out||width<=0||height<=0||targetWidth<=0||targetHeight<=0||
(rotation!=0&&rotation!=90&&rotation!=180&&rotation!=270)||!std::isfinite(pad)||pad<0.0f||pad>1.0f)return false;
if(!planeFits(yPosition,yLimit,yCapacity,width,height,yRow,yPixel)||
!planeFits(uPosition,uLimit,uCapacity,(width+1)/2,(height+1)/2,uRow,uPixel)||
!planeFits(vPosition,vLimit,vCapacity,(width+1)/2,(height+1)/2,vRow,vPixel))return false;
const int orientedWidth=(rotation==90||rotation==270)?height:width;
const int orientedHeight=(rotation==90||rotation==270)?width:height;
const jlong pixels64=static_cast<jlong>(targetWidth)*targetHeight;
if(pixels64<=0||pixels64>std::numeric_limits<jint>::max()/3)return false;
const int pixels=static_cast<int>(pixels64);
const uint8_t* yp=yBase+yPosition;const uint8_t* up=uBase+uPosition;const uint8_t* vp=vBase+vPosition;
std::fill(out,out+pixels*3,pad);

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

    auto processScalarPixel = [&](int dy, int dx) {
        const AxisMap& ym = yMaps[dy];
        const AxisMap& xm = xMaps[dx];
        const float fx = xm.weight;
        const float fy = ym.weight;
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
        out[index] = r;
        out[pixels + index] = g;
        out[2*pixels + index] = b;
    };

#if defined(__aarch64__) && defined(__ARM_NEON)
    if (useNeon) {
    // Four output pixels per SIMD batch. Strided YUV reads are gathered safely
    // using the precomputed maps; interpolation and BT.601 conversion are NEON.
    // Keep the scalar tail so odd resize widths use exactly the same code path.
    auto lerp4 = [](float32x4_t a, float32x4_t b, float32x4_t t) {
        return vaddq_f32(a, vmulq_f32(vsubq_f32(b, a), t));
    };
    auto bilerp4 = [&](float32x4_t a, float32x4_t b, float32x4_t c, float32x4_t d,
                       float32x4_t x, float32x4_t y) {
        return lerp4(lerp4(a, b, x), lerp4(c, d, x), y);
    };
    auto normalizedClamp4 = [](float32x4_t value) {
        const float32x4_t rounded = vrndmq_f32(vaddq_f32(value, vdupq_n_f32(0.5f)));
        int32x4_t integer = vcvtq_s32_f32(rounded);
        integer = vmaxq_s32(integer, vdupq_n_s32(0));
        integer = vminq_s32(integer, vdupq_n_s32(255));
        return vdivq_f32(vcvtq_f32_s32(integer), vdupq_n_f32(255.0f));
    };

    for (int dy = 0; dy < rh; ++dy) {
        const AxisMap& ym = yMaps[dy];
        const float32x4_t fy = vdupq_n_f32(ym.weight);
        int dx = 0;
        for (; dx + 4 <= rw; dx += 4) {
            float fxValues[4];
            float y00[4], y10[4], y01[4], y11[4];
            float u00[4], u10[4], u01[4], u11[4];
            float v00[4], v10[4], v01[4], v11[4];
            for (int lane = 0; lane < 4; ++lane) {
                const AxisMap& xm = xMaps[dx + lane];
                fxValues[lane] = xm.weight;
                const int rx00 = xm.first.sx + ym.first.sx;
                const int ry00 = xm.first.sy + ym.first.sy;
                const int rx10 = xm.second.sx + ym.first.sx;
                const int ry10 = xm.second.sy + ym.first.sy;
                const int rx01 = xm.first.sx + ym.second.sx;
                const int ry01 = xm.first.sy + ym.second.sy;
                const int rx11 = xm.second.sx + ym.second.sx;
                const int ry11 = xm.second.sy + ym.second.sy;
                y00[lane] = sample(yp,yRow,yPixel,rx00,ry00);
                y10[lane] = sample(yp,yRow,yPixel,rx10,ry10);
                y01[lane] = sample(yp,yRow,yPixel,rx01,ry01);
                y11[lane] = sample(yp,yRow,yPixel,rx11,ry11);
                u00[lane] = sample(up,uRow,uPixel,rx00/2,ry00/2);
                u10[lane] = sample(up,uRow,uPixel,rx10/2,ry10/2);
                u01[lane] = sample(up,uRow,uPixel,rx01/2,ry01/2);
                u11[lane] = sample(up,uRow,uPixel,rx11/2,ry11/2);
                v00[lane] = sample(vp,vRow,vPixel,rx00/2,ry00/2);
                v10[lane] = sample(vp,vRow,vPixel,rx10/2,ry10/2);
                v01[lane] = sample(vp,vRow,vPixel,rx01/2,ry01/2);
                v11[lane] = sample(vp,vRow,vPixel,rx11/2,ry11/2);
            }
            const float32x4_t fx = vld1q_f32(fxValues);
            const float32x4_t yy = bilerp4(vld1q_f32(y00),vld1q_f32(y10),vld1q_f32(y01),vld1q_f32(y11),fx,fy);
            const float32x4_t uu = bilerp4(vld1q_f32(u00),vld1q_f32(u10),vld1q_f32(u01),vld1q_f32(u11),fx,fy);
            const float32x4_t vv = bilerp4(vld1q_f32(v00),vld1q_f32(v10),vld1q_f32(v01),vld1q_f32(v11),fx,fy);

            const float32x4_t c = vmaxq_f32(vdupq_n_f32(0.0f), vsubq_f32(yy, vdupq_n_f32(16.0f)));
            const float32x4_t d = vsubq_f32(uu, vdupq_n_f32(128.0f));
            const float32x4_t e = vsubq_f32(vv, vdupq_n_f32(128.0f));
            const float32x4_t rValue = vmulq_n_f32(vaddq_f32(vmulq_n_f32(c,298.0f),vmulq_n_f32(e,409.0f)),1.0f/256.0f);
            const float32x4_t gValue = vmulq_n_f32(vsubq_f32(vsubq_f32(vmulq_n_f32(c,298.0f),vmulq_n_f32(d,100.0f)),vmulq_n_f32(e,208.0f)),1.0f/256.0f);
            const float32x4_t bValue = vmulq_n_f32(vaddq_f32(vmulq_n_f32(c,298.0f),vmulq_n_f32(d,516.0f)),1.0f/256.0f);
            const int index = (top + dy) * targetWidth + left + dx;
            vst1q_f32(out + index, normalizedClamp4(rValue));
            vst1q_f32(out + pixels + index, normalizedClamp4(gValue));
            vst1q_f32(out + 2*pixels + index, normalizedClamp4(bValue));
        }
        for (; dx < rw; ++dx) processScalarPixel(dy, dx);
    }
    } else {
        for (int dy = 0; dy < rh; ++dy) {
            for (int dx = 0; dx < rw; ++dx) processScalarPixel(dy, dx);
        }
    }
#else
    (void)useNeon;
    for (int dy = 0; dy < rh; ++dy) {
        for (int dx = 0; dx < rw; ++dx) processScalarPixel(dy, dx);
    }
#endif
    return true;
}


extern "C" JNIEXPORT jboolean JNICALL
Java_ru_dronegcs_ai_preprocess_NativeYuvPreprocessor_process(JNIEnv* env,jobject,
jobject yBuffer,jint yPosition,jint yLimit,jint yRow,jint yPixel,
jobject uBuffer,jint uPosition,jint uLimit,jint uRow,jint uPixel,
jobject vBuffer,jint vPosition,jint vLimit,jint vRow,jint vPixel,
jint width,jint height,jint format,jint rotation,jfloatArray outputArray,
jint targetWidth,jint targetHeight,jfloat pad,jboolean useNeon){
if(format!=1||!yBuffer||!uBuffer||!vBuffer||!outputArray||width<=0||height<=0||targetWidth<=0||targetHeight<=0)return JNI_FALSE;
const jlong count=static_cast<jlong>(targetWidth)*targetHeight*3;
if(count<=0||count>std::numeric_limits<jint>::max()||env->GetArrayLength(outputArray)!=count)return JNI_FALSE;
auto* y=static_cast<const uint8_t*>(env->GetDirectBufferAddress(yBuffer));
auto* u=static_cast<const uint8_t*>(env->GetDirectBufferAddress(uBuffer));
auto* v=static_cast<const uint8_t*>(env->GetDirectBufferAddress(vBuffer));
const jlong yc=env->GetDirectBufferCapacity(yBuffer),uc=env->GetDirectBufferCapacity(uBuffer),vc=env->GetDirectBufferCapacity(vBuffer);
jfloat* output=env->GetFloatArrayElements(outputArray,nullptr);if(!output)return JNI_FALSE;
const bool ok=dronegcs_preprocess_yuv420(y,yPosition,yLimit,yc,yRow,yPixel,u,uPosition,uLimit,uc,uRow,uPixel,
v,vPosition,vLimit,vc,vRow,vPixel,width,height,rotation,output,targetWidth,targetHeight,pad,useNeon==JNI_TRUE);
env->ReleaseFloatArrayElements(outputArray,output,ok?0:JNI_ABORT);return ok?JNI_TRUE:JNI_FALSE;
}



extern "C" JNIEXPORT jboolean JNICALL
Java_ru_dronegcs_ai_preprocess_NativeYuvPreprocessor_neonAvailable(JNIEnv*, jobject) {
#if defined(__aarch64__) && defined(__ARM_NEON)
    return JNI_TRUE;
#else
    return JNI_FALSE;
#endif
}
