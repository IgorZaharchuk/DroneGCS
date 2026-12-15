#include <jni.h>
#include <vulkan/vulkan.h>

#include <cstdint>
#include <string>
#include <vector>

namespace {

struct VulkanDeviceInfo {
    VkPhysicalDevice device = VK_NULL_HANDLE;
    VkPhysicalDeviceProperties properties{};
    uint32_t computeQueueFamily = UINT32_MAX;
};

bool enumerateComputeDevice(VulkanDeviceInfo* selected, std::string* diagnostic) {
    if (!selected || !diagnostic) return false;

    VkApplicationInfo appInfo{};
    appInfo.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO;
    appInfo.pApplicationName = "DroneGCS";
    appInfo.applicationVersion = 1;
    appInfo.pEngineName = "DroneGCS AI preprocessing";
    appInfo.engineVersion = 1;
    appInfo.apiVersion = VK_API_VERSION_1_1;

    VkInstanceCreateInfo instanceInfo{};
    instanceInfo.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
    instanceInfo.pApplicationInfo = &appInfo;

    VkInstance instance = VK_NULL_HANDLE;
    VkResult result = vkCreateInstance(&instanceInfo, nullptr, &instance);
    if (result != VK_SUCCESS) {
        *diagnostic = "vkCreateInstance failed: " + std::to_string(static_cast<int>(result));
        return false;
    }

    uint32_t physicalCount = 0;
    result = vkEnumeratePhysicalDevices(instance, &physicalCount, nullptr);
    if (result != VK_SUCCESS || physicalCount == 0) {
        *diagnostic = result == VK_SUCCESS ? "No Vulkan physical devices" :
            "vkEnumeratePhysicalDevices failed: " + std::to_string(static_cast<int>(result));
        vkDestroyInstance(instance, nullptr);
        return false;
    }

    std::vector<VkPhysicalDevice> devices(physicalCount);
    result = vkEnumeratePhysicalDevices(instance, &physicalCount, devices.data());
    if (result != VK_SUCCESS) {
        *diagnostic = "Physical-device enumeration failed: " + std::to_string(static_cast<int>(result));
        vkDestroyInstance(instance, nullptr);
        return false;
    }

    bool found = false;
    for (VkPhysicalDevice device : devices) {
        VkPhysicalDeviceProperties properties{};
        vkGetPhysicalDeviceProperties(device, &properties);

        uint32_t queueCount = 0;
        vkGetPhysicalDeviceQueueFamilyProperties(device, &queueCount, nullptr);
        if (queueCount == 0) continue;

        std::vector<VkQueueFamilyProperties> queues(queueCount);
        vkGetPhysicalDeviceQueueFamilyProperties(device, &queueCount, queues.data());
        for (uint32_t index = 0; index < queueCount; ++index) {
            const VkQueueFlags flags = queues[index].queueFlags;
            if ((flags & VK_QUEUE_COMPUTE_BIT) == 0 || queues[index].queueCount == 0) continue;

            selected->device = device;
            selected->properties = properties;
            selected->computeQueueFamily = index;
            found = true;
            break;
        }
        if (found) break;
    }

    if (found) {
        const auto& p = selected->properties;
        *diagnostic = std::string(p.deviceName) +
            " | Vulkan " + std::to_string(VK_VERSION_MAJOR(p.apiVersion)) + "." +
            std::to_string(VK_VERSION_MINOR(p.apiVersion)) + "." +
            std::to_string(VK_VERSION_PATCH(p.apiVersion)) +
            " | computeQueueFamily=" + std::to_string(selected->computeQueueFamily) +
            " | maxComputeInvocations=" +
            std::to_string(p.limits.maxComputeWorkGroupInvocations) +
            " | maxComputeSharedMemory=" +
            std::to_string(p.limits.maxComputeSharedMemorySize);
    } else {
        *diagnostic = "Vulkan is present, but no compute-capable queue family was found";
    }

    vkDestroyInstance(instance, nullptr);
    return found;
}

}  // namespace

extern "C" JNIEXPORT jboolean JNICALL
Java_ru_dronegcs_ai_preprocess_VulkanComputeBackend_nativeSupportsCompute(JNIEnv*, jobject) {
    VulkanDeviceInfo info;
    std::string diagnostic;
    return enumerateComputeDevice(&info, &diagnostic) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jstring JNICALL
Java_ru_dronegcs_ai_preprocess_VulkanComputeBackend_nativeDeviceInfo(JNIEnv* env, jobject) {
    VulkanDeviceInfo info;
    std::string diagnostic;
    enumerateComputeDevice(&info, &diagnostic);
    return env->NewStringUTF(diagnostic.c_str());
}
