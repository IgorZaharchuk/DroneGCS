#!/usr/bin/env python3
"""Guard the compute-only DroneGCS Vulkan queue and presentation-removal contract."""

from pathlib import Path
import sys

source = Path("ai-preprocess/src/main/cpp/vulkan_yuv_preprocessor.cpp").read_text(encoding="utf-8")
preprocessor_kt = Path("ai-preprocess/src/main/java/ru/dronegcs/ai/preprocess/VulkanYuvPreprocessor.kt").read_text(encoding="utf-8")
test_lab = Path("testlab/src/main/java/ru/dronegcs/CameraAiTestActivity.kt").read_text(encoding="utf-8")
test_lab_activity = Path("testlab/src/main/java/ru/dronegcs/testlab/TestLabActivity.kt").read_text(encoding="utf-8")
cmake = Path("ai-preprocess/src/main/cpp/CMakeLists.txt").read_text(encoding="utf-8")

required = {
    "QF0 exposes three contiguous queues for queue2": "familyProperties[0].queueCount<3",
    "QF0 must support compute": "(familyProperties[0].queueFlags&VK_QUEUE_COMPUTE_BIT)==0",
    "QF1 must support compute": "(familyProperties[1].queueFlags&VK_QUEUE_COMPUTE_BIT)",
    "QF1 must be compute-only": "!(familyProperties[1].queueFlags&VK_QUEUE_GRAPHICS_BIT)",
    "GMC uses QF0/queue2": "r->queueIndex=2u;",
    "YOLO uses QF1/queue0": "r->isolatedPreprocessQueueIndex=0u;",
    "device requests three contiguous QF0 queues and one QF1 queue": "std::vector<uint32_t> requestedCounts{3u,1u};",
    "QF0 queue1 is explicitly allocated but unused": "QF0_QUEUE0_1=ALLOCATED_UNUSED",
    "HIGH priority is resolved for QF0": "resolveGmcGlobalPriority(r->instance,r->physical,r->queueFamily,",
    "priority pNext is attached only to QF0": "requestedFamilies[i]==r->queueFamily && gmcPriorityPNext",
    "GMC queue handle is acquired at queue2": "vkGetDeviceQueue(r->device,r->queueFamily,r->queueIndex,&r->queue);",
    "YOLO queue handle is acquired at queue0": "vkGetDeviceQueue(r->device,r->isolatedPreprocessQueueFamily,r->isolatedPreprocessQueueIndex,&r->isolatedPreprocessQueue);",
    "prepared YOLO command pools belong to QF1": "slotPoolInfo.queueFamilyIndex=r->isolatedPreprocessQueueFamily;",
    "prepared buffers are shared across QF0 and QF1": "bi.sharingMode=VK_SHARING_MODE_CONCURRENT;",
    "GMC and YOLO have independent submit mutexes": "std::mutex gmcQueueSubmitMutex;",
    "queue submit mutex is selected by queue handle": "queueSubmitMutexFor(Runtime* r,VkQueue queue)",
    "GPU scheduling capability probe is implemented": "buildGpuSchedulingProbe",
    "GPU probe is callable on demand through JNI": "nativeGpuSchedulingProbe",
    "LPAC control is not falsely claimed through Vulkan": "lpacControl=not-exposed-by-vulkan-api",
    "ARM Mali scheduling extension is only probed": "VK_ARM_scheduling_controls",
    "Qualcomm queue performance hint is distinguished from partitioning": "VK_QCOM_queue_perf_hint",
    "probe does not claim physical partition assignment": "physicalPartitionAssignment=not-exposed-by-core-vulkan",
    "GPU overlap comparability is explicitly reported": "crossQueueTimestampsComparable",
    "GPU overlap measurement status is reported": "gmcYoloGpuOverlapMeasured",
    "GMC/YOLO queue topology is reported without Present": "queueFamilyIsolation=ACTIVE_YOLO_QF1_QUEUE0_GMC_QF0_QUEUE2;QF0_QUEUE0_1=ALLOCATED_UNUSED",
    "native trace explicitly reports Vulkan Present removal": "vulkanPresent=REMOVED",
}
missing = [label for label, token in required.items() if token not in source]

forbidden_native = {
    "Vulkan queue present call": "vkQueuePresentKHR",
    "Vulkan swapchain type": "VkSwapchainKHR",
    "Vulkan surface type": "VkSurfaceKHR",
    "Android native window": "ANativeWindow",
    "Vulkan present info": "VkPresentInfoKHR",
    "swapchain extension": "VK_KHR_SWAPCHAIN_EXTENSION_NAME",
    "Android surface extension": "VK_KHR_ANDROID_SURFACE_EXTENSION_NAME",
    "surface extension": "VK_KHR_SURFACE_EXTENSION_NAME",
    "presentation queue": "presentationQueue",
    "presentation swapchain": "presentationSwapchain",
    "presentation source buffer": "presentationSource",
    "presentation submit lock": "presentationQueueSubmitMutex",
    "presentation queue lock bundle": "QueueSubmitLocks",
}
present = [label for label, token in forbidden_native.items() if token in source]
forbidden_kotlin = {
    "Surface import": "android.view.Surface",
    "surface attach JNI": "nativeAttachPresentationSurface",
    "surface detach JNI": "nativeDetachPresentationSurface",
    "YUV Vulkan present API": "nativePresentYuv420Frame",
    "YUYV Vulkan present API": "nativePresentYuyvFrame",
    "clear-frame Vulkan present API": "nativePresentClearFrame",
}
present.extend(label for label, token in forbidden_kotlin.items() if token in preprocessor_kt)

forbidden_build = {
    "obsolete Vulkan presentation probe source": "vulkan_video_presentation_probe.cpp",
    "obsolete Vulkan presentation shader": "vulkan_video.vert",
    "obsolete Vulkan presentation fragment shader": "vulkan_video.frag",
    "unused standalone Vulkan compute smoke backend": "vulkan_compute_backend.cpp",
    "unused Vulkan smoke shader": "vulkan_smoke.comp",
    "obsolete smoke shader build variables": "VULKAN_SMOKE_",
}
present.extend(label for label, token in forbidden_build.items() if token in cmake)
for obsolete_path in (
    "ai-preprocess/src/main/java/ru/dronegcs/ai/preprocess/VulkanPresentationProbe.kt",
    "ai-preprocess/src/main/java/ru/dronegcs/ai/preprocess/VulkanComputeBackend.kt",
    "ai-preprocess/src/main/cpp/vulkan_video_presentation_probe.cpp",
    "ai-preprocess/src/main/cpp/vulkan_compute_backend.cpp",
    "ai-preprocess/src/main/cpp/shaders/vulkan_video.vert",
    "ai-preprocess/src/main/cpp/shaders/vulkan_video.frag",
    "ai-preprocess/src/main/cpp/shaders/vulkan_smoke.comp",
):
    if Path(obsolete_path).exists():
        present.append(f"obsolete source file still exists: {obsolete_path}")

test_lab_required = {
    "HWC SurfaceControl output remains in Test Lab": "SurfaceControlVideoOutput",
    "SurfaceControl recovery is implemented": "restoreSurfaceControlOutput",
}
missing.extend(label for label, token in test_lab_required.items() if token not in test_lab)
if "restorePresentationSurface" in test_lab:
    present.append("Vulkan presentation recovery remains in Test Lab")

test_lab_activity_required = {
    "GPU probe button is in Test Lab": "Снять GPU / KGSL / LPAC probe",
    "button invokes explicit probe action": "runGpuSchedulingProbe()",
    "probe result is persisted": "last_gpu_scheduling_probe",
    "queue topology trace action is wired": "runGpuQueueIsolationTrace()",
    "queue topology trace is persisted": "last_gpu_queue_isolation_trace",
    "trace records no Vulkan Present and unused QF0 queue1":
        "gmcRoute=qf0/queue2;yoloRoute=qf1/queue0;vulkanPresent=REMOVED;qf0Queue0_1=allocated_unused;gmcPriorityScope=qf0-family",
    "SurfaceControl diagnostic remains available": "runHwcSurfaceControlProbe()",
}
missing.extend(label for label, token in test_lab_activity_required.items() if token not in test_lab_activity)

root_core = Path("testlab/src/main/java/ru/dronegcs/testlab/RootCoreTelemetry.kt").read_text(encoding="utf-8")
root_probe = Path("testlab/src/main/java/ru/dronegcs/testlab/RootTelemetryProbe.java").read_text(encoding="utf-8")
missing.extend(label for label, token in {
    "KGSL clock statistics are sampled": "gpu_clock_stats",
    "GPU busy is sampled": "gpu_busy_percentage",
}.items() if token not in root_probe)
missing.extend(
    label for label, token in {
        "RootCore audit invokes the read-only audit method": 'activeProbe.invoke("audit"',
        "KGSL sysfs nodes are enumerated": 'addChildren(paths, "/sys/class/kgsl/kgsl-3d0"',
        "KGSL debugfs nodes are enumerated": 'addChildren(paths, "/sys/kernel/debug/kgsl"',
        "no kernel write tests are performed": "writeTestsPerformed",
    }.items() if token not in (root_core if "RootCore" in label else root_probe)
)

if missing or present:
    for label in missing:
        print(f"FAIL: missing invariant: {label}", file=sys.stderr)
    for label in present:
        print(f"FAIL: forbidden Vulkan presentation code remains: {label}", file=sys.stderr)
    raise SystemExit(1)

print("PASS: GMC=QF0/queue2; YOLO=QF1/queue0; QF0/queue1 allocated but unused")
print("PASS: Vulkan Present/swapchain and orphan smoke backends removed; Test Lab SurfaceControl diagnostics retained")
