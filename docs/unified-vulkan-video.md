# Unified Vulkan video backend and concurrent pipeline

## Decision

DroneGCS will use one Vulkan backend for video presentation and GPU preprocessing across file playback, CameraX and UVC. Input acquisition remains source-specific; a shared backend does not require forcing all sources through the same CPU format or capture API.

This document defines the target, not a claim that the backend is implemented.

## Input adapters

| Source | Accepted input | Required handling |
|---|---|---|
| CameraX | YUV_420_888; optionally AHardwareBuffer | Preserve CameraX lifecycle and timestamps; evaluate direct Vulkan import before introducing copies. |
| UVC raw | Packed YUYV 4:2:2 | Keep the current capture-thread callback and bounded ownership-safe buffer path initially; upload/consume in Vulkan. |
| UVC compressed | MJPEG | Keep format negotiation and support. Prefer hardware JPEG decode only when the device exposes a usable decoder and measurements justify it; otherwise use a supported decoder path with bounded buffers. |
| Video file | MediaCodec output, preferably HardwareBuffer/Image | Decode once; share the decoded frame with display and AI without CPU RGB/Bitmap conversion. |

UVC YUYV and MJPEG are both first-class supported formats. Do not equate the UVC requested format with the confirmed negotiated transport format. Record the actual accepted mode and measured frame cadence.

## Shared Vulkan responsibilities

- Android presentation surface, swapchain, present queue and lifecycle/recreation.
- Import or upload of source frames with explicit format, stride, crop and color metadata.
- Color conversion, rotation, scaling and crop.
- Display composition and presentation.
- AI preprocessing to the current CHW FP32 contract for FastRPC HTP.
- Optional fused compute pass that writes display output and AI tensor from one source read.

A fused pass is an optimization candidate, not an assumption. Compare it with separate passes. Keep the simpler/faster implementation if fusion adds synchronization, memory traffic or latency.

## Synchronization and ownership

Every frame must have explicit producer/consumer ownership and release semantics. Vulkan work must use correct queue-family ownership, image layouts, fences/semaphores and Android native-buffer synchronization where applicable. A source buffer cannot be recycled until all GPU consumers have completed. No unbounded queue is allowed.

AHardwareBuffer support advertised by Android/Vulkan is not proof that a particular CameraX or MediaCodec buffer can be imported and synchronized correctly. Validate each source independently on the Galaxy Z Fold 7 before claiming zero-copy.

## Multi-task execution model

The video path must be concurrent but bounded:

- Capture: source callback/decoder; never waits for AI.
- Presentation: newest available frame, paced by display; never waits for detector.
- Detector: independent cadence (initial target 5–10 Hz); replace stale pending frames.
- GMC/tracker: independent cadence (initial target 15–20 Hz); advances tracks between detector runs.
- Telemetry and diagnostics: periodic snapshots on separate workers.
- Logging/export: asynchronous; must not block capture, presentation or inference.

The scheduler must expose queue depth, replaced/dropped frames, worker latency, frame age and thermal/load telemetry. Overload handling should drop or replace stale work rather than grow latency.

## Implementation sequence

1. Audit existing Vulkan runtime and preprocessing contracts; add Android surface/swapchain capability without changing CameraX or UVC capture.
2. Replace the temporary GLES file renderer with Vulkan presentation and validate file playback.
3. Add UVC YUYV adapter, retaining current raw callback and bounded buffers.
4. Add MJPEG decode path and prove format negotiation, actual decoder selection and performance.
5. Add CameraX adapter; evaluate AHardwareBuffer import and synchronization.
6. Evaluate MediaCodec HardwareBuffer/Image output to avoid unnecessary copies.
7. Fuse display and AI preprocessing only if correctness and latency measurements support it.
8. Add bounded multi-task scheduler and independent detector/tracker cadence, then run mixed-load tests.
9. Remove legacy render paths only after CI and physical-device acceptance.

## Acceptance measurements

For each source and mixed-source/load test, record:
- capture FPS and displayed FPS;
- detector and tracker FPS;
- source-to-display and source-to-AI frame age;
- per-stage CPU/GPU/HTP latency;
- CPU/GPU/HTP utilization, memory use/bandwidth where available, temperature and thermal status;
- dropped/replaced frames, queue high-water marks and lifecycle errors.

Compare equivalent resolution, format, scene, thermal state and workload. A negotiated 60 FPS mode is not evidence of 60 delivered frames; measure callback timestamps.

## Safety and scope

This work changes video transport and scheduling only. It must not bypass ArduPilot's safety loop or introduce autonomous motor control. RC remains the pilot's primary control path; Guided authorization remains a separate explicit gate.

## Existing-code audit (2026-12-24)

The current native Vulkan runtime is a compute runtime, not a presentation runtime:

- It creates a Vulkan 1.0 instance without enabling Android surface extensions.
- Physical-device selection prefers a compute-only queue family; the selected device queue is created for compute work.
- No `VK_KHR_android_surface`, `VK_KHR_surface` or `VK_KHR_swapchain` enablement, Android surface creation, surface capability query or swapchain lifecycle exists in this runtime.
- The YUV preprocessor reports whether the Android HardwareBuffer external-memory extension is advertised, but the inspected path does not call `vkGetAndroidHardwareBufferPropertiesANDROID` or import a camera/decoder HardwareBuffer into a Vulkan image.
- Existing Vulkan preprocessing uploads source plane data and produces the CHW FP32 path; it is not currently a shared display+AI pass.
- PR #21's file renderer is GLES2 and remains a temporary display baseline.

Consequences for implementation:

1. Do not extend the compute-only singleton in place in a way that changes queue selection or synchronization for the existing HTP/GMC path.
2. Introduce a presentation-capable runtime with graphics+compute and present support, or deliberately design a shared device with explicit queue-family ownership and independent command pools.
3. Validate extension availability and surface support before creating the device; presentation queue support is surface-specific.
4. Keep current compute preprocessing stable while the Vulkan presentation proof is developed.
5. Treat the advertised AHardwareBuffer extension as capability discovery only, not proof of import support.

