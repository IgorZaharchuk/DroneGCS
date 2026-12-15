#include <jni.h>
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES3/gl31.h>
#include <algorithm>
#include <cctype>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <limits>
#include <memory>
#include <new>
#include <string>
#include <vector>

#ifndef EGL_OPENGL_ES3_BIT_KHR
#define EGL_OPENGL_ES3_BIT_KHR 0x0040
#endif
#ifndef EGL_CONTEXT_MAJOR_VERSION_KHR
#define EGL_CONTEXT_MAJOR_VERSION_KHR 0x3098
#endif
#ifndef EGL_CONTEXT_MINOR_VERSION_KHR
#define EGL_CONTEXT_MINOR_VERSION_KHR 0x30FB
#endif

namespace {
const char* kShader = R"GLSL(#version 310 es
layout(local_size_x = 16, local_size_y = 16, local_size_z = 1) in;
layout(binding = 0) uniform highp sampler2D yTexture;
layout(binding = 1) uniform highp sampler2D uvTexture;
layout(std430, binding = 0) buffer OutputTensor { float values[]; };
uniform ivec2 sourceSize;
uniform ivec2 targetSize;
uniform ivec2 resizedSize;
uniform ivec2 padOffset;
uniform int rotationDegrees;
uniform float padValue;

ivec2 toSource(ivec2 p) {
    if (rotationDegrees == 90) return ivec2(p.y, sourceSize.y - 1 - p.x);
    if (rotationDegrees == 180) return ivec2(sourceSize.x - 1 - p.x, sourceSize.y - 1 - p.y);
    if (rotationDegrees == 270) return ivec2(sourceSize.x - 1 - p.y, p.x);
    return p;
}

vec3 readYuv(ivec2 orientedPoint) {
    ivec2 p = toSource(orientedPoint);
    float y = texelFetch(yTexture, p, 0).r * 255.0;
    vec2 uv = texelFetch(uvTexture, p / 2, 0).rg * 255.0;
    return vec3(y, uv.x, uv.y);
}

vec3 bilerpYuv(ivec2 p00, ivec2 p10, ivec2 p01, ivec2 p11, vec2 weight) {
    vec3 a = mix(readYuv(p00), readYuv(p10), weight.x);
    vec3 b = mix(readYuv(p01), readYuv(p11), weight.x);
    return mix(a, b, weight.y);
}

float rgbChannel(float value) {
    return clamp(floor(value + 0.5), 0.0, 255.0) / 255.0;
}

void main() {
    ivec2 dst = ivec2(gl_GlobalInvocationID.xy);
    if (dst.x >= targetSize.x || dst.y >= targetSize.y) return;
    int planePixels = targetSize.x * targetSize.y;
    int index = dst.y * targetSize.x + dst.x;
    ivec2 local = dst - padOffset;
    if (local.x < 0 || local.y < 0 || local.x >= resizedSize.x || local.y >= resizedSize.y) {
        values[index] = padValue;
        values[planePixels + index] = padValue;
        values[2 * planePixels + index] = padValue;
        return;
    }

    ivec2 orientedSize = (rotationDegrees == 90 || rotationDegrees == 270)
        ? sourceSize.yx : sourceSize;
    vec2 source = (vec2(local) + vec2(0.5)) * vec2(orientedSize) / vec2(resizedSize) - vec2(0.5);
    source = clamp(source, vec2(0.0), vec2(orientedSize - ivec2(1)));
    ivec2 p0 = ivec2(floor(source));
    ivec2 p1 = min(p0 + ivec2(1), orientedSize - ivec2(1));
    vec2 weight = source - vec2(p0);
    vec3 yuv = bilerpYuv(p0, ivec2(p1.x,p0.y), ivec2(p0.x,p1.y), p1, weight);

    float c = max(0.0, yuv.x - 16.0);
    float d = yuv.y - 128.0;
    float e = yuv.z - 128.0;
    float r = rgbChannel((298.0*c + 409.0*e) / 256.0);
    float g = rgbChannel((298.0*c - 100.0*d - 208.0*e) / 256.0);
    float b = rgbChannel((298.0*c + 516.0*d) / 256.0);
    values[index] = r;
    values[planePixels + index] = g;
    values[2 * planePixels + index] = b;
}
)GLSL";

struct GpuState {
    EGLDisplay display = EGL_NO_DISPLAY;
    EGLContext context = EGL_NO_CONTEXT;
    EGLSurface surface = EGL_NO_SURFACE;
    GLuint program = 0;
    GLuint yTexture = 0;
    GLuint uvTexture = 0;
    GLuint outputBuffer = 0;
    int sourceWidth = 0;
    int sourceHeight = 0;
    int packedWidth = 0;
    int packedHeight = 0;
    int targetWidth = 0;
    int targetHeight = 0;
    std::string renderer;
    std::vector<uint8_t> yBytes;
    std::vector<uint8_t> uvBytes;

    ~GpuState() {
        if (display != EGL_NO_DISPLAY) {
            if (context != EGL_NO_CONTEXT && surface != EGL_NO_SURFACE) {
                eglMakeCurrent(display, surface, surface, context);
                if (program) glDeleteProgram(program);
                if (yTexture) glDeleteTextures(1, &yTexture);
                if (uvTexture) glDeleteTextures(1, &uvTexture);
                if (outputBuffer) glDeleteBuffers(1, &outputBuffer);
                eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
            }
            if (surface != EGL_NO_SURFACE) eglDestroySurface(display, surface);
            if (context != EGL_NO_CONTEXT) eglDestroyContext(display, context);
            eglTerminate(display);
        }
    }
};

thread_local std::unique_ptr<GpuState> gState;

GLuint compileShader(GLenum type, const char* source) {
    GLuint shader = glCreateShader(type);
    if (!shader) return 0;
    glShaderSource(shader, 1, &source, nullptr);
    glCompileShader(shader);
    GLint ok = GL_FALSE;
    glGetShaderiv(shader, GL_COMPILE_STATUS, &ok);
    if (ok != GL_TRUE) {
        glDeleteShader(shader);
        return 0;
    }
    return shader;
}

bool initialize(GpuState* s) {
    s->display = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    if (s->display == EGL_NO_DISPLAY) return false;
    EGLint major = 0, minor = 0;
    if (eglInitialize(s->display, &major, &minor) != EGL_TRUE) return false;

    const EGLint configAttrs[] = {
        EGL_SURFACE_TYPE, EGL_PBUFFER_BIT,
        EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT_KHR,
        EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8,
        EGL_NONE
    };
    EGLConfig config = nullptr;
    EGLint configCount = 0;
    if (eglChooseConfig(s->display, configAttrs, &config, 1, &configCount) != EGL_TRUE ||
        configCount < 1) return false;

    const EGLint contextAttrs[] = {
        EGL_CONTEXT_MAJOR_VERSION_KHR, 3,
        EGL_CONTEXT_MINOR_VERSION_KHR, 1,
        EGL_NONE
    };
    s->context = eglCreateContext(s->display, config, EGL_NO_CONTEXT, contextAttrs);
    if (s->context == EGL_NO_CONTEXT) return false;

    const EGLint surfaceAttrs[] = { EGL_WIDTH, 1, EGL_HEIGHT, 1, EGL_NONE };
    s->surface = eglCreatePbufferSurface(s->display, config, surfaceAttrs);
    if (s->surface == EGL_NO_SURFACE) return false;
    if (eglMakeCurrent(s->display, s->surface, s->surface, s->context) != EGL_TRUE) return false;

    GLint glMajor = 0, glMinor = 0;
    glGetIntegerv(GL_MAJOR_VERSION, &glMajor);
    glGetIntegerv(GL_MINOR_VERSION, &glMinor);
    if (glMajor < 3 || (glMajor == 3 && glMinor < 1)) return false;

    const char* renderer = reinterpret_cast<const char*>(glGetString(GL_RENDERER));
    const char* version = reinterpret_cast<const char*>(glGetString(GL_VERSION));
    s->renderer = renderer ? renderer : "unknown";
    if (version) s->renderer += " / " + std::string(version);
    std::string lower = s->renderer;
    std::transform(lower.begin(), lower.end(), lower.begin(), [](unsigned char c) { return static_cast<char>(::tolower(c)); });
    if (lower.find("swiftshader") != std::string::npos ||
        lower.find("llvmpipe") != std::string::npos ||
        lower.find("softpipe") != std::string::npos ||
        lower.find("software") != std::string::npos) return false;

    GLuint shader = compileShader(GL_COMPUTE_SHADER, kShader);
    if (!shader) return false;
    s->program = glCreateProgram();
    glAttachShader(s->program, shader);
    glLinkProgram(s->program);
    glDeleteShader(shader);
    GLint linked = GL_FALSE;
    glGetProgramiv(s->program, GL_LINK_STATUS, &linked);
    if (linked != GL_TRUE) return false;

    glGenTextures(1, &s->yTexture);
    glGenTextures(1, &s->uvTexture);
    glGenBuffers(1, &s->outputBuffer);
    if (!s->yTexture || !s->uvTexture || !s->outputBuffer) return false;

    glUseProgram(s->program);
    glUniform1i(glGetUniformLocation(s->program, "yTexture"), 0);
    glUniform1i(glGetUniformLocation(s->program, "uvTexture"), 1);
    return glGetError() == GL_NO_ERROR;
}

GpuState* state() {
    if (gState) {
        if (eglMakeCurrent(gState->display, gState->surface, gState->surface, gState->context) == EGL_TRUE)
            return gState.get();
        return nullptr;
    }
    std::unique_ptr<GpuState> candidate(new (std::nothrow) GpuState());
    if (!candidate || !initialize(candidate.get())) return nullptr;
    gState = std::move(candidate);
    return gState.get();
}

bool uploadTexture(GLuint texture, GLenum internalFormat, GLenum format,
                   int width, int height, const uint8_t* bytes, bool allocate) {
    glPixelStorei(GL_UNPACK_ALIGNMENT, 1);
    glActiveTexture(GL_TEXTURE0);
    glBindTexture(GL_TEXTURE_2D, texture);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    if (allocate) {
        glTexImage2D(GL_TEXTURE_2D, 0, internalFormat, width, height, 0, format, GL_UNSIGNED_BYTE, bytes);
    } else {
        glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, width, height, format, GL_UNSIGNED_BYTE, bytes);
    }
    return glGetError() == GL_NO_ERROR;
}

bool runGpu(GpuState* s, int width, int height, int rotation,
            int targetWidth, int targetHeight, float pad, jfloatArray output, JNIEnv* env) {
    if (!s || width <= 0 || height <= 0 || targetWidth <= 0 || targetHeight <= 0 ||
        (rotation != 0 && rotation != 90 && rotation != 180 && rotation != 270) ||
        !output || !std::isfinite(pad) || pad < 0.0f || pad > 1.0f) return false;
    const jlong pixels64 = static_cast<jlong>(targetWidth) * targetHeight;
    if (pixels64 <= 0 || pixels64 > std::numeric_limits<jint>::max() / 3 ||
        env->GetArrayLength(output) != pixels64 * 3) return false;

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
    const int chromaWidth = width / 2;
    const int chromaHeight = height / 2;

    const bool sizeChanged = s->sourceWidth != width || s->sourceHeight != height;
    if (sizeChanged) {
        s->sourceWidth = width;
        s->sourceHeight = height;
    }
    if (!uploadTexture(s->yTexture, GL_R8, GL_RED, width, height, s->yBytes.data(), sizeChanged))
        return false;
    glPixelStorei(GL_UNPACK_ALIGNMENT, 1);
    glActiveTexture(GL_TEXTURE1);
    glBindTexture(GL_TEXTURE_2D, s->uvTexture);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    if (sizeChanged) glTexImage2D(GL_TEXTURE_2D, 0, GL_RG8, chromaWidth, chromaHeight, 0, GL_RG, GL_UNSIGNED_BYTE, s->uvBytes.data());
    else glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, chromaWidth, chromaHeight, GL_RG, GL_UNSIGNED_BYTE, s->uvBytes.data());
    if (glGetError() != GL_NO_ERROR) return false;

    const size_t outputBytes = static_cast<size_t>(pixels64) * 3 * sizeof(float);
    if (s->targetWidth != targetWidth || s->targetHeight != targetHeight) {
        s->targetWidth = targetWidth;
        s->targetHeight = targetHeight;
        glBindBuffer(GL_SHADER_STORAGE_BUFFER, s->outputBuffer);
        glBufferData(GL_SHADER_STORAGE_BUFFER, static_cast<GLsizeiptr>(outputBytes), nullptr, GL_DYNAMIC_READ);
    } else {
        glBindBuffer(GL_SHADER_STORAGE_BUFFER, s->outputBuffer);
    }
    glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 0, s->outputBuffer);

    glUseProgram(s->program);
    glActiveTexture(GL_TEXTURE0);
    glBindTexture(GL_TEXTURE_2D, s->yTexture);
    glActiveTexture(GL_TEXTURE1);
    glBindTexture(GL_TEXTURE_2D, s->uvTexture);

    glUniform2i(glGetUniformLocation(s->program, "sourceSize"), width, height);
    glUniform2i(glGetUniformLocation(s->program, "targetSize"), targetWidth, targetHeight);
    glUniform2i(glGetUniformLocation(s->program, "resizedSize"), resizedWidth, resizedHeight);
    glUniform2i(glGetUniformLocation(s->program, "padOffset"), left, top);
    glUniform1i(glGetUniformLocation(s->program, "rotationDegrees"), rotation);
    glUniform1f(glGetUniformLocation(s->program, "padValue"), pad);

    glDispatchCompute(static_cast<GLuint>((targetWidth + 15) / 16),
                      static_cast<GLuint>((targetHeight + 15) / 16), 1);
    glMemoryBarrier(GL_SHADER_STORAGE_BARRIER_BIT | GL_BUFFER_UPDATE_BARRIER_BIT);
    if (glGetError() != GL_NO_ERROR) return false;

    void* mapped = glMapBufferRange(GL_SHADER_STORAGE_BUFFER, 0,
                                    static_cast<GLsizeiptr>(outputBytes), GL_MAP_READ_BIT);
    if (!mapped) return false;
    jfloat* dst = env->GetFloatArrayElements(output, nullptr);
    if (!dst) {
        glUnmapBuffer(GL_SHADER_STORAGE_BUFFER);
        return false;
    }
    std::memcpy(dst, mapped, outputBytes);
    env->ReleaseFloatArrayElements(output, dst, 0);
    const GLboolean unmapped = glUnmapBuffer(GL_SHADER_STORAGE_BUFFER);
    return unmapped == GL_TRUE && glGetError() == GL_NO_ERROR;
}

bool planeFits(jint position, jint limit, jlong capacity, jint width, jint height,
               jint rowStride, jint pixelStride) {
    if (position < 0 || limit < position || static_cast<jlong>(limit) > capacity ||
        width <= 0 || height <= 0 || rowStride <= 0 || pixelStride <= 0) return false;
    const jlong extent = static_cast<jlong>(width - 1) * pixelStride + 1;
    const jlong last = static_cast<jlong>(position) +
        static_cast<jlong>(height - 1) * rowStride + extent - 1;
    return extent <= rowStride && last >= position && last < limit;
}
}

extern "C" JNIEXPORT jboolean JNICALL
Java_ru_dronegcs_ai_preprocess_GpuYuvPreprocessor_nativeSupportsCompute(JNIEnv*, jobject) {
    return state() ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jstring JNICALL
Java_ru_dronegcs_ai_preprocess_GpuYuvPreprocessor_nativeRendererInfo(JNIEnv* env, jobject) {
    GpuState* s = state();
    return env->NewStringUTF(s ? s->renderer.c_str() : "GLES 3.1 compute unavailable");
}

extern "C" JNIEXPORT jboolean JNICALL
Java_ru_dronegcs_ai_preprocess_GpuYuvPreprocessor_processYuv420(
    JNIEnv* env, jobject,
    jobject yBuffer, jint yPosition, jint yLimit, jint yRow, jint yPixel,
    jobject uBuffer, jint uPosition, jint uLimit, jint uRow, jint uPixel,
    jobject vBuffer, jint vPosition, jint vLimit, jint vRow, jint vPixel,
    jint width, jint height, jint rotation,
    jfloatArray output, jint targetWidth, jint targetHeight, jfloat pad) {
    if (!yBuffer || !uBuffer || !vBuffer || width <= 0 || height <= 0 ||
        (width & 1) || (height & 1)) return JNI_FALSE;
    auto* y = static_cast<const uint8_t*>(env->GetDirectBufferAddress(yBuffer));
    auto* u = static_cast<const uint8_t*>(env->GetDirectBufferAddress(uBuffer));
    auto* v = static_cast<const uint8_t*>(env->GetDirectBufferAddress(vBuffer));
    const jlong yCap = env->GetDirectBufferCapacity(yBuffer);
    const jlong uCap = env->GetDirectBufferCapacity(uBuffer);
    const jlong vCap = env->GetDirectBufferCapacity(vBuffer);
    if (!y || !u || !v ||
        !planeFits(yPosition,yLimit,yCap,width,height,yRow,yPixel) ||
        !planeFits(uPosition,uLimit,uCap,width/2,height/2,uRow,uPixel) ||
        !planeFits(vPosition,vLimit,vCap,width/2,height/2,vRow,vPixel)) return JNI_FALSE;

    GpuState* s = state();
    if (!s) return JNI_FALSE;
    const int cw = width / 2, ch = height / 2;
    if (s->packedWidth != width || s->packedHeight != height) {
        s->packedWidth = width; s->packedHeight = height;
        s->yBytes.resize(static_cast<size_t>(width) * height);
        s->uvBytes.resize(static_cast<size_t>(cw) * ch * 2);
    }
    for (int row=0; row<height; ++row)
        for (int col=0; col<width; ++col)
            s->yBytes[static_cast<size_t>(row)*width+col] =
                y[yPosition + row*yRow + col*yPixel];
    for (int row=0; row<ch; ++row) for (int col=0; col<cw; ++col) {
        const size_t dst=(static_cast<size_t>(row)*cw+col)*2;
        s->uvBytes[dst]=u[uPosition+row*uRow+col*uPixel];
        s->uvBytes[dst+1]=v[vPosition+row*vRow+col*vPixel];
    }
    return runGpu(s,width,height,rotation,targetWidth,targetHeight,pad,output,env) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_ru_dronegcs_ai_preprocess_GpuYuvPreprocessor_processNv21(
    JNIEnv* env, jobject, jbyteArray inputArray, jint inputOffset, jint inputLimit,
    jint rowStride, jint width, jint height, jint rotation,
    jfloatArray output, jint targetWidth, jint targetHeight, jfloat pad) {
    if (!inputArray || width <= 0 || height <= 0 || (width & 1) || (height & 1) || rowStride < width)
        return JNI_FALSE;
    const jlong capacity=env->GetArrayLength(inputArray);
    const jlong required=static_cast<jlong>(inputOffset)+static_cast<jlong>(height)*rowStride+
        static_cast<jlong>(height/2-1)*rowStride+width;
    if (inputOffset<0 || inputLimit<inputOffset || inputLimit>capacity || required>inputLimit)
        return JNI_FALSE;
    GpuState* s=state();
    if (!s) return JNI_FALSE;
    const int cw=width/2,ch=height/2;
    if (s->packedWidth!=width || s->packedHeight!=height) {
        s->packedWidth=width; s->packedHeight=height;
        s->yBytes.resize(static_cast<size_t>(width)*height);
        s->uvBytes.resize(static_cast<size_t>(cw)*ch*2);
    }
    jbyte* bytes=env->GetByteArrayElements(inputArray,nullptr);
    if (!bytes) return JNI_FALSE;
    const auto* data=reinterpret_cast<const uint8_t*>(bytes);
    for(int row=0;row<height;++row)
        std::memcpy(s->yBytes.data()+static_cast<size_t>(row)*width,
                    data+inputOffset+row*rowStride,width);
    const int chromaOffset=inputOffset+height*rowStride;
    for(int row=0;row<ch;++row) for(int col=0;col<cw;++col) {
        const int src=chromaOffset+row*rowStride+col*2;
        const size_t dst=(static_cast<size_t>(row)*cw+col)*2;
        s->uvBytes[dst]=data[src+1];   // Normalize NV21 VU to UV texture order.
        s->uvBytes[dst+1]=data[src];
    }
    env->ReleaseByteArrayElements(inputArray,bytes,JNI_ABORT);
    return runGpu(s,width,height,rotation,targetWidth,targetHeight,pad,output,env) ? JNI_TRUE : JNI_FALSE;
}
