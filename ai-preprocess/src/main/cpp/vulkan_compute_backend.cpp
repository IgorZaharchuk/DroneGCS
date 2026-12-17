#include <jni.h>
#include <vulkan/vulkan.h>
#include "vulkan_smoke_spv.h"

#include <algorithm>
#include <array>
#include <cstdint>
#include <memory>
#include <new>
#include <mutex>
#include <sstream>
#include <string>
#include <vector>

namespace {

constexpr uint32_t kFramesInFlight = 3;
constexpr uint32_t kSmokeElementCount = 256;

struct VulkanBuffer {
    VkBuffer buffer = VK_NULL_HANDLE;
    VkDeviceMemory memory = VK_NULL_HANDLE;
    VkDeviceSize allocationSize = 0;
    void* mapped = nullptr;
    bool hostCoherent = false;
};

struct VulkanRuntime {
    VkInstance instance = VK_NULL_HANDLE;
    VkPhysicalDevice physicalDevice = VK_NULL_HANDLE;
    VkPhysicalDeviceProperties properties{};
    VkPhysicalDeviceMemoryProperties memoryProperties{};
    VkDevice device = VK_NULL_HANDLE;
    VkQueue computeQueue = VK_NULL_HANDLE;
    uint32_t computeQueueFamily = UINT32_MAX;
    VkCommandPool commandPool = VK_NULL_HANDLE;
    std::array<VkCommandBuffer, kFramesInFlight> commandBuffers{};
    std::array<VkFence, kFramesInFlight> fences{};
    VulkanBuffer smokeBuffer{};
    VkShaderModule smokeShader = VK_NULL_HANDLE;
    VkDescriptorSetLayout smokeDescriptorLayout = VK_NULL_HANDLE;
    VkPipelineLayout smokePipelineLayout = VK_NULL_HANDLE;
    VkPipeline smokePipeline = VK_NULL_HANDLE;
    VkDescriptorPool smokeDescriptorPool = VK_NULL_HANDLE;
    VkDescriptorSet smokeDescriptorSet = VK_NULL_HANDLE;
    std::string diagnostic;

    ~VulkanRuntime() {
        if (device != VK_NULL_HANDLE) {
            vkDeviceWaitIdle(device);
            if (smokePipeline != VK_NULL_HANDLE) vkDestroyPipeline(device, smokePipeline, nullptr);
            if (smokePipelineLayout != VK_NULL_HANDLE) vkDestroyPipelineLayout(device, smokePipelineLayout, nullptr);
            if (smokeDescriptorPool != VK_NULL_HANDLE) vkDestroyDescriptorPool(device, smokeDescriptorPool, nullptr);
            if (smokeDescriptorLayout != VK_NULL_HANDLE) vkDestroyDescriptorSetLayout(device, smokeDescriptorLayout, nullptr);
            if (smokeShader != VK_NULL_HANDLE) vkDestroyShaderModule(device, smokeShader, nullptr);
            if (smokeBuffer.mapped && smokeBuffer.memory != VK_NULL_HANDLE) vkUnmapMemory(device, smokeBuffer.memory);
            if (smokeBuffer.buffer != VK_NULL_HANDLE) vkDestroyBuffer(device, smokeBuffer.buffer, nullptr);
            if (smokeBuffer.memory != VK_NULL_HANDLE) vkFreeMemory(device, smokeBuffer.memory, nullptr);
            for (VkFence fence : fences) {
                if (fence != VK_NULL_HANDLE) vkDestroyFence(device, fence, nullptr);
            }
            if (commandPool != VK_NULL_HANDLE) vkDestroyCommandPool(device, commandPool, nullptr);
            vkDestroyDevice(device, nullptr);
        }
        if (instance != VK_NULL_HANDLE) vkDestroyInstance(instance, nullptr);
    }
};

std::mutex gRuntimeMutex;
std::unique_ptr<VulkanRuntime> gRuntime;

std::string resultText(const char* operation, VkResult result) {
    return std::string(operation) + " failed (VkResult=" +
        std::to_string(static_cast<int>(result)) + ")";
}

bool createSmokeBuffer(VulkanRuntime* runtime) {
    VkBufferCreateInfo bufferInfo{};
    bufferInfo.sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO;
    bufferInfo.size = sizeof(uint32_t) * kSmokeElementCount;
    bufferInfo.usage = VK_BUFFER_USAGE_STORAGE_BUFFER_BIT;
    bufferInfo.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
    VkResult result = vkCreateBuffer(runtime->device, &bufferInfo, nullptr, &runtime->smokeBuffer.buffer);
    if (result != VK_SUCCESS) {
        runtime->diagnostic = resultText("vkCreateBuffer(smoke)", result);
        return false;
    }

    VkMemoryRequirements requirements{};
    vkGetBufferMemoryRequirements(runtime->device, runtime->smokeBuffer.buffer, &requirements);
    int bestScore = -1;
    uint32_t selectedType = UINT32_MAX;
    for (uint32_t i = 0; i < runtime->memoryProperties.memoryTypeCount; ++i) {
        if ((requirements.memoryTypeBits & (1u << i)) == 0) continue;
        const VkMemoryPropertyFlags flags = runtime->memoryProperties.memoryTypes[i].propertyFlags;
        if ((flags & VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT) == 0) continue;
        int score = 0;
        if (flags & VK_MEMORY_PROPERTY_HOST_COHERENT_BIT) score += 100;
        if (flags & VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT) score += 10;
        if (score > bestScore) {
            bestScore = score;
            selectedType = i;
        }
    }
    if (selectedType == UINT32_MAX) {
        runtime->diagnostic = "No host-visible Vulkan memory type for compute smoke buffer";
        return false;
    }

    VkMemoryAllocateInfo allocationInfo{};
    allocationInfo.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
    allocationInfo.allocationSize = requirements.size;
    allocationInfo.memoryTypeIndex = selectedType;
    result = vkAllocateMemory(runtime->device, &allocationInfo, nullptr, &runtime->smokeBuffer.memory);
    if (result != VK_SUCCESS) {
        runtime->diagnostic = resultText("vkAllocateMemory(smoke)", result);
        return false;
    }
    runtime->smokeBuffer.allocationSize = requirements.size;
    runtime->smokeBuffer.hostCoherent =
        (runtime->memoryProperties.memoryTypes[selectedType].propertyFlags & VK_MEMORY_PROPERTY_HOST_COHERENT_BIT) != 0;
    result = vkBindBufferMemory(runtime->device, runtime->smokeBuffer.buffer, runtime->smokeBuffer.memory, 0);
    if (result != VK_SUCCESS) {
        runtime->diagnostic = resultText("vkBindBufferMemory(smoke)", result);
        return false;
    }
    result = vkMapMemory(runtime->device, runtime->smokeBuffer.memory, 0, VK_WHOLE_SIZE, 0, &runtime->smokeBuffer.mapped);
    if (result != VK_SUCCESS) {
        runtime->diagnostic = resultText("vkMapMemory(smoke)", result);
        return false;
    }
    return true;
}

bool createSmokePipeline(VulkanRuntime* runtime) {
    VkShaderModuleCreateInfo shaderInfo{};
    shaderInfo.sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO;
    shaderInfo.codeSize = sizeof(dronegcs::vulkan::kVulkanSmokeShaderSpirv);
    shaderInfo.pCode = dronegcs::vulkan::kVulkanSmokeShaderSpirv;
    VkResult result = vkCreateShaderModule(runtime->device, &shaderInfo, nullptr, &runtime->smokeShader);
    if (result != VK_SUCCESS) {
        runtime->diagnostic = resultText("vkCreateShaderModule(smoke)", result);
        return false;
    }

    VkDescriptorSetLayoutBinding binding{};
    binding.binding = 0;
    binding.descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
    binding.descriptorCount = 1;
    binding.stageFlags = VK_SHADER_STAGE_COMPUTE_BIT;
    VkDescriptorSetLayoutCreateInfo descriptorLayoutInfo{};
    descriptorLayoutInfo.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO;
    descriptorLayoutInfo.bindingCount = 1;
    descriptorLayoutInfo.pBindings = &binding;
    result = vkCreateDescriptorSetLayout(runtime->device, &descriptorLayoutInfo, nullptr,
                                         &runtime->smokeDescriptorLayout);
    if (result != VK_SUCCESS) {
        runtime->diagnostic = resultText("vkCreateDescriptorSetLayout(smoke)", result);
        return false;
    }

    VkPipelineLayoutCreateInfo pipelineLayoutInfo{};
    pipelineLayoutInfo.sType = VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO;
    pipelineLayoutInfo.setLayoutCount = 1;
    pipelineLayoutInfo.pSetLayouts = &runtime->smokeDescriptorLayout;
    result = vkCreatePipelineLayout(runtime->device, &pipelineLayoutInfo, nullptr,
                                    &runtime->smokePipelineLayout);
    if (result != VK_SUCCESS) {
        runtime->diagnostic = resultText("vkCreatePipelineLayout(smoke)", result);
        return false;
    }

    VkPipelineShaderStageCreateInfo stageInfo{};
    stageInfo.sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO;
    stageInfo.stage = VK_SHADER_STAGE_COMPUTE_BIT;
    stageInfo.module = runtime->smokeShader;
    stageInfo.pName = "main";
    VkComputePipelineCreateInfo pipelineInfo{};
    pipelineInfo.sType = VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO;
    pipelineInfo.stage = stageInfo;
    pipelineInfo.layout = runtime->smokePipelineLayout;
    result = vkCreateComputePipelines(runtime->device, VK_NULL_HANDLE, 1, &pipelineInfo, nullptr,
                                      &runtime->smokePipeline);
    if (result != VK_SUCCESS) {
        runtime->diagnostic = resultText("vkCreateComputePipelines(smoke)", result);
        return false;
    }

    VkDescriptorPoolSize poolSize{};
    poolSize.type = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
    poolSize.descriptorCount = 1;
    VkDescriptorPoolCreateInfo poolInfo{};
    poolInfo.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO;
    poolInfo.maxSets = 1;
    poolInfo.poolSizeCount = 1;
    poolInfo.pPoolSizes = &poolSize;
    result = vkCreateDescriptorPool(runtime->device, &poolInfo, nullptr, &runtime->smokeDescriptorPool);
    if (result != VK_SUCCESS) {
        runtime->diagnostic = resultText("vkCreateDescriptorPool(smoke)", result);
        return false;
    }

    VkDescriptorSetAllocateInfo setInfo{};
    setInfo.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO;
    setInfo.descriptorPool = runtime->smokeDescriptorPool;
    setInfo.descriptorSetCount = 1;
    setInfo.pSetLayouts = &runtime->smokeDescriptorLayout;
    result = vkAllocateDescriptorSets(runtime->device, &setInfo, &runtime->smokeDescriptorSet);
    if (result != VK_SUCCESS) {
        runtime->diagnostic = resultText("vkAllocateDescriptorSets(smoke)", result);
        return false;
    }

    VkDescriptorBufferInfo bufferInfo{};
    bufferInfo.buffer = runtime->smokeBuffer.buffer;
    bufferInfo.offset = 0;
    bufferInfo.range = sizeof(uint32_t) * kSmokeElementCount;
    VkWriteDescriptorSet write{};
    write.sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
    write.dstSet = runtime->smokeDescriptorSet;
    write.dstBinding = 0;
    write.descriptorCount = 1;
    write.descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
    write.pBufferInfo = &bufferInfo;
    vkUpdateDescriptorSets(runtime->device, 1, &write, 0, nullptr);
    return true;
}

bool runSmokeDispatch(VulkanRuntime* runtime) {
    auto* values = static_cast<uint32_t*>(runtime->smokeBuffer.mapped);
    for (uint32_t i = 0; i < kSmokeElementCount; ++i) values[i] = 0;
    if (!runtime->smokeBuffer.hostCoherent) {
        VkMappedMemoryRange range{};
        range.sType = VK_STRUCTURE_TYPE_MAPPED_MEMORY_RANGE;
        range.memory = runtime->smokeBuffer.memory;
        range.offset = 0;
        range.size = VK_WHOLE_SIZE;
        const VkResult flush = vkFlushMappedMemoryRanges(runtime->device, 1, &range);
        if (flush != VK_SUCCESS) {
            runtime->diagnostic = resultText("vkFlushMappedMemoryRanges(smoke)", flush);
            return false;
        }
    }

    for (uint32_t slot = 0; slot < kFramesInFlight; ++slot) {
        VkResult result = vkWaitForFences(runtime->device, 1, &runtime->fences[slot], VK_TRUE, UINT64_MAX);
        if (result != VK_SUCCESS) {
            runtime->diagnostic = resultText("vkWaitForFences(smoke)", result);
            return false;
        }
        result = vkResetFences(runtime->device, 1, &runtime->fences[slot]);
        if (result != VK_SUCCESS) {
            runtime->diagnostic = resultText("vkResetFences(smoke)", result);
            return false;
        }
        VkCommandBuffer command = runtime->commandBuffers[slot];
        result = vkResetCommandBuffer(command, 0);
        if (result != VK_SUCCESS) {
            runtime->diagnostic = resultText("vkResetCommandBuffer(smoke)", result);
            return false;
        }
        VkCommandBufferBeginInfo beginInfo{};
        beginInfo.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO;
        beginInfo.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
        result = vkBeginCommandBuffer(command, &beginInfo);
        if (result != VK_SUCCESS) {
            runtime->diagnostic = resultText("vkBeginCommandBuffer(smoke)", result);
            return false;
        }
        vkCmdBindPipeline(command, VK_PIPELINE_BIND_POINT_COMPUTE, runtime->smokePipeline);
        vkCmdBindDescriptorSets(command, VK_PIPELINE_BIND_POINT_COMPUTE, runtime->smokePipelineLayout,
                                0, 1, &runtime->smokeDescriptorSet, 0, nullptr);
        vkCmdDispatch(command, 4, 1, 1);
        VkBufferMemoryBarrier barrier{};
        barrier.sType = VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER;
        barrier.srcAccessMask = VK_ACCESS_SHADER_WRITE_BIT;
        barrier.dstAccessMask = VK_ACCESS_HOST_READ_BIT;
        barrier.srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
        barrier.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
        barrier.buffer = runtime->smokeBuffer.buffer;
        barrier.offset = 0;
        barrier.size = VK_WHOLE_SIZE;
        vkCmdPipelineBarrier(command, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_HOST_BIT,
                             0, 0, nullptr, 1, &barrier, 0, nullptr);
        result = vkEndCommandBuffer(command);
        if (result != VK_SUCCESS) {
            runtime->diagnostic = resultText("vkEndCommandBuffer(smoke)", result);
            return false;
        }
        VkSubmitInfo submit{};
        submit.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO;
        submit.commandBufferCount = 1;
        submit.pCommandBuffers = &command;
        result = vkQueueSubmit(runtime->computeQueue, 1, &submit, runtime->fences[slot]);
        if (result != VK_SUCCESS) {
            runtime->diagnostic = resultText("vkQueueSubmit(smoke)", result);
            return false;
        }
        result = vkWaitForFences(runtime->device, 1, &runtime->fences[slot], VK_TRUE, UINT64_MAX);
        if (result != VK_SUCCESS) {
            runtime->diagnostic = resultText("vkWaitForFences(compute smoke)", result);
            return false;
        }
    }

    if (!runtime->smokeBuffer.hostCoherent) {
        VkMappedMemoryRange range{};
        range.sType = VK_STRUCTURE_TYPE_MAPPED_MEMORY_RANGE;
        range.memory = runtime->smokeBuffer.memory;
        range.offset = 0;
        range.size = VK_WHOLE_SIZE;
        const VkResult invalidate = vkInvalidateMappedMemoryRanges(runtime->device, 1, &range);
        if (invalidate != VK_SUCCESS) {
            runtime->diagnostic = resultText("vkInvalidateMappedMemoryRanges(smoke)", invalidate);
            return false;
        }
    }
    for (uint32_t i = 0; i < kSmokeElementCount; ++i) {
        const uint32_t expected = i * 3u + 7u;
        if (values[i] != expected) {
            runtime->diagnostic = "Vulkan compute smoke mismatch at index " + std::to_string(i) +
                ": expected=" + std::to_string(expected) + " actual=" + std::to_string(values[i]);
            return false;
        }
    }
    return true;
}

bool initializeRuntime(VulkanRuntime* runtime) {
    VkApplicationInfo appInfo{};
    appInfo.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO;
    appInfo.pApplicationName = "DroneGCS";
    appInfo.applicationVersion = 1;
    appInfo.pEngineName = "DroneGCS heterogeneous AI preprocessing";
    appInfo.engineVersion = 1;
    // Compute is available in Vulkan 1.0; avoid requiring newer API levels.
    appInfo.apiVersion = VK_API_VERSION_1_0;

    VkInstanceCreateInfo instanceInfo{};
    instanceInfo.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
    instanceInfo.pApplicationInfo = &appInfo;

    VkResult result = vkCreateInstance(&instanceInfo, nullptr, &runtime->instance);
    if (result != VK_SUCCESS) {
        runtime->diagnostic = resultText("vkCreateInstance", result);
        return false;
    }

    uint32_t physicalCount = 0;
    result = vkEnumeratePhysicalDevices(runtime->instance, &physicalCount, nullptr);
    if (result != VK_SUCCESS || physicalCount == 0) {
        runtime->diagnostic = result == VK_SUCCESS ? "No Vulkan physical devices" :
            resultText("vkEnumeratePhysicalDevices", result);
        return false;
    }

    std::vector<VkPhysicalDevice> devices(physicalCount);
    result = vkEnumeratePhysicalDevices(runtime->instance, &physicalCount, devices.data());
    if (result != VK_SUCCESS) {
        runtime->diagnostic = resultText("vkEnumeratePhysicalDevices", result);
        return false;
    }

    // Prefer a compute-only queue when available so compute work need not
    // contend with graphics submissions; otherwise use a graphics+compute queue.
    int bestScore = -1;
    for (VkPhysicalDevice candidate : devices) {
        VkPhysicalDeviceProperties properties{};
        vkGetPhysicalDeviceProperties(candidate, &properties);

        uint32_t queueCount = 0;
        vkGetPhysicalDeviceQueueFamilyProperties(candidate, &queueCount, nullptr);
        std::vector<VkQueueFamilyProperties> queues(queueCount);
        if (queueCount) vkGetPhysicalDeviceQueueFamilyProperties(candidate, &queueCount, queues.data());

        for (uint32_t index = 0; index < queueCount; ++index) {
            if (queues[index].queueCount == 0 ||
                (queues[index].queueFlags & VK_QUEUE_COMPUTE_BIT) == 0) continue;
            const bool graphics = (queues[index].queueFlags & VK_QUEUE_GRAPHICS_BIT) != 0;
            const int score = (graphics ? 0 : 100) +
                static_cast<int>(std::min(properties.limits.maxComputeWorkGroupInvocations, 1024u) / 16);
            if (score > bestScore) {
                bestScore = score;
                runtime->physicalDevice = candidate;
                runtime->properties = properties;
                runtime->computeQueueFamily = index;
            }
        }
    }

    if (runtime->physicalDevice == VK_NULL_HANDLE) {
        runtime->diagnostic = "Vulkan is present, but no compute-capable queue family was found";
        return false;
    }

    vkGetPhysicalDeviceMemoryProperties(runtime->physicalDevice, &runtime->memoryProperties);

    const float queuePriority = 1.0f;
    VkDeviceQueueCreateInfo queueInfo{};
    queueInfo.sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO;
    queueInfo.queueFamilyIndex = runtime->computeQueueFamily;
    queueInfo.queueCount = 1;
    queueInfo.pQueuePriorities = &queuePriority;

    VkPhysicalDeviceFeatures supportedFeatures{};
    vkGetPhysicalDeviceFeatures(runtime->physicalDevice, &supportedFeatures);
    VkPhysicalDeviceFeatures requestedFeatures{};
    // Enable only core features that are reported by the selected device.
    requestedFeatures.shaderStorageImageExtendedFormats =
        supportedFeatures.shaderStorageImageExtendedFormats;

    VkDeviceCreateInfo deviceInfo{};
    deviceInfo.sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO;
    deviceInfo.queueCreateInfoCount = 1;
    deviceInfo.pQueueCreateInfos = &queueInfo;
    deviceInfo.pEnabledFeatures = &requestedFeatures;

    result = vkCreateDevice(runtime->physicalDevice, &deviceInfo, nullptr, &runtime->device);
    if (result != VK_SUCCESS) {
        runtime->diagnostic = resultText("vkCreateDevice", result);
        return false;
    }
    vkGetDeviceQueue(runtime->device, runtime->computeQueueFamily, 0, &runtime->computeQueue);

    VkCommandPoolCreateInfo poolInfo{};
    poolInfo.sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO;
    poolInfo.flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT;
    poolInfo.queueFamilyIndex = runtime->computeQueueFamily;
    result = vkCreateCommandPool(runtime->device, &poolInfo, nullptr, &runtime->commandPool);
    if (result != VK_SUCCESS) {
        runtime->diagnostic = resultText("vkCreateCommandPool", result);
        return false;
    }

    VkCommandBufferAllocateInfo commandInfo{};
    commandInfo.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO;
    commandInfo.commandPool = runtime->commandPool;
    commandInfo.level = VK_COMMAND_BUFFER_LEVEL_PRIMARY;
    commandInfo.commandBufferCount = kFramesInFlight;
    result = vkAllocateCommandBuffers(runtime->device, &commandInfo, runtime->commandBuffers.data());
    if (result != VK_SUCCESS) {
        runtime->diagnostic = resultText("vkAllocateCommandBuffers", result);
        return false;
    }

    VkFenceCreateInfo fenceInfo{};
    fenceInfo.sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO;
    fenceInfo.flags = VK_FENCE_CREATE_SIGNALED_BIT;
    for (VkFence& fence : runtime->fences) {
        result = vkCreateFence(runtime->device, &fenceInfo, nullptr, &fence);
        if (result != VK_SUCCESS) {
            runtime->diagnostic = resultText("vkCreateFence", result);
            return false;
        }
    }

    if (!createSmokeBuffer(runtime) || !createSmokePipeline(runtime) || !runSmokeDispatch(runtime)) {
        return false;
    }

    uint64_t deviceLocalBytes = 0;
    uint64_t hostVisibleBytes = 0;
    for (uint32_t i = 0; i < runtime->memoryProperties.memoryTypeCount; ++i) {
        const VkMemoryPropertyFlags flags = runtime->memoryProperties.memoryTypes[i].propertyFlags;
        for (uint32_t heap = 0; heap < runtime->memoryProperties.memoryHeapCount; ++heap) {
            if ((runtime->memoryProperties.memoryTypes[i].heapIndex == heap) &&
                (flags & VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT)) {
                deviceLocalBytes = std::max<uint64_t>(deviceLocalBytes,
                    runtime->memoryProperties.memoryHeaps[heap].size);
            }
            if ((runtime->memoryProperties.memoryTypes[i].heapIndex == heap) &&
                (flags & VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT)) {
                hostVisibleBytes = std::max<uint64_t>(hostVisibleBytes,
                    runtime->memoryProperties.memoryHeaps[heap].size);
            }
        }
    }

    const auto& p = runtime->properties;
    std::ostringstream out;
    out << "READY | " << p.deviceName
        << " | Vulkan " << VK_VERSION_MAJOR(p.apiVersion) << "."
        << VK_VERSION_MINOR(p.apiVersion) << "." << VK_VERSION_PATCH(p.apiVersion)
        << " | vendor=0x" << std::hex << p.vendorID
        << " device=0x" << p.deviceID << std::dec
        << " | computeQueueFamily=" << runtime->computeQueueFamily
        << " | framesInFlight=" << kFramesInFlight
        << " | maxComputeInvocations=" << p.limits.maxComputeWorkGroupInvocations
        << " | maxWorkGroupSize=" << p.limits.maxComputeWorkGroupSize[0] << "x"
        << p.limits.maxComputeWorkGroupSize[1] << "x" << p.limits.maxComputeWorkGroupSize[2]
        << " | maxStorageBufferRange=" << p.limits.maxStorageBufferRange
        << " | maxComputeSharedMemory=" << p.limits.maxComputeSharedMemorySize
        << " | deviceLocalHeapMaxMiB=" << (deviceLocalBytes / (1024 * 1024))
        << " | hostVisibleHeapMaxMiB=" << (hostVisibleBytes / (1024 * 1024))
        << " | commandPool=ready | commandBuffers=" << runtime->commandBuffers.size()
        << " | fences=ready | computeSmoke=PASS";
    runtime->diagnostic = out.str();
    return true;
}

std::string ensureRuntime() {
    std::lock_guard<std::mutex> lock(gRuntimeMutex);
    if (gRuntime) return gRuntime->diagnostic;

    std::unique_ptr<VulkanRuntime> candidate(new (std::nothrow) VulkanRuntime());
    if (!candidate) return "Vulkan runtime allocation failed";
    if (!initializeRuntime(candidate.get())) {
        const std::string failure = candidate->diagnostic;
        // The partially initialized runtime is destroyed here; Vulkan handles
        // are released by its destructor, so a later call may retry cleanly.
        return failure;
    }
    gRuntime = std::move(candidate);
    return gRuntime->diagnostic;
}

}  // namespace

extern "C" JNIEXPORT jboolean JNICALL
Java_ru_dronegcs_ai_preprocess_VulkanComputeBackend_nativeSupportsCompute(JNIEnv*, jobject) {
    return ensureRuntime().rfind("READY | ", 0) == 0 ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jstring JNICALL
Java_ru_dronegcs_ai_preprocess_VulkanComputeBackend_nativeInitialize(JNIEnv* env, jobject) {
    const std::string diagnostic = ensureRuntime();
    return env->NewStringUTF(diagnostic.c_str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_ru_dronegcs_ai_preprocess_VulkanComputeBackend_nativeDeviceInfo(JNIEnv* env, jobject) {
    const std::string diagnostic = ensureRuntime();
    return env->NewStringUTF(diagnostic.c_str());
}

extern "C" JNIEXPORT void JNICALL
Java_ru_dronegcs_ai_preprocess_VulkanComputeBackend_nativeShutdown(JNIEnv*, jobject) {
    std::lock_guard<std::mutex> lock(gRuntimeMutex);
    gRuntime.reset();
}
