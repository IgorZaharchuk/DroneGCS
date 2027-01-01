# Unified Vulkan video backend and concurrent pipeline

> **Current approved architecture — 2027-01-01.** This section supersedes the older Vulkan presentation design and implementation snapshots below. The historical notes are retained for audit history; they are not the current runtime contract.

## Current runtime contract

- The shared native Vulkan runtime is **compute-only**. It no longer creates an Android Vulkan surface or swapchain and contains no `vkQueuePresentKHR` path.
- Removed the orphan standalone Vulkan compute smoke backend/shader and the presentation probe/shaders after checking current source references; the active shared runtime is the YUV/GMC compute path.
- GMC runs on QF0/queue2. YOLO preprocessing runs on QF1/queue0.
- QF0/queue0 and QF0/queue1 are allocated only as part of the contiguous QF0 queue range needed to obtain queue2; the application never retrieves either queue or submits work to them.
- QF0 global priority is a queue-family creation property. If HIGH is requested and accepted, all QF0 queue slots share that family priority; do not describe it as a per-queue-only setting. Logs must distinguish requested, accepted and applied priority.
- The production AI/GMC preprocessing contract remains GPU/Vulkan with the existing FastRPC/HTP handoff. This change does not authorize a Production display migration to SurfaceControl/HWC.
- Test Lab's display experiment uses its separate `SurfaceControl.Transaction.setBuffer` child layer `DroneGCS-TestLab-BufferVideo`. It is diagnostic-only; a successful buffer submission is not proof of HWC DEVICE composition.
- Test Lab telemetry captures a read-only `dumpsys SurfaceFlinger` context for that exact layer every 10 seconds while device telemetry/logging is active. DEVICE/CLIENT/MIXED is reported only when supported by the actual dump; raw context is retained for inspection.
- No Fold 7 HWC, queue-priority or performance result is considered verified until an actual device archive is inspected.

## Current adaptive performance contract

- One extensible Adaptive Performance Manager owns one coordinated Android ADPF session.
- Current workload profiles are GMC/LK/Rust tracker and YOLO. Their cadence, processing deadline, frame-age budget and rolling statistics remain separate.
- Each workload reports processing time, frame age, CPU time, GPU time and independent deadline misses; p50/p90/p95 are retained.
- Processing time is the primary compute feedback. Frame age is an independent urgency/backlog signal. High frame age with low processing time triggers queue/capture/buffer-wait diagnosis, not a blind performance boost.
- `frameAge` is never passed as ADPF `targetWorkDuration`; target work duration describes measured execution work.
- APM logs `upstreamDelayEstimate = max(frameAge - processingTime, 0)` as a diagnostic residual for capture/queue/buffer delay; it is not used as a work-duration target.
- API 35 `WorkDuration` receives total processing wall time and frame-correlated GPU duration. CPU thread-time remains telemetry and is not mislabeled as CPU wall duration; the WorkDuration CPU component stays unavailable until wall intervals are measured.
- Future Segmentation, Orientation and Depth workloads are deliberately out of scope for this build. Only the generic workload registration contract is extensible for them.

## Current validation status

- Vulkan Present removal, compute queue routing, APM and periodic SurfaceFlinger sampling are source changes on `feature/testlab-buffer-output-experimental`.
- Kotlin/native compilation, CI and physical-device verification remain pending until the current branch head is built and tested.
- The 60-second Walksnail UVC / Fold 7 validation remains a separate device gate tracked in issue #46.

---

## Decision

DroneGCS will use one Vulkan backend for video presentation and GPU preprocessing across file playback, CameraX and UVC. Input acquisition remains source-specific; a shared backend does not require forcing all sources through the same CPU format or capture API.

Current implementation status (2026-12-25): the source adapters, shared frame fan-out, bounded display handoff and production Vulkan upload/draw/present path described below are implemented in this branch. This is a source-level implementation status, not a claim of physical-device correctness.

### Current implementation snapshot
- CameraX YUV_420_888, MediaCodec file YUV_420_888, UVC YUYV and UVC MJPEG (native libuvc decode to YUYV) publish into one `VideoFrameRouter` owned by the common `UvcCaptureHostActivity`. Display and AI receive independent reference-counted leases from this same fan-out point.
- Display uses one latest-frame slot and one presentation executor. Stale pending display leases are closed; AI cadence remains subscriber-local. No per-source renderer or GLES/PreviewView fallback is retained.
- The production Vulkan runtime attaches the Android Surface to its existing device, selects a present-capable graphics queue, creates the swapchain, uploads source bytes into a bounded persistently mapped storage buffer, records host-write to fragment-read synchronization, converts YUV/YUYV in the fragment shader, draws a fullscreen triangle and presents. Rotation, aspect-fit, BT.601/BT.709 and limited/full range are represented in the frame parameters.
- Surface loss, out-of-date and suboptimal swapchain conditions have explicit rebuild paths. These paths are source-reviewed; their real driver behavior and lifecycle races remain unverified.
- UVC color matching primaries/transfer/matrix are read from the negotiated VS_COLORFORMAT descriptor. The descriptor does not carry quantization range, so limited range remains an explicit assumption. Unsupported/HDR transfer metadata is rejected.
- This is not zero-copy: CameraX/MediaCodec YUV planes and UVC packed YUYV are copied once into the Vulkan mapped upload buffer. No AHardwareBuffer import or cross-API native-buffer synchronization is claimed.
- Android CI #1603 is validating the concurrent GMC/YOLO worker and queue changes; AI core, preprocessing and YOLO unit tests have passed, while the Production/Test Lab APK build is still running. CI #1604 is queued for the exact latest source head. Galaxy Z Fold 7 physical video/GPU-overlap validation has not been performed.

The remaining acceptance gate is a successful exact-head CI #1604, followed by physical validation of each source, Surface lifecycle/recovery, image orientation/color, frame pacing, measured GMC/YOLO GPU overlap and resource release on the target device.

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

1. Complete the real Vulkan presentation runtime on the Android Surface: attach the Surface to the existing production Vulkan device, validate present support for that exact Surface, and implement swapchain create/recreate/destroy, image acquire, command submission, synchronization and present.
2. Connect actual source frames to Vulkan presentation using bounded upload/staging first; do not insert CPU RGB/Bitmap conversion. Keep source metadata and buffer lifetime valid until GPU completion.
3. Complete the shared frame graph and reference-counted ownership so display and AI consume the same source frame without competing closes or duplicate decode/capture.
4. Migrate MediaCodec video-file frames to that graph and present them through Vulkan.
5. Migrate CameraX YUV_420_888 frames; remove any PreviewView dependency and preserve ImageProxy lifetime until all consumers release their leases.
6. Migrate UVC YUYV into the same Vulkan frame path, retaining bounded capture buffers.
7. Implement a real UVC MJPEG decode-to-common-frame path. Verify negotiated transport format instead of assuming that an MJPEG request means MJPEG callbacks.
8. Close surface loss/recreation, resize, rotation, color range, stride, backpressure and shutdown behavior for every source.
9. Only after all four sources and display share the Vulkan path, return to detector/tracker scheduling and mixed-load measurements.

GLES/GLSurfaceView and CameraX PreviewView are not fallbacks. They may be removed before the Vulkan renderer is ready; temporary loss of on-screen video is explicitly acceptable. Do not retain or restore a parallel renderer merely to preserve an intermediate display. Physical-device validation is intentionally deferred until all four source adapters are migrated.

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

## Historical prerequisite audit (2026-12-24; superseded by later implementation)

The following describes the state at the beginning of the migration, not the current branch snapshot:

- It enables `VK_KHR_surface` and `VK_KHR_android_surface` on its Vulkan instance and enables `VK_KHR_swapchain` on the same production device.
- Physical-device selection requires a queue family with both COMPUTE and GRAPHICS capabilities and the swapchain extension. The runtime requests up to two queues from that family when available: queue 0 is temporal GMC, queue 1 is independent YOLO preprocessing. Presentation uses queue 0 and does not consume the YOLO queue. A one-queue device explicitly falls back to the shared queue.
- At audit time, the production runtime did not yet receive an Android Surface or present frames. The Surface attach, present-support selection, swapchain, draw/submit/present path were implemented later; live output remains a device-validation item.
- `VulkanPresentationProbe` still creates a separate instance/device and a qualification swapchain. It does not acquire, render or present frames and must not be treated as the production renderer.
- The YUV preprocessor still uses its existing source-plane upload/compute path. No CameraX or MediaCodec AHardwareBuffer import into a Vulkan image has been implemented.
- The GLES file renderer and CameraX PreviewView were removed. The Vulkan presentation path is now implemented in source, but actual live output and lifecycle correctness remain unverified on the target device.

Consequences for implementation:

1. Do not extend the compute-only singleton in place in a way that changes queue selection or synchronization for the existing HTP/GMC path.
2. Introduce a presentation-capable runtime with graphics+compute and present support, or deliberately design a shared device with explicit queue-family ownership and independent command pools.
3. Validate extension availability before device creation and validate present support against the actual Android Surface before creating the swapchain.
4. Attach presentation to the existing production Vulkan device where queue-family compatibility permits; do not leave the standalone qualification probe as a second permanent GPU runtime.
5. Keep existing compute preprocessing and its resource ownership correct while introducing independent presentation command resources and synchronization.
6. Treat the advertised AHardwareBuffer extension as capability discovery only, not proof of import support.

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

The final video path has one Vulkan presentation and preprocessing backend for MediaCodec file, CameraX, UVC YUYV and UVC MJPEG. GLES/GLSurfaceView and CameraX PreviewView are not fallbacks or parallel renderers and may be removed before Vulkan presentation is ready; temporary loss of displayed video is acceptable. No separate Vulkan test screen is required. Validation will use the real sources and existing diagnostics only after all four adapters are migrated. This target does not claim that the renderer/adapters are already implemented.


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
2. Implement the real Vulkan presentation runtime on the existing production Vulkan device (surface lifecycle, swapchain recreation, acquire, GPU upload/import, draw/convert, present and synchronization). The standalone qualification probe is temporary and must not remain as a second presentation device/runtime.
3. Migrate video-file display first because it already has one MediaCodec decode and a single shared source frame. Its current CPU plane copy is a separate optimization; do not claim zero-copy until MediaCodec Image/AHardwareBuffer import and synchronization are implemented and measured.
4. Migrate CameraX Preview + Analysis as one source adapter so the preview is not left on PreviewView while AI uses a separate path. Preserve CameraX timestamp, crop, rotation and plane-stride semantics.
5. For UVC, keep MJPEG and YUYV negotiation. The current raw AI adapter is YUYV-only; MJPEG requires an explicit decoded-frame adapter before it can share the Vulkan/AI path. Retain the bounded raw callback pool and add consumer leases rather than unbounded copies.
6. GLES/GLSurfaceView and PreviewView are already removed by decision; do not restore them as fallbacks. Temporary lack of display is accepted until the Vulkan frame path is complete. No separate Vulkan test UI is needed.

This section records source inspection only. No runtime code, CI result, or physical-device validation is claimed.


## Superseding implementation status (2026-12-24)

This section supersedes stale source-boundary statements above where they conflict with the current PR #22 head.

- `VideoFrameRouter` and reference-counted `SharedVideoFrame` leases exist. CameraX, MediaCodec file and UVC raw YUYV now publish every accepted source frame into the common router; the AI subscriber applies its own cadence and releases skipped leases. This is the required fan-out boundary for a future display subscriber, but it is not yet a shared Vulkan display/AI frame graph.
- The MediaCodec file source currently has no display consumer. CameraX PreviewView/Preview use case and the GLES file renderer have been removed; no replacement display path is active.
- UVC capture remains on AUSBC offscreen capture. The raw AI adapter accepts packed YUYV. MJPEG decode into the common frame contract is not implemented; do not report MJPEG as migrated.
- The production Vulkan runtime enables Android Surface/swapchain support, attaches the Android Surface to its existing device, creates swapchain views/framebuffers and a clear render pass, and exposes a non-blocking acquire/submit/present qualification entry point. Actual source-frame upload/conversion and display subscription are still absent.
- The standalone `VulkanPresentationProbe` creates a separate Vulkan instance/device and a swapchain solely for qualification. It must be integrated into or replaced by the production runtime; it is not a renderer.
- GMC and each YOLO preprocessing slot own separate command pools, command buffers, fences and working buffers. `gMutex` is limited to Runtime lookup; `gmcMutex` serializes GMC temporal state; `queueSubmitMutex` protects short host queue calls only. Per-stage fences are waited independently. GPU overlap is measured from same-family Vulkan timestamp intervals, not inferred from worker concurrency or queue count.
- No AHardwareBuffer import, source-to-display Vulkan conversion, MJPEG decode adapter or complete all-source presentation lifecycle is implemented.
- The agreed first viable upload path may use a bounded staging pool. Do not claim zero-copy until import, synchronization, buffer lifetime and device behavior are proven.

The current implementation priority is presentation on the production Vulkan device, then actual shared-frame display, then MediaCodec, CameraX, UVC YUYV and UVC MJPEG migration. AI scheduler changes remain deferred.

## Production Surface attachment milestone (2026-12-24)

The Test Lab source activity now owns a real Android `SurfaceView` for the unified video display target. Its holder lifecycle is forwarded to the existing `VulkanYuvPreprocessor` runtime; it does not instantiate a second Vulkan device.

The native production runtime now:
- obtains an `ANativeWindow` from the Android `Surface`;
- creates `VkSurfaceKHR` from its existing `VkInstance`;
- queries present support for the already-selected COMPUTE+GRAPHICS queue family against that exact surface;
- queries surface capabilities and formats, chooses a supported color format/composite-alpha mode, and creates a FIFO swapchain;
- stores swapchain images and the drawable extent;
- destroys/recreates swapchain and surface resources on surface changes and releases the retained native window on detach/shutdown.

**Boundary:** Surface attachment and swapchain resources are real, and the production runtime now has a clear-frame acquire/submit/present path. This proves only the swapchain command path; it does not display camera, UVC or file video. The activity's `SWAPCHAIN_READY` status still means attachment/resource creation, not successful video display. The selected queue family is validated for the concrete surface; if it is not present-capable, attachment fails explicitly rather than silently creating another device.

## Vulkan host synchronization foundation (2026-12-24)

The production runtime separates synchronization responsibilities between compute and presentation:

- `presentationMutex` owns Surface/swapchain lifecycle and presentation command resources. Attach, resize/recreate, present and detach are serialized through this lock.
- `queueSubmitMutex` protects the short host calls to `vkQueueSubmit` and `vkQueuePresentKHR`. Both existing compute submission sites and the presentation entry point use it for Vulkan queue external host synchronization.
- `gRuntimeLifetimeMutex` is a shared/exclusive lifetime gate. The frame-present entry point holds a shared lock while using the runtime; shutdown takes the exclusive lock before destroying it.
- Presentation must not acquire the long-held `gMutex` used by current synchronous compute/HTP entry points. It must use independent command pools/buffers, semaphores and fences. If only one VkQueue is available, GPU execution is necessarily ordered on that queue; the host must still avoid waiting for HTP/GMC work merely to submit a frame.

The clear-frame entry point now exercises acquire, render-pass clear, submit and present without taking the compute `gMutex`. It is not a video renderer: frame upload/conversion and the shared-frame display subscriber are still missing.


## Vulkan acquire / clear-submit / present path

The production Vulkan runtime now creates presentation-only resources on the same device as YUV/GMC compute:

- one presentation command pool and one primary command buffer per swapchain image;
- image views and framebuffers for the swapchain images;
- a minimal clear render pass ending in `VK_IMAGE_LAYOUT_PRESENT_SRC_KHR`;
- one acquire semaphore and one submit fence, plus one render-finished semaphore per swapchain image.

The JNI `presentClearFrame()` entry point exercises `vkAcquireNextImageKHR` → render-pass clear → `vkQueueSubmit` → `vkQueuePresentKHR`. It is deliberately non-blocking: acquire uses a zero timeout and a zero-timeout fence poll; if the prior submission is still in flight or no image is immediately available, it returns `DROPPED` instead of waiting. Per-image command buffers/render-finished semaphores are reused only after that image is reacquired.

This is a plumbing qualification path, not video rendering. The clear pass only proves swapchain command submission/presentation; no camera/UVC/file frame is uploaded or sampled yet. The presentation entry point holds the runtime lifetime shared lock and presentation mutex, but does not take the long-held compute `gMutex`. Queue submit/present host calls use the shared short queue lock. The initial implementation allows one presentation submission in flight; later frame pacing can add a small bounded slot ring without adding worker threads.


## Shared-frame to Vulkan display: implementation contract

The existing `VideoFrameRouter` already fans out reference-counted frame leases. The frame contract carries source dimensions, format, monotonic timestamp, rotation and direct plane buffers with byte row/pixel strides. YUV_420_888 has three independently-strided planes; packed UVC YUYV has one plane. The current activity has an AI subscriber but no display subscriber.

The next display implementation must subscribe to this same router and use a bounded latest-frame slot. Replacing a pending frame must close its old lease immediately; source callbacks must never wait for GPU completion. The native upload path must either complete all reads from the source planes before the lease is released or retain an explicit ownership handoff until a GPU completion fence signals. It must not retain Java ByteBuffer addresses after releasing the lease.

The presentation render pass currently only clears swapchain images. Actual video requires GPU sampling/conversion: independent Y/U/V plane handling for YUV_420_888 (including rowStride and pixelStride), and packed Y0-U-Y1-V unpacking for YUYV. Use bounded staging/upload resources on the existing production Vulkan device; no CPU RGB/Bitmap conversion and no second preview pipeline. The swapchain path remains non-blocking, and the display subscriber may drop intermediate frames.

UVC MJPEG is not a direct input to this YUV upload path. It must first be decoded into the common VideoFrame contract, then use the same display and AI subscribers. Until that adapter exists, do not claim MJPEG migration.

This section is an implementation contract only. It does not claim that upload, conversion shaders, display subscription, or on-device presentation have been implemented.


## Bounded latest-frame handoff

The shared core now contains `LatestVideoFrameSlot`, a one-entry ownership handoff for a future display subscriber. `offer(frame)` replaces and closes an older pending lease without waiting for rendering; `takeLatest()` transfers ownership to the renderer; `close()` releases an unconsumed pending lease. Offers after close are rejected and the incoming lease is closed. The slot creates no threads, timers or queues beyond this single pending frame.

The slot is not yet registered with the activity's frame router. Doing so before a native upload consumer exists would pin CameraX ImageProxy buffers with no consumer and risk exhausting the camera analysis pool. The display subscriber must be added together with a real upload/draw path, and must retain the lease until native source-plane reads are complete. Unit tests cover replacement, transfer, close and rejected offers; they have not yet been executed.


## Vulkan video sampling shader foundation (2026-12-24)

Two GLSL shader sources are now part of the native build:

- `vulkan_video.vert` generates a fullscreen triangle from `gl_VertexIndex`; no vertex buffer or CPU geometry upload is needed.
- `vulkan_video.frag` reads byte-packed source data from a storage buffer. It supports YUV_420_888 with independent Y/U/V row and pixel strides, and packed YUYV with Y0-U-Y1-V byte ordering. It also has explicit BT.601/BT.709 and limited/full-range controls.

CMake compiles both shaders for Vulkan 1.0 and embeds their SPIR-V into generated headers. This is only shader/build plumbing: the production runtime does not yet create the graphics pipeline, upload source frames, bind the shader, draw, or subscribe to the shared frame router. The swapchain path remains clear-only. Source color metadata must be carried before adapters can select matrix/range reliably.


## Production video graphics pipeline foundation (2026-12-24)

The production Vulkan runtime now instantiates the generated video vertex and fragment SPIR-V modules on its existing `VkDevice`. It creates a fragment-stage storage-buffer descriptor layout/set, a 64-byte push-constant layout matching the GLSL `DisplayParams`, and a fullscreen-triangle graphics pipeline compatible with the production swapchain render pass. Viewport and scissor are dynamic, and the pipeline requires no vertex buffer. Pipeline teardown is ordered before render-pass destruction during swapchain recreation.

This is pipeline creation only. The present command buffer still performs the clear pass; source bytes are not uploaded or sampled, and there is no video draw call or display subscriber. The bound storage buffer is currently a minimal initialized placeholder, not a frame staging allocation. Do not report video display as implemented.


## Production Vulkan source-frame upload and display draw (2026-12-24)

The production Vulkan presentation runtime now has a source-frame path in addition to the earlier clear-only qualification entry point.

- JNI accepts direct YUV_420_888 planes (separate Y/U/V buffers and independent byte row/pixel strides) or packed YUYV (Y0-U-Y1-V). Position and limit are explicit because JNI direct-buffer addresses refer to the buffer base. Native validation checks directness, capacity, bounds, dimensions and row layout.
- The source bytes are copied synchronously into one bounded, persistently mapped storage buffer on the production VkDevice. The aggregate input cap is 16 MiB and is checked against the device's maxStorageBufferRange. Y/U/V plane starts are four-byte aligned for the shader's uint-word byte extraction.
- The presentation fence is polled before the mapped buffer can be overwritten or reallocated. A busy prior submission causes a drop. When storage buffer allocation changes, the descriptor binding is updated before draw. The source VideoFrame lease can be released after the JNI call returns because native source reads are complete.
- The command buffer records a HOST_WRITE to FRAGMENT_SHADER_READ buffer barrier, begins the swapchain render pass, binds the graphics pipeline and descriptor set, pushes the 68-byte frame parameters, sets an aspect-fit viewport and draws a fullscreen triangle. The shader handles YUV420 independent strides, YUYV unpacking, rotation 0/90/180/270, BT.601/BT.709 and limited/full range. Per-frame color metadata is now carried by the shared frame contract and passed to Vulkan; missing metadata uses an explicitly labeled BT.601 limited assumption, while unsupported BT.2020/HDR metadata is rejected.
- A one-entry latest-frame slot is now subscribed to CameraX/MediaCodec frames. It replaces stale pending leases and drains through one presentation execution domain. UVC's fragment router forwards a display lease into the same renderer. No display worker is created per source or per feature. MediaCodec playback is no longer gated on HTP readiness: frames are displayed immediately, and the AI subscriber begins accepting frames only after detector initialization succeeds.

### Source migration status
- CameraX YUV_420_888: display subscriber connected.
- MediaCodec file YUV_420_888: display subscriber connected.
- UVC raw YUYV: display subscriber connected.
- UVC MJPEG transport: decoded natively by the pinned AUSBC/libuvc `uvc_mjpeg2yuyv` step before the raw callback. That callback receives packed YUYV and routes it through the same bounded UVC frame pool, shared router and Vulkan YUYV upload path. No second decoder or display pipeline is added. Test Lab logs now distinguish the requested/negotiated transport from the decoded YUYV pixel format.

### Validation boundary
Static source checks confirm the intended JNI/Kotlin names and argument order, matching 68-byte C++/GLSL push constants, shader rotation support, draw/barrier commands, descriptor update on buffer replacement, fence-before-write ordering, and source-router fan-out. These checks do not prove C++/Kotlin compilation, GLSL compiler success, Vulkan validation-layer correctness or runtime presentation. Android build, CI, unit tests and Fold 7 validation remain outstanding. The SWAPCHAIN_READY status still means only swapchain attachment; live video output is not yet device-verified.


## UVC MJPEG and Vulkan surface recovery (2026-12-25)

UVC MJPEG transport does not require a separate Kotlin or MediaCodec decoder in this project. The pinned AUSBC/libuvc native preview loop decodes MJPEG with `uvc_mjpeg2yuyv` before `do_capture_callback`; the raw callback is patched at that post-decode point. The callback therefore emits packed YUYV for both MJPEG and YUYV USB transport modes, and both share the same UVC frame pool, router and Vulkan upload path. Test Lab diagnostics distinguish transport request from decoded pixel format.

The Vulkan runtime now retains the requested Surface extent and can recreate an Android `VkSurfaceKHR` from its retained `ANativeWindow` after `VK_ERROR_SURFACE_LOST_KHR`, then revalidate present support and rebuild the swapchain and per-image resources on the existing device/queue family. Acquire-side `VK_SUBOPTIMAL_KHR` also triggers swapchain recreation. Test Lab retains the active Surface/dimensions and reattaches it after `RECREATE_REQUIRED`, covering out-of-date/suboptimal invalidation. The Kotlin reference is cleared immediately on Surface destruction.

These recovery paths are source-implemented only. Device/driver behavior, lifecycle races and repeated resize/surface-loss recovery still require Android build and physical-device validation. No fallback queue/device is silently selected.


## Per-frame YUV color metadata (2026-12-25)

The common `VideoFrame` contract carries `colorStandard` (0=BT.601, 1=BT.709), `fullRange`, and `colorMetadataSource`. The reference-counted frame lease preserves these fields. The display subscriber passes them into both YUV420 and packed YUYV Vulkan presentation entry points.

CameraX uses the wrapped Android `Image.dataSpace` when available (API 33+). MediaCodec file playback prefers the decoded `Image.dataSpace`, then falls back to the decoder output `MediaFormat` standard/range/transfer keys. UVC now parses the negotiated format's `VS_COLORFORMAT` descriptor and forwards its primaries/transfer/matrix fields; only quantization range remains an explicit limited-range assumption because that descriptor does not contain range information.

The current shader supports SDR BT.601/BT.709 and full/limited range. Unsupported standards (including BT.2020) and non-SDR transfer functions are marked with colorStandard=2 and rejected by native presentation validation rather than silently mis-converted. Unspecified/partial metadata uses an explicit BT.601 limited fallback, with provenance retained for diagnostics.

This is source-implemented only. Unit tests, Android build/lint, GLSL validation, CI and device validation remain outstanding.


## UVC color matching descriptor propagation (2026-12-25)

The pinned libuvc version previously skipped `UVC_VS_COLORFORMAT` (descriptor subtype 0x0D). The Test Lab preparation script now patches libuvc to parse the three color-matching fields (`bColorPrimaries`, `bTransferCharacteristics`, `bMatrixCoefficients`) and associate them with the preceding UVC format descriptor. After PROBE negotiation, the selected interface and format index are used to read the matching values for the active stream.

Those raw values travel through the native decoded-YUYV callback into each shared `VideoFrame`. The mapper recognizes supported BT.709 and SMPTE 170M/BT.601 combinations. Unspecified, conflicting, or unsupported values remain explicit; known unsupported colorimetry/transfer (including PQ) is rejected by the current SDR Vulkan shader path.

Important limitation: the UVC color-matching descriptor does not carry YCbCr full/limited quantization range. The adapter therefore keeps limited range as an explicitly labeled assumption, not a value reported by the camera. Logs retain all three raw descriptor bytes and the mapped metadata provenance. The mapped result is cached for the active stream, keeping descriptor interpretation out of the per-frame hot path. Tests are added but not executed; native/Android builds and physical Walksnail validation remain outstanding.

### libuvc API boundary

The Android camera layer does not access libuvc's opaque device handle or internal streaming-interface structures. The preparation patch adds the public `uvc_get_stream_color_matching()` query to `libuvc.h`, implements descriptor lookup inside `device.c`, and calls that API from `UVCPreview.cpp` using the negotiated stream control's interface and format indices. This keeps private libuvc structure access inside libuvc itself.

### UVC colorimetry acceptance

The current UVC mapper accepts the exact BT.709 tuple (primaries/transfer/matrix 1/1/1) and SMPTE 170M tuple (6/6/6), as well as explicitly partial tuples where primaries or transfer are unspecified (code 2) and the matrix identifies one of those standards. BT.470-6 System B,G (5/5/5), PQ, HLG and other unrecognized combinations are rejected as unsupported rather than being approximated as BT.601/BT.709. The descriptor does not carry quantization range; UVC limited range remains an explicit assumption.


## Surface-aware physical-device selection (2026-12-25)

When the initial Vulkan runtime is created from the Android Surface attach, the native path now creates VkSurfaceKHR immediately after VkInstance and before enumerating physical devices. Candidate GPUs are filtered against that exact Surface: each must have a COMPUTE+GRAPHICS family for YUV/GMC and at least one GRAPHICS queue family accepted by vkGetPhysicalDeviceSurfaceSupportKHR. The logical device requests up to two queues from the compute family plus the required graphics families. GMC stays on compute queue 0; YOLO preprocessing uses queue 1 when exposed; presentation remains on queue 0.

The attach report includes surfaceAwarePhysicalSelection=yes|no. This flag is true only when the Surface was present during physical-device selection. If another native operation has already initialized a headless runtime, a later Surface attach cannot safely migrate the existing device and its resources; it can only select a present-capable family on that already-selected GPU, and the flag remains no. The Test Lab's Surface-first runtime ordering remains to be verified on Android.

This change is source-implemented only. No Android/NDK build, validation-layer run, CI, or Fold 7 physical validation has been performed.


### Test Lab Surface-first source startup

CameraAiTestActivity now defers phone-camera, USB/UVC and MediaCodec file-source startup until the Surface attach task has attempted native Vulkan initialization. The attach task is serialized on the camera executor, then releases the pending source-start callback on the UI thread. This prevents the file source's separate executor or early camera frames from creating a headless runtime before the initial Surface-aware physical-device selection. Capture still starts after a failed attach attempt so non-display diagnostics/AI can continue; that failure is logged and does not imply a working display path. Android lifecycle and device behavior remain unverified.


## Bounded GPU-preprocess / HTP-inference pipeline

The Test Lab VisDrone path now has two pipeline levels. LatestFrameProcessor retains its preprocessing/inference stages so Vulkan preparation for frame N+1 can overlap HTP inference for frame N. Inside preprocessing, dedicated single-thread GMC and YOLO workers launch their independent GPU stages for the same retained source frame; both complete before the source lease is released. GMC remains ordered across frames to preserve temporal state. YOLO preparation uses one of two independent Vulkan slots. The inference executor consumes the prepared slot, copies its tensor once into FastRPC input, frees the slot, then runs synchronous HTP inference.

Each YOLO preprocessing slot owns a separate command pool, command buffer, fence, descriptor set, input buffer and output buffer. Slot state is checked through FREE, FILLING, IN_FLIGHT, READY, READING and FREE; failed Vulkan submission/fence paths poison a slot. The token carries source PTS and sequence, which are rechecked when HTP consumes it. GMC remains one serialized temporal context, with its small result copied into the prepared frame before the next GMC call. Per-slot YOLO timestamps and GMC timestamps are compared to report actual GPU overlap; a single-queue fallback is explicitly identified.

Prepared frames are not replaced after GMC. If inference is still busy and one prepared frame is waiting, newer source frames are dropped before preprocessing. This preserves the association between each GMC warp and the tracker update that consumes it. Frames that skip YOLO still carry GMC to the tracker. HTP/decode/P3 failures are diagnosed without silently skipping the GMC update; GMC failure resets temporal tracking on the inference executor.

The pipeline reports rolling throughput, p95 frame age, independent preprocess/inference occupancy and per-frame stage durations. It also reports GMC/YOLO GPU intervals and measured overlap. Worker concurrency or separate queue handles alone are not considered proof of GPU overlap.

Test Lab requests VK_LAYER_KHRONOS_validation with synchronization validation before the initial Surface attach. Availability is runtime-dependent: the diagnostic report explicitly distinguishes ACTIVE_SYNC from missing layer/extensions or a failed validation-instance fallback. No validation-layer availability or runtime result is claimed until run on the target Android device.
