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

## End-to-end unified frame pipeline (agreed target, 2026-12-24)

The target is one end-to-end frame path, not separate display and AI capture pipelines:

`Source adapter → FrameEnvelope / bounded frame pool → Vulkan import or upload → shared GPU transforms → display + AI branches`.

### Source adapters

- **Video file:** one MediaCodec decode; decoded frame is shared by presentation and AI.
- **CameraX:** adapt YUV_420_888 and, where proven, AHardwareBuffer/Image output.
- **USB/UVC YUYV:** preserve packed 4:2:2 input and upload/consume directly in Vulkan; do not route through NV21 or CPU RGB.
- **USB/UVC MJPEG:** preserve MJPEG negotiation and decode support; use a hardware decoder only when the exact codec path is available and measured to be beneficial. Otherwise use a bounded supported decoder path.

Adapters normalize metadata and ownership, not necessarily pixel storage. Each frame carries source identity, sequence/timestamps, dimensions, pixel format, plane offsets/strides, crop, rotation, color range/standard and a releasable buffer handle. Avoid copying merely to make all sources look identical.

### Vulkan frame graph

1. Import a compatible HardwareBuffer or upload source planes through a bounded staging pool.
2. Perform required YUV conversion, crop, rotation and scaling on GPU.
3. Produce the presentation image and the model input tensor from the same source frame. Prefer a fused/shared-read pass when it is correct and faster; retain separate GPU passes if fusion costs more synchronization or memory traffic.
4. Composite overlays and present through the Android Vulkan swapchain.
5. Send the AI tensor through the established single-copy FastRPC boundary to Qualcomm HTP.

Vulkan is the GPU path for both AI preprocessing and on-screen rendering. Do not introduce a CPU Bitmap/RGB intermediate. Zero-copy is a per-adapter capability claim and requires verified import, synchronization, lifetime and device measurements.

### AI and tracking chain

- **YOLO26 / VisDrone W8A8:** preserve the current model contract, preprocessing geometry, HTP backend and output decoding. Detector scheduling is independent of display; initial target remains 5–10 Hz with latest-frame replacement.
- **GMC + Rust tracker:** consume timestamped frame/feature data independently of detector cadence; initial target remains 15–20 Hz. Keep the existing 128-point GMC configuration unless a separately measured change is approved.
- **Target following:** build on the existing tracker identity and tap-to-select contract; define loss/reacquisition and output geometry without creating a duplicate tracker.
- **Segmentation:** reserve a typed module interface and capability/state contract; implementation initially reports `NOT_IMPLEMENTED`.
- **Obstacle assessment:** reserve interfaces for obstacle regions/free-space/risk and confidence; initially advisory/disabled, not flight control.
- Preserve source VisDrone subclass/history metadata alongside canonical tracker grouping.

### Bounded execution, not one thread per feature

Use a small number of execution domains and bounded queues. Capture must never wait for AI; presentation must consume the newest suitable frame; detector replaces stale pending work; tracker advances between detector runs. Segmentation and obstacle assessment are scheduled workloads within the perception execution domain unless profiling proves a separate executor is necessary. MAVLink I/O remains isolated from image processing; telemetry/logging reuse existing diagnostics and ZIP infrastructure.

### Cutover requirement

The final video path has one Vulkan presentation and preprocessing backend for file, CameraX and UVC. GLES is not a fallback or parallel renderer in the target. Replace it only as part of the working Vulkan cutover so the application does not lose live video. No separate Vulkan test screen is required; the user will validate with real video sources and the existing diagnostics. This target does not claim that the renderer/adapters are already implemented.


## Source-code boundary audit (2026-12-24, current PR #22 head)

The current code has an existing source-independent `VideoFrame` contract and adaptive AI submission path, but it is not yet the agreed shared display/AI frame graph:

- `VideoFrame` exposes dimensions, pixel format, timestamp, rotation and plane buffers. It has no GPU image/buffer handle, color metadata, crop metadata, sequence/source identity, or explicit multi-consumer retain/release API. Its current `close()` contract transfers a single lifetime to the AI processor.
- `SharedAiPipeline` already centralizes detector cadence and owns `LatestFrameProcessor`. The latter uses bounded latest-frame replacement, but currently creates separate serial preprocess and inference executors for pipelined detectors. Do not add per-feature workers on top of this; scheduling consolidation must be deliberate and measured.
- **Video file:** `VirtualVideoSource` decodes once with MediaCodec and exposes YUV_420_888, but copies each Image plane into direct buffers before releasing the codec output. The same VideoFrame is sent to `VideoFileGlView` and AI today, but the renderer is GLES2. A future shared Vulkan consumer needs reference-counted frame ownership so display and AI completion cannot race buffer recycling.
- **CameraX:** `CameraAiTestActivity` binds separate CameraX Preview and ImageAnalysis use cases. Preview is displayed by `PreviewView`; only ImageAnalysis frames enter the AI pipeline. The `CameraXVideoFrame` wraps ImageProxy planes and closes the ImageProxy when the AI worker finishes. A unified Vulkan path must replace both PreviewView display and ImageAnalysis ownership without double-closing or holding CameraX buffers indefinitely.
- **UVC:** the fragment requests MJPEG first and retries YUYV when no frames arrive. The raw AI callback explicitly accepts only YUYV; MJPEG is currently handled by the AUSBC preview path, not by the shared AI/display frame contract. YUYV frames use a bounded three-buffer direct pool and a single-owner `VideoFrame`. The negotiated format must be observed rather than inferred from the request.
- **Vulkan:** `VulkanPresentationProbe` only qualifies a Surface and creates/releases a swapchain. It has no frame acquire, command submission, rendering, or present loop. Existing compute Vulkan preprocessing is a separate runtime and must not be destabilized during presentation bring-up.

### Implementation consequences

1. Introduce a multi-consumer frame lease/ownership contract before sharing any source buffer between Vulkan presentation and AI. Preserve the existing `VideoFrame` adapter contract while migrating callers; do not make a single `close()` release a buffer still in use by another consumer.
2. Implement a real Vulkan presentation runtime (surface lifecycle, swapchain recreation, acquire, GPU upload/import, draw/convert, present and synchronization) before changing source display paths. Keep it separate from the current compute runtime initially.
3. Migrate video-file display first because it already has one MediaCodec decode and a single shared source frame. Its current CPU plane copy is a separate optimization; do not claim zero-copy until MediaCodec Image/AHardwareBuffer import and synchronization are implemented and measured.
4. Migrate CameraX Preview + Analysis as one source adapter so the preview is not left on PreviewView while AI uses a separate path. Preserve CameraX timestamp, crop, rotation and plane-stride semantics.
5. For UVC, keep MJPEG and YUYV negotiation. The current raw AI adapter is YUYV-only; MJPEG requires an explicit decoded-frame adapter before it can share the Vulkan/AI path. Retain the bounded raw callback pool and add consumer leases rather than unbounded copies.
6. Do not remove GLES or alter the active capture paths until the replacement renders live frames and source lifecycle/resize/rotation behavior is verified. No separate Vulkan test UI is needed.

This section records source inspection only. No runtime code, CI result, or physical-device validation is claimed.
