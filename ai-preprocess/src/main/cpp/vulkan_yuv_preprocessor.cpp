#include <jni.h>
#include <android/hardware_buffer.h>
#ifndef VK_USE_PLATFORM_ANDROID_KHR
#define VK_USE_PLATFORM_ANDROID_KHR
#endif
#include <vulkan/vulkan.h>
#include "vulkan_yuv_spv.h"
#include <algorithm>
#include <array>
#include <cstdint>
#include <cstring>
#include <cmath>
#include <limits>
#include <mutex>
#include <string>
#include <vector>
#include <dlfcn.h>
#include <unistd.h>
#include <chrono>
#include <time.h>
#if DRONEGCS_HAS_LITERT_CPP
#include "litert/cc/litert_compiled_model.h"
#include "litert/cc/litert_environment.h"
#include "litert/cc/litert_environment_options.h"
#include "litert/cc/litert_ranked_tensor_type.h"
#include "litert/cc/litert_tensor_buffer.h"
#include "litert/cc/litert_tensor_buffer_types.h"
#endif

namespace {
struct Buffer {
    VkBuffer handle = VK_NULL_HANDLE;
    VkDeviceMemory memory = VK_NULL_HANDLE;
    VkDeviceSize allocation = 0;
    VkDeviceSize size = 0;
    void* mapped = nullptr;
    bool coherent = false;
};
struct Params {
    int32_t width,height,yStride,yPixel,uStride,uPixel,vStride,vPixel;
    int32_t yOffset,uOffset,vOffset,targetWidth,targetHeight;
    int32_t resizedWidth,resizedHeight,left,top,rotation,nv21;
    int32_t nv21Stride,nv21Offset;
    float pad;
};
static_assert(sizeof(Params)==88, "Vulkan push constant layout mismatch");

struct Runtime {
    VkInstance instance=VK_NULL_HANDLE;
    VkPhysicalDevice physical=VK_NULL_HANDLE;
    VkPhysicalDeviceMemoryProperties memory{};
    VkDevice device=VK_NULL_HANDLE;
    VkQueue queue=VK_NULL_HANDLE;
    uint32_t queueFamily=0;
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
    std::string error;
    ~Runtime() {
        if(device) {
            vkDeviceWaitIdle(device);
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
            release(input); release(output);
            if(fence) vkDestroyFence(device,fence,nullptr);
            if(commandPool) vkDestroyCommandPool(device,commandPool,nullptr);
            vkDestroyDevice(device,nullptr);
        }
        if(instance) vkDestroyInstance(instance,nullptr);
    }
};
std::mutex gMutex;
Runtime* gRuntime=nullptr;
std::string vkError(const char* op,VkResult r) {
    return std::string(op)+" VkResult="+std::to_string(static_cast<int>(r));
}
bool createBuffer(Runtime* r,Buffer* b,VkDeviceSize size) {
    VkBufferCreateInfo bi{VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO};
    bi.size=size; bi.usage=VK_BUFFER_USAGE_STORAGE_BUFFER_BIT; bi.sharingMode=VK_SHARING_MODE_EXCLUSIVE;
    VkResult vr=vkCreateBuffer(r->device,&bi,nullptr,&b->handle);
    if(vr!=VK_SUCCESS){r->error=vkError("vkCreateBuffer",vr);return false;}
    VkMemoryRequirements req{}; vkGetBufferMemoryRequirements(r->device,b->handle,&req);
    uint32_t selected=UINT32_MAX; int best=-1;
    for(uint32_t i=0;i<r->memory.memoryTypeCount;i++){
        if(!(req.memoryTypeBits&(1u<<i))) continue;
        auto f=r->memory.memoryTypes[i].propertyFlags;
        if(!(f&VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT)) continue;
        int score=(f&VK_MEMORY_PROPERTY_HOST_COHERENT_BIT?100:0)+(f&VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT?10:0);
        if(score>best){best=score;selected=i;}
    }
    if(selected==UINT32_MAX){r->error="No host-visible Vulkan memory type";return false;}
    VkMemoryAllocateInfo ai{VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO};
    ai.allocationSize=req.size; ai.memoryTypeIndex=selected;
    vr=vkAllocateMemory(r->device,&ai,nullptr,&b->memory);
    if(vr!=VK_SUCCESS){r->error=vkError("vkAllocateMemory",vr);return false;}
    b->allocation=req.size; b->size=size;
    auto flags=r->memory.memoryTypes[selected].propertyFlags;
    b->coherent=(flags&VK_MEMORY_PROPERTY_HOST_COHERENT_BIT)!=0;
    vr=vkBindBufferMemory(r->device,b->handle,b->memory,0);
    if(vr!=VK_SUCCESS){r->error=vkError("vkBindBufferMemory",vr);return false;}
    vr=vkMapMemory(r->device,b->memory,0,VK_WHOLE_SIZE,0,&b->mapped);
    if(vr!=VK_SUCCESS){r->error=vkError("vkMapMemory",vr);return false;}
    return true;
}
bool ensureBuffer(Runtime* r,Buffer* b,VkDeviceSize needed) {
    if(b->handle && b->size>=needed) return true;
    if(b->mapped && b->memory) vkUnmapMemory(r->device,b->memory);
    if(b->handle) vkDestroyBuffer(r->device,b->handle,nullptr);
    if(b->memory) vkFreeMemory(r->device,b->memory,nullptr);
    *b=Buffer{};
    VkDeviceSize capacity=(std::max<VkDeviceSize>(65536,needed)+3u)&~VkDeviceSize(3u);
    return createBuffer(r,b,capacity);
}
void updateDescriptors(Runtime* r) {
    VkDescriptorBufferInfo infos[2]={{r->input.handle,0,r->input.size},{r->output.handle,0,r->output.size}};
    VkWriteDescriptorSet writes[2]{};
    for(uint32_t i=0;i<2;i++){
        writes[i].sType=VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
        writes[i].dstSet=r->descriptorSet; writes[i].dstBinding=i;
        writes[i].descriptorCount=1; writes[i].descriptorType=VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
        writes[i].pBufferInfo=&infos[i];
    }
    vkUpdateDescriptorSets(r->device,2,writes,0,nullptr);
}
bool init(Runtime* r) {
    VkApplicationInfo app{VK_STRUCTURE_TYPE_APPLICATION_INFO};
    app.pApplicationName="DroneGCS Vulkan YUV"; app.apiVersion=VK_API_VERSION_1_0;
    VkInstanceCreateInfo ii{VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO}; ii.pApplicationInfo=&app;
    VkResult vr=vkCreateInstance(&ii,nullptr,&r->instance);
    if(vr!=VK_SUCCESS){r->error=vkError("vkCreateInstance",vr);return false;}
    uint32_t count=0; vr=vkEnumeratePhysicalDevices(r->instance,&count,nullptr);
    if(vr!=VK_SUCCESS||!count){r->error="No Vulkan physical device";return false;}
    std::vector<VkPhysicalDevice> devices(count); vkEnumeratePhysicalDevices(r->instance,&count,devices.data());
    for(auto d:devices){
        uint32_t qc=0; vkGetPhysicalDeviceQueueFamilyProperties(d,&qc,nullptr);
        std::vector<VkQueueFamilyProperties> q(qc); vkGetPhysicalDeviceQueueFamilyProperties(d,&qc,q.data());
        for(uint32_t i=0;i<qc;i++) if(q[i].queueCount && (q[i].queueFlags&VK_QUEUE_COMPUTE_BIT)){
            r->physical=d; r->queueFamily=i; break;
        }
        if(r->physical) break;
    }
    if(!r->physical){r->error="No Vulkan compute queue";return false;}
    vkGetPhysicalDeviceMemoryProperties(r->physical,&r->memory);
    float priority=1.0f;
    VkDeviceQueueCreateInfo qi{VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO};
    qi.queueFamilyIndex=r->queueFamily; qi.queueCount=1; qi.pQueuePriorities=&priority;
    VkDeviceCreateInfo di{VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO};
    di.queueCreateInfoCount=1; di.pQueueCreateInfos=&qi;
    vr=vkCreateDevice(r->physical,&di,nullptr,&r->device);
    if(vr!=VK_SUCCESS){r->error=vkError("vkCreateDevice",vr);return false;}
    vkGetDeviceQueue(r->device,r->queueFamily,0,&r->queue);
    VkCommandPoolCreateInfo pi{VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO};
    pi.flags=VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT; pi.queueFamilyIndex=r->queueFamily;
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
    VkDescriptorPoolSize ps{VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,2};
    VkDescriptorPoolCreateInfo dpi{VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO};
    dpi.maxSets=1; dpi.poolSizeCount=1; dpi.pPoolSizes=&ps;
    vr=vkCreateDescriptorPool(r->device,&dpi,nullptr,&r->descriptorPool);
    if(vr!=VK_SUCCESS){r->error=vkError("vkCreateDescriptorPool",vr);return false;}
    VkDescriptorSetAllocateInfo dsi{VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO};
    dsi.descriptorPool=r->descriptorPool; dsi.descriptorSetCount=1; dsi.pSetLayouts=&r->descriptorLayout;
    vr=vkAllocateDescriptorSets(r->device,&dsi,&r->descriptorSet);
    if(vr!=VK_SUCCESS){r->error=vkError("vkAllocateDescriptorSets",vr);return false;}
    return true;
}
Runtime* runtime() {
    if(gRuntime) return gRuntime;
    Runtime* r=new Runtime();
    if(!init(r)){delete r;return nullptr;}
    gRuntime=r; return r;
}
bool flush(Runtime* r,Buffer& b) {
    if(b.coherent)return true;
    VkMappedMemoryRange range{VK_STRUCTURE_TYPE_MAPPED_MEMORY_RANGE}; range.memory=b.memory; range.offset=0; range.size=VK_WHOLE_SIZE;
    VkResult vr=vkFlushMappedMemoryRanges(r->device,1,&range);
    if(vr!=VK_SUCCESS){r->error=vkError("vkFlushMappedMemoryRanges",vr);return false;} return true;
}
bool invalidate(Runtime* r,Buffer& b) {
    if(b.coherent)return true;
    VkMappedMemoryRange range{VK_STRUCTURE_TYPE_MAPPED_MEMORY_RANGE}; range.memory=b.memory; range.offset=0; range.size=VK_WHOLE_SIZE;
    VkResult vr=vkInvalidateMappedMemoryRanges(r->device,1,&range);
    if(vr!=VK_SUCCESS){r->error=vkError("vkInvalidateMappedMemoryRanges",vr);return false;} return true;
}
bool dispatch(Runtime* r,const Params& p,uint32_t inputBytes,jfloatArray outputArray,JNIEnv* env) {
    const uint64_t pixels=uint64_t(p.targetWidth)*p.targetHeight;
    const uint64_t outputBytes=pixels*3*sizeof(float);
    if(inputBytes==0) { r->error="Empty Vulkan input"; return false; }
    if(outputBytes>std::numeric_limits<uint32_t>::max() || inputBytes>std::numeric_limits<uint32_t>::max()) {r->error="Vulkan buffer size overflow";return false;}
    if(!ensureBuffer(r,&r->input,inputBytes)||!ensureBuffer(r,&r->output,outputBytes)) return false;
    updateDescriptors(r);
    if(!flush(r,r->input)) return false;
    VkResult vr=vkWaitForFences(r->device,1,&r->fence,VK_TRUE,UINT64_MAX);
    if(vr!=VK_SUCCESS){r->error=vkError("vkWaitForFences",vr);return false;}
    vr=vkResetFences(r->device,1,&r->fence);
    if(vr!=VK_SUCCESS){r->error=vkError("vkResetFences",vr);return false;}
    vr=vkResetCommandBuffer(r->command,0);
    if(vr!=VK_SUCCESS){r->error=vkError("vkResetCommandBuffer",vr);return false;}
    VkCommandBufferBeginInfo begin{VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO}; begin.flags=VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
    vr=vkBeginCommandBuffer(r->command,&begin);
    if(vr!=VK_SUCCESS){r->error=vkError("vkBeginCommandBuffer",vr);return false;}
    VkBufferMemoryBarrier inputBarrier{VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER};
    inputBarrier.srcAccessMask=VK_ACCESS_HOST_WRITE_BIT;
    inputBarrier.dstAccessMask=VK_ACCESS_SHADER_READ_BIT;
    inputBarrier.srcQueueFamilyIndex=VK_QUEUE_FAMILY_IGNORED;
    inputBarrier.dstQueueFamilyIndex=VK_QUEUE_FAMILY_IGNORED;
    inputBarrier.buffer=r->input.handle; inputBarrier.offset=0; inputBarrier.size=inputBytes;
    vkCmdPipelineBarrier(r->command,VK_PIPELINE_STAGE_HOST_BIT,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,0,0,nullptr,1,&inputBarrier,0,nullptr);
    vkCmdBindPipeline(r->command,VK_PIPELINE_BIND_POINT_COMPUTE,r->pipeline);
    vkCmdBindDescriptorSets(r->command,VK_PIPELINE_BIND_POINT_COMPUTE,r->pipelineLayout,0,1,&r->descriptorSet,0,nullptr);
    vkCmdPushConstants(r->command,r->pipelineLayout,VK_SHADER_STAGE_COMPUTE_BIT,0,sizeof(Params),&p);
    vkCmdDispatch(r->command,(p.targetWidth+15)/16,(p.targetHeight+15)/16,1);
    VkBufferMemoryBarrier barrier{VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER};
    barrier.srcAccessMask=VK_ACCESS_SHADER_WRITE_BIT; barrier.dstAccessMask=VK_ACCESS_HOST_READ_BIT;
    barrier.srcQueueFamilyIndex=VK_QUEUE_FAMILY_IGNORED; barrier.dstQueueFamilyIndex=VK_QUEUE_FAMILY_IGNORED;
    barrier.buffer=r->output.handle; barrier.offset=0; barrier.size=outputBytes;
    vkCmdPipelineBarrier(r->command,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_PIPELINE_STAGE_HOST_BIT,0,0,nullptr,1,&barrier,0,nullptr);
    vr=vkEndCommandBuffer(r->command);
    if(vr!=VK_SUCCESS){r->error=vkError("vkEndCommandBuffer",vr);return false;}
    VkSubmitInfo submit{VK_STRUCTURE_TYPE_SUBMIT_INFO}; submit.commandBufferCount=1; submit.pCommandBuffers=&r->command;
    vr=vkQueueSubmit(r->queue,1,&submit,r->fence);
    if(vr!=VK_SUCCESS){r->error=vkError("vkQueueSubmit",vr);return false;}
    vr=vkWaitForFences(r->device,1,&r->fence,VK_TRUE,UINT64_MAX);
    if(vr!=VK_SUCCESS){r->error=vkError("vkWaitForFences(compute)",vr);return false;}
    if(!invalidate(r,r->output))return false;
    env->SetFloatArrayRegion(outputArray,0,static_cast<jsize>(pixels*3),static_cast<const jfloat*>(r->output.mapped));
    return !env->ExceptionCheck();
}
void letterbox(Params* p) {
    int ow=(p->rotation==90||p->rotation==270)?p->height:p->width;
    int oh=(p->rotation==90||p->rotation==270)?p->width:p->height;
    float scale=std::min(float(p->targetWidth)/ow,float(p->targetHeight)/oh);
    p->resizedWidth=std::max(1,std::min(p->targetWidth,int(std::floor(ow*scale+0.5f))));
    p->resizedHeight=std::max(1,std::min(p->targetHeight,int(std::floor(oh*scale+0.5f))));
    p->left=(p->targetWidth-p->resizedWidth)/2; p->top=(p->targetHeight-p->resizedHeight)/2;
}



#if DRONEGCS_HAS_LITERT_CPP
std::string runFastRpcLiteRtInference(
    const std::string& modelPath,
    const std::string& nativeLibraryDir,
    void* rpcMemory,
    int rpcFd,
    size_t allocationBytes) {
    using namespace litert;
    std::vector<EnvironmentOptions::Option> environmentOptions;
    environmentOptions.emplace_back(
        EnvironmentOptions::Tag::kDispatchLibraryDir, nativeLibraryDir.c_str());
    environmentOptions.emplace_back(
        EnvironmentOptions::Tag::kCompilerPluginLibraryDir, nativeLibraryDir.c_str());
    EnvironmentOptions options(environmentOptions);
    auto environment = Environment::Create(options);
    if (!environment) return "FAIL | LiteRT Qualcomm environment creation failed";

    auto compiledModel = CompiledModel::Create(
        *environment, modelPath, HwAccelerators::kNpu);
    if (!compiledModel) return "FAIL | LiteRT YOLO11n NPU model compilation failed";
    auto nonCpuFullyAccelerated = compiledModel->IsNonCpuFullyAccelerated();
    if (!nonCpuFullyAccelerated) {
        return "FAIL | LiteRT could not verify full non-CPU model delegation";
    }
    if (!*nonCpuFullyAccelerated) {
        return "FAIL | YOLO11n contains CPU or non-NPU delegated operations";
    }

    auto inputRequirements = compiledModel->GetInputBufferRequirements(0);
    if (!inputRequirements) return "FAIL | LiteRT input buffer requirements query failed";
    auto supportedTypes = inputRequirements->SupportedTypes();
    auto requiredBytes = inputRequirements->BufferSize();
    if (!supportedTypes || !requiredBytes) {
        return "FAIL | LiteRT input buffer requirements are incomplete";
    }
    if (std::find(supportedTypes->begin(), supportedTypes->end(),
                  TensorBufferType::kFastRpc) == supportedTypes->end()) {
        return "FAIL | Qualcomm input requirements do not support FastRPC";
    }
    if (*requiredBytes > allocationBytes) {
        return "FAIL | FastRPC allocation is smaller than LiteRT input requirements";
    }

    // The exported and CI-validated YOLO11n profile is FP32 NCHW [1,3,960,960].
    const auto inputType = MakeRankedTensorType<float>({1, 3, 960, 960});
    auto inputBuffer = TensorBuffer::CreateFromFastRpcBuffer(
        *environment, inputType, rpcMemory, rpcFd, allocationBytes, 0);
    if (!inputBuffer) return "FAIL | LiteRT could not wrap the Vulkan-written FastRPC input";

    auto outputRequirements = compiledModel->GetOutputBufferRequirements(0);
    if (!outputRequirements) return "FAIL | LiteRT output buffer requirements query failed";
    const auto outputType = MakeRankedTensorType<float>({1, 84, 18900});
    auto outputBuffer = TensorBuffer::CreateManagedFromRequirements(
        *environment, outputType, *outputRequirements);
    if (!outputBuffer) return "FAIL | LiteRT could not allocate YOLO11n output buffer";

    std::vector<TensorBuffer> inputs;
    inputs.emplace_back(std::move(*inputBuffer));
    std::vector<TensorBuffer> outputs;
    outputs.emplace_back(std::move(*outputBuffer));

    const auto started = std::chrono::steady_clock::now();
    auto runResult = compiledModel->Run(inputs, outputs);
    const auto elapsed = std::chrono::duration<double, std::milli>(
        std::chrono::steady_clock::now() - started).count();
    if (!runResult) return "FAIL | LiteRT CompiledModel::Run failed on NPU";

    auto outputLock = TensorBufferScopedLock::Create<float>(
        outputs[0], TensorBuffer::LockMode::kRead);
    if (!outputLock) return "FAIL | LiteRT output tensor could not be mapped";
    const float* values = outputLock->second;
    constexpr size_t outputCount = 84u * 18900u;
    size_t finiteValues = 0;
    for (size_t i = 0; i < outputCount; ++i) {
        if (std::isfinite(values[i])) ++finiteValues;
    }
    if (finiteValues != outputCount) {
        return "FAIL | YOLO11n HTP output contains non-finite values";
    }

    return "PASS | model=YOLO11n-960-FP32; accelerator=NPU; inputBuffer=FastRPC; " +
        std::string("inputRequirementsBytes=") + std::to_string(*requiredBytes) +
        "; sharedAllocationBytes=" + std::to_string(allocationBytes) +
        "; nonCpuFullyAccelerated=yes; outputFinite=" + std::to_string(finiteValues) + "/" +
        std::to_string(outputCount) + "; runMs=" + std::to_string(elapsed);
}
#endif


#if DRONEGCS_HAS_LITERT_CPP
std::string runAhwbLiteRtInputProbe(
    const std::string& modelPath,
    const std::string& nativeLibraryDir) {
    using namespace litert;
    std::vector<EnvironmentOptions::Option> environmentOptions;
    environmentOptions.emplace_back(EnvironmentOptions::Tag::kDispatchLibraryDir, nativeLibraryDir.c_str());
    environmentOptions.emplace_back(EnvironmentOptions::Tag::kCompilerPluginLibraryDir, nativeLibraryDir.c_str());
    EnvironmentOptions options(environmentOptions);
    auto environment = Environment::Create(options);
    if (!environment) return "FAIL | LiteRT Qualcomm environment creation failed";
    auto compiledModel = CompiledModel::Create(*environment, modelPath, HwAccelerators::kNpu);
    if (!compiledModel) return "FAIL | LiteRT YOLO11n NPU model compilation failed";
    auto delegated = compiledModel->IsNonCpuFullyAccelerated();
    if (!delegated || !*delegated) return "FAIL | YOLO11n is not verified as fully NPU delegated";

    auto inputReq = compiledModel->GetInputBufferRequirements(0);
    auto outputReq = compiledModel->GetOutputBufferRequirements(0);
    if (!inputReq || !outputReq) return "FAIL | LiteRT input/output requirements query failed";
    auto inputTypes = inputReq->SupportedTypes();
    auto outputTypes = outputReq->SupportedTypes();
    auto inputBytes = inputReq->BufferSize();
    auto outputBytes = outputReq->BufferSize();
    auto inputStrides = inputReq->Strides();
    auto outputStrides = outputReq->Strides();
    auto inputAlignment = inputReq->Alignment();
    auto outputAlignment = outputReq->Alignment();
    if (!inputTypes || !outputTypes || !inputBytes || !outputBytes ||
        !inputStrides || !outputStrides || !inputAlignment || !outputAlignment) {
        return "FAIL | LiteRT buffer requirements are incomplete";
    }
    auto hasAhwb = [](const std::vector<TensorBufferType>& types) {
        return std::find(types.begin(), types.end(), TensorBufferType::kAhwb) != types.end();
    };
    auto typeList = [](const std::vector<TensorBufferType>& types) {
        std::string out;
        for (auto type : types) {
            if (!out.empty()) out += ",";
            switch (type) {
                case TensorBufferType::kHostMemory: out += "HostMemory"; break;
                case TensorBufferType::kAhwb: out += "AHWB"; break;
                case TensorBufferType::kIon: out += "ION"; break;
                case TensorBufferType::kDmaBuf: out += "DmaBuf"; break;
                case TensorBufferType::kFastRpc: out += "FastRPC"; break;
                default: out += "Other(" + std::to_string(static_cast<int>(type)) + ")"; break;
            }
        }
        return out;
    };
    auto strideList = [](const auto& strides) {
        std::string out;
        for (uint32_t stride : strides) {
            if (!out.empty()) out += ",";
            out += std::to_string(stride);
        }
        return out.empty() ? std::string("packed-unspecified") : out;
    };
    const std::string report =
        "inputTypes=" + typeList(*inputTypes) + "; inputBytes=" + std::to_string(*inputBytes) +
        "; inputAlignment=" + std::to_string(*inputAlignment) +
        "; inputStrides=" + strideList(*inputStrides) +
        "; outputTypes=" + typeList(*outputTypes) + "; outputBytes=" + std::to_string(*outputBytes) +
        "; outputAlignment=" + std::to_string(*outputAlignment) +
        "; outputStrides=" + strideList(*outputStrides);
    if (!hasAhwb(*inputTypes)) return "UNSUPPORTED | Qualcomm Dispatch input does not advertise AHWB; " + report;
    if (*inputBytes == 0 || *inputBytes > UINT32_MAX) return "UNSUPPORTED | AHWB BLOB size is invalid; " + report;

    AHardwareBuffer_Desc desc{};
    desc.width = static_cast<uint32_t>(*inputBytes);
    desc.height = 1;
    desc.layers = 1;
    desc.format = AHARDWAREBUFFER_FORMAT_BLOB;
    desc.usage = AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN | AHARDWAREBUFFER_USAGE_GPU_DATA_BUFFER;
    AHardwareBuffer* ahwb = nullptr;
    const int allocationStatus = AHardwareBuffer_allocate(&desc, &ahwb);
    if (allocationStatus != 0 || !ahwb) {
        return "UNSUPPORTED | AHardwareBuffer BLOB allocation failed; status=" +
            std::to_string(allocationStatus) + "; " + report;
    }
    AHardwareBuffer_Desc actual{};
    AHardwareBuffer_describe(ahwb, &actual);
    const size_t actualBytes = static_cast<size_t>(actual.stride) * actual.height;
    if (actualBytes < *inputBytes) {
        AHardwareBuffer_release(ahwb);
        return "UNSUPPORTED | Allocated AHWB smaller than input requirements; " + report;
    }
    void* mapped = nullptr;
    const int lockStatus = AHardwareBuffer_lock(
        ahwb, AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN, -1, nullptr, &mapped);
    if (lockStatus != 0 || !mapped) {
        AHardwareBuffer_release(ahwb);
        return "UNSUPPORTED | AHWB CPU initialization failed; status=" +
            std::to_string(lockStatus) + "; " + report;
    }
    std::memset(mapped, 0, *inputBytes);
    const int unlockStatus = AHardwareBuffer_unlock(ahwb, nullptr);
    if (unlockStatus != 0) {
        AHardwareBuffer_release(ahwb);
        return "FAIL | AHWB unlock failed; status=" + std::to_string(unlockStatus);
    }

    std::string result;
    {
        const auto inputType = MakeRankedTensorType<float>({1, 3, 960, 960});
        auto inputBuffer = TensorBuffer::CreateFromAhwb(*environment, inputType, ahwb, 0);
        if (!inputBuffer) {
            result = "UNSUPPORTED | LiteRT CreateFromAhwb rejected Qualcomm input; " + report;
        } else {
            const auto outputType = MakeRankedTensorType<float>({1, 84, 18900});
            auto outputBuffer = TensorBuffer::CreateManagedFromRequirements(
                *environment, outputType, *outputReq);
            if (!outputBuffer) {
                result = "FAIL | LiteRT could not allocate output from requirements; " + report;
            } else {
                std::vector<TensorBuffer> inputs;
                inputs.emplace_back(std::move(*inputBuffer));
                std::vector<TensorBuffer> outputs;
                outputs.emplace_back(std::move(*outputBuffer));
                const auto started = std::chrono::steady_clock::now();
                auto runResult = compiledModel->Run(inputs, outputs);
                const double runMs = std::chrono::duration<double, std::milli>(
                    std::chrono::steady_clock::now() - started).count();
                if (!runResult) {
                    result = "UNSUPPORTED | Qualcomm Dispatch rejected AHWB input during Run; " + report;
                } else {
                    auto outputLock = TensorBufferScopedLock::Create<float>(
                        outputs[0], TensorBuffer::LockMode::kRead);
                    if (!outputLock) {
                        result = "FAIL | Output tensor could not be mapped after AHWB input Run";
                    } else {
                        constexpr size_t count = 84u * 18900u;
                        size_t finite = 0;
                        for (size_t i = 0; i < count; ++i) if (std::isfinite(outputLock->second[i])) ++finite;
                        if (finite != count) {
                            result = "FAIL | Non-finite output after AHWB input Run; finite=" +
                                std::to_string(finite) + "/" + std::to_string(count);
                        } else {
                            result = "READY | input=AHWB; backend=Qualcomm NPU; nonCpuFullyAccelerated=yes; " +
                                report + "; outputFinite=" + std::to_string(finite) + "/" +
                                std::to_string(count) + "; runMs=" + std::to_string(runMs) +
                                "; note=LiteRT AHWB acceptance proven; Vulkan import and no-staging not yet proven";
                        }
                    }
                }
            }
        }
    }
    AHardwareBuffer_release(ahwb);
    return result;
}
#endif

std::string fastRpcVulkanImportProbe(const std::string& modelPath, const std::string& nativeLibraryDir) {
    using RpcmemAlloc = void* (*)(int, uint32_t, int);
    using RpcmemToFd = int (*)(void*);
    using RpcmemFree = void (*)(void*);
    void* rpcHandle = dlopen("libcdsprpc.so", RTLD_NOW | RTLD_LOCAL);
    if (!rpcHandle) return "UNSUPPORTED | libcdsprpc.so unavailable";
    auto rpcAlloc = reinterpret_cast<RpcmemAlloc>(dlsym(rpcHandle, "rpcmem_alloc"));
    auto rpcToFd = reinterpret_cast<RpcmemToFd>(dlsym(rpcHandle, "rpcmem_to_fd"));
    auto rpcFree = reinterpret_cast<RpcmemFree>(dlsym(rpcHandle, "rpcmem_free"));
    if (!rpcAlloc || !rpcToFd || !rpcFree) {
        dlclose(rpcHandle);
        return "UNSUPPORTED | FastRPC allocator symbols unavailable";
    }

    constexpr VkDeviceSize tensorBytes = VkDeviceSize(1280) * 1280 * 3 * sizeof(float);
    constexpr VkDeviceSize allocationBytes = tensorBytes + 65536;
    // Qualcomm QAIRT HTP Shared Buffer Tutorial: RPCMEM_HEAP_ID_SYSTEM=25,
    // RPCMEM_DEFAULT_FLAGS=1.
    constexpr int kRpcmemHeapSystem = 25;
    constexpr uint32_t kRpcmemDefaultFlags = 1;
    void* rpcMemory = rpcAlloc(kRpcmemHeapSystem, kRpcmemDefaultFlags,
                               static_cast<int>(allocationBytes));
    if (!rpcMemory) {
        dlclose(rpcHandle);
        return "UNSUPPORTED | rpcmem_alloc failed";
    }
    const int rpcFd = rpcToFd(rpcMemory);
    if (rpcFd < 0) {
        rpcFree(rpcMemory);
        dlclose(rpcHandle);
        return "FAIL | rpcmem_to_fd returned an invalid FD";
    }

    VkInstance instance = VK_NULL_HANDLE;
    VkDevice device = VK_NULL_HANDLE;
    VkBuffer buffer = VK_NULL_HANDLE;
    VkDeviceMemory memory = VK_NULL_HANDLE;
    VkCommandPool commandPool = VK_NULL_HANDLE;
    void* mapped = nullptr;
    int importedFd = -1;
    auto cleanup = [&]() {
        if (mapped && device && memory) vkUnmapMemory(device, memory);
        if (device) {
            if (commandPool) vkDestroyCommandPool(device, commandPool, nullptr);
            if (buffer) vkDestroyBuffer(device, buffer, nullptr);
            if (memory) vkFreeMemory(device, memory, nullptr);
            vkDestroyDevice(device, nullptr);
        }
        if (importedFd >= 0) close(importedFd);
        if (instance) vkDestroyInstance(instance, nullptr);
        rpcFree(rpcMemory);
        dlclose(rpcHandle);
    };
    VkApplicationInfo app{VK_STRUCTURE_TYPE_APPLICATION_INFO};
    app.pApplicationName = "DroneGCS FastRPC Vulkan import";
    app.apiVersion = VK_API_VERSION_1_1;
    VkInstanceCreateInfo instanceInfo{VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO};
    instanceInfo.pApplicationInfo = &app;
    VkResult vr = vkCreateInstance(&instanceInfo, nullptr, &instance);
    if (vr != VK_SUCCESS) {
        cleanup();
        return vkError("FastRPC vkCreateInstance", vr);
    }

    uint32_t physicalCount = 0;
    vr = vkEnumeratePhysicalDevices(instance, &physicalCount, nullptr);
    if (vr != VK_SUCCESS || physicalCount == 0) {
        cleanup();
        return "UNSUPPORTED | No Vulkan physical device";
    }
    std::vector<VkPhysicalDevice> physicals(physicalCount);
    vr = vkEnumeratePhysicalDevices(instance, &physicalCount, physicals.data());
    if (vr != VK_SUCCESS) {
        cleanup();
        return vkError("FastRPC enumerate physical devices", vr);
    }

    VkPhysicalDevice physical = VK_NULL_HANDLE;
    VkPhysicalDeviceProperties properties{};
    uint32_t computeFamily = UINT32_MAX;
    for (VkPhysicalDevice candidate : physicals) {
        VkPhysicalDeviceProperties candidateProperties{};
        vkGetPhysicalDeviceProperties(candidate, &candidateProperties);
        uint32_t queueCount = 0;
        vkGetPhysicalDeviceQueueFamilyProperties(candidate, &queueCount, nullptr);
        std::vector<VkQueueFamilyProperties> queues(queueCount);
        vkGetPhysicalDeviceQueueFamilyProperties(candidate, &queueCount, queues.data());
        for (uint32_t i = 0; i < queueCount; ++i) {
            if (queues[i].queueCount && (queues[i].queueFlags & VK_QUEUE_COMPUTE_BIT)) {
                physical = candidate;
                properties = candidateProperties;
                computeFamily = i;
                break;
            }
        }
        if (physical) break;
    }
    if (!physical) {
        cleanup();
        return "UNSUPPORTED | No Vulkan compute device";
    }

    uint32_t extensionCount = 0;
    vr = vkEnumerateDeviceExtensionProperties(physical, nullptr, &extensionCount, nullptr);
    if (vr != VK_SUCCESS) {
        cleanup();
        return vkError("FastRPC enumerate extensions", vr);
    }
    std::vector<VkExtensionProperties> extensions(extensionCount);
    vr = vkEnumerateDeviceExtensionProperties(physical, nullptr, &extensionCount, extensions.data());
    if (vr != VK_SUCCESS) {
        cleanup();
        return vkError("FastRPC enumerate extension names", vr);
    }
    bool hasExternalFd = false;
    for (const auto& extension : extensions) {
        hasExternalFd |= std::strcmp(extension.extensionName,
            VK_KHR_EXTERNAL_MEMORY_FD_EXTENSION_NAME) == 0;
    }
    if (!hasExternalFd) {
        cleanup();
        return std::string("UNSUPPORTED | device=") + properties.deviceName +
            "; VK_KHR_external_memory_fd=no";
    }

    VkPhysicalDeviceExternalBufferInfo externalInfo{
        VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_EXTERNAL_BUFFER_INFO};
    externalInfo.usage = VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT;
    externalInfo.handleType = VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_FD_BIT;
    VkExternalBufferProperties externalProperties{VK_STRUCTURE_TYPE_EXTERNAL_BUFFER_PROPERTIES};
    vkGetPhysicalDeviceExternalBufferProperties(physical, &externalInfo, &externalProperties);
    const auto externalFeatures = externalProperties.externalMemoryProperties.externalMemoryFeatures;
    if ((externalFeatures & VK_EXTERNAL_MEMORY_FEATURE_IMPORTABLE_BIT) == 0) {
        cleanup();
        return std::string("UNSUPPORTED | device=") + properties.deviceName +
            "; FastRPC opaque-FD import unsupported; features=" + std::to_string(externalFeatures);
    }

    const char* enabledExtensions[] = {VK_KHR_EXTERNAL_MEMORY_FD_EXTENSION_NAME};
    const float priority = 1.0f;
    VkDeviceQueueCreateInfo queueInfo{VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO};
    queueInfo.queueFamilyIndex = computeFamily;
    queueInfo.queueCount = 1;
    queueInfo.pQueuePriorities = &priority;
    VkDeviceCreateInfo deviceInfo{VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO};
    deviceInfo.queueCreateInfoCount = 1;
    deviceInfo.pQueueCreateInfos = &queueInfo;
    deviceInfo.enabledExtensionCount = 1;
    deviceInfo.ppEnabledExtensionNames = enabledExtensions;
    vr = vkCreateDevice(physical, &deviceInfo, nullptr, &device);
    if (vr != VK_SUCCESS) {
        cleanup();
        return vkError("FastRPC vkCreateDevice", vr);
    }

    VkExternalMemoryBufferCreateInfo externalCreate{
        VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_BUFFER_CREATE_INFO};
    externalCreate.handleTypes = VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_FD_BIT;
    VkBufferCreateInfo bufferInfo{VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO};
    bufferInfo.pNext = &externalCreate;
    bufferInfo.size = tensorBytes;
    bufferInfo.usage = VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT;
    bufferInfo.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
    vr = vkCreateBuffer(device, &bufferInfo, nullptr, &buffer);
    if (vr != VK_SUCCESS) {
        cleanup();
        return vkError("FastRPC vkCreateBuffer", vr);
    }

    VkMemoryRequirements requirements{};
    vkGetBufferMemoryRequirements(device, buffer, &requirements);
    if (requirements.size > allocationBytes) {
        cleanup();
        return "UNSUPPORTED | FastRPC allocation is smaller than Vulkan memory requirements";
    }
    auto getFdProperties = reinterpret_cast<PFN_vkGetMemoryFdPropertiesKHR>(
        vkGetDeviceProcAddr(device, "vkGetMemoryFdPropertiesKHR"));
    if (!getFdProperties) {
        cleanup();
        return "UNSUPPORTED | vkGetMemoryFdPropertiesKHR unavailable";
    }
    VkMemoryFdPropertiesKHR fdProperties{
        VK_STRUCTURE_TYPE_MEMORY_FD_PROPERTIES_KHR};
    vr = getFdProperties(device,
                         VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_FD_BIT,
                         rpcFd, &fdProperties);
    if (vr != VK_SUCCESS) {
        cleanup();
        return std::string("UNSUPPORTED | FastRPC FD rejected by Vulkan: ") +
            vkError("vkGetMemoryFdPropertiesKHR", vr);
    }

    const uint32_t compatibleBits = requirements.memoryTypeBits & fdProperties.memoryTypeBits;
    uint32_t memoryType = UINT32_MAX;
    bool deviceLocal = false;
    VkPhysicalDeviceMemoryProperties memoryProperties{};
    vkGetPhysicalDeviceMemoryProperties(physical, &memoryProperties);
    for (uint32_t i = 0; i < memoryProperties.memoryTypeCount; ++i) {
        if (!(compatibleBits & (1u << i))) continue;
        const auto flags = memoryProperties.memoryTypes[i].propertyFlags;
        const bool candidateDeviceLocal =
            (flags & VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT) != 0;
        if (memoryType == UINT32_MAX || (candidateDeviceLocal && !deviceLocal)) {
            memoryType = i;
            deviceLocal = candidateDeviceLocal;
        }
    }
    if (memoryType == UINT32_MAX) {
        cleanup();
        return "UNSUPPORTED | FastRPC FD has no Vulkan-compatible memory type";
    }

    importedFd = dup(rpcFd);
    if (importedFd < 0) {
        cleanup();
        return "FAIL | dup(FastRPC FD) failed";
    }
    VkImportMemoryFdInfoKHR importInfo{VK_STRUCTURE_TYPE_IMPORT_MEMORY_FD_INFO_KHR};
    importInfo.handleType = VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_FD_BIT;
    importInfo.fd = importedFd;
    VkMemoryAllocateInfo allocationInfo{VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO};
    allocationInfo.pNext = &importInfo;
    allocationInfo.allocationSize = requirements.size;
    allocationInfo.memoryTypeIndex = memoryType;
    vr = vkAllocateMemory(device, &allocationInfo, nullptr, &memory);
    if (vr != VK_SUCCESS) {
        cleanup();
        return std::string("UNSUPPORTED | Vulkan could not import FastRPC FD: ") +
            vkError("vkAllocateMemory(import)", vr);
    }
    importedFd = -1; // Vulkan owns the duplicated FD after successful import.
    vr = vkBindBufferMemory(device, buffer, memory, 0);
    if (vr != VK_SUCCESS) {
        cleanup();
        return vkError("FastRPC vkBindBufferMemory", vr);
    }
    VkCommandPoolCreateInfo poolInfo{VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO};
    poolInfo.queueFamilyIndex = computeFamily;
    vr = vkCreateCommandPool(device, &poolInfo, nullptr, &commandPool);
    if (vr != VK_SUCCESS) {
        cleanup();
        return vkError("FastRPC vkCreateCommandPool", vr);
    }
    VkCommandBuffer command = VK_NULL_HANDLE;
    VkCommandBufferAllocateInfo commandInfo{VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO};
    commandInfo.commandPool = commandPool;
    commandInfo.level = VK_COMMAND_BUFFER_LEVEL_PRIMARY;
    commandInfo.commandBufferCount = 1;
    vr = vkAllocateCommandBuffers(device, &commandInfo, &command);
    if (vr != VK_SUCCESS) {
        cleanup();
        return vkError("FastRPC vkAllocateCommandBuffers", vr);
    }
    VkCommandBufferBeginInfo begin{VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
    begin.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
    vr = vkBeginCommandBuffer(command, &begin);
    if (vr != VK_SUCCESS) {
        cleanup();
        return vkError("FastRPC vkBeginCommandBuffer", vr);
    }
    constexpr uint32_t pattern = 0u;
    vkCmdFillBuffer(command, buffer, 0, tensorBytes, pattern);
    VkMemoryBarrier externalReadBarrier{VK_STRUCTURE_TYPE_MEMORY_BARRIER};
    externalReadBarrier.srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
    externalReadBarrier.dstAccessMask = VK_ACCESS_MEMORY_READ_BIT;
    vkCmdPipelineBarrier(command, VK_PIPELINE_STAGE_TRANSFER_BIT,
        VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0, 1, &externalReadBarrier,
        0, nullptr, 0, nullptr);
    vr = vkEndCommandBuffer(command);
    if (vr != VK_SUCCESS) {
        cleanup();
        return vkError("FastRPC vkEndCommandBuffer", vr);
    }
    VkSubmitInfo submit{VK_STRUCTURE_TYPE_SUBMIT_INFO};
    submit.commandBufferCount = 1;
    submit.pCommandBuffers = &command;
    vr = vkQueueSubmit([&]() { VkQueue q = VK_NULL_HANDLE; vkGetDeviceQueue(device, computeFamily, 0, &q); return q; }(),
        1, &submit, VK_NULL_HANDLE);
    if (vr == VK_SUCCESS) {
        VkQueue queue = VK_NULL_HANDLE;
        vkGetDeviceQueue(device, computeFamily, 0, &queue);
        vr = vkQueueWaitIdle(queue);
    }
    if (vr != VK_SUCCESS) {
        cleanup();
        return vkError("FastRPC Vulkan submit/wait", vr);
    }
#if DRONEGCS_HAS_LITERT_CPP
    const std::string inference = runFastRpcLiteRtInference(
        modelPath, nativeLibraryDir, rpcMemory, rpcFd,
        static_cast<size_t>(allocationBytes));
    cleanup();
    if (inference.rfind("PASS | ", 0) != 0) return inference;
    return std::string("READY | device=") + properties.deviceName +
        "; VulkanGPUWrite=submitted; FastRPCFD=shared; deviceLocal=" +
        std::string(deviceLocal ? "yes; " : "no; ") + inference;
#else
    cleanup();
    return "UNSUPPORTED | LiteRT C++ SDK was not staged for this build";
#endif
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
        default: return "Other(" + std::to_string(static_cast<int>(type)) + ")";
    }
}
uint64_t currentThreadCpuNs() {
    timespec value{};
    if (clock_gettime(CLOCK_THREAD_CPUTIME_ID, &value) != 0) return 0;
    return uint64_t(value.tv_sec) * 1000000000ull + uint64_t(value.tv_nsec);
}
std::string runManagedTensorBufferQualification(
    const std::string& modelPath,
    const std::string& nativeLibraryDir,
    int inputSize) {
    using namespace litert;
    if (inputSize != 960 && inputSize != 1280) {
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

    const int candidates = (inputSize / 8) * (inputSize / 8) +
                           (inputSize / 16) * (inputSize / 16) +
                           (inputSize / 32) * (inputSize / 32);
    const auto inputType = MakeRankedTensorType<float>({1, 3, inputSize, inputSize});
    const auto outputType = MakeRankedTensorType<float>({1, 84, candidates});
    auto inputBuffer = TensorBuffer::CreateManagedFromRequirements(*environment, inputType, *inputReq);
    if (!inputBuffer) return "UNSUPPORTED | CreateManagedFromRequirements(input) failed";
    auto outputBuffer = TensorBuffer::CreateManagedFromRequirements(*environment, outputType, *outputReq);
    if (!outputBuffer) return "UNSUPPORTED | CreateManagedFromRequirements(output) failed";
    auto actualInputType = inputBuffer->BufferType();
    auto actualOutputType = outputBuffer->BufferType();
    if (!actualInputType || !actualOutputType) return "FAIL | Managed TensorBuffer::BufferType query failed";
    const std::string inputName = managedBufferTypeName(*actualInputType);
    const std::string outputName = managedBufferTypeName(*actualOutputType);
    const auto isShared = [](TensorBufferType type) {
        return type == TensorBufferType::kFastRpc || type == TensorBufferType::kDmaBuf;
    };
    if (!isShared(*actualInputType) || !isShared(*actualOutputType)) {
        return "UNSUPPORTED | Managed allocator selected a non-FastRPC/DmaBuf type; input=" +
               inputName + "; output=" + outputName;
    }

    const size_t inputElements = size_t(3) * inputSize * inputSize;
    const auto cpuStart = currentThreadCpuNs();
    auto wallStart = std::chrono::steady_clock::now();
    auto lockStart = std::chrono::steady_clock::now();
    auto inputLock = inputBuffer->Lock(TensorBuffer::LockMode::kWrite);
    const double inputLockMs = std::chrono::duration<double, std::milli>(
        std::chrono::steady_clock::now() - lockStart).count();
    if (!inputLock || !*inputLock) return "FAIL | Managed input Lock(kWrite) failed";
    auto* inputValues = static_cast<float*>(*inputLock);
    for (size_t i = 0; i < inputElements; ++i) {
        inputValues[i] = 0.114f + float(i % 31) * (0.5f / 31.0f);
    }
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

    lockStart = std::chrono::steady_clock::now();
    auto outputLock = outputs[0].Lock(TensorBuffer::LockMode::kRead);
    const double outputLockMs = std::chrono::duration<double, std::milli>(
        std::chrono::steady_clock::now() - lockStart).count();
    if (!outputLock || !*outputLock) return "FAIL | Managed output Lock(kRead) failed";
    const auto* outputValues = static_cast<const float*>(*outputLock);
    const size_t outputElements = size_t(84) * candidates;
    size_t finiteValues = 0;
    double checksum = 0.0;
    for (size_t i = 0; i < outputElements; ++i) {
        if (std::isfinite(outputValues[i])) ++finiteValues;
        if ((i % 97u) == 0u && std::isfinite(outputValues[i])) checksum += outputValues[i];
    }
    auto outputUnlock = outputs[0].Unlock();
    if (!outputUnlock) return "FAIL | Managed output Unlock failed";
    if (finiteValues != outputElements) return "FAIL | Managed HTP output contains non-finite values";
    const double wallMs = std::chrono::duration<double, std::milli>(
        std::chrono::steady_clock::now() - wallStart).count();
    const uint64_t cpuNs = currentThreadCpuNs() - cpuStart;
    return "PASS | model=YOLO11n-FP32-" + std::to_string(inputSize) +
        "; nonCpuFullyAccelerated=yes; inputType=" + inputName + "; outputType=" + outputName +
        "; inputRequirementsBytes=" + std::to_string(*inputBytes) +
        "; outputRequirementsBytes=" + std::to_string(*outputBytes) +
        "; lockWriteMs=" + std::to_string(inputLockMs) +
        "; unlockWriteMs=" + std::to_string(inputUnlockMs) +
        "; runMs=" + std::to_string(runMs) +
        "; lockReadMs=" + std::to_string(outputLockMs) +
        "; finite=" + std::to_string(finiteValues) + "/" + std::to_string(outputElements) +
        "; checksum=" + std::to_string(checksum) +
        "; wallMs=" + std::to_string(wallMs) +
        "; threadCpuMs=" + std::to_string(double(cpuNs) / 1e6);
}
#endif

}

extern "C" JNIEXPORT jstring JNICALL
Java_ru_dronegcs_ai_preprocess_VulkanYuvPreprocessor_nativeAhwbLiteRtInputInfo(
    JNIEnv* env, jobject, jstring modelPath, jstring nativeLibraryDir) {
    if (!modelPath || !nativeLibraryDir) return env->NewStringUTF("FAIL | Missing model or library path");
    const char* modelChars = env->GetStringUTFChars(modelPath, nullptr);
    const char* libraryChars = env->GetStringUTFChars(nativeLibraryDir, nullptr);
    if (!modelChars || !libraryChars) {
        if (modelChars) env->ReleaseStringUTFChars(modelPath, modelChars);
        if (libraryChars) env->ReleaseStringUTFChars(nativeLibraryDir, libraryChars);
        return env->NewStringUTF("FAIL | Could not read JNI string arguments");
    }
    const std::string model(modelChars), libraryDir(libraryChars);
    env->ReleaseStringUTFChars(modelPath, modelChars);
    env->ReleaseStringUTFChars(nativeLibraryDir, libraryChars);
#if DRONEGCS_HAS_LITERT_CPP
    std::lock_guard<std::mutex> lock(gMutex);
    const std::string result = runAhwbLiteRtInputProbe(model, libraryDir);
    return env->NewStringUTF(result.c_str());
#else
    return env->NewStringUTF("UNSUPPORTED | LiteRT C++ SDK was not staged for this build");
#endif
}

extern "C" JNIEXPORT jstring JNICALL
Java_ru_dronegcs_ai_preprocess_VulkanYuvPreprocessor_nativeFastRpcLiteRtInferenceInfo(
    JNIEnv* env, jobject, jstring modelPath, jstring nativeLibraryDir) {
    if (!modelPath || !nativeLibraryDir) {
        return env->NewStringUTF("FAIL | Model path or native library directory is missing");
    }
    const char* modelChars = env->GetStringUTFChars(modelPath, nullptr);
    const char* libraryChars = env->GetStringUTFChars(nativeLibraryDir, nullptr);
    if (!modelChars || !libraryChars) {
        if (modelChars) env->ReleaseStringUTFChars(modelPath, modelChars);
        if (libraryChars) env->ReleaseStringUTFChars(nativeLibraryDir, libraryChars);
        return env->NewStringUTF("FAIL | Could not read JNI string arguments");
    }
    const std::string model(modelChars);
    const std::string libraryDir(libraryChars);
    env->ReleaseStringUTFChars(modelPath, modelChars);
    env->ReleaseStringUTFChars(nativeLibraryDir, libraryChars);
    std::lock_guard<std::mutex> lock(gMutex);
    const std::string result = fastRpcVulkanImportProbe(model, libraryDir);
    return env->NewStringUTF(result.c_str());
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
    std::lock_guard<std::mutex> lock(gMutex); Runtime* r=runtime(); if(!r)return JNI_FALSE;
    Params p{}; p.width=w;p.height=h;p.yStride=yrs;p.yPixel=yps;p.uStride=urs;p.uPixel=ups;p.vStride=vrs;p.vPixel=vps;
    p.yOffset=0;p.uOffset=yl-yp;p.vOffset=p.uOffset+(ul-up);p.targetWidth=tw;p.targetHeight=th;p.rotation=rotation;p.pad=pad;
    letterbox(&p);
    if(!ensureBuffer(r,&r->input,total))return JNI_FALSE;
    uint8_t* dst=static_cast<uint8_t*>(r->input.mapped);
    std::memcpy(dst,y+yp,yl-yp);std::memcpy(dst+p.uOffset,u+up,ul-up);std::memcpy(dst+p.vOffset,v+vp,vl-vp);
    if(!dispatch(r,p,uint32_t(total),output,env))return JNI_FALSE;
    return JNI_TRUE;
}
extern "C" JNIEXPORT jboolean JNICALL
Java_ru_dronegcs_ai_preprocess_VulkanYuvPreprocessor_nativeProcessNv21(
JNIEnv* env,jobject,jbyteArray input,jint offset,jint limit,jint stride,jint w,jint h,jint rotation,
jfloatArray output,jint tw,jint th,jfloat pad) {
    if(!input||!output||w<=0||h<=0||(w&1)||(h&1)||stride<w||tw<=0||th<=0||
       (rotation!=0&&rotation!=90&&rotation!=180&&rotation!=270)||!std::isfinite(pad)||pad<0||pad>1)return JNI_FALSE;
    jlong required=jlong(offset)+jlong(h)*stride+jlong(h/2-1)*stride+w;
    jlong cap=env->GetArrayLength(input);
    if(offset<0||limit<offset||limit>cap||required>limit||env->GetArrayLength(output)!=int64_t(tw)*th*3)return JNI_FALSE;
    uint32_t bytes=limit-offset;
    std::lock_guard<std::mutex> lock(gMutex);Runtime* r=runtime();if(!r)return JNI_FALSE;
    Params p{};p.width=w;p.height=h;p.yStride=stride;p.yPixel=1;p.targetWidth=tw;p.targetHeight=th;
    p.rotation=rotation;p.nv21=1;p.nv21Stride=stride;p.nv21Offset=0;p.pad=pad;letterbox(&p);
    if(!ensureBuffer(r,&r->input,bytes))return JNI_FALSE;
    env->GetByteArrayRegion(input,offset,bytes,reinterpret_cast<jbyte*>(r->input.mapped));
    if(env->ExceptionCheck())return JNI_FALSE;
    if(!dispatch(r,p,bytes,output,env))return JNI_FALSE;
    return JNI_TRUE;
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
        if(vkEnumerateDeviceExtensionProperties(r->physical,nullptr,&extensionCount,nullptr)==VK_SUCCESS) {
            std::vector<VkExtensionProperties> extensions(extensionCount);
            if(vkEnumerateDeviceExtensionProperties(r->physical,nullptr,&extensionCount,extensions.data())==VK_SUCCESS) {
                for(const auto& extension:extensions) {
                    if(std::strcmp(extension.extensionName,
                        VK_ANDROID_EXTERNAL_MEMORY_ANDROID_HARDWARE_BUFFER_EXTENSION_NAME)==0) {
                        ahwbInterop=true;
                        break;
                    }
                }
            }
        }
        s=std::string("READY | ")+p.deviceName+" | Vulkan YUV compute | persistent mapped buffers | CHW FP32 readback | VK_ANDROID_external_memory_android_hardware_buffer="+(ahwbInterop?"yes":"no");
    }
    return env->NewStringUTF(s.c_str());
}
extern "C" JNIEXPORT void JNICALL
Java_ru_dronegcs_ai_preprocess_VulkanYuvPreprocessor_nativeShutdown(JNIEnv*,jobject) {
    std::lock_guard<std::mutex> lock(gMutex);delete gRuntime;gRuntime=nullptr;
}


extern "C" JNIEXPORT jstring JNICALL
Java_ru_dronegcs_ai_preprocess_VulkanYuvPreprocessor_nativeManagedTensorBufferQualificationInfo(
    JNIEnv* env, jobject, jstring modelPath, jstring nativeLibraryDir, jint inputSize) {
    if (!modelPath || !nativeLibraryDir) return env->NewStringUTF("FAIL | Missing model or library path");
    const char* modelChars = env->GetStringUTFChars(modelPath, nullptr);
    const char* libraryChars = env->GetStringUTFChars(nativeLibraryDir, nullptr);
    if (!modelChars || !libraryChars) {
        if (modelChars) env->ReleaseStringUTFChars(modelPath, modelChars);
        if (libraryChars) env->ReleaseStringUTFChars(nativeLibraryDir, libraryChars);
        return env->NewStringUTF("FAIL | Unable to read model or library path");
    }
    std::string diagnostic;
#if DRONEGCS_HAS_LITERT_CPP
    diagnostic = runManagedTensorBufferQualification(modelChars, libraryChars, inputSize);
#else
    diagnostic = "UNSUPPORTED | LiteRT C++ SDK was not staged for this build";
#endif
    env->ReleaseStringUTFChars(modelPath, modelChars);
    env->ReleaseStringUTFChars(nativeLibraryDir, libraryChars);
    return env->NewStringUTF(diagnostic.c_str());
}
