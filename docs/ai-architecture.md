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

NV21 is not part of the DroneGCS frame contract: it has no PixelFormat value,
reader branch, preprocessing API, repack path, or HTP entry point. Active
CameraX and file sources provide three-plane YUV_420_888; the UVC AI source
provides packed YUYV. Any format conversion performed internally by a
third-party USB preview library is outside the AI pipeline and must not be
reintroduced as an AI input or intermediate buffer.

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
and video-file paths use YUV_420_888 -> Vulkan -> FastRPC HTP. The file display
and AI decoder are currently separate playback/decode components; this is a
known implementation detail and does not change the AI pixel-format contract.

## GMC and tracking

- GPU GMC performs corner selection and pyramidal Lucas-Kanade optical flow.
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
