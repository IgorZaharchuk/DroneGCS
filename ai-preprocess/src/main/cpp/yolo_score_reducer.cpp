#include <jni.h>
#include <algorithm>
#include <cfloat>
#include <cmath>
#include <cstdint>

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

    jint accepted = 0;
    jint candidate = 0;

#if defined(__aarch64__) || defined(__ARM_NEON)
    // Candidate-parallel NEON: each class plane is contiguous in [84, 8400].
    const float32x4_t negativeInfinity = vdupq_n_f32(-INFINITY);
    const float32x4_t maxFinite = vdupq_n_f32(FLT_MAX);
    const float32x4_t minFinite = vdupq_n_f32(-FLT_MAX);
    for (; candidate + 4 <= candidateCount; candidate += 4) {
        float32x4_t best = negativeInfinity;
        int32x4_t bestClass = vdupq_n_s32(-1);
        for (jint cls = 0; cls < classCount; ++cls) {
            const float32x4_t score = vld1q_f32(data + (4LL + cls) * candidateCount + candidate);
            const uint32x4_t finiteMask = vandq_u32(vcleq_f32(score, maxFinite), vcgeq_f32(score, minFinite));
            const uint32x4_t better = vandq_u32(finiteMask, vcgtq_f32(score, best));
            best = vbslq_f32(better, score, best);
            bestClass = vbslq_s32(better, vdupq_n_s32(cls), bestClass);
        }
        alignas(16) float scores[4];
        alignas(16) int classes[4];
        vst1q_f32(scores, best);
        vst1q_s32(classes, bestClass);
        for (int lane = 0; lane < 4; ++lane) {
            if (classes[lane] >= 0 && scores[lane] >= threshold) {
                outIndices[accepted] = candidate + lane;
                outClasses[accepted] = classes[lane];
                outConfidences[accepted] = std::min(1.0f, std::max(0.0f, scores[lane]));
                ++accepted;
            }
        }
    }
#endif

    // Scalar tail and portable fallback. Preserve first-class tie behavior.
    for (; candidate < candidateCount; ++candidate) {
        float best = -INFINITY;
        jint bestClass = -1;
        for (jint cls = 0; cls < classCount; ++cls) {
            const float score = data[(4LL + cls) * candidateCount + candidate];
            if (std::isfinite(score) && score > best) {
                best = score;
                bestClass = cls;
            }
        }
        if (bestClass >= 0 && best >= threshold) {
            outIndices[accepted] = candidate;
            outClasses[accepted] = bestClass;
            outConfidences[accepted] = std::min(1.0f, std::max(0.0f, best));
            ++accepted;
        }
    }

    env->ReleasePrimitiveArrayCritical(confidencesArray, outConfidences, 0);
    env->ReleasePrimitiveArrayCritical(classesArray, outClasses, 0);
    env->ReleasePrimitiveArrayCritical(indicesArray, outIndices, 0);
    env->ReleasePrimitiveArrayCritical(tensorArray, data, JNI_ABORT);
    return accepted;
}
