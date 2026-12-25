# AI engine architecture

## Platform and responsibility boundary

Primary qualification device: Samsung Galaxy Z Fold 7 (SM-F966B), Snapdragon 8
Elite, Adreno 830, Qualcomm HTP, arm64-v8a, Android 17.

The phone provides perception and operator assistance. ArduPilot remains
responsible for stabilization, navigation, motor outputs, arming checks and
configured failsafes. AI does not take over flight-critical control.

## Active AI input and inference path

The active Test Lab pipeline accepts only:

- UVC raw packed YUYV 4:2:2, retained in a direct buffer; or
- CameraX / MediaCodec YUV_420_888 as three independently-strided planes.

The DroneGCS frame contract exposes only packed YUYV and three-plane
YUV_420_888. CameraX and file sources provide YUV_420_888; the UVC AI source
provides packed YUYV. Third-party USB preview internals remain isolated from
the AI frame contract and cannot introduce another input or intermediate
pixel layout.

For accepted frames:

1. A shared source-independent pipeline applies the CV cadence gate before
   copying or retaining expensive frame data where the source permits it.
2. Vulkan reads YUYV or the three YUV420 planes directly and produces the
   letterboxed CHW FP32 tensor.
3. One FastRPC input copy transfers the tensor to the persistent Qualcomm HTP
   session. CPU inference fallback is disabled.
4. VisDrone YOLO26s W8A8 performs detector updates at the adaptive detector
   cadence; the current model input is 1024x1024.
5. GPU GMC and the Rust tracker advance between detector updates. Detector
   inference is cadence-gated; GMC/tracking cadence is controlled separately.
6. Source timestamps, detector decisions, GMC and tracker diagnostics are
   written through the existing AppFileLogger and included in the existing
   Test Lab diagnostic ZIP.

The active UVC path is raw YUYV -> Vulkan -> FastRPC HTP. The active CameraX
and video-file paths use YUV_420_888 -> Vulkan -> FastRPC HTP. Video files are
decoded once by MediaCodec; the same decoded YUV frames feed the GPU display
renderer and, at the adaptive AI cadence, the inference pipeline. Display pacing
uses source PTS independently of the AI submission cadence.

## GMC and tracking

- GPU GMC performs corner selection and pyramidal Lucas-Kanade optical flow.
- GMC and YOLO tensor preprocessing are dispatched from separate single-thread
  workers for the same retained frame. GMC remains ordered across frames to
  preserve its temporal pyramid/point history; YOLO uses independent slot-owned
  command resources.
- GMC submits on Vulkan compute queue 0. YOLO preprocessing uses queue 1 when
  the selected queue family exposes it; a one-queue device falls back explicitly
  to queue 0. Queue host calls are synchronized briefly, while each stage waits
  on its own fence.
- Per-frame Vulkan timestamp queries report the GMC and YOLO GPU intervals and
  their measured overlap. Separate workers or queue handles are not treated as
  proof of overlap; a positive GPU overlap measurement is required.
- The active experimental selection target is 128 points / 128 flow records.
- CPU receives compact flow records for Rust similarity estimation and tracking;
  it does not receive a full luma frame for a CPU GMC fallback.
- CPU GMC fallback is disabled.
- Detector cadence is adaptive and independent of video display/capture cadence.
  Tracking advances between detector executions; detector reacquisition is
  triggered by track continuity loss or strong camera motion.

## Failure policy

- No CPU inference or CPU GMC fallback.
- No automatic model downgrade or silent backend substitution.
- No stale-frame replay or inference backlog.
- Accelerator/runtime errors stop the AI frame processor; preview and app
  responsiveness remain available.
- Restarting the source session reinitializes the same Vulkan/HTP path.

## Validation boundaries

Source implementation, CI build/tests, and physical-device verification are
separate evidence levels. A successful source edit or CI run does not prove
Fold 7 runtime behavior. Moving-camera aerial footage, thermal behavior,
end-to-end tracking quality, USB reconnect and screen-orientation behavior
remain device-validation items.
