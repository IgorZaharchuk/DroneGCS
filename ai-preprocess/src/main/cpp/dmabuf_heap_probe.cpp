#include <jni.h>
#include <vulkan/vulkan.h>
#include <cerrno>
#include <cstdint>
#include <cstring>
#include <string>
#include <vector>
#include <fcntl.h>
#include <sys/ioctl.h>
#include <sys/stat.h>
#include <unistd.h>

namespace {
constexpr uint64_t kInputBytes = 11059200ULL;
constexpr uint64_t kInputAlignment = 64ULL;
struct DmaHeapAllocationData { uint64_t len; uint32_t fd; uint32_t fd_flags; uint64_t heap_flags; };
#ifndef DMA_HEAP_IOC_MAGIC
#define DMA_HEAP_IOC_MAGIC 'H'
#endif
#ifndef DMA_HEAP_IOCTL_ALLOC
#define DMA_HEAP_IOCTL_ALLOC _IOWR(DMA_HEAP_IOC_MAGIC, 0, DmaHeapAllocationData)
#endif
std::string errnoText(const char* operation) { return std::string(operation) + " errno=" + std::to_string(errno); }
std::string vkFailure(const char* operation, VkResult result) { return std::string(operation) + " VkResult=" + std::to_string(static_cast<int>(result)); }

std::string runDmaBufHeapVulkanProbe() {
    int heapFd = open("/dev/dma_heap/system", O_RDWR | O_CLOEXEC);
    const char* openMode = "rw";
    if (heapFd < 0) { heapFd = open("/dev/dma_heap/system", O_RDONLY | O_CLOEXEC); openMode = "ro"; }
    if (heapFd < 0) return "UNSUPPORTED | cannot open /dev/dma_heap/system; " + errnoText("open");

    DmaHeapAllocationData allocation{};
    allocation.len = kInputBytes;
    allocation.fd_flags = O_RDWR | O_CLOEXEC;
    if (ioctl(heapFd, DMA_HEAP_IOCTL_ALLOC, &allocation) != 0) {
        const std::string error = errnoText("DMA_HEAP_IOCTL_ALLOC");
        close(heapFd);
        return "UNSUPPORTED | system heap allocation denied; openMode=" + std::string(openMode) + "; " + error;
    }
    close(heapFd);
    const int dmaBufFd = static_cast<int>(allocation.fd);
    struct stat dmaBufStat{};
    if (fstat(dmaBufFd, &dmaBufStat) != 0) {
        const std::string error = errnoText("fstat(dma-buf)");
        close(dmaBufFd);
        return "FAIL | " + error;
    }

    VkInstance instance = VK_NULL_HANDLE;
    VkDevice device = VK_NULL_HANDLE;
    VkBuffer buffer = VK_NULL_HANDLE;
    VkDeviceMemory memory = VK_NULL_HANDLE;
    VkCommandPool commandPool = VK_NULL_HANDLE;
    VkFence fence = VK_NULL_HANDLE;
    int importFd = -1;
    auto cleanup = [&]() {
        if (device) {
            if (fence) vkDestroyFence(device, fence, nullptr);
            if (commandPool) vkDestroyCommandPool(device, commandPool, nullptr);
            if (buffer) vkDestroyBuffer(device, buffer, nullptr);
            if (memory) vkFreeMemory(device, memory, nullptr);
            vkDestroyDevice(device, nullptr);
        }
        if (importFd >= 0) close(importFd);
        close(dmaBufFd);
        if (instance) vkDestroyInstance(instance, nullptr);
    };

    VkApplicationInfo app{VK_STRUCTURE_TYPE_APPLICATION_INFO};
    app.pApplicationName = "DroneGCS DMA-BUF import qualification";
    app.apiVersion = VK_API_VERSION_1_1;
    VkInstanceCreateInfo instanceInfo{VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO};
    instanceInfo.pApplicationInfo = &app;
    VkResult result = vkCreateInstance(&instanceInfo, nullptr, &instance);
    if (result != VK_SUCCESS) { cleanup(); return "UNSUPPORTED | " + vkFailure("vkCreateInstance", result); }

    uint32_t physicalCount = 0;
    result = vkEnumeratePhysicalDevices(instance, &physicalCount, nullptr);
    if (result != VK_SUCCESS || physicalCount == 0) { cleanup(); return "UNSUPPORTED | no Vulkan physical device"; }
    std::vector<VkPhysicalDevice> physicals(physicalCount);
    result = vkEnumeratePhysicalDevices(instance, &physicalCount, physicals.data());
    if (result != VK_SUCCESS) { cleanup(); return "FAIL | " + vkFailure("vkEnumeratePhysicalDevices", result); }

    VkPhysicalDevice physical = VK_NULL_HANDLE;
    VkPhysicalDeviceProperties physicalProperties{};
    uint32_t computeFamily = UINT32_MAX;
    for (VkPhysicalDevice candidate : physicals) {
        VkPhysicalDeviceProperties properties{};
        vkGetPhysicalDeviceProperties(candidate, &properties);
        uint32_t queueCount = 0;
        vkGetPhysicalDeviceQueueFamilyProperties(candidate, &queueCount, nullptr);
        std::vector<VkQueueFamilyProperties> queues(queueCount);
        vkGetPhysicalDeviceQueueFamilyProperties(candidate, &queueCount, queues.data());
        for (uint32_t i = 0; i < queueCount; ++i) {
            if (queues[i].queueCount && (queues[i].queueFlags & VK_QUEUE_COMPUTE_BIT)) {
                physical = candidate; physicalProperties = properties; computeFamily = i; break;
            }
        }
        if (physical) break;
    }
    if (!physical) { cleanup(); return "UNSUPPORTED | no Vulkan compute queue"; }

#if defined(VK_EXT_external_memory_dma_buf) && defined(VK_KHR_external_memory_fd)
    uint32_t extensionCount = 0;
    result = vkEnumerateDeviceExtensionProperties(physical, nullptr, &extensionCount, nullptr);
    if (result != VK_SUCCESS) { cleanup(); return "FAIL | " + vkFailure("vkEnumerateDeviceExtensionProperties", result); }
    std::vector<VkExtensionProperties> extensions(extensionCount);
    result = vkEnumerateDeviceExtensionProperties(physical, nullptr, &extensionCount, extensions.data());
    if (result != VK_SUCCESS) { cleanup(); return "FAIL | " + vkFailure("enumerate Vulkan extension names", result); }
    bool hasDmaBuf = false, hasExternalFd = false;
    for (const auto& extension : extensions) {
        hasDmaBuf |= std::strcmp(extension.extensionName, VK_EXT_EXTERNAL_MEMORY_DMA_BUF_EXTENSION_NAME) == 0;
        hasExternalFd |= std::strcmp(extension.extensionName, VK_KHR_EXTERNAL_MEMORY_FD_EXTENSION_NAME) == 0;
    }
    if (!hasDmaBuf || !hasExternalFd) {
        cleanup();
        return "UNSUPPORTED | device=" + std::string(physicalProperties.deviceName) +
            "; VK_EXT_external_memory_dma_buf=" + (hasDmaBuf ? "yes" : "no") +
            "; VK_KHR_external_memory_fd=" + (hasExternalFd ? "yes" : "no") +
            "; heapAllocation=yes; allocationBytes=" + std::to_string(kInputBytes) +
            "; fdSize=" + std::to_string(static_cast<int64_t>(dmaBufStat.st_size)) +
            "; note=DMA-BUF heap allocation works, but Vulkan DMA-BUF import extension is unavailable";
    }

    VkPhysicalDeviceExternalBufferInfo externalInfo{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_EXTERNAL_BUFFER_INFO};
    externalInfo.usage = VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT;
    externalInfo.handleType = VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT;
    VkExternalBufferProperties externalProperties{VK_STRUCTURE_TYPE_EXTERNAL_BUFFER_PROPERTIES};
    vkGetPhysicalDeviceExternalBufferProperties(physical, &externalInfo, &externalProperties);
    const VkExternalMemoryProperties externalMemory = externalProperties.externalMemoryProperties;
    if ((externalMemory.externalMemoryFeatures & VK_EXTERNAL_MEMORY_FEATURE_IMPORTABLE_BIT) == 0) {
        cleanup(); return "UNSUPPORTED | Vulkan reports DMA-BUF handle not importable; device=" + std::string(physicalProperties.deviceName);
    }

    const float priority = 1.0f;
    VkDeviceQueueCreateInfo queueInfo{VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO};
    queueInfo.queueFamilyIndex = computeFamily; queueInfo.queueCount = 1; queueInfo.pQueuePriorities = &priority;
    const char* enabledExtensions[] = {VK_KHR_EXTERNAL_MEMORY_FD_EXTENSION_NAME, VK_EXT_EXTERNAL_MEMORY_DMA_BUF_EXTENSION_NAME};
    VkDeviceCreateInfo deviceInfo{VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO};
    deviceInfo.queueCreateInfoCount = 1; deviceInfo.pQueueCreateInfos = &queueInfo;
    deviceInfo.enabledExtensionCount = 2; deviceInfo.ppEnabledExtensionNames = enabledExtensions;
    result = vkCreateDevice(physical, &deviceInfo, nullptr, &device);
    if (result != VK_SUCCESS) { cleanup(); return "UNSUPPORTED | " + vkFailure("vkCreateDevice with DMA-BUF extensions", result); }

    VkExternalMemoryBufferCreateInfo externalCreate{VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_BUFFER_CREATE_INFO};
    externalCreate.handleTypes = VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT;
    VkBufferCreateInfo bufferInfo{VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO};
    bufferInfo.pNext = &externalCreate; bufferInfo.size = kInputBytes;
    bufferInfo.usage = VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT;
    bufferInfo.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
    result = vkCreateBuffer(device, &bufferInfo, nullptr, &buffer);
    if (result != VK_SUCCESS) { cleanup(); return "UNSUPPORTED | " + vkFailure("vkCreateBuffer external DMA-BUF", result); }

    VkMemoryRequirements requirements{};
    vkGetBufferMemoryRequirements(device, buffer, &requirements);
    if (requirements.size > kInputBytes || (requirements.alignment > kInputAlignment && (kInputBytes % requirements.alignment) != 0)) {
        cleanup();
        return "UNSUPPORTED | Vulkan buffer requirements exceed heap allocation; reqSize=" + std::to_string(requirements.size) +
            "; reqAlignment=" + std::to_string(requirements.alignment) + "; allocationBytes=" + std::to_string(kInputBytes);
    }

    auto getFdProperties = reinterpret_cast<PFN_vkGetMemoryFdPropertiesKHR>(vkGetDeviceProcAddr(device, "vkGetMemoryFdPropertiesKHR"));
    if (!getFdProperties) { cleanup(); return "UNSUPPORTED | vkGetMemoryFdPropertiesKHR unavailable"; }
    VkMemoryFdPropertiesKHR fdProperties{VK_STRUCTURE_TYPE_MEMORY_FD_PROPERTIES_KHR};
    result = getFdProperties(device, VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT, dmaBufFd, &fdProperties);
    if (result != VK_SUCCESS) { cleanup(); return "UNSUPPORTED | " + vkFailure("vkGetMemoryFdPropertiesKHR(DMA_BUF)", result); }

    const uint32_t compatibleBits = requirements.memoryTypeBits & fdProperties.memoryTypeBits;
    VkPhysicalDeviceMemoryProperties memoryProperties{};
    vkGetPhysicalDeviceMemoryProperties(physical, &memoryProperties);
    uint32_t memoryType = UINT32_MAX;
    for (uint32_t i = 0; i < memoryProperties.memoryTypeCount; ++i) if (compatibleBits & (1u << i)) { memoryType = i; break; }
    if (memoryType == UINT32_MAX) {
        cleanup();
        return "UNSUPPORTED | DMA-BUF FD has no Vulkan-compatible memory type; reqBits=" +
            std::to_string(requirements.memoryTypeBits) + "; fdBits=" + std::to_string(fdProperties.memoryTypeBits);
    }

    importFd = dup(dmaBufFd);
    if (importFd < 0) { cleanup(); return "FAIL | " + errnoText("dup(dma-buf fd)"); }
    VkImportMemoryFdInfoKHR importInfo{VK_STRUCTURE_TYPE_IMPORT_MEMORY_FD_INFO_KHR};
    importInfo.handleType = VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT; importInfo.fd = importFd;
    VkMemoryDedicatedAllocateInfo dedicatedInfo{VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO};
    dedicatedInfo.buffer = buffer;
    if (externalMemory.externalMemoryFeatures & VK_EXTERNAL_MEMORY_FEATURE_DEDICATED_ONLY_BIT) importInfo.pNext = &dedicatedInfo;
    VkMemoryAllocateInfo memoryInfo{VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO};
    memoryInfo.pNext = &importInfo; memoryInfo.allocationSize = requirements.size; memoryInfo.memoryTypeIndex = memoryType;
    result = vkAllocateMemory(device, &memoryInfo, nullptr, &memory);
    if (result != VK_SUCCESS) { cleanup(); return "UNSUPPORTED | " + vkFailure("vkAllocateMemory(DMA_BUF import)", result); }
    importFd = -1;
    result = vkBindBufferMemory(device, buffer, memory, 0);
    if (result != VK_SUCCESS) { cleanup(); return "UNSUPPORTED | " + vkFailure("vkBindBufferMemory(DMA_BUF)", result); }

    VkCommandPoolCreateInfo poolInfo{VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO};
    poolInfo.queueFamilyIndex = computeFamily;
    result = vkCreateCommandPool(device, &poolInfo, nullptr, &commandPool);
    if (result != VK_SUCCESS) { cleanup(); return "FAIL | " + vkFailure("vkCreateCommandPool", result); }
    VkCommandBuffer command = VK_NULL_HANDLE;
    VkCommandBufferAllocateInfo commandInfo{VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO};
    commandInfo.commandPool = commandPool; commandInfo.level = VK_COMMAND_BUFFER_LEVEL_PRIMARY; commandInfo.commandBufferCount = 1;
    result = vkAllocateCommandBuffers(device, &commandInfo, &command);
    if (result != VK_SUCCESS) { cleanup(); return "FAIL | " + vkFailure("vkAllocateCommandBuffers", result); }
    VkCommandBufferBeginInfo beginInfo{VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
    beginInfo.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
    result = vkBeginCommandBuffer(command, &beginInfo);
    if (result != VK_SUCCESS) { cleanup(); return "FAIL | " + vkFailure("vkBeginCommandBuffer", result); }
    vkCmdFillBuffer(command, buffer, 0, kInputBytes, 0x3f800000u);
    result = vkEndCommandBuffer(command);
    if (result != VK_SUCCESS) { cleanup(); return "FAIL | " + vkFailure("vkEndCommandBuffer", result); }
    VkFenceCreateInfo fenceInfo{VK_STRUCTURE_TYPE_FENCE_CREATE_INFO};
    result = vkCreateFence(device, &fenceInfo, nullptr, &fence);
    if (result != VK_SUCCESS) { cleanup(); return "FAIL | " + vkFailure("vkCreateFence", result); }
    VkSubmitInfo submit{VK_STRUCTURE_TYPE_SUBMIT_INFO}; submit.commandBufferCount = 1; submit.pCommandBuffers = &command;
    VkQueue queue = VK_NULL_HANDLE; vkGetDeviceQueue(device, computeFamily, 0, &queue);
    result = vkQueueSubmit(queue, 1, &submit, fence);
    if (result == VK_SUCCESS) result = vkWaitForFences(device, 1, &fence, VK_TRUE, UINT64_MAX);
    if (result != VK_SUCCESS) { cleanup(); return "FAIL | " + vkFailure("Vulkan DMA-BUF GPU write/fence", result); }

    const std::string report = "PASS | heap=system; allocationBytes=" + std::to_string(kInputBytes) +
        "; requiredAlignment=" + std::to_string(kInputAlignment) +
        "; fdSize=" + std::to_string(static_cast<int64_t>(dmaBufStat.st_size)) +
        "; device=" + physicalProperties.deviceName + "; dmaBufFdImport=yes; compatibleMemoryType=" +
        std::to_string(memoryType) + "; gpuWrite=completed; note=Vulkan import and GPU write proven; Qualcomm Dispatch attachment and no-staging-copy remain untested";
    cleanup();
    return report;
#else
    cleanup();
    return "UNSUPPORTED | Vulkan headers do not expose VK_EXT_external_memory_dma_buf";
#endif
}
} // namespace

extern "C" JNIEXPORT jstring JNICALL
Java_ru_dronegcs_ai_preprocess_VulkanYuvPreprocessor_nativeDmaBufHeapVulkanInfo(JNIEnv* env, jobject) {
    const std::string result = runDmaBufHeapVulkanProbe();
    return env->NewStringUTF(result.c_str());
}
