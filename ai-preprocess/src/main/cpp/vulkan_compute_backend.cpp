#include <jni.h>
#include <vulkan/vulkan.h>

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
    std::string diagnostic;

    ~VulkanRuntime() {
        if (device != VK_NULL_HANDLE) {
            vkDeviceWaitIdle(device);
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
        << " | fences=ready";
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
