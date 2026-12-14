#include <jni.h>
#include <algorithm>
#include <cfloat>
#include <cmath>
#include <cstdint>
#include <limits>

#if defined(__aarch64__) || defined(__ARM_NEON)
#include <arm_neon.h>
#endif

extern "C" JNIEXPORT jint JNICALL
Java_ru_dronegcs_ai_preprocess_NativeYoloScoreReducer_nativeReduce(
    JNIEnv* env, jobject,
    jfloatArray tensorArray, jint candidateCount, jint classCount, jfloat threshold,
    jintArray indicesArray, jintArray classesArray, jfloatArray confidencesArray) {
    if (!tensorArray || !indicesArray || !classesArray || !confidencesArray ||
        candidateCount <= 0 || classCount <= 0 ||
        !std::isfinite(threshold) || threshold < 0.0f || threshold > 1.0f ||
        env->GetArrayLength(tensorArray) != (classCount + 4LL) * candidateCount ||
        env->GetArrayLength(indicesArray) < candidateCount ||
        env->GetArrayLength(classesArray) < candidateCount ||
        env->GetArrayLength(confidencesArray) < candidateCount) return -1;

    auto* data = static_cast<jfloat*>(env->GetPrimitiveArrayCritical(tensorArray, nullptr));
    if (!data) return -1;
    auto* outIndices = static_cast<jint*>(env->GetPrimitiveArrayCritical(indicesArray, nullptr));
    if (!outIndices) {
        env->ReleasePrimitiveArrayCritical(tensorArray, data, JNI_ABORT);
        return -1;
    }
    auto* outClasses = static_cast<jint*>(env->GetPrimitiveArrayCritical(classesArray, nullptr));
    if (!outClasses) {
        env->ReleasePrimitiveArrayCritical(indicesArray, outIndices, 0);
        env->ReleasePrimitiveArrayCritical(tensorArray, data, JNI_ABORT);
        return -1;
    }
    auto* outConfidences = static_cast<jfloat*>(env->GetPrimitiveArrayCritical(confidencesArray, nullptr));
    if (!outConfidences) {
        env->ReleasePrimitiveArrayCritical(classesArray, outClasses, 0);
        env->ReleasePrimitiveArrayCritical(indicesArray, outIndices, 0);
        env->ReleasePrimitiveArrayCritical(tensorArray, data, JNI_ABORT);
        return -1;
    }

    // Reuse the output arrays as scratch storage: no per-frame native allocation.
    std::fill(outConfidences, outConfidences + candidateCount, -INFINITY);
    std::fill(outClasses, outClasses + candidateCount, -1);

    // Traverse one class plane at a time. This is sequential memory access over
    // all 8400 candidates; NEON updates four candidate maxima per vector.
    for (jint cls = 0; cls < classCount; ++cls) {
        const float* plane = data + (4LL + cls) * candidateCount;
        jint candidate = 0;
#if defined(__aarch64__) || defined(__ARM_NEON)
        const float32x4_t maxFinite = vdupq_n_f32(FLT_MAX);
        const float32x4_t minFinite = vdupq_n_f32(-FLT_MAX);
        const int32x4_t classVector = vdupq_n_s32(cls);
        for (; candidate + 4 <= candidateCount; candidate += 4) {
            const float32x4_t score = vld1q_f32(plane + candidate);
            const float32x4_t best = vld1q_f32(outConfidences + candidate);
            const int32x4_t oldClass = vld1q_s32(outClasses + candidate);
            const uint32x4_t finiteMask = vandq_u32(
                vcleq_f32(score, maxFinite), vcgeq_f32(score, minFinite));
            const uint32x4_t better = vandq_u32(finiteMask, vcgtq_f32(score, best));
            vst1q_f32(outConfidences + candidate, vbslq_f32(better, score, best));
            vst1q_s32(outClasses + candidate, vbslq_s32(better, classVector, oldClass));
        }
#endif
        for (; candidate < candidateCount; ++candidate) {
            const float score = plane[candidate];
            if (std::isfinite(score) && score > outConfidences[candidate]) {
                outConfidences[candidate] = score;
                outClasses[candidate] = cls;
            }
        }
    }

    jint accepted = 0;
    for (jint candidate = 0; candidate < candidateCount; ++candidate) {
        const float score = outConfidences[candidate];
        if (outClasses[candidate] >= 0 && score >= threshold) {
            outIndices[accepted] = candidate;
            outClasses[accepted] = outClasses[candidate];
            outConfidences[accepted] = std::min(1.0f, std::max(0.0f, score));
            ++accepted;
        }
    }

    env->ReleasePrimitiveArrayCritical(confidencesArray, outConfidences, 0);
    env->ReleasePrimitiveArrayCritical(classesArray, outClasses, 0);
    env->ReleasePrimitiveArrayCritical(indicesArray, outIndices, 0);
    env->ReleasePrimitiveArrayCritical(tensorArray, data, JNI_ABORT);
    return accepted;
}
