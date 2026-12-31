#include <jni.h>
#include <android/hardware_buffer.h>
#include <android/native_window_jni.h>
#ifndef VK_USE_PLATFORM_ANDROID_KHR
#define VK_USE_PLATFORM_ANDROID_KHR
#endif
#include <vulkan/vulkan.h>
#include "vulkan_yuv_spv.h"
#include "vulkan_gmc_half_gray_spv.h"
#include "vulkan_gmc_corner_response_spv.h"
#include "vulkan_gmc_corner_compact_spv.h"
#include "vulkan_gmc_candidate_sort_spv.h"
#include "vulkan_gmc_candidate_sort_local_spv.h"
#include "vulkan_gmc_candidate_select_spv.h"
#include "vulkan_gmc_pyrdown_spv.h"
#include "vulkan_gmc_scharr_spv.h"
#include "vulkan_gmc_lk_spv.h"
#include "vulkan_gmc_lk_32_spv.h"
#include "vulkan_gmc_lk_128_spv.h"
#include "vulkan_gmc_lk_subgroup_spv.h"
#include "vulkan_video_vertex_spv.h"
#include "vulkan_video_fragment_spv.h"
#include <algorithm>
#include <atomic>
#include <array>
#include <cstdint>
#include <cstddef>
#include <cstring>
#include <cmath>
#include <limits>
#include <mutex>
#include <shared_mutex>
#include <string>
#include <vector>
#include <new>
#include <memory>
#include <unistd.h>
#include <fcntl.h>
#include <sys/stat.h>
#include <cerrno>
#include <chrono>
#include <time.h>
#include <sstream>
#if DRONEGCS_HAS_LITERT_CPP
#include "litert/cc/litert_compiled_model.h"
#include "litert/cc/litert_environment.h"
#include "litert/cc/litert_environment_options.h"
#include "litert/cc/litert_ranked_tensor_type.h"
#include "litert/cc/litert_tensor_buffer.h"
#include "litert/cc/litert_tensor_buffer_types.h"
#include "litert/cc/litert_options.h"
#include "litert/cc/options/litert_qualcomm_options.h"
#endif

namespace {
struct NativeUvcFrameSlot {
    std::unique_ptr<uint8_t[]> bytes;
    size_t capacity = 0;
    bool inUse = false;
};
constexpr size_t kNativeUvcFrameSlotCount = 3;
constexpr size_t kNativeUvcFrameMaxBytes = 32u * 1024u * 1024u;
std::array<NativeUvcFrameSlot, kNativeUvcFrameSlotCount> gNativeUvcFrameSlots;
std::mutex gNativeUvcFramePoolMutex;

struct Buffer {
    VkBuffer handle = VK_NULL_HANDLE;
    VkDeviceMemory memory = VK_NULL_HANDLE;
    VkDeviceSize allocation = 0;
    VkDeviceSize size = 0;
    void* mapped = nullptr;
    bool coherent = false;
};
enum class PreprocessSlotState : uint8_t { FREE, FILLING, READY, IN_FLIGHT, READING, FAILED };
struct PreprocessSlot {
    VkCommandPool commandPool=VK_NULL_HANDLE;
    VkCommandBuffer command=VK_NULL_HANDLE;
    VkFence fence=VK_NULL_HANDLE;
    VkQueryPool timestampPool=VK_NULL_HANDLE;
    VkDescriptorSet descriptorSet=VK_NULL_HANDLE;
    Buffer input,output;
    PreprocessSlotState state=PreprocessSlotState::FREE;
    uint64_t token=0;
    int64_t timestampNs=0;
    int64_t sequenceNumber=0;
    std::string error;
};
struct Params {
    int32_t width,height,yStride,yPixel,uStride,uPixel,vStride,vPixel;
    int32_t yOffset,uOffset,vOffset,targetWidth,targetHeight;
    int32_t resizedWidth,resizedHeight,left,top,rotation,packedYuyv;
    int32_t packedStride,packedOffset;
    float pad;
};
static_assert(sizeof(Params)==88, "Vulkan push constant layout mismatch");

struct PresentationParams { int32_t width,height,yStride,yPixelStride,uStride,uPixelStride,vStride,vPixelStride; int32_t yOffset,uOffset,vOffset,packedStride,packedOffset,packedYuyv,colorStandard,fullRange,rotationDegrees; };
static_assert(sizeof(PresentationParams)==68, "Video presentation push-constant layout mismatch");
struct PresentationImageResources {
    VkImageView view=VK_NULL_HANDLE;
    VkFramebuffer framebuffer=VK_NULL_HANDLE;
    VkCommandBuffer command=VK_NULL_HANDLE;
    VkSemaphore renderFinished=VK_NULL_HANDLE;
};
struct PresentationQueueCandidate { uint32_t family=0; uint32_t index=0; VkQueue queue=VK_NULL_HANDLE; };
struct Runtime;
void destroyPresentationFrameResources(Runtime* r);
struct GpuIntervalRecord {
    uint64_t dispatchId=0;
    int64_t frameSequenceNumber=-1;
    uint64_t startTick=0,endTick=0;
    uint32_t validBits=0;
    double timestampPeriodNs=0.0;
    bool gmc=false;
    int64_t hostSubmitStartNs=0,hostSubmitEndNs=0;
    int64_t hostFenceWaitStartNs=0,hostFenceWaitEndNs=0;
    int64_t hostCompletionNs=0;
};
struct Runtime {
    VkInstance instance=VK_NULL_HANDLE;
    VkDebugUtilsMessengerEXT validationMessenger=VK_NULL_HANDLE;
    std::string validationStatus="DISABLED";
    std::atomic<uint64_t> validationErrorCount{0},validationWarningCount{0};
    std::mutex validationMutex;
    std::vector<std::string> validationMessages;
    VkPhysicalDevice physical=VK_NULL_HANDLE;
    VkPhysicalDeviceMemoryProperties memory{};
    VkDevice device=VK_NULL_HANDLE;
    VkQueue queue=VK_NULL_HANDLE; // queue 0: serialized temporal GMC compute context
    VkQueue isolatedPreprocessQueue=VK_NULL_HANDLE; // experiment: prepared YOLO slots on dedicated compute-only family
    uint32_t isolatedPreprocessQueueFamily=UINT32_MAX;
    uint32_t isolatedPreprocessTimestampValidBits=0;
    uint32_t presentationTimestampValidBits=0;
    VkQueue presentationQueue=VK_NULL_HANDLE;
    uint32_t presentationQueueFamily=UINT32_MAX;
    uint32_t presentationQueueIndex=UINT32_MAX;
    std::vector<PresentationQueueCandidate> presentationQueueCandidates;
    // Presentation has independent command/swapchain ownership. These locks are deliberately
    // narrower than gMutex so frame submission does not wait behind HTP/GMC host work.
    std::mutex presentationMutex;
    std::mutex preprocessMutex;
    std::mutex preprocessSlotsMutex;
    std::mutex gmcMutex;
    PreprocessSlot preprocessSlots[2];
    uint64_t nextPreparedToken=1;
    // Vulkan requires external host synchronization per VkQueue handle. Independent queues
    // must not share a host mutex; presentation aliases the matching compute lock only if
    // the selected VkQueue handle is actually the same.
    std::mutex gmcQueueSubmitMutex;
    std::mutex isolatedPreprocessQueueSubmitMutex;
    std::mutex presentationQueueSubmitMutex;
    VkSurfaceKHR presentationSurface=VK_NULL_HANDLE;
    VkSwapchainKHR presentationSwapchain=VK_NULL_HANDLE;
    ANativeWindow* presentationWindow=nullptr;
    bool physicalDeviceSelectedWithSurface=false;
    uint32_t presentationRequestedWidth=0,presentationRequestedHeight=0;
    std::vector<VkImage> presentationImages;
    VkFormat presentationFormat=VK_FORMAT_UNDEFINED;
    VkExtent2D presentationExtent{};
    VkSurfaceTransformFlagBitsKHR presentationCurrentTransform=VK_SURFACE_TRANSFORM_IDENTITY_BIT_KHR;
    VkRenderPass presentationRenderPass=VK_NULL_HANDLE;
    VkShaderModule presentationVertexShader=VK_NULL_HANDLE,presentationFragmentShader=VK_NULL_HANDLE;
    VkDescriptorSetLayout presentationDescriptorLayout=VK_NULL_HANDLE;
    VkPipelineLayout presentationPipelineLayout=VK_NULL_HANDLE;
    VkPipeline presentationPipeline=VK_NULL_HANDLE;
    VkDescriptorPool presentationDescriptorPool=VK_NULL_HANDLE;
    VkDescriptorSet presentationDescriptorSet=VK_NULL_HANDLE;
    Buffer presentationSource;
    VkCommandPool presentationCommandPool=VK_NULL_HANDLE;
    VkSemaphore presentationImageAvailable=VK_NULL_HANDLE;
    VkFence presentationFence=VK_NULL_HANDLE;
    VkQueryPool presentationTimestampPool=VK_NULL_HANDLE;
    bool presentationTimestampPending=false;
    double lastPresentationGpuIntervalMs=-1.0;
    std::vector<PresentationImageResources> presentationFrames;
    uint32_t queueFamily=0;
    uint32_t queueIndex=2; // GMC uses qf0/queue2
    uint32_t queueCount=3; // requested queues in the GMC/Present family
    uint32_t isolatedPreprocessQueueIndex=0; // YOLO uses qf1/queue0
    uint32_t queueFamilyAvailableCount=0;
    uint32_t apiVersion=VK_API_VERSION_1_0;
    std::string gmcGlobalPriority="UNAVAILABLE";
    VkCommandPool commandPool=VK_NULL_HANDLE;
    VkCommandBuffer command=VK_NULL_HANDLE;
    VkFence fence=VK_NULL_HANDLE;
    VkShaderModule shader=VK_NULL_HANDLE;
    VkDescriptorSetLayout descriptorLayout=VK_NULL_HANDLE;
    VkPipelineLayout pipelineLayout=VK_NULL_HANDLE;
    VkPipeline pipeline=VK_NULL_HANDLE;
    VkDescriptorPool descriptorPool=VK_NULL_HANDLE;
    VkDescriptorSet descriptorSet=VK_NULL_HANDLE;
    Buffer input,output;
    // GMC owns one serialized execution context (separate pool/command/fence); its small result is copied per frame.
    VkShaderModule gmcLk32Shader=VK_NULL_HANDLE,gmcLk128Shader=VK_NULL_HANDLE;
    VkShaderModule gmcHalfShader=VK_NULL_HANDLE,gmcCornerShader=VK_NULL_HANDLE,gmcCompactShader=VK_NULL_HANDLE,gmcSortShader=VK_NULL_HANDLE,gmcSortLocalShader=VK_NULL_HANDLE,gmcSelectShader=VK_NULL_HANDLE,gmcPyrdownShader=VK_NULL_HANDLE,gmcScharrShader=VK_NULL_HANDLE,gmcLkShader=VK_NULL_HANDLE,gmcLkSubgroupShader=VK_NULL_HANDLE;
    VkDescriptorSetLayout gmcHalfDescriptorLayout=VK_NULL_HANDLE,gmcCornerDescriptorLayout=VK_NULL_HANDLE,gmcCompactDescriptorLayout=VK_NULL_HANDLE,gmcSortDescriptorLayout=VK_NULL_HANDLE,gmcSelectDescriptorLayout=VK_NULL_HANDLE,gmcPyrdownDescriptorLayout=VK_NULL_HANDLE,gmcScharrDescriptorLayout=VK_NULL_HANDLE,gmcLkDescriptorLayout=VK_NULL_HANDLE;
    VkPipelineLayout gmcHalfPipelineLayout=VK_NULL_HANDLE,gmcCornerPipelineLayout=VK_NULL_HANDLE,gmcCompactPipelineLayout=VK_NULL_HANDLE,gmcSortPipelineLayout=VK_NULL_HANDLE,gmcSelectPipelineLayout=VK_NULL_HANDLE,gmcPyrdownPipelineLayout=VK_NULL_HANDLE,gmcScharrPipelineLayout=VK_NULL_HANDLE,gmcLkPipelineLayout=VK_NULL_HANDLE;
    VkPipeline gmcLk32Pipeline=VK_NULL_HANDLE,gmcLk128Pipeline=VK_NULL_HANDLE;
    VkPipeline gmcHalfPipeline=VK_NULL_HANDLE,gmcCornerPipeline=VK_NULL_HANDLE,gmcCompactPipeline=VK_NULL_HANDLE,gmcSortPipeline=VK_NULL_HANDLE,gmcSortLocalPipeline=VK_NULL_HANDLE,gmcSelectPipeline=VK_NULL_HANDLE,gmcPyrdownPipeline=VK_NULL_HANDLE,gmcScharrPipeline=VK_NULL_HANDLE,gmcLkPipeline=VK_NULL_HANDLE,gmcLkSubgroupPipeline=VK_NULL_HANDLE;
    VkCommandPool gmcCommandPool=VK_NULL_HANDLE;
    VkCommandBuffer gmcCommand=VK_NULL_HANDLE;
    VkFence gmcFence=VK_NULL_HANDLE;
    VkDescriptorPool gmcDescriptorPool=VK_NULL_HANDLE;
    VkDescriptorSet gmcHalfDescriptorSet=VK_NULL_HANDLE,gmcCornerDescriptorSet=VK_NULL_HANDLE,gmcCompactDescriptorSet=VK_NULL_HANDLE,gmcSortDescriptorSet=VK_NULL_HANDLE,gmcSelectDescriptorSet=VK_NULL_HANDLE,gmcPyrdownDescriptorSet=VK_NULL_HANDLE,gmcScharrDescriptorSet=VK_NULL_HANDLE,gmcLkDescriptorSet=VK_NULL_HANDLE;
    Buffer gmcLuma,gmcHalf,gmcScores,gmcMaximum,gmcCandidates,gmcCandidateCount;
    Buffer gmcPyramid[2],gmcGradients[2],gmcPoints[2],gmcFlow;
    int gmcPyramidWidths[2][4]{},gmcPyramidHeights[2][4]{},gmcPyramidOffsets[2][4]{},gmcLevelCounts[2]{};
    int gmcPreviousSlot=-1,gmcPointCounts[2]{};
    int gmcSortMode=1; // 0 = original per-pass bitonic; 1 = fused 256-lane workgroup bitonic
    int gmcLkMode=0; // 0 = shared-tree reference; 1 = subgroup arithmetic reductions
    int gmcLkTileMode=3; // production: same-origin reuse + incremental one-pixel shift
    int gmcLkWorkgroupSize=128;
    int gmcLkVectorizedLoads=0;
    int gmcLkEarlyExit=1; // production: convergence-based early exit enabled
    uint32_t gmcSubgroupSize=0;
    bool gmcSubgroupArithmetic=false;
    bool gmcInitialized=false,gmcInitAttempted=false;
    VkQueryPool gmcTimestampPool=VK_NULL_HANDLE;
    uint32_t gmcTimestampValidBits=0;
    double gmcTimestampPeriodNs=0.0;
    uint32_t computeTimestampValidBits=0;
    double computeTimestampPeriodNs=0.0;
    bool crossQueueTimestampsEnabled=false;
    std::string crossQueueTimestampExtension="unavailable";
    std::mutex gpuTraceMutex;
    double lastGmcQueueLockWaitMs=0.0,lastGmcSubmitCallMs=0.0,lastGmcFenceWaitMs=0.0;
    double lastYoloQueueLockWaitMs=0.0,lastYoloSubmitCallMs=0.0,lastYoloFenceWaitMs=0.0;
    uint64_t lastGmcGpuStartTick=0,lastGmcGpuEndTick=0;
    uint64_t lastYoloGpuStartTick=0,lastYoloGpuEndTick=0;
    uint32_t lastYoloTimestampValidBits=0,lastYoloQueueFamily=UINT32_MAX;
    bool lastGmcGpuTimestampsValid=false,lastYoloGpuTimestampsValid=false;
    uint64_t nextGpuIntervalDispatchId=1;
    std::vector<GpuIntervalRecord> gpuIntervalHistory;
    std::string lastGmcGpuTimings="gpuTimestamp=not-run";
    std::string gmcError;
    std::string preprocessError;
    std::string error;
    ~Runtime() {
        if(device) {
            vkDeviceWaitIdle(device);
            destroyPresentationFrameResources(this);
            if(presentationPipeline) vkDestroyPipeline(device,presentationPipeline,nullptr);
            if(presentationPipelineLayout) vkDestroyPipelineLayout(device,presentationPipelineLayout,nullptr);
            if(presentationDescriptorPool) vkDestroyDescriptorPool(device,presentationDescriptorPool,nullptr);
            if(presentationDescriptorLayout) vkDestroyDescriptorSetLayout(device,presentationDescriptorLayout,nullptr);
            if(presentationVertexShader) vkDestroyShaderModule(device,presentationVertexShader,nullptr);
            if(presentationFragmentShader) vkDestroyShaderModule(device,presentationFragmentShader,nullptr);
            if(presentationSwapchain) vkDestroySwapchainKHR(device,presentationSwapchain,nullptr);
            if(gmcHalfPipeline) vkDestroyPipeline(device,gmcHalfPipeline,nullptr);
            if(gmcCornerPipeline) vkDestroyPipeline(device,gmcCornerPipeline,nullptr);
            if(gmcCompactPipeline) vkDestroyPipeline(device,gmcCompactPipeline,nullptr);
            if(gmcSortPipeline) vkDestroyPipeline(device,gmcSortPipeline,nullptr);
            if(gmcSortLocalPipeline) vkDestroyPipeline(device,gmcSortLocalPipeline,nullptr);
            if(gmcSelectPipeline) vkDestroyPipeline(device,gmcSelectPipeline,nullptr);
            if(gmcPyrdownPipeline) vkDestroyPipeline(device,gmcPyrdownPipeline,nullptr);
            if(gmcScharrPipeline) vkDestroyPipeline(device,gmcScharrPipeline,nullptr);
            if(gmcLkPipeline) vkDestroyPipeline(device,gmcLkPipeline,nullptr);
            if(gmcLk32Pipeline) vkDestroyPipeline(device,gmcLk32Pipeline,nullptr);
            if(gmcLk128Pipeline) vkDestroyPipeline(device,gmcLk128Pipeline,nullptr);
            if(gmcLkSubgroupPipeline) vkDestroyPipeline(device,gmcLkSubgroupPipeline,nullptr);
            if(gmcTimestampPool) vkDestroyQueryPool(device,gmcTimestampPool,nullptr);
            if(gmcHalfPipelineLayout) vkDestroyPipelineLayout(device,gmcHalfPipelineLayout,nullptr);
            if(gmcCornerPipelineLayout) vkDestroyPipelineLayout(device,gmcCornerPipelineLayout,nullptr);
            if(gmcCompactPipelineLayout) vkDestroyPipelineLayout(device,gmcCompactPipelineLayout,nullptr);
            if(gmcSortPipelineLayout) vkDestroyPipelineLayout(device,gmcSortPipelineLayout,nullptr);
            if(gmcSelectPipelineLayout) vkDestroyPipelineLayout(device,gmcSelectPipelineLayout,nullptr);
            if(gmcPyrdownPipelineLayout) vkDestroyPipelineLayout(device,gmcPyrdownPipelineLayout,nullptr);
            if(gmcScharrPipelineLayout) vkDestroyPipelineLayout(device,gmcScharrPipelineLayout,nullptr);
            if(gmcLkPipelineLayout) vkDestroyPipelineLayout(device,gmcLkPipelineLayout,nullptr);
            if(gmcDescriptorPool) vkDestroyDescriptorPool(device,gmcDescriptorPool,nullptr);
            if(gmcHalfDescriptorLayout) vkDestroyDescriptorSetLayout(device,gmcHalfDescriptorLayout,nullptr);
            if(gmcCornerDescriptorLayout) vkDestroyDescriptorSetLayout(device,gmcCornerDescriptorLayout,nullptr);
            if(gmcCompactDescriptorLayout) vkDestroyDescriptorSetLayout(device,gmcCompactDescriptorLayout,nullptr);
            if(gmcSortDescriptorLayout) vkDestroyDescriptorSetLayout(device,gmcSortDescriptorLayout,nullptr);
            if(gmcSelectDescriptorLayout) vkDestroyDescriptorSetLayout(device,gmcSelectDescriptorLayout,nullptr);
            if(gmcPyrdownDescriptorLayout) vkDestroyDescriptorSetLayout(device,gmcPyrdownDescriptorLayout,nullptr);
            if(gmcScharrDescriptorLayout) vkDestroyDescriptorSetLayout(device,gmcScharrDescriptorLayout,nullptr);
            if(gmcLkDescriptorLayout) vkDestroyDescriptorSetLayout(device,gmcLkDescriptorLayout,nullptr);
            if(gmcHalfShader) vkDestroyShaderModule(device,gmcHalfShader,nullptr);
            if(gmcCornerShader) vkDestroyShaderModule(device,gmcCornerShader,nullptr);
            if(gmcCompactShader) vkDestroyShaderModule(device,gmcCompactShader,nullptr);
            if(gmcSortShader) vkDestroyShaderModule(device,gmcSortShader,nullptr);
            if(gmcSortLocalShader) vkDestroyShaderModule(device,gmcSortLocalShader,nullptr);
            if(gmcSelectShader) vkDestroyShaderModule(device,gmcSelectShader,nullptr);
            if(gmcPyrdownShader) vkDestroyShaderModule(device,gmcPyrdownShader,nullptr);
            if(gmcScharrShader) vkDestroyShaderModule(device,gmcScharrShader,nullptr);
            if(gmcLkShader) vkDestroyShaderModule(device,gmcLkShader,nullptr);
            if(gmcLk32Shader) vkDestroyShaderModule(device,gmcLk32Shader,nullptr);
            if(gmcLk128Shader) vkDestroyShaderModule(device,gmcLk128Shader,nullptr);
            if(gmcLkSubgroupShader) vkDestroyShaderModule(device,gmcLkSubgroupShader,nullptr);
            if(pipeline) vkDestroyPipeline(device,pipeline,nullptr);
            if(pipelineLayout) vkDestroyPipelineLayout(device,pipelineLayout,nullptr);
            if(descriptorPool) vkDestroyDescriptorPool(device,descriptorPool,nullptr);
            if(descriptorLayout) vkDestroyDescriptorSetLayout(device,descriptorLayout,nullptr);
            if(shader) vkDestroyShaderModule(device,shader,nullptr);
            auto release=[&](Buffer& b) {
                if(b.mapped && b.memory) vkUnmapMemory(device,b.memory);
                if(b.handle) vkDestroyBuffer(device,b.handle,nullptr);
                if(b.memory) vkFreeMemory(device,b.memory,nullptr);
            };
            for(auto& slot:preprocessSlots) {
                release(slot.input); release(slot.output);
                if(slot.timestampPool) vkDestroyQueryPool(device,slot.timestampPool,nullptr);
                if(slot.fence) vkDestroyFence(device,slot.fence,nullptr);
                if(slot.commandPool) vkDestroyCommandPool(device,slot.commandPool,nullptr);
            }
            release(input); release(output); release(presentationSource);
            release(gmcLuma); release(gmcHalf); release(gmcScores); release(gmcMaximum); release(gmcCandidates); release(gmcCandidateCount);
            release(gmcPyramid[0]); release(gmcPyramid[1]); release(gmcGradients[0]); release(gmcGradients[1]);
            release(gmcPoints[0]); release(gmcPoints[1]); release(gmcFlow);
            if(gmcFence) vkDestroyFence(device,gmcFence,nullptr);
            if(gmcCommandPool) vkDestroyCommandPool(device,gmcCommandPool,nullptr);
            if(fence) vkDestroyFence(device,fence,nullptr);
            if(commandPool) vkDestroyCommandPool(device,commandPool,nullptr);
            vkDestroyDevice(device,nullptr);
        }
        if(presentationSurface && instance) vkDestroySurfaceKHR(instance,presentationSurface,nullptr);
        if(presentationWindow) ANativeWindow_release(presentationWindow);
        if(instance && validationMessenger) {
            auto destroyMessenger=reinterpret_cast<PFN_vkDestroyDebugUtilsMessengerEXT>(vkGetInstanceProcAddr(instance,"vkDestroyDebugUtilsMessengerEXT"));
            if(destroyMessenger)destroyMessenger(instance,validationMessenger,nullptr);
        }
        if(instance) vkDestroyInstance(instance,nullptr);
    }
};

int64_t steadyClockNs(std::chrono::steady_clock::time_point value) {
    return std::chrono::duration_cast<std::chrono::nanoseconds>(value.time_since_epoch()).count();
}

void recordGpuInterval(Runtime* r,bool gmc,int64_t frameSequenceNumber,
    uint64_t startTick,uint64_t endTick,uint32_t validBits,double timestampPeriodNs,
    std::chrono::steady_clock::time_point submitStart,
    std::chrono::steady_clock::time_point submitEnd,
    std::chrono::steady_clock::time_point fenceWaitStart,
    std::chrono::steady_clock::time_point fenceWaitEnd) {
    if(!r->crossQueueTimestampsEnabled || validBits==0 || timestampPeriodNs<=0.0) return;
    const auto completed=std::chrono::steady_clock::now();
    std::lock_guard<std::mutex> traceLock(r->gpuTraceMutex);
    GpuIntervalRecord record;
    record.dispatchId=r->nextGpuIntervalDispatchId++;
    record.frameSequenceNumber=frameSequenceNumber;
    record.startTick=startTick;
    record.endTick=endTick;
    record.validBits=validBits;
    record.timestampPeriodNs=timestampPeriodNs;
    record.gmc=gmc;
    record.hostSubmitStartNs=steadyClockNs(submitStart);
    record.hostSubmitEndNs=steadyClockNs(submitEnd);
    record.hostFenceWaitStartNs=steadyClockNs(fenceWaitStart);
    record.hostFenceWaitEndNs=steadyClockNs(fenceWaitEnd);
    record.hostCompletionNs=steadyClockNs(completed);
    r->gpuIntervalHistory.push_back(record);
    constexpr size_t kGpuIntervalHistoryLimit=256;
    if(r->gpuIntervalHistory.size()>kGpuIntervalHistoryLimit) {
        r->gpuIntervalHistory.erase(r->gpuIntervalHistory.begin(),
            r->gpuIntervalHistory.begin()+static_cast<std::ptrdiff_t>(
                r->gpuIntervalHistory.size()-kGpuIntervalHistoryLimit));
    }
}
std::mutex gMutex;
std::mutex gHtpMutex;

std::mutex& queueSubmitMutexFor(Runtime* r,VkQueue queue) {
    if(queue==r->queue) return r->gmcQueueSubmitMutex;
    if(queue==r->isolatedPreprocessQueue) return r->isolatedPreprocessQueueSubmitMutex;
    return r->presentationQueueSubmitMutex;
}

struct QueueSubmitLocks {
    std::unique_lock<std::mutex> gmc;
    std::unique_lock<std::mutex> isolatedPreprocess;
    std::unique_lock<std::mutex> presentation;
    explicit QueueSubmitLocks(Runtime* r)
        : gmc(r->gmcQueueSubmitMutex,std::defer_lock),
          isolatedPreprocess(r->isolatedPreprocessQueueSubmitMutex,std::defer_lock),
          presentation(r->presentationQueueSubmitMutex,std::defer_lock) {
        std::lock(gmc,isolatedPreprocess,presentation);
    }
    void unlock() {
        presentation.unlock();
        isolatedPreprocess.unlock();
        gmc.unlock();
    }
};
bool gValidationRequested=false;
// Runtime operations that outlive the short gMutex lookup hold a shared lifetime lock; shutdown takes the exclusive lock.
std::shared_mutex gRuntimeLifetimeMutex;
Runtime* gRuntime=nullptr;
VKAPI_ATTR VkBool32 VKAPI_CALL onVulkanValidationMessage(
    VkDebugUtilsMessageSeverityFlagBitsEXT severity,VkDebugUtilsMessageTypeFlagsEXT,
    const VkDebugUtilsMessengerCallbackDataEXT* data,void* userData) {
    auto* r=static_cast<Runtime*>(userData);
    if(!r)return VK_FALSE;
    if(severity&VK_DEBUG_UTILS_MESSAGE_SEVERITY_ERROR_BIT_EXT)r->validationErrorCount.fetch_add(1,std::memory_order_relaxed);
    else r->validationWarningCount.fetch_add(1,std::memory_order_relaxed);
    const std::string message=(data&&data->pMessageIdName?std::string(data->pMessageIdName)+": ":std::string())+
        (data&&data->pMessage?data->pMessage:"(no validation message)");
    {
        std::lock_guard<std::mutex> lock(r->validationMutex);
        if(r->validationMessages.size()>=8)r->validationMessages.erase(r->validationMessages.begin());
        r->validationMessages.push_back(message);
    }
    return VK_FALSE;
}
std::string vkError(const char* op,VkResult r) {
    return std::string(op)+" VkResult="+std::to_string(static_cast<int>(r));
}
std::string vkError(const std::string& op,VkResult r) {
    return op+" VkResult="+std::to_string(static_cast<int>(r));
}
bool hasInstanceExtension(const char* name) {
    uint32_t count=0;
    if(vkEnumerateInstanceExtensionProperties(nullptr,&count,nullptr)!=VK_SUCCESS)return false;
    std::vector<VkExtensionProperties> extensions(count);
    if(vkEnumerateInstanceExtensionProperties(nullptr,&count,extensions.data())!=VK_SUCCESS)return false;
    for(const auto& extension:extensions)if(std::strcmp(extension.extensionName,name)==0)return true;
    return false;
}
bool hasInstanceLayer(const char* name) {
    uint32_t count=0;
    if(vkEnumerateInstanceLayerProperties(&count,nullptr)!=VK_SUCCESS)return false;
    std::vector<VkLayerProperties> layers(count);
    if(vkEnumerateInstanceLayerProperties(&count,layers.data())!=VK_SUCCESS)return false;
    for(const auto& layer:layers)if(std::strcmp(layer.layerName,name)==0)return true;
    return false;
}
bool hasLayerExtension(const char* layerName,const char* extensionName) {
    uint32_t count=0;
    if(vkEnumerateInstanceExtensionProperties(layerName,&count,nullptr)!=VK_SUCCESS)return false;
    std::vector<VkExtensionProperties> extensions(count);
    if(vkEnumerateInstanceExtensionProperties(layerName,&count,extensions.data())!=VK_SUCCESS)return false;
    for(const auto& extension:extensions)if(std::strcmp(extension.extensionName,extensionName)==0)return true;
    return false;
}
bool hasDeviceExtension(VkPhysicalDevice physical,const char* name) {
    uint32_t count=0;
    if(vkEnumerateDeviceExtensionProperties(physical,nullptr,&count,nullptr)!=VK_SUCCESS)return false;
    std::vector<VkExtensionProperties> extensions(count);
    if(vkEnumerateDeviceExtensionProperties(physical,nullptr,&count,extensions.data())!=VK_SUCCESS)return false;
    for(const auto& extension:extensions)if(std::strcmp(extension.extensionName,name)==0)return true;
    return false;
}

bool resolveGmcGlobalPriority(VkInstance instance,VkPhysicalDevice physical,uint32_t family,
                              VkQueueGlobalPriorityEXT* selected,bool* highSupported,std::string* label,std::string* error) {
    if(!selected || !highSupported || !label || !error) return false;
    *highSupported=false;
    if(!hasDeviceExtension(physical,"VK_EXT_global_priority") ||
       !hasDeviceExtension(physical,"VK_EXT_global_priority_query")) {
        // Queue priority is an optional scheduling enhancement, not a prerequisite
        // for creating the shared Vulkan device used by video presentation.
        *selected=VK_QUEUE_GLOBAL_PRIORITY_MEDIUM_EXT;
        *label="HIGH_UNAVAILABLE_PRIORITY_EXTENSIONS";
        return true;
    }
    auto getProperties2=reinterpret_cast<PFN_vkGetPhysicalDeviceQueueFamilyProperties2>(
        vkGetInstanceProcAddr(instance,"vkGetPhysicalDeviceQueueFamilyProperties2"));
    if(!getProperties2) {
        *selected=VK_QUEUE_GLOBAL_PRIORITY_MEDIUM_EXT;
        *label="HIGH_UNAVAILABLE_QUERY_ENTRYPOINT";
        return true;
    }
    uint32_t count=0;
    getProperties2(physical,&count,nullptr);
    if(count==0 || family>=count) {
        *error="Global-priority queue-family query returned an invalid family count";
        return false;
    }
    std::vector<VkQueueFamilyGlobalPriorityPropertiesEXT> priorities(count);
    std::vector<VkQueueFamilyProperties2> properties(count);
    for(uint32_t i=0;i<count;i++) {
        priorities[i]={VK_STRUCTURE_TYPE_QUEUE_FAMILY_GLOBAL_PRIORITY_PROPERTIES_EXT};
        properties[i]={VK_STRUCTURE_TYPE_QUEUE_FAMILY_PROPERTIES_2};
        properties[i].pNext=&priorities[i];
    }
    getProperties2(physical,&count,properties.data());
    if(family>=count) {
        *error="Global-priority queue-family count changed during query";
        return false;
    }
    const auto& available=priorities[family];
    for(uint32_t i=0;i<available.priorityCount;i++)
        if(available.priorities[i]==VK_QUEUE_GLOBAL_PRIORITY_HIGH_EXT) *highSupported=true;
    // Request HIGH when the driver advertises it. If it does not, preserve
    // the shared Vulkan device so video presentation remains available; report
    // the exact non-HIGH state rather than claiming HIGH was applied.
    for(uint32_t i=0;i<available.priorityCount;i++) {
        if(available.priorities[i]==VK_QUEUE_GLOBAL_PRIORITY_HIGH_EXT) {
            *selected=VK_QUEUE_GLOBAL_PRIORITY_HIGH_EXT;
            *label="HIGH";
            return true;
        }
    }
    *selected=VK_QUEUE_GLOBAL_PRIORITY_MEDIUM_EXT;
    *label="HIGH_UNAVAILABLE_MEDIUM_DEFAULT";
    return true;
}


 // Report actual Vulkan scheduling/queue capabilities; queue indices/families do not
 // identify physical GPU partitions. VK_ARM_scheduling_controls targets Arm Mali.
std::string buildGpuSchedulingProbe(VkPhysicalDevice physical,
    const std::vector<VkQueueFamilyProperties>& families,VkSurfaceKHR surface) {
    VkPhysicalDeviceProperties properties{};
    vkGetPhysicalDeviceProperties(physical,&properties);
    const bool armScheduling=hasDeviceExtension(physical,"VK_ARM_scheduling_controls");
    const bool armShaderCore=hasDeviceExtension(physical,"VK_ARM_shader_core_builtins");
    const bool qcomQueuePerf=hasDeviceExtension(physical,"VK_QCOM_queue_perf_hint");
    const bool qcomTile=hasDeviceExtension(physical,"VK_QCOM_tile_shading");
    std::ostringstream out;
    out << "deviceName=" << properties.deviceName
        << ";deviceType=" << properties.deviceType
        << ";vendor=0x" << std::hex << properties.vendorID
        << ";device=0x" << properties.deviceID << std::dec
        << ";driverVersion=" << properties.driverVersion
        << ";apiVersion=" << properties.apiVersion
        << ";queueFamilies=" << families.size()
        << ";VK_ARM_scheduling_controls=" << (armScheduling?"yes":"no")
        << ";VK_ARM_shader_core_builtins=" << (armShaderCore?"yes":"no")
        << ";VK_QCOM_queue_perf_hint=" << (qcomQueuePerf?"yes":"no")
        << ";VK_QCOM_tile_shading=" << (qcomTile?"yes":"no")
        << ";lpacControl=not-exposed-by-vulkan-api"
        << ";physicalPartitionAssignment=not-exposed-by-core-vulkan";
    uint32_t extensionCount=0;
    if(vkEnumerateDeviceExtensionProperties(physical,nullptr,&extensionCount,nullptr)==VK_SUCCESS && extensionCount>0) {
        std::vector<VkExtensionProperties> extensions(extensionCount);
        if(vkEnumerateDeviceExtensionProperties(physical,nullptr,&extensionCount,extensions.data())==VK_SUCCESS) {
            out << ";deviceExtensions=";
            for(uint32_t i=0;i<extensionCount;i++) {
                if(i) out << ",";
                out << extensions[i].extensionName;
            }
        }
    }
    for(uint32_t i=0;i<families.size();++i) {
        const auto& family=families[i];
        VkBool32 present=VK_FALSE;
        if(surface) vkGetPhysicalDeviceSurfaceSupportKHR(physical,i,surface,&present);
        out << ";qf" << i << "{count=" << family.queueCount
            << ",flags=0x" << std::hex << family.queueFlags << std::dec
            << ",timestampBits=" << family.timestampValidBits
            << ",present=" << (present?"yes":"no") << "}";
    }
    out << ";dedicatedPhysicalGpuGroupControl="
        << (armScheduling?"arm_extension_exposed_architecture_unverified":"not_exposed_by_known_vulkan_extensions");
    return out.str();
}

// Core Vulkan timestamps from different queues/submissions are not generally comparable.
// The calibrated-timestamps device extension makes VK_TIME_DOMAIN_DEVICE monotonic across
// submissions on the logical device, allowing exact interval intersection for queues 0 and 1.
bool timestampIntervalsOverlapTicks(uint64_t aStart,uint64_t aEnd,uint64_t bStart,uint64_t bEnd,
    uint32_t validBits,uint64_t* overlapTicks) {
    if(!overlapTicks || validBits==0 || validBits>64) return false;
    const uint64_t mask=validBits==64?UINT64_MAX:((uint64_t(1)<<validBits)-1u);
    const uint64_t aDuration=(aEnd-aStart)&mask;
    const uint64_t bDuration=(bEnd-bStart)&mask;
    int64_t bStartOffset=0;
    if(validBits<64) {
        const uint64_t modulus=uint64_t(1)<<validBits;
        const uint64_t forward=(bStart-aStart)&mask;
        bStartOffset=forward<=modulus/2
            ? static_cast<int64_t>(forward)
            : -static_cast<int64_t>(modulus-forward);
    } else {
        const uint64_t forward=bStart-aStart;
        if(forward<=static_cast<uint64_t>(INT64_MAX)) {
            bStartOffset=static_cast<int64_t>(forward);
        } else {
            const uint64_t magnitude=(~forward)+1u;
            if(magnitude>static_cast<uint64_t>(INT64_MAX)) return false;
            bStartOffset=-static_cast<int64_t>(magnitude);
        }
    }
    if(aDuration>static_cast<uint64_t>(INT64_MAX) || bDuration>static_cast<uint64_t>(INT64_MAX)) return false;
    // Intersect B with A=[0,aDuration] without signed addition: this remains
    // well-defined on 32-bit ARM, where the compiler does not support __int128.
    if(bStartOffset>=0) {
        const uint64_t start=static_cast<uint64_t>(bStartOffset);
        *overlapTicks=start>=aDuration?0u:std::min(bDuration,aDuration-start);
    } else {
        const uint64_t magnitude=static_cast<uint64_t>(-bStartOffset);
        *overlapTicks=magnitude>=bDuration?0u:std::min(aDuration,bDuration-magnitude);
    }
    return true;
}

bool ensureBuffer(Runtime* r,Buffer* b,VkDeviceSize needed,VkBufferUsageFlags extraUsage=0,std::string* errorOut=nullptr);
bool flush(Runtime* r,Buffer& b,std::string* errorOut=nullptr);

void destroyPresentationFrameResources(Runtime* r) {
    if(!r || !r->device) return;
    if(r->presentationPipeline) {
        vkDestroyPipeline(r->device,r->presentationPipeline,nullptr);
        r->presentationPipeline=VK_NULL_HANDLE;
    }
    for(auto& frame:r->presentationFrames) {
        if(frame.framebuffer) vkDestroyFramebuffer(r->device,frame.framebuffer,nullptr);
        if(frame.view) vkDestroyImageView(r->device,frame.view,nullptr);
        if(frame.renderFinished) vkDestroySemaphore(r->device,frame.renderFinished,nullptr);
    }
    if(r->presentationCommandPool) {
        std::vector<VkCommandBuffer> commands;
        for(const auto& frame:r->presentationFrames) if(frame.command) commands.push_back(frame.command);
        if(!commands.empty()) vkFreeCommandBuffers(r->device,r->presentationCommandPool,
            static_cast<uint32_t>(commands.size()),commands.data());
        vkDestroyCommandPool(r->device,r->presentationCommandPool,nullptr);
        r->presentationCommandPool=VK_NULL_HANDLE;
    }
    if(r->presentationImageAvailable) {
        vkDestroySemaphore(r->device,r->presentationImageAvailable,nullptr);
        r->presentationImageAvailable=VK_NULL_HANDLE;
    }
    if(r->presentationFence) {
        vkDestroyFence(r->device,r->presentationFence,nullptr);
        r->presentationFence=VK_NULL_HANDLE;
    }
    if(r->presentationTimestampPool) {
        vkDestroyQueryPool(r->device,r->presentationTimestampPool,nullptr);
        r->presentationTimestampPool=VK_NULL_HANDLE;
    }
    r->presentationTimestampPending=false;
    r->lastPresentationGpuIntervalMs=-1.0;
    if(r->presentationRenderPass) {
        vkDestroyRenderPass(r->device,r->presentationRenderPass,nullptr);
        r->presentationRenderPass=VK_NULL_HANDLE;
    }
    r->presentationFrames.clear();
}

bool createPresentationGraphicsPipeline(Runtime* r) {
    if(!r->presentationVertexShader) {
        VkShaderModuleCreateInfo shaderInfo{VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO};
        shaderInfo.codeSize=sizeof(dronegcs::vulkan::VulkanVideoVertexSpirv);
        shaderInfo.pCode=dronegcs::vulkan::VulkanVideoVertexSpirv;
        VkResult vr=vkCreateShaderModule(r->device,&shaderInfo,nullptr,&r->presentationVertexShader);
        if(vr!=VK_SUCCESS){r->error=vkError("vkCreateShaderModule(video vertex)",vr);return false;}
        shaderInfo.codeSize=sizeof(dronegcs::vulkan::VulkanVideoFragmentSpirv);
        shaderInfo.pCode=dronegcs::vulkan::VulkanVideoFragmentSpirv;
        vr=vkCreateShaderModule(r->device,&shaderInfo,nullptr,&r->presentationFragmentShader);
        if(vr!=VK_SUCCESS){r->error=vkError("vkCreateShaderModule(video fragment)",vr);return false;}
    }
    if(!r->presentationDescriptorLayout) {
        VkDescriptorSetLayoutBinding binding{};
        binding.binding=0; binding.descriptorType=VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
        binding.descriptorCount=1; binding.stageFlags=VK_SHADER_STAGE_FRAGMENT_BIT;
        VkDescriptorSetLayoutCreateInfo layoutInfo{VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO};
        layoutInfo.bindingCount=1; layoutInfo.pBindings=&binding;
        VkResult vr=vkCreateDescriptorSetLayout(r->device,&layoutInfo,nullptr,&r->presentationDescriptorLayout);
        if(vr!=VK_SUCCESS){r->error=vkError("vkCreateDescriptorSetLayout(video)",vr);return false;}
        VkPushConstantRange push{}; push.stageFlags=VK_SHADER_STAGE_FRAGMENT_BIT; push.offset=0; push.size=sizeof(PresentationParams);
        VkPipelineLayoutCreateInfo pipelineLayoutInfo{VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO};
        pipelineLayoutInfo.setLayoutCount=1; pipelineLayoutInfo.pSetLayouts=&r->presentationDescriptorLayout;
        pipelineLayoutInfo.pushConstantRangeCount=1; pipelineLayoutInfo.pPushConstantRanges=&push;
        vr=vkCreatePipelineLayout(r->device,&pipelineLayoutInfo,nullptr,&r->presentationPipelineLayout);
        if(vr!=VK_SUCCESS){r->error=vkError("vkCreatePipelineLayout(video)",vr);return false;}
        VkDescriptorPoolSize poolSize{VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,1};
        VkDescriptorPoolCreateInfo poolInfo{VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO};
        poolInfo.maxSets=1; poolInfo.poolSizeCount=1; poolInfo.pPoolSizes=&poolSize;
        vr=vkCreateDescriptorPool(r->device,&poolInfo,nullptr,&r->presentationDescriptorPool);
        if(vr!=VK_SUCCESS){r->error=vkError("vkCreateDescriptorPool(video)",vr);return false;}
        VkDescriptorSetAllocateInfo setInfo{VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO};
        setInfo.descriptorPool=r->presentationDescriptorPool; setInfo.descriptorSetCount=1;
        setInfo.pSetLayouts=&r->presentationDescriptorLayout;
        vr=vkAllocateDescriptorSets(r->device,&setInfo,&r->presentationDescriptorSet);
        if(vr!=VK_SUCCESS){r->error=vkError("vkAllocateDescriptorSets(video)",vr);return false;}
        if(!ensureBuffer(r,&r->presentationSource,4,0))return false;
        std::memset(r->presentationSource.mapped,0,4);
        if(!flush(r,r->presentationSource))return false;
        VkDescriptorBufferInfo bufferInfo{r->presentationSource.handle,0,r->presentationSource.size};
        VkWriteDescriptorSet write{VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET};
        write.dstSet=r->presentationDescriptorSet; write.dstBinding=0; write.descriptorCount=1;
        write.descriptorType=VK_DESCRIPTOR_TYPE_STORAGE_BUFFER; write.pBufferInfo=&bufferInfo;
        vkUpdateDescriptorSets(r->device,1,&write,0,nullptr);
    }
    if(r->presentationPipeline) vkDestroyPipeline(r->device,r->presentationPipeline,nullptr);
    VkPipelineShaderStageCreateInfo stages[2]{};
    stages[0].sType=VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO;
    stages[0].stage=VK_SHADER_STAGE_VERTEX_BIT; stages[0].module=r->presentationVertexShader; stages[0].pName="main";
    stages[1].sType=VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO;
    stages[1].stage=VK_SHADER_STAGE_FRAGMENT_BIT; stages[1].module=r->presentationFragmentShader; stages[1].pName="main";
    VkPipelineVertexInputStateCreateInfo vertexInput{VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO};
    VkPipelineInputAssemblyStateCreateInfo assembly{VK_STRUCTURE_TYPE_PIPELINE_INPUT_ASSEMBLY_STATE_CREATE_INFO};
    assembly.topology=VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST;
    VkPipelineViewportStateCreateInfo viewport{VK_STRUCTURE_TYPE_PIPELINE_VIEWPORT_STATE_CREATE_INFO};
    viewport.viewportCount=1; viewport.scissorCount=1;
    VkDynamicState dynamicStates[]={VK_DYNAMIC_STATE_VIEWPORT,VK_DYNAMIC_STATE_SCISSOR};
    VkPipelineDynamicStateCreateInfo dynamic{VK_STRUCTURE_TYPE_PIPELINE_DYNAMIC_STATE_CREATE_INFO};
    dynamic.dynamicStateCount=2; dynamic.pDynamicStates=dynamicStates;
    VkPipelineRasterizationStateCreateInfo raster{VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_STATE_CREATE_INFO};
    raster.polygonMode=VK_POLYGON_MODE_FILL; raster.cullMode=VK_CULL_MODE_NONE;
    raster.frontFace=VK_FRONT_FACE_COUNTER_CLOCKWISE; raster.lineWidth=1.0f;
    VkPipelineMultisampleStateCreateInfo multisample{VK_STRUCTURE_TYPE_PIPELINE_MULTISAMPLE_STATE_CREATE_INFO};
    multisample.rasterizationSamples=VK_SAMPLE_COUNT_1_BIT;
    VkPipelineColorBlendAttachmentState blendAttachment{};
    blendAttachment.colorWriteMask=VK_COLOR_COMPONENT_R_BIT|VK_COLOR_COMPONENT_G_BIT|VK_COLOR_COMPONENT_B_BIT|VK_COLOR_COMPONENT_A_BIT;
    VkPipelineColorBlendStateCreateInfo blend{VK_STRUCTURE_TYPE_PIPELINE_COLOR_BLEND_STATE_CREATE_INFO};
    blend.attachmentCount=1; blend.pAttachments=&blendAttachment;
    VkGraphicsPipelineCreateInfo pipelineInfo{VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO};
    pipelineInfo.stageCount=2; pipelineInfo.pStages=stages; pipelineInfo.pVertexInputState=&vertexInput;
    pipelineInfo.pInputAssemblyState=&assembly; pipelineInfo.pViewportState=&viewport;
    pipelineInfo.pRasterizationState=&raster; pipelineInfo.pMultisampleState=&multisample;
    pipelineInfo.pColorBlendState=&blend; pipelineInfo.pDynamicState=&dynamic;
    pipelineInfo.layout=r->presentationPipelineLayout; pipelineInfo.renderPass=r->presentationRenderPass;
    pipelineInfo.subpass=0;
    VkResult vr=vkCreateGraphicsPipelines(r->device,VK_NULL_HANDLE,1,&pipelineInfo,nullptr,&r->presentationPipeline);
    if(vr!=VK_SUCCESS){r->error=vkError("vkCreateGraphicsPipelines(video)",vr);return false;}
    return true;
}

bool createPresentationFrameResources(Runtime* r) {
    if(!r || !r->device || r->presentationImages.empty() ||
       r->presentationFormat==VK_FORMAT_UNDEFINED ||
       r->presentationExtent.width==0 || r->presentationExtent.height==0) {
        if(r) r->error="Cannot create presentation resources without a valid swapchain";
        return false;
    }
    destroyPresentationFrameResources(r);
    VkCommandPoolCreateInfo poolInfo{VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO};
    poolInfo.flags=VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT;
    poolInfo.queueFamilyIndex=r->presentationQueueFamily;
    VkResult vr=vkCreateCommandPool(r->device,&poolInfo,nullptr,&r->presentationCommandPool);
    if(vr!=VK_SUCCESS) { r->error=vkError("vkCreateCommandPool(presentation)",vr); return false; }

    VkAttachmentDescription attachment{};
    attachment.format=r->presentationFormat;
    attachment.samples=VK_SAMPLE_COUNT_1_BIT;
    attachment.loadOp=VK_ATTACHMENT_LOAD_OP_CLEAR;
    attachment.storeOp=VK_ATTACHMENT_STORE_OP_STORE;
    attachment.stencilLoadOp=VK_ATTACHMENT_LOAD_OP_DONT_CARE;
    attachment.stencilStoreOp=VK_ATTACHMENT_STORE_OP_DONT_CARE;
    attachment.initialLayout=VK_IMAGE_LAYOUT_UNDEFINED;
    attachment.finalLayout=VK_IMAGE_LAYOUT_PRESENT_SRC_KHR;
    VkAttachmentReference colorReference{};
    colorReference.attachment=0;
    colorReference.layout=VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL;
    VkSubpassDescription subpass{};
    subpass.pipelineBindPoint=VK_PIPELINE_BIND_POINT_GRAPHICS;
    subpass.colorAttachmentCount=1;
    subpass.pColorAttachments=&colorReference;
    VkSubpassDependency dependency{};
    dependency.srcSubpass=VK_SUBPASS_EXTERNAL;
    dependency.dstSubpass=0;
    dependency.srcStageMask=VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT;
    dependency.dstStageMask=VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT;
    dependency.dstAccessMask=VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT;
    VkRenderPassCreateInfo renderPassInfo{VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO};
    renderPassInfo.attachmentCount=1;
    renderPassInfo.pAttachments=&attachment;
    renderPassInfo.subpassCount=1;
    renderPassInfo.pSubpasses=&subpass;
    renderPassInfo.dependencyCount=1;
    renderPassInfo.pDependencies=&dependency;
    vr=vkCreateRenderPass(r->device,&renderPassInfo,nullptr,&r->presentationRenderPass);
    if(vr!=VK_SUCCESS) {
        r->error=vkError("vkCreateRenderPass(presentation)",vr);
        destroyPresentationFrameResources(r);
        return false;
    }
    if(!createPresentationGraphicsPipeline(r)) {
        destroyPresentationFrameResources(r);
        return false;
    }

    VkSemaphoreCreateInfo semaphoreInfo{VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO};
    vr=vkCreateSemaphore(r->device,&semaphoreInfo,nullptr,&r->presentationImageAvailable);
    if(vr!=VK_SUCCESS) {
        r->error=vkError("vkCreateSemaphore(presentation acquire)",vr);
        destroyPresentationFrameResources(r);
        return false;
    }
    VkFenceCreateInfo fenceInfo{VK_STRUCTURE_TYPE_FENCE_CREATE_INFO};
    fenceInfo.flags=VK_FENCE_CREATE_SIGNALED_BIT;
    vr=vkCreateFence(r->device,&fenceInfo,nullptr,&r->presentationFence);
    if(vr!=VK_SUCCESS) {
        r->error=vkError("vkCreateFence(presentation)",vr);
        destroyPresentationFrameResources(r);
        return false;
    }
    VkQueryPoolCreateInfo presentQueryInfo{VK_STRUCTURE_TYPE_QUERY_POOL_CREATE_INFO};
    presentQueryInfo.queryType=VK_QUERY_TYPE_TIMESTAMP;
    presentQueryInfo.queryCount=2;
    vr=vkCreateQueryPool(r->device,&presentQueryInfo,nullptr,&r->presentationTimestampPool);
    if(vr!=VK_SUCCESS) {
        r->error=vkError("vkCreateQueryPool(presentation timestamps)",vr);
        destroyPresentationFrameResources(r);
        return false;
    }

    const uint32_t imageCount=static_cast<uint32_t>(r->presentationImages.size());
    std::vector<VkCommandBuffer> commands(imageCount,VK_NULL_HANDLE);
    VkCommandBufferAllocateInfo commandInfo{VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO};
    commandInfo.commandPool=r->presentationCommandPool;
    commandInfo.level=VK_COMMAND_BUFFER_LEVEL_PRIMARY;
    commandInfo.commandBufferCount=imageCount;
    vr=vkAllocateCommandBuffers(r->device,&commandInfo,commands.data());
    if(vr!=VK_SUCCESS) {
        r->error=vkError("vkAllocateCommandBuffers(presentation)",vr);
        destroyPresentationFrameResources(r);
        return false;
    }
    r->presentationFrames.resize(imageCount);
    for(uint32_t i=0;i<imageCount;i++) {
        auto& frame=r->presentationFrames[i];
        frame.command=commands[i];
        VkImageViewCreateInfo viewInfo{VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO};
        viewInfo.image=r->presentationImages[i];
        viewInfo.viewType=VK_IMAGE_VIEW_TYPE_2D;
        viewInfo.format=r->presentationFormat;
        viewInfo.components={VK_COMPONENT_SWIZZLE_IDENTITY,VK_COMPONENT_SWIZZLE_IDENTITY,
                             VK_COMPONENT_SWIZZLE_IDENTITY,VK_COMPONENT_SWIZZLE_IDENTITY};
        viewInfo.subresourceRange.aspectMask=VK_IMAGE_ASPECT_COLOR_BIT;
        viewInfo.subresourceRange.baseMipLevel=0;
        viewInfo.subresourceRange.levelCount=1;
        viewInfo.subresourceRange.baseArrayLayer=0;
        viewInfo.subresourceRange.layerCount=1;
        vr=vkCreateImageView(r->device,&viewInfo,nullptr,&frame.view);
        if(vr!=VK_SUCCESS) {
            r->error=vkError("vkCreateImageView(presentation)",vr);
            destroyPresentationFrameResources(r);
            return false;
        }
        VkFramebufferCreateInfo framebufferInfo{VK_STRUCTURE_TYPE_FRAMEBUFFER_CREATE_INFO};
        framebufferInfo.renderPass=r->presentationRenderPass;
        framebufferInfo.attachmentCount=1;
        framebufferInfo.pAttachments=&frame.view;
        framebufferInfo.width=r->presentationExtent.width;
        framebufferInfo.height=r->presentationExtent.height;
        framebufferInfo.layers=1;
        vr=vkCreateFramebuffer(r->device,&framebufferInfo,nullptr,&frame.framebuffer);
        if(vr!=VK_SUCCESS) {
            r->error=vkError("vkCreateFramebuffer(presentation)",vr);
            destroyPresentationFrameResources(r);
            return false;
        }
        vr=vkCreateSemaphore(r->device,&semaphoreInfo,nullptr,&frame.renderFinished);
        if(vr!=VK_SUCCESS) {
            r->error=vkError("vkCreateSemaphore(presentation render-finished)",vr);
            destroyPresentationFrameResources(r);
            return false;
        }
    }
    r->error.clear();
    return true;
}

void invalidatePresentationSwapchain(Runtime* r) {
    if(!r || !r->device) return;
    QueueSubmitLocks queueLocks(r);
    vkDeviceWaitIdle(r->device);
    destroyPresentationFrameResources(r);
    if(r->presentationSwapchain) {
        vkDestroySwapchainKHR(r->device,r->presentationSwapchain,nullptr);
        r->presentationSwapchain=VK_NULL_HANDLE;
    }
    r->presentationImages.clear();
    r->presentationFormat=VK_FORMAT_UNDEFINED;
    r->presentationExtent={};
}

void destroyPresentation(Runtime* r) {
    QueueSubmitLocks queueLocks(r);
    if(r->device) vkDeviceWaitIdle(r->device);
    destroyPresentationFrameResources(r);
    if(r->presentationSwapchain && r->device) {
        vkDestroySwapchainKHR(r->device,r->presentationSwapchain,nullptr);
        r->presentationSwapchain=VK_NULL_HANDLE;
        r->presentationImages.clear();
    }
    if(r->presentationSurface && r->instance) {
        vkDestroySurfaceKHR(r->instance,r->presentationSurface,nullptr);
        r->presentationSurface=VK_NULL_HANDLE;
    }
    if(r->presentationWindow) {
        ANativeWindow_release(r->presentationWindow);
        r->presentationWindow=nullptr;
    }
    r->presentationFormat=VK_FORMAT_UNDEFINED;
    r->presentationExtent={};
    r->presentationQueueFamily=UINT32_MAX;
    r->presentationQueueIndex=UINT32_MAX;
    r->presentationQueue=VK_NULL_HANDLE;
    r->presentationTimestampValidBits=0;
    r->presentationRequestedWidth=0;
    r->presentationRequestedHeight=0;
}

bool createPresentationSwapchain(Runtime* r,uint32_t requestedWidth,uint32_t requestedHeight) {
    if(!r->presentationSurface || !r->device) {
        r->error="Presentation surface or Vulkan device is missing";
        return false;
    }
    VkResult vr=VK_SUCCESS;
    bool foundPresentQueue=false;
    for(const auto& candidate:r->presentationQueueCandidates) {
        VkBool32 supported=VK_FALSE;
        vr=vkGetPhysicalDeviceSurfaceSupportKHR(r->physical,candidate.family,r->presentationSurface,&supported);
        if(vr!=VK_SUCCESS) {
            r->error=vkError("vkGetPhysicalDeviceSurfaceSupportKHR",vr);
            return false;
        }
        if(supported) {
            r->presentationQueue=candidate.queue;
            r->presentationQueueFamily=candidate.family;
            r->presentationQueueIndex=candidate.index;
            uint32_t timestampFamilyCount=0;
            vkGetPhysicalDeviceQueueFamilyProperties(r->physical,&timestampFamilyCount,nullptr);
            std::vector<VkQueueFamilyProperties> timestampFamilies(timestampFamilyCount);
            vkGetPhysicalDeviceQueueFamilyProperties(r->physical,&timestampFamilyCount,timestampFamilies.data());
            if(candidate.family<timestampFamilies.size())
                r->presentationTimestampValidBits=timestampFamilies[candidate.family].timestampValidBits;
            foundPresentQueue=true;
            break; // prefer a queue independent from GMC before the queue-0 presentation fallback
        }
    }
    if(!foundPresentQueue) {
        r->error="Selected Vulkan device has no requested GRAPHICS queue family that can present to this Android Surface";
        return false;
    }
    VkSurfaceCapabilitiesKHR capabilities{};
    vr=vkGetPhysicalDeviceSurfaceCapabilitiesKHR(r->physical,r->presentationSurface,&capabilities);
    if(vr!=VK_SUCCESS) { r->error=vkError("vkGetPhysicalDeviceSurfaceCapabilitiesKHR",vr); return false; }
    if(!(capabilities.supportedUsageFlags&VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT)) {
        r->error="Android Surface swapchain does not support COLOR_ATTACHMENT usage";
        return false;
    }
    uint32_t formatCount=0;
    vr=vkGetPhysicalDeviceSurfaceFormatsKHR(r->physical,r->presentationSurface,&formatCount,nullptr);
    if(vr!=VK_SUCCESS || formatCount==0) {
        r->error=vr==VK_SUCCESS ? "Android Surface exposes no swapchain formats"
                                : vkError("vkGetPhysicalDeviceSurfaceFormatsKHR",vr);
        return false;
    }
    std::vector<VkSurfaceFormatKHR> formats(formatCount);
    vr=vkGetPhysicalDeviceSurfaceFormatsKHR(r->physical,r->presentationSurface,&formatCount,formats.data());
    if(vr!=VK_SUCCESS) { r->error=vkError("vkGetPhysicalDeviceSurfaceFormatsKHR(list)",vr); return false; }
    VkSurfaceFormatKHR selected=formats.front();
    if(formats.size()==1 && formats.front().format==VK_FORMAT_UNDEFINED) {
        selected={VK_FORMAT_B8G8R8A8_UNORM,VK_COLOR_SPACE_SRGB_NONLINEAR_KHR};
    } else {
        for(const auto& candidate:formats) {
            if(candidate.format==VK_FORMAT_B8G8R8A8_UNORM &&
               candidate.colorSpace==VK_COLOR_SPACE_SRGB_NONLINEAR_KHR) { selected=candidate; break; }
            if(candidate.format==VK_FORMAT_R8G8B8A8_UNORM &&
               candidate.colorSpace==VK_COLOR_SPACE_SRGB_NONLINEAR_KHR) selected=candidate;
        }
    }
    VkExtent2D extent=capabilities.currentExtent;
    if(extent.width==UINT32_MAX) {
        const uint32_t width=requestedWidth ? requestedWidth :
            static_cast<uint32_t>(std::max(1,ANativeWindow_getWidth(r->presentationWindow)));
        const uint32_t height=requestedHeight ? requestedHeight :
            static_cast<uint32_t>(std::max(1,ANativeWindow_getHeight(r->presentationWindow)));
        extent.width=std::clamp(width,capabilities.minImageExtent.width,capabilities.maxImageExtent.width);
        extent.height=std::clamp(height,capabilities.minImageExtent.height,capabilities.maxImageExtent.height);
    }
    if(extent.width==0 || extent.height==0) {
        r->error="Android Surface has zero drawable extent";
        return false;
    }
    uint32_t imageCount=capabilities.minImageCount+1;
    if(capabilities.maxImageCount>0) imageCount=std::min(imageCount,capabilities.maxImageCount);
    VkCompositeAlphaFlagBitsKHR composite=VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR;
    if(!(capabilities.supportedCompositeAlpha&composite)) {
        const VkCompositeAlphaFlagBitsKHR choices[]={
            VK_COMPOSITE_ALPHA_PRE_MULTIPLIED_BIT_KHR,
            VK_COMPOSITE_ALPHA_POST_MULTIPLIED_BIT_KHR,
            VK_COMPOSITE_ALPHA_INHERIT_BIT_KHR
        };
        bool found=false;
        for(auto choice:choices) if(capabilities.supportedCompositeAlpha&choice) {
            composite=choice; found=true; break;
        }
        if(!found) { r->error="Android Surface exposes no supported composite-alpha mode"; return false; }
    }
    // Keep swapchain images in the surface's displayed orientation. Let the
    // Android presentation engine apply currentTransform; the video shader
    // must rotate only by the source's own metadata. Mixing currentTransform
    // into source UVs rotates a landscape frame into portrait before CENTER_CROP.
    if((capabilities.supportedTransforms & VK_SURFACE_TRANSFORM_IDENTITY_BIT_KHR)==0) {
        r->error="Android Surface does not support identity preTransform; refusing ambiguous video orientation";
        return false;
    }
    VkSwapchainCreateInfoKHR ci{VK_STRUCTURE_TYPE_SWAPCHAIN_CREATE_INFO_KHR};
    ci.surface=r->presentationSurface;
    ci.minImageCount=imageCount;
    ci.imageFormat=selected.format;
    ci.imageColorSpace=selected.colorSpace;
    ci.imageExtent=extent;
    ci.imageArrayLayers=1;
    ci.imageUsage=VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT;
    ci.imageSharingMode=VK_SHARING_MODE_EXCLUSIVE;
    ci.preTransform=VK_SURFACE_TRANSFORM_IDENTITY_BIT_KHR;
    ci.compositeAlpha=composite;
    ci.presentMode=VK_PRESENT_MODE_FIFO_KHR;
    ci.clipped=VK_TRUE;
    ci.oldSwapchain=r->presentationSwapchain;
    VkSwapchainKHR replacement=VK_NULL_HANDLE;
    vr=vkCreateSwapchainKHR(r->device,&ci,nullptr,&replacement);
    if(vr!=VK_SUCCESS) { r->error=vkError("vkCreateSwapchainKHR",vr); return false; }
    uint32_t actualCount=0;
    vr=vkGetSwapchainImagesKHR(r->device,replacement,&actualCount,nullptr);
    if(vr!=VK_SUCCESS || actualCount==0) {
        vkDestroySwapchainKHR(r->device,replacement,nullptr);
        r->error=vr==VK_SUCCESS ? "Created swapchain contains no images"
                                : vkError("vkGetSwapchainImagesKHR",vr);
        return false;
    }
    std::vector<VkImage> images(actualCount);
    vr=vkGetSwapchainImagesKHR(r->device,replacement,&actualCount,images.data());
    if(vr!=VK_SUCCESS) {
        vkDestroySwapchainKHR(r->device,replacement,nullptr);
        r->error=vkError("vkGetSwapchainImagesKHR(list)",vr);
        return false;
    }
    QueueSubmitLocks queueLocks(r);
    if(r->device) vkDeviceWaitIdle(r->device);
    destroyPresentationFrameResources(r);
    if(r->presentationSwapchain) vkDestroySwapchainKHR(r->device,r->presentationSwapchain,nullptr);
    r->presentationSwapchain=replacement;
    r->presentationImages=std::move(images);
    r->presentationFormat=selected.format;
    r->presentationExtent=extent;
    r->presentationCurrentTransform=capabilities.currentTransform;
    if(!createPresentationFrameResources(r)) {
        const std::string failure=r->error;
        queueLocks.unlock();
        invalidatePresentationSwapchain(r);
        r->error=failure;
        return false;
    }
    r->error.clear();
    return true;
}

bool recreatePresentationSurface(Runtime* r) {
    if(!r || !r->instance || !r->device || !r->presentationWindow) {
        if(r) r->error="Cannot recreate Android Surface without the retained window and Vulkan device";
        return false;
    }
    {
    QueueSubmitLocks queueLocks(r);
        vkDeviceWaitIdle(r->device);
        destroyPresentationFrameResources(r);
    if(r->presentationSwapchain) {
        vkDestroySwapchainKHR(r->device,r->presentationSwapchain,nullptr);
        r->presentationSwapchain=VK_NULL_HANDLE;
    }
    r->presentationImages.clear();
    r->presentationFormat=VK_FORMAT_UNDEFINED;
    r->presentationExtent={};
    if(r->presentationSurface) {
        vkDestroySurfaceKHR(r->instance,r->presentationSurface,nullptr);
        r->presentationSurface=VK_NULL_HANDLE;
    }
    }
    VkAndroidSurfaceCreateInfoKHR surfaceInfo{VK_STRUCTURE_TYPE_ANDROID_SURFACE_CREATE_INFO_KHR};
    surfaceInfo.window=r->presentationWindow;
    VkResult vr=vkCreateAndroidSurfaceKHR(r->instance,&surfaceInfo,nullptr,&r->presentationSurface);
    if(vr!=VK_SUCCESS) {
        r->error=vkError("vkCreateAndroidSurfaceKHR(recovery)",vr);
        return false;
    }
    if(!createPresentationSwapchain(r,r->presentationRequestedWidth,r->presentationRequestedHeight)) {
        const std::string failure=r->error;
        if(r->presentationSurface) {
            vkDestroySurfaceKHR(r->instance,r->presentationSurface,nullptr);
            r->presentationSurface=VK_NULL_HANDLE;
        }
        r->error="Surface recreation failed: "+failure;
        return false;
    }
    r->error.clear();
    return true;
}

bool createBuffer(Runtime* r,Buffer* b,VkDeviceSize size,VkBufferUsageFlags extraUsage=0,std::string* errorOut=nullptr) {
    std::string& error=errorOut?*errorOut:r->error;
    VkBufferCreateInfo bi{VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO};
    bi.size=size; bi.usage=VK_BUFFER_USAGE_STORAGE_BUFFER_BIT|extraUsage;
    const uint32_t sharingFamilies[2]={r->queueFamily,r->isolatedPreprocessQueueFamily};
    if(r->isolatedPreprocessQueue && r->isolatedPreprocessQueueFamily!=UINT32_MAX) {
        bi.sharingMode=VK_SHARING_MODE_CONCURRENT;
        bi.queueFamilyIndexCount=2;
        bi.pQueueFamilyIndices=sharingFamilies;
    } else {
        bi.sharingMode=VK_SHARING_MODE_EXCLUSIVE;
    }
    VkResult vr=vkCreateBuffer(r->device,&bi,nullptr,&b->handle);
    if(vr!=VK_SUCCESS){error=vkError("vkCreateBuffer",vr);return false;}
    VkMemoryRequirements req{}; vkGetBufferMemoryRequirements(r->device,b->handle,&req);
    uint32_t selected=UINT32_MAX; int best=-1;
    for(uint32_t i=0;i<r->memory.memoryTypeCount;i++){
        if(!(req.memoryTypeBits&(1u<<i))) continue;
        auto f=r->memory.memoryTypes[i].propertyFlags;
        if(!(f&VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT)) continue;
        int score=(f&VK_MEMORY_PROPERTY_HOST_COHERENT_BIT?100:0)+(f&VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT?10:0);
        if(score>best){best=score;selected=i;}
    }
    if(selected==UINT32_MAX){error="No host-visible Vulkan memory type";return false;}
    VkMemoryAllocateInfo ai{VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO};
    ai.allocationSize=req.size; ai.memoryTypeIndex=selected;
    vr=vkAllocateMemory(r->device,&ai,nullptr,&b->memory);
    if(vr!=VK_SUCCESS){error=vkError("vkAllocateMemory",vr);return false;}
    b->allocation=req.size; b->size=size;
    auto flags=r->memory.memoryTypes[selected].propertyFlags;
    b->coherent=(flags&VK_MEMORY_PROPERTY_HOST_COHERENT_BIT)!=0;
    vr=vkBindBufferMemory(r->device,b->handle,b->memory,0);
    if(vr!=VK_SUCCESS){error=vkError("vkBindBufferMemory",vr);return false;}
    vr=vkMapMemory(r->device,b->memory,0,VK_WHOLE_SIZE,0,&b->mapped);
    if(vr!=VK_SUCCESS){error=vkError("vkMapMemory",vr);return false;}
    return true;
}
bool ensureBuffer(Runtime* r,Buffer* b,VkDeviceSize needed,VkBufferUsageFlags extraUsage,std::string* errorOut) {
    if(b->handle && b->size>=needed) return true;
    if(b->mapped && b->memory) vkUnmapMemory(r->device,b->memory);
    if(b->handle) vkDestroyBuffer(r->device,b->handle,nullptr);
    if(b->memory) vkFreeMemory(r->device,b->memory,nullptr);
    *b=Buffer{};
    VkDeviceSize capacity=(std::max<VkDeviceSize>(65536,needed)+3u)&~VkDeviceSize(3u);
    return createBuffer(r,b,capacity,extraUsage,errorOut);
}
void updateDescriptors(Runtime* r,VkDescriptorSet set,Buffer& input,Buffer& output) {
    VkDescriptorBufferInfo infos[2]={{input.handle,0,input.size},{output.handle,0,output.size}};
    VkWriteDescriptorSet writes[2]{};
    for(uint32_t i=0;i<2;i++){
        writes[i].sType=VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
        writes[i].dstSet=set; writes[i].dstBinding=i;
        writes[i].descriptorCount=1; writes[i].descriptorType=VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
        writes[i].pBufferInfo=&infos[i];
    }
    vkUpdateDescriptorSets(r->device,2,writes,0,nullptr);
}
bool createGmcComputeStage(
    Runtime* r,const uint32_t* code,size_t codeBytes,uint32_t bindingCount,uint32_t pushBytes,
    VkShaderModule* shader,VkDescriptorSetLayout* descriptorLayout,
    VkPipelineLayout* pipelineLayout,VkPipeline* pipeline) {
    VkShaderModuleCreateInfo si{VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO};
    si.codeSize=codeBytes; si.pCode=code;
    VkResult vr=vkCreateShaderModule(r->device,&si,nullptr,shader);
    if(vr!=VK_SUCCESS){r->gmcError=vkError("vkCreateShaderModule(GMC)",vr);return false;}
    VkDescriptorSetLayoutBinding bindings[8]{};
    for(uint32_t i=0;i<bindingCount;i++){
        bindings[i].binding=i; bindings[i].descriptorType=VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
        bindings[i].descriptorCount=1; bindings[i].stageFlags=VK_SHADER_STAGE_COMPUTE_BIT;
    }
    VkDescriptorSetLayoutCreateInfo dli{VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO};
    dli.bindingCount=bindingCount; dli.pBindings=bindings;
    vr=vkCreateDescriptorSetLayout(r->device,&dli,nullptr,descriptorLayout);
    if(vr!=VK_SUCCESS){r->gmcError=vkError("vkCreateDescriptorSetLayout(GMC)",vr);return false;}
    VkPushConstantRange range{}; range.stageFlags=VK_SHADER_STAGE_COMPUTE_BIT; range.offset=0; range.size=pushBytes;
    VkPipelineLayoutCreateInfo pli{VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO};
    pli.setLayoutCount=1; pli.pSetLayouts=descriptorLayout; pli.pushConstantRangeCount=1; pli.pPushConstantRanges=&range;
    vr=vkCreatePipelineLayout(r->device,&pli,nullptr,pipelineLayout);
    if(vr!=VK_SUCCESS){r->gmcError=vkError("vkCreatePipelineLayout(GMC)",vr);return false;}
    VkPipelineShaderStageCreateInfo stage{VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO};
    stage.stage=VK_SHADER_STAGE_COMPUTE_BIT; stage.module=*shader; stage.pName="main";
    VkComputePipelineCreateInfo cpi{VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO};
    cpi.stage=stage; cpi.layout=*pipelineLayout;
    vr=vkCreateComputePipelines(r->device,VK_NULL_HANDLE,1,&cpi,nullptr,pipeline);
    if(vr!=VK_SUCCESS){r->gmcError=vkError("vkCreateComputePipelines(GMC)",vr);return false;}
    return true;
}
bool init(Runtime* r) {
    uint32_t loaderApiVersion=VK_API_VERSION_1_0;
    auto enumerateInstanceVersion=reinterpret_cast<PFN_vkEnumerateInstanceVersion>(
        vkGetInstanceProcAddr(VK_NULL_HANDLE,"vkEnumerateInstanceVersion"));
    if(enumerateInstanceVersion) enumerateInstanceVersion(&loaderApiVersion);
    VkApplicationInfo app{VK_STRUCTURE_TYPE_APPLICATION_INFO};
    app.pApplicationName="DroneGCS Vulkan YUV";
    app.apiVersion=std::min(loaderApiVersion,VK_API_VERSION_1_1);
    r->apiVersion=app.apiVersion;
    // The runtime owns the Android-capable instance. When first initialization is
    // entered from nativeAttachPresentationSurface, its window is retained and a
    // VkSurfaceKHR is created before physical-device selection.
    if(!hasInstanceExtension(VK_KHR_SURFACE_EXTENSION_NAME) ||
       !hasInstanceExtension(VK_KHR_ANDROID_SURFACE_EXTENSION_NAME)) {
        r->error="Android Vulkan surface extensions unavailable";
        return false;
    }
    const char* baseInstanceExtensions[]={VK_KHR_SURFACE_EXTENSION_NAME,VK_KHR_ANDROID_SURFACE_EXTENSION_NAME};
    std::vector<const char*> enabledInstanceExtensions{baseInstanceExtensions[0],baseInstanceExtensions[1]};
    std::vector<const char*> enabledInstanceLayers;
    VkValidationFeatureEnableEXT syncValidationFeature=VK_VALIDATION_FEATURE_ENABLE_SYNCHRONIZATION_VALIDATION_EXT;
    VkValidationFeaturesEXT validationFeatures{VK_STRUCTURE_TYPE_VALIDATION_FEATURES_EXT};
    validationFeatures.enabledValidationFeatureCount=1;
    validationFeatures.pEnabledValidationFeatures=&syncValidationFeature;
    VkDebugUtilsMessengerCreateInfoEXT debugMessengerInfo{VK_STRUCTURE_TYPE_DEBUG_UTILS_MESSENGER_CREATE_INFO_EXT};
    debugMessengerInfo.messageSeverity=VK_DEBUG_UTILS_MESSAGE_SEVERITY_WARNING_BIT_EXT|VK_DEBUG_UTILS_MESSAGE_SEVERITY_ERROR_BIT_EXT;
    debugMessengerInfo.messageType=VK_DEBUG_UTILS_MESSAGE_TYPE_GENERAL_BIT_EXT|VK_DEBUG_UTILS_MESSAGE_TYPE_VALIDATION_BIT_EXT|VK_DEBUG_UTILS_MESSAGE_TYPE_PERFORMANCE_BIT_EXT;
    debugMessengerInfo.pfnUserCallback=onVulkanValidationMessage;
    debugMessengerInfo.pUserData=r;
    bool enableSyncValidation=false;
    if(gValidationRequested) {
        const bool layerAvailable=hasInstanceLayer("VK_LAYER_KHRONOS_validation");
        const bool debugUtilsAvailable=hasInstanceExtension(VK_EXT_DEBUG_UTILS_EXTENSION_NAME)||
            (layerAvailable&&hasLayerExtension("VK_LAYER_KHRONOS_validation",VK_EXT_DEBUG_UTILS_EXTENSION_NAME));
        const bool validationFeaturesAvailable=hasInstanceExtension(VK_EXT_VALIDATION_FEATURES_EXTENSION_NAME)||
            (layerAvailable&&hasLayerExtension("VK_LAYER_KHRONOS_validation",VK_EXT_VALIDATION_FEATURES_EXTENSION_NAME));
        if(!layerAvailable) r->validationStatus="REQUESTED_UNAVAILABLE | VK_LAYER_KHRONOS_validation not installed";
        else if(!debugUtilsAvailable) r->validationStatus="REQUESTED_UNAVAILABLE | VK_EXT_debug_utils not exposed";
        else if(!validationFeaturesAvailable) r->validationStatus="REQUESTED_UNAVAILABLE | VK_EXT_validation_features not exposed";
        else {
            enableSyncValidation=true;
            enabledInstanceLayers.push_back("VK_LAYER_KHRONOS_validation");
            enabledInstanceExtensions.push_back(VK_EXT_DEBUG_UTILS_EXTENSION_NAME);
            enabledInstanceExtensions.push_back(VK_EXT_VALIDATION_FEATURES_EXTENSION_NAME);
            validationFeatures.pNext=&debugMessengerInfo;
            r->validationStatus="REQUESTED | synchronization validation enabled at instance creation";
        }
    }
    VkInstanceCreateInfo ii{VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO};
    ii.pApplicationInfo=&app;
    ii.enabledExtensionCount=static_cast<uint32_t>(enabledInstanceExtensions.size());
    ii.ppEnabledExtensionNames=enabledInstanceExtensions.data();
    ii.enabledLayerCount=static_cast<uint32_t>(enabledInstanceLayers.size());
    ii.ppEnabledLayerNames=enabledInstanceLayers.empty()?nullptr:enabledInstanceLayers.data();
    ii.pNext=enableSyncValidation?&validationFeatures:nullptr;
    VkResult vr=vkCreateInstance(&ii,nullptr,&r->instance);
    if(vr!=VK_SUCCESS&&enableSyncValidation) {
        r->validationStatus="REQUESTED_CREATE_FAILED | validation instance creation failed; retrying without layer: "+vkError("vkCreateInstance(validation)",vr);
        ii.pNext=nullptr;ii.enabledLayerCount=0;ii.ppEnabledLayerNames=nullptr;
        ii.enabledExtensionCount=2;ii.ppEnabledExtensionNames=baseInstanceExtensions;
        vr=vkCreateInstance(&ii,nullptr,&r->instance);
        enableSyncValidation=false;
    }
    if(vr!=VK_SUCCESS){r->error=vkError("vkCreateInstance",vr);return false;}
    if(enableSyncValidation) {
        auto createMessenger=reinterpret_cast<PFN_vkCreateDebugUtilsMessengerEXT>(
            vkGetInstanceProcAddr(r->instance,"vkCreateDebugUtilsMessengerEXT"));
        if(createMessenger&&createMessenger(r->instance,&debugMessengerInfo,nullptr,&r->validationMessenger)==VK_SUCCESS)
            r->validationStatus="ACTIVE_SYNC | VK_LAYER_KHRONOS_validation + synchronization validation";
        else r->validationStatus="ACTIVE_SYNC | validation layer active; debug messenger unavailable";
    }
    // When the Android window is supplied on first initialization, create the
    // VkSurfaceKHR before selecting a physical device. Present support is a
    // property of the device + queue family + surface tuple, not of a GPU alone.
    if(r->presentationWindow) {
        VkAndroidSurfaceCreateInfoKHR surfaceInfo{VK_STRUCTURE_TYPE_ANDROID_SURFACE_CREATE_INFO_KHR};
        surfaceInfo.window=r->presentationWindow;
        vr=vkCreateAndroidSurfaceKHR(r->instance,&surfaceInfo,nullptr,&r->presentationSurface);
        if(vr!=VK_SUCCESS){r->error=vkError("vkCreateAndroidSurfaceKHR(initial selection)",vr);return false;}
        r->physicalDeviceSelectedWithSurface=true;
    }
    uint32_t count=0; vr=vkEnumeratePhysicalDevices(r->instance,&count,nullptr);
    if(vr!=VK_SUCCESS||!count){r->error="No Vulkan physical device";return false;}
    std::vector<VkPhysicalDevice> devices(count); vkEnumeratePhysicalDevices(r->instance,&count,devices.data());
    for(auto d:devices){
        if(!hasDeviceExtension(d,VK_KHR_SWAPCHAIN_EXTENSION_NAME)) continue;
        uint32_t qc=0; vkGetPhysicalDeviceQueueFamilyProperties(d,&qc,nullptr);
        std::vector<VkQueueFamilyProperties> q(qc); vkGetPhysicalDeviceQueueFamilyProperties(d,&qc,q.data());
        bool hasSurfacePresentGraphics=false;
        if(r->presentationSurface) {
            for(uint32_t i=0;i<qc;i++) {
                if(!q[i].queueCount || !(q[i].queueFlags&VK_QUEUE_GRAPHICS_BIT)) continue;
                VkBool32 supported=VK_FALSE;
                if(i==0 && vkGetPhysicalDeviceSurfaceSupportKHR(d,i,r->presentationSurface,&supported)==VK_SUCCESS && supported) {
                    hasSurfacePresentGraphics=true;
                    break;
                }
            }
            if(!hasSurfacePresentGraphics) continue;
        }
        // qf0/queue1 is Present and qf0/queue2 is GMC; qf1/queue0 is YOLO.
        // Keep the universal family at three queues so GMC has its own queue handle.
        if(qc==0 || q[0].queueCount<3 ||
           (q[0].queueFlags&VK_QUEUE_COMPUTE_BIT)==0 ||
           (q[0].queueFlags&VK_QUEUE_GRAPHICS_BIT)==0) continue;
        r->physical=d;
        r->queueFamily=0;
        r->queueFamilyAvailableCount=q[0].queueCount;
        r->queueCount=3u; // qf0/queue0 reserved; qf0/queue1 Present; qf0/queue2 GMC
        break;
    }
    if(!r->physical){
        r->error=r->presentationSurface
            ? "Vulkan queue-family contract failed: qf0 must expose three GRAPHICS+COMPUTE queues and qf1 must expose COMPUTE-only"
            : "Vulkan queue-family contract failed: qf0 must expose three GRAPHICS+COMPUTE queues and qf1 must expose COMPUTE-only";
        return false;
    }
    vkGetPhysicalDeviceMemoryProperties(r->physical,&r->memory);
    VkPhysicalDeviceProperties timestampDeviceProperties{};
    vkGetPhysicalDeviceProperties(r->physical,&timestampDeviceProperties);
    r->computeTimestampPeriodNs=timestampDeviceProperties.limits.timestampPeriod;
    uint32_t familyCount=0;
    vkGetPhysicalDeviceQueueFamilyProperties(r->physical,&familyCount,nullptr);
    std::vector<VkQueueFamilyProperties> familyProperties(familyCount);
    vkGetPhysicalDeviceQueueFamilyProperties(r->physical,&familyCount,familyProperties.data());
    if(r->queueFamily<familyProperties.size())r->computeTimestampValidBits=familyProperties[r->queueFamily].timestampValidBits;
    // YOLO uses qf1/queue0; Present uses qf0/queue1; GMC uses qf0/queue2.
    // QF0 is the HIGH-priority universal family; QF1 remains MEDIUM/default.
    // No queue-family fallback is permitted.
    r->isolatedPreprocessQueueFamily=UINT32_MAX;
    if(familyCount>1 && familyProperties[1].queueCount>0 &&
       (familyProperties[1].queueFlags&VK_QUEUE_COMPUTE_BIT) &&
       !(familyProperties[1].queueFlags&VK_QUEUE_GRAPHICS_BIT)) {
        r->isolatedPreprocessQueueFamily=1u;
    }
    if(r->isolatedPreprocessQueueFamily==UINT32_MAX || r->isolatedPreprocessQueueFamily>=familyProperties.size() ||
       familyProperties[0].queueCount<3 ||
       (familyProperties[0].queueFlags&VK_QUEUE_GRAPHICS_BIT)==0 ||
       (familyProperties[0].queueFlags&VK_QUEUE_COMPUTE_BIT)==0) {
        r->error="GPU queue topology unsupported: YOLO requires qf1/queue0; Present requires qf0/queue1; GMC requires qf0/queue2";
        return false;
    }
    r->queueFamily=0u; // GMC and Present share the universal graphics+compute family.
    r->isolatedPreprocessQueueFamily=1u; // YOLO remains on the compute-only family.
    r->queueIndex=2u;
    r->isolatedPreprocessQueueIndex=0u;
    r->queueFamilyAvailableCount=familyProperties[r->queueFamily].queueCount;
    r->queueCount=3u;
    r->isolatedPreprocessTimestampValidBits=familyProperties[r->isolatedPreprocessQueueFamily].timestampValidBits;
    r->computeTimestampValidBits=familyProperties[r->queueFamily].timestampValidBits;
    std::vector<uint32_t> requestedFamilies{r->queueFamily,r->isolatedPreprocessQueueFamily};
    std::vector<uint32_t> requestedCounts{3u,1u};
    std::vector<std::vector<float>> prioritiesByFamily;
    prioritiesByFamily.reserve(requestedFamilies.size());
    for(uint32_t requested:requestedCounts) prioritiesByFamily.emplace_back(requested,1.0f);
    VkQueueGlobalPriorityEXT gmcGlobalPriorityValue=VK_QUEUE_GLOBAL_PRIORITY_MEDIUM_EXT;
    bool gmcHighPrioritySupported=false;
    std::string gmcGlobalPriorityLabel;
    std::string globalPriorityError;
    if(!resolveGmcGlobalPriority(r->instance,r->physical,r->queueFamily,
                                 &gmcGlobalPriorityValue,&gmcHighPrioritySupported,
                                 &gmcGlobalPriorityLabel,&globalPriorityError)) {
        r->error="GMC global priority unavailable: "+globalPriorityError;
        return false;
    }
    VkDeviceQueueGlobalPriorityCreateInfoEXT gmcGlobalPriorityInfo{
        VK_STRUCTURE_TYPE_DEVICE_QUEUE_GLOBAL_PRIORITY_CREATE_INFO_EXT};
    gmcGlobalPriorityInfo.globalPriority=gmcGlobalPriorityValue;
    const bool gmcPriorityPNext=gmcGlobalPriorityValue!=VK_QUEUE_GLOBAL_PRIORITY_MEDIUM_EXT;
    r->gmcGlobalPriority=gmcGlobalPriorityLabel+"_REQUESTED";

    std::vector<VkDeviceQueueCreateInfo> queueCreateInfos;
    queueCreateInfos.reserve(requestedFamilies.size());
    for(size_t i=0;i<requestedFamilies.size();i++) {
        VkDeviceQueueCreateInfo queueInfo{VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO};
        queueInfo.queueFamilyIndex=requestedFamilies[i];
        queueInfo.queueCount=requestedCounts[i];
        queueInfo.pQueuePriorities=prioritiesByFamily[i].data();
        if(requestedFamilies[i]==r->queueFamily && gmcPriorityPNext) queueInfo.pNext=&gmcGlobalPriorityInfo;
        queueCreateInfos.push_back(queueInfo);
    }
    VkDeviceCreateInfo di{VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO};
    di.queueCreateInfoCount=static_cast<uint32_t>(queueCreateInfos.size());
    di.pQueueCreateInfos=queueCreateInfos.data();
    std::vector<const char*> deviceExtensions{VK_KHR_SWAPCHAIN_EXTENSION_NAME};
    // Enable the priority extensions only when both are advertised and the
    // HIGH queue-create request will actually be used.
    if(gmcPriorityPNext) {
        deviceExtensions.push_back("VK_EXT_global_priority");
        deviceExtensions.push_back("VK_EXT_global_priority_query");
    }
    // Optional diagnostics capability only: accelerated execution remains mandatory and
    // never changes backend/queue selection when cross-queue timestamp comparison is absent.
    if(r->apiVersion>=VK_API_VERSION_1_1 && timestampDeviceProperties.apiVersion>=VK_API_VERSION_1_1) {
        if(hasDeviceExtension(r->physical,"VK_EXT_calibrated_timestamps")) {
            deviceExtensions.push_back("VK_EXT_calibrated_timestamps");
            r->crossQueueTimestampsEnabled=true;
            r->crossQueueTimestampExtension="VK_EXT_calibrated_timestamps";
        } else if(hasDeviceExtension(r->physical,"VK_KHR_calibrated_timestamps")) {
            deviceExtensions.push_back("VK_KHR_calibrated_timestamps");
            r->crossQueueTimestampsEnabled=true;
            r->crossQueueTimestampExtension="VK_KHR_calibrated_timestamps";
        }
    }
    di.enabledExtensionCount=static_cast<uint32_t>(deviceExtensions.size());
    di.ppEnabledExtensionNames=deviceExtensions.data();
    vr=vkCreateDevice(r->physical,&di,nullptr,&r->device);
    // Some Android drivers advertise HIGH but reject it under device policy.
    // Retry device creation without the optional priority pNext so the shared
    // Vulkan device (and therefore video presentation) is not lost. The
    // diagnostic remains explicit: this is not reported as HIGH_APPLIED.
    if(vr==VK_ERROR_NOT_PERMITTED_EXT && gmcPriorityPNext) {
        for(auto& queueInfo:queueCreateInfos)
            if(queueInfo.queueFamilyIndex==r->queueFamily) queueInfo.pNext=nullptr;
        vr=vkCreateDevice(r->physical,&di,nullptr,&r->device);
        if(vr==VK_SUCCESS) r->gmcGlobalPriority="HIGH_REJECTED_MEDIUM_DEFAULT_APPLIED";
    }
    if(vr!=VK_SUCCESS) {
        r->gmcGlobalPriority="FAILED";
        r->error=vkError("vkCreateDevice(shared video/AI Vulkan device)",vr);
        return false;
    }
    if(gmcPriorityPNext && r->gmcGlobalPriority!="HIGH_REJECTED_MEDIUM_DEFAULT_APPLIED")
        r->gmcGlobalPriority="HIGH_APPLIED";
    else if(!gmcPriorityPNext)
        r->gmcGlobalPriority=gmcGlobalPriorityLabel+"_APPLIED";
    vkGetDeviceQueue(r->device,r->queueFamily,r->queueIndex,&r->queue);
    vkGetDeviceQueue(r->device,r->isolatedPreprocessQueueFamily,r->isolatedPreprocessQueueIndex,&r->isolatedPreprocessQueue);
    if(!r->queue || !r->isolatedPreprocessQueue || r->queue==r->isolatedPreprocessQueue) {
        r->error="GPU queue topology failed: GMC qf0/queue2 and YOLO qf1/queue0 must be distinct";
        return false;
    }
    // Presentation must use a queue distinct from both compute queues.
    // Surface support is a property of the queue family and applies to its queue indices.
    r->presentationQueueCandidates.clear();
    auto addPresentationCandidate=[&](uint32_t family,uint32_t index) {
        VkQueue candidateQueue=VK_NULL_HANDLE;
        vkGetDeviceQueue(r->device,family,index,&candidateQueue);
        if(candidateQueue && candidateQueue!=r->queue && candidateQueue!=r->isolatedPreprocessQueue)
            r->presentationQueueCandidates.push_back({family,index,candidateQueue});
    };
    if(familyProperties[r->queueFamily].queueCount>=2 &&
       (familyProperties[r->queueFamily].queueFlags&VK_QUEUE_GRAPHICS_BIT))
        addPresentationCandidate(r->queueFamily,1u);
    // No queue fallback: Present is fixed to qf0/queue1 and cannot alias GMC qf0/queue2 or YOLO qf1/queue0.
    r->presentationQueue=VK_NULL_HANDLE;
    r->presentationQueueFamily=UINT32_MAX;
    r->presentationQueueIndex=UINT32_MAX;
    VkCommandPoolCreateInfo pi{VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO};
    pi.flags=VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT; pi.queueFamilyIndex=r->isolatedPreprocessQueueFamily;
    vr=vkCreateCommandPool(r->device,&pi,nullptr,&r->commandPool);
    if(vr!=VK_SUCCESS){r->error=vkError("vkCreateCommandPool",vr);return false;}
    VkCommandBufferAllocateInfo cai{VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO};
    cai.commandPool=r->commandPool; cai.level=VK_COMMAND_BUFFER_LEVEL_PRIMARY; cai.commandBufferCount=1;
    vr=vkAllocateCommandBuffers(r->device,&cai,&r->command);
    if(vr!=VK_SUCCESS){r->error=vkError("vkAllocateCommandBuffers",vr);return false;}
    VkFenceCreateInfo fi{VK_STRUCTURE_TYPE_FENCE_CREATE_INFO}; fi.flags=VK_FENCE_CREATE_SIGNALED_BIT;
    vr=vkCreateFence(r->device,&fi,nullptr,&r->fence);
    if(vr!=VK_SUCCESS){r->error=vkError("vkCreateFence",vr);return false;}
    VkShaderModuleCreateInfo si{VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO};
    si.codeSize=sizeof(dronegcs::vulkan::VulkanYuvShaderSpirv); si.pCode=dronegcs::vulkan::VulkanYuvShaderSpirv;
    vr=vkCreateShaderModule(r->device,&si,nullptr,&r->shader);
    if(vr!=VK_SUCCESS){r->error=vkError("vkCreateShaderModule",vr);return false;}
    VkDescriptorSetLayoutBinding bindings[2]{};
    for(uint32_t i=0;i<2;i++){bindings[i].binding=i;bindings[i].descriptorType=VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;bindings[i].descriptorCount=1;bindings[i].stageFlags=VK_SHADER_STAGE_COMPUTE_BIT;}
    VkDescriptorSetLayoutCreateInfo dli{VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO};
    dli.bindingCount=2; dli.pBindings=bindings;
    vr=vkCreateDescriptorSetLayout(r->device,&dli,nullptr,&r->descriptorLayout);
    if(vr!=VK_SUCCESS){r->error=vkError("vkCreateDescriptorSetLayout",vr);return false;}
    VkPushConstantRange range{}; range.stageFlags=VK_SHADER_STAGE_COMPUTE_BIT; range.offset=0; range.size=sizeof(Params);
    VkPipelineLayoutCreateInfo pli{VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO};
    pli.setLayoutCount=1; pli.pSetLayouts=&r->descriptorLayout; pli.pushConstantRangeCount=1; pli.pPushConstantRanges=&range;
    vr=vkCreatePipelineLayout(r->device,&pli,nullptr,&r->pipelineLayout);
    if(vr!=VK_SUCCESS){r->error=vkError("vkCreatePipelineLayout",vr);return false;}
    VkPipelineShaderStageCreateInfo stage{VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO};
    stage.stage=VK_SHADER_STAGE_COMPUTE_BIT; stage.module=r->shader; stage.pName="main";
    VkComputePipelineCreateInfo cpi{VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO};
    cpi.stage=stage; cpi.layout=r->pipelineLayout;
    vr=vkCreateComputePipelines(r->device,VK_NULL_HANDLE,1,&cpi,nullptr,&r->pipeline);
    if(vr!=VK_SUCCESS){r->error=vkError("vkCreateComputePipelines",vr);return false;}
    // One direct YOLO descriptor set plus one independent set per bounded preprocessing slot.
    VkDescriptorPoolSize ps{VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,6};
    VkDescriptorPoolCreateInfo dpi{VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO};
    dpi.maxSets=3; dpi.poolSizeCount=1; dpi.pPoolSizes=&ps;
    vr=vkCreateDescriptorPool(r->device,&dpi,nullptr,&r->descriptorPool);
    if(vr!=VK_SUCCESS){r->error=vkError("vkCreateDescriptorPool",vr);return false;}
    VkDescriptorSetLayout setLayouts[3]={r->descriptorLayout,r->descriptorLayout,r->descriptorLayout};
    VkDescriptorSet allocatedSets[3]{};
    VkDescriptorSetAllocateInfo dsi{VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO};
    dsi.descriptorPool=r->descriptorPool; dsi.descriptorSetCount=3; dsi.pSetLayouts=setLayouts;
    vr=vkAllocateDescriptorSets(r->device,&dsi,allocatedSets);
    if(vr!=VK_SUCCESS){r->error=vkError("vkAllocateDescriptorSets",vr);return false;}
    r->descriptorSet=allocatedSets[0];
    for(uint32_t i=0;i<2;i++) {
        auto& slot=r->preprocessSlots[i];
        slot.descriptorSet=allocatedSets[i+1];
        VkCommandPoolCreateInfo slotPoolInfo{VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO};
        slotPoolInfo.flags=VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT;
        slotPoolInfo.queueFamilyIndex=r->isolatedPreprocessQueueFamily;
        vr=vkCreateCommandPool(r->device,&slotPoolInfo,nullptr,&slot.commandPool);
        if(vr!=VK_SUCCESS){r->error=vkError("vkCreateCommandPool(preprocess slot)",vr);return false;}
        VkCommandBufferAllocateInfo slotCommandInfo{VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO};
        slotCommandInfo.commandPool=slot.commandPool;
        slotCommandInfo.level=VK_COMMAND_BUFFER_LEVEL_PRIMARY;
        slotCommandInfo.commandBufferCount=1;
        vr=vkAllocateCommandBuffers(r->device,&slotCommandInfo,&slot.command);
        if(vr!=VK_SUCCESS){r->error=vkError("vkAllocateCommandBuffers(preprocess slot)",vr);return false;}
        VkFenceCreateInfo slotFenceInfo{VK_STRUCTURE_TYPE_FENCE_CREATE_INFO};
        slotFenceInfo.flags=VK_FENCE_CREATE_SIGNALED_BIT;
        vr=vkCreateFence(r->device,&slotFenceInfo,nullptr,&slot.fence);
        if(vr!=VK_SUCCESS){r->error=vkError("vkCreateFence(preprocess slot)",vr);return false;}
        if(r->isolatedPreprocessTimestampValidBits>0) {
            VkQueryPoolCreateInfo queryInfo{VK_STRUCTURE_TYPE_QUERY_POOL_CREATE_INFO};
            queryInfo.queryType=VK_QUERY_TYPE_TIMESTAMP;
            queryInfo.queryCount=2;
            vr=vkCreateQueryPool(r->device,&queryInfo,nullptr,&slot.timestampPool);
            if(vr!=VK_SUCCESS){r->error=vkError("vkCreateQueryPool(preprocess slot)",vr);return false;}
        }
    }

    return true;
}
bool initGmc(Runtime* r) {
    if(r->gmcInitialized)return true;
    if(r->gmcInitAttempted)return false;
    r->gmcInitAttempted=true;
    VkPhysicalDeviceProperties properties{};
    vkGetPhysicalDeviceProperties(r->physical,&properties);
    if(r->apiVersion>=VK_API_VERSION_1_1 && properties.apiVersion>=VK_API_VERSION_1_1) {
        VkPhysicalDeviceSubgroupProperties subgroup{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SUBGROUP_PROPERTIES};
        VkPhysicalDeviceProperties2 properties2{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2};
        properties2.pNext=&subgroup;
        vkGetPhysicalDeviceProperties2(r->physical,&properties2);
        r->gmcSubgroupSize=subgroup.subgroupSize;
        r->gmcSubgroupArithmetic=(subgroup.supportedStages&VK_SHADER_STAGE_COMPUTE_BIT)!=0 &&
            (subgroup.supportedOperations&VK_SUBGROUP_FEATURE_ARITHMETIC_BIT)!=0 &&
            subgroup.subgroupSize>0 && subgroup.subgroupSize<=64 && (64u%subgroup.subgroupSize)==0;
    }
    if(properties.limits.maxPerStageDescriptorStorageBuffers<5 ||
       properties.limits.maxDescriptorSetStorageBuffers<5 ||
       properties.limits.maxPushConstantsSize<72 ||
       properties.limits.maxComputeSharedMemorySize<13000 ||
       properties.limits.maxComputeWorkGroupInvocations<256 ||
       properties.limits.maxComputeWorkGroupSize[0]<256 ||
       properties.limits.maxComputeWorkGroupSize[1]<16) {
        r->gmcError="Vulkan device limits do not support the Test Lab GMC LK pipeline";
        return false;
    }
    uint32_t queueCount=0;
    vkGetPhysicalDeviceQueueFamilyProperties(r->physical,&queueCount,nullptr);
    std::vector<VkQueueFamilyProperties> queueProperties(queueCount);
    vkGetPhysicalDeviceQueueFamilyProperties(r->physical,&queueCount,queueProperties.data());
    if(r->queueFamily<queueProperties.size())r->gmcTimestampValidBits=queueProperties[r->queueFamily].timestampValidBits;
    r->gmcTimestampPeriodNs=properties.limits.timestampPeriod;
    VkResult vr=VK_SUCCESS;
    if(!createGmcComputeStage(r,dronegcs::vulkan::VulkanGmcHalfGraySpirv,
        sizeof(dronegcs::vulkan::VulkanGmcHalfGraySpirv),2,24,
        &r->gmcHalfShader,&r->gmcHalfDescriptorLayout,&r->gmcHalfPipelineLayout,&r->gmcHalfPipeline) ||
       !createGmcComputeStage(r,dronegcs::vulkan::VulkanGmcCornerResponseSpirv,
        sizeof(dronegcs::vulkan::VulkanGmcCornerResponseSpirv),3,16,
        &r->gmcCornerShader,&r->gmcCornerDescriptorLayout,&r->gmcCornerPipelineLayout,&r->gmcCornerPipeline) ||
       !createGmcComputeStage(r,dronegcs::vulkan::VulkanGmcCornerCompactSpirv,
        sizeof(dronegcs::vulkan::VulkanGmcCornerCompactSpirv),4,12,
        &r->gmcCompactShader,&r->gmcCompactDescriptorLayout,&r->gmcCompactPipelineLayout,&r->gmcCompactPipeline) ||
       !createGmcComputeStage(r,dronegcs::vulkan::VulkanGmcCandidateSortSpirv,
        sizeof(dronegcs::vulkan::VulkanGmcCandidateSortSpirv),1,12,
        &r->gmcSortShader,&r->gmcSortDescriptorLayout,&r->gmcSortPipelineLayout,&r->gmcSortPipeline) ||
       !createGmcComputeStage(r,dronegcs::vulkan::VulkanGmcCandidateSelectSpirv,
        sizeof(dronegcs::vulkan::VulkanGmcCandidateSelectSpirv),3,12,
        &r->gmcSelectShader,&r->gmcSelectDescriptorLayout,&r->gmcSelectPipelineLayout,&r->gmcSelectPipeline) ||
       !createGmcComputeStage(r,dronegcs::vulkan::VulkanGmcPyrdownSpirv,
        sizeof(dronegcs::vulkan::VulkanGmcPyrdownSpirv),2,24,
        &r->gmcPyrdownShader,&r->gmcPyrdownDescriptorLayout,&r->gmcPyrdownPipelineLayout,&r->gmcPyrdownPipeline) ||
       !createGmcComputeStage(r,dronegcs::vulkan::VulkanGmcScharrSpirv,
        sizeof(dronegcs::vulkan::VulkanGmcScharrSpirv),2,16,
        &r->gmcScharrShader,&r->gmcScharrDescriptorLayout,&r->gmcScharrPipelineLayout,&r->gmcScharrPipeline) ||
       !createGmcComputeStage(r,dronegcs::vulkan::VulkanGmcLkSpirv,
        sizeof(dronegcs::vulkan::VulkanGmcLkSpirv),5,72,
        &r->gmcLkShader,&r->gmcLkDescriptorLayout,&r->gmcLkPipelineLayout,&r->gmcLkPipeline)) return false;

    auto createLkVariant=[&](const uint32_t* code,size_t codeSize,VkShaderModule* module,VkPipeline* pipeline,const char* label){
        VkShaderModuleCreateInfo si{VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO};
        si.codeSize=codeSize; si.pCode=code;
        VkResult result=vkCreateShaderModule(r->device,&si,nullptr,module);
        if(result!=VK_SUCCESS){r->gmcError=vkError(std::string("vkCreateShaderModule(")+label+")",result);return false;}
        VkPipelineShaderStageCreateInfo stage{VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO};
        stage.stage=VK_SHADER_STAGE_COMPUTE_BIT; stage.module=*module; stage.pName="main";
        VkComputePipelineCreateInfo ci{VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO};
        ci.stage=stage; ci.layout=r->gmcLkPipelineLayout;
        result=vkCreateComputePipelines(r->device,VK_NULL_HANDLE,1,&ci,nullptr,pipeline);
        if(result!=VK_SUCCESS){r->gmcError=vkError(std::string("vkCreateComputePipelines(")+label+")",result);return false;}
        return true;
    };
    if(!createLkVariant(dronegcs::vulkan::VulkanGmcLk32Spirv,sizeof(dronegcs::vulkan::VulkanGmcLk32Spirv),
        &r->gmcLk32Shader,&r->gmcLk32Pipeline,"GMC LK 32") ||
       !createLkVariant(dronegcs::vulkan::VulkanGmcLk128Spirv,sizeof(dronegcs::vulkan::VulkanGmcLk128Spirv),
        &r->gmcLk128Shader,&r->gmcLk128Pipeline,"GMC LK 128")) return false;

    VkShaderModuleCreateInfo localSortShaderInfo{VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO};
    localSortShaderInfo.codeSize=sizeof(dronegcs::vulkan::VulkanGmcCandidateSortLocalSpirv);
    localSortShaderInfo.pCode=dronegcs::vulkan::VulkanGmcCandidateSortLocalSpirv;
    vr=vkCreateShaderModule(r->device,&localSortShaderInfo,nullptr,&r->gmcSortLocalShader);
    if(vr!=VK_SUCCESS){r->gmcError=vkError("vkCreateShaderModule(GMC local sort)",vr);return false;}
    VkPipelineShaderStageCreateInfo localSortStage{VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO};
    localSortStage.stage=VK_SHADER_STAGE_COMPUTE_BIT;
    localSortStage.module=r->gmcSortLocalShader;
    localSortStage.pName="main";
    VkComputePipelineCreateInfo localSortPipelineInfo{VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO};
    localSortPipelineInfo.stage=localSortStage;
    localSortPipelineInfo.layout=r->gmcSortPipelineLayout;
    vr=vkCreateComputePipelines(r->device,VK_NULL_HANDLE,1,&localSortPipelineInfo,nullptr,&r->gmcSortLocalPipeline);
    if(vr!=VK_SUCCESS){r->gmcError=vkError("vkCreateComputePipelines(GMC local sort)",vr);return false;}

    if(r->gmcSubgroupArithmetic) {
        VkShaderModuleCreateInfo subgroupShaderInfo{VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO};
        subgroupShaderInfo.codeSize=sizeof(dronegcs::vulkan::VulkanGmcLkSubgroupSpirv);
        subgroupShaderInfo.pCode=dronegcs::vulkan::VulkanGmcLkSubgroupSpirv;
        vr=vkCreateShaderModule(r->device,&subgroupShaderInfo,nullptr,&r->gmcLkSubgroupShader);
        if(vr!=VK_SUCCESS){r->gmcError=vkError("vkCreateShaderModule(GMC LK subgroup)",vr);return false;}
        VkPipelineShaderStageCreateInfo subgroupStage{VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO};
        subgroupStage.stage=VK_SHADER_STAGE_COMPUTE_BIT;
        subgroupStage.module=r->gmcLkSubgroupShader;
        subgroupStage.pName="main";
        VkComputePipelineCreateInfo subgroupPipelineInfo{VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO};
        subgroupPipelineInfo.stage=subgroupStage;
        subgroupPipelineInfo.layout=r->gmcLkPipelineLayout;
        vr=vkCreateComputePipelines(r->device,VK_NULL_HANDLE,1,&subgroupPipelineInfo,nullptr,&r->gmcLkSubgroupPipeline);
        if(vr!=VK_SUCCESS){r->gmcError=vkError("vkCreateComputePipelines(GMC LK subgroup)",vr);return false;}
    }

    VkDescriptorPoolSize gmcPoolSize{VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,22};
    VkDescriptorPoolCreateInfo gmcPoolInfo{VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO};
    gmcPoolInfo.maxSets=8; gmcPoolInfo.poolSizeCount=1; gmcPoolInfo.pPoolSizes=&gmcPoolSize;
    vr=vkCreateDescriptorPool(r->device,&gmcPoolInfo,nullptr,&r->gmcDescriptorPool);
    if(vr!=VK_SUCCESS){r->gmcError=vkError("vkCreateDescriptorPool(GMC)",vr);return false;}
    VkDescriptorSetLayout gmcLayouts[8]={r->gmcHalfDescriptorLayout,r->gmcCornerDescriptorLayout,r->gmcCompactDescriptorLayout,r->gmcSortDescriptorLayout,r->gmcSelectDescriptorLayout,r->gmcPyrdownDescriptorLayout,r->gmcScharrDescriptorLayout,r->gmcLkDescriptorLayout};
    VkDescriptorSet gmcSets[8]{};
    VkDescriptorSetAllocateInfo gmcSetInfo{VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO};
    gmcSetInfo.descriptorPool=r->gmcDescriptorPool; gmcSetInfo.descriptorSetCount=8; gmcSetInfo.pSetLayouts=gmcLayouts;
    vr=vkAllocateDescriptorSets(r->device,&gmcSetInfo,gmcSets);
    if(vr!=VK_SUCCESS){r->gmcError=vkError("vkAllocateDescriptorSets(GMC)",vr);return false;}
    if(r->gmcTimestampValidBits>0 && r->gmcTimestampPeriodNs>0.0){
        VkQueryPoolCreateInfo queryInfo{VK_STRUCTURE_TYPE_QUERY_POOL_CREATE_INFO};
        queryInfo.queryType=VK_QUERY_TYPE_TIMESTAMP; queryInfo.queryCount=9;
        vr=vkCreateQueryPool(r->device,&queryInfo,nullptr,&r->gmcTimestampPool);
        if(vr!=VK_SUCCESS){r->gmcError=vkError("vkCreateQueryPool(GMC timestamps)",vr);return false;}
    }
    r->gmcHalfDescriptorSet=gmcSets[0]; r->gmcCornerDescriptorSet=gmcSets[1]; r->gmcCompactDescriptorSet=gmcSets[2];
    r->gmcSortDescriptorSet=gmcSets[3]; r->gmcSelectDescriptorSet=gmcSets[4];
    r->gmcPyrdownDescriptorSet=gmcSets[5]; r->gmcScharrDescriptorSet=gmcSets[6]; r->gmcLkDescriptorSet=gmcSets[7];
    // GMC owns an independent command pool, command buffer and fence on qf0/queue2.
    // YOLO submits to qf1/queue0; Present submits to qf0/queue1.
    VkCommandPoolCreateInfo gmcCommandPoolInfo{VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO};
    gmcCommandPoolInfo.flags=VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT;
    gmcCommandPoolInfo.queueFamilyIndex=r->queueFamily;
    vr=vkCreateCommandPool(r->device,&gmcCommandPoolInfo,nullptr,&r->gmcCommandPool);
    if(vr!=VK_SUCCESS){r->gmcError=vkError("vkCreateCommandPool(GMC)",vr);return false;}
    VkCommandBufferAllocateInfo gmcCommandInfo{VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO};
    gmcCommandInfo.commandPool=r->gmcCommandPool;
    gmcCommandInfo.level=VK_COMMAND_BUFFER_LEVEL_PRIMARY;
    gmcCommandInfo.commandBufferCount=1;
    vr=vkAllocateCommandBuffers(r->device,&gmcCommandInfo,&r->gmcCommand);
    if(vr!=VK_SUCCESS){r->gmcError=vkError("vkAllocateCommandBuffers(GMC)",vr);return false;}
    VkFenceCreateInfo gmcFenceInfo{VK_STRUCTURE_TYPE_FENCE_CREATE_INFO};
    gmcFenceInfo.flags=VK_FENCE_CREATE_SIGNALED_BIT;
    vr=vkCreateFence(r->device,&gmcFenceInfo,nullptr,&r->gmcFence);
    if(vr!=VK_SUCCESS){r->gmcError=vkError("vkCreateFence(GMC)",vr);return false;}
    r->gmcInitialized=true;    return true;
}
Runtime* runtime() {
    if(gRuntime) return gRuntime;
    Runtime* r=new Runtime();
    if(!init(r)){delete r;return nullptr;}
    gRuntime=r; return r;
}
PreprocessSlot* findPreprocessSlotLocked(Runtime* r,uint64_t token) {
    if(!r||token==0)return nullptr;
    for(auto& slot:r->preprocessSlots)if(slot.token==token)return &slot;
    return nullptr;
}
uint64_t reservePreprocessSlot(Runtime* r,int64_t timestampNs,int64_t sequenceNumber,PreprocessSlot** selected) {
    if(selected)*selected=nullptr;
    if(!r||!selected)return 0;
    std::lock_guard<std::mutex> lock(r->preprocessSlotsMutex);
    for(auto& slot:r->preprocessSlots) {
        if(slot.state!=PreprocessSlotState::FREE)continue;
        uint64_t token=r->nextPreparedToken++;
        if(token==0||token>static_cast<uint64_t>(std::numeric_limits<int64_t>::max())){r->nextPreparedToken=2;token=1;}
        slot.state=PreprocessSlotState::FILLING;
        slot.token=token;
        slot.timestampNs=timestampNs;
        slot.sequenceNumber=sequenceNumber;
        slot.error.clear();
        *selected=&slot;
        return token;
    }
    return 0;
}
void releaseFillingPreprocessSlot(Runtime* r,uint64_t token) {
    if(!r||token==0)return;
    std::lock_guard<std::mutex> lock(r->preprocessSlotsMutex);
    PreprocessSlot* slot=findPreprocessSlotLocked(r,token);
    if(!slot||slot->state!=PreprocessSlotState::FILLING)return;
    slot->state=PreprocessSlotState::FREE;slot->token=0;slot->timestampNs=0;slot->sequenceNumber=0;
}
bool releaseReadyPreprocessSlot(Runtime* r,uint64_t token) {
    if(!r||token==0)return false;
    std::lock_guard<std::mutex> lock(r->preprocessSlotsMutex);
    PreprocessSlot* slot=findPreprocessSlotLocked(r,token);
    if(!slot)return true; // idempotent close after the HTP consumer already released it.
    if(slot->state!=PreprocessSlotState::READY)return false;
    slot->state=PreprocessSlotState::FREE;slot->token=0;slot->timestampNs=0;slot->sequenceNumber=0;
    return true;
}
Runtime* runtimeForInitialSurface(ANativeWindow** window) {
    if(gRuntime || !window || !*window) return gRuntime;
    Runtime* r=new Runtime();
    r->presentationWindow=*window;
    *window=nullptr; // Runtime owns the ANativeWindow reference from this point.
    if(!init(r)){delete r;return nullptr;}
    gRuntime=r;
    return r;
}
bool flush(Runtime* r,Buffer& b,std::string* errorOut) {
    std::string& error=errorOut?*errorOut:r->error;
    if(b.coherent)return true;
    VkMappedMemoryRange range{VK_STRUCTURE_TYPE_MAPPED_MEMORY_RANGE}; range.memory=b.memory; range.offset=0; range.size=VK_WHOLE_SIZE;
    VkResult vr=vkFlushMappedMemoryRanges(r->device,1,&range);
    if(vr!=VK_SUCCESS){error=vkError("vkFlushMappedMemoryRanges",vr);return false;} return true;
}
bool invalidate(Runtime* r,Buffer& b,std::string* errorOut=nullptr) {
    std::string& error=errorOut?*errorOut:r->error;
    if(b.coherent)return true;
    VkMappedMemoryRange range{VK_STRUCTURE_TYPE_MAPPED_MEMORY_RANGE}; range.memory=b.memory; range.offset=0; range.size=VK_WHOLE_SIZE;
    VkResult vr=vkInvalidateMappedMemoryRanges(r->device,1,&range);
    if(vr!=VK_SUCCESS){error=vkError("vkInvalidateMappedMemoryRanges",vr);return false;} return true;
}
struct GmcHalfParams { int32_t width,height,rowStride,pixelStride,halfWidth,halfHeight,dstOffset; };
struct GmcCornerParams { int32_t width,height,stride,srcOffset; };
struct GmcCompactParams { int32_t width,height,stride; };
struct GmcSortParams { uint32_t stageSize,compareDistance,descending; };
struct GmcSortLocalParams { uint32_t stageSize,descending,mode; };
struct GmcSelectParams { int32_t width,height,maxCandidates; };
struct GmcPyrdownParams { int32_t width,height,outputWidth,outputHeight,srcOffset,dstOffset; };
struct GmcScharrParams { int32_t width,height,srcOffset,dstOffset; };
struct GmcLkParams { int32_t widths[4],heights[4],offsets[4],levels,pointCount,tileCache,vectorizedLoads,earlyExitMode,metricsEnabled; };
static_assert(sizeof(GmcHalfParams)==28 && sizeof(GmcCornerParams)==16 && sizeof(GmcCompactParams)==12 &&
    sizeof(GmcSortParams)==12 && sizeof(GmcSortLocalParams)==12 && sizeof(GmcSelectParams)==12 &&
    sizeof(GmcPyrdownParams)==24 && sizeof(GmcScharrParams)==16 && sizeof(GmcLkParams)==72,
    "GMC push constant layout mismatch");

bool runGmcCornerPipeline(Runtime* r,const uint8_t* luma,size_t inputBytes,
    int width,int height,int rowStride,int pixelStride,int64_t frameSequenceNumber,
    JNIEnv* env,int* selectedCount,jfloatArray flowOutput) {
    r->gmcError.clear();
    { std::lock_guard<std::mutex> traceLock(r->gpuTraceMutex); r->lastGmcGpuStartTick=0; r->lastGmcGpuEndTick=0; r->lastGmcGpuTimestampsValid=false; }
    const auto hostStart=std::chrono::steady_clock::now();
    auto hostBuffersReady=hostStart, hostInputReady=hostStart, hostDescriptorsReady=hostStart;
    auto hostCommandStart=hostStart, hostCommandEnded=hostStart;
    auto hostFenceSignaled=hostStart, hostQueryReadback=hostStart;
    constexpr uint64_t kGmcMaxAnalysisPixels=2000000ull;
    int halfWidth=width/2,halfHeight=height/2;
    if(!luma||width<6||height<6||(pixelStride!=1&&pixelStride!=2)||
       uint64_t(width)*uint64_t(pixelStride)>uint64_t(rowStride)||halfWidth<3||halfHeight<3) {
        r->gmcError="Invalid GMC luma dimensions or row stride"; return false;
    }
    // Preserve the original half-resolution path for ordinary sources. For high-resolution
    // CameraX/UVC frames, adaptively resample to the largest aspect-preserving grid <=2M.
    if(uint64_t(halfWidth)*uint64_t(halfHeight)>kGmcMaxAnalysisPixels) {
        int a=width,b=height;
        while(b!=0){const int remainder=a%b;a=b;b=remainder;}
        const int divisor=std::max(1,a);
        const int baseWidth=width/divisor,baseHeight=height/divisor;
        const uint64_t basePixels=uint64_t(baseWidth)*uint64_t(baseHeight);
        int multiplier=basePixels>0
            ? static_cast<int>(std::sqrt(double(kGmcMaxAnalysisPixels)/double(basePixels))) : 0;
        while(multiplier>0 &&
              basePixels*uint64_t(multiplier)*uint64_t(multiplier)>kGmcMaxAnalysisPixels) --multiplier;
        while(basePixels*uint64_t(multiplier+1)*uint64_t(multiplier+1)<=kGmcMaxAnalysisPixels) ++multiplier;
        if(multiplier>=3) {
            halfWidth=baseWidth*multiplier;
            halfHeight=baseHeight*multiplier;
        } else {
            const double scale=std::sqrt(double(kGmcMaxAnalysisPixels)/
                (double(width)*double(height)));
            halfWidth=std::max(3,static_cast<int>(std::floor(double(width)*scale)));
            halfHeight=std::max(3,static_cast<int>(std::floor(double(height)*scale)));
            while(uint64_t(halfWidth)*uint64_t(halfHeight)>kGmcMaxAnalysisPixels) {
                if(double(halfWidth)/double(width)>=double(halfHeight)/double(height)) --halfWidth;
                else --halfHeight;
            }
        }
    }
    if(uint64_t(halfWidth)*uint64_t(halfHeight)>kGmcMaxAnalysisPixels) {
        r->gmcError="Adaptive GMC analysis grid exceeds 2M pixel bound"; return false;
    }
    const float flowToHalfScaleX=float(width)/(2.0f*float(halfWidth));
    const float flowToHalfScaleY=float(height)/(2.0f*float(halfHeight));
    const size_t required=size_t(height-1)*size_t(rowStride)+size_t(width-1)*size_t(pixelStride)+1u;
    const size_t copyBytes=pixelStride==2?size_t(height)*size_t(rowStride):required;
    if(inputBytes<required||copyBytes>inputBytes||copyBytes>UINT32_MAX){
        r->gmcError="GMC luma plane bounds or allocation overflow";return false;
    }
    if(!flowOutput||env->GetArrayLength(flowOutput)<2000){r->gmcError="GMC flow output must contain at least 2000 floats";return false;}

    int widths[4]={halfWidth,0,0,0},heights[4]={halfHeight,0,0,0},offsets[4]={0,0,0,0};
    int levels=1;
    while(levels<4) {
        const int nextWidth=(widths[levels-1]+1)/2;
        const int nextHeight=(heights[levels-1]+1)/2;
        if(nextWidth<=21||nextHeight<=21)break;
        widths[levels]=nextWidth; heights[levels]=nextHeight; levels++;
    }
    size_t totalPixels=0;
    for(int i=0;i<levels;i++){
        if(totalPixels>INT32_MAX){r->gmcError="GMC pyramid offset overflow";return false;}
        offsets[i]=static_cast<int>(totalPixels);
        totalPixels+=size_t(widths[i])*size_t(heights[i]);
    }
    if(totalPixels>SIZE_MAX/sizeof(uint32_t)){r->gmcError="GMC pyramid allocation overflow";return false;}
    const size_t pixels=size_t(halfWidth)*size_t(halfHeight);
    const int previousSlot=r->gmcPreviousSlot;
    const int slot=previousSlot<0?0:1-previousSlot;
    if(!ensureBuffer(r,&r->gmcLuma,copyBytes,0,&r->gmcError)||
       !ensureBuffer(r,&r->gmcScores,pixels*sizeof(uint32_t),0,&r->gmcError)||
       !ensureBuffer(r,&r->gmcMaximum,sizeof(uint32_t),0,&r->gmcError)||
       !ensureBuffer(r,&r->gmcCandidates,32768u*sizeof(uint32_t)*2u,VK_BUFFER_USAGE_TRANSFER_DST_BIT,&r->gmcError)||
       !ensureBuffer(r,&r->gmcCandidateCount,sizeof(uint32_t),VK_BUFFER_USAGE_TRANSFER_DST_BIT,&r->gmcError)||
       !ensureBuffer(r,&r->gmcPyramid[slot],((totalPixels+3u)&~size_t(3u))*sizeof(uint32_t),0,&r->gmcError)||
       !ensureBuffer(r,&r->gmcGradients[slot],totalPixels*sizeof(uint32_t),0,&r->gmcError)||
       !ensureBuffer(r,&r->gmcPoints[slot],128u*2u*sizeof(float),0,&r->gmcError)||
       !ensureBuffer(r,&r->gmcFlow,400u*9u*sizeof(float),VK_BUFFER_USAGE_TRANSFER_DST_BIT,&r->gmcError))return false;
    hostBuffersReady=std::chrono::steady_clock::now();

    const char* lkSkipReason = !flowOutput ? "flow_output_missing" :
        previousSlot < 0 ? "no_previous_frame" :
        r->gmcPointCounts[previousSlot] == 0 ? "no_previous_points" : "ready";
    bool runLk=flowOutput&&previousSlot>=0&&r->gmcPointCounts[previousSlot]>0;
    if(runLk){
        if(r->gmcLevelCounts[previousSlot]!=levels) {
            runLk=false; lkSkipReason="pyramid_level_count_changed";
        }
        for(int level=0;runLk&&level<levels;level++){
            if(r->gmcPyramidWidths[previousSlot][level]!=widths[level]||
               r->gmcPyramidHeights[previousSlot][level]!=heights[level]) {
                runLk=false; lkSkipReason="pyramid_dimensions_changed";
            }
        }
        if(runLk&&!ensureBuffer(r,&r->gmcPoints[previousSlot],128u*2u*sizeof(float),0,&r->gmcError))return false;
    }

    std::memcpy(r->gmcLuma.mapped,luma,copyBytes);
    *static_cast<uint32_t*>(r->gmcMaximum.mapped)=0u;
    if(!flush(r,r->gmcLuma,&r->gmcError)||!flush(r,r->gmcMaximum,&r->gmcError))return false;
    hostInputReady=std::chrono::steady_clock::now();

    Buffer& pyramid=r->gmcPyramid[slot];
    Buffer& gradients=r->gmcGradients[slot];
    VkDescriptorBufferInfo halfInfos[2]={{r->gmcLuma.handle,0,r->gmcLuma.size},{pyramid.handle,0,pyramid.size}};
    VkDescriptorBufferInfo cornerInfos[3]={{pyramid.handle,0,pyramid.size},
        {r->gmcScores.handle,0,r->gmcScores.size},{r->gmcMaximum.handle,0,r->gmcMaximum.size}};
    VkDescriptorBufferInfo compactInfos[4]={{r->gmcScores.handle,0,r->gmcScores.size},
        {r->gmcMaximum.handle,0,r->gmcMaximum.size},{r->gmcCandidates.handle,0,r->gmcCandidates.size},
        {r->gmcCandidateCount.handle,0,r->gmcCandidateCount.size}};
    VkDescriptorBufferInfo sortInfos[1]={{r->gmcCandidates.handle,0,r->gmcCandidates.size}};
    VkDescriptorBufferInfo selectInfos[3]={{r->gmcCandidates.handle,0,r->gmcCandidates.size},
        {r->gmcCandidateCount.handle,0,r->gmcCandidateCount.size},{r->gmcPoints[slot].handle,0,r->gmcPoints[slot].size}};
    VkDescriptorBufferInfo pyrdownInfos[2]={{pyramid.handle,0,pyramid.size},{pyramid.handle,0,pyramid.size}};
    VkDescriptorBufferInfo scharrInfos[2]={{pyramid.handle,0,pyramid.size},{gradients.handle,0,gradients.size}};
    VkDescriptorBufferInfo lkInfos[5]{};
    if(runLk){
        lkInfos[0]={r->gmcPyramid[previousSlot].handle,0,r->gmcPyramid[previousSlot].size};
        lkInfos[1]={pyramid.handle,0,pyramid.size};
        lkInfos[2]={r->gmcGradients[previousSlot].handle,0,r->gmcGradients[previousSlot].size};
        lkInfos[3]={r->gmcPoints[previousSlot].handle,0,r->gmcPoints[previousSlot].size};
        lkInfos[4]={r->gmcFlow.handle,0,r->gmcFlow.size};
    }
    VkWriteDescriptorSet writes[22]{};
    auto addWrites=[&](VkDescriptorSet set,VkDescriptorBufferInfo* infos,uint32_t count,uint32_t first){
        for(uint32_t i=0;i<count;i++){
            auto& w=writes[first+i]; w.sType=VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
            w.dstSet=set; w.dstBinding=i; w.descriptorCount=1;
            w.descriptorType=VK_DESCRIPTOR_TYPE_STORAGE_BUFFER; w.pBufferInfo=&infos[i];
        }
    };
    addWrites(r->gmcHalfDescriptorSet,halfInfos,2,0);
    addWrites(r->gmcCornerDescriptorSet,cornerInfos,3,2);
    addWrites(r->gmcCompactDescriptorSet,compactInfos,4,5);
    addWrites(r->gmcSortDescriptorSet,sortInfos,1,9);
    addWrites(r->gmcSelectDescriptorSet,selectInfos,3,10);
    addWrites(r->gmcPyrdownDescriptorSet,pyrdownInfos,2,13);
    addWrites(r->gmcScharrDescriptorSet,scharrInfos,2,15);
    if(runLk)addWrites(r->gmcLkDescriptorSet,lkInfos,5,17);
    vkUpdateDescriptorSets(r->device,runLk?22:17,writes,0,nullptr);
    hostDescriptorsReady=std::chrono::steady_clock::now();

    VkResult vr=vkWaitForFences(r->device,1,&r->gmcFence,VK_TRUE,UINT64_MAX);
    if(vr!=VK_SUCCESS){r->gmcError=vkError("vkWaitForFences(GMC)",vr);return false;}
    vr=vkResetFences(r->device,1,&r->gmcFence);
    if(vr!=VK_SUCCESS){r->gmcError=vkError("vkResetFences(GMC)",vr);return false;}
    vr=vkResetCommandBuffer(r->gmcCommand,0);
    if(vr!=VK_SUCCESS){r->gmcError=vkError("vkResetCommandBuffer(GMC)",vr);return false;}
    VkCommandBufferBeginInfo begin{VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
    begin.flags=VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
    vr=vkBeginCommandBuffer(r->gmcCommand,&begin);
    if(vr!=VK_SUCCESS){r->gmcError=vkError("vkBeginCommandBuffer(GMC)",vr);return false;}
    hostCommandStart=std::chrono::steady_clock::now();

    VkBufferMemoryBarrier hostBarriers[2]{};
    Buffer* hostBuffers[2]={&r->gmcLuma,&r->gmcMaximum};
    const uint32_t hostCount=2u;
    for(uint32_t i=0;i<hostCount;i++){
        auto& barrier=hostBarriers[i]; barrier.sType=VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER;
        barrier.srcAccessMask=VK_ACCESS_HOST_WRITE_BIT;
        barrier.dstAccessMask=VK_ACCESS_SHADER_READ_BIT|VK_ACCESS_SHADER_WRITE_BIT;
        barrier.srcQueueFamilyIndex=VK_QUEUE_FAMILY_IGNORED; barrier.dstQueueFamilyIndex=VK_QUEUE_FAMILY_IGNORED;
        barrier.buffer=hostBuffers[i]->handle; barrier.offset=0; barrier.size=hostBuffers[i]->size;
    }
    vkCmdPipelineBarrier(r->gmcCommand,VK_PIPELINE_STAGE_HOST_BIT,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
        0,0,nullptr,hostCount,hostBarriers,0,nullptr);
    if(r->gmcTimestampPool){
        vkCmdResetQueryPool(r->gmcCommand,r->gmcTimestampPool,0,9);
        vkCmdWriteTimestamp(r->gmcCommand,VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,r->gmcTimestampPool,0);
    }

    VkBufferMemoryBarrier reuseBarriers[5]{};
    Buffer* reuseBuffers[5]={&pyramid,&gradients,&r->gmcScores,&r->gmcFlow,&r->gmcPoints[slot]};
    for(int i=0;i<5;i++){
        auto& barrier=reuseBarriers[i]; barrier.sType=VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER;
        barrier.srcAccessMask=VK_ACCESS_SHADER_READ_BIT|VK_ACCESS_SHADER_WRITE_BIT|VK_ACCESS_HOST_READ_BIT;
        barrier.dstAccessMask=VK_ACCESS_SHADER_WRITE_BIT;
        barrier.srcQueueFamilyIndex=VK_QUEUE_FAMILY_IGNORED; barrier.dstQueueFamilyIndex=VK_QUEUE_FAMILY_IGNORED;
        barrier.buffer=reuseBuffers[i]->handle; barrier.offset=0; barrier.size=reuseBuffers[i]->size;
    }
    vkCmdPipelineBarrier(r->gmcCommand,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT|VK_PIPELINE_STAGE_HOST_BIT,
        VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,0,0,nullptr,5,reuseBarriers,0,nullptr);
    VkBufferMemoryBarrier candidateReuse[2]{};
    Buffer* candidateReuseBuffers[2]={&r->gmcCandidates,&r->gmcCandidateCount};
    for(int i=0;i<2;i++){
        candidateReuse[i].sType=VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER;
        candidateReuse[i].srcAccessMask=VK_ACCESS_SHADER_READ_BIT|VK_ACCESS_SHADER_WRITE_BIT|VK_ACCESS_TRANSFER_WRITE_BIT;
        candidateReuse[i].dstAccessMask=VK_ACCESS_SHADER_WRITE_BIT|VK_ACCESS_TRANSFER_WRITE_BIT;
        candidateReuse[i].srcQueueFamilyIndex=VK_QUEUE_FAMILY_IGNORED;
        candidateReuse[i].dstQueueFamilyIndex=VK_QUEUE_FAMILY_IGNORED;
        candidateReuse[i].buffer=candidateReuseBuffers[i]->handle;
        candidateReuse[i].offset=0; candidateReuse[i].size=candidateReuseBuffers[i]->size;
    }
    vkCmdPipelineBarrier(r->gmcCommand,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT|VK_PIPELINE_STAGE_TRANSFER_BIT,
        VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT|VK_PIPELINE_STAGE_TRANSFER_BIT,0,0,nullptr,2,candidateReuse,0,nullptr);
    vkCmdFillBuffer(r->gmcCommand,r->gmcCandidates.handle,0,r->gmcCandidates.size,0u);
    vkCmdFillBuffer(r->gmcCommand,r->gmcCandidateCount.handle,0,sizeof(uint32_t),0u);
    VkBufferMemoryBarrier candidateInit[2]{};
    Buffer* candidateInitBuffers[2]={&r->gmcCandidates,&r->gmcCandidateCount};
    for(int i=0;i<2;i++){
        candidateInit[i].sType=VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER;
        candidateInit[i].srcAccessMask=VK_ACCESS_TRANSFER_WRITE_BIT;
        candidateInit[i].dstAccessMask=VK_ACCESS_SHADER_READ_BIT|VK_ACCESS_SHADER_WRITE_BIT;
        candidateInit[i].srcQueueFamilyIndex=VK_QUEUE_FAMILY_IGNORED;
        candidateInit[i].dstQueueFamilyIndex=VK_QUEUE_FAMILY_IGNORED;
        candidateInit[i].buffer=candidateInitBuffers[i]->handle;
        candidateInit[i].offset=0; candidateInit[i].size=candidateInitBuffers[i]->size;
    }
    vkCmdPipelineBarrier(r->gmcCommand,VK_PIPELINE_STAGE_TRANSFER_BIT,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
        0,0,nullptr,2,candidateInit,0,nullptr);
    vkCmdFillBuffer(r->gmcCommand,r->gmcFlow.handle,2000u*sizeof(float),1600u*sizeof(float),0u);
    VkBufferMemoryBarrier flowMetricsInit{VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER};
    flowMetricsInit.srcAccessMask=VK_ACCESS_TRANSFER_WRITE_BIT;
    flowMetricsInit.dstAccessMask=VK_ACCESS_SHADER_WRITE_BIT;
    flowMetricsInit.srcQueueFamilyIndex=VK_QUEUE_FAMILY_IGNORED;
    flowMetricsInit.dstQueueFamilyIndex=VK_QUEUE_FAMILY_IGNORED;
    flowMetricsInit.buffer=r->gmcFlow.handle;
    flowMetricsInit.offset=2000u*sizeof(float);
    flowMetricsInit.size=1600u*sizeof(float);
    vkCmdPipelineBarrier(r->gmcCommand,VK_PIPELINE_STAGE_TRANSFER_BIT,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
        0,0,nullptr,1,&flowMetricsInit,0,nullptr);

    GmcHalfParams hp{width,height,rowStride,pixelStride,halfWidth,halfHeight,offsets[0]};
    vkCmdBindPipeline(r->gmcCommand,VK_PIPELINE_BIND_POINT_COMPUTE,r->gmcHalfPipeline);
    vkCmdBindDescriptorSets(r->gmcCommand,VK_PIPELINE_BIND_POINT_COMPUTE,r->gmcHalfPipelineLayout,0,1,
        &r->gmcHalfDescriptorSet,0,nullptr);
    vkCmdPushConstants(r->gmcCommand,r->gmcHalfPipelineLayout,VK_SHADER_STAGE_COMPUTE_BIT,0,sizeof(hp),&hp);
    vkCmdDispatch(r->gmcCommand,(halfWidth+15)/16,(halfHeight+15)/16,1);
    if(r->gmcTimestampPool)vkCmdWriteTimestamp(r->gmcCommand,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,r->gmcTimestampPool,1);

    VkBufferMemoryBarrier pyramidReady{VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER};
    pyramidReady.srcAccessMask=VK_ACCESS_SHADER_WRITE_BIT; pyramidReady.dstAccessMask=VK_ACCESS_SHADER_READ_BIT;
    pyramidReady.srcQueueFamilyIndex=VK_QUEUE_FAMILY_IGNORED; pyramidReady.dstQueueFamilyIndex=VK_QUEUE_FAMILY_IGNORED;
    pyramidReady.buffer=pyramid.handle; pyramidReady.offset=0; pyramidReady.size=pyramid.size;
    vkCmdPipelineBarrier(r->gmcCommand,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
        0,0,nullptr,1,&pyramidReady,0,nullptr);

    GmcCornerParams cp{halfWidth,halfHeight,halfWidth,offsets[0]};
    vkCmdBindPipeline(r->gmcCommand,VK_PIPELINE_BIND_POINT_COMPUTE,r->gmcCornerPipeline);
    vkCmdBindDescriptorSets(r->gmcCommand,VK_PIPELINE_BIND_POINT_COMPUTE,r->gmcCornerPipelineLayout,0,1,
        &r->gmcCornerDescriptorSet,0,nullptr);
    vkCmdPushConstants(r->gmcCommand,r->gmcCornerPipelineLayout,VK_SHADER_STAGE_COMPUTE_BIT,0,sizeof(cp),&cp);
    vkCmdDispatch(r->gmcCommand,(halfWidth+15)/16,(halfHeight+15)/16,1);
    if(r->gmcTimestampPool)vkCmdWriteTimestamp(r->gmcCommand,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,r->gmcTimestampPool,2);

    VkBufferMemoryBarrier scoreBarriers[2]{};
    Buffer* scoreBuffers[2]={&r->gmcScores,&r->gmcMaximum};
    for(int i=0;i<2;i++){
        auto& barrier=scoreBarriers[i]; barrier.sType=VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER;
        barrier.srcAccessMask=VK_ACCESS_SHADER_WRITE_BIT; barrier.dstAccessMask=VK_ACCESS_SHADER_READ_BIT;
        barrier.srcQueueFamilyIndex=VK_QUEUE_FAMILY_IGNORED; barrier.dstQueueFamilyIndex=VK_QUEUE_FAMILY_IGNORED;
        barrier.buffer=scoreBuffers[i]->handle; barrier.offset=0; barrier.size=scoreBuffers[i]->size;
    }
    vkCmdPipelineBarrier(r->gmcCommand,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
        0,0,nullptr,2,scoreBarriers,0,nullptr);
    vkCmdBindPipeline(r->gmcCommand,VK_PIPELINE_BIND_POINT_COMPUTE,r->gmcCompactPipeline);
    vkCmdBindDescriptorSets(r->gmcCommand,VK_PIPELINE_BIND_POINT_COMPUTE,r->gmcCompactPipelineLayout,0,1,
        &r->gmcCompactDescriptorSet,0,nullptr);
    GmcCompactParams compactParams{halfWidth,halfHeight,halfWidth};
    vkCmdPushConstants(r->gmcCommand,r->gmcCompactPipelineLayout,VK_SHADER_STAGE_COMPUTE_BIT,0,sizeof(compactParams),&compactParams);
    vkCmdDispatch(r->gmcCommand,(halfWidth+15)/16,(halfHeight+15)/16,1);
    if(r->gmcTimestampPool)vkCmdWriteTimestamp(r->gmcCommand,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,r->gmcTimestampPool,3);

    VkBufferMemoryBarrier compactReady{VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER};
    compactReady.srcAccessMask=VK_ACCESS_SHADER_WRITE_BIT; compactReady.dstAccessMask=VK_ACCESS_SHADER_READ_BIT|VK_ACCESS_SHADER_WRITE_BIT;
    compactReady.srcQueueFamilyIndex=VK_QUEUE_FAMILY_IGNORED; compactReady.dstQueueFamilyIndex=VK_QUEUE_FAMILY_IGNORED;
    compactReady.buffer=r->gmcCandidates.handle; compactReady.offset=0; compactReady.size=r->gmcCandidates.size;
    VkBufferMemoryBarrier countReady=compactReady; countReady.buffer=r->gmcCandidateCount.handle; countReady.size=r->gmcCandidateCount.size;
    VkBufferMemoryBarrier compactBarriers[2]={compactReady,countReady};
    vkCmdPipelineBarrier(r->gmcCommand,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,0,0,nullptr,2,compactBarriers,0,nullptr);
    uint32_t sortDispatchCount=0;
    VkBufferMemoryBarrier sortBarrier=compactReady;
    if(r->gmcSortMode==0){
        vkCmdBindPipeline(r->gmcCommand,VK_PIPELINE_BIND_POINT_COMPUTE,r->gmcSortPipeline);
        vkCmdBindDescriptorSets(r->gmcCommand,VK_PIPELINE_BIND_POINT_COMPUTE,r->gmcSortPipelineLayout,0,1,&r->gmcSortDescriptorSet,0,nullptr);
        for(uint32_t stageSize=2;stageSize<=32768u;stageSize<<=1u){
            for(uint32_t distance=stageSize>>1u;distance>0u;distance>>=1u){
                GmcSortParams sp{stageSize,distance,1u};
                vkCmdPushConstants(r->gmcCommand,r->gmcSortPipelineLayout,VK_SHADER_STAGE_COMPUTE_BIT,0,sizeof(sp),&sp);
                vkCmdDispatch(r->gmcCommand,128,1,1);
        ++sortDispatchCount;
                vkCmdPipelineBarrier(r->gmcCommand,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,0,0,nullptr,1,&sortBarrier,0,nullptr);
            }
        }
    }else{
        vkCmdBindPipeline(r->gmcCommand,VK_PIPELINE_BIND_POINT_COMPUTE,r->gmcSortLocalPipeline);
        vkCmdBindDescriptorSets(r->gmcCommand,VK_PIPELINE_BIND_POINT_COMPUTE,r->gmcSortPipelineLayout,0,1,&r->gmcSortDescriptorSet,0,nullptr);
        GmcSortLocalParams localSortParams{256u,1u,0u};
        vkCmdPushConstants(r->gmcCommand,r->gmcSortPipelineLayout,VK_SHADER_STAGE_COMPUTE_BIT,0,sizeof(localSortParams),&localSortParams);
        vkCmdDispatch(r->gmcCommand,128,1,1);
                ++sortDispatchCount;
        vkCmdPipelineBarrier(r->gmcCommand,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,0,0,nullptr,1,&sortBarrier,0,nullptr);

        for(uint32_t stageSize=512u;stageSize<=32768u;stageSize<<=1u){
            vkCmdBindPipeline(r->gmcCommand,VK_PIPELINE_BIND_POINT_COMPUTE,r->gmcSortPipeline);
            vkCmdBindDescriptorSets(r->gmcCommand,VK_PIPELINE_BIND_POINT_COMPUTE,r->gmcSortPipelineLayout,0,1,&r->gmcSortDescriptorSet,0,nullptr);
            for(uint32_t distance=stageSize>>1u;distance>=256u;distance>>=1u){
                GmcSortParams sp{stageSize,distance,1u};
                vkCmdPushConstants(r->gmcCommand,r->gmcSortPipelineLayout,VK_SHADER_STAGE_COMPUTE_BIT,0,sizeof(sp),&sp);
                vkCmdDispatch(r->gmcCommand,128,1,1);
                ++sortDispatchCount;
                vkCmdPipelineBarrier(r->gmcCommand,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,0,0,nullptr,1,&sortBarrier,0,nullptr);
            }
            vkCmdBindPipeline(r->gmcCommand,VK_PIPELINE_BIND_POINT_COMPUTE,r->gmcSortLocalPipeline);
            vkCmdBindDescriptorSets(r->gmcCommand,VK_PIPELINE_BIND_POINT_COMPUTE,r->gmcSortPipelineLayout,0,1,&r->gmcSortDescriptorSet,0,nullptr);
            localSortParams={stageSize,1u,1u};
            vkCmdPushConstants(r->gmcCommand,r->gmcSortPipelineLayout,VK_SHADER_STAGE_COMPUTE_BIT,0,sizeof(localSortParams),&localSortParams);
            vkCmdDispatch(r->gmcCommand,128,1,1);
                ++sortDispatchCount;
            vkCmdPipelineBarrier(r->gmcCommand,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,0,0,nullptr,1,&sortBarrier,0,nullptr);
        }
    }
    if(r->gmcTimestampPool)vkCmdWriteTimestamp(r->gmcCommand,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,r->gmcTimestampPool,4);
    vkCmdBindPipeline(r->gmcCommand,VK_PIPELINE_BIND_POINT_COMPUTE,r->gmcSelectPipeline);
    vkCmdBindDescriptorSets(r->gmcCommand,VK_PIPELINE_BIND_POINT_COMPUTE,r->gmcSelectPipelineLayout,0,1,&r->gmcSelectDescriptorSet,0,nullptr);
    GmcSelectParams sp{halfWidth,halfHeight,32768};
    vkCmdPushConstants(r->gmcCommand,r->gmcSelectPipelineLayout,VK_SHADER_STAGE_COMPUTE_BIT,0,sizeof(sp),&sp);
    vkCmdDispatch(r->gmcCommand,2,1,1);
    if(r->gmcTimestampPool)vkCmdWriteTimestamp(r->gmcCommand,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,r->gmcTimestampPool,5);
    VkBufferMemoryBarrier selectedReady{VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER};
    selectedReady.srcAccessMask=VK_ACCESS_SHADER_WRITE_BIT; selectedReady.dstAccessMask=VK_ACCESS_SHADER_READ_BIT;
    selectedReady.srcQueueFamilyIndex=VK_QUEUE_FAMILY_IGNORED; selectedReady.dstQueueFamilyIndex=VK_QUEUE_FAMILY_IGNORED;
    selectedReady.buffer=r->gmcPoints[slot].handle; selectedReady.offset=0; selectedReady.size=r->gmcPoints[slot].size;
    vkCmdPipelineBarrier(r->gmcCommand,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,0,0,nullptr,1,&selectedReady,0,nullptr);

    uint32_t pyramidDispatchCount=0;
    for(int level=1;level<levels;level++){
        GmcPyrdownParams pp{widths[level-1],heights[level-1],widths[level],heights[level],
            offsets[level-1],offsets[level]};
        vkCmdBindPipeline(r->gmcCommand,VK_PIPELINE_BIND_POINT_COMPUTE,r->gmcPyrdownPipeline);
        vkCmdBindDescriptorSets(r->gmcCommand,VK_PIPELINE_BIND_POINT_COMPUTE,r->gmcPyrdownPipelineLayout,0,1,
            &r->gmcPyrdownDescriptorSet,0,nullptr);
        vkCmdPushConstants(r->gmcCommand,r->gmcPyrdownPipelineLayout,VK_SHADER_STAGE_COMPUTE_BIT,0,sizeof(pp),&pp);
        vkCmdDispatch(r->gmcCommand,(widths[level]+15)/16,(heights[level]+15)/16,1);
        ++pyramidDispatchCount;
        pyramidReady.srcAccessMask=VK_ACCESS_SHADER_WRITE_BIT;
        pyramidReady.dstAccessMask=VK_ACCESS_SHADER_READ_BIT;
        vkCmdPipelineBarrier(r->gmcCommand,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            0,0,nullptr,1,&pyramidReady,0,nullptr);
    }

    if(r->gmcTimestampPool)vkCmdWriteTimestamp(r->gmcCommand,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,r->gmcTimestampPool,6);

    uint32_t scharrDispatchCount=0;
    for(int level=0;level<levels;level++){
        GmcScharrParams sp{widths[level],heights[level],offsets[level],offsets[level]};
        vkCmdBindPipeline(r->gmcCommand,VK_PIPELINE_BIND_POINT_COMPUTE,r->gmcScharrPipeline);
        vkCmdBindDescriptorSets(r->gmcCommand,VK_PIPELINE_BIND_POINT_COMPUTE,r->gmcScharrPipelineLayout,0,1,
            &r->gmcScharrDescriptorSet,0,nullptr);
        vkCmdPushConstants(r->gmcCommand,r->gmcScharrPipelineLayout,VK_SHADER_STAGE_COMPUTE_BIT,0,sizeof(sp),&sp);
        vkCmdDispatch(r->gmcCommand,(widths[level]+15)/16,(heights[level]+15)/16,1);
        ++scharrDispatchCount;
    }

    if(r->gmcTimestampPool)vkCmdWriteTimestamp(r->gmcCommand,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,r->gmcTimestampPool,7);

    uint32_t lkDispatchCount=0;
    uint32_t lkPointCount=0;
    if(runLk){
        VkBufferMemoryBarrier previousBarriers[3]{};
        Buffer* previousBuffers[3]={&r->gmcPyramid[previousSlot],&r->gmcGradients[previousSlot],&r->gmcPoints[previousSlot]};
        for(int i=0;i<3;i++){
            auto& barrier=previousBarriers[i]; barrier.sType=VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER;
            barrier.srcAccessMask=VK_ACCESS_SHADER_WRITE_BIT; barrier.dstAccessMask=VK_ACCESS_SHADER_READ_BIT;
            barrier.srcQueueFamilyIndex=VK_QUEUE_FAMILY_IGNORED; barrier.dstQueueFamilyIndex=VK_QUEUE_FAMILY_IGNORED;
            barrier.buffer=previousBuffers[i]->handle; barrier.offset=0; barrier.size=previousBuffers[i]->size;
        }
        vkCmdPipelineBarrier(r->gmcCommand,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            0,0,nullptr,3,previousBarriers,0,nullptr);
        GmcLkParams lp{};
        for(int level=0;level<levels;level++){
            lp.widths[level]=widths[level]; lp.heights[level]=heights[level]; lp.offsets[level]=offsets[level];
        }
        lp.levels=levels; lp.pointCount=r->gmcPointCounts[previousSlot]; lkPointCount=lp.pointCount; lp.tileCache=r->gmcLkTileMode; lp.vectorizedLoads=r->gmcLkVectorizedLoads; lp.earlyExitMode=r->gmcLkEarlyExit; lp.metricsEnabled=env->GetArrayLength(flowOutput)>=3600?1:0;
        vkCmdBindPipeline(r->gmcCommand,VK_PIPELINE_BIND_POINT_COMPUTE,
            r->gmcLkMode==1?r->gmcLkSubgroupPipeline:(r->gmcLkWorkgroupSize==32?r->gmcLk32Pipeline:(r->gmcLkWorkgroupSize==128?r->gmcLk128Pipeline:r->gmcLkPipeline)));
        vkCmdBindDescriptorSets(r->gmcCommand,VK_PIPELINE_BIND_POINT_COMPUTE,r->gmcLkPipelineLayout,0,1,
            &r->gmcLkDescriptorSet,0,nullptr);
        vkCmdPushConstants(r->gmcCommand,r->gmcLkPipelineLayout,VK_SHADER_STAGE_COMPUTE_BIT,0,sizeof(lp),&lp);
        if(lp.pointCount>0){
            vkCmdDispatch(r->gmcCommand,lp.pointCount,1,1);
            ++lkDispatchCount;
        }
        VkBufferMemoryBarrier flowReady{VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER};
        flowReady.srcAccessMask=VK_ACCESS_SHADER_WRITE_BIT|VK_ACCESS_TRANSFER_WRITE_BIT; flowReady.dstAccessMask=VK_ACCESS_HOST_READ_BIT;
        flowReady.srcQueueFamilyIndex=VK_QUEUE_FAMILY_IGNORED; flowReady.dstQueueFamilyIndex=VK_QUEUE_FAMILY_IGNORED;
        flowReady.buffer=r->gmcFlow.handle; flowReady.offset=0; flowReady.size=r->gmcFlow.size;
        vkCmdPipelineBarrier(r->gmcCommand,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT|VK_PIPELINE_STAGE_TRANSFER_BIT,VK_PIPELINE_STAGE_HOST_BIT,
            0,0,nullptr,1,&flowReady,0,nullptr);
    }

    // The compact stage owns this counter. Make its final shader/transfer write
    // visible to the host independently of whether LK ran on this frame.
    VkBufferMemoryBarrier candidateCountHostRead{VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER};
    candidateCountHostRead.srcAccessMask=VK_ACCESS_SHADER_WRITE_BIT|VK_ACCESS_TRANSFER_WRITE_BIT;
    candidateCountHostRead.dstAccessMask=VK_ACCESS_HOST_READ_BIT;
    candidateCountHostRead.srcQueueFamilyIndex=VK_QUEUE_FAMILY_IGNORED;
    candidateCountHostRead.dstQueueFamilyIndex=VK_QUEUE_FAMILY_IGNORED;
    candidateCountHostRead.buffer=r->gmcCandidateCount.handle;
    candidateCountHostRead.offset=0;
    candidateCountHostRead.size=sizeof(uint32_t);
    vkCmdPipelineBarrier(r->gmcCommand,
        VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT|VK_PIPELINE_STAGE_TRANSFER_BIT,
        VK_PIPELINE_STAGE_HOST_BIT,0,0,nullptr,1,&candidateCountHostRead,0,nullptr);

    if(r->gmcTimestampPool)vkCmdWriteTimestamp(r->gmcCommand,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,r->gmcTimestampPool,8);
    VkBufferMemoryBarrier hostRead{VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER};
    hostRead.srcAccessMask=VK_ACCESS_SHADER_WRITE_BIT|VK_ACCESS_TRANSFER_WRITE_BIT; hostRead.dstAccessMask=VK_ACCESS_HOST_READ_BIT;
    hostRead.srcQueueFamilyIndex=VK_QUEUE_FAMILY_IGNORED; hostRead.dstQueueFamilyIndex=VK_QUEUE_FAMILY_IGNORED;
    hostRead.buffer=r->gmcFlow.handle; hostRead.offset=0; hostRead.size=r->gmcFlow.size;
    if(runLk) vkCmdPipelineBarrier(r->gmcCommand,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT|VK_PIPELINE_STAGE_TRANSFER_BIT,VK_PIPELINE_STAGE_HOST_BIT,0,0,nullptr,1,&hostRead,0,nullptr);
    vr=vkEndCommandBuffer(r->gmcCommand);
    if(vr!=VK_SUCCESS){r->gmcError=vkError("vkEndCommandBuffer(GMC)",vr);return false;}
    hostCommandEnded=std::chrono::steady_clock::now();
    VkSubmitInfo submit{VK_STRUCTURE_TYPE_SUBMIT_INFO}; submit.commandBufferCount=1; submit.pCommandBuffers=&r->gmcCommand;
    const auto gmcQueueLockWaitStart=std::chrono::steady_clock::now();
    std::unique_lock<std::mutex> gmcQueueLock(queueSubmitMutexFor(r,r->queue));
    const auto gmcQueueLockAcquired=std::chrono::steady_clock::now();
    vr=vkQueueSubmit(r->queue,1,&submit,r->gmcFence);
    const auto gmcSubmitReturned=std::chrono::steady_clock::now();
    gmcQueueLock.unlock();
    if(vr!=VK_SUCCESS){r->gmcError=vkError("vkQueueSubmit(GMC)",vr);return false;}
    const auto gmcFenceWaitStarted=std::chrono::steady_clock::now();
    vr=vkWaitForFences(r->device,1,&r->gmcFence,VK_TRUE,UINT64_MAX);
    const auto gmcFenceWaitEnded=std::chrono::steady_clock::now();
    if(vr!=VK_SUCCESS){r->gmcError=vkError("vkWaitForFences(GMC compute)",vr);return false;}
    {
        std::lock_guard<std::mutex> traceLock(r->gpuTraceMutex);
        r->lastGmcQueueLockWaitMs=std::chrono::duration<double,std::milli>(gmcQueueLockAcquired-gmcQueueLockWaitStart).count();
        r->lastGmcSubmitCallMs=std::chrono::duration<double,std::milli>(gmcSubmitReturned-gmcQueueLockAcquired).count();
        r->lastGmcFenceWaitMs=std::chrono::duration<double,std::milli>(gmcFenceWaitEnded-gmcFenceWaitStarted).count();
    }
    hostFenceSignaled=std::chrono::steady_clock::now();
    if(!invalidate(r,r->gmcCandidateCount,&r->gmcError))return false;
    const uint32_t rawCandidateCount=*static_cast<const uint32_t*>(r->gmcCandidateCount.mapped);
    // Select clamps the raw counter to the 32768-entry buffer, then writes
    // min(clampedCount, 128) finite XY records and NaN-pads only the remainder.
    const uint32_t clampedCandidateCount=std::min(rawCandidateCount,32768u);
    const int finiteSelectedPoints=static_cast<int>(std::min(clampedCandidateCount,128u));
    if(r->gmcTimestampPool){
        uint64_t timestamps[9]{};
        vr=vkGetQueryPoolResults(r->device,r->gmcTimestampPool,0,9,sizeof(timestamps),timestamps,sizeof(uint64_t),VK_QUERY_RESULT_64_BIT);
        if(vr==VK_SUCCESS){
            {
                std::lock_guard<std::mutex> traceLock(r->gpuTraceMutex);
                r->lastGmcGpuStartTick=timestamps[0];
                r->lastGmcGpuEndTick=timestamps[8];
                r->lastGmcGpuTimestampsValid=true;
            }
            recordGpuInterval(r,true,frameSequenceNumber,timestamps[0],timestamps[8],r->gmcTimestampValidBits,
                r->gmcTimestampPeriodNs,gmcQueueLockAcquired,gmcSubmitReturned,
                gmcFenceWaitStarted,gmcFenceWaitEnded);
            auto elapsedMs=[&](uint32_t a,uint32_t b){
                uint64_t delta=timestamps[b]-timestamps[a];
                if(r->gmcTimestampValidBits<64)delta&=((uint64_t(1)<<r->gmcTimestampValidBits)-1u);
                return double(delta)*r->gmcTimestampPeriodNs/1.0e6;
            };
            std::ostringstream timing;
            timing.setf(std::ios::fixed); timing.precision(3);
            timing << "gpuSubmit=ok;gpuFence=signaled;gpuTimestampMs=total:" << elapsedMs(0,8) << ",half:" << elapsedMs(0,1)
                   << ",cornerResponse:" << elapsedMs(1,2)
                   << ",compact:" << elapsedMs(2,3)
                   << ",sorting:" << elapsedMs(3,4)
                   << ",select:" << elapsedMs(4,5)
                   << ",pyramid:" << elapsedMs(5,6)
                   << ",scharr:" << elapsedMs(6,7)
                   << ",lk:" << elapsedMs(7,8)
                   << ";lkExecuted=" << (lkDispatchCount>0?"yes":"no")
                   << ";lkPoints=" << lkPointCount
                   << ";lkSkipReason=" << (runLk ? "none" : lkSkipReason)
                   << ";previousPointCount=" << (previousSlot >= 0 ? r->gmcPointCounts[previousSlot] : 0)
                   << ";currentSelectedPoints=" << (selectedCount ? *selectedCount : 0)
                   << ";rawCandidateCount=" << rawCandidateCount
                   << ";clampedCandidateCount=" << clampedCandidateCount
                   << ";finiteSelectedPoints=" << finiteSelectedPoints
                   << ";dispatches=half:1,cornerResponse:1,compact:1,sort:" << sortDispatchCount
                   << ",select:1,pyramid:" << pyramidDispatchCount
                   << ",scharr:" << scharrDispatchCount << ",lk:" << lkDispatchCount
                   << ";sortMode=" << r->gmcSortMode
                   << ";pyramidLevels=" << levels << ";scharrLevels=" << levels;
            r->lastGmcGpuTimings=timing.str();
        }else r->lastGmcGpuTimings="gpuTimestamp=read-failed:"+std::to_string(static_cast<int>(vr));
    }else r->lastGmcGpuTimings="gpuTimestamp=unsupported";
    hostQueryReadback=std::chrono::steady_clock::now();
    auto hostMs=[](auto a,auto b){return std::chrono::duration<double,std::milli>(b-a).count();};
    { std::ostringstream host; host.setf(std::ios::fixed); host.precision(3);
      host << ";hostMs=buffer_ensure:" << hostMs(hostStart,hostBuffersReady)
           << ",input_copy_flush:" << hostMs(hostBuffersReady,hostInputReady)
           << ",descriptor_update:" << hostMs(hostInputReady,hostDescriptorsReady)
           << ",pre_command_sync:" << hostMs(hostDescriptorsReady,hostCommandStart)
           << ",command_record:" << hostMs(hostCommandStart,hostCommandEnded)
           << ",submit_fence_wait:" << hostMs(hostCommandEnded,hostFenceSignaled)
           << ",query_readback:" << hostMs(hostFenceSignaled,hostQueryReadback)
           << ",total:" << hostMs(hostStart,hostQueryReadback);
      r->lastGmcGpuTimings += host.str();
    }
    {
        std::ostringstream analysis;
        analysis.setf(std::ios::fixed); analysis.precision(4);
        analysis << ";analysisGrid=" << halfWidth << "x" << halfHeight
                 << ";sourceGrid=" << width << "x" << height
                 << ";flowToHalfScale=" << flowToHalfScaleX << "," << flowToHalfScaleY;
        r->lastGmcGpuTimings += analysis.str();
    }
    if(runLk&&!invalidate(r,r->gmcFlow,&r->gmcError))return false;
    int validFlowCount=0;
    std::array<jfloat,3600> flowValues{};
    if(runLk){
        std::memcpy(flowValues.data(),r->gmcFlow.mapped,size_t(r->gmcPointCounts[previousSlot])*5u*sizeof(jfloat));
        if(env->GetArrayLength(flowOutput)>=3600)
            std::memcpy(flowValues.data()+2000,static_cast<const jfloat*>(r->gmcFlow.mapped)+2000,1600u*sizeof(jfloat));
        for(int i=0;i<r->gmcPointCounts[previousSlot];i++) {
            const size_t base=size_t(i)*5u;
            // Rust GMC consumes nominal half-resolution coordinates. Convert adaptive-grid
            // LK points back to that coordinate system before its existing full-res x2 warp.
            flowValues[base+0u]*=flowToHalfScaleX;
            flowValues[base+1u]*=flowToHalfScaleY;
            flowValues[base+2u]*=flowToHalfScaleX;
            flowValues[base+3u]*=flowToHalfScaleY;
            if(flowValues[base+4u]>0.5f) validFlowCount++;
        }
    }
    env->SetFloatArrayRegion(flowOutput,0,env->GetArrayLength(flowOutput)>=3600?3600:2000,flowValues.data());
    if(env->ExceptionCheck())return false;
    // Only the compacted finite prefix is dispatched by LK on the next frame.
    // The Rust output ABI remains fixed at 128 * 5 floats; unused records stay zero.
    r->gmcPointCounts[slot]=finiteSelectedPoints;
    r->gmcLevelCounts[slot]=levels;
    for(int level=0;level<levels;level++){
        r->gmcPyramidWidths[slot][level]=widths[level];
        r->gmcPyramidHeights[slot][level]=heights[level];
        r->gmcPyramidOffsets[slot][level]=offsets[level];
    }
    r->gmcPreviousSlot=slot;
    if(selectedCount)*selectedCount=validFlowCount;
    return true;
}

bool dispatchResources(Runtime* r,Buffer& input,Buffer& output,VkDescriptorSet descriptorSet,
    VkCommandBuffer command,VkFence fence,const Params& p,uint32_t inputBytes,
    jfloatArray outputArray,JNIEnv* env,std::string* errorOut,PreprocessSlot* slot=nullptr) {
    std::string& error=errorOut?*errorOut:r->error;
    error.clear();
    if(slot && slot->timestampPool) {
        std::lock_guard<std::mutex> traceLock(r->gpuTraceMutex);
        r->lastYoloGpuStartTick=0; r->lastYoloGpuEndTick=0; r->lastYoloGpuTimestampsValid=false;
    }
    const uint64_t pixels=uint64_t(p.targetWidth)*p.targetHeight;
    const uint64_t outputBytes=pixels*3*sizeof(float);
    if(inputBytes==0) { error="Empty Vulkan input"; return false; }
    if(outputBytes>std::numeric_limits<uint32_t>::max() || inputBytes>std::numeric_limits<uint32_t>::max()) {error="Vulkan buffer size overflow";return false;}
    if(!ensureBuffer(r,&input,inputBytes,0,errorOut)||!ensureBuffer(r,&output,outputBytes,0,errorOut)) return false;
    VkResult vr=vkWaitForFences(r->device,1,&fence,VK_TRUE,UINT64_MAX);
    if(vr!=VK_SUCCESS){error=vkError("vkWaitForFences(preprocess)",vr);if(slot){std::lock_guard<std::mutex> stateLock(r->preprocessSlotsMutex);slot->state=PreprocessSlotState::FAILED;}return false;}
    updateDescriptors(r,descriptorSet,input,output);
    if(!flush(r,input,errorOut)) return false;
    vr=vkResetCommandBuffer(command,0);
    if(vr!=VK_SUCCESS){error=vkError("vkResetCommandBuffer(preprocess)",vr);if(slot){std::lock_guard<std::mutex> stateLock(r->preprocessSlotsMutex);slot->state=PreprocessSlotState::FAILED;}return false;}
    VkCommandBufferBeginInfo begin{VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO}; begin.flags=VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
    vr=vkBeginCommandBuffer(command,&begin);
    if(vr!=VK_SUCCESS){error=vkError("vkBeginCommandBuffer(preprocess)",vr);if(slot){std::lock_guard<std::mutex> stateLock(r->preprocessSlotsMutex);slot->state=PreprocessSlotState::FAILED;}return false;}
    if(slot && slot->timestampPool) {
        vkCmdResetQueryPool(command,slot->timestampPool,0,2);
        vkCmdWriteTimestamp(command,VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,slot->timestampPool,0);
    }
    VkBufferMemoryBarrier inputBarrier{VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER};
    inputBarrier.srcAccessMask=VK_ACCESS_HOST_WRITE_BIT;
    inputBarrier.dstAccessMask=VK_ACCESS_SHADER_READ_BIT;
    inputBarrier.srcQueueFamilyIndex=VK_QUEUE_FAMILY_IGNORED;
    inputBarrier.dstQueueFamilyIndex=VK_QUEUE_FAMILY_IGNORED;
    inputBarrier.buffer=input.handle; inputBarrier.offset=0; inputBarrier.size=inputBytes;
    VkBufferMemoryBarrier outputInitBarrier{VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER};
    outputInitBarrier.srcAccessMask=VK_ACCESS_HOST_WRITE_BIT;
    outputInitBarrier.dstAccessMask=VK_ACCESS_SHADER_WRITE_BIT;
    outputInitBarrier.srcQueueFamilyIndex=VK_QUEUE_FAMILY_IGNORED;
    outputInitBarrier.dstQueueFamilyIndex=VK_QUEUE_FAMILY_IGNORED;
    outputInitBarrier.buffer=output.handle; outputInitBarrier.offset=0; outputInitBarrier.size=output.size;
    VkBufferMemoryBarrier hostBarriers[2]={inputBarrier,outputInitBarrier};
    vkCmdPipelineBarrier(command,VK_PIPELINE_STAGE_HOST_BIT,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,0,0,nullptr,2,hostBarriers,0,nullptr);
    vkCmdBindPipeline(command,VK_PIPELINE_BIND_POINT_COMPUTE,r->pipeline);
    vkCmdBindDescriptorSets(command,VK_PIPELINE_BIND_POINT_COMPUTE,r->pipelineLayout,0,1,&descriptorSet,0,nullptr);
    vkCmdPushConstants(command,r->pipelineLayout,VK_SHADER_STAGE_COMPUTE_BIT,0,sizeof(Params),&p);
    vkCmdDispatch(command,(p.targetWidth+15)/16,(p.targetHeight+15)/16,1);
    if(slot && slot->timestampPool)
        vkCmdWriteTimestamp(command,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,slot->timestampPool,1);
    VkBufferMemoryBarrier barrier{VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER};
    barrier.srcAccessMask=VK_ACCESS_SHADER_WRITE_BIT; barrier.dstAccessMask=VK_ACCESS_HOST_READ_BIT;
    barrier.srcQueueFamilyIndex=VK_QUEUE_FAMILY_IGNORED; barrier.dstQueueFamilyIndex=VK_QUEUE_FAMILY_IGNORED;
    barrier.buffer=output.handle; barrier.offset=0; barrier.size=output.size;
    vkCmdPipelineBarrier(command,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_PIPELINE_STAGE_HOST_BIT,0,0,nullptr,1,&barrier,0,nullptr);
    vr=vkEndCommandBuffer(command);
    if(vr!=VK_SUCCESS){error=vkError("vkEndCommandBuffer(preprocess)",vr);if(slot){std::lock_guard<std::mutex> stateLock(r->preprocessSlotsMutex);slot->state=PreprocessSlotState::FAILED;}return false;}
    vr=vkResetFences(r->device,1,&fence);
    if(vr!=VK_SUCCESS){
        error=vkError("vkResetFences(preprocess)",vr);
        if(slot){std::lock_guard<std::mutex> stateLock(r->preprocessSlotsMutex);slot->state=PreprocessSlotState::FAILED;}
        return false;
    }
    if(slot) {
        std::lock_guard<std::mutex> stateLock(r->preprocessSlotsMutex);
        if(slot->state!=PreprocessSlotState::FILLING){error="Preprocess slot transition FILLING->IN_FLIGHT rejected";slot->state=PreprocessSlotState::FAILED;return false;}
        slot->state=PreprocessSlotState::IN_FLIGHT;
    }
    VkSubmitInfo submit{VK_STRUCTURE_TYPE_SUBMIT_INFO}; submit.commandBufferCount=1; submit.pCommandBuffers=&command;
    VkQueue yoloSubmitQueue=r->isolatedPreprocessQueue;
    const auto yoloQueueLockWaitStart=std::chrono::steady_clock::now();
    std::unique_lock<std::mutex> yoloQueueLock(queueSubmitMutexFor(r,yoloSubmitQueue));
    const auto yoloQueueLockAcquired=std::chrono::steady_clock::now();
    vr=vkQueueSubmit(yoloSubmitQueue,1,&submit,fence);
    const auto yoloSubmitReturned=std::chrono::steady_clock::now();
    yoloQueueLock.unlock();
    if(vr!=VK_SUCCESS){
        error=vkError("vkQueueSubmit(preprocess)",vr);
        if(slot){std::lock_guard<std::mutex> stateLock(r->preprocessSlotsMutex);slot->state=PreprocessSlotState::FAILED;}
        return false;
    }
    const auto yoloFenceWaitStarted=std::chrono::steady_clock::now();
    vr=vkWaitForFences(r->device,1,&fence,VK_TRUE,UINT64_MAX);
    const auto yoloFenceWaitEnded=std::chrono::steady_clock::now();
    if(vr!=VK_SUCCESS){
        error=vkError("vkWaitForFences(preprocess complete)",vr);
        if(slot){std::lock_guard<std::mutex> stateLock(r->preprocessSlotsMutex);slot->state=PreprocessSlotState::FAILED;}
        return false;
    }
    {
        std::lock_guard<std::mutex> traceLock(r->gpuTraceMutex);
        r->lastYoloQueueLockWaitMs=std::chrono::duration<double,std::milli>(yoloQueueLockAcquired-yoloQueueLockWaitStart).count();
        r->lastYoloSubmitCallMs=std::chrono::duration<double,std::milli>(yoloSubmitReturned-yoloQueueLockAcquired).count();
        r->lastYoloFenceWaitMs=std::chrono::duration<double,std::milli>(yoloFenceWaitEnded-yoloFenceWaitStarted).count();
        r->lastYoloTimestampValidBits=r->isolatedPreprocessTimestampValidBits;
        r->lastYoloQueueFamily=r->isolatedPreprocessQueueFamily;
    }
    if(slot && slot->timestampPool) {
        uint64_t timestamps[2]{};
        vr=vkGetQueryPoolResults(r->device,slot->timestampPool,0,2,sizeof(timestamps),timestamps,sizeof(uint64_t),VK_QUERY_RESULT_64_BIT);
        if(vr==VK_SUCCESS) {
            {
                std::lock_guard<std::mutex> traceLock(r->gpuTraceMutex);
                r->lastYoloGpuStartTick=timestamps[0];
                r->lastYoloGpuEndTick=timestamps[1];
                r->lastYoloGpuTimestampsValid=true;
            }
            recordGpuInterval(r,false,slot?slot->sequenceNumber:-1,timestamps[0],timestamps[1],
                r->isolatedPreprocessTimestampValidBits,
                r->computeTimestampPeriodNs,yoloQueueLockAcquired,yoloSubmitReturned,
                yoloFenceWaitStarted,yoloFenceWaitEnded);
        }
    }
    if(!invalidate(r,output,errorOut)){
        if(slot){std::lock_guard<std::mutex> stateLock(r->preprocessSlotsMutex);slot->state=PreprocessSlotState::FAILED;}
        return false;
    }
    if(slot) {
        std::lock_guard<std::mutex> stateLock(r->preprocessSlotsMutex);
        if(slot->state!=PreprocessSlotState::IN_FLIGHT){error="Preprocess slot transition IN_FLIGHT->READY rejected";slot->state=PreprocessSlotState::FAILED;return false;}
        slot->state=PreprocessSlotState::READY;
    }
    if(outputArray){ if(!env)return false; env->SetFloatArrayRegion(outputArray,0,static_cast<jsize>(pixels*3),static_cast<const jfloat*>(output.mapped)); return !env->ExceptionCheck(); }
    return true;
}

bool dispatch(Runtime* r,const Params& p,uint32_t inputBytes,jfloatArray outputArray,JNIEnv* env,std::string* errorOut=nullptr) {
    return dispatchResources(r,r->input,r->output,r->descriptorSet,r->command,r->fence,
        p,inputBytes,outputArray,env,errorOut,nullptr);
}
void letterbox(Params* p) {
    int ow=(p->rotation==90||p->rotation==270)?p->height:p->width;
    int oh=(p->rotation==90||p->rotation==270)?p->width:p->height;
    float scale=std::min(float(p->targetWidth)/ow,float(p->targetHeight)/oh);
    p->resizedWidth=std::max(1,std::min(p->targetWidth,int(std::floor(ow*scale+0.5f))));
    p->resizedHeight=std::max(1,std::min(p->targetHeight,int(std::floor(oh*scale+0.5f))));
    p->left=(p->targetWidth-p->resizedWidth)/2; p->top=(p->targetHeight-p->resizedHeight)/2;
}



struct Yuv420Input{
const uint8_t* y;jint yPosition,yLimit;jlong yCapacity;jint yRow,yPixel;
const uint8_t* u;jint uPosition,uLimit;jlong uCapacity;jint uRow,uPixel;
const uint8_t* v;jint vPosition,vLimit;jlong vCapacity;jint vRow,vPixel;
jint width,height,rotation;float pad;
};

bool runVulkanYuyvToTensor(Runtime* r,const uint8_t* input,size_t inputBytes,
    int width,int height,int rowStride,int rotation,int inputSize,float pad) {
    if(!r)return false;
    r->preprocessError.clear();
    if(!input||(inputSize!=960&&inputSize!=1024&&inputSize!=1280)||width<=0||height<=0||(width&1)||
       width>INT32_MAX/2||rowStride<width*2||
       (rotation!=0&&rotation!=90&&rotation!=180&&rotation!=270)||
       !std::isfinite(pad)||pad<0.f||pad>1.f) {
        if(r)r->preprocessError="Invalid Vulkan packed YUYV input";
        return false;
    }
    const uint64_t required=uint64_t(height-1)*uint64_t(rowStride)+uint64_t(width)*2u;
    if(required>inputBytes||required>UINT32_MAX) {
        r->preprocessError="Packed YUYV input is shorter than its declared dimensions/stride";
        return false;
    }
    Params p{};
    p.width=width;p.height=height;p.yStride=rowStride;p.yPixel=2;
    p.targetWidth=inputSize;p.targetHeight=inputSize;p.rotation=rotation;
    p.packedYuyv=1;p.packedStride=rowStride;p.packedOffset=0;p.pad=pad;
    letterbox(&p);
    if(!ensureBuffer(r,&r->input,static_cast<size_t>(required),0,&r->preprocessError))return false;
    std::memcpy(r->input.mapped,input,static_cast<size_t>(required));
    return dispatch(r,p,static_cast<uint32_t>(required),nullptr,nullptr,&r->preprocessError);
}

bool runVulkanYuv420ToTensor(Runtime* r,const Yuv420Input& f,int inputSize) {
    if(!r)return false;
    r->preprocessError.clear();
    if(!f.y||!f.u||!f.v||(inputSize!=960&&inputSize!=1024&&inputSize!=1280)||f.width<=0||f.height<=0||
       (f.rotation!=0&&f.rotation!=90&&f.rotation!=180&&f.rotation!=270)){r->preprocessError="Invalid Vulkan YUV420 input";return false;}
    const int cw=(f.width+1)/2,ch=(f.height+1)/2;
    auto fits=[](jint pos,jint lim,jlong cap,int w,int h,int row,int pixel){
        if(pos<0||lim<pos||lim>cap||w<=0||h<=0||row<=0||pixel<=0)return false;
        jlong extent=jlong(w-1)*pixel+1;
        return extent<=row&&jlong(pos)+jlong(h-1)*row+extent<=lim;
    };
    if(!fits(f.yPosition,f.yLimit,f.yCapacity,f.width,f.height,f.yRow,f.yPixel)||
       !fits(f.uPosition,f.uLimit,f.uCapacity,cw,ch,f.uRow,f.uPixel)||
       !fits(f.vPosition,f.vLimit,f.vCapacity,cw,ch,f.vRow,f.vPixel)){r->preprocessError="Invalid YUV420 plane bounds";return false;}
    const uint64_t ys=uint64_t(f.yLimit-f.yPosition),us=uint64_t(f.uLimit-f.uPosition),vs=uint64_t(f.vLimit-f.vPosition),total=ys+us+vs;
    if(!total||total>UINT32_MAX||ys>INT32_MAX||ys+us>INT32_MAX){r->preprocessError="YUV420 input size overflow";return false;}
    Params p{};p.width=f.width;p.height=f.height;p.yStride=f.yRow;p.yPixel=f.yPixel;p.uStride=f.uRow;p.uPixel=f.uPixel;p.vStride=f.vRow;p.vPixel=f.vPixel;
    p.yOffset=0;p.uOffset=static_cast<int32_t>(ys);p.vOffset=static_cast<int32_t>(ys+us);p.targetWidth=inputSize;p.targetHeight=inputSize;p.rotation=f.rotation;p.pad=f.pad;letterbox(&p);
    if(!ensureBuffer(r,&r->input,total,0,&r->preprocessError))return false;
    auto* dst=static_cast<uint8_t*>(r->input.mapped);
    std::memcpy(dst,f.y+f.yPosition,ys);std::memcpy(dst+p.uOffset,f.u+f.uPosition,us);std::memcpy(dst+p.vOffset,f.v+f.vPosition,vs);
    return dispatch(r,p,static_cast<uint32_t>(total),nullptr,nullptr,&r->preprocessError);
}
bool runVulkanYuyvToSlot(Runtime* r,PreprocessSlot* slot,const uint8_t* input,size_t inputBytes,
    int width,int height,int rowStride,int rotation,int inputSize,float pad) {
    if(!r||!slot)return false;
    slot->error.clear();
    if(!input||(inputSize!=960&&inputSize!=1024&&inputSize!=1280)||width<=0||height<=0||(width&1)||
       width>INT32_MAX/2||rowStride<width*2||(rotation!=0&&rotation!=90&&rotation!=180&&rotation!=270)||
       !std::isfinite(pad)||pad<0.f||pad>1.f) {slot->error="Invalid Vulkan packed YUYV slot input";return false;}
    const uint64_t required=uint64_t(height-1)*uint64_t(rowStride)+uint64_t(width)*2u;
    if(required>inputBytes||required>UINT32_MAX){slot->error="Packed YUYV slot input is shorter than its declared dimensions/stride";return false;}
    Params p{};
    p.width=width;p.height=height;p.yStride=rowStride;p.yPixel=2;
    p.targetWidth=inputSize;p.targetHeight=inputSize;p.rotation=rotation;
    p.packedYuyv=1;p.packedStride=rowStride;p.packedOffset=0;p.pad=pad;letterbox(&p);
    if(!ensureBuffer(r,&slot->input,static_cast<size_t>(required),0,&slot->error))return false;
    std::memcpy(slot->input.mapped,input,static_cast<size_t>(required));
    return dispatchResources(r,slot->input,slot->output,slot->descriptorSet,slot->command,slot->fence,
        p,static_cast<uint32_t>(required),nullptr,nullptr,&slot->error,slot);
}

bool runVulkanYuv420ToSlot(Runtime* r,PreprocessSlot* slot,const Yuv420Input& f,int inputSize) {
    if(!r||!slot)return false;
    slot->error.clear();
    if(!f.y||!f.u||!f.v||(inputSize!=960&&inputSize!=1024&&inputSize!=1280)||f.width<=0||f.height<=0||
       (f.rotation!=0&&f.rotation!=90&&f.rotation!=180&&f.rotation!=270)){slot->error="Invalid Vulkan YUV420 slot input";return false;}
    const int cw=(f.width+1)/2,ch=(f.height+1)/2;
    auto fits=[](jint pos,jint lim,jlong cap,int w,int h,int row,int pixel){
        if(pos<0||lim<pos||lim>cap||w<=0||h<=0||row<=0||pixel<=0)return false;
        jlong extent=jlong(w-1)*pixel+1;
        return extent<=row&&jlong(pos)+jlong(h-1)*row+extent<=lim;
    };
    if(!fits(f.yPosition,f.yLimit,f.yCapacity,f.width,f.height,f.yRow,f.yPixel)||
       !fits(f.uPosition,f.uLimit,f.uCapacity,cw,ch,f.uRow,f.uPixel)||
       !fits(f.vPosition,f.vLimit,f.vCapacity,cw,ch,f.vRow,f.vPixel)){slot->error="Invalid YUV420 slot plane bounds";return false;}
    const uint64_t ys=uint64_t(f.yLimit-f.yPosition),us=uint64_t(f.uLimit-f.uPosition),vs=uint64_t(f.vLimit-f.vPosition),total=ys+us+vs;
    if(!total||total>UINT32_MAX||ys>INT32_MAX||ys+us>INT32_MAX){slot->error="YUV420 slot input size overflow";return false;}
    Params p{};
    p.width=f.width;p.height=f.height;p.yStride=f.yRow;p.yPixel=f.yPixel;p.uStride=f.uRow;p.uPixel=f.uPixel;p.vStride=f.vRow;p.vPixel=f.vPixel;
    p.yOffset=0;p.uOffset=static_cast<int32_t>(ys);p.vOffset=static_cast<int32_t>(ys+us);
    p.targetWidth=inputSize;p.targetHeight=inputSize;p.rotation=f.rotation;p.pad=f.pad;letterbox(&p);
    if(!ensureBuffer(r,&slot->input,total,0,&slot->error))return false;
    auto* dst=static_cast<uint8_t*>(slot->input.mapped);
    std::memcpy(dst,f.y+f.yPosition,ys);std::memcpy(dst+p.uOffset,f.u+f.uPosition,us);std::memcpy(dst+p.vOffset,f.v+f.vPosition,vs);
    return dispatchResources(r,slot->input,slot->output,slot->descriptorSet,slot->command,slot->fence,
        p,static_cast<uint32_t>(total),nullptr,nullptr,&slot->error,slot);
}
#if DRONEGCS_HAS_LITERT_CPP
using namespace litert;
std::string managedBufferTypeName(TensorBufferType type) {
    switch (type) {
        case TensorBufferType::kFastRpc: return "FastRPC";
        case TensorBufferType::kDmaBuf: return "DmaBuf";
        case TensorBufferType::kAhwb: return "AHWB";
        case TensorBufferType::kHostMemory: return "HostMemory";
        case TensorBufferType::kIon: return "ION";
        case TensorBufferType::kVulkanBuffer: return "VulkanBuffer";
        case TensorBufferType::kVulkanBufferPacked: return "VulkanBufferPacked";
        case TensorBufferType::kVulkanImageBuffer: return "VulkanImageBuffer";
        case TensorBufferType::kVulkanTexture: return "VulkanTexture";
        case TensorBufferType::kGlBuffer: return "GLBuffer";
        case TensorBufferType::kGlTexture: return "GLTexture";
        default: return "Other(" + std::to_string(static_cast<int>(type)) + ")";
    }
}
bool parseManagedBufferType(const char* name, TensorBufferType* type) {
    if (!name || !type) return false;
    if (std::strcmp(name, "FastRPC") == 0) {
        *type = TensorBufferType::kFastRpc;
        return true;
    }
    if (std::strcmp(name, "DmaBuf") == 0) {
        *type = TensorBufferType::kDmaBuf;
        return true;
    }
    return false;
}
uint64_t currentThreadCpuNs() {
    timespec value{};
    if (clock_gettime(CLOCK_THREAD_CPUTIME_ID, &value) != 0) return 0;
    return uint64_t(value.tv_sec) * 1000000000ull + uint64_t(value.tv_nsec);
}

struct ScopedFd {
    int value = -1;
    ~ScopedFd() { if (value >= 0) ::close(value); }
    ScopedFd() = default;
    ScopedFd(const ScopedFd&) = delete;
    ScopedFd& operator=(const ScopedFd&) = delete;
};

std::string runManagedTensorBufferQualification(
    const std::string& modelPath,
    const std::string& nativeLibraryDir,
    int inputSize,
    const float* tensorInput = nullptr,
    size_t tensorElements = 0,
    int vulkanRoute = 0,
    double vulkanPreprocessMs = 0.0,
    double vulkanThreadCpuMs = 0.0,
    const TensorBufferType* requestedInputType = nullptr) {
    using namespace litert;
    if (inputSize != 960 && inputSize != 1024 && inputSize != 1280) {
        return "FAIL | Unsupported input size; expected 960 or 1280";
    }
    std::vector<EnvironmentOptions::Option> environmentOptions;
    environmentOptions.emplace_back(EnvironmentOptions::Tag::kDispatchLibraryDir, nativeLibraryDir.c_str());
    environmentOptions.emplace_back(EnvironmentOptions::Tag::kCompilerPluginLibraryDir, nativeLibraryDir.c_str());
    EnvironmentOptions options(environmentOptions);
    auto environment = Environment::Create(options);
    if (!environment) return "FAIL | LiteRT Qualcomm environment creation failed";
    auto model = CompiledModel::Create(*environment, modelPath, HwAccelerators::kNpu);
    if (!model) return "FAIL | LiteRT YOLO11n NPU model compilation failed";
    auto delegated = model->IsNonCpuFullyAccelerated();
    if (!delegated || !*delegated) return "FAIL | YOLO11n is not verified as fully non-CPU accelerated";

    auto inputReq = model->GetInputBufferRequirements(0);
    auto outputReq = model->GetOutputBufferRequirements(0);
    if (!inputReq || !outputReq) return "FAIL | Input/output buffer requirements query failed";
    auto inputTypes = inputReq->SupportedTypes();
    auto outputTypes = outputReq->SupportedTypes();
    auto inputBytes = inputReq->BufferSize();
    auto outputBytes = outputReq->BufferSize();
    if (!inputTypes || !outputTypes || !inputBytes || !outputBytes) {
        return "FAIL | Incomplete input/output buffer requirements";
    }
    const auto supportedShared = [](const std::vector<TensorBufferType>& types) {
        return std::find(types.begin(), types.end(), TensorBufferType::kFastRpc) != types.end() ||
               std::find(types.begin(), types.end(), TensorBufferType::kDmaBuf) != types.end();
    };
    if (!supportedShared(*inputTypes) || !supportedShared(*outputTypes)) {
        return "UNSUPPORTED | Requirements do not advertise FastRPC/DmaBuf for both tensors";
    }

    auto outputType = model->GetOutputTensorType(0, 0);
    if (!outputType) return "FAIL | LiteRT output tensor type query failed";
    if (outputType->ElementType() != ElementType::Float32) {
        return "UNSUPPORTED | Managed qualification requires an FP32 model output";
    }
    auto modelOutputElements = outputType->Layout().NumElements();
    auto modelOutputBytes = outputType->Bytes();
    if (!modelOutputElements || !modelOutputBytes || *modelOutputElements == 0) {
        return "FAIL | LiteRT output tensor shape/size is invalid";
    }
    const auto inputType = MakeRankedTensorType<float>({1, 3, inputSize, inputSize});
    size_t inputAllocationBytes = *inputBytes;
    if (requestedInputType) {
        if (std::find(inputTypes->begin(), inputTypes->end(), *requestedInputType) == inputTypes->end()) {
            return "UNSUPPORTED | Requested input type is not advertised: " +
                managedBufferTypeName(*requestedInputType);
        }
        auto inputAlignment = inputReq->Alignment();
        if (!inputAlignment || *inputAlignment == 0 ||
            ((*inputAlignment) & ((*inputAlignment) - 1)) != 0) {
            return "FAIL | Requested input type has invalid alignment requirements";
        }
        inputAllocationBytes = (*inputBytes + *inputAlignment - 1) & ~(*inputAlignment - 1);
    }
    auto inputBuffer = requestedInputType
        ? TensorBuffer::CreateManaged(*environment, *requestedInputType, inputType, inputAllocationBytes)
        : TensorBuffer::CreateManagedFromRequirements(*environment, inputType, *inputReq);
    if (!inputBuffer) return requestedInputType
        ? "UNSUPPORTED | Explicit managed input allocation failed: " + managedBufferTypeName(*requestedInputType)
        : "UNSUPPORTED | CreateManagedFromRequirements(input) failed";
    auto outputBuffer = TensorBuffer::CreateManagedFromRequirements(*environment, *outputType, *outputReq);
    if (!outputBuffer) return "UNSUPPORTED | CreateManagedFromRequirements(output) failed";
    auto actualInputType = inputBuffer->BufferType();
    auto actualOutputType = outputBuffer->BufferType();
    if (!actualInputType || !actualOutputType) return "FAIL | Managed TensorBuffer::BufferType query failed";
    const std::string inputName = managedBufferTypeName(*actualInputType);
    const std::string outputName = managedBufferTypeName(*actualOutputType);
    if (requestedInputType && *actualInputType != *requestedInputType) {
        return "FAIL | Managed allocator returned unexpected input type; requested=" +
            managedBufferTypeName(*requestedInputType) + "; actual=" + inputName;
    }
    ScopedFd duplicatedDmaBufFd;
    std::string dmaBufReport;
    void* dmaBufAddress = nullptr;
    int borrowedDmaBufFd = -1;
    size_t dmaBufOffsetBytes = 0;
    auto actualInputPacked = inputBuffer->PackedSize();
    auto actualInputAllocation = inputBuffer->Size();
    if (!actualInputPacked || !actualInputAllocation) {
        return "FAIL | Managed input PackedSize/Size query failed";
    }
    if (*actualInputType == TensorBufferType::kDmaBuf) {
        auto dmaBuf = inputBuffer->GetDmaBuf();
        if (!dmaBuf) {
            return "UNSUPPORTED | TensorBuffer::GetDmaBuf failed; DMA-BUF support may be disabled in this LiteRT build";
        }
        auto offset = inputBuffer->Offset();
        if (!offset) return "FAIL | DMA-BUF TensorBuffer::Offset query failed";
        if (!dmaBuf->addr || dmaBuf->fd < 0) {
            return "FAIL | TensorBuffer::GetDmaBuf returned null addr or invalid fd";
        }
        struct stat fdStat{};
        if (::fstat(dmaBuf->fd, &fdStat) != 0) {
            return "FAIL | TensorBuffer::GetDmaBuf fd fstat failed; errno=" + std::to_string(errno);
        }
        const int fdFlags = ::fcntl(dmaBuf->fd, F_GETFD);
        if (fdFlags < 0) {
            return "FAIL | TensorBuffer::GetDmaBuf fd F_GETFD failed; errno=" + std::to_string(errno);
        }
        duplicatedDmaBufFd.value = ::fcntl(dmaBuf->fd, F_DUPFD_CLOEXEC, 0);
        if (duplicatedDmaBufFd.value < 0) {
            return "FAIL | TensorBuffer::GetDmaBuf fd duplication failed; errno=" + std::to_string(errno);
        }
        struct stat duplicateStat{};
        const int duplicateFlags = ::fcntl(duplicatedDmaBufFd.value, F_GETFD);
        if (duplicateFlags < 0 || !(duplicateFlags & FD_CLOEXEC) ||
            ::fstat(duplicatedDmaBufFd.value, &duplicateStat) != 0 ||
            duplicateStat.st_dev != fdStat.st_dev || duplicateStat.st_ino != fdStat.st_ino) {
            return "FAIL | Duplicated DMA-BUF fd is invalid, not close-on-exec, or identifies a different kernel object";
        }
        const size_t requiredEnd = *offset + *actualInputPacked;
        if (requiredEnd < *offset || requiredEnd > *actualInputAllocation) {
            return "FAIL | DMA-BUF tensor offset/packed size exceeds allocation";
        }
        if (fdStat.st_size > 0 && static_cast<uint64_t>(fdStat.st_size) < requiredEnd) {
            return "FAIL | DMA-BUF fd-reported size is smaller than tensor offset plus packed size";
        }
        const uintptr_t address = reinterpret_cast<uintptr_t>(dmaBuf->addr);
        if (address > std::numeric_limits<uintptr_t>::max() - *offset) {
            return "FAIL | DMA-BUF address plus tensor offset overflows uintptr_t";
        }
        dmaBufAddress = dmaBuf->addr;
        borrowedDmaBufFd = dmaBuf->fd;
        dmaBufOffsetBytes = *offset;
        dmaBufReport = "dmaBufApi=PASS; dmaBufFdValid=yes; dmaBufFdCloexec=" +
            std::string((fdFlags & FD_CLOEXEC) ? "yes" : "no") +
            "; dmaBufFdDuplicate=PASS; dmaBufOriginalFdOwnership=borrowed; dmaBufDuplicateClose=RAII; dmaBufAddr=non-null; dmaBufOffset=" + std::to_string(*offset) +
            "; dmaBufSize=" + std::to_string(*actualInputAllocation) +
            "; dmaBufPackedSize=" + std::to_string(*actualInputPacked) +
            "; dmaBufFdStatSize=" + std::to_string(static_cast<uint64_t>(std::max<off_t>(0, fdStat.st_size)));
    }
    const auto isShared = [](TensorBufferType type) {
        return type == TensorBufferType::kFastRpc || type == TensorBufferType::kDmaBuf;
    };
    if (!isShared(*actualInputType) || !isShared(*actualOutputType)) {
        return "UNSUPPORTED | Managed allocator selected a non-FastRPC/DmaBuf type; input=" +
               inputName + "; output=" + outputName;
    }
    const size_t inputElements = size_t(3) * inputSize * inputSize;
    if (!actualInputPacked || !actualInputAllocation ||
        *actualInputPacked < inputElements * sizeof(float) ||
        *actualInputAllocation < inputAllocationBytes) {
        return "FAIL | Managed input allocation does not satisfy packed tensor size/alignment";
    }
    const auto cpuStart = currentThreadCpuNs();
    auto wallStart = std::chrono::steady_clock::now();
    auto lockStart = std::chrono::steady_clock::now();
    auto inputLock = inputBuffer->Lock(TensorBuffer::LockMode::kWrite);
    const double inputLockMs = std::chrono::duration<double, std::milli>(
        std::chrono::steady_clock::now() - lockStart).count();
    if (!inputLock || !*inputLock) return "FAIL | Managed input Lock(kWrite) failed";
    auto* inputValues = static_cast<float*>(*inputLock);
    if (dmaBufAddress) {
        const uintptr_t expectedAddress = reinterpret_cast<uintptr_t>(dmaBufAddress) + dmaBufOffsetBytes;
        const bool lockAddressMatch = reinterpret_cast<uintptr_t>(inputValues) == expectedAddress;
        dmaBufReport += std::string("; dmaBufLockAddressMatch=") + (lockAddressMatch ? "yes" : "no");
        if (!lockAddressMatch) {
            auto unlock = inputBuffer->Unlock();
            if (!unlock) return "FAIL | DMA-BUF Lock address differs from GetDmaBuf address and Unlock failed";
            return "FAIL | DMA-BUF Lock address differs from GetDmaBuf address plus TensorBuffer offset";
        }
    }
    const auto copyStart = std::chrono::steady_clock::now();
    if (*inputBytes < inputElements * sizeof(float)) {
        auto unlock=inputBuffer->Unlock();
        if(!unlock)return "FAIL | Managed input Unlock failed after undersized buffer";
        return "FAIL | Managed input buffer is smaller than the FP32 tensor";
    }
    const char* inputSource="synthetic";
    if(tensorInput){
        if(tensorElements!=inputElements){auto unlock=inputBuffer->Unlock();if(!unlock)return "FAIL | Managed input Unlock failed after tensor shape mismatch";return "FAIL | Virtual-frame tensor length does not match model input";}
        std::memcpy(inputValues,tensorInput,inputElements*sizeof(float));
        inputSource = vulkanRoute == 1 ? "vulkan-yuv420-one-memcpy" : "host-floatarray-one-memcpy";
    }else{for(size_t i=0;i<inputElements;++i)inputValues[i]=0.114f+float(i%31u)*(0.5f/31.0f);}
    const double inputPrepareMs=std::chrono::duration<double,std::milli>(std::chrono::steady_clock::now()-copyStart).count();
    const auto inputDiagnosticCpuStart=currentThreadCpuNs();
    const auto inputDiagnosticStart=std::chrono::steady_clock::now();
    double inputChecksum=0.0;
    for(size_t i=0;i<inputElements;i+=97u)if(std::isfinite(inputValues[i]))inputChecksum+=inputValues[i];
    uint64_t inputHash=14695981039346656037ull;
    const auto* inputBytesForHash=reinterpret_cast<const uint8_t*>(inputValues);
    for(size_t i=0;i<inputElements*sizeof(float);++i){inputHash^=inputBytesForHash[i];inputHash*=1099511628211ull;}
    const double inputDiagnosticsMs=std::chrono::duration<double,std::milli>(std::chrono::steady_clock::now()-inputDiagnosticStart).count();
    const uint64_t inputDiagnosticsCpuNs=currentThreadCpuNs()-inputDiagnosticCpuStart;
    lockStart = std::chrono::steady_clock::now();
    auto inputUnlock = inputBuffer->Unlock();
    const double inputUnlockMs = std::chrono::duration<double, std::milli>(
        std::chrono::steady_clock::now() - lockStart).count();
    if (!inputUnlock) return "FAIL | Managed input Unlock failed";

    std::vector<TensorBuffer> inputs;
    inputs.emplace_back(std::move(*inputBuffer));
    std::vector<TensorBuffer> outputs;
    outputs.emplace_back(std::move(*outputBuffer));
    const auto runStart = std::chrono::steady_clock::now();
    auto runResult = model->Run(inputs, outputs);
    const double runMs = std::chrono::duration<double, std::milli>(
        std::chrono::steady_clock::now() - runStart).count();
    if (!runResult) return "FAIL | Managed FastRPC/DmaBuf HTP Run failed";
    if (dmaBufAddress &&
        (::fcntl(duplicatedDmaBufFd.value, F_GETFD) < 0 ||
         ::fcntl(borrowedDmaBufFd, F_GETFD) < 0)) {
        return "FAIL | Original or duplicated DMA-BUF fd became invalid during HTP inference";
    }
    if (dmaBufAddress) dmaBufReport += "; dmaBufFdValidAfterHtp=yes";

    lockStart = std::chrono::steady_clock::now();
    auto outputLock = outputs[0].Lock(TensorBuffer::LockMode::kRead);
    const double outputLockMs = std::chrono::duration<double, std::milli>(
        std::chrono::steady_clock::now() - lockStart).count();
    if (!outputLock || !*outputLock) return "FAIL | Managed output Lock(kRead) failed";
    const auto* outputValues = static_cast<const float*>(*outputLock);
    const size_t outputElements = *modelOutputElements;
    const auto outputDiagnosticCpuStart=currentThreadCpuNs();
    const auto outputDiagnosticStart=std::chrono::steady_clock::now();
    size_t finiteValues = 0;
    double checksum = 0.0;
    for (size_t i = 0; i < outputElements; ++i) {
        if (std::isfinite(outputValues[i])) ++finiteValues;
        if ((i % 97u) == 0u && std::isfinite(outputValues[i])) checksum += outputValues[i];
    }
    const double outputDiagnosticsMs=std::chrono::duration<double,std::milli>(std::chrono::steady_clock::now()-outputDiagnosticStart).count();
    const uint64_t outputDiagnosticsCpuNs=currentThreadCpuNs()-outputDiagnosticCpuStart;
    auto outputUnlock = outputs[0].Unlock();
    if (!outputUnlock) return "FAIL | Managed output Unlock failed";
    if (finiteValues != outputElements) return "FAIL | Managed HTP output contains non-finite values";
    const double wallMs = std::chrono::duration<double, std::milli>(
        std::chrono::steady_clock::now() - wallStart).count();
    const double measuredWallMs = std::max(0.0, wallMs - inputDiagnosticsMs - outputDiagnosticsMs);
    const uint64_t cpuNs = currentThreadCpuNs() - cpuStart;
    const uint64_t diagnosticsCpuNs = inputDiagnosticsCpuNs + outputDiagnosticsCpuNs;

    return "PASS | model=YOLO11n-FP32-" + std::to_string(inputSize) +
        "; nonCpuFullyAccelerated=yes; inputType=" + inputName + "; outputType=" + outputName +
        (dmaBufReport.empty() ? std::string() : "; " + dmaBufReport) +
        "; inputRequirementsBytes=" + std::to_string(*inputBytes) +
        "; outputRequirementsBytes=" + std::to_string(*outputBytes) +
        "; lockWriteMs=" + std::to_string(inputLockMs) +
        "; vulkanPreprocessMs=" + std::to_string(vulkanPreprocessMs) +
        "; inputPrepareMs=" + std::to_string(inputPrepareMs) +
        "; inputDiagnosticsMs=" + std::to_string(inputDiagnosticsMs) +
        "; outputDiagnosticsMs=" + std::to_string(outputDiagnosticsMs) +
        "; inputChecksum=" + std::to_string(inputChecksum) +
        "; inputHash=" + std::to_string(static_cast<uint32_t>(inputHash >> 32)) + ":" + std::to_string(static_cast<uint32_t>(inputHash)) +
        "; inputSource=" + std::string(inputSource) +
        "; unlockWriteMs=" + std::to_string(inputUnlockMs) +
        "; runMs=" + std::to_string(runMs) +
        "; lockReadMs=" + std::to_string(outputLockMs) +
        "; finite=" + std::to_string(finiteValues) + "/" + std::to_string(outputElements) +
        "; checksum=" + std::to_string(checksum) +
        "; wallMs=" + std::to_string(wallMs + vulkanPreprocessMs) +
        "; measuredWallMs=" + std::to_string(measuredWallMs + vulkanPreprocessMs) +
        "; vulkanThreadCpuMs=" + std::to_string(vulkanThreadCpuMs) +
        "; diagnosticsCpuMs=" + std::to_string(double(diagnosticsCpuNs) / 1e6) +
        "; threadCpuMs=" + std::to_string(std::max<int64_t>(0, int64_t(cpuNs) - int64_t(diagnosticsCpuNs)) / 1e6 + vulkanThreadCpuMs);
}



std::string runAhwbInputQualification(
    const std::string& modelPath,
    const std::string& nativeLibraryDir,
    int inputSize) {
    using namespace litert;
    if (inputSize != 960 && inputSize != 1280) {
        return "UNSUPPORTED | AHWB profile supports 960 or 1280 only";
    }
    std::vector<EnvironmentOptions::Option> environmentOptions;
    environmentOptions.emplace_back(EnvironmentOptions::Tag::kDispatchLibraryDir, nativeLibraryDir.c_str());
    environmentOptions.emplace_back(EnvironmentOptions::Tag::kCompilerPluginLibraryDir, nativeLibraryDir.c_str());
    EnvironmentOptions options(environmentOptions);
    auto environment = Environment::Create(options);
    if (!environment) return "FAIL | LiteRT environment creation failed";
    auto model = CompiledModel::Create(*environment, modelPath, HwAccelerators::kNpu);
    if (!model) return "FAIL | YOLO11n HTP compilation failed";
    auto delegated = model->IsNonCpuFullyAccelerated();
    if (!delegated || !*delegated) return "FAIL | YOLO11n is not fully non-CPU accelerated";

    auto inputReq = model->GetInputBufferRequirements(0);
    auto outputReq = model->GetOutputBufferRequirements(0);
    if (!inputReq || !outputReq) return "FAIL | Tensor buffer requirements query failed";
    auto inputTypes = inputReq->SupportedTypes();
    auto inputBytes = inputReq->BufferSize();
    auto outputBytes = outputReq->BufferSize();
    if (!inputTypes || !inputBytes || !outputBytes) return "FAIL | Incomplete tensor buffer requirements";
    if (std::find(inputTypes->begin(), inputTypes->end(), TensorBufferType::kAhwb) == inputTypes->end()) {
        std::string supported;
        for (auto type : *inputTypes) {
            if (!supported.empty()) supported += ",";
            supported += managedBufferTypeName(type);
        }
        return "UNSUPPORTED | HTP input requirements do not advertise AHWB; supported=" + supported;
    }

    const size_t elements = size_t(3) * inputSize * inputSize;
    const auto inputType = MakeRankedTensorType<float>({1, 3, inputSize, inputSize});
    auto outputType = model->GetOutputTensorType(0, 0);
    if (!outputType) return "FAIL | LiteRT AHWB output tensor type query failed";
    if (outputType->ElementType() != ElementType::Float32) {
        return "UNSUPPORTED | AHWB qualification requires an FP32 model output";
    }
    auto modelOutputBytes = outputType->Bytes();
    if (!modelOutputBytes || *modelOutputBytes == 0) {
        return "FAIL | LiteRT AHWB output tensor size is invalid";
    }
    auto alignment = inputReq->Alignment();
    if (!alignment || *alignment == 0 || ((*alignment) & ((*alignment) - 1)) != 0) {
        return "FAIL | Invalid HTP input alignment";
    }
    const size_t requestedBytes = std::max(*inputBytes, elements * sizeof(float));
    const size_t allocationBytes = (requestedBytes + *alignment - 1) & ~(*alignment - 1);

    AHardwareBuffer_Desc desc{};
    desc.width = static_cast<uint32_t>(allocationBytes);
    desc.height = 1;
    desc.layers = 1;
    desc.format = AHARDWAREBUFFER_FORMAT_BLOB;
    desc.usage = AHARDWAREBUFFER_USAGE_GPU_DATA_BUFFER |
                 AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN;
    AHardwareBuffer* ahwb = nullptr;
    int allocationResult = AHardwareBuffer_allocate(&desc, &ahwb);
    if (allocationResult != 0 || !ahwb) {
        return "UNSUPPORTED | AHardwareBuffer_allocate(BLOB) failed; status=" +
               std::to_string(allocationResult);
    }
    struct AhwbRelease {
        AHardwareBuffer* value;
        ~AhwbRelease() { if (value) AHardwareBuffer_release(value); }
    } release{ahwb};

    AHardwareBuffer_Desc actualDesc{};
    AHardwareBuffer_describe(ahwb, &actualDesc);
    const uint64_t actualBytes = uint64_t(actualDesc.stride) * actualDesc.height *
                                 actualDesc.layers;
    if (actualBytes < requestedBytes) {
        return "UNSUPPORTED | Allocated AHWB is smaller than HTP input requirement; actual=" +
               std::to_string(actualBytes) + "; required=" + std::to_string(requestedBytes);
    }

    auto inputBuffer = TensorBuffer::CreateFromAhwb(*environment, inputType, ahwb, 0);
    if (!inputBuffer) {
        return "UNSUPPORTED | LiteRT TensorBuffer::CreateFromAhwb failed for HTP input requirements";
    }
    auto actualType = inputBuffer->BufferType();
    if (!actualType || *actualType != TensorBufferType::kAhwb) {
        return "FAIL | LiteRT did not preserve AHWB input backing type";
    }
    auto packedSize = inputBuffer->PackedSize();
    if (!packedSize || *packedSize < elements * sizeof(float)) {
        return "FAIL | AHWB TensorBuffer packed size is smaller than YOLO input";
    }
    auto inputLock = inputBuffer->Lock(TensorBuffer::LockMode::kWrite);
    if (!inputLock || !*inputLock) {
        return "UNSUPPORTED | LiteRT could not lock AHWB input for initial test data";
    }
    std::memset(*inputLock, 0, elements * sizeof(float));
    auto inputUnlock = inputBuffer->Unlock();
    if (!inputUnlock) return "FAIL | AHWB input unlock failed";

    auto outputBuffer = TensorBuffer::CreateManagedFromRequirements(*environment, *outputType, *outputReq);
    if (!outputBuffer) return "FAIL | HTP output TensorBuffer allocation failed";
    std::vector<TensorBuffer> inputs;
    inputs.emplace_back(std::move(*inputBuffer));
    std::vector<TensorBuffer> outputs;
    outputs.emplace_back(std::move(*outputBuffer));
    const auto runStart = std::chrono::steady_clock::now();
    auto run = model->Run(inputs, outputs);
    const double runMs = std::chrono::duration<double, std::milli>(
        std::chrono::steady_clock::now() - runStart).count();
    if (!run) return "FAIL | HTP inference using AHWB-backed input failed";
    return "PASS | ahwbInput=accepted; tensorBufferType=AHWB; nonCpuFullyAccelerated=yes; " +
           std::string("inputRequirementBytes=") + std::to_string(*inputBytes) +
           "; ahwbAllocationBytes=" + std::to_string(actualBytes) +
           "; outputRequirementBytes=" + std::to_string(*outputBytes) +
           "; htpRunMs=" + std::to_string(runMs) +
           "; vulkanImport=NOT_TESTED";
}



struct ReducedCopyHtpSession {
    std::unique_ptr<Environment> environment;
    std::unique_ptr<CompiledModel> model;
    std::vector<TensorBuffer> inputs;
    std::vector<TensorBuffer> outputs;
    int inputSize = 0;
    int vtcmSizeMb = 0;
    std::string modelPath;
    size_t inputElements = 0;
    size_t outputElements = 0;
    size_t p3OutputElements = 0;
    size_t p3Channels = 0;
    int p3GridWidth = 0;
    int p3GridHeight = 0;
    bool p3IsInt8 = false;
    float p3Scale = 1.0f;
    int64_t p3ZeroPoint = 0;
    bool includeP3 = false;
    std::string inputType;
    std::string outputType;
    std::string p3OutputType;
};
std::unique_ptr<ReducedCopyHtpSession> gReducedCopySession;

std::string initializeFastRpcHtpSession(
    const std::string& modelPath, const std::string& nativeLibraryDir,
    int inputSize, int vtcmSizeMb, bool includeP3 = false) {
    if (inputSize != 960 && inputSize != 1024 && inputSize != 1280) {
        return "FAIL | Reduced-copy supports 960, 1024 or 1280 FP32 profiles only";
    }
    if (vtcmSizeMb != -1 && vtcmSizeMb != 0 && vtcmSizeMb != 8) {
        return "FAIL | Supported VTCM profiles are MAX, default or 8 MiB";
    }
    const std::string vtcmLabel = vtcmSizeMb == -1 ? "MAX" : std::to_string(vtcmSizeMb);
    if (gReducedCopySession && gReducedCopySession->inputSize == inputSize &&
        gReducedCopySession->vtcmSizeMb == vtcmSizeMb &&
        gReducedCopySession->modelPath == modelPath &&
        gReducedCopySession->includeP3 == includeP3 &&
        gReducedCopySession->inputType == "FastRPC") {
        return "PASS | persistentHtpSession=reused; nonCpuFullyAccelerated=yes; htpPerformanceMode=BURST; vtcmSizeMb=" +
            vtcmLabel + "; inputType=" +
            gReducedCopySession->inputType + "; outputType=" + gReducedCopySession->outputType +
            "; p3Enabled=" + (includeP3 ? "yes" : "no") +
            (includeP3 ? "; p3OutputType=" + gReducedCopySession->p3OutputType +
                "; p3Elements=" + std::to_string(gReducedCopySession->p3OutputElements) +
                "; p3Channels=" + std::to_string(gReducedCopySession->p3Channels) +
                "; p3Grid=" + std::to_string(gReducedCopySession->p3GridWidth) + "x" +
                    std::to_string(gReducedCopySession->p3GridHeight) +
                "; p3Quantization=" + (gReducedCopySession->p3IsInt8 ? "INT8" : "FP32") +
                (gReducedCopySession->p3IsInt8 ? "; p3Scale=" + std::to_string(gReducedCopySession->p3Scale) +
                    "; p3ZeroPoint=" + std::to_string(gReducedCopySession->p3ZeroPoint) : std::string()) : std::string());
    }
    gReducedCopySession.reset();
    auto session = std::make_unique<ReducedCopyHtpSession>();
    session->inputSize = inputSize;
    session->vtcmSizeMb = vtcmSizeMb;
    session->modelPath = modelPath;
    session->includeP3 = includeP3;
    std::vector<EnvironmentOptions::Option> environmentOptions;
    environmentOptions.emplace_back(EnvironmentOptions::Tag::kDispatchLibraryDir, nativeLibraryDir.c_str());
    environmentOptions.emplace_back(EnvironmentOptions::Tag::kCompilerPluginLibraryDir, nativeLibraryDir.c_str());
    EnvironmentOptions options(environmentOptions);
    auto environment = Environment::Create(options);
    if (!environment) return "FAIL | LiteRT Qualcomm Environment creation failed";
    session->environment = std::make_unique<Environment>(std::move(*environment));

    auto modelOptionsResult = Options::Create();
    if (!modelOptionsResult) return "FAIL | LiteRT model options creation failed";
    auto modelOptions = std::move(*modelOptionsResult);
    auto acceleratorStatus = modelOptions.SetHardwareAccelerators(HwAccelerators::kNpu);
    if (!acceleratorStatus) {
        return "FAIL | Unable to configure NPU-only HTP execution";
    }
    auto qualcommOptionsResult = modelOptions.GetOptions<qualcomm::QualcommOptions>();
    if (!qualcommOptionsResult) return "FAIL | LiteRT Qualcomm options are unavailable";
    auto& qualcommOptions = *qualcommOptionsResult;
    qualcommOptions.SetHtpPerformanceMode(
        qualcomm::QualcommOptions::HtpPerformanceMode::kBurst);
    // LiteRT Qualcomm defines VTCM size 0 as the target device maximum.
    // -1 is our explicit MAX profile; 0 remains the existing no-override profile.
    if (vtcmSizeMb == -1) {
        qualcommOptions.SetVtcmSize(0);
    } else if (vtcmSizeMb > 0) {
        qualcommOptions.SetVtcmSize(static_cast<uint32_t>(vtcmSizeMb));
    }

    auto model = CompiledModel::Create(*session->environment, modelPath, modelOptions);
    if (!model) return "FAIL | LiteRT HTP model compilation failed";
    session->model = std::make_unique<CompiledModel>(std::move(*model));
    auto delegated = session->model->IsNonCpuFullyAccelerated();
    if (!delegated || !*delegated) {
        return "FAIL | HTP model is not verified fully non-CPU accelerated";
    }

    auto inputReq = session->model->GetInputBufferRequirements(0);
    auto outputReq = session->model->GetOutputBufferRequirements(0);
    if (!inputReq || !outputReq) return "FAIL | HTP input/output requirements unavailable";
    size_t p3OutputElements = 0;
    size_t p3OutputBytes = 0;
    std::vector<TensorBuffer> p3OutputBuffers;
    if (includeP3) {
        auto p3OutputReq = session->model->GetOutputBufferRequirements(1);
        auto p3Type = session->model->GetOutputTensorType(0, 1);
        if (!p3OutputReq || !p3Type) return "UNSUPPORTED | HTP model does not expose a second P3 output";
        const auto p3ElementType = p3Type->ElementType();
        const bool p3IsFloat32 = p3ElementType == ElementType::Float32;
        const bool p3IsInt8 = p3ElementType == ElementType::Int8;
        if (!p3IsFloat32 && !p3IsInt8) {
            return "UNSUPPORTED | P3 output must be FP32 or INT8";
        }
        const int expectedGrid = inputSize / 8;
        const auto dimensions = p3Type->Layout().Dimensions();
        if (dimensions.size() != 4 || dimensions[0] != 1 ||
            (dimensions[1] != 64 && dimensions[1] != 128) ||
            (inputSize == 1024 && dimensions[1] != 128) ||
            dimensions[2] != expectedGrid || dimensions[3] != expectedGrid) {
            return "FAIL | P3 output shape does not match the declared NCHW stride-8 contract";
        }
        const size_t expectedP3Elements = static_cast<size_t>(dimensions[1]) *
            static_cast<size_t>(expectedGrid) * static_cast<size_t>(expectedGrid);
        const size_t expectedP3Bytes = expectedP3Elements * (p3IsInt8 ? sizeof(int8_t) : sizeof(float));
        auto elements = p3Type->Layout().NumElements();
        auto bytes = p3Type->Bytes();
        if (!elements || !bytes || *elements != expectedP3Elements || *bytes != expectedP3Bytes) {
            return "FAIL | P3 output element count/byte size does not match its declared tensor shape";
        }
        float p3Scale = 1.0f;
        int64_t p3ZeroPoint = 0;
        if (p3IsInt8) {
            auto qType = session->model->GetOutputTensorQTypeId(0, 1);
            auto quantization = session->model->GetOutputTensorPerTensorQuantization(0, 1);
            if (!qType || *qType != QuantizationTypeId::PerTensor || !quantization) {
                return "UNSUPPORTED | INT8 P3 requires per-tensor quantization metadata";
            }
            p3Scale = quantization->scale;
            p3ZeroPoint = quantization->zero_point;
            if (!std::isfinite(p3Scale) || p3Scale <= 0.0f ||
                p3ZeroPoint < -128 || p3ZeroPoint > 127) {
                return "FAIL | INT8 P3 quantization scale/zero-point is invalid";
            }
        }
        p3OutputElements = *elements;
        p3OutputBytes = *bytes;
        session->p3GridWidth = expectedGrid;
        session->p3GridHeight = expectedGrid;
        session->p3IsInt8 = p3IsInt8;
        session->p3Scale = p3Scale;
        session->p3ZeroPoint = p3ZeroPoint;
        auto p3OutputBuffer = TensorBuffer::CreateManagedFromRequirements(
            *session->environment, *p3Type, *p3OutputReq);
        if (!p3OutputBuffer) return "UNSUPPORTED | HTP P3 output TensorBuffer allocation failed";
        p3OutputBuffers.emplace_back(std::move(*p3OutputBuffer));
    }
    auto inputTypes = inputReq->SupportedTypes();
    if (!inputTypes) return "FAIL | HTP input supported buffer types unavailable";
    const bool supportsFastRpc =
        std::find(inputTypes->begin(), inputTypes->end(), TensorBufferType::kFastRpc) != inputTypes->end();
    if (!supportsFastRpc) {
        std::string supported;
        for (auto type : *inputTypes) {
            if (!supported.empty()) supported += ",";
            supported += managedBufferTypeName(type);
        }
        return std::string("UNSUPPORTED | HTP input does not advertise ") +
            "FastRPC" + "; supported=" + supported;
    }

    auto outputType = session->model->GetOutputTensorType(0, 0);
    if (!outputType) return "FAIL | HTP output tensor type query failed";
    if (outputType->ElementType() != ElementType::Float32) {
        return "UNSUPPORTED | Reduced-copy HTP session requires an FP32 model output";
    }
    if (includeP3) {
        const auto detectionDimensions = outputType->Layout().Dimensions();
        const int grid = inputSize / 8;
        const int expectedCandidates = grid * grid + (grid / 2) * (grid / 2) + (grid / 4) * (grid / 4);
        if (detectionDimensions.size() != 3 || detectionDimensions[0] != 1 ||
            detectionDimensions[1] != 14 || detectionDimensions[2] != expectedCandidates) {
            return "FAIL | VisDrone detection output must be NCHW [1,14,sum(stride-8/16/32 grids)]";
        }
    }
    auto outputElements = outputType->Layout().NumElements();
    auto outputTensorBytes = outputType->Bytes();
    if (!outputElements || !outputTensorBytes || *outputElements == 0) {
        return "FAIL | HTP output tensor shape/size is invalid";
    }
    const auto inputType = MakeRankedTensorType<float>({1, 3, inputSize, inputSize});
    auto inputAlignment = inputReq->Alignment();
    auto requiredInputBytes = inputReq->BufferSize();
    if (!inputAlignment || *inputAlignment == 0 ||
        ((*inputAlignment) & ((*inputAlignment) - 1)) != 0 || !requiredInputBytes) {
        return "FAIL | FastRPC input alignment/size requirements are invalid";
    }
    if (*requiredInputBytes > std::numeric_limits<size_t>::max() - (*inputAlignment - 1)) {
        return "FAIL | FastRPC input allocation size overflow";
    }
    const size_t fastRpcAllocationBytes = (*requiredInputBytes + *inputAlignment - 1) & ~(*inputAlignment - 1);
    auto inputBuffer = TensorBuffer::CreateManaged(*session->environment, TensorBufferType::kFastRpc,
        inputType, fastRpcAllocationBytes);
    if (!inputBuffer) return "FAIL | HTP managed input TensorBuffer allocation failed";
    auto outputBuffer = TensorBuffer::CreateManagedFromRequirements(
        *session->environment, *outputType, *outputReq);
    if (!outputBuffer) return "FAIL | HTP managed output TensorBuffer allocation failed";
    auto actualInputType = inputBuffer->BufferType();
    auto actualOutputType = outputBuffer->BufferType();
    std::string p3OutputName;
    if (includeP3) {
        auto actualP3OutputType = p3OutputBuffers[0].BufferType();
        auto packedP3 = p3OutputBuffers[0].PackedSize();
        if (!actualP3OutputType || !packedP3 || *packedP3 < p3OutputBytes) {
            return "FAIL | HTP P3 output TensorBuffer does not satisfy the tensor contract";
        }
        p3OutputName = managedBufferTypeName(*actualP3OutputType);
    }
    if (!actualInputType || !actualOutputType) {
        return "FAIL | HTP TensorBuffer type query failed";
    }
    if (*actualInputType != TensorBufferType::kFastRpc) {
        return "UNSUPPORTED | HTP allocator did not return FastRPC input; actual=" +
            managedBufferTypeName(*actualInputType);
    }
    auto packedInput = inputBuffer->PackedSize();
    auto packedOutput = outputBuffer->PackedSize();
    if (!packedInput || !packedOutput ||
        *packedInput < size_t(3) * inputSize * inputSize * sizeof(float) ||
        *packedOutput < *outputTensorBytes) {
        return "FAIL | HTP TensorBuffer packed sizes do not satisfy YOLO tensor contract";
    }
    session->inputType = managedBufferTypeName(*actualInputType);
    session->outputType = managedBufferTypeName(*actualOutputType);
    session->p3OutputType = p3OutputName;
    session->inputSize = inputSize;
    session->inputElements = size_t(3) * inputSize * inputSize;
    session->outputElements = *outputElements;
    session->p3OutputElements = p3OutputElements;
    session->p3Channels = includeP3 ? p3OutputElements /
        (size_t(session->p3GridWidth) * session->p3GridHeight) : 0;
    session->inputs.emplace_back(std::move(*inputBuffer));
    session->outputs.emplace_back(std::move(*outputBuffer));
    if (includeP3) session->outputs.emplace_back(std::move(p3OutputBuffers[0]));

    // Verify that the shared allocation exposes the same address through Lock
    // and the corresponding Qualcomm shared-buffer API before accepting frames.
    void* sharedAddress = nullptr;
    int sharedFd = -1;
    auto shared = session->inputs[0].GetFastRpcBuf();
    if (!shared) return "FAIL | HTP FastRPC input handle unavailable";
    sharedAddress = shared->addr;
    sharedFd = shared->fd;
    if (!sharedAddress || sharedFd < 0) return "FAIL | HTP shared input address/FD invalid";
    auto sharedOffset = session->inputs[0].Offset();
    if (!sharedOffset) return "FAIL | HTP shared input offset query failed";
    const uintptr_t baseAddress = reinterpret_cast<uintptr_t>(sharedAddress);
    if (baseAddress > std::numeric_limits<uintptr_t>::max() - *sharedOffset) {
        return "FAIL | HTP shared input address plus offset overflows uintptr_t";
    }
    struct stat sharedStat{};
    if (::fstat(sharedFd, &sharedStat) != 0) {
        return "FAIL | HTP shared input FD fstat failed; errno=" + std::to_string(errno);
    }
    auto inputLock = session->inputs[0].Lock(TensorBuffer::LockMode::kWrite);
    if (!inputLock || !*inputLock) return "FAIL | HTP input Lock(kWrite) failed";
    const bool addressMatch = reinterpret_cast<uintptr_t>(*inputLock) == baseAddress + *sharedOffset;
    auto inputUnlock = session->inputs[0].Unlock();
    if (!inputUnlock) return "FAIL | HTP input Unlock failed during session validation";
    if (!addressMatch) return "FAIL | HTP Lock pointer differs from shared-buffer address";

    gReducedCopySession = std::move(session);
    return "PASS | persistentHtpSession=ready; nonCpuFullyAccelerated=yes; htpPerformanceMode=BURST; vtcmSizeMb=" +
        vtcmLabel + "; inputType=" +
        gReducedCopySession->inputType + "; outputType=" + gReducedCopySession->outputType +
        "; p3Enabled=" + (includeP3 ? "yes" : "no") +
        (includeP3 ? "; p3OutputType=" + gReducedCopySession->p3OutputType +
            "; p3Elements=" + std::to_string(gReducedCopySession->p3OutputElements) +
            "; p3Channels=" + std::to_string(gReducedCopySession->p3Channels) +
            "; p3Grid=" + std::to_string(gReducedCopySession->p3GridWidth) + "x" +
                std::to_string(gReducedCopySession->p3GridHeight) +
            "; p3Quantization=" + (gReducedCopySession->p3IsInt8 ? "INT8" : "FP32") +
            (gReducedCopySession->p3IsInt8 ? "; p3Scale=" + std::to_string(gReducedCopySession->p3Scale) +
                "; p3ZeroPoint=" + std::to_string(gReducedCopySession->p3ZeroPoint) : std::string()) : std::string()) +
        "; sharedInputAddressMatch=yes; sharedInputFdValid=yes; inputBytes=" +
        std::to_string(gReducedCopySession->inputElements * sizeof(float)) +
        "; outputElements=" + std::to_string(gReducedCopySession->outputElements);
}

std::string runReducedCopyYuyvHtp(
    Runtime* r, JNIEnv* env, const uint8_t* input, size_t inputBytes,
    int width,int height,int rowStride,int rotation,int inputSize,
    jfloat pad,jfloatArray outputArray) {
    if(!r||!gReducedCopySession||!outputArray)
        return "FAIL | Reduced-copy runtime/session/output unavailable";
    auto& session=*gReducedCopySession;
    if(session.inputSize!=inputSize||env->GetArrayLength(outputArray)!=static_cast<jsize>(session.outputElements))
        return "FAIL | Reduced-copy input profile or output tensor shape mismatch";
    std::unique_lock<std::mutex> preprocessLock(r->preprocessMutex);
    const auto preprocessStart=std::chrono::steady_clock::now();
    if(!runVulkanYuyvToTensor(r,input,inputBytes,width,height,rowStride,rotation,inputSize,pad))
        return "FAIL | Vulkan packed YUYV preprocessing failed: "+r->preprocessError;
    const double preprocessMs=std::chrono::duration<double,std::milli>(
        std::chrono::steady_clock::now()-preprocessStart).count();
    const auto transferStart=std::chrono::steady_clock::now();
    auto inputLock=session.inputs[0].Lock(TensorBuffer::LockMode::kWrite);
    if(!inputLock||!*inputLock)return "FAIL | HTP input Lock(kWrite) failed";
    std::memcpy(*inputLock,r->output.mapped,session.inputElements*sizeof(float));
    auto inputUnlock=session.inputs[0].Unlock();
    if(!inputUnlock)return "FAIL | HTP input Unlock failed after reduced-copy transfer";
    preprocessLock.unlock();
    const double inputTransferMs=std::chrono::duration<double,std::milli>(
        std::chrono::steady_clock::now()-transferStart).count();
    const auto runStart=std::chrono::steady_clock::now();
    auto runResult=session.model->Run(session.inputs,session.outputs);
    const double runMs=std::chrono::duration<double,std::milli>(
        std::chrono::steady_clock::now()-runStart).count();
    if(!runResult)return "FAIL | Qualcomm HTP inference failed";
    const auto readStart=std::chrono::steady_clock::now();
    auto outputLock=session.outputs[0].Lock(TensorBuffer::LockMode::kRead);
    if(!outputLock||!*outputLock)return "FAIL | HTP output Lock(kRead) failed";
    env->SetFloatArrayRegion(outputArray,0,static_cast<jsize>(session.outputElements),
        static_cast<const jfloat*>(*outputLock));
    auto outputUnlock=session.outputs[0].Unlock();
    if(!outputUnlock)return "FAIL | HTP output Unlock failed";
    if(env->ExceptionCheck())return "FAIL | JNI failed to copy HTP output tensor";
    const double readMs=std::chrono::duration<double,std::milli>(
        std::chrono::steady_clock::now()-readStart).count();
    return "PASS | path=YUYV->VulkanCHWFP32->oneMemcpy->HTP->YOLOTensor; inputType="+
        session.inputType+"; persistentSession=yes; nonCpuFullyAccelerated=yes; copiesToHtpInput=1; "+
        "Stages ms: prep="+std::to_string(preprocessMs)+" write="+std::to_string(inputTransferMs)+
        " run="+std::to_string(runMs)+" read="+std::to_string(readMs);
}

std::string runReducedCopyYuv420Htp(
    Runtime* r, JNIEnv* env, const Yuv420Input& frame, int inputSize,
    jfloat pad, jfloatArray outputArray) {
    if (!r || !gReducedCopySession || !outputArray) {
        return "FAIL | Reduced-copy runtime/session/output unavailable";
    }
    auto& session = *gReducedCopySession;
    if (session.inputSize != inputSize || env->GetArrayLength(outputArray) !=
        static_cast<jsize>(session.outputElements)) {
        return "FAIL | Reduced-copy input profile or output tensor shape mismatch";
    }
    if (!std::isfinite(pad) || pad < 0.f || pad > 1.f) {
        return "FAIL | Invalid YUV420 letterbox pad";
    }
    std::unique_lock<std::mutex> preprocessLock(r->preprocessMutex);
    const auto preprocessStart = std::chrono::steady_clock::now();
    if (!runVulkanYuv420ToTensor(r, frame, inputSize)) {
        return "FAIL | Vulkan YUV420 preprocessing failed: " + r->preprocessError;
    }
    const double preprocessMs = std::chrono::duration<double, std::milli>(
        std::chrono::steady_clock::now() - preprocessStart).count();

    // Bounded post-Vulkan readback probe before the single FastRPC copy.
    const float* chw = static_cast<const float*>(r->output.mapped);
    const size_t chwCount = session.inputElements;
    if (!chw || chwCount == 0) return "FAIL | Vulkan CHW output mapping is empty";
    const size_t probeCount = std::min<size_t>(2048, chwCount);
    const size_t probeStride = std::max<size_t>(1, chwCount / probeCount);
    double probeSum = 0.0, probeSumSquares = 0.0;
    float probeMin = std::numeric_limits<float>::infinity();
    float probeMax = -std::numeric_limits<float>::infinity();
    size_t probeFinite = 0;
    uint64_t probeHash = 1469598103934665603ULL;
    for (size_t i = 0, index = 0; i < probeCount && index < chwCount; ++i, index += probeStride) {
        const float value = chw[index];
        if (!std::isfinite(value)) continue;
        ++probeFinite;
        probeMin = std::min(probeMin, value);
        probeMax = std::max(probeMax, value);
        probeSum += value;
        probeSumSquares += static_cast<double>(value) * value;
        uint32_t bits = 0;
        std::memcpy(&bits, &value, sizeof(bits));
        probeHash ^= bits;
        probeHash *= 1099511628211ULL;
    }
    if (probeFinite == 0) return "FAIL | Vulkan CHW output contains no finite samples";
    const double probeMean = probeSum / probeFinite;
    const double probeStd = std::sqrt(std::max(0.0, probeSumSquares / probeFinite - probeMean * probeMean));
    const bool probeValid = probeFinite == probeCount && probeMin >= -0.01f &&
        probeMax <= 1.01f && probeStd > 0.0001;
    const std::string tensorProbe =
        "; chwProbe=samples:" + std::to_string(probeFinite) +
        ",min:" + std::to_string(probeMin) + ",max:" + std::to_string(probeMax) +
        ",mean:" + std::to_string(probeMean) + ",std:" + std::to_string(probeStd) +
        ",hash:" + std::to_string(probeHash) + ",valid:" + (probeValid ? "yes" : "no");

    const auto transferStart = std::chrono::steady_clock::now();
    auto inputLock = session.inputs[0].Lock(TensorBuffer::LockMode::kWrite);
    if (!inputLock || !*inputLock) return "FAIL | HTP input Lock(kWrite) failed";
    std::memcpy(*inputLock, r->output.mapped, session.inputElements * sizeof(float));
    auto inputUnlock = session.inputs[0].Unlock();
    if (!inputUnlock) return "FAIL | HTP input Unlock failed after reduced-copy transfer";
    preprocessLock.unlock();
    const double inputTransferMs = std::chrono::duration<double, std::milli>(
        std::chrono::steady_clock::now() - transferStart).count();

    const auto runStart = std::chrono::steady_clock::now();
    auto runResult = session.model->Run(session.inputs, session.outputs);
    const double runMs = std::chrono::duration<double, std::milli>(
        std::chrono::steady_clock::now() - runStart).count();
    if (!runResult) return "FAIL | Qualcomm HTP inference failed";

    const auto readStart = std::chrono::steady_clock::now();
    auto outputLock = session.outputs[0].Lock(TensorBuffer::LockMode::kRead);
    if (!outputLock || !*outputLock) return "FAIL | HTP output Lock(kRead) failed";
    env->SetFloatArrayRegion(outputArray, 0, static_cast<jsize>(session.outputElements),
        static_cast<const jfloat*>(*outputLock));
    auto outputUnlock = session.outputs[0].Unlock();
    if (!outputUnlock) return "FAIL | HTP output Unlock failed";
    if (env->ExceptionCheck()) return "FAIL | JNI failed to copy HTP output tensor";
    const double readMs = std::chrono::duration<double, std::milli>(
        std::chrono::steady_clock::now() - readStart).count();

    return "PASS | path=YUV420->VulkanCHWFP32->oneMemcpy->HTP->YOLOTensor; inputType=" +
        session.inputType + "; persistentSession=yes; nonCpuFullyAccelerated=yes; copiesToHtpInput=1" +
        tensorProbe + "; Stages ms: prep=" + std::to_string(preprocessMs) +
        " write=" + std::to_string(inputTransferMs) +
        " run=" + std::to_string(runMs) +
        " read=" + std::to_string(readMs);
}

std::string sampleP3Features(JNIEnv* env, jfloatArray pointsArray, jfloatArray featuresArray) {
    if (!gReducedCopySession || !gReducedCopySession->includeP3 ||
        gReducedCopySession->outputs.size() < 2 || !pointsArray || !featuresArray) {
        return "FAIL | P3 HTP session or arrays unavailable";
    }
    const jsize pointsLength = env->GetArrayLength(pointsArray);
    const jsize featuresLength = env->GetArrayLength(featuresArray);
    if (pointsLength <= 0 || pointsLength % 8 != 0) {
        return "FAIL | P3 sample points must contain four (x,y) points per detection";
    }
    const size_t detections = static_cast<size_t>(pointsLength / 8);
    const size_t channels = gReducedCopySession->p3Channels;
    const size_t expectedFeatures = detections * 4u * channels;
    if (featuresLength != static_cast<jsize>(expectedFeatures)) {
        return "FAIL | P3 feature output array size mismatch";
    }
    std::vector<jfloat> points(static_cast<size_t>(pointsLength));
    env->GetFloatArrayRegion(pointsArray, 0, pointsLength, points.data());
    if (env->ExceptionCheck()) return "FAIL | Unable to read P3 sample coordinates";

    const auto lockStart = std::chrono::steady_clock::now();
    auto p3Lock = gReducedCopySession->outputs[1].Lock(TensorBuffer::LockMode::kRead);
    const double lockMs = std::chrono::duration<double, std::milli>(
        std::chrono::steady_clock::now() - lockStart).count();
    if (!p3Lock || !*p3Lock) return "FAIL | HTP P3 output Lock(kRead) failed";
    const auto* p3Bytes = static_cast<const uint8_t*>(*p3Lock);
    const auto* p3Floats = static_cast<const float*>(*p3Lock);
    std::vector<jfloat> features(expectedFeatures);
    const int kWidth = gReducedCopySession->p3GridWidth;
    const int kHeight = gReducedCopySession->p3GridHeight;
    const size_t kPlane = static_cast<size_t>(kWidth) * kHeight;
    const auto readP3 = [&](size_t index) -> float {
        if (gReducedCopySession->p3IsInt8) {
            const int8_t q = reinterpret_cast<const int8_t*>(p3Bytes)[index];
            return (static_cast<int32_t>(q) -
                static_cast<int32_t>(gReducedCopySession->p3ZeroPoint)) *
                gReducedCopySession->p3Scale;
        }
        return p3Floats[index];
    };
    const auto sampleStart = std::chrono::steady_clock::now();
    for (size_t detection = 0; detection < detections; ++detection) {
        for (size_t point = 0; point < 4; ++point) {
            const size_t pointIndex = detection * 8u + point * 2u;
            if (!std::isfinite(points[pointIndex]) || !std::isfinite(points[pointIndex + 1])) {
                gReducedCopySession->outputs[1].Unlock();
                return "FAIL | P3 sample coordinate is not finite";
            }
            const float x = std::clamp(points[pointIndex], 0.0f, float(kWidth - 1));
            const float y = std::clamp(points[pointIndex + 1], 0.0f, float(kHeight - 1));
            const int x0 = static_cast<int>(std::floor(x));
            const int y0 = static_cast<int>(std::floor(y));
            const int x1 = std::min(x0 + 1, kWidth - 1);
            const int y1 = std::min(y0 + 1, kHeight - 1);
            const float wx = x - x0;
            const float wy = y - y0;
            float norm2 = 0.0f;
            const size_t base = (detection * 4u + point) * channels;
            for (size_t channel = 0; channel < channels; ++channel) {
                const size_t channelOffset = channel * kPlane;
                const float v00 = readP3(channelOffset + static_cast<size_t>(y0) * kWidth + x0);
                const float v01 = readP3(channelOffset + static_cast<size_t>(y0) * kWidth + x1);
                const float v10 = readP3(channelOffset + static_cast<size_t>(y1) * kWidth + x0);
                const float v11 = readP3(channelOffset + static_cast<size_t>(y1) * kWidth + x1);
                const float top = v00 + wx * (v01 - v00);
                const float bottom = v10 + wx * (v11 - v10);
                const float value = top + wy * (bottom - top);
                features[base + channel] = value;
                norm2 += value * value;
            }
            const float invNorm = 1.0f / std::max(std::sqrt(norm2), 1.0e-12f);
            for (size_t channel = 0; channel < channels; ++channel) {
                features[base + channel] *= invNorm;
            }
        }
    }
    const double sampleMs = std::chrono::duration<double, std::milli>(
        std::chrono::steady_clock::now() - sampleStart).count();
    auto unlock = gReducedCopySession->outputs[1].Unlock();
    if (!unlock) return "FAIL | HTP P3 output Unlock failed";
    env->SetFloatArrayRegion(featuresArray, 0, featuresLength, features.data());
    if (env->ExceptionCheck()) return "FAIL | JNI failed to copy sampled P3 descriptors";
    return "PASS | p3Channels=" + std::to_string(channels) +
        "; detections=" + std::to_string(detections) +
        "; p3LockMs=" + std::to_string(lockMs) +
        "; p3SampleMs=" + std::to_string(sampleMs);
}


#endif

}

extern "C" JNIEXPORT jstring JNICALL
Java_ru_dronegcs_ai_preprocess_VulkanYuvPreprocessor_nativeInitFastRpcReducedCopyHtpSessionWithP3(
    JNIEnv* env, jobject, jstring modelPath, jstring nativeLibraryDir,
    jint inputSize, jint vtcmSizeMb) {
    if (!modelPath || !nativeLibraryDir) return env->NewStringUTF("FAIL | Missing model or native library path");
    const char* model = env->GetStringUTFChars(modelPath, nullptr);
    const char* libs = env->GetStringUTFChars(nativeLibraryDir, nullptr);
    if (!model || !libs) {
        if (model) env->ReleaseStringUTFChars(modelPath, model);
        if (libs) env->ReleaseStringUTFChars(nativeLibraryDir, libs);
        return env->NewStringUTF("FAIL | Unable to read model or native library path");
    }
    std::string report;
#if DRONEGCS_HAS_LITERT_CPP
    const auto started = std::chrono::steady_clock::now();
    std::shared_lock<std::shared_mutex> lifetimeLock(gRuntimeLifetimeMutex);
    std::lock_guard<std::mutex> htpLock(gHtpMutex);
    {
        std::lock_guard<std::mutex> lock(gMutex);
        report = initializeFastRpcHtpSession(model, libs, inputSize, vtcmSizeMb, true);
    }
    if (report.rfind("PASS | ", 0) == 0) {
        report += "; initMs=" + std::to_string(std::chrono::duration<double, std::milli>(
            std::chrono::steady_clock::now() - started).count());
    }
#else
    report = "UNSUPPORTED | LiteRT C++ SDK was not staged for this build";
#endif
    env->ReleaseStringUTFChars(modelPath, model);
    env->ReleaseStringUTFChars(nativeLibraryDir, libs);
    return env->NewStringUTF(report.c_str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_ru_dronegcs_ai_preprocess_VulkanYuvPreprocessor_nativeInitFastRpcReducedCopyHtpSession(
    JNIEnv* env, jobject, jstring modelPath, jstring nativeLibraryDir,
    jint inputSize, jint vtcmSizeMb) {
    if (!modelPath || !nativeLibraryDir) return env->NewStringUTF("FAIL | Missing model or native library path");
    const char* model = env->GetStringUTFChars(modelPath, nullptr);
    const char* libs = env->GetStringUTFChars(nativeLibraryDir, nullptr);
    if (!model || !libs) {
        if (model) env->ReleaseStringUTFChars(modelPath, model);
        if (libs) env->ReleaseStringUTFChars(nativeLibraryDir, libs);
        return env->NewStringUTF("FAIL | Unable to read model or native library path");
    }
    std::string report;
#if DRONEGCS_HAS_LITERT_CPP
    const auto started = std::chrono::steady_clock::now();
    std::shared_lock<std::shared_mutex> lifetimeLock(gRuntimeLifetimeMutex);
    std::lock_guard<std::mutex> htpLock(gHtpMutex);
    {
        std::lock_guard<std::mutex> lock(gMutex);
        report = initializeFastRpcHtpSession(model, libs, inputSize, vtcmSizeMb, false);
    }
    if (report.rfind("PASS | ", 0) == 0) {
        report += "; initMs=" + std::to_string(std::chrono::duration<double, std::milli>(
            std::chrono::steady_clock::now() - started).count());
    }
#else
    report = "UNSUPPORTED | LiteRT C++ SDK was not staged for this build";
#endif
    env->ReleaseStringUTFChars(modelPath, model);
    env->ReleaseStringUTFChars(nativeLibraryDir, libs);
    return env->NewStringUTF(report.c_str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_ru_dronegcs_ai_preprocess_VulkanYuvPreprocessor_nativeRunReducedCopyYuyvHtp(
    JNIEnv* env,jobject,jobject inputBuffer,jint inputOffset,jint inputLimit,
    jint rowStride,jint width,jint height,jint rotation,jint inputSize,jfloat pad,jfloatArray outputArray) {
    if(!inputBuffer||!outputArray)return env->NewStringUTF("FAIL | Missing packed YUYV buffer or output tensor");
    auto* input=static_cast<const uint8_t*>(env->GetDirectBufferAddress(inputBuffer));
    const jlong capacity=env->GetDirectBufferCapacity(inputBuffer);
    if(!input||capacity<0||inputOffset<0||inputLimit<inputOffset||inputLimit>capacity)
        return env->NewStringUTF("FAIL | YUYV input must be a valid direct ByteBuffer range");
    std::string report;
#if DRONEGCS_HAS_LITERT_CPP
    std::shared_lock<std::shared_mutex> lifetimeLock(gRuntimeLifetimeMutex);
    std::lock_guard<std::mutex> htpLock(gHtpMutex);
    Runtime* r=nullptr;
    { std::lock_guard<std::mutex> lock(gMutex); r=runtime(); }
    if(!r)report="FAIL | Vulkan runtime unavailable";
    else report=runReducedCopyYuyvHtp(r,env,input+inputOffset,
        static_cast<size_t>(inputLimit-inputOffset),width,height,rowStride,rotation,inputSize,pad,outputArray);
#else
    report="UNSUPPORTED | LiteRT C++ SDK was not staged for this build";
#endif
    return env->NewStringUTF(report.c_str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_ru_dronegcs_ai_preprocess_VulkanYuvPreprocessor_nativeRunReducedCopyYuv420Htp(
    JNIEnv* env, jobject, jobject yb, jint yp, jint yl, jint yrs, jint yps,
    jobject ub, jint up, jint ul, jint urs, jint ups,
    jobject vb, jint vp, jint vl, jint vrs, jint vps,
    jint width, jint height, jint rotation, jint inputSize, jfloat pad, jfloatArray outputArray) {
    if (!yb || !ub || !vb || !outputArray) {
        return env->NewStringUTF("FAIL | Missing YUV420 plane or output tensor");
    }
    Yuv420Input frame{};
    frame.y = static_cast<const uint8_t*>(env->GetDirectBufferAddress(yb));
    frame.yCapacity = env->GetDirectBufferCapacity(yb);
    frame.yPosition = yp; frame.yLimit = yl; frame.yRow = yrs; frame.yPixel = yps;
    frame.u = static_cast<const uint8_t*>(env->GetDirectBufferAddress(ub));
    frame.uCapacity = env->GetDirectBufferCapacity(ub);
    frame.uPosition = up; frame.uLimit = ul; frame.uRow = urs; frame.uPixel = ups;
    frame.v = static_cast<const uint8_t*>(env->GetDirectBufferAddress(vb));
    frame.vCapacity = env->GetDirectBufferCapacity(vb);
    frame.vPosition = vp; frame.vLimit = vl; frame.vRow = vrs; frame.vPixel = vps;
    frame.width = width; frame.height = height; frame.rotation = rotation; frame.pad = pad;
    if (!frame.y || !frame.u || !frame.v || frame.yCapacity < 0 ||
        frame.uCapacity < 0 || frame.vCapacity < 0) {
        return env->NewStringUTF("FAIL | YUV420 planes must be direct ByteBuffers");
    }
    std::string report;
#if DRONEGCS_HAS_LITERT_CPP
    std::shared_lock<std::shared_mutex> lifetimeLock(gRuntimeLifetimeMutex);
    std::lock_guard<std::mutex> htpLock(gHtpMutex);
    Runtime* r=nullptr;
    { std::lock_guard<std::mutex> lock(gMutex); r=runtime(); }
    if (!r) report = "FAIL | Vulkan runtime unavailable";
    else report = runReducedCopyYuv420Htp(r, env, frame, inputSize, pad, outputArray);
#else
    report = "UNSUPPORTED | LiteRT C++ SDK was not staged for this build";
#endif
    return env->NewStringUTF(report.c_str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_ru_dronegcs_ai_preprocess_VulkanYuvPreprocessor_nativePrepareReducedCopyYuyvHtp(
    JNIEnv* env,jobject,jobject inputBuffer,jint inputOffset,jint inputLimit,jint rowStride,
    jint width,jint height,jint rotation,jint inputSize,jfloat pad,jlong timestampNs,jlong sequenceNumber) {
    if(!inputBuffer||timestampNs<0||sequenceNumber<0)return env->NewStringUTF("FAIL | Invalid YUYV prepared-frame arguments");
    auto* input=static_cast<const uint8_t*>(env->GetDirectBufferAddress(inputBuffer));
    const jlong capacity=env->GetDirectBufferCapacity(inputBuffer);
    if(!input||capacity<0||inputOffset<0||inputLimit<inputOffset||inputLimit>capacity)
        return env->NewStringUTF("FAIL | YUYV input must be a valid direct ByteBuffer range");
    std::shared_lock<std::shared_mutex> lifetimeLock(gRuntimeLifetimeMutex);
    Runtime* r=nullptr;
    { std::lock_guard<std::mutex> runtimeLock(gMutex); r=runtime(); }
    if(!r)return env->NewStringUTF("FAIL | Vulkan runtime unavailable");
    PreprocessSlot* slot=nullptr;
    const uint64_t token=reservePreprocessSlot(r,timestampNs,sequenceNumber,&slot);
    if(token==0)return env->NewStringUTF("NO_SLOT | Both Vulkan preprocessing slots are occupied");
    const bool ok=runVulkanYuyvToSlot(r,slot,input+inputOffset,static_cast<size_t>(inputLimit-inputOffset),
        width,height,rowStride,rotation,inputSize,pad);
    if(!ok){const std::string error=slot->error;releaseFillingPreprocessSlot(r,token);return env->NewStringUTF(("FAIL | "+error).c_str());}
    return env->NewStringUTF(("READY | token="+std::to_string(token)).c_str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_ru_dronegcs_ai_preprocess_VulkanYuvPreprocessor_nativePrepareReducedCopyYuv420Htp(
    JNIEnv* env,jobject,jobject yb,jint yp,jint yl,jint yrs,jint yps,
    jobject ub,jint up,jint ul,jint urs,jint ups,
    jobject vb,jint vp,jint vl,jint vrs,jint vps,
    jint width,jint height,jint rotation,jint inputSize,jfloat pad,jlong timestampNs,jlong sequenceNumber) {
    if(!yb||!ub||!vb||timestampNs<0||sequenceNumber<0)return env->NewStringUTF("FAIL | Invalid YUV420 prepared-frame arguments");
    Yuv420Input frame{};
    frame.y=static_cast<const uint8_t*>(env->GetDirectBufferAddress(yb));frame.yCapacity=env->GetDirectBufferCapacity(yb);
    frame.yPosition=yp;frame.yLimit=yl;frame.yRow=yrs;frame.yPixel=yps;
    frame.u=static_cast<const uint8_t*>(env->GetDirectBufferAddress(ub));frame.uCapacity=env->GetDirectBufferCapacity(ub);
    frame.uPosition=up;frame.uLimit=ul;frame.uRow=urs;frame.uPixel=ups;
    frame.v=static_cast<const uint8_t*>(env->GetDirectBufferAddress(vb));frame.vCapacity=env->GetDirectBufferCapacity(vb);
    frame.vPosition=vp;frame.vLimit=vl;frame.vRow=vrs;frame.vPixel=vps;
    frame.width=width;frame.height=height;frame.rotation=rotation;frame.pad=pad;
    if(!frame.y||!frame.u||!frame.v||frame.yCapacity<0||frame.uCapacity<0||frame.vCapacity<0)
        return env->NewStringUTF("FAIL | YUV420 planes must be direct ByteBuffers");
    std::shared_lock<std::shared_mutex> lifetimeLock(gRuntimeLifetimeMutex);
    Runtime* r=nullptr;
    { std::lock_guard<std::mutex> runtimeLock(gMutex); r=runtime(); }
    if(!r)return env->NewStringUTF("FAIL | Vulkan runtime unavailable");
    PreprocessSlot* slot=nullptr;
    const uint64_t token=reservePreprocessSlot(r,timestampNs,sequenceNumber,&slot);
    if(token==0)return env->NewStringUTF("NO_SLOT | Both Vulkan preprocessing slots are occupied");
    if(!runVulkanYuv420ToSlot(r,slot,frame,inputSize)){
        const std::string error=slot->error;releaseFillingPreprocessSlot(r,token);
        return env->NewStringUTF(("FAIL | "+error).c_str());
    }
    return env->NewStringUTF(("READY | token="+std::to_string(token)).c_str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_ru_dronegcs_ai_preprocess_VulkanYuvPreprocessor_nativeRunPreparedReducedCopyHtp(
    JNIEnv* env,jobject,jlong token,jlong timestampNs,jlong sequenceNumber,jfloatArray outputArray) {
    if(token<=0||timestampNs<0||sequenceNumber<0||!outputArray)
        return env->NewStringUTF("FAIL | Invalid prepared HTP token or frame identity");
#if DRONEGCS_HAS_LITERT_CPP
    std::shared_lock<std::shared_mutex> lifetimeLock(gRuntimeLifetimeMutex);
    std::lock_guard<std::mutex> htpLock(gHtpMutex);
    Runtime* r=nullptr;
    { std::lock_guard<std::mutex> runtimeLock(gMutex); r=runtime(); }
    if(!r||!gReducedCopySession){
        if(r)releaseReadyPreprocessSlot(r,static_cast<uint64_t>(token));
        return env->NewStringUTF("FAIL | Vulkan runtime or persistent HTP session unavailable");
    }
    auto& session=*gReducedCopySession;
    if(env->GetArrayLength(outputArray)!=static_cast<jsize>(session.outputElements)){
        releaseReadyPreprocessSlot(r,static_cast<uint64_t>(token));
        return env->NewStringUTF("FAIL | Prepared HTP output tensor shape mismatch");
    }
    PreprocessSlot* slot=nullptr;
    {
        std::lock_guard<std::mutex> stateLock(r->preprocessSlotsMutex);
        slot=findPreprocessSlotLocked(r,static_cast<uint64_t>(token));
        if(!slot||slot->state!=PreprocessSlotState::READY){
            return env->NewStringUTF("FAIL | Prepared preprocessing slot is not READY");
        }
        if(slot->timestampNs!=timestampNs||slot->sequenceNumber!=sequenceNumber){
            slot->state=PreprocessSlotState::FREE;slot->token=0;slot->timestampNs=0;slot->sequenceNumber=0;
            return env->NewStringUTF("FAIL | Prepared slot PTS/sequence does not match the source frame");
        }
        if(!slot->output.mapped||slot->output.size<session.inputElements*sizeof(float)){
            slot->state=PreprocessSlotState::FREE;slot->token=0;slot->timestampNs=0;slot->sequenceNumber=0;
            return env->NewStringUTF("FAIL | Prepared slot output buffer is smaller than the HTP input");
        }
        slot->state=PreprocessSlotState::READING;
    }
    const auto transferStart=std::chrono::steady_clock::now();
    auto inputLock=session.inputs[0].Lock(TensorBuffer::LockMode::kWrite);
    if(!inputLock){
        bool releasedSlot=false;
        {
            std::lock_guard<std::mutex> stateLock(r->preprocessSlotsMutex);
            if(slot->token==static_cast<uint64_t>(token)&&slot->state==PreprocessSlotState::READING){
                slot->state=PreprocessSlotState::FREE;slot->token=0;slot->timestampNs=0;slot->sequenceNumber=0;
                releasedSlot=true;
            }
        }
        return env->NewStringUTF(releasedSlot?"FAIL | HTP input Lock(kWrite) failed":"FAIL | Prepared slot transition READING->FREE rejected after HTP lock failure");
    }
    std::memcpy(*inputLock,slot->output.mapped,session.inputElements*sizeof(float));
    auto inputUnlock=session.inputs[0].Unlock();
    bool releasedSlot=false;
    {
        std::lock_guard<std::mutex> stateLock(r->preprocessSlotsMutex);
        if(slot->token==static_cast<uint64_t>(token)&&slot->state==PreprocessSlotState::READING){
            slot->state=PreprocessSlotState::FREE;slot->token=0;slot->timestampNs=0;slot->sequenceNumber=0;
            releasedSlot=true;
        }
    }
    if(!releasedSlot)return env->NewStringUTF("FAIL | Prepared slot transition READING->FREE rejected");
    if(!inputUnlock)return env->NewStringUTF("FAIL | HTP input Unlock failed after prepared-slot transfer");
    const double inputTransferMs=std::chrono::duration<double,std::milli>(std::chrono::steady_clock::now()-transferStart).count();
    const auto runStart=std::chrono::steady_clock::now();
    auto runResult=session.model->Run(session.inputs,session.outputs);
    const double runMs=std::chrono::duration<double,std::milli>(std::chrono::steady_clock::now()-runStart).count();
    if(!runResult)return env->NewStringUTF("FAIL | Qualcomm HTP inference failed");
    const auto readStart=std::chrono::steady_clock::now();
    auto outputLock=session.outputs[0].Lock(TensorBuffer::LockMode::kRead);
    if(!outputLock)return env->NewStringUTF("FAIL | HTP output Lock(kRead) failed");
    env->SetFloatArrayRegion(outputArray,0,static_cast<jsize>(session.outputElements),static_cast<const jfloat*>(*outputLock));
    auto outputUnlock=session.outputs[0].Unlock();
    if(!outputUnlock)return env->NewStringUTF("FAIL | HTP output Unlock failed");
    if(env->ExceptionCheck())return env->NewStringUTF("FAIL | JNI failed to copy HTP output tensor");
    const double readMs=std::chrono::duration<double,std::milli>(std::chrono::steady_clock::now()-readStart).count();
    return env->NewStringUTF(("PASS | path=VulkanPreparedSlot->oneMemcpy->HTP->YOLOTensor; copiesToHtpInput=1; prepSlotToken="+
        std::to_string(token)+"; inputTransferMs="+std::to_string(inputTransferMs)+"; runMs="+
        std::to_string(runMs)+"; readMs="+std::to_string(readMs)).c_str());
#else
    return env->NewStringUTF("UNSUPPORTED | LiteRT C++ SDK was not staged for this build");
#endif
}

extern "C" JNIEXPORT jboolean JNICALL
Java_ru_dronegcs_ai_preprocess_VulkanYuvPreprocessor_nativeReleasePreparedPreprocessSlot(
    JNIEnv*,jobject,jlong token) {
    if(token<=0)return JNI_TRUE;
    std::shared_lock<std::shared_mutex> lifetimeLock(gRuntimeLifetimeMutex);
    Runtime* r=nullptr;
    { std::lock_guard<std::mutex> runtimeLock(gMutex); r=gRuntime; }
    if(!r)return JNI_TRUE;
    return releaseReadyPreprocessSlot(r,static_cast<uint64_t>(token))?JNI_TRUE:JNI_FALSE;
}
extern "C" JNIEXPORT jstring JNICALL
Java_ru_dronegcs_ai_preprocess_VulkanYuvPreprocessor_nativeSampleP3Features(
    JNIEnv* env, jobject, jfloatArray points, jfloatArray features) {
#if DRONEGCS_HAS_LITERT_CPP
    std::shared_lock<std::shared_mutex> lifetimeLock(gRuntimeLifetimeMutex);
    std::lock_guard<std::mutex> htpLock(gHtpMutex);
    std::lock_guard<std::mutex> lock(gMutex);
    const std::string report = sampleP3Features(env, points, features);
#else
    const std::string report = "UNSUPPORTED | LiteRT C++ SDK was not staged for this build";
#endif
    return env->NewStringUTF(report.c_str());
}

extern "C" JNIEXPORT jboolean JNICALL
Java_ru_dronegcs_ai_preprocess_VulkanYuvPreprocessor_nativeProcessYuv420(
JNIEnv* env,jobject,jobject yb,jint yp,jint yl,jint yrs,jint yps,
jobject ub,jint up,jint ul,jint urs,jint ups,jobject vb,jint vp,jint vl,jint vrs,jint vps,
jint w,jint h,jint rotation,jfloatArray output,jint tw,jint th,jfloat pad) {
    if(!yb||!ub||!vb||!output||w<=0||h<=0||tw<=0||th<=0||(rotation!=0&&rotation!=90&&rotation!=180&&rotation!=270)||!std::isfinite(pad)||pad<0||pad>1)return JNI_FALSE;
    if(env->GetArrayLength(output)!=int64_t(tw)*th*3)return JNI_FALSE;
    auto* y=static_cast<uint8_t*>(env->GetDirectBufferAddress(yb));
    auto* u=static_cast<uint8_t*>(env->GetDirectBufferAddress(ub));
    auto* v=static_cast<uint8_t*>(env->GetDirectBufferAddress(vb));
    jlong yc=env->GetDirectBufferCapacity(yb),uc=env->GetDirectBufferCapacity(ub),vc=env->GetDirectBufferCapacity(vb);
    auto fits=[](jint pos,jint lim,jlong cap,jint width,jint height,jint rs,jint ps){
        if(pos<0||lim<pos||lim>cap||width<=0||height<=0||rs<=0||ps<=0)return false;
        jlong extent=jlong(width-1)*ps+1;
        return extent<=rs && jlong(pos)+jlong(height-1)*rs+extent<=lim;
    };
    int cw=(w+1)/2,ch=(h+1)/2;
    if(!y||!u||!v||!fits(yp,yl,yc,w,h,yrs,yps)||!fits(up,ul,uc,cw,ch,urs,ups)||!fits(vp,vl,vc,cw,ch,vrs,vps))return JNI_FALSE;
    uint64_t total=uint64_t(yl-yp)+uint64_t(ul-up)+uint64_t(vl-vp);
    if(total>UINT32_MAX)return JNI_FALSE;
    std::shared_lock<std::shared_mutex> lifetimeLock(gRuntimeLifetimeMutex);
    Runtime* r=nullptr;
    { std::lock_guard<std::mutex> runtimeLock(gMutex); r=runtime(); }
    if(!r)return JNI_FALSE;
    std::lock_guard<std::mutex> preprocessLock(r->preprocessMutex);
    Params p{}; p.width=w;p.height=h;p.yStride=yrs;p.yPixel=yps;p.uStride=urs;p.uPixel=ups;p.vStride=vrs;p.vPixel=vps;
    p.yOffset=0;p.uOffset=yl-yp;p.vOffset=p.uOffset+(ul-up);p.targetWidth=tw;p.targetHeight=th;p.rotation=rotation;p.pad=pad;
    letterbox(&p);
    if(!ensureBuffer(r,&r->input,total,0,&r->preprocessError))return JNI_FALSE;
    uint8_t* dst=static_cast<uint8_t*>(r->input.mapped);
    std::memcpy(dst,y+yp,yl-yp);std::memcpy(dst+p.uOffset,u+up,ul-up);std::memcpy(dst+p.vOffset,v+vp,vl-vp);
    if(!dispatch(r,p,uint32_t(total),output,env,&r->preprocessError))return JNI_FALSE;
    return JNI_TRUE;
}
extern "C" JNIEXPORT jobject JNICALL
Java_ru_dronegcs_ai_preprocess_VulkanYuvPreprocessor_nativeAcquireUvcYuyvFrame(
    JNIEnv* env, jobject, jobject sourceBuffer, jint sourceOffset, jint byteCount) {
    if (!sourceBuffer || sourceOffset < 0 || byteCount <= 0 ||
        static_cast<size_t>(byteCount) > kNativeUvcFrameMaxBytes) return nullptr;
    auto* source = static_cast<const uint8_t*>(env->GetDirectBufferAddress(sourceBuffer));
    const jlong capacity = env->GetDirectBufferCapacity(sourceBuffer);
    if (!source || capacity < 0 || static_cast<jlong>(sourceOffset) > capacity ||
        static_cast<jlong>(byteCount) > capacity - sourceOffset) return nullptr;

    std::lock_guard<std::mutex> lock(gNativeUvcFramePoolMutex);
    NativeUvcFrameSlot* selected = nullptr;
    for (auto& slot : gNativeUvcFrameSlots) {
        if (!slot.inUse) {
            selected = &slot;
            break;
        }
    }
    if (!selected) return nullptr;

    if (selected->capacity < static_cast<size_t>(byteCount)) {
        std::unique_ptr<uint8_t[]> replacement(
            new (std::nothrow) uint8_t[static_cast<size_t>(byteCount)]);
        if (!replacement) return nullptr;
        selected->bytes = std::move(replacement);
        selected->capacity = static_cast<size_t>(byteCount);
    }
    std::memcpy(selected->bytes.get(), source + sourceOffset, static_cast<size_t>(byteCount));
    jobject result = env->NewDirectByteBuffer(selected->bytes.get(), byteCount);
    if (!result) return nullptr;
    selected->inUse = true;
    return result;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_ru_dronegcs_ai_preprocess_VulkanYuvPreprocessor_nativeReleaseUvcYuyvFrame(
    JNIEnv* env, jobject, jobject frameBuffer) {
    if (!frameBuffer) return JNI_FALSE;
    void* address = env->GetDirectBufferAddress(frameBuffer);
    if (!address) return JNI_FALSE;
    std::lock_guard<std::mutex> lock(gNativeUvcFramePoolMutex);
    for (auto& slot : gNativeUvcFrameSlots) {
        if (slot.inUse && slot.bytes && slot.bytes.get() == address) {
            slot.inUse = false;
            return JNI_TRUE;
        }
    }
    return JNI_FALSE;
}

extern "C" JNIEXPORT jint JNICALL
Java_ru_dronegcs_ai_preprocess_VulkanYuvPreprocessor_nativeProcessGmcFrameDirect(
JNIEnv* env,jobject,jobject input,jint offset,jint limit,jint rowStride,jint width,jint height,
jlong frameSequenceNumber,jfloatArray flow) {
    if(!input||!flow||width<6||height<6||rowStride<width||offset<0||limit<offset||
       env->GetArrayLength(flow)<2000)return -1;
    auto* source=static_cast<const uint8_t*>(env->GetDirectBufferAddress(input));
    const jlong capacity=env->GetDirectBufferCapacity(input);
    const uint64_t required=uint64_t(height-1)*uint64_t(rowStride)+uint64_t(width);
    if(!source||capacity<0||limit>capacity||required>uint64_t(limit-offset)||required>UINT32_MAX)return -1;
    std::shared_lock<std::shared_mutex> lifetimeLock(gRuntimeLifetimeMutex);
    Runtime* r=nullptr;
    {
        std::lock_guard<std::mutex> runtimeLock(gMutex);
        r=runtime();
        if(!r||!initGmc(r))return -1;
    }
    std::lock_guard<std::mutex> gmcLock(r->gmcMutex);
    int selectedCount=0;
    if(!runGmcCornerPipeline(r,source+offset,static_cast<size_t>(limit-offset),
        width,height,rowStride,1,static_cast<int64_t>(frameSequenceNumber),env,&selectedCount,flow)) {
        r->gmcPreviousSlot=-1; r->gmcPointCounts[0]=r->gmcPointCounts[1]=0;
        r->gmcLevelCounts[0]=r->gmcLevelCounts[1]=0;
        r->lastGmcGpuTimings="gpuTimestamp=failed";
        return -1;
    }
    return selectedCount;
}

extern "C" JNIEXPORT jint JNICALL
Java_ru_dronegcs_ai_preprocess_VulkanYuvPreprocessor_nativeProcessGmcFrameYuyvDirect(
JNIEnv* env,jobject,jobject input,jint offset,jint limit,jint rowStride,jint width,jint height,
jlong frameSequenceNumber,jfloatArray flow) {
    if(!input||!flow||width<6||height<6||(width&1)||width>INT32_MAX/2||
       rowStride<width*2||offset<0||limit<offset||env->GetArrayLength(flow)<2000)return -1;
    auto* source=static_cast<const uint8_t*>(env->GetDirectBufferAddress(input));
    const jlong capacity=env->GetDirectBufferCapacity(input);
    const uint64_t required=uint64_t(height-1)*uint64_t(rowStride)+uint64_t(width-1)*2u+1u;
    if(!source||capacity<0||limit>capacity||required>uint64_t(limit-offset)||required>UINT32_MAX)return -1;
    std::shared_lock<std::shared_mutex> lifetimeLock(gRuntimeLifetimeMutex);
    Runtime* r=nullptr;
    {
        std::lock_guard<std::mutex> runtimeLock(gMutex);
        r=runtime();
        if(!r||!initGmc(r))return -1;
    }
    std::lock_guard<std::mutex> gmcLock(r->gmcMutex);
    int selectedCount=0;
    if(!runGmcCornerPipeline(r,source+offset,static_cast<size_t>(limit-offset),
        width,height,rowStride,2,static_cast<int64_t>(frameSequenceNumber),env,&selectedCount,flow)) {
        r->gmcPreviousSlot=-1; r->gmcPointCounts[0]=r->gmcPointCounts[1]=0;
        r->gmcLevelCounts[0]=r->gmcLevelCounts[1]=0;
        r->lastGmcGpuTimings="gpuTimestamp=failed";
        return -1;
    }
    return selectedCount;
}

extern "C" JNIEXPORT void JNICALL
Java_ru_dronegcs_ai_preprocess_VulkanYuvPreprocessor_nativeResetGmcHistory(JNIEnv*,jobject) {
    std::shared_lock<std::shared_mutex> lifetimeLock(gRuntimeLifetimeMutex);
    Runtime* r=nullptr;
    { std::lock_guard<std::mutex> runtimeLock(gMutex); r=gRuntime; }
    if(!r)return;
    std::lock_guard<std::mutex> gmcLock(r->gmcMutex);
    r->gmcPreviousSlot=-1;
    r->gmcPointCounts[0]=0;
    r->gmcPointCounts[1]=0;
    r->gmcLevelCounts[0]=0;
    r->gmcLevelCounts[1]=0;
    {
        std::lock_guard<std::mutex> traceLock(r->gpuTraceMutex);
        r->gpuIntervalHistory.clear();
    }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_ru_dronegcs_ai_preprocess_VulkanYuvPreprocessor_nativeSetGmcSortMode(JNIEnv*,jobject,jint mode) {
    if(mode<0||mode>1)return JNI_FALSE;
    std::shared_lock<std::shared_mutex> lifetimeLock(gRuntimeLifetimeMutex);
    Runtime* r=nullptr;
    {
        std::lock_guard<std::mutex> runtimeLock(gMutex);
        r=runtime();
        if(!r||!initGmc(r))return JNI_FALSE;
    }
    std::lock_guard<std::mutex> gmcLock(r->gmcMutex);
    r->gmcSortMode=mode;
    r->gmcPreviousSlot=-1;
    r->gmcPointCounts[0]=r->gmcPointCounts[1]=0;
    r->gmcLevelCounts[0]=r->gmcLevelCounts[1]=0;
    return JNI_TRUE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_ru_dronegcs_ai_preprocess_VulkanYuvPreprocessor_nativeSetGmcLkMode(JNIEnv*,jobject,jint mode) {
    if(mode<0||mode>1)return JNI_FALSE;
    std::shared_lock<std::shared_mutex> lifetimeLock(gRuntimeLifetimeMutex);
    Runtime* r=nullptr;
    {
        std::lock_guard<std::mutex> runtimeLock(gMutex);
        r=runtime();
        if(!r||!initGmc(r))return JNI_FALSE;
    }
    std::lock_guard<std::mutex> gmcLock(r->gmcMutex);
    if(mode==1 && (!r->gmcSubgroupArithmetic || !r->gmcLkSubgroupPipeline))return JNI_FALSE;
    r->gmcLkMode=mode;
    r->gmcPreviousSlot=-1;
    r->gmcPointCounts[0]=r->gmcPointCounts[1]=0;
    r->gmcLevelCounts[0]=r->gmcLevelCounts[1]=0;
    return JNI_TRUE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_ru_dronegcs_ai_preprocess_VulkanYuvPreprocessor_nativeSetGmcLkTileMode(JNIEnv*,jobject,jint mode) {
    if(mode<1||mode>3)return JNI_FALSE;
    std::shared_lock<std::shared_mutex> lifetimeLock(gRuntimeLifetimeMutex);
    Runtime* r=nullptr;
    {
        std::lock_guard<std::mutex> runtimeLock(gMutex);
        r=runtime();
        if(!r||!initGmc(r))return JNI_FALSE;
    }
    std::lock_guard<std::mutex> gmcLock(r->gmcMutex);
    r->gmcLkTileMode=mode;
    r->gmcPreviousSlot=-1;
    r->gmcPointCounts[0]=r->gmcPointCounts[1]=0;
    r->gmcLevelCounts[0]=r->gmcLevelCounts[1]=0;
    return JNI_TRUE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_ru_dronegcs_ai_preprocess_VulkanYuvPreprocessor_nativeSetGmcLkWorkgroupSize(JNIEnv*,jobject,jint size) {
    if(size!=32&&size!=64&&size!=128)return JNI_FALSE;
    std::shared_lock<std::shared_mutex> lifetimeLock(gRuntimeLifetimeMutex);
    Runtime* r=nullptr;
    {
        std::lock_guard<std::mutex> runtimeLock(gMutex);
        r=runtime();
        if(!r||!initGmc(r))return JNI_FALSE;
    }
    std::lock_guard<std::mutex> gmcLock(r->gmcMutex);
    r->gmcLkWorkgroupSize=size;
    r->gmcLkMode=0;
    r->gmcPreviousSlot=-1;
    r->gmcPointCounts[0]=r->gmcPointCounts[1]=0;
    r->gmcLevelCounts[0]=r->gmcLevelCounts[1]=0;
    return JNI_TRUE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_ru_dronegcs_ai_preprocess_VulkanYuvPreprocessor_nativeSetGmcLkVectorizedLoads(JNIEnv*,jobject,jboolean enabled) {
    std::shared_lock<std::shared_mutex> lifetimeLock(gRuntimeLifetimeMutex);
    Runtime* r=nullptr;
    {
        std::lock_guard<std::mutex> runtimeLock(gMutex);
        r=runtime();
        if(!r||!initGmc(r))return JNI_FALSE;
    }
    std::lock_guard<std::mutex> gmcLock(r->gmcMutex);
    r->gmcLkVectorizedLoads=enabled?1:0;
    r->gmcPreviousSlot=-1;
    r->gmcPointCounts[0]=r->gmcPointCounts[1]=0;
    r->gmcLevelCounts[0]=r->gmcLevelCounts[1]=0;
    return JNI_TRUE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_ru_dronegcs_ai_preprocess_VulkanYuvPreprocessor_nativeSetGmcLkEarlyExit(JNIEnv*,jobject,jboolean enabled) {
    std::shared_lock<std::shared_mutex> lifetimeLock(gRuntimeLifetimeMutex);
    Runtime* r=nullptr;
    {
        std::lock_guard<std::mutex> runtimeLock(gMutex);
        r=runtime();
        if(!r||!initGmc(r))return JNI_FALSE;
    }
    std::lock_guard<std::mutex> gmcLock(r->gmcMutex);
    r->gmcLkEarlyExit=enabled?1:0;
    r->gmcLkMode=0;
    r->gmcPreviousSlot=-1;
    r->gmcPointCounts[0]=r->gmcPointCounts[1]=0;
    r->gmcLevelCounts[0]=r->gmcLevelCounts[1]=0;
    return JNI_TRUE;
}

extern "C" JNIEXPORT jstring JNICALL
Java_ru_dronegcs_ai_preprocess_VulkanYuvPreprocessor_nativeGpuWorkDurationForFrame(
JNIEnv* env,jobject,jlong frameSequenceNumber,jboolean requireYolo) {
    if(frameSequenceNumber<0)
        return env->NewStringUTF("GPU_TIMING_UNAVAILABLE:INVALID_FRAME_SEQUENCE");
    std::shared_lock<std::shared_mutex> lifetimeLock(gRuntimeLifetimeMutex);
    Runtime* r=nullptr;
    { std::lock_guard<std::mutex> runtimeLock(gMutex); r=gRuntime; }
    if(!r)return env->NewStringUTF("GPU_TIMING_UNAVAILABLE:RUNTIME_NOT_CREATED");
    std::lock_guard<std::mutex> traceLock(r->gpuTraceMutex);
    if(!r->crossQueueTimestampsEnabled)
        return env->NewStringUTF("GPU_TIMING_UNAVAILABLE:CROSS_QUEUE_CLOCK_NOT_CALIBRATED");
    const GpuIntervalRecord* gmc=nullptr;
    const GpuIntervalRecord* yolo=nullptr;
    for(const auto& event:r->gpuIntervalHistory) {
        if(event.frameSequenceNumber!=static_cast<int64_t>(frameSequenceNumber)) continue;
        auto*& selected=event.gmc?gmc:yolo;
        if(!selected || event.dispatchId>selected->dispatchId) selected=&event;
    }
    if(!gmc)return env->NewStringUTF("GPU_TIMING_UNAVAILABLE:GMC_INTERVAL_MISSING");
    if(requireYolo && !yolo)return env->NewStringUTF("GPU_TIMING_UNAVAILABLE:YOLO_INTERVAL_MISSING");
    auto durationNs=[](const GpuIntervalRecord* event)->double {
        if(!event || event->validBits==0 || event->timestampPeriodNs<=0.0)return 0.0;
        const uint64_t mask=event->validBits==64?UINT64_MAX:((uint64_t(1)<<event->validBits)-1u);
        return double((event->endTick-event->startTick)&mask)*event->timestampPeriodNs;
    };
    const double gmcNs=durationNs(gmc);
    const double yoloNs=durationNs(yolo);
    if(gmcNs<=0.0 || (requireYolo && yoloNs<=0.0))
        return env->NewStringUTF("GPU_TIMING_UNAVAILABLE:INVALID_INTERVAL");
    double overlapNs=0.0;
    if(yolo) {
        if(gmc->validBits!=yolo->validBits ||
           std::abs(gmc->timestampPeriodNs-yolo->timestampPeriodNs)>1.0e-6)
            return env->NewStringUTF("GPU_TIMING_UNAVAILABLE:INCOMPATIBLE_TIMESTAMP_DOMAINS");
        uint64_t overlapTicks=0;
        if(!timestampIntervalsOverlapTicks(gmc->startTick,gmc->endTick,
            yolo->startTick,yolo->endTick,gmc->validBits,&overlapTicks))
            return env->NewStringUTF("GPU_TIMING_UNAVAILABLE:INTERVAL_UNION_FAILED");
        overlapNs=double(overlapTicks)*gmc->timestampPeriodNs;
    }
    const double unionNs=gmcNs+yoloNs-overlapNs;
    if(!std::isfinite(unionNs) || unionNs<=0.0)
        return env->NewStringUTF("GPU_TIMING_UNAVAILABLE:INVALID_UNION");
    std::ostringstream out;
    out.setf(std::ios::fixed); out.precision(0);
    out<<"GPU_TIMING_FRAME;sequence="<<frameSequenceNumber
       <<";gpuNs="<<unionNs<<";gmcNs="<<gmcNs<<";yoloNs="<<yoloNs
       <<";overlapNs="<<overlapNs<<";correlation=EXACT_FRAME_SEQUENCE";
    return env->NewStringUTF(out.str().c_str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_ru_dronegcs_ai_preprocess_VulkanYuvPreprocessor_nativeGmcTimingInfo(JNIEnv* env,jobject) {
    std::shared_lock<std::shared_mutex> lifetimeLock(gRuntimeLifetimeMutex);
    Runtime* r=nullptr;
    { std::lock_guard<std::mutex> runtimeLock(gMutex); r=gRuntime; }
    if(!r)return env->NewStringUTF("gpuTimestamp=runtime-not-created");
    std::lock_guard<std::mutex> gmcLock(r->gmcMutex);
    uint64_t gmcStart=0,gmcEnd=0,yoloStart=0,yoloEnd=0;
    bool gmcTimestampsValid=false,yoloTimestampsValid=false;
    double presentGpuMs=-1.0;
    std::vector<GpuIntervalRecord> intervalHistory;
    uint32_t yoloTimestampValidBits=0,lastYoloQueueFamily=UINT32_MAX;
    {
        std::lock_guard<std::mutex> traceLock(r->gpuTraceMutex);
        gmcStart=r->lastGmcGpuStartTick; gmcEnd=r->lastGmcGpuEndTick;
        yoloStart=r->lastYoloGpuStartTick; yoloEnd=r->lastYoloGpuEndTick;
        gmcTimestampsValid=r->lastGmcGpuTimestampsValid;
        yoloTimestampsValid=r->lastYoloGpuTimestampsValid;
        presentGpuMs=r->lastPresentationGpuIntervalMs;
        yoloTimestampValidBits=r->lastYoloTimestampValidBits;
        lastYoloQueueFamily=r->lastYoloQueueFamily;
        r->lastGmcGpuStartTick=0; r->lastGmcGpuEndTick=0;
        r->lastYoloGpuStartTick=0; r->lastYoloGpuEndTick=0;
        r->lastGmcGpuTimestampsValid=false; r->lastYoloGpuTimestampsValid=false;
        intervalHistory=r->gpuIntervalHistory;
    }
    double gmcMs=0.0,yoloMs=0.0;
    double gmcQueueLockWaitMs=0.0,gmcSubmitCallMs=0.0,gmcFenceWaitMs=0.0;
    double yoloQueueLockWaitMs=0.0,yoloSubmitCallMs=0.0,yoloFenceWaitMs=0.0;
    if(gmcTimestampsValid && r->gmcTimestampPeriodNs>0.0) {
        uint64_t delta=gmcEnd-gmcStart;
        if(r->gmcTimestampValidBits<64)delta&=((uint64_t(1)<<r->gmcTimestampValidBits)-1u);
        gmcMs=double(delta)*r->gmcTimestampPeriodNs/1.0e6;
    }
    if(yoloTimestampsValid && r->computeTimestampPeriodNs>0.0 && yoloTimestampValidBits>0) {
        uint64_t delta=yoloEnd-yoloStart;
        if(yoloTimestampValidBits<64)delta&=((uint64_t(1)<<yoloTimestampValidBits)-1u);
        yoloMs=double(delta)*r->computeTimestampPeriodNs/1.0e6;
    }
    {
        std::lock_guard<std::mutex> traceLock(r->gpuTraceMutex);
        gmcQueueLockWaitMs=r->lastGmcQueueLockWaitMs;
        gmcSubmitCallMs=r->lastGmcSubmitCallMs;
        gmcFenceWaitMs=r->lastGmcFenceWaitMs;
        yoloQueueLockWaitMs=r->lastYoloQueueLockWaitMs;
        yoloSubmitCallMs=r->lastYoloSubmitCallMs;
        yoloFenceWaitMs=r->lastYoloFenceWaitMs;
    }
    constexpr int64_t kGpuOverlapWindowNs=5'000'000'000LL;
    const int64_t nowNs=steadyClockNs(std::chrono::steady_clock::now());
    std::vector<const GpuIntervalRecord*> gmcEvents,yoloEvents;
    for(const auto& event:intervalHistory) {
        if(event.hostCompletionNs<=0 || nowNs<event.hostCompletionNs ||
           nowNs-event.hostCompletionNs>kGpuOverlapWindowNs) continue;
        (event.gmc?gmcEvents:yoloEvents).push_back(&event);
    }
    uint64_t comparedPairs=0,overlapPairs=0,ambiguousPairs=0,mismatchedPairs=0;
    bool overlapMeasured=false;
    bool overlapDetected=false;
    double overlapMs=0.0;
    double gmcHostSubmitMs=0.0,yoloHostSubmitMs=0.0;
    double gmcHostFenceWaitMs=0.0,yoloHostFenceWaitMs=0.0;
    uint64_t latestGmcDispatchId=0,latestYoloDispatchId=0;
    for(const auto* event:gmcEvents) {
        if(event->dispatchId>latestGmcDispatchId) {
            latestGmcDispatchId=event->dispatchId;
            gmcHostSubmitMs=double(event->hostSubmitEndNs-event->hostSubmitStartNs)/1.0e6;
            gmcHostFenceWaitMs=double(event->hostFenceWaitEndNs-event->hostFenceWaitStartNs)/1.0e6;
        }
    }
    for(const auto* event:yoloEvents) {
        if(event->dispatchId>latestYoloDispatchId) {
            latestYoloDispatchId=event->dispatchId;
            yoloHostSubmitMs=double(event->hostSubmitEndNs-event->hostSubmitStartNs)/1.0e6;
            yoloHostFenceWaitMs=double(event->hostFenceWaitEndNs-event->hostFenceWaitStartNs)/1.0e6;
        }
    }
    std::string overlapReason;
    if(!r->crossQueueTimestampsEnabled) {
        overlapReason="calibrated-timestamp-extension-unavailable";
    } else if(gmcEvents.empty() || yoloEvents.empty()) {
        overlapReason="rolling-history-missing-gmc-or-yolo-event";
    } else {
        for(const auto* gmcEvent:gmcEvents) {
            for(const auto* yoloEvent:yoloEvents) {
                if(gmcEvent->validBits==0 || gmcEvent->validBits!=yoloEvent->validBits ||
                   std::fabs(gmcEvent->timestampPeriodNs-yoloEvent->timestampPeriodNs)>0.000001) {
                    mismatchedPairs++;
                    continue;
                }
                if(gmcEvent->validBits<64) {
                    const uint64_t mask=(uint64_t(1)<<gmcEvent->validBits)-1u;
                    const uint64_t gmcDurationTicks=(gmcEvent->endTick-gmcEvent->startTick)&mask;
                    const uint64_t yoloDurationTicks=(yoloEvent->endTick-yoloEvent->startTick)&mask;
                    const int64_t hostDeltaNs=gmcEvent->hostCompletionNs>=yoloEvent->hostCompletionNs
                        ? gmcEvent->hostCompletionNs-yoloEvent->hostCompletionNs
                        : yoloEvent->hostCompletionNs-gmcEvent->hostCompletionNs;
                    const long double halfWrapNs=std::ldexp(1.0L,int(gmcEvent->validBits)-1)*
                        static_cast<long double>(gmcEvent->timestampPeriodNs);
                    const long double durationGuardNs=static_cast<long double>(
                        std::max(gmcDurationTicks,yoloDurationTicks))*gmcEvent->timestampPeriodNs;
                    if(static_cast<long double>(hostDeltaNs)+durationGuardNs>=halfWrapNs) {
                        ambiguousPairs++;
                        continue;
                    }
                }
                uint64_t pairOverlapTicks=0;
                if(!timestampIntervalsOverlapTicks(gmcEvent->startTick,gmcEvent->endTick,
                        yoloEvent->startTick,yoloEvent->endTick,gmcEvent->validBits,&pairOverlapTicks)) {
                    ambiguousPairs++;
                    continue;
                }
                comparedPairs++;
                overlapMeasured=true;
                if(pairOverlapTicks>0) {
                    overlapPairs++;
                    overlapDetected=true;
                    overlapMs+=double(pairOverlapTicks)*gmcEvent->timestampPeriodNs/1.0e6;
                }
            }
        }
        if(overlapMeasured) {
            overlapReason="rolling-history-5s-comparable-device-timestamp-domain";
        } else if(mismatchedPairs>0) {
            overlapReason="queue-timestamp-domain-or-valid-bits-mismatch";
        } else {
            overlapReason="timestamp-interval-wrap-ambiguous";
        }
    }
    std::ostringstream trace;
    trace.setf(std::ios::fixed); trace.precision(3);
    trace << r->lastGmcGpuTimings
          // YOLO uses qf1/queue0; Present uses qf0/queue1; GMC uses qf0/queue2.
          << ";gmcQueueFamily=" << r->queueFamily
          << ";gmcFamilyAvailableQueueCount=" << r->queueFamilyAvailableCount
          << ";gmcQueueIndex=" << r->queueIndex << ";yoloQueueIndex=" << r->isolatedPreprocessQueueIndex
          << ";presentationQueueFamily=" << r->presentationQueueFamily
          << ";presentationQueueIndex=" << r->presentationQueueIndex
          << ";gmcYoloSeparateVkQueues=yes"
          << ";yoloQueueFamily=" << r->isolatedPreprocessQueueFamily
          << ";lastYoloQueueFamily=" << lastYoloQueueFamily
          << ";yoloQueueIndex=" << r->isolatedPreprocessQueueIndex
          << ";yoloBufferSharing=CONCURRENT(qf" << r->queueFamily << ",qf" << r->isolatedPreprocessQueueFamily << ")"
          << ";queueFamilyIsolation=ACTIVE_YOLO_QF1_QUEUE0_PRESENT_QF0_QUEUE1_GMC_QF0_QUEUE2"
          << ";gmcGpuIntervalMs=" << gmcMs
          << ";yoloGpuIntervalMs=" << yoloMs
          << ";presentGpuIntervalMs=" << (presentGpuMs>=0.0?std::to_string(presentGpuMs):"unavailable")
          << ";gmcGpuHistoryEvents=" << gmcEvents.size()
          << ";yoloGpuHistoryEvents=" << yoloEvents.size()
          << ";gmcYoloGpuComparedPairs=" << comparedPairs
          << ";gmcYoloGpuOverlapPairs=" << overlapPairs
          << ";gmcYoloGpuAmbiguousPairs=" << ambiguousPairs
          << ";gmcYoloGpuTimestampMismatchPairs=" << mismatchedPairs
          << ";gmcLatestGpuDispatchId=" << latestGmcDispatchId
          << ";yoloLatestGpuDispatchId=" << latestYoloDispatchId
          << ";gmcHostSubmitMs=" << gmcHostSubmitMs
          << ";yoloHostSubmitMs=" << yoloHostSubmitMs
          << ";gmcHostFenceWaitMs=" << gmcHostFenceWaitMs
          << ";yoloHostFenceWaitMs=" << yoloHostFenceWaitMs
          << ";gmcYoloGpuOverlapWindowMs=5000"
          << ";gmcQueueLockWaitMs=" << gmcQueueLockWaitMs
          << ";gmcSubmitCallMs=" << gmcSubmitCallMs
          << ";gmcFenceWaitMs=" << gmcFenceWaitMs
          << ";yoloQueueLockWaitMs=" << yoloQueueLockWaitMs
          << ";yoloSubmitCallMs=" << yoloSubmitCallMs
          << ";yoloFenceWaitMs=" << yoloFenceWaitMs
          << ";crossQueueTimestampExtension=" << r->crossQueueTimestampExtension
          << ";crossQueueTimestampsComparable=" << (r->crossQueueTimestampsEnabled?"yes":"no")
          << ";gmcYoloGpuOverlapMs=";
    if(overlapMeasured) trace << overlapMs;
    else trace << "unavailable";
    trace << ";gmcYoloGpuOverlapDetected=" << (overlapMeasured?(overlapDetected?"yes":"no"):"unavailable")
          << ";gmcYoloGpuOverlapMeasured=" << (overlapMeasured?"yes":"no")
          << ";gmcYoloGpuOverlapReason=" << overlapReason;
    const std::string timing=trace.str();
    return env->NewStringUTF(timing.c_str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_ru_dronegcs_ai_preprocess_VulkanYuvPreprocessor_nativeGmcStatus(JNIEnv* env,jobject) {
    std::shared_lock<std::shared_mutex> lifetimeLock(gRuntimeLifetimeMutex);
    Runtime* r=nullptr;
    { std::lock_guard<std::mutex> runtimeLock(gMutex); r=gRuntime; }
    if(!r)return env->NewStringUTF("NOT_INITIALIZED | Vulkan YUV Runtime has not been created");
    std::lock_guard<std::mutex> gmcLock(r->gmcMutex);
    std::string status;
    if(!r->gmcInitAttempted) status="NOT_INITIALIZED | GMC pipelines are lazy and have not been requested";
    else if(!r->gmcInitialized) status="FAILED | "+r->gmcError;
    else if(!r->gmcError.empty()) status="FAILED | "+r->gmcError;
    else status="READY | Vulkan GMC half-gray + GPU NMS + "+std::string(r->gmcSortMode==0?"reference bitonic":"fused-workgroup bitonic")+" top-128 + GPU pyramidal LK "+std::string(r->gmcLkMode==1?"subgroup arithmetic reductions":"shared-tree reductions")+" with shared 22x22 current-patch tile cache | lkWorkgroup="+std::to_string(r->gmcLkWorkgroupSize)+" | tileMode="+std::to_string(r->gmcLkTileMode)+" | vectorizedLoads="+std::to_string(r->gmcLkVectorizedLoads)+" | convergenceEarlyExit="+std::to_string(r->gmcLkEarlyExit)+" | subgroupSize="+std::to_string(r->gmcSubgroupSize)+" | no intermediate readback; compact flow plus optional Test Lab iteration counters | maxCandidates=32768 | maxSelected=128";
    return env->NewStringUTF(status.c_str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_ru_dronegcs_ai_preprocess_VulkanYuvPreprocessor_nativeRequestSynchronizationValidation(JNIEnv* env,jobject) {
    std::lock_guard<std::mutex> lock(gMutex);
    if(gRuntime) {
        gValidationRequested=true;
        return env->NewStringUTF(("ALREADY_INITIALIZED | current="+gRuntime->validationStatus+"; synchronization validation requested for next runtime").c_str());
    }
    gValidationRequested=true;
    return env->NewStringUTF("REQUESTED | VK_LAYER_KHRONOS_validation synchronization validation will be enabled if the Android loader exposes the layer and extensions");
}

extern "C" JNIEXPORT jstring JNICALL
Java_ru_dronegcs_ai_preprocess_VulkanYuvPreprocessor_nativeValidationReport(JNIEnv* env,jobject) {
    std::shared_lock<std::shared_mutex> lifetimeLock(gRuntimeLifetimeMutex);
    Runtime* r=nullptr;bool requested=false;
    { std::lock_guard<std::mutex> lock(gMutex);r=gRuntime;requested=gValidationRequested; }
    if(!r)return env->NewStringUTF(requested?"REQUESTED_PENDING | Vulkan runtime not created yet":"DISABLED | synchronization validation was not requested");
    std::string report="status="+r->validationStatus+";errors="+std::to_string(r->validationErrorCount.load(std::memory_order_relaxed))+
        ";warnings="+std::to_string(r->validationWarningCount.load(std::memory_order_relaxed));
    {
        std::lock_guard<std::mutex> lock(r->validationMutex);
        for(const auto& message:r->validationMessages)report+=";message="+message;
    }
    return env->NewStringUTF(report.c_str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_ru_dronegcs_ai_preprocess_VulkanYuvPreprocessor_nativeGpuSchedulingProbe(JNIEnv* env,jobject) {
    std::shared_lock<std::shared_mutex> lifetimeLock(gRuntimeLifetimeMutex);
    Runtime* active=nullptr;
    {
        std::lock_guard<std::mutex> lock(gMutex);
        active=gRuntime;
    }
    if(active && active->physical) {
        uint32_t familyCount=0;
        vkGetPhysicalDeviceQueueFamilyProperties(active->physical,&familyCount,nullptr);
        std::vector<VkQueueFamilyProperties> families(familyCount);
        if(familyCount) vkGetPhysicalDeviceQueueFamilyProperties(active->physical,&familyCount,families.data());
        const std::string report="GPU_SCHEDULING_PROBE | source=active_runtime;surface="+
            std::string(active->presentationSurface?"attached":"not_attached")+";"+
            buildGpuSchedulingProbe(active->physical,families,active->presentationSurface)+
            ";lpacRuntimeStatus=not_exposed_by_public_android_vulkan_api";
        return env->NewStringUTF(report.c_str());
    }

    VkApplicationInfo appInfo{VK_STRUCTURE_TYPE_APPLICATION_INFO};
    appInfo.pApplicationName="DroneGCS Test Lab GPU probe";
    appInfo.applicationVersion=1;
    appInfo.pEngineName="DroneGCS";
    appInfo.engineVersion=1;
    appInfo.apiVersion=VK_API_VERSION_1_1;
    VkInstanceCreateInfo instanceInfo{VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO};
    instanceInfo.pApplicationInfo=&appInfo;
    VkInstance instance=VK_NULL_HANDLE;
    VkResult result=vkCreateInstance(&instanceInfo,nullptr,&instance);
    if(result!=VK_SUCCESS) {
        const std::string report="GPU_SCHEDULING_PROBE_UNAVAILABLE | vkCreateInstance="+std::to_string(result);
        return env->NewStringUTF(report.c_str());
    }
    uint32_t deviceCount=0;
    result=vkEnumeratePhysicalDevices(instance,&deviceCount,nullptr);
    if(result!=VK_SUCCESS || deviceCount==0) {
        vkDestroyInstance(instance,nullptr);
        const std::string report="GPU_SCHEDULING_PROBE_UNAVAILABLE | vkEnumeratePhysicalDevices="+
            std::to_string(result)+";deviceCount="+std::to_string(deviceCount);
        return env->NewStringUTF(report.c_str());
    }
    std::vector<VkPhysicalDevice> devices(deviceCount);
    result=vkEnumeratePhysicalDevices(instance,&deviceCount,devices.data());
    if(result!=VK_SUCCESS) {
        vkDestroyInstance(instance,nullptr);
        const std::string report="GPU_SCHEDULING_PROBE_UNAVAILABLE | physical-device enumeration failed="+std::to_string(result);
        return env->NewStringUTF(report.c_str());
    }
    std::ostringstream report;
    report << "GPU_SCHEDULING_PROBE | source=temporary_instance;surface=not_attached;physicalDevices=" << deviceCount;
    for(uint32_t i=0;i<deviceCount;i++) {
        uint32_t familyCount=0;
        vkGetPhysicalDeviceQueueFamilyProperties(devices[i],&familyCount,nullptr);
        std::vector<VkQueueFamilyProperties> families(familyCount);
        if(familyCount) vkGetPhysicalDeviceQueueFamilyProperties(devices[i],&familyCount,families.data());
        report << ";gpu" << i << "{" << buildGpuSchedulingProbe(devices[i],families,VK_NULL_HANDLE) << "}";
    }
    report << ";lpacRuntimeStatus=not_exposed_by_public_android_vulkan_api";
    vkDestroyInstance(instance,nullptr);
    const std::string output=report.str();
    return env->NewStringUTF(output.c_str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_ru_dronegcs_ai_preprocess_VulkanYuvPreprocessor_nativeInfo(JNIEnv* env,jobject) {
    std::lock_guard<std::mutex> lock(gMutex);Runtime* r=runtime();
    std::string s;
    if(!r)s="Vulkan YUV unavailable";
    else {
        VkPhysicalDeviceProperties p{};
        vkGetPhysicalDeviceProperties(r->physical,&p);
        uint32_t extensionCount=0;
        bool ahwbInterop=false;
        bool dmaBufInterop=false;
        bool externalMemoryFd=false;
        if(vkEnumerateDeviceExtensionProperties(r->physical,nullptr,&extensionCount,nullptr)==VK_SUCCESS) {
            std::vector<VkExtensionProperties> extensions(extensionCount);
            if(vkEnumerateDeviceExtensionProperties(r->physical,nullptr,&extensionCount,extensions.data())==VK_SUCCESS) {
                for(const auto& extension:extensions) {
                    ahwbInterop = ahwbInterop || std::strcmp(extension.extensionName,
                        VK_ANDROID_EXTERNAL_MEMORY_ANDROID_HARDWARE_BUFFER_EXTENSION_NAME)==0;
                    dmaBufInterop = dmaBufInterop || std::strcmp(extension.extensionName,
                        "VK_EXT_external_memory_dma_buf")==0;
                    externalMemoryFd = externalMemoryFd || std::strcmp(extension.extensionName,
                        "VK_KHR_external_memory_fd")==0;
                }
            }
        }
        s=std::string("READY | ")+p.deviceName+" | Vulkan YUV compute | persistent mapped buffers | CHW FP32 readback | VK_ANDROID_external_memory_android_hardware_buffer="+(ahwbInterop?"yes":"no")+
            " | VK_EXT_external_memory_dma_buf="+(dmaBufInterop?"yes":"no")+
            " | VK_KHR_external_memory_fd="+(externalMemoryFd?"yes":"no")+
            " | validation="+r->validationStatus+" | validationErrors="+std::to_string(r->validationErrorCount.load(std::memory_order_relaxed))+
            " | validationWarnings="+std::to_string(r->validationWarningCount.load(std::memory_order_relaxed));
    }
    return env->NewStringUTF(s.c_str());
}
extern "C" JNIEXPORT jstring JNICALL
Java_ru_dronegcs_ai_preprocess_VulkanYuvPreprocessor_nativeAttachPresentationSurface(
    JNIEnv* env,jobject,jobject surface,jint width,jint height) {
    if(!surface) return env->NewStringUTF("FAIL | Android Surface is null");
    ANativeWindow* window=ANativeWindow_fromSurface(env,surface);
    if(!window) return env->NewStringUTF("FAIL | ANativeWindow_fromSurface returned null");
    std::lock_guard<std::mutex> lock(gMutex);
    Runtime* r=runtimeForInitialSurface(&window);
    if(!r) {
        if(window) ANativeWindow_release(window);
        return env->NewStringUTF("FAIL | Surface-aware production Vulkan runtime initialization failed");
    }
    std::lock_guard<std::mutex> presentationLock(r->presentationMutex);
    if(((window==nullptr) && r->presentationWindow && r->presentationSurface) ||
       (window && r->presentationWindow==window && r->presentationSurface)) {
        if(window) ANativeWindow_release(window);
        r->presentationRequestedWidth=static_cast<uint32_t>(std::max(0,jint(width)));
        r->presentationRequestedHeight=static_cast<uint32_t>(std::max(0,jint(height)));
        if(!createPresentationSwapchain(r,static_cast<uint32_t>(std::max(0,jint(width))),
                                          static_cast<uint32_t>(std::max(0,jint(height))))) {
            const std::string report="FAIL | "+r->error;
            return env->NewStringUTF(report.c_str());
        }
        const std::string report="SWAPCHAIN_READY | extent="+
            std::to_string(r->presentationExtent.width)+"x"+
            std::to_string(r->presentationExtent.height)+" | images="+
            std::to_string(r->presentationImages.size())+" | format="+
            std::to_string(static_cast<int>(r->presentationFormat))+
            " | gmcQueueFamily="+std::to_string(r->queueFamily)+
        " | gmc_global_priority="+r->gmcGlobalPriority+
            " | gmcFamilyAvailableQueueCount="+std::to_string(r->queueFamilyAvailableCount)+
            " | gmcFamilyRequestedQueueCount="+std::to_string(r->queueCount)+
            " | gmcQueueIndex="+std::to_string(r->queueIndex)+" | yoloQueueFamily="+std::to_string(r->isolatedPreprocessQueueFamily)+" | yoloQueueIndex="+std::to_string(r->isolatedPreprocessQueueIndex)+" | presentationQueueFamily="+std::to_string(r->presentationQueueFamily)+
            " | presentationQueueIndex="+std::to_string(r->presentationQueueIndex)+
            " | surfaceAwarePhysicalSelection="+(r->physicalDeviceSelectedWithSurface?"yes":"no")+
            " | sameProductionVkDevice=yes | surfaceReused=yes | framePresentation=video-draw-path-ready";
        return env->NewStringUTF(report.c_str());
    }
    destroyPresentation(r);
    r->presentationWindow=window;
    r->presentationRequestedWidth=static_cast<uint32_t>(std::max(0,jint(width)));
    r->presentationRequestedHeight=static_cast<uint32_t>(std::max(0,jint(height)));
    VkAndroidSurfaceCreateInfoKHR surfaceInfo{VK_STRUCTURE_TYPE_ANDROID_SURFACE_CREATE_INFO_KHR};
    surfaceInfo.window=window;
    VkResult vr=vkCreateAndroidSurfaceKHR(r->instance,&surfaceInfo,nullptr,&r->presentationSurface);
    if(vr!=VK_SUCCESS) {
        r->error=vkError("vkCreateAndroidSurfaceKHR",vr);
        const std::string report="FAIL | "+r->error;
        destroyPresentation(r);
        r->error=report;
        return env->NewStringUTF(report.c_str());
    }
    if(!createPresentationSwapchain(r,static_cast<uint32_t>(std::max(0,jint(width))),
                                      static_cast<uint32_t>(std::max(0,jint(height))))) {
        const std::string report="FAIL | "+r->error;
        destroyPresentation(r);
        r->error=report;
        return env->NewStringUTF(report.c_str());
    }
    const std::string report="SWAPCHAIN_READY | extent="+
        std::to_string(r->presentationExtent.width)+"x"+
        std::to_string(r->presentationExtent.height)+" | images="+
        std::to_string(r->presentationImages.size())+" | format="+
        std::to_string(static_cast<int>(r->presentationFormat))+
        " | gmcQueueFamily="+std::to_string(r->queueFamily)+
        " | gmcFamilyAvailableQueueCount="+std::to_string(r->queueFamilyAvailableCount)+
        " | gmcFamilyRequestedQueueCount="+std::to_string(r->queueCount)+
        " | gmcQueueIndex="+std::to_string(r->queueIndex)+" | yoloQueueFamily="+std::to_string(r->isolatedPreprocessQueueFamily)+" | yoloQueueIndex="+std::to_string(r->isolatedPreprocessQueueIndex)+" | presentationQueueFamily="+std::to_string(r->presentationQueueFamily)+
        " | presentationQueueIndex="+std::to_string(r->presentationQueueIndex)+
        " | surfaceAwarePhysicalSelection="+(r->physicalDeviceSelectedWithSurface?"yes":"no")+
        " | sameProductionVkDevice=yes | framePresentation=video-draw-path-ready";
    return env->NewStringUTF(report.c_str());
}


namespace {
bool getDirectPlane(JNIEnv* env,jobject buffer,jint position,jint limit,jint rowStride,jint pixelStride,
                    int width,int height,const uint8_t** data,size_t* byteCount,std::string* error) {
    if(!buffer || width<=0 || height<=0 || rowStride<=0 || pixelStride<=0 ||
       position<0 || limit<position) {
        *error="Invalid direct-buffer plane metadata"; return false;
    }
    const jlong capacity=env->GetDirectBufferCapacity(buffer);
    auto* base=static_cast<const uint8_t*>(env->GetDirectBufferAddress(buffer));
    if(!base || capacity<0 || static_cast<jlong>(limit)>capacity) {
        *error="Plane must be a direct ByteBuffer with a valid limit"; return false;
    }
    const uint64_t rowBytes=uint64_t(width-1)*uint64_t(pixelStride)+1u;
    if(rowBytes>uint64_t(rowStride)) {
        *error="Plane rowStride is smaller than its pixel layout"; return false;
    }
    const uint64_t required=uint64_t(height-1)*uint64_t(rowStride)+rowBytes;
    const uint64_t available=uint64_t(limit-position);
    if(required>available || required>SIZE_MAX) {
        *error="Plane limit does not cover the requested frame"; return false;
    }
    *data=base+position;
    *byteCount=static_cast<size_t>(required);
    return true;
}

int presentationSurfaceTransformDegrees(VkSurfaceTransformFlagBitsKHR transform) {
    switch(transform) {
        case VK_SURFACE_TRANSFORM_IDENTITY_BIT_KHR: return 0;
        case VK_SURFACE_TRANSFORM_ROTATE_90_BIT_KHR: return 90;
        case VK_SURFACE_TRANSFORM_ROTATE_180_BIT_KHR: return 180;
        case VK_SURFACE_TRANSFORM_ROTATE_270_BIT_KHR: return 270;
        default: return -1;
    }
}

std::string presentVideoFrame(Runtime* r,const uint8_t* y,size_t yBytes,int yStride,int yPixel,
                              const uint8_t* u,size_t uBytes,int uStride,int uPixel,
                              const uint8_t* v,size_t vBytes,int vStride,int vPixel,
                              const uint8_t* packed,size_t packedBytes,int packedStride,
                              int width,int height,bool packedYuyv,int colorStandard,int fullRange,int rotationDegrees) {
    // Allow full-resolution 4K/8K YUV presentation; the actual Vulkan storage-buffer limit is checked below.
    constexpr VkDeviceSize kMaxVideoUploadBytes=64u*1024u*1024u;
    if(!r) return "NOT_READY | Vulkan runtime is not initialized";
    if(!r->presentationQueue || r->presentationQueue==r->queue ||
       r->presentationQueue==r->isolatedPreprocessQueue)
        return "FAIL | Dedicated Vulkan presentation queue is unavailable";
    if(width<=0 || height<=0 || width>8192 || height>8192 ||
       (colorStandard!=0 && colorStandard!=1) || (fullRange!=0 && fullRange!=1) ||
       (rotationDegrees!=0 && rotationDegrees!=90 && rotationDegrees!=180 && rotationDegrees!=270)) {
        return "FAIL | Invalid video dimensions or color metadata";
    }
    if(packedYuyv) {
        if(!packed || (width&1) || packedStride<width*2 ||
           uint64_t(height-1)*uint64_t(packedStride)+uint64_t(width)*2u>packedBytes) {
            return "FAIL | Invalid packed YUYV layout";
        }
    } else {
        const int chromaWidth=(width+1)/2, chromaHeight=(height+1)/2;
        if(!y || !u || !v || yStride<=0 || yPixel<=0 || uStride<=0 || uPixel<=0 ||
           vStride<=0 || vPixel<=0 ||
           uint64_t(width-1)*uint64_t(yPixel)+1u>uint64_t(yStride) ||
           uint64_t(chromaWidth-1)*uint64_t(uPixel)+1u>uint64_t(uStride) ||
           uint64_t(chromaWidth-1)*uint64_t(vPixel)+1u>uint64_t(vStride)) {
            return "FAIL | Invalid YUV420 plane layout";
        }
        const uint64_t requiredY=uint64_t(height-1)*uint64_t(yStride)+uint64_t(width-1)*uint64_t(yPixel)+1u;
        const uint64_t requiredU=uint64_t(chromaHeight-1)*uint64_t(uStride)+uint64_t(chromaWidth-1)*uint64_t(uPixel)+1u;
        const uint64_t requiredV=uint64_t(chromaHeight-1)*uint64_t(vStride)+uint64_t(chromaWidth-1)*uint64_t(vPixel)+1u;
        if(requiredY>yBytes || requiredU>uBytes || requiredV>vBytes) {
            return "FAIL | YUV420 plane data is shorter than its declared layout";
        }
    }
    uint64_t yOffset=0,uOffset=0,vOffset=0,totalBytes=0;
    if(packedYuyv) {
        totalBytes=packedBytes;
    } else {
        yOffset=0;
        uOffset=(uint64_t(yBytes)+3u)&~uint64_t(3u);
        vOffset=(uOffset+uint64_t(uBytes)+3u)&~uint64_t(3u);
        totalBytes=vOffset+uint64_t(vBytes);
    }
    if(totalBytes==0 || totalBytes>kMaxVideoUploadBytes) {
        return "FAIL | Video upload exceeds the bounded staging capacity";
    }
    VkPhysicalDeviceProperties properties{};
    vkGetPhysicalDeviceProperties(r->physical,&properties);
    if(totalBytes>properties.limits.maxStorageBufferRange) {
        return "FAIL | Video upload exceeds maxStorageBufferRange";
    }
    if(!r->presentationSwapchain || r->presentationFrames.empty() ||
       !r->presentationImageAvailable || !r->presentationFence)
        return "NOT_READY | Presentation swapchain/resources are not ready";
    const int surfaceTransformDegrees=presentationSurfaceTransformDegrees(r->presentationCurrentTransform);
    if(surfaceTransformDegrees<0)
        return "FAIL | Unsupported Vulkan surface transform for video presentation";
    // Swapchain preTransform is IDENTITY, so Android applies currentTransform
    // after rendering. Source sampling and CENTER_CROP geometry therefore use
    // source rotation only; surface rotation is not a second source rotation.
    const int composedDisplayRotationDegrees=rotationDegrees;
    VkResult vr=vkWaitForFences(r->device,1,&r->presentationFence,VK_TRUE,0);
    if(vr==VK_TIMEOUT) return "DROPPED | Previous presentation submission is still in flight";
    if(vr!=VK_SUCCESS) {
        const std::string report="FAIL | "+vkError("vkWaitForFences(video)",vr);
        invalidatePresentationSwapchain(r); return report;
    }
    if(r->presentationTimestampPending && r->presentationTimestampPool && r->presentationTimestampValidBits>0) {
        uint64_t presentTicks[2]{};
        const VkResult queryResult=vkGetQueryPoolResults(r->device,r->presentationTimestampPool,0,2,
            sizeof(presentTicks),presentTicks,sizeof(uint64_t),VK_QUERY_RESULT_64_BIT);
        double measuredPresentMs=-1.0;
        if(queryResult==VK_SUCCESS) {
            uint64_t delta=presentTicks[1]-presentTicks[0];
            if(r->presentationTimestampValidBits<64) delta&=((uint64_t(1)<<r->presentationTimestampValidBits)-1u);
            VkPhysicalDeviceProperties presentProperties{};
            vkGetPhysicalDeviceProperties(r->physical,&presentProperties);
            measuredPresentMs=double(delta)*presentProperties.limits.timestampPeriod/1.0e6;
        }
        {
            std::lock_guard<std::mutex> traceLock(r->gpuTraceMutex);
            r->lastPresentationGpuIntervalMs=measuredPresentMs;
        }
        r->presentationTimestampPending=false;
    }
    const VkBuffer previousBuffer=r->presentationSource.handle;
    if(!ensureBuffer(r,&r->presentationSource,static_cast<VkDeviceSize>(totalBytes),0))
        return "FAIL | "+r->error;
    if(r->presentationSource.size>properties.limits.maxStorageBufferRange) {
        return "FAIL | Allocated video storage buffer exceeds maxStorageBufferRange";
    }
    if(previousBuffer!=r->presentationSource.handle) {
        VkDescriptorBufferInfo bufferInfo{r->presentationSource.handle,0,r->presentationSource.size};
        VkWriteDescriptorSet write{VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET};
        write.dstSet=r->presentationDescriptorSet; write.dstBinding=0; write.descriptorCount=1;
        write.descriptorType=VK_DESCRIPTOR_TYPE_STORAGE_BUFFER; write.pBufferInfo=&bufferInfo;
        vkUpdateDescriptorSets(r->device,1,&write,0,nullptr);
    }
    auto* destination=static_cast<uint8_t*>(r->presentationSource.mapped);
    if(packedYuyv) {
        std::memcpy(destination,packed,static_cast<size_t>(totalBytes));
    } else {
        std::memcpy(destination+yOffset,y,yBytes);
        std::memcpy(destination+uOffset,u,uBytes);
        std::memcpy(destination+vOffset,v,vBytes);
    }
    const size_t padded=(static_cast<size_t>(totalBytes)+3u)&~size_t(3u);
    if(padded>static_cast<size_t>(totalBytes))
        std::memset(destination+totalBytes,0,padded-static_cast<size_t>(totalBytes));
    if(!flush(r,r->presentationSource)) return "FAIL | "+r->error;

    uint32_t imageIndex=0;
    vr=vkAcquireNextImageKHR(r->device,r->presentationSwapchain,0,
        r->presentationImageAvailable,VK_NULL_HANDLE,&imageIndex);
    if(vr==VK_NOT_READY || vr==VK_TIMEOUT) return "DROPPED | No swapchain image immediately available";
    if(vr==VK_ERROR_OUT_OF_DATE_KHR) {
        std::ostringstream report;
        report << "RECREATE_REQUIRED | " << vkError("vkAcquireNextImageKHR(video)",vr)
            << "; swapchain=" << r->presentationExtent.width << "x" << r->presentationExtent.height
            << "; android_window=" << ANativeWindow_getWidth(r->presentationWindow) << "x"
            << ANativeWindow_getHeight(r->presentationWindow)
            << "; requested=" << r->presentationRequestedWidth << "x" << r->presentationRequestedHeight
            << "; current_transform=" << static_cast<uint32_t>(r->presentationCurrentTransform);
        invalidatePresentationSwapchain(r);
        return report.str();
    }
    if(vr==VK_ERROR_SURFACE_LOST_KHR) {
        if(recreatePresentationSurface(r))
            return "RECREATE_REQUIRED | Android Surface was lost and has been recreated";
        return "FAIL | Android Surface was lost; "+r->error;
    }
    if(vr!=VK_SUCCESS && vr!=VK_SUBOPTIMAL_KHR) {
        const std::string report="FAIL | "+vkError("vkAcquireNextImageKHR(video)",vr);
        invalidatePresentationSwapchain(r); return report;
    }
    const bool acquireSuboptimal=vr==VK_SUBOPTIMAL_KHR;
    if(imageIndex>=r->presentationFrames.size()) {
        invalidatePresentationSwapchain(r); return "FAIL | Acquired swapchain image index is out of range";
    }
    auto& frame=r->presentationFrames[imageIndex];
    VkCommandBufferBeginInfo beginInfo{VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
    beginInfo.flags=VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
    vr=vkResetCommandBuffer(frame.command,0);
    if(vr==VK_SUCCESS) vr=vkBeginCommandBuffer(frame.command,&beginInfo);
    if(vr!=VK_SUCCESS) {
        const std::string report="FAIL | "+vkError("begin video command buffer",vr);
        invalidatePresentationSwapchain(r); return report;
    }
    if(r->presentationTimestampPool && r->presentationTimestampValidBits>0)
        vkCmdResetQueryPool(frame.command,r->presentationTimestampPool,0,2);
    VkBufferMemoryBarrier sourceReady{VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER};
    sourceReady.srcAccessMask=VK_ACCESS_HOST_WRITE_BIT;
    sourceReady.dstAccessMask=VK_ACCESS_SHADER_READ_BIT;
    sourceReady.srcQueueFamilyIndex=VK_QUEUE_FAMILY_IGNORED;
    sourceReady.dstQueueFamilyIndex=VK_QUEUE_FAMILY_IGNORED;
    sourceReady.buffer=r->presentationSource.handle;
    sourceReady.offset=0; sourceReady.size=r->presentationSource.size;
    vkCmdPipelineBarrier(frame.command,VK_PIPELINE_STAGE_HOST_BIT,VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT,
        0,0,nullptr,1,&sourceReady,0,nullptr);

    VkClearValue clear{};
    clear.color.float32[0]=0.015f; clear.color.float32[1]=0.02f;
    clear.color.float32[2]=0.03f; clear.color.float32[3]=1.0f;
    VkRenderPassBeginInfo renderInfo{VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO};
    renderInfo.renderPass=r->presentationRenderPass; renderInfo.framebuffer=frame.framebuffer;
    renderInfo.renderArea.offset={0,0}; renderInfo.renderArea.extent=r->presentationExtent;
    renderInfo.clearValueCount=1; renderInfo.pClearValues=&clear;
    if(r->presentationTimestampPool && r->presentationTimestampValidBits>0)
        vkCmdWriteTimestamp(frame.command,VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT,r->presentationTimestampPool,0);
    vkCmdBeginRenderPass(frame.command,&renderInfo,VK_SUBPASS_CONTENTS_INLINE);
    vkCmdBindPipeline(frame.command,VK_PIPELINE_BIND_POINT_GRAPHICS,r->presentationPipeline);
    vkCmdBindDescriptorSets(frame.command,VK_PIPELINE_BIND_POINT_GRAPHICS,r->presentationPipelineLayout,
        0,1,&r->presentationDescriptorSet,0,nullptr);
    PresentationParams params{};
    params.width=width; params.height=height;
    params.yStride=yStride; params.yPixelStride=yPixel;
    params.uStride=uStride; params.uPixelStride=uPixel;
    params.vStride=vStride; params.vPixelStride=vPixel;
    params.yOffset=static_cast<int32_t>(yOffset);
    params.uOffset=static_cast<int32_t>(uOffset);
    params.vOffset=static_cast<int32_t>(vOffset);
    params.packedStride=packedStride; params.packedOffset=0;
    params.packedYuyv=packedYuyv?1:0;
    params.colorStandard=colorStandard; params.fullRange=fullRange; params.rotationDegrees=composedDisplayRotationDegrees;
    vkCmdPushConstants(frame.command,r->presentationPipelineLayout,VK_SHADER_STAGE_FRAGMENT_BIT,
        0,sizeof(params),&params);
    const bool composedQuarterTurn=composedDisplayRotationDegrees==90 || composedDisplayRotationDegrees==270;
    const float sourceWidth=static_cast<float>(composedQuarterTurn?height:width);
    const float sourceHeight=static_cast<float>(composedQuarterTurn?width:height);
    const float sourceAspect=sourceWidth/sourceHeight;
    const float surfaceWidth=static_cast<float>(r->presentationExtent.width);
    const float surfaceHeight=static_cast<float>(r->presentationExtent.height);
    const float surfaceAspect=surfaceWidth/surfaceHeight;
    // CENTER_CROP: preserve source aspect and fill the entire swapchain extent.
    // The oversized viewport is clipped by the full-surface scissor, exactly like
    // Android CENTER_CROP. The native viewport is also reported for overlay mapping.
    const float cropScale=std::max(surfaceWidth/sourceWidth,surfaceHeight/sourceHeight);
    const float viewportWidth=sourceWidth*cropScale;
    const float viewportHeight=sourceHeight*cropScale;
    const float viewportX=(surfaceWidth-viewportWidth)*0.5f;
    const float viewportY=(surfaceHeight-viewportHeight)*0.5f;
    const auto& viewportBounds=properties.limits.viewportBoundsRange;
    if(viewportX<viewportBounds[0] || viewportY<viewportBounds[0] ||
       viewportX+viewportWidth>viewportBounds[1] || viewportY+viewportHeight>viewportBounds[1]) {
        return "FAIL | CENTER_CROP viewport exceeds Vulkan device viewport bounds";
    }
    VkViewport viewport{viewportX,viewportY,viewportWidth,viewportHeight,0.0f,1.0f};
    VkRect2D scissor{{0,0},r->presentationExtent};
    vkCmdSetViewport(frame.command,0,1,&viewport);
    vkCmdSetScissor(frame.command,0,1,&scissor);
    vkCmdDraw(frame.command,3,1,0,0);
    vkCmdEndRenderPass(frame.command);
    if(r->presentationTimestampPool && r->presentationTimestampValidBits>0)
        vkCmdWriteTimestamp(frame.command,VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT,r->presentationTimestampPool,1);
    vr=vkEndCommandBuffer(frame.command);
    if(vr!=VK_SUCCESS) {
        const std::string report="FAIL | "+vkError("vkEndCommandBuffer(video)",vr);
        invalidatePresentationSwapchain(r); return report;
    }
    VkPipelineStageFlags waitStage=VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT;
    VkSubmitInfo submit{VK_STRUCTURE_TYPE_SUBMIT_INFO};
    submit.waitSemaphoreCount=1; submit.pWaitSemaphores=&r->presentationImageAvailable;
    submit.pWaitDstStageMask=&waitStage; submit.commandBufferCount=1;
    submit.pCommandBuffers=&frame.command; submit.signalSemaphoreCount=1;
    submit.pSignalSemaphores=&frame.renderFinished;
    VkQueue presentQueue=r->presentationQueue;
    vr=vkResetFences(r->device,1,&r->presentationFence);
    if(vr!=VK_SUCCESS) {
        const std::string report="FAIL | "+vkError("vkResetFences(video)",vr);
        invalidatePresentationSwapchain(r); return report;
    }
    {
        std::lock_guard<std::mutex> queueLock(queueSubmitMutexFor(r,presentQueue));
        vr=vkQueueSubmit(presentQueue,1,&submit,r->presentationFence);
    }
    if(vr!=VK_SUCCESS) {
        const std::string report="FAIL | "+vkError("vkQueueSubmit(video)",vr);
        invalidatePresentationSwapchain(r); return report;
    }
    r->presentationTimestampPending=(r->presentationTimestampPool!=VK_NULL_HANDLE && r->presentationTimestampValidBits>0);
    VkPresentInfoKHR presentInfo{VK_STRUCTURE_TYPE_PRESENT_INFO_KHR};
    presentInfo.waitSemaphoreCount=1; presentInfo.pWaitSemaphores=&frame.renderFinished;
    presentInfo.swapchainCount=1; presentInfo.pSwapchains=&r->presentationSwapchain;
    presentInfo.pImageIndices=&imageIndex;
    {
        std::lock_guard<std::mutex> queueLock(queueSubmitMutexFor(r,presentQueue));
        vr=vkQueuePresentKHR(presentQueue,&presentInfo);
    }
    // VK_SUBOPTIMAL_KHR is not a failed presentation: the acquired image is valid
    // and vkQueuePresentKHR may still display it. Do not destroy a usable swapchain
    // on every frame merely because Android reports a non-ideal extent/transform.
    // Only OUT_OF_DATE requires immediate swapchain recreation.
    if(vr==VK_ERROR_OUT_OF_DATE_KHR) {
        std::ostringstream report;
        report << "RECREATE_REQUIRED | " << vkError("vkQueuePresentKHR(video)",vr)
            << "; swapchain=" << r->presentationExtent.width << "x" << r->presentationExtent.height
            << "; android_window=" << ANativeWindow_getWidth(r->presentationWindow) << "x"
            << ANativeWindow_getHeight(r->presentationWindow)
            << "; requested=" << r->presentationRequestedWidth << "x" << r->presentationRequestedHeight
            << "; current_transform=" << static_cast<uint32_t>(r->presentationCurrentTransform)
            << "; image_index=" << imageIndex;
        invalidatePresentationSwapchain(r);
        return report.str();
    }
    if(vr==VK_ERROR_SURFACE_LOST_KHR) {
        if(recreatePresentationSurface(r))
            return "RECREATE_REQUIRED | Android Surface was lost and has been recreated";
        return "FAIL | Android Surface was lost; "+r->error;
    }
    if(vr!=VK_SUCCESS && vr!=VK_SUBOPTIMAL_KHR) {
        const std::string report="FAIL | "+vkError("vkQueuePresentKHR(video)",vr);
        invalidatePresentationSwapchain(r); return report;
    }
    const bool presentSuboptimal=(vr==VK_SUBOPTIMAL_KHR);
    std::ostringstream presentationReport;
    presentationReport << "PRESENTED | Vulkan source upload and fullscreen draw submitted"
        << "; acquire_suboptimal=" << (acquireSuboptimal?"yes":"no")
        << "; present_suboptimal=" << (presentSuboptimal?"yes":"no")
        << "; source=" << width << "x" << height
        << "; source_rotation=" << rotationDegrees
        << "; shader_rotation=" << composedDisplayRotationDegrees
        << "; surface_transform_rotation=" << surfaceTransformDegrees
        << "; composed_display_rotation=" << composedDisplayRotationDegrees
        << "; rotated_source=" << sourceWidth << "x" << sourceHeight
        << "; swapchain=" << r->presentationExtent.width << "x" << r->presentationExtent.height
        << "; viewport=" << viewportWidth << "x" << viewportHeight
        << "; viewport_origin=" << viewport.x << "," << viewport.y
        << "; fit=CENTER_CROP"
        << "; source_aspect=" << sourceAspect
        << "; surface_aspect=" << surfaceAspect
        << "; current_transform=" << static_cast<uint32_t>(r->presentationCurrentTransform)
        << "; swapchain_pre_transform=IDENTITY"
        << "; android_window=" << ANativeWindow_getWidth(r->presentationWindow) << "x"
        << ANativeWindow_getHeight(r->presentationWindow);
    return presentationReport.str();
}
}

extern "C" JNIEXPORT jstring JNICALL
Java_ru_dronegcs_ai_preprocess_VulkanYuvPreprocessor_nativePresentYuv420Frame(
    JNIEnv* env,jobject,jobject yBuffer,jint yPosition,jint yLimit,jint yStride,jint yPixel,
    jobject uBuffer,jint uPosition,jint uLimit,jint uStride,jint uPixel,
    jobject vBuffer,jint vPosition,jint vLimit,jint vStride,jint vPixel,
    jint width,jint height,jint rotationDegrees,jint colorStandard,jint fullRange) {
    std::shared_lock<std::shared_mutex> lifetimeLock(gRuntimeLifetimeMutex);
    Runtime* r=nullptr;
    { std::lock_guard<std::mutex> runtimeLock(gMutex); r=gRuntime; }
    if(!r) return env->NewStringUTF("NOT_READY | Vulkan runtime is not initialized");
    std::lock_guard<std::mutex> presentationLock(r->presentationMutex);
    if(width<=0 || height<=0 || width>8192 || height>8192)
        return env->NewStringUTF("FAIL | Invalid YUV420 dimensions");
    const int chromaWidth=(width+1)/2,chromaHeight=(height+1)/2;
    const uint8_t *y=nullptr,*u=nullptr,*v=nullptr;
    size_t yBytes=0,uBytes=0,vBytes=0;
    std::string error;
    if(!getDirectPlane(env,yBuffer,yPosition,yLimit,yStride,yPixel,width,height,&y,&yBytes,&error) ||
       !getDirectPlane(env,uBuffer,uPosition,uLimit,uStride,uPixel,chromaWidth,chromaHeight,&u,&uBytes,&error) ||
       !getDirectPlane(env,vBuffer,vPosition,vLimit,vStride,vPixel,chromaWidth,chromaHeight,&v,&vBytes,&error))
        return env->NewStringUTF(("FAIL | "+error).c_str());
    const std::string result=presentVideoFrame(r,y,yBytes,yStride,yPixel,u,uBytes,uStride,uPixel,
        v,vBytes,vStride,vPixel,nullptr,0,0,width,height,false,colorStandard,fullRange,rotationDegrees);
    return env->NewStringUTF(result.c_str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_ru_dronegcs_ai_preprocess_VulkanYuvPreprocessor_nativePresentYuyvFrame(
    JNIEnv* env,jobject,jobject input,jint position,jint limit,jint rowStride,
    jint width,jint height,jint rotationDegrees,jint colorStandard,jint fullRange) {
    std::shared_lock<std::shared_mutex> lifetimeLock(gRuntimeLifetimeMutex);
    Runtime* r=nullptr;
    { std::lock_guard<std::mutex> runtimeLock(gMutex); r=gRuntime; }
    if(!r) return env->NewStringUTF("NOT_READY | Vulkan runtime is not initialized");
    std::lock_guard<std::mutex> presentationLock(r->presentationMutex);
    if(!input || position<0 || limit<position || width<=0 || width>8192 || (width&1) || height<=0 || height>8192 ||
       rowStride<width*2) return env->NewStringUTF("FAIL | Invalid packed YUYV metadata");
    const jlong capacity=env->GetDirectBufferCapacity(input);
    auto* base=static_cast<const uint8_t*>(env->GetDirectBufferAddress(input));
    if(!base || capacity<0 || static_cast<jlong>(limit)>capacity)
        return env->NewStringUTF("FAIL | YUYV input must be a direct ByteBuffer with a valid limit");
    const uint64_t required=uint64_t(height-1)*uint64_t(rowStride)+uint64_t(width)*2u;
    if(required>uint64_t(limit-position) || required>SIZE_MAX)
        return env->NewStringUTF("FAIL | YUYV input limit does not cover the frame");
    const std::string result=presentVideoFrame(r,nullptr,0,0,0,nullptr,0,0,0,nullptr,0,0,0,
        base+position,static_cast<size_t>(required),rowStride,width,height,true,colorStandard,fullRange,rotationDegrees);
    return env->NewStringUTF(result.c_str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_ru_dronegcs_ai_preprocess_VulkanYuvPreprocessor_nativePresentClearFrame(JNIEnv* env,jobject) {
    std::shared_lock<std::shared_mutex> lifetimeLock(gRuntimeLifetimeMutex);
    Runtime* r=nullptr;
    { std::lock_guard<std::mutex> runtimeLock(gMutex); r=gRuntime; }
    if(!r) return env->NewStringUTF("NOT_READY | Vulkan runtime is not initialized");
    std::lock_guard<std::mutex> presentationLock(r->presentationMutex);
    if(!r->presentationQueue || r->presentationQueue==r->queue ||
       r->presentationQueue==r->isolatedPreprocessQueue)
        return env->NewStringUTF("FAIL | Dedicated Vulkan presentation queue is unavailable");
    if(!r->presentationSwapchain || r->presentationFrames.empty() ||
       !r->presentationImageAvailable || !r->presentationFence) {
        return env->NewStringUTF("NOT_READY | Presentation swapchain/resources are not ready");
    }
    VkResult vr=vkWaitForFences(r->device,1,&r->presentationFence,VK_TRUE,0);
    if(vr==VK_TIMEOUT) return env->NewStringUTF("DROPPED | Previous presentation submission is still in flight");
    if(vr!=VK_SUCCESS) {
        const std::string report="FAIL | "+vkError("vkWaitForFences(presentation)",vr);
        invalidatePresentationSwapchain(r);
        return env->NewStringUTF(report.c_str());
    }
    uint32_t imageIndex=0;
    vr=vkAcquireNextImageKHR(r->device,r->presentationSwapchain,0,
        r->presentationImageAvailable,VK_NULL_HANDLE,&imageIndex);
    if(vr==VK_NOT_READY || vr==VK_TIMEOUT) return env->NewStringUTF("DROPPED | No swapchain image immediately available");
    if(vr==VK_ERROR_OUT_OF_DATE_KHR) {
        invalidatePresentationSwapchain(r);
        return env->NewStringUTF("RECREATE_REQUIRED | Swapchain is out of date");
    }
    if(vr==VK_ERROR_SURFACE_LOST_KHR) {
        if(recreatePresentationSurface(r))
            return env->NewStringUTF("RECREATE_REQUIRED | Android Surface was lost and has been recreated");
        const std::string report="FAIL | Android Surface was lost; "+r->error;
        return env->NewStringUTF(report.c_str());
    }
    if(vr!=VK_SUCCESS && vr!=VK_SUBOPTIMAL_KHR) {
        const std::string report="FAIL | "+vkError("vkAcquireNextImageKHR",vr);
        invalidatePresentationSwapchain(r);
        return env->NewStringUTF(report.c_str());
    }
    const bool acquireSuboptimal=vr==VK_SUBOPTIMAL_KHR;
    if(imageIndex>=r->presentationFrames.size()) {
        invalidatePresentationSwapchain(r);
        return env->NewStringUTF("FAIL | Acquired swapchain image index is out of range");
    }
    auto& frame=r->presentationFrames[imageIndex];
    VkCommandBufferBeginInfo beginInfo{VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
    beginInfo.flags=VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
    vr=vkResetCommandBuffer(frame.command,0);
    if(vr==VK_SUCCESS) vr=vkBeginCommandBuffer(frame.command,&beginInfo);
    if(vr!=VK_SUCCESS) {
        const std::string report="FAIL | "+vkError("begin presentation command buffer",vr);
        invalidatePresentationSwapchain(r);
        return env->NewStringUTF(report.c_str());
    }
    VkClearValue clear{};
    clear.color.float32[0]=0.015f;
    clear.color.float32[1]=0.02f;
    clear.color.float32[2]=0.03f;
    clear.color.float32[3]=1.0f;
    VkRenderPassBeginInfo renderInfo{VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO};
    renderInfo.renderPass=r->presentationRenderPass;
    renderInfo.framebuffer=frame.framebuffer;
    renderInfo.renderArea.offset={0,0};
    renderInfo.renderArea.extent=r->presentationExtent;
    renderInfo.clearValueCount=1;
    renderInfo.pClearValues=&clear;
    vkCmdBeginRenderPass(frame.command,&renderInfo,VK_SUBPASS_CONTENTS_INLINE);
    vkCmdEndRenderPass(frame.command);
    vr=vkEndCommandBuffer(frame.command);
    if(vr!=VK_SUCCESS) {
        const std::string report="FAIL | "+vkError("vkEndCommandBuffer(presentation)",vr);
        invalidatePresentationSwapchain(r);
        return env->NewStringUTF(report.c_str());
    }
    VkPipelineStageFlags waitStage=VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT;
    VkSubmitInfo submit{VK_STRUCTURE_TYPE_SUBMIT_INFO};
    submit.waitSemaphoreCount=1;
    submit.pWaitSemaphores=&r->presentationImageAvailable;
    submit.pWaitDstStageMask=&waitStage;
    submit.commandBufferCount=1;
    submit.pCommandBuffers=&frame.command;
    submit.signalSemaphoreCount=1;
    submit.pSignalSemaphores=&frame.renderFinished;
    VkQueue presentQueue=r->presentationQueue;
    vr=vkResetFences(r->device,1,&r->presentationFence);
    if(vr!=VK_SUCCESS) {
        const std::string report="FAIL | "+vkError("vkResetFences(presentation)",vr);
        invalidatePresentationSwapchain(r);
        return env->NewStringUTF(report.c_str());
    }
    {
        std::lock_guard<std::mutex> queueLock(queueSubmitMutexFor(r,presentQueue));
        vr=vkQueueSubmit(presentQueue,1,&submit,r->presentationFence);
    }
    if(vr!=VK_SUCCESS) {
        const std::string report="FAIL | "+vkError("vkQueueSubmit(presentation)",vr);
        invalidatePresentationSwapchain(r);
        return env->NewStringUTF(report.c_str());
    }
    VkPresentInfoKHR presentInfo{VK_STRUCTURE_TYPE_PRESENT_INFO_KHR};
    presentInfo.waitSemaphoreCount=1;
    presentInfo.pWaitSemaphores=&frame.renderFinished;
    presentInfo.swapchainCount=1;
    presentInfo.pSwapchains=&r->presentationSwapchain;
    presentInfo.pImageIndices=&imageIndex;
    {
        std::lock_guard<std::mutex> queueLock(queueSubmitMutexFor(r,presentQueue));
        vr=vkQueuePresentKHR(presentQueue,&presentInfo);
    }
    if(vr==VK_ERROR_OUT_OF_DATE_KHR) {
        const std::string report="RECREATE_REQUIRED | "+vkError("vkQueuePresentKHR(clear)",vr)+
            "; swapchain="+std::to_string(r->presentationExtent.width)+"x"+
            std::to_string(r->presentationExtent.height);
        invalidatePresentationSwapchain(r);
        return env->NewStringUTF(report.c_str());
    }
    if(vr==VK_ERROR_SURFACE_LOST_KHR) {
        if(recreatePresentationSurface(r))
            return env->NewStringUTF("RECREATE_REQUIRED | Android Surface was lost and has been recreated");
        const std::string report="FAIL | Android Surface was lost; "+r->error;
        return env->NewStringUTF(report.c_str());
    }
    if(vr!=VK_SUCCESS && vr!=VK_SUBOPTIMAL_KHR) {
        const std::string report="FAIL | "+vkError("vkQueuePresentKHR(clear)",vr);
        invalidatePresentationSwapchain(r);
        return env->NewStringUTF(report.c_str());
    }
    const bool presentSuboptimal=(vr==VK_SUBOPTIMAL_KHR);
    const std::string report=std::string("PRESENTED | clear frame submitted to production Vulkan swapchain")+
        "; acquire_suboptimal="+(acquireSuboptimal?"yes":"no")+
        "; present_suboptimal="+(presentSuboptimal?"yes":"no");
    return env->NewStringUTF(report.c_str());
}

extern "C" JNIEXPORT void JNICALL
Java_ru_dronegcs_ai_preprocess_VulkanYuvPreprocessor_nativeDetachPresentationSurface(JNIEnv*,jobject) {
    std::lock_guard<std::mutex> lock(gMutex);
    if(gRuntime) {
        std::lock_guard<std::mutex> presentationLock(gRuntime->presentationMutex);
        destroyPresentation(gRuntime);
    }
}

extern "C" JNIEXPORT void JNICALL
Java_ru_dronegcs_ai_preprocess_VulkanYuvPreprocessor_nativeShutdown(JNIEnv*,jobject) {
    std::unique_lock<std::shared_mutex> lifetimeLock(gRuntimeLifetimeMutex);
    std::lock_guard<std::mutex> lock(gMutex);
#if DRONEGCS_HAS_LITERT_CPP
    gReducedCopySession.reset();
#endif
    delete gRuntime;gRuntime=nullptr;
}



extern "C" JNIEXPORT jstring JNICALL
Java_ru_dronegcs_ai_preprocess_VulkanYuvPreprocessor_nativeAhwbInputQualificationInfo(
    JNIEnv* env, jobject, jstring modelPath, jstring nativeLibraryDir, jint inputSize) {
    if (!modelPath || !nativeLibraryDir) {
        return env->NewStringUTF("FAIL | Missing model or native library directory");
    }
    const char* model = env->GetStringUTFChars(modelPath, nullptr);
    const char* libs = env->GetStringUTFChars(nativeLibraryDir, nullptr);
    if (!model || !libs) {
        if (model) env->ReleaseStringUTFChars(modelPath, model);
        if (libs) env->ReleaseStringUTFChars(nativeLibraryDir, libs);
        return env->NewStringUTF("FAIL | Unable to read model or library path");
    }
    std::string report;
#if DRONEGCS_HAS_LITERT_CPP
    report = runAhwbInputQualification(model, libs, inputSize);
#else
    report = "UNSUPPORTED | LiteRT C++ SDK was not staged for this build";
#endif
    env->ReleaseStringUTFChars(modelPath, model);
    env->ReleaseStringUTFChars(nativeLibraryDir, libs);
    return env->NewStringUTF(report.c_str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_ru_dronegcs_ai_preprocess_VulkanYuvPreprocessor_nativeManagedTensorBufferInferenceInfo(
    JNIEnv* env, jobject, jstring modelPath, jstring nativeLibraryDir,
    jint inputSize, jfloatArray inputTensor) {
    if (!modelPath || !nativeLibraryDir || !inputTensor) {
        return env->NewStringUTF("FAIL | Missing model, library path or input tensor");
    }
    const jsize expected = inputSize == 960 ? 3 * 960 * 960 :
                           inputSize == 1280 ? 3 * 1280 * 1280 : 0;
    if (expected == 0 || env->GetArrayLength(inputTensor) != expected) {
        return env->NewStringUTF("FAIL | Input tensor shape does not match 960/1280 FP32 profile");
    }
    const char* modelChars = env->GetStringUTFChars(modelPath, nullptr);
    const char* libraryChars = env->GetStringUTFChars(nativeLibraryDir, nullptr);
    if (!modelChars || !libraryChars) {
        if (modelChars) env->ReleaseStringUTFChars(modelPath, modelChars);
        if (libraryChars) env->ReleaseStringUTFChars(nativeLibraryDir, libraryChars);
        return env->NewStringUTF("FAIL | Unable to read model or library path");
    }
    jfloat* tensor = env->GetFloatArrayElements(inputTensor, nullptr);
    if (!tensor) {
        env->ReleaseStringUTFChars(modelPath, modelChars);
        env->ReleaseStringUTFChars(nativeLibraryDir, libraryChars);
        return env->NewStringUTF("FAIL | Unable to access virtual-frame tensor");
    }
    std::string diagnostic;
#if DRONEGCS_HAS_LITERT_CPP
    diagnostic = runManagedTensorBufferQualification(
        modelChars, libraryChars, inputSize, tensor, static_cast<size_t>(expected));
#else
    diagnostic = "UNSUPPORTED | LiteRT C++ SDK was not staged for this build";
#endif
    env->ReleaseFloatArrayElements(inputTensor, tensor, JNI_ABORT);
    env->ReleaseStringUTFChars(modelPath, modelChars);
    env->ReleaseStringUTFChars(nativeLibraryDir, libraryChars);
    return env->NewStringUTF(diagnostic.c_str());
}


extern "C" JNIEXPORT jstring JNICALL
Java_ru_dronegcs_ai_preprocess_VulkanYuvPreprocessor_nativeManagedVulkanYuv420BufferInferenceInfo(
JNIEnv* env,jobject,jstring modelPath,jstring nativeLibraryDir,jint inputSize,jint route,jstring inputBufferTypeName,
jobject yb,jint yp,jint yl,jint yrs,jint yps,jobject ub,jint up,jint ul,jint urs,jint ups,
jobject vb,jint vp,jint vl,jint vrs,jint vps,jint width,jint height,jint rotation,jfloat pad){
    if(!modelPath||!nativeLibraryDir||!inputBufferTypeName||!yb||!ub||!vb)return env->NewStringUTF("FAIL | Missing model, library path, buffer type or YUV plane");
    const char* inputTypeName=env->GetStringUTFChars(inputBufferTypeName,nullptr);
    if(!inputTypeName)return env->NewStringUTF("FAIL | Unable to read managed input type");
    auto* y=static_cast<const uint8_t*>(env->GetDirectBufferAddress(yb));
    auto* u=static_cast<const uint8_t*>(env->GetDirectBufferAddress(ub));
    auto* v=static_cast<const uint8_t*>(env->GetDirectBufferAddress(vb));
    const jlong yc=env->GetDirectBufferCapacity(yb),uc=env->GetDirectBufferCapacity(ub),vc=env->GetDirectBufferCapacity(vb);
    if(!y||!u||!v||(inputSize!=960&&inputSize!=1280)||(route!=1)||width<=0||height<=0||
       (rotation!=0&&rotation!=90&&rotation!=180&&rotation!=270)||!std::isfinite(pad)||pad<0||pad>1)
       { env->ReleaseStringUTFChars(inputBufferTypeName,inputTypeName); return env->NewStringUTF("FAIL | Invalid Vulkan YUV420 input/profile/route"); }
    const char* model=env->GetStringUTFChars(modelPath,nullptr);
    const char* libs=env->GetStringUTFChars(nativeLibraryDir,nullptr);
    if(!model||!libs){if(model)env->ReleaseStringUTFChars(modelPath,model);if(libs)env->ReleaseStringUTFChars(nativeLibraryDir,libs);env->ReleaseStringUTFChars(inputBufferTypeName,inputTypeName);return env->NewStringUTF("FAIL | Unable to read model or library path");}
    std::string diagnostic;
#if DRONEGCS_HAS_LITERT_CPP
    TensorBufferType requestedType;
    if(!parseManagedBufferType(inputTypeName,&requestedType)) {
        diagnostic="FAIL | Unsupported managed input type name";
    } else {
    const uint64_t cpuStart=currentThreadCpuNs();
    auto preprocessStart=std::chrono::steady_clock::now();
    Yuv420Input frame{y,yp,yl,yc,yrs,yps,u,up,ul,uc,urs,ups,v,vp,vl,vc,vrs,vps,width,height,rotation,pad};
    {
        std::lock_guard<std::mutex> lock(gMutex);
        Runtime* r=runtime();
        if(!r)diagnostic="FAIL | Vulkan runtime unavailable";
        else {
            std::lock_guard<std::mutex> preprocessLock(r->preprocessMutex);
            if(!runVulkanYuv420ToTensor(r,frame,inputSize))diagnostic="FAIL | Vulkan preprocessing failed: "+r->preprocessError;
            else {
            const double preprocessMs=std::chrono::duration<double,std::milli>(std::chrono::steady_clock::now()-preprocessStart).count();
            const double preprocessCpuMs=double(currentThreadCpuNs()-cpuStart)/1e6;
            diagnostic=runManagedTensorBufferQualification(model,libs,inputSize,
                static_cast<const float*>(r->output.mapped),size_t(3)*inputSize*inputSize,
                route,preprocessMs,preprocessCpuMs,&requestedType);
            }
        }
    }
    }
#else
    diagnostic="UNSUPPORTED | LiteRT C++ SDK was not staged for this build";
#endif
    env->ReleaseStringUTFChars(modelPath,model);
    env->ReleaseStringUTFChars(nativeLibraryDir,libs);
    env->ReleaseStringUTFChars(inputBufferTypeName,inputTypeName);
    return env->NewStringUTF(diagnostic.c_str());
}


extern "C" JNIEXPORT jstring JNICALL
Java_ru_dronegcs_ai_preprocess_VulkanYuvPreprocessor_nativeVulkanDmaBufImportCapabilityInfo(
    JNIEnv* env, jobject, jstring modelPath, jstring nativeLibraryDir, jint inputSize) {
    if (!modelPath || !nativeLibraryDir || inputSize != 960) {
        return env->NewStringUTF("FAIL | Missing model/library path or unsupported input size");
    }
    std::string report;
#if DRONEGCS_HAS_LITERT_CPP
    const char* modelChars = env->GetStringUTFChars(modelPath, nullptr);
    const char* libraryChars = env->GetStringUTFChars(nativeLibraryDir, nullptr);
    if (!modelChars || !libraryChars) {
        if (modelChars) env->ReleaseStringUTFChars(modelPath, modelChars);
        if (libraryChars) env->ReleaseStringUTFChars(nativeLibraryDir, libraryChars);
        return env->NewStringUTF("FAIL | Unable to read model or library path");
    }
    {
        using namespace litert;
        std::vector<EnvironmentOptions::Option> environmentOptions;
        environmentOptions.emplace_back(EnvironmentOptions::Tag::kDispatchLibraryDir, libraryChars);
        environmentOptions.emplace_back(EnvironmentOptions::Tag::kCompilerPluginLibraryDir, libraryChars);
        EnvironmentOptions options(environmentOptions);
        auto environment = Environment::Create(options);
        if (!environment) {
            report = "FAIL | LiteRT Qualcomm environment creation failed";
        } else {
            auto model = CompiledModel::Create(*environment, modelChars, HwAccelerators::kNpu);
            if (!model) {
                report = "FAIL | LiteRT YOLO11n NPU model compilation failed";
            } else {
                auto delegated = model->IsNonCpuFullyAccelerated();
                auto inputReq = model->GetInputBufferRequirements(0);
                if (!delegated || !*delegated || !inputReq) {
                    report = "FAIL | HTP delegation or input requirements unavailable";
                } else {
                    auto supported = inputReq->SupportedTypes();
                    auto bytes = inputReq->BufferSize();
                    auto alignment = inputReq->Alignment();
                    if (!supported || !bytes || !alignment ||
                        std::find(supported->begin(), supported->end(), TensorBufferType::kDmaBuf) == supported->end()) {
                        report = "UNSUPPORTED | HTP input requirements do not advertise DMA-BUF";
                    } else {
                        const size_t allocation = (*bytes + *alignment - 1) & ~(*alignment - 1);
                        auto type = MakeRankedTensorType<float>({1, 3, inputSize, inputSize});
                        auto input = TensorBuffer::CreateManaged(*environment, TensorBufferType::kDmaBuf, type, allocation);
                        if (!input) {
                            report = "UNSUPPORTED | LiteRT could not allocate an HTP DMA-BUF input";
                        } else {
                            auto dmaBuf = input->GetDmaBuf();
                            if (!dmaBuf || dmaBuf->fd < 0 || !dmaBuf->addr) {
                                report = "FAIL | HTP TensorBuffer did not expose a valid DMA-BUF";
                            } else {
                                struct stat fdStat{};
                                if (::fstat(dmaBuf->fd, &fdStat) != 0) {
                                    report = "FAIL | HTP DMA-BUF fstat failed; errno=" + std::to_string(errno);
                                } else {
                                    std::lock_guard<std::mutex> lock(gMutex);
                                    Runtime* vk = runtime();
                                    if (!vk) {
                                        report = "FAIL | Vulkan runtime unavailable: " + (gRuntime ? gRuntime->error : std::string("initialization failed"));
                                    } else {
                                        uint32_t extensionCount = 0;
                                        VkResult vr = vkEnumerateDeviceExtensionProperties(vk->physical, nullptr, &extensionCount, nullptr);
                                        if (vr != VK_SUCCESS) {
                                            report = "FAIL | vkEnumerateDeviceExtensionProperties failed: " + std::to_string(static_cast<int>(vr));
                                        } else {
                                            std::vector<VkExtensionProperties> extensions(extensionCount);
                                            vr = vkEnumerateDeviceExtensionProperties(vk->physical, nullptr, &extensionCount, extensions.data());
                                            if (vr != VK_SUCCESS) {
                                                report = "FAIL | Vulkan device extension enumeration failed: " + std::to_string(static_cast<int>(vr));
                                            } else {
                                                const bool dmaBufExtension = std::any_of(
                                                    extensions.begin(), extensions.end(),
                                                    [](const VkExtensionProperties& e) {
                                                        return std::strcmp(e.extensionName, "VK_EXT_external_memory_dma_buf") == 0;
                                                    });
                                                const bool fdExtension = std::any_of(
                                                    extensions.begin(), extensions.end(),
                                                    [](const VkExtensionProperties& e) {
                                                        return std::strcmp(e.extensionName, "VK_KHR_external_memory_fd") == 0;
                                                    });
                                                const std::string fdFacts =
                                                    "; htpDmaBufFd=valid; htpDmaBufFdSize=" +
                                                    std::to_string(static_cast<uint64_t>(std::max<off_t>(0, fdStat.st_size))) +
                                                    "; htpDmaBufAddress=non-null";
                                                if (!dmaBufExtension) {
                                                    report = "PASS | directVulkanDmaBufImport=UNSUPPORTED; reason=VK_EXT_external_memory_dma_buf absent on selected physical device" +
                                                        fdFacts + "; VK_KHR_external_memory_fd=" + (fdExtension ? "yes" : "no") +
                                                        "; importAttempt=not-issued; reason=DMA_BUF handle type is not exposed by driver; opaque-fd substitution forbidden";
                                                } else {
                                                    report = "UNSUPPORTED | VK_EXT_external_memory_dma_buf is advertised, but this build does not yet enable the extension and issue a DMA_BUF import; no import was attempted" +
                                                        fdFacts + "; VK_KHR_external_memory_fd=" + (fdExtension ? "yes" : "no");
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    env->ReleaseStringUTFChars(modelPath, modelChars);
    env->ReleaseStringUTFChars(nativeLibraryDir, libraryChars);
#else
    report = "UNSUPPORTED | LiteRT C++ SDK was not staged for this build";
#endif
    return env->NewStringUTF(report.c_str());
}
