# AI engine architecture

## Target platform and responsibility boundary

Primary qualification device: Samsung Galaxy Z Fold 7 (SM-F966B), Snapdragon 8
Elite, Adreno GPU, Qualcomm HTP, arm64-v8a, Android 17. Galaxy S21+ is
secondary compatibility hardware, not the performance baseline.

The phone is a perception and operator-assistance companion. ArduPilot remains
responsible for stabilization, EKF/navigation state, motor outputs, arming
checks and configured failsafes. This AI integration does not change MAVLink,
Guided control or flight-critical responsibilities.

## Production pipeline

The production UVC AI path is deliberately fixed to one model and one
accelerator configuration. There is no model selector.

1. UVC delivers packed NV21 frames through the existing capture path.
2. The preview remains independent of AI processing.
3. AI uses LatestFrame scheduling: stale frames are replaced, never queued.
4. Vulkan performs NV21 preprocessing and letterbox conversion. The path uses
   direct buffers, does not create a Bitmap intermediate and avoids a heap
   ByteArray staging copy.
5. One FastRPC copy transfers the prepared tensor to Qualcomm HTP.
6. YOLO26n W8A8 1280 performs detection and exposes detector-native P3 features
   from the same inference.
7. Vulkan GPU GMC detects/selects corners and runs pyramidal LK.
8. Only compact valid GPU flow pairs are passed to Rust. Rust performs the
   similarity RANSAC fit and Ultralytics-compatible tracking.
9. Results retain source timestamps and are drawn over the independent preview.

### Model and tensor contract

- Model: YOLO26n W8A8, input 1280x1280.
- Input shape: [1,3,1280,1280].
- Detection output: [1,84,33600].
- P3 output: [1,64,160,160].
- Recorded P3 quantization: INT8, scale 0.020, zero-point -114.
- Runtime: Qualcomm HTP via QNN/LiteRT, performance mode BURST, VTCM MAX.
- CPU inference fallback: disabled.
- FastRPC one-copy: selected.
- Zero-copy: not implemented or selected.
- YOLO11n model, assets, export path, model switch and selector: removed.

The exported graph uses the documented FP32 graph boundary with internal
W8A8 quantized execution. Runtime initialization must verify the actual HTP,
FastRPC and P3 contract; a successful model load alone is not proof of
accelerator execution.

### Preprocessing and decoding

- Input: direct packed NV21 buffer.
- Vulkan preprocessing; no Bitmap intermediate.
- Letterbox target: 1280x1280, padding value 114/255.
- Tensor layout: CHW FP32 at the graph boundary.
- Decoder: channels-first, center XYWH boxes, normalized coordinates,
  class scores only, score activation NONE, COCO 80 labels.
- Current detector thresholds: confidence 0.25, recovery candidate floor
  0.065, NMS IoU 0.45, maximum 100 detections, class-aware NMS.
- P3 descriptors: four sampled points x 64 channels = 256 values per detection.
  P3 is sampled from the same inference; no second model inference is allowed.

## GPU GMC production configuration

The selected configuration is the Fold 7 Test Lab candidate that passed the
interleaved A/B quality gate:

- Half-scale grayscale.
- Maximum 400 corners; quality threshold 0.01.
- Candidate scratch capacity 32768.
- Fused bitonic corner selection, 256 lanes, top-400.
- Pyramid up to four images (three levels above the base).
- Scharr gradients.
- Lucas–Kanade window 21x21, up to 30 iterations, epsilon 0.01.
- Workgroup size 128.
- Tile mode 3: reuse unchanged integer-origin tiles and incrementally update
  one-pixel integer-origin shifts; full refresh for larger shifts.
- Shared-tree reductions.
- Scalar tile loads; vectorized loads disabled.
- Early-exit disabled.
- Subgroup LK disabled.
- Existing Vulkan runtime/device/queue is reused; no third Vulkan runtime.

The CPU does not perform corner detection, corner sorting or LK. It receives
only the compact final flow records (up to 400 records of
[srcX,srcY,dstX,dstY,valid]) required by Rust RANSAC. Rust fits the similarity
transform with the existing 3 px half-resolution threshold, 0.99 confidence
and up to 2000 hypotheses with adaptive reduction.

CPU GMC fallback is disabled. The Rust production update API does not accept a
full luma frame; it requires GPU flow. If GPU GMC completes but produces too
few valid LK pairs, that frame's tracking output is suppressed, tracker/GMC
temporal state is reset and the same GPU path is re-primed on a fresh frame.
If GPU dispatch, HTP inference, Vulkan preprocessing, P3 sampling or native
tracking fails, the production AI frame processor stops and releases the
session. No CPU fallback, alternate model or silent algorithm substitution is
permitted. The UVC preview remains active. Recovery requires restarting the
UVC AI session and reinitializes the same HTP/Vulkan path.

## Test Lab evidence and limitations

The selected GPU GMC optimization was benchmarked on the Galaxy Z Fold 7
(SM-F966B, Android 17) using testvideo-v1.mp4, an elevated static CCTV-style
urban intersection clip. The interleaved baseline/candidate test reported:

- Candidate: combined tile reuse + incremental update, workgroup 128.
- flowDelta mean/max: 0.0000 / 0.0001 px.
- validMismatch: 0; sourceMax: 0; coverageMismatch: false.
- RANSAC warp delta: 0; iteration counts matched.
- LK p50: 10.620 ms baseline -> 5.915 ms candidate (44.3% lower).
- GMC wall p50: 13.064 ms baseline -> 8.268 ms candidate.

This validates the tested clip and benchmark conditions, not every moving-UAV
scene or the complete production integration. Moving-camera aerial footage,
production-device timing, thermal behavior and end-to-end tracking quality
remain release gates.

Test Lab retains YOLO26n FP32 and W8A8 comparison profiles at 960 and 1280.
Those are test-only alternatives; production remains YOLO26n W8A8 1280.

## Failure policy and release gates

- No CPU GMC, CPU inference or CPU preprocessing fallback.
- No automatic model downgrade or tracker/algorithm substitution.
- No stale-frame replay or inference backlog.
- Accelerator/runtime errors stop the AI frame processor; preview and app
  responsiveness remain available.
- Restarting the UVC AI session reinitializes the same accelerator path.
- Insufficient valid GPU flow suppresses that frame and re-primes temporal
  state; it does not switch to CPU GMC.

Before production release, verify CI build/tests, HTP BURST + VTCM MAX,
FastRPC one-copy, Vulkan GMC on the Fold 7, GPU flow consumption by the Rust
tracker, fail-stop behavior, same-path session restart and moving-camera
footage. Static CCTV replay is not operational UAV validation.
