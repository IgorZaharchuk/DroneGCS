#!/usr/bin/env python3
"""Guard the mandatory DroneGCS Vulkan compute-queue contract."""

from pathlib import Path
import sys

SOURCE = Path("ai-preprocess/src/main/cpp/vulkan_yuv_preprocessor.cpp")
source = SOURCE.read_text(encoding="utf-8")

required = {
    "queue family 0 is mandatory": "r->queueFamily=0;",
    "family 0 has separate GMC and presentation queues": "q[0].queueCount<2",
    "family 0 must support compute": "(q[0].queueFlags&VK_QUEUE_COMPUTE_BIT)==0",
    "GMC receives queue 0": "vkGetDeviceQueue(r->device,r->queueFamily,0,&r->queue);",
    "YOLO receives dedicated qf1 queue 0": "vkGetDeviceQueue(r->device,r->isolatedPreprocessQueueFamily,0,&r->isolatedPreprocessQueue);",
    "direct and prepared YOLO submit on qf1": "VkQueue yoloSubmitQueue=r->isolatedPreprocessQueue;",
    "prepared YOLO submits on the dedicated compute-only family": "vkQueueSubmit(yoloSubmitQueue,1,&submit,fence);",
    "qf1 is required and selected fail-closed": "refusing qf0 fallback",
    "prepared YOLO command pools belong to qf1": "slotPoolInfo.queueFamilyIndex=r->isolatedPreprocessQueueFamily;",
    "prepared buffers are concurrent across qf0 and qf1": "bi.sharingMode=VK_SHARING_MODE_CONCURRENT;",
    "qf1 queue has its own host submit mutex": "std::mutex isolatedPreprocessQueueSubmitMutex;",
    "actual last YOLO family is recorded": "lastYoloQueueFamily=",
    "queue-family route is reported": "yoloQueueFamily=",
    "live swapchain report names the dedicated YOLO family": "yoloQueueFamily=\\\"+std::to_string(r->isolatedPreprocessQueueFamily)",
    "GMC submits only to queue 0": "vkQueueSubmit(r->queue,1,&submit,r->gmcFence);",
    "GMC has a dedicated queue submit mutex": "std::mutex gmcQueueSubmitMutex;",
    "YOLO has a dedicated queue submit mutex": "std::mutex isolatedPreprocessQueueSubmitMutex;",
    "presentation has a dedicated queue submit mutex": "std::mutex presentationQueueSubmitMutex;",
    "submit mutex is selected by actual queue handle": "queueSubmitMutexFor(Runtime* r,VkQueue queue)",
    "device idle waits lock all queue submit mutexes": "struct QueueSubmitLocks",
    "GPU scheduling capability probe is implemented": "buildGpuSchedulingProbe",
    "GPU probe is callable on demand through JNI": "nativeGpuSchedulingProbe",
    "LPAC control is not falsely claimed through Vulkan": "lpacControl=not-exposed-by-vulkan-api",
    "full device extension inventory is captured": "deviceExtensions=",
    "ARM Mali scheduling extension is only probed, not assumed": "VK_ARM_scheduling_controls",
    "Qualcomm queue performance hint is distinguished from partitioning": "VK_QCOM_queue_perf_hint",
    "probe explicitly avoids claiming physical partition assignment": "physicalPartitionAssignment=not-exposed-by-core-vulkan",
    "probe reports actual queue-family topology": "queueFamilies=",
    "GPU overlap comparability is explicitly reported": "crossQueueTimestampsComparable",
    "GPU overlap measurement status is explicitly reported": "gmcYoloGpuOverlapMeasured",
    "GPU overlap unavailable reason is dynamic": "overlapReason",
    "queue lock and fence timings are reported": "yoloFenceWaitMs",
    "GMC and YOLO queue handles are distinct": "r->queue==r->isolatedPreprocessQueue",
    "presentation owns qf0 queue 1": "addPresentationCandidate(r->queueFamily,1u)",
    "presentation support is verified on qf0 only": "i==0 && vkGetPhysicalDeviceSurfaceSupportKHR",
    "available queue count is diagnosed": "family0AvailableQueueCount",
    "swapchain uses identity preTransform": "ci.preTransform=VK_SURFACE_TRANSFORM_IDENTITY_BIT_KHR;",
    "shader rotation uses source rotation only": "const int composedDisplayRotationDegrees=rotationDegrees;",
    "unsupported identity preTransform fails explicitly": "Android Surface does not support identity preTransform; refusing ambiguous video orientation",
    "viewport uses composed display rotation": "composedDisplayRotationDegrees==90 || composedDisplayRotationDegrees==270",
    "unsupported surface transforms fail explicitly": "Unsupported Vulkan surface transform for video presentation",
    "video uses aspect-preserving CENTER_CROP": "const float cropScale=std::max(surfaceWidth/sourceWidth,surfaceHeight/sourceHeight);",
    "CENTER_CROP viewport is centered": "const float viewportX=(surfaceWidth-viewportWidth)*0.5f;",
    "CENTER_CROP is clipped to the swapchain extent": "VkRect2D scissor{{0,0},r->presentationExtent};",
    "CENTER_CROP viewport bounds are validated": "CENTER_CROP viewport exceeds Vulkan device viewport bounds",
    "native report exposes exact viewport for overlay": '"; fit=CENTER_CROP'
}

missing = [label for label, token in required.items() if token not in source]
test_lab = Path("testlab/src/main/java/ru/dronegcs/testlab/TestLabActivity.kt").read_text(encoding="utf-8")
test_lab_required = {
    "GPU probe button is in Test Lab": "Снять GPU / KGSL / LPAC probe",
    "button invokes explicit probe action": "runGpuSchedulingProbe()",
    "probe result is persisted in report preferences": "last_gpu_scheduling_probe",
    "probe is forwarded to the live app log": 'AppFileLogger.log(',
    "button triggers the read-only RootCore KGSL audit": "rootTelemetry.gpuDriverAudit()",
    "dedicated YOLO route is active in the isolation experiment": "ACTIVE_EXPERIMENTAL_ROUTE",
    "qf1 live execution trace button is present": "GPU queue isolation · qf0 GMC / qf1 YOLO",
    "qf1 trace action is wired": "runGpuQueueIsolationTrace()",
    "qf1 trace is persisted": "last_gpu_queue_isolation_trace",
    "Vulkan and KGSL outputs are combined": "KGSL_DRIVER_AUDIT |",
}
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
missing.extend(label for label, token in test_lab_required.items() if token not in test_lab)
forbidden = {
    "preprocess queue must never alias GMC queue": "r->preprocessQueue=r->queue",
    "prepared YOLO must not silently fall back to qf0": "slot?r->preprocessQueue:r->queue",
    "no conditional shared-queue submit": "slot?r->preprocessQueue:r->queue",
    "no queue-index fallback in diagnostics": 'yoloQueueIndex=" << (r->queueCount>1?1:0)',
    "no shared-queue separation status": 'gmcYoloSeparateVkQueues=" << (r->queueCount>1?"yes":"no")',
    "no qf0 preprocessing queue remains": "preprocessQueue",
    "no stale qf0 YOLO queue index in diagnostics": "yoloQueueIndex=1",
    "no global queue submit mutex remains": "r->queueSubmitMutex",
    "GPU probe is not run automatically during Vulkan initialization": "r->gpuSchedulingProbe=buildGpuSchedulingProbe",
}
present = [label for label, token in forbidden.items() if token in source]

if missing or present:
    for label in missing:
        print(f"FAIL: missing invariant: {label}", file=sys.stderr)
    for label in present:
        print(f"FAIL: forbidden fallback: {label}", file=sys.stderr)
    raise SystemExit(1)

print("PASS: GMC=qf0/queue0; all YOLO preprocessing=dedicated compute-only family/queue0")
print("PASS: presentation=qf0/queue1; no qf0 YOLO compatibility route")
