#include <jni.h>
#include "yuv_preprocessor.h"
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
#include <new>
#if defined(__aarch64__)
#include <arm_neon.h>
#endif
#include <unistd.h>
#include <chrono>
#include <thread>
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
    VkInstanceCreateInfo ii{VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO};
    ii.pApplicationInfo=&app;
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
    di.queueCreateInfoCount=1;
    di.pQueueCreateInfos=&qi;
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
    if(outputArray){ if(!env)return false; env->SetFloatArrayRegion(outputArray,0,static_cast<jsize>(pixels*3),static_cast<const jfloat*>(r->output.mapped)); return !env->ExceptionCheck(); }
    return true;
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

bool runVulkanYuv420ToTensor(Runtime* r,const Yuv420Input& f,int inputSize) {
    if(!f.y||!f.u||!f.v||(inputSize!=960&&inputSize!=1280)||f.width<=0||f.height<=0||
       (f.rotation!=0&&f.rotation!=90&&f.rotation!=180&&f.rotation!=270)){r->error="Invalid Vulkan YUV420 input";return false;}
    const int cw=(f.width+1)/2,ch=(f.height+1)/2;
    auto fits=[](jint pos,jint lim,jlong cap,int w,int h,int row,int pixel){
        if(pos<0||lim<pos||lim>cap||w<=0||h<=0||row<=0||pixel<=0)return false;
        jlong extent=jlong(w-1)*pixel+1;
        return extent<=row&&jlong(pos)+jlong(h-1)*row+extent<=lim;
    };
    if(!fits(f.yPosition,f.yLimit,f.yCapacity,f.width,f.height,f.yRow,f.yPixel)||
       !fits(f.uPosition,f.uLimit,f.uCapacity,cw,ch,f.uRow,f.uPixel)||
       !fits(f.vPosition,f.vLimit,f.vCapacity,cw,ch,f.vRow,f.vPixel)){r->error="Invalid YUV420 plane bounds";return false;}
    const uint64_t ys=uint64_t(f.yLimit-f.yPosition),us=uint64_t(f.uLimit-f.uPosition),vs=uint64_t(f.vLimit-f.vPosition),total=ys+us+vs;
    if(!total||total>UINT32_MAX||ys>INT32_MAX||ys+us>INT32_MAX){r->error="YUV420 input size overflow";return false;}
    Params p{};p.width=f.width;p.height=f.height;p.yStride=f.yRow;p.yPixel=f.yPixel;p.uStride=f.uRow;p.uPixel=f.uPixel;p.vStride=f.vRow;p.vPixel=f.vPixel;
    p.yOffset=0;p.uOffset=static_cast<int32_t>(ys);p.vOffset=static_cast<int32_t>(ys+us);p.targetWidth=inputSize;p.targetHeight=inputSize;p.rotation=f.rotation;p.pad=f.pad;letterbox(&p);
    if(!ensureBuffer(r,&r->input,total))return false;
    auto* dst=static_cast<uint8_t*>(r->input.mapped);
    std::memcpy(dst,f.y+f.yPosition,ys);std::memcpy(dst+p.uOffset,f.u+f.uPosition,us);std::memcpy(dst+p.vOffset,f.v+f.vPosition,vs);
    return dispatch(r,p,static_cast<uint32_t>(total),nullptr,nullptr);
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

std::string runManagedTensorBufferQualification(
    const std::string& modelPath,
    const std::string& nativeLibraryDir,
    int inputSize,
    const float* tensorInput = nullptr,
    size_t tensorElements = 0,
    const Yuv420Input* yuvInput = nullptr,
    int vulkanRoute = 0,
    double vulkanPreprocessMs = 0.0,
    double vulkanThreadCpuMs = 0.0,
    const TensorBufferType* requestedInputType = nullptr) {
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
    auto actualInputPacked = inputBuffer->PackedSize();
    auto actualInputAllocation = inputBuffer->Size();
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
    const auto copyStart = std::chrono::steady_clock::now();
    if (*inputBytes < inputElements * sizeof(float)) {
        auto unlock=inputBuffer->Unlock();
        if(!unlock)return "FAIL | Managed input Unlock failed after undersized buffer";
        return "FAIL | Managed input buffer is smaller than the FP32 tensor";
    }
    const char* inputSource="synthetic";
    bool inputPrepared=true;
    if(yuvInput){
        inputPrepared=dronegcs_preprocess_yuv420(
            yuvInput->y,yuvInput->yPosition,yuvInput->yLimit,yuvInput->yCapacity,yuvInput->yRow,yuvInput->yPixel,
            yuvInput->u,yuvInput->uPosition,yuvInput->uLimit,yuvInput->uCapacity,yuvInput->uRow,yuvInput->uPixel,
            yuvInput->v,yuvInput->vPosition,yuvInput->vLimit,yuvInput->vCapacity,yuvInput->vRow,yuvInput->vPixel,
            yuvInput->width,yuvInput->height,yuvInput->rotation,inputValues,inputSize,inputSize,yuvInput->pad,true);
        inputSource="virtual-yuv420-neon-direct";
    }else if(tensorInput){
        if(tensorElements!=inputElements){auto unlock=inputBuffer->Unlock();if(!unlock)return "FAIL | Managed input Unlock failed after tensor shape mismatch";return "FAIL | Virtual-frame tensor length does not match model input";}
        if(vulkanRoute==1){
            std::memcpy(inputValues,tensorInput,inputElements*sizeof(float));inputSource="virtual-yuv420-vulkan-A-memcpy";
        }else if(vulkanRoute==2){
            float* staging=new(std::nothrow) float[inputElements];
            if(staging){
                std::memcpy(staging,tensorInput,inputElements*sizeof(float));
                std::memcpy(inputValues,staging,inputElements*sizeof(float));
                delete[] staging;
                inputSource="virtual-yuv420-vulkan-C-staging-copy";
            }else inputPrepared=false;
        }else if(vulkanRoute==3){
#if defined(__aarch64__) && defined(__ARM_NEON)
            size_t i=0;
            for(;i+16<=inputElements;i+=16){
                vst1q_f32(inputValues+i,vld1q_f32(tensorInput+i));
                vst1q_f32(inputValues+i+4,vld1q_f32(tensorInput+i+4));
                vst1q_f32(inputValues+i+8,vld1q_f32(tensorInput+i+8));
                vst1q_f32(inputValues+i+12,vld1q_f32(tensorInput+i+12));
            }
            for(;i<inputElements;++i)inputValues[i]=tensorInput[i];
#else
            std::memcpy(inputValues,tensorInput,inputElements*sizeof(float));
#endif
            inputSource="virtual-yuv420-vulkan-E-neon-copy";
        }else{
            std::memcpy(inputValues,tensorInput,inputElements*sizeof(float));inputSource="virtual-video-floatarray-copy";
        }
    }else{for(size_t i=0;i<inputElements;++i)inputValues[i]=0.114f+float(i%31u)*(0.5f/31.0f);}
    const double inputPrepareMs=std::chrono::duration<double,std::milli>(std::chrono::steady_clock::now()-copyStart).count();
    double inputChecksum=0.0;
    for(size_t i=0;i<inputElements;i+=97u)if(std::isfinite(inputValues[i]))inputChecksum+=inputValues[i];
    uint64_t inputHash=14695981039346656037ull;
    const auto* inputBytesForHash=reinterpret_cast<const uint8_t*>(inputValues);
    for(size_t i=0;i<inputElements*sizeof(float);++i){inputHash^=inputBytesForHash[i];inputHash*=1099511628211ull;}
    if(!inputPrepared){auto unlock=inputBuffer->Unlock();if(!unlock)return "FAIL | Input preparation failed and managed input Unlock also failed";return "FAIL | Managed FastRPC input preparation failed";}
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
        "; vulkanPreprocessMs=" + std::to_string(vulkanPreprocessMs) +
        "; inputPrepareMs=" + std::to_string(inputPrepareMs) +
        "; inputChecksum=" + std::to_string(inputChecksum) +
        "; inputHash=" + std::to_string(static_cast<uint32_t>(inputHash >> 32)) + ":" + std::to_string(static_cast<uint32_t>(inputHash)) +
        "; inputSource=" + std::string(inputSource) +
        "; unlockWriteMs=" + std::to_string(inputUnlockMs) +
        "; runMs=" + std::to_string(runMs) +
        "; lockReadMs=" + std::to_string(outputLockMs) +
        "; finite=" + std::to_string(finiteValues) + "/" + std::to_string(outputElements) +
        "; checksum=" + std::to_string(checksum) +
        "; wallMs=" + std::to_string(wallMs + vulkanPreprocessMs) +
        "; vulkanThreadCpuMs=" + std::to_string(vulkanThreadCpuMs) +
        "; threadCpuMs=" + std::to_string(double(cpuNs) / 1e6 + vulkanThreadCpuMs);
}

std::string runManagedBufferWriteBandwidth(
    const std::string& modelPath, const std::string& nativeLibraryDir,
    int inputSize, int iterations) {
    if ((inputSize != 960 && inputSize != 1280) || iterations < 3 || iterations > 20)
        return "FAIL | Invalid size or iteration count";
    std::vector<EnvironmentOptions::Option> environmentOptions;
    environmentOptions.emplace_back(EnvironmentOptions::Tag::kDispatchLibraryDir, nativeLibraryDir.c_str());
    environmentOptions.emplace_back(EnvironmentOptions::Tag::kCompilerPluginLibraryDir, nativeLibraryDir.c_str());
    EnvironmentOptions options(environmentOptions);
    auto environment = Environment::Create(options);
    if (!environment) return "FAIL | LiteRT Qualcomm environment creation failed";
    auto model = CompiledModel::Create(*environment, modelPath, HwAccelerators::kNpu);
    if (!model) return "FAIL | LiteRT YOLO11n NPU model compilation failed";
    auto requirements = model->GetInputBufferRequirements(0);
    if (!requirements) return "FAIL | Input buffer requirements query failed";
    auto supported = requirements->SupportedTypes();
    auto bytes = requirements->BufferSize();
    auto alignment = requirements->Alignment();
    if (!supported || !bytes || !alignment || *alignment == 0 || ((*alignment) & ((*alignment) - 1)) != 0)
        return "FAIL | Input requirements or alignment incomplete";
    const auto tensorType = MakeRankedTensorType<float>({1, 3, inputSize, inputSize});
    const size_t elements = size_t(3) * inputSize * inputSize;
    if (*bytes < elements * sizeof(float)) return "FAIL | Requirements smaller than packed FP32 tensor";
    const size_t allocationBytes = (*bytes + *alignment - 1) & ~(*alignment - 1);
    std::vector<float> source(elements);
    for (size_t i = 0; i < elements; ++i) source[i] = 0.125f + float(i % 251u) / 512.0f;

    std::string report;
    bool contractFailure = false;
    const TensorBufferType candidates960[] = {TensorBufferType::kFastRpc, TensorBufferType::kDmaBuf};
    const TensorBufferType candidates1280[] = {TensorBufferType::kDmaBuf, TensorBufferType::kFastRpc};
    const TensorBufferType* candidates = inputSize == 960 ? candidates960 : candidates1280;
    for (int candidateIndex = 0; candidateIndex < 2; ++candidateIndex) {
        if (candidateIndex > 0) std::this_thread::sleep_for(std::chrono::milliseconds(1200));
        const TensorBufferType requested = candidates[candidateIndex];
        const std::string name = managedBufferTypeName(requested);
        if (std::find(supported->begin(), supported->end(), requested) == supported->end()) {
            report += name + "=UNSUPPORTED(not-advertised);";
            continue;
        }
        auto buffer = TensorBuffer::CreateManaged(*environment, requested, tensorType, allocationBytes);
        if (!buffer) {
            report += name + "=UNSUPPORTED(allocation-failed);";
            continue;
        }
        auto actual = buffer->BufferType();
        auto packed = buffer->PackedSize();
        auto total = buffer->Size();
        if (!actual || !packed || !total || *actual != requested || *packed < elements * sizeof(float)) {
            report += name + "=FAIL(buffer-contract);";
            contractFailure = true;
            continue;
        }
        // Warm up the exact Lock -> CPU write -> Unlock path before timing.
        for (int warm = 0; warm < 2; ++warm) {
            auto lock = buffer->Lock(TensorBuffer::LockMode::kWrite);
            if (!lock || !*lock) return "FAIL | " + name + " warmup Lock failed";
            std::memcpy(*lock, source.data(), elements * sizeof(float));
            auto unlock = buffer->Unlock();
            if (!unlock) return "FAIL | " + name + " warmup Unlock failed";
        }
        double memcpyTotalMs = 0.0, memcpyCopyMs = 0.0, memcpyLockMs = 0.0, memcpyUnlockMs = 0.0;
        uint64_t memcpyCpuNs = 0;
        for (int run = 0; run < iterations; ++run) {
            const uint64_t cpuStart = currentThreadCpuNs();
            auto start = std::chrono::steady_clock::now();
            auto lockStart = std::chrono::steady_clock::now();
            auto locked = buffer->Lock(TensorBuffer::LockMode::kWrite);
            memcpyLockMs += std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now()-lockStart).count();
            if (!locked || !*locked) return "FAIL | " + name + " memcpy Lock failed";
            auto copyStart = std::chrono::steady_clock::now();
            std::memcpy(*locked, source.data(), elements * sizeof(float));
            const double copyMs = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now()-copyStart).count();
            auto unlockStart = std::chrono::steady_clock::now();
            auto unlocked = buffer->Unlock();
            memcpyUnlockMs += std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now()-unlockStart).count();
            if (!unlocked) return "FAIL | " + name + " memcpy Unlock failed";
            memcpyCopyMs += copyMs;
            memcpyTotalMs += std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now()-start).count();
            memcpyCpuNs += currentThreadCpuNs()-cpuStart;
        }
        double neonTotalMs = 0.0, neonCopyMs = 0.0, neonLockMs = 0.0, neonUnlockMs = 0.0;
        uint64_t neonCpuNs = 0;
        for (int run = 0; run < iterations; ++run) {
            const uint64_t cpuStart = currentThreadCpuNs();
            auto start = std::chrono::steady_clock::now();
            auto lockStart = std::chrono::steady_clock::now();
            auto locked = buffer->Lock(TensorBuffer::LockMode::kWrite);
            neonLockMs += std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now()-lockStart).count();
            if (!locked || !*locked) return "FAIL | " + name + " NEON Lock failed";
            auto* destination = static_cast<float*>(*locked);
            auto copyStart = std::chrono::steady_clock::now();
#if defined(__aarch64__) && defined(__ARM_NEON)
            size_t i = 0;
            for (; i + 16 <= elements; i += 16) {
                vst1q_f32(destination+i, vld1q_f32(source.data()+i));
                vst1q_f32(destination+i+4, vld1q_f32(source.data()+i+4));
                vst1q_f32(destination+i+8, vld1q_f32(source.data()+i+8));
                vst1q_f32(destination+i+12, vld1q_f32(source.data()+i+12));
            }
            for (; i < elements; ++i) destination[i] = source[i];
#else
            std::memcpy(destination, source.data(), elements * sizeof(float));
#endif
            neonCopyMs += std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now()-copyStart).count();
            auto unlockStart = std::chrono::steady_clock::now();
            auto unlocked = buffer->Unlock();
            neonUnlockMs += std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now()-unlockStart).count();
            if (!unlocked) return "FAIL | " + name + " NEON Unlock failed";
            neonTotalMs += std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now()-start).count();
            neonCpuNs += currentThreadCpuNs()-cpuStart;
        }
        const double bytesMiB = double(elements * sizeof(float)) / (1024.0 * 1024.0);
        const double memcpyAvg = memcpyTotalMs / iterations;
        const double neonAvg = neonTotalMs / iterations;
        report += name + "=PASS;requirementsBytes=" + std::to_string(*bytes) +
            ";alignment=" + std::to_string(*alignment) + ";allocationBytes=" + std::to_string(allocationBytes) +
            ";packedBytes=" + std::to_string(*packed) + ";allocatedBytes=" + std::to_string(*total) +
            ";memcpyTotalMs=" + std::to_string(memcpyAvg) +
            ";memcpyCopyMs=" + std::to_string(memcpyCopyMs / iterations) +
            ";memcpyCopyMiBs=" + std::to_string(bytesMiB / ((memcpyCopyMs / iterations) / 1000.0)) +
            ";memcpyMiBs=" + std::to_string(bytesMiB / (memcpyAvg / 1000.0)) +
            ";memcpyLockMs=" + std::to_string(memcpyLockMs / iterations) +
            ";memcpyUnlockMs=" + std::to_string(memcpyUnlockMs / iterations) +
            ";memcpyCpuMs=" + std::to_string(double(memcpyCpuNs) / iterations / 1e6) +
            ";neonTotalMs=" + std::to_string(neonAvg) +
            ";neonCopyMs=" + std::to_string(neonCopyMs / iterations) +
            ";neonCopyMiBs=" + std::to_string(bytesMiB / ((neonCopyMs / iterations) / 1000.0)) +
            ";neonMiBs=" + std::to_string(bytesMiB / (neonAvg / 1000.0)) +
            ";neonLockMs=" + std::to_string(neonLockMs / iterations) +
            ";neonUnlockMs=" + std::to_string(neonUnlockMs / iterations) +
            ";neonCpuMs=" + std::to_string(double(neonCpuNs) / iterations / 1e6) + ";";
    }
    return std::string(contractFailure ? "FAIL | " : "PASS | ") +
        "inputSize=" + std::to_string(inputSize) + ";iterations=" +
        std::to_string(iterations) + ";" + report;
}
#endif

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
Java_ru_dronegcs_ai_preprocess_VulkanYuvPreprocessor_nativeManagedYuv420BufferInferenceInfo(
JNIEnv* env,jobject,jstring modelPath,jstring nativeLibraryDir,jint inputSize,jstring inputBufferTypeName,
jobject yb,jint yp,jint yl,jint yrs,jint yps,jobject ub,jint up,jint ul,jint urs,jint ups,
jobject vb,jint vp,jint vl,jint vrs,jint vps,jint width,jint height,jint rotation,jfloat pad){
if(!modelPath||!nativeLibraryDir||!inputBufferTypeName||!yb||!ub||!vb)return env->NewStringUTF("FAIL | Missing model, library path, buffer type or YUV plane");
const char* inputTypeName=env->GetStringUTFChars(inputBufferTypeName,nullptr);
if(!inputTypeName)return env->NewStringUTF("FAIL | Unable to read managed input type");
auto* y=static_cast<const uint8_t*>(env->GetDirectBufferAddress(yb));auto* u=static_cast<const uint8_t*>(env->GetDirectBufferAddress(ub));auto* v=static_cast<const uint8_t*>(env->GetDirectBufferAddress(vb));
const jlong yc=env->GetDirectBufferCapacity(yb),uc=env->GetDirectBufferCapacity(ub),vc=env->GetDirectBufferCapacity(vb);
if(!y||!u||!v||(inputSize!=960&&inputSize!=1280)||width<=0||height<=0||(rotation!=0&&rotation!=90&&rotation!=180&&rotation!=270)||!std::isfinite(pad)||pad<0||pad>1) {
env->ReleaseStringUTFChars(inputBufferTypeName,inputTypeName);
return env->NewStringUTF("FAIL | Invalid direct YUV420 frame or unsupported input profile");
}
const char* model=env->GetStringUTFChars(modelPath,nullptr);const char* libs=env->GetStringUTFChars(nativeLibraryDir,nullptr);
if(!model||!libs){if(model)env->ReleaseStringUTFChars(modelPath,model);if(libs)env->ReleaseStringUTFChars(nativeLibraryDir,libs);env->ReleaseStringUTFChars(inputBufferTypeName,inputTypeName);return env->NewStringUTF("FAIL | Unable to read model or library path");}
std::string diagnostic;
#if DRONEGCS_HAS_LITERT_CPP
TensorBufferType requestedType;
if(!parseManagedBufferType(inputTypeName,&requestedType)) {
    diagnostic="FAIL | Unsupported managed input type name";
} else {
    Yuv420Input frame{y,yp,yl,yc,yrs,yps,u,up,ul,uc,urs,ups,v,vp,vl,vc,vrs,vps,width,height,rotation,pad};
    diagnostic=runManagedTensorBufferQualification(model,libs,inputSize,nullptr,0,&frame,0,0.0,0.0,&requestedType);
}
#else
diagnostic="UNSUPPORTED | LiteRT C++ SDK was not staged for this build";
#endif
env->ReleaseStringUTFChars(modelPath,model);env->ReleaseStringUTFChars(nativeLibraryDir,libs);env->ReleaseStringUTFChars(inputBufferTypeName,inputTypeName);return env->NewStringUTF(diagnostic.c_str());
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
    if(!y||!u||!v||(inputSize!=960&&inputSize!=1280)||(route<1||route>3)||width<=0||height<=0||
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
        else if(!runVulkanYuv420ToTensor(r,frame,inputSize))diagnostic="FAIL | Vulkan preprocessing failed: "+r->error;
        else {
            const double preprocessMs=std::chrono::duration<double,std::milli>(std::chrono::steady_clock::now()-preprocessStart).count();
            const double preprocessCpuMs=double(currentThreadCpuNs()-cpuStart)/1e6;
            diagnostic=runManagedTensorBufferQualification(model,libs,inputSize,
                static_cast<const float*>(r->output.mapped),size_t(3)*inputSize*inputSize,nullptr,
                route,preprocessMs,preprocessCpuMs,&requestedType);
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
Java_ru_dronegcs_ai_preprocess_VulkanYuvPreprocessor_nativeManagedBufferWriteBandwidthInfo(
    JNIEnv* env, jobject, jstring modelPath, jstring nativeLibraryDir,
    jint inputSize, jint iterations) {
    if (!modelPath || !nativeLibraryDir) return env->NewStringUTF("FAIL | Missing model or library path");
    const char* model = env->GetStringUTFChars(modelPath, nullptr);
    const char* libs = env->GetStringUTFChars(nativeLibraryDir, nullptr);
    if (!model || !libs) {
        if (model) env->ReleaseStringUTFChars(modelPath, model);
        if (libs) env->ReleaseStringUTFChars(nativeLibraryDir, libs);
        return env->NewStringUTF("FAIL | Unable to read model or library path");
    }
    std::string diagnostic;
#if DRONEGCS_HAS_LITERT_CPP
    diagnostic = runManagedBufferWriteBandwidth(model, libs, inputSize, iterations);
#else
    diagnostic = "UNSUPPORTED | LiteRT C++ SDK was not staged for this build";
#endif
    env->ReleaseStringUTFChars(modelPath, model);
    env->ReleaseStringUTFChars(nativeLibraryDir, libs);
    return env->NewStringUTF(diagnostic.c_str());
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
    diagnostic = runManagedTensorBufferQualification(modelChars, libraryChars, inputSize, nullptr, 0);
#else
    diagnostic = "UNSUPPORTED | LiteRT C++ SDK was not staged for this build";
#endif
    env->ReleaseStringUTFChars(modelPath, modelChars);
    env->ReleaseStringUTFChars(nativeLibraryDir, libraryChars);
    return env->NewStringUTF(diagnostic.c_str());
}
