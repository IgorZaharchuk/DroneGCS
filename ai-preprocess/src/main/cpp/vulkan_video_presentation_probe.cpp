#ifndef VK_USE_PLATFORM_ANDROID_KHR
#define VK_USE_PLATFORM_ANDROID_KHR
#endif
#include <jni.h>
#include <android/native_window.h>
#include <android/native_window_jni.h>
#include <vulkan/vulkan.h>

#include <algorithm>
#include <cstdint>
#include <string>
#include <vector>

namespace {

struct PresentationProbe {
    VkInstance instance = VK_NULL_HANDLE;
    VkSurfaceKHR surface = VK_NULL_HANDLE;
    VkDevice device = VK_NULL_HANDLE;
    VkSwapchainKHR swapchain = VK_NULL_HANDLE;
    ANativeWindow* window = nullptr;

    ~PresentationProbe() {
        if (device != VK_NULL_HANDLE) {
            vkDeviceWaitIdle(device);
            if (swapchain != VK_NULL_HANDLE) vkDestroySwapchainKHR(device, swapchain, nullptr);
            vkDestroyDevice(device, nullptr);
        }
        if (surface != VK_NULL_HANDLE && instance != VK_NULL_HANDLE) {
            vkDestroySurfaceKHR(instance, surface, nullptr);
        }
        if (instance != VK_NULL_HANDLE) vkDestroyInstance(instance, nullptr);
        if (window != nullptr) ANativeWindow_release(window);
    }
};

bool hasInstanceExtension(const char* name) {
    uint32_t count = 0;
    if (vkEnumerateInstanceExtensionProperties(nullptr, &count, nullptr) != VK_SUCCESS) return false;
    std::vector<VkExtensionProperties> extensions(count);
    if (vkEnumerateInstanceExtensionProperties(nullptr, &count, extensions.data()) != VK_SUCCESS) return false;
    for (const auto& extension : extensions) {
        if (std::string(extension.extensionName) == name) return true;
    }
    return false;
}

bool hasDeviceExtension(VkPhysicalDevice physicalDevice, const char* name) {
    uint32_t count = 0;
    if (vkEnumerateDeviceExtensionProperties(physicalDevice, nullptr, &count, nullptr) != VK_SUCCESS) return false;
    std::vector<VkExtensionProperties> extensions(count);
    if (vkEnumerateDeviceExtensionProperties(physicalDevice, nullptr, &count, extensions.data()) != VK_SUCCESS) return false;
    for (const auto& extension : extensions) {
        if (std::string(extension.extensionName) == name) return true;
    }
    return false;
}

std::string vkError(const char* operation, VkResult result) {
    return std::string(operation) + " failed: VkResult=" +
        std::to_string(static_cast<int>(result));
}

bool chooseCompositeAlpha(VkCompositeAlphaFlagsKHR supported, VkCompositeAlphaFlagBitsKHR* selected) {
    const VkCompositeAlphaFlagBitsKHR candidates[] = {
        VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR,
        VK_COMPOSITE_ALPHA_PRE_MULTIPLIED_BIT_KHR,
        VK_COMPOSITE_ALPHA_POST_MULTIPLIED_BIT_KHR,
        VK_COMPOSITE_ALPHA_INHERIT_BIT_KHR,
    };
    for (VkCompositeAlphaFlagBitsKHR candidate : candidates) {
        if ((supported & candidate) != 0) {
            *selected = candidate;
            return true;
        }
    }
    return false;
}

std::string qualify(ANativeWindow* window) {
    PresentationProbe probe;
    probe.window = window;

    if (!hasInstanceExtension(VK_KHR_SURFACE_EXTENSION_NAME) ||
        !hasInstanceExtension(VK_KHR_ANDROID_SURFACE_EXTENSION_NAME)) {
        return "UNSUPPORTED | Android Vulkan surface extensions unavailable";
    }

    const char* instanceExtensions[] = {
        VK_KHR_SURFACE_EXTENSION_NAME,
        VK_KHR_ANDROID_SURFACE_EXTENSION_NAME,
    };
    VkApplicationInfo appInfo{};
    appInfo.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO;
    appInfo.pApplicationName = "DroneGCS Vulkan presentation qualification";
    appInfo.applicationVersion = 1;
    appInfo.pEngineName = "DroneGCS";
    appInfo.engineVersion = 1;
    appInfo.apiVersion = VK_API_VERSION_1_0;

    VkInstanceCreateInfo instanceInfo{};
    instanceInfo.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
    instanceInfo.pApplicationInfo = &appInfo;
    instanceInfo.enabledExtensionCount = 2;
    instanceInfo.ppEnabledExtensionNames = instanceExtensions;
    VkResult result = vkCreateInstance(&instanceInfo, nullptr, &probe.instance);
    if (result != VK_SUCCESS) return vkError("vkCreateInstance", result);

    VkAndroidSurfaceCreateInfoKHR surfaceInfo{};
    surfaceInfo.sType = VK_STRUCTURE_TYPE_ANDROID_SURFACE_CREATE_INFO_KHR;
    surfaceInfo.window = window;
    result = vkCreateAndroidSurfaceKHR(probe.instance, &surfaceInfo, nullptr, &probe.surface);
    if (result != VK_SUCCESS) return vkError("vkCreateAndroidSurfaceKHR", result);

    uint32_t physicalCount = 0;
    result = vkEnumeratePhysicalDevices(probe.instance, &physicalCount, nullptr);
    if (result != VK_SUCCESS || physicalCount == 0) {
        return result == VK_SUCCESS ? "UNSUPPORTED | No Vulkan physical device" :
            vkError("vkEnumeratePhysicalDevices", result);
    }
    std::vector<VkPhysicalDevice> physicalDevices(physicalCount);
    result = vkEnumeratePhysicalDevices(probe.instance, &physicalCount, physicalDevices.data());
    if (result != VK_SUCCESS) return vkError("vkEnumeratePhysicalDevices", result);

    VkPhysicalDevice selectedDevice = VK_NULL_HANDLE;
    uint32_t selectedQueueFamily = UINT32_MAX;
    VkPhysicalDeviceProperties selectedProperties{};

    for (VkPhysicalDevice candidate : physicalDevices) {
        if (!hasDeviceExtension(candidate, VK_KHR_SWAPCHAIN_EXTENSION_NAME)) continue;
        uint32_t queueCount = 0;
        vkGetPhysicalDeviceQueueFamilyProperties(candidate, &queueCount, nullptr);
        std::vector<VkQueueFamilyProperties> queues(queueCount);
        if (queueCount == 0) continue;
        vkGetPhysicalDeviceQueueFamilyProperties(candidate, &queueCount, queues.data());
        for (uint32_t index = 0; index < queueCount; ++index) {
            if (queues[index].queueCount == 0 ||
                (queues[index].queueFlags & VK_QUEUE_GRAPHICS_BIT) == 0) continue;
            VkBool32 presentSupported = VK_FALSE;
            result = vkGetPhysicalDeviceSurfaceSupportKHR(candidate, index, probe.surface, &presentSupported);
            if (result == VK_SUCCESS && presentSupported == VK_TRUE) {
                selectedDevice = candidate;
                selectedQueueFamily = index;
                vkGetPhysicalDeviceProperties(candidate, &selectedProperties);
                break;
            }
        }
        if (selectedDevice != VK_NULL_HANDLE) break;
    }

    if (selectedDevice == VK_NULL_HANDLE) {
        return "UNSUPPORTED | No graphics queue with Android surface present support and VK_KHR_swapchain";
    }

    const float priority = 1.0f;
    VkDeviceQueueCreateInfo queueInfo{};
    queueInfo.sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO;
    queueInfo.queueFamilyIndex = selectedQueueFamily;
    queueInfo.queueCount = 1;
    queueInfo.pQueuePriorities = &priority;
    const char* deviceExtensions[] = {VK_KHR_SWAPCHAIN_EXTENSION_NAME};
    VkDeviceCreateInfo deviceInfo{};
    deviceInfo.sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO;
    deviceInfo.queueCreateInfoCount = 1;
    deviceInfo.pQueueCreateInfos = &queueInfo;
    deviceInfo.enabledExtensionCount = 1;
    deviceInfo.ppEnabledExtensionNames = deviceExtensions;
    result = vkCreateDevice(selectedDevice, &deviceInfo, nullptr, &probe.device);
    if (result != VK_SUCCESS) return vkError("vkCreateDevice(presentation)", result);

    VkSurfaceCapabilitiesKHR capabilities{};
    result = vkGetPhysicalDeviceSurfaceCapabilitiesKHR(selectedDevice, probe.surface, &capabilities);
    if (result != VK_SUCCESS) return vkError("vkGetPhysicalDeviceSurfaceCapabilitiesKHR", result);

    uint32_t formatCount = 0;
    result = vkGetPhysicalDeviceSurfaceFormatsKHR(selectedDevice, probe.surface, &formatCount, nullptr);
    if (result != VK_SUCCESS || formatCount == 0) {
        return result == VK_SUCCESS ? "UNSUPPORTED | Android surface has no formats" :
            vkError("vkGetPhysicalDeviceSurfaceFormatsKHR", result);
    }
    std::vector<VkSurfaceFormatKHR> formats(formatCount);
    result = vkGetPhysicalDeviceSurfaceFormatsKHR(selectedDevice, probe.surface, &formatCount, formats.data());
    if (result != VK_SUCCESS) return vkError("vkGetPhysicalDeviceSurfaceFormatsKHR", result);

    VkSurfaceFormatKHR selectedFormat = formats.front();
    if (selectedFormat.format == VK_FORMAT_UNDEFINED) {
        selectedFormat.format = VK_FORMAT_R8G8B8A8_UNORM;
    }
    for (const auto& format : formats) {
        if (format.format == VK_FORMAT_R8G8B8A8_UNORM ||
            format.format == VK_FORMAT_B8G8R8A8_UNORM) {
            selectedFormat = format;
            break;
        }
    }

    uint32_t presentModeCount = 0;
    result = vkGetPhysicalDeviceSurfacePresentModesKHR(selectedDevice, probe.surface, &presentModeCount, nullptr);
    if (result != VK_SUCCESS || presentModeCount == 0) {
        return result == VK_SUCCESS ? "UNSUPPORTED | Android surface has no present modes" :
            vkError("vkGetPhysicalDeviceSurfacePresentModesKHR", result);
    }
    std::vector<VkPresentModeKHR> presentModes(presentModeCount);
    result = vkGetPhysicalDeviceSurfacePresentModesKHR(selectedDevice, probe.surface, &presentModeCount, presentModes.data());
    if (result != VK_SUCCESS) return vkError("vkGetPhysicalDeviceSurfacePresentModesKHR", result);

    const bool fifoSupported = std::find(
        presentModes.begin(), presentModes.end(), VK_PRESENT_MODE_FIFO_KHR) != presentModes.end();
    if (!fifoSupported) return "UNSUPPORTED | FIFO present mode is unavailable";
    VkPresentModeKHR presentMode = VK_PRESENT_MODE_FIFO_KHR;
    VkExtent2D extent = capabilities.currentExtent;
    if (extent.width == UINT32_MAX || extent.height == UINT32_MAX) {
        const int32_t width = ANativeWindow_getWidth(window);
        const int32_t height = ANativeWindow_getHeight(window);
        if (width <= 0 || height <= 0) return "RETRY | Android surface has zero size";
        extent.width = std::clamp(static_cast<uint32_t>(width),
            capabilities.minImageExtent.width, capabilities.maxImageExtent.width);
        extent.height = std::clamp(static_cast<uint32_t>(height),
            capabilities.minImageExtent.height, capabilities.maxImageExtent.height);
    }
    if (extent.width == 0 || extent.height == 0) return "RETRY | Android surface extent is zero";

    VkCompositeAlphaFlagBitsKHR compositeAlpha{};
    if (!chooseCompositeAlpha(capabilities.supportedCompositeAlpha, &compositeAlpha)) {
        return "UNSUPPORTED | No supported composite alpha mode";
    }
    if ((capabilities.supportedUsageFlags & VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT) == 0) {
        return "UNSUPPORTED | Swapchain images cannot be color attachments";
    }

    uint32_t imageCount = capabilities.minImageCount + 1;
    if (capabilities.maxImageCount > 0) imageCount = std::min(imageCount, capabilities.maxImageCount);
    VkSwapchainCreateInfoKHR swapchainInfo{};
    swapchainInfo.sType = VK_STRUCTURE_TYPE_SWAPCHAIN_CREATE_INFO_KHR;
    swapchainInfo.surface = probe.surface;
    swapchainInfo.minImageCount = imageCount;
    swapchainInfo.imageFormat = selectedFormat.format;
    swapchainInfo.imageColorSpace = selectedFormat.colorSpace;
    swapchainInfo.imageExtent = extent;
    swapchainInfo.imageArrayLayers = 1;
    swapchainInfo.imageUsage = VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT;
    swapchainInfo.imageSharingMode = VK_SHARING_MODE_EXCLUSIVE;
    swapchainInfo.preTransform = capabilities.currentTransform;
    swapchainInfo.compositeAlpha = compositeAlpha;
    swapchainInfo.presentMode = presentMode;
    swapchainInfo.clipped = VK_TRUE;
    result = vkCreateSwapchainKHR(probe.device, &swapchainInfo, nullptr, &probe.swapchain);
    if (result != VK_SUCCESS) return vkError("vkCreateSwapchainKHR", result);

    return std::string("READY | Android Vulkan surface + swapchain created | device=") +
        selectedProperties.deviceName + " | extent=" + std::to_string(extent.width) + "x" +
        std::to_string(extent.height) + " | format=" +
        std::to_string(static_cast<int>(selectedFormat.format)) +
        " | present=FIFO | swapchainImages=" + std::to_string(imageCount);
}

}  // namespace

extern "C" JNIEXPORT jstring JNICALL
Java_ru_dronegcs_ai_preprocess_VulkanPresentationProbe_nativeQualifySurface(
    JNIEnv* env, jobject, jobject surface) {
    if (surface == nullptr) return env->NewStringUTF("INVALID | Surface is null");
    ANativeWindow* window = ANativeWindow_fromSurface(env, surface);
    if (window == nullptr) return env->NewStringUTF("INVALID | ANativeWindow_fromSurface failed");
    const std::string result = qualify(window);
    return env->NewStringUTF(result.c_str());
}
