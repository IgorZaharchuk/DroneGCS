#include <jni.h>
#include "yuv_preprocessor.h"

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <fcntl.h>
#include <limits>
#include <string>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>
#include <vector>
#include <utility>
#include <cerrno>

#if DRONEGCS_HAS_LITERT_CPP
#include "litert/cc/litert_compiled_model.h"
#include "litert/cc/litert_environment.h"
#include "litert/cc/litert_environment_options.h"
#include "litert/cc/litert_ranked_tensor_type.h"
#include "litert/cc/litert_tensor_buffer.h"
#include "litert/cc/litert_tensor_buffer_types.h"
#endif

namespace {

struct ScopedFd {
    int value = -1;
    ~ScopedFd() { if (value >= 0) ::close(value); }
    ScopedFd() = default;
    ScopedFd(const ScopedFd&) = delete;
    ScopedFd& operator=(const ScopedFd&) = delete;
};

struct ScopedMapping {
    void* address = MAP_FAILED;
    size_t size = 0;
    ~ScopedMapping() {
        if (address != MAP_FAILED && address != nullptr) ::munmap(address, size);
    }
    ScopedMapping() = default;
    ScopedMapping(const ScopedMapping&) = delete;
    ScopedMapping& operator=(const ScopedMapping&) = delete;
};

struct DmaHeapAllocationData {
    uint64_t len;
    uint32_t fd;
    uint32_t fd_flags;
    uint64_t heap_flags;
};

struct DmaBufSync {
    uint64_t flags;
};

constexpr unsigned long kDmaHeapIoctlAlloc =
    _IOWR('H', 0, DmaHeapAllocationData);
constexpr unsigned long kDmaBufIoctlSync =
    _IOW('b', 0, DmaBufSync);
constexpr uint64_t kDmaBufSyncWrite = 2;
constexpr uint64_t kDmaBufSyncStart = 0;
constexpr uint64_t kDmaBufSyncEnd = 4;

std::string errnoText(const char* operation) {
    return std::string(operation) + "; errno=" + std::to_string(errno);
}

bool dmaBufSync(int fd, uint64_t phase) {
    DmaBufSync sync{};
    sync.flags = kDmaBufSyncWrite | phase;
    return ::ioctl(fd, kDmaBufIoctlSync, &sync) == 0;
}

#if DRONEGCS_HAS_LITERT_CPP
using namespace litert;

std::string bufferTypeName(TensorBufferType type) {
    switch (type) {
        case TensorBufferType::kFastRpc: return "FastRPC";
        case TensorBufferType::kDmaBuf: return "DmaBuf";
        case TensorBufferType::kAhwb: return "AHWB";
        case TensorBufferType::kHostMemory: return "HostMemory";
        case TensorBufferType::kIon: return "ION";
        default: return "Other(" + std::to_string(static_cast<int>(type)) + ")";
    }
}

bool isSharedType(TensorBufferType type) {
    return type == TensorBufferType::kFastRpc ||
           type == TensorBufferType::kDmaBuf;
}

template <typename Requirements>
bool runInference(
    CompiledModel& model,
    const Environment& environment,
    const Requirements& outputRequirements,
    TensorBuffer input,
    size_t outputElements,
    std::vector<float>* outputValues,
    double* runMs,
    std::string* outputTypeName) {
    auto output = TensorBuffer::CreateManagedFromRequirements(
        environment, MakeRankedTensorType<float>({1, 84, static_cast<int>(outputElements / 84)}),
        outputRequirements);
    if (!output) return false;

    auto actualOutputType = output->BufferType();
    auto outputPackedSize = output->PackedSize();
    if (!actualOutputType || !isSharedType(*actualOutputType) ||
        !outputPackedSize || *outputPackedSize < outputElements * sizeof(float)) return false;
    *outputTypeName = bufferTypeName(*actualOutputType);

    std::vector<TensorBuffer> inputs;
    inputs.emplace_back(std::move(input));
    std::vector<TensorBuffer> outputs;
    outputs.emplace_back(std::move(*output));

    const auto start = std::chrono::steady_clock::now();
    auto result = model.Run(inputs, outputs);
    *runMs = std::chrono::duration<double, std::milli>(
        std::chrono::steady_clock::now() - start).count();
    if (!result) return false;

    auto locked = outputs[0].Lock(TensorBuffer::LockMode::kRead);
    if (!locked || !*locked) return false;
    const auto* values = static_cast<const float*>(*locked);
    outputValues->resize(outputElements);
    std::copy_n(values, outputElements, outputValues->begin());
    auto unlocked = outputs[0].Unlock();
    if (!unlocked) return false;

    for (float value : *outputValues) {
        if (!std::isfinite(value)) return false;
    }
    return true;
}

std::string runExternalDmaBufTest(
    const std::string& modelPath,
    const std::string& nativeLibraryDir,
    const uint8_t* y, jint yp, jint yl, jlong yc, jint yrs, jint yps,
    const uint8_t* u, jint up, jint ul, jlong uc, jint urs, jint ups,
    const uint8_t* v, jint vp, jint vl, jlong vc, jint vrs, jint vps,
    jint width, jint height, jint rotation, jint inputSize, jfloat pad) {
    if (inputSize != 960 || width <= 0 || height <= 0 ||
        !y || !u || !v || !std::isfinite(pad) || pad < 0.0f || pad > 1.0f ||
        (rotation != 0 && rotation != 90 && rotation != 180 && rotation != 270)) {
        return "FAIL | Invalid YUV420 input or unsupported external DMA-BUF profile";
    }

    std::vector<EnvironmentOptions::Option> environmentOptions;
    environmentOptions.emplace_back(
        EnvironmentOptions::Tag::kDispatchLibraryDir, nativeLibraryDir.c_str());
    environmentOptions.emplace_back(
        EnvironmentOptions::Tag::kCompilerPluginLibraryDir, nativeLibraryDir.c_str());
    EnvironmentOptions options(environmentOptions);
    auto environment = Environment::Create(options);
    if (!environment) return "FAIL | LiteRT Qualcomm environment creation failed";

    auto model = CompiledModel::Create(*environment, modelPath, HwAccelerators::kNpu);
    if (!model) return "FAIL | LiteRT YOLO11n NPU model compilation failed";
    auto delegated = model->IsNonCpuFullyAccelerated();
    if (!delegated || !*delegated) {
        return "FAIL | YOLO11n is not verified as fully non-CPU accelerated";
    }

    auto inputRequirements = model->GetInputBufferRequirements(0);
    auto outputRequirements = model->GetOutputBufferRequirements(0);
    if (!inputRequirements || !outputRequirements) {
        return "FAIL | Input/output TensorBuffer requirements query failed";
    }
    auto inputTypes = inputRequirements->SupportedTypes();
    auto inputBytes = inputRequirements->BufferSize();
    auto alignment = inputRequirements->Alignment();
    if (!inputTypes || !inputBytes || !alignment || *alignment == 0 ||
        ((*alignment) & ((*alignment) - 1)) != 0) {
        return "FAIL | Invalid external DMA-BUF input requirements/alignment";
    }
    if (std::find(inputTypes->begin(), inputTypes->end(),
                  TensorBufferType::kDmaBuf) == inputTypes->end()) {
        return "UNSUPPORTED | HTP input requirements do not advertise DMA-BUF";
    }

    const size_t inputElements = size_t(3) * inputSize * inputSize;
    const size_t inputTensorBytes = inputElements * sizeof(float);
    if (*inputBytes < inputTensorBytes) {
        return "FAIL | HTP input requirements are smaller than the FP32 tensor";
    }

    const long pageSizeValue = ::sysconf(_SC_PAGESIZE);
    if (pageSizeValue <= 0) return "FAIL | Unable to query system page size";
    const size_t pageSize = static_cast<size_t>(pageSizeValue);
    const size_t requiredAlignment = std::max<size_t>(*alignment, pageSize);
    if (*inputBytes > std::numeric_limits<size_t>::max() - requiredAlignment) {
        return "FAIL | External DMA-BUF allocation size overflow";
    }
    const size_t allocationBytes =
        ((*inputBytes + requiredAlignment - 1) / requiredAlignment) * requiredAlignment;

    ScopedFd heapFd;
    heapFd.value = ::open("/dev/dma_heap/system", O_RDONLY | O_CLOEXEC);
    if (heapFd.value < 0) {
        return "UNSUPPORTED | system dma-heap unavailable: " + errnoText("open /dev/dma_heap/system");
    }

    DmaHeapAllocationData allocation{};
    allocation.len = allocationBytes;
    allocation.fd_flags = O_RDWR | O_CLOEXEC;
    if (::ioctl(heapFd.value, kDmaHeapIoctlAlloc, &allocation) != 0) {
        return "UNSUPPORTED | system dma-heap allocation rejected: " + errnoText("DMA_HEAP_IOCTL_ALLOC");
    }

    ScopedFd externalFd;
    externalFd.value = static_cast<int>(allocation.fd);
    if (externalFd.value < 0) return "FAIL | dma-heap returned an invalid DMA-BUF fd";

    const int fdFlags = ::fcntl(externalFd.value, F_GETFD);
    const int statusFlags = ::fcntl(externalFd.value, F_GETFL);
    struct stat fdStat{};
    if (fdFlags < 0 || !(fdFlags & FD_CLOEXEC) || statusFlags < 0 ||
        (statusFlags & O_ACCMODE) != O_RDWR ||
        ::fstat(externalFd.value, &fdStat) != 0) {
        return "FAIL | External DMA-BUF fd flags or fstat validation failed";
    }
    if (fdStat.st_size > 0 &&
        static_cast<uint64_t>(fdStat.st_size) < allocationBytes) {
        return "FAIL | External DMA-BUF fstat size is smaller than requested allocation";
    }

    ScopedFd duplicateFd;
    duplicateFd.value = ::fcntl(externalFd.value, F_DUPFD_CLOEXEC, 0);
    if (duplicateFd.value < 0) {
        return "FAIL | External DMA-BUF fd duplication failed";
    }
    struct stat duplicateStat{};
    const int duplicateFlags = ::fcntl(duplicateFd.value, F_GETFD);
    if (duplicateFlags < 0 || !(duplicateFlags & FD_CLOEXEC) ||
        ::fstat(duplicateFd.value, &duplicateStat) != 0 ||
        duplicateStat.st_dev != fdStat.st_dev ||
        duplicateStat.st_ino != fdStat.st_ino) {
        return "FAIL | Duplicated external DMA-BUF fd does not identify the same CLOEXEC object";
    }

    ScopedMapping mapping;
    mapping.size = allocationBytes;
    mapping.address = ::mmap(nullptr, allocationBytes, PROT_READ | PROT_WRITE,
                             MAP_SHARED, externalFd.value, 0);
    if (mapping.address == MAP_FAILED || mapping.address == nullptr) {
        return "UNSUPPORTED | system DMA-BUF mmap unavailable: " + errnoText("mmap external DMA-BUF");
    }

    auto inputType = MakeRankedTensorType<float>({1, 3, inputSize, inputSize});
    auto externalBuffer = TensorBuffer::CreateFromDmaBufBuffer(
        *environment, inputType, mapping.address, externalFd.value, allocationBytes, 0);
    if (!externalBuffer) {
        return "UNSUPPORTED | CreateFromDmaBufBuffer rejected external system-heap DMA-BUF";
    }

    auto actualExternalType = externalBuffer->BufferType();
    auto externalSize = externalBuffer->Size();
    auto externalPackedSize = externalBuffer->PackedSize();
    auto externalOffset = externalBuffer->Offset();
    if (!actualExternalType || *actualExternalType != TensorBufferType::kDmaBuf ||
        !externalSize || !externalPackedSize || !externalOffset ||
        *externalOffset != 0 || *externalSize > allocationBytes ||
        *externalPackedSize < inputTensorBytes) {
        return "FAIL | Wrapped external TensorBuffer type/size/offset does not match allocation";
    }

    auto externalLock = externalBuffer->Lock(TensorBuffer::LockMode::kWrite);
    if (!externalLock || !*externalLock) {
        return "FAIL | Wrapped external DMA-BUF Lock(kWrite) failed";
    }
    const uintptr_t mappedAddress = reinterpret_cast<uintptr_t>(mapping.address);
    const uintptr_t lockAddress = reinterpret_cast<uintptr_t>(*externalLock);
    const bool lockAddressMatch = lockAddress == mappedAddress + *externalOffset;
    auto externalUnlock = externalBuffer->Unlock();
    if (!externalUnlock) return "FAIL | Wrapped external DMA-BUF Unlock failed";
    if (!lockAddressMatch) {
        return "FAIL | Wrapped external DMA-BUF Lock address differs from mmap plus TensorBuffer offset";
    }

    if (!dmaBufSync(externalFd.value, kDmaBufSyncStart)) {
        return "UNSUPPORTED | DMA_BUF_IOCTL_SYNC START failed: " + errnoText("DMA-BUF CPU write sync");
    }
    const bool preprocessOk = dronegcs_preprocess_yuv420(
        y, yp, yl, yc, yrs, yps,
        u, up, ul, uc, urs, ups,
        v, vp, vl, vc, vrs, vps,
        width, height, rotation,
        static_cast<float*>(mapping.address), inputSize, inputSize, pad, true);
    const int syncEndResult = dmaBufSync(externalFd.value, kDmaBufSyncEnd);
    if (syncEndResult != 0) {
        return "FAIL | DMA_BUF_IOCTL_SYNC END failed after external tensor write";
    }
    if (!preprocessOk) return "FAIL | YUV420 preprocessing into external DMA-BUF failed";

    auto referenceInput = TensorBuffer::CreateManagedFromRequirements(
        *environment, inputType, *inputRequirements);
    if (!referenceInput) {
        return "UNSUPPORTED | Managed reference input allocation failed";
    }
    auto referenceType = referenceInput->BufferType();
    if (!referenceType || !isSharedType(*referenceType)) {
        return "UNSUPPORTED | Managed reference input is not FastRPC/DmaBuf";
    }
    auto referenceLock = referenceInput->Lock(TensorBuffer::LockMode::kWrite);
    if (!referenceLock || !*referenceLock) {
        return "FAIL | Managed reference input Lock(kWrite) failed";
    }
    std::memcpy(*referenceLock, mapping.address, inputTensorBytes);
    auto referenceUnlock = referenceInput->Unlock();
    if (!referenceUnlock) return "FAIL | Managed reference input Unlock failed";

    const int candidates = (inputSize / 8) * (inputSize / 8) +
                           (inputSize / 16) * (inputSize / 16) +
                           (inputSize / 32) * (inputSize / 32);
    const size_t outputElements = size_t(84) * candidates;
    std::vector<float> externalOutput;
    std::vector<float> referenceOutput;
    double externalRunMs = 0.0;
    double referenceRunMs = 0.0;
    std::string externalOutputType;
    std::string referenceOutputType;

    if (!runInference(*model, *environment, *outputRequirements,
                      std::move(*externalBuffer), outputElements,
                      &externalOutput, &externalRunMs, &externalOutputType)) {
        return "FAIL | HTP Run or output read failed for wrapped external system-heap DMA-BUF";
    }
    if (!runInference(*model, *environment, *outputRequirements,
                      std::move(*referenceInput), outputElements,
                      &referenceOutput, &referenceRunMs, &referenceOutputType)) {
        return "FAIL | HTP Run or output read failed for managed reference input";
    }

    double maxAbsDiff = 0.0;
    double totalAbsDiff = 0.0;
    size_t differing = 0;
    for (size_t i = 0; i < outputElements; ++i) {
        const double difference = std::abs(
            static_cast<double>(externalOutput[i]) -
            static_cast<double>(referenceOutput[i]));
        maxAbsDiff = std::max(maxAbsDiff, difference);
        totalAbsDiff += difference;
        if (difference > 1.0e-3) ++differing;
    }
    const double meanAbsDiff = totalAbsDiff / static_cast<double>(outputElements);
    if (differing != 0 || maxAbsDiff > 1.0e-3) {
        return "FAIL | External DMA-BUF HTP output parity failed; maxAbsDiff=" +
            std::to_string(maxAbsDiff) + "; meanAbsDiff=" +
            std::to_string(meanAbsDiff) + "; differing=" +
            std::to_string(differing) + "/" + std::to_string(outputElements);
    }

    if (::fcntl(externalFd.value, F_GETFD) < 0 ||
        ::fcntl(duplicateFd.value, F_GETFD) < 0) {
        return "FAIL | External DMA-BUF original/duplicate fd invalid after HTP inference";
    }

    return "PASS | externalAllocator=system; externalFdValid=yes; externalFdCloexec=yes; "
        "externalFdDuplicate=PASS; externalFdOwnership=borrowed; externalMmap=PASS; "
        "dmaBufSync=PASS; createFromDmaBuf=PASS; externalBufferType=DmaBuf; "
        "externalOffset=" + std::to_string(*externalOffset) +
        "; externalSize=" + std::to_string(*externalSize) +
        "; externalPackedSize=" + std::to_string(*externalPackedSize) +
        "; allocationBytes=" + std::to_string(allocationBytes) +
        "; lockAddressMatch=yes; nonCpuFullyAccelerated=yes; htpRun=PASS; "
        "externalOutputType=" + externalOutputType +
        "; referenceInputType=" + bufferTypeName(*referenceType) +
        "; referenceOutputType=" + referenceOutputType +
        "; externalRunMs=" + std::to_string(externalRunMs) +
        "; referenceRunMs=" + std::to_string(referenceRunMs) +
        "; outputFinite=" + std::to_string(externalOutput.size()) + "/" +
        std::to_string(outputElements) +
        "; parity=PASS; maxAbsDiff=" + std::to_string(maxAbsDiff) +
        "; meanAbsDiff=" + std::to_string(meanAbsDiff) +
        "; differing=" + std::to_string(differing) + "/" +
        std::to_string(outputElements) +
        "; originalFdValidAfterHtp=yes; duplicateFdValidAfterHtp=yes; "
        "source=virtual-video-1920x1080-YUV420; input=960-FP32";
}
#endif

}  // namespace

extern "C" JNIEXPORT jstring JNICALL
Java_ru_dronegcs_ai_preprocess_VulkanYuvPreprocessor_nativeExternalDmaBufTensorBufferInferenceInfo(
    JNIEnv* env, jobject, jstring modelPath, jstring nativeLibraryDir, jint inputSize,
    jobject yBuffer, jint yPosition, jint yLimit, jint yRowStride, jint yPixelStride,
    jobject uBuffer, jint uPosition, jint uLimit, jint uRowStride, jint uPixelStride,
    jobject vBuffer, jint vPosition, jint vLimit, jint vRowStride, jint vPixelStride,
    jint width, jint height, jint rotation, jfloat padValue) {
    if (!modelPath || !nativeLibraryDir || !yBuffer || !uBuffer || !vBuffer) {
        return env->NewStringUTF("FAIL | Missing model/library path or YUV420 plane");
    }
#if DRONEGCS_HAS_LITERT_CPP
    const char* modelChars = env->GetStringUTFChars(modelPath, nullptr);
    const char* libraryChars = env->GetStringUTFChars(nativeLibraryDir, nullptr);
    if (!modelChars || !libraryChars) {
        if (modelChars) env->ReleaseStringUTFChars(modelPath, modelChars);
        if (libraryChars) env->ReleaseStringUTFChars(nativeLibraryDir, libraryChars);
        return env->NewStringUTF("FAIL | Unable to read model or native library path");
    }

    auto* y = static_cast<const uint8_t*>(env->GetDirectBufferAddress(yBuffer));
    auto* u = static_cast<const uint8_t*>(env->GetDirectBufferAddress(uBuffer));
    auto* v = static_cast<const uint8_t*>(env->GetDirectBufferAddress(vBuffer));
    const jlong yc = env->GetDirectBufferCapacity(yBuffer);
    const jlong uc = env->GetDirectBufferCapacity(uBuffer);
    const jlong vc = env->GetDirectBufferCapacity(vBuffer);

    std::string report;
    if (!y || !u || !v || yc <= 0 || uc <= 0 || vc <= 0) {
        report = "FAIL | YUV420 planes must be direct ByteBuffers";
    } else {
        report = runExternalDmaBufTest(
            modelChars, libraryChars,
            y, yPosition, yLimit, yc, yRowStride, yPixelStride,
            u, uPosition, uLimit, uc, uRowStride, uPixelStride,
            v, vPosition, vLimit, vc, vRowStride, vPixelStride,
            width, height, rotation, inputSize, padValue);
    }

    env->ReleaseStringUTFChars(modelPath, modelChars);
    env->ReleaseStringUTFChars(nativeLibraryDir, libraryChars);
    return env->NewStringUTF(report.c_str());
#else
    (void)inputSize; (void)yBuffer; (void)yPosition; (void)yLimit;
    (void)yRowStride; (void)yPixelStride; (void)uBuffer; (void)uPosition;
    (void)uLimit; (void)uRowStride; (void)uPixelStride; (void)vBuffer;
    (void)vPosition; (void)vLimit; (void)vRowStride; (void)vPixelStride;
    (void)width; (void)height; (void)rotation; (void)padValue;
    return env->NewStringUTF("UNSUPPORTED | LiteRT C++ SDK was not staged for this build");
#endif
}
