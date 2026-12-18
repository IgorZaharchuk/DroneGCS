# AI engine architecture

The existing capture projects (`:libausbc`, `:libuvc`, and `:libnative`)
remain the only UVC capture implementation. AI modules must not depend on them.

## Modules

- `:ai-core`: source-independent frame, detector, and detection contracts.
- `:ai-preprocess`: stride-aware NV21/YUV_420_888 reading, configurable BT.601/BT.709 limited-range conversion, CHW RGB tensors, and bilinear letterbox resize with inverse coordinate mapping.
- `:ai-yolo`: explicit YOLO output tensor contracts, YOLOv5-style objectness and YOLOv8-style class-score decoding, coordinate mapping, and class-aware or class-agnostic NMS.
- `:ai-backend-litert`: LiteRT CompiledModel backend; YOLO11n requests Qualcomm NPU/HTP with automatic CPU fallback disabled. Initialization fails rather than silently switching to CPU; actual HTP partition execution still requires on-device Logcat verification.
- `:ai-backend-ncnn`: ncnn Vulkan/CPU execution foundation; inference is not yet connected.

## Heterogeneous compute and source strategy

Camera2 and USB/UVC are equal first-class video sources behind the same
source-independent `VideoFrame` contract. The Galaxy Z Fold 7 (SM-F966B, Snapdragon 8 Elite, Adreno 830) is the
primary development and qualification device. The Galaxy S21+ (Exynos 2100)
is secondary compatibility hardware only; it must not constrain architecture
or performance targets. Camera2 on the Fold 7
is the primary live test source while the VRX is unavailable; the UVC adapter,
NV21 intake, lifecycle and preprocessing path continue to be developed in
parallel. A Camera2-only optimization is not considered proof of equivalent
UVC performance.

The compute engine is heterogeneous rather than GPU-only or NEON-only:

- ARM NEON is a production backend for operations where its measured latency
  and CPU cost are better than the alternatives; scalar code remains the
  correctness reference and portable fallback.
- GPU/Vulkan is a candidate backend for YUV conversion, resize/letterbox and
  other parallel image transforms. It must be compared end-to-end, including
  upload, synchronization and readback/copy costs.
- Qualcomm HTP/NPU is the primary neural-network inference accelerator.
- CPU handles orchestration, source ownership, scheduling and work that is
  cheaper or more appropriate on general-purpose cores.

Backend selection is per operation and based on measured latency, image
parity, CPU/GPU/NPU load, thermal behavior and power. GPU work is confined to
the AI branch initially; it must not replace or delay the existing preview
surface path. If NEON wins for a stage, keep using NEON. If GPU wins, use it
without forcing unrelated stages onto the GPU.

Both source adapters target 1920x1080 at 60 FPS when the hardware and complete
capture chain support that mode. The target is strict for qualification:
report the actual negotiated mode and do not silently substitute a lower
resolution or frame rate.

## Models and export

The CI workflow exports the pinned Ultralytics YOLO11n COCO checkpoint to
FP32 LiteRT profiles at 960x960 and 1280x1280. The production diagnostic
defaults to 960x960; its expected raw output is `[1,84,18900]` (84 x 18,900
values). The 1280 profile is a separate benchmark candidate, not an automatic
fallback. The binary model is generated in CI and is not committed to the
repository. Keep model input/output dimensions synchronized with the export
workflow and Kotlin adapter; do not reintroduce the retired 640x640 profile without a new measured reason.

YOLO11 is distributed by Ultralytics under AGPL-3.0 by default, including
pretrained checkpoints. Review the model license before redistributing builds
or using it in a closed-source product; Ultralytics offers a separate
Enterprise license.

## Independent video and inference pipelines

The on-screen video path has priority and preserves the best format supported
by the complete HDMI/UVC/display chain. The target is full-frame 1920x1080 at
60 FPS (1080p60); this is a target, not a claim that the currently tested
capture adapter has already demonstrated 60 FPS. The existing verified mode
is 1920x1080 at 30 FPS. Do not reduce preview resolution, crop the displayed
frame, or throttle preview to satisfy AI inference.

AI inference is a separate, best-effort consumer. It may choose its own model
input dimensions, tensor format, and inference rate according to detection
quality and device load. If inference cannot keep up, drop stale AI frames and
process the newest available frame; never queue an unbounded backlog and never
block UVC capture, decoding, or display. Prefer reducing inference frequency
before changing its input dimensions. Model input sizing (including the current 960 and 1280 square profiles) remains an empirical benchmark decision and must not be
hardcoded as a video-preview setting.

Each inference result retains the source frame timestamp, in addition to
inference start and completion timestamps, so detections and overlays can be
associated with the frame that produced them rather than the time inference
finished.

## Frame ownership and latency

A `VideoFrame` exposes the original plane layout, row stride, pixel stride,
and monotonic source timestamp. The source owns its buffers until `close()`;
the consumer must close every accepted or dropped frame. The pipeline uses a
bounded latest-frame policy so inference cannot build an unbounded queue or
block the camera callback.

Bitmap is not part of the public API. Backend-specific tensor copies may still
be required; zero-copy is not assumed.

## YOLO output contract

Backends expose raw model output as a `YoloOutputTensor` and supply an
explicit `YoloDecoderConfig`; the decoder does not guess model variants from
a filename. The config describes tensor layout, box encoding, coordinate
units, class count, score activation, and whether objectness is present.
Current decoding supports single-batch rank-2/rank-3 tensors, the common
YOLOv8-style `4 + classes` head, and YOLOv5-style `5 + classes` head.
Decoded boxes are mapped through the exact preprocessing letterbox transform
to normalized source-frame coordinates before NMS. NMS can be class-aware
(default) or class-agnostic.

The YOLO11n adapter explicitly matches the exported model's verified
`[1,84,18900]` output: channels-first, center/width/height boxes in model
pixels, 80 class scores, and no additional objectness channel.

## Current prototype status

- `:ai-core`: source-independent frame/result contracts and the bounded latest-frame processor are implemented.
- `:ai-preprocess`: stride-aware YUV readers, color conversion, letterbox transforms and tests are implemented.
- `:ai-yolo`: backend-independent decoding and NMS are implemented and covered by unit tests.
- `:ai-backend-litert`: YOLO11n COCO inference uses LiteRT CompiledModel with Qualcomm NPU/HTP requested and automatic CPU fallback disabled. The generated model's input/output contract is checked during CI export. `native` timing reports LiteRT's native graph execution interval; it does not by itself prove HTP delegation.
- The CameraX test activity requests the best advertised back-camera frame-rate range reaching 60 FPS for both Preview and ImageAnalysis. It reports measured analysis/capture FPS, completed AI FPS, replaced AI frames, frame age, inference latency, and detections. This request is not a guarantee of 60 FPS; actual rates must be verified on device. Bounding-box overlay is asynchronous, so timestamp-matched presentation remains a follow-up.
- `:ai-backend-ncnn` remains a module foundation; real inference is not yet implemented.
- Existing UVC capture and preview remain separate and unchanged.

## Implementation order

1. Keep the frame ownership/lifecycle contract stable and cover scheduling,
   rejection and close races with tests.
2. Use Camera2 on Galaxy Z Fold 7 as the primary live test source; keep S21+ as secondary compatibility hardware only. Verify the
   actual 1920x1080@60 capture/analysis profile and measure the complete
   preprocessing-to-inference path.
3. Add a GPU/Vulkan preprocessing candidate to the shared engine and compare
   it with scalar and ARM NEON on the same Camera2 frames. Keep the fastest
   quality-equivalent path for each stage; do not assume GPU wins.
4. Develop and validate the USB/UVC adapter and NV21 preprocessing in parallel.
   Run the same backend comparisons and ownership tests on UVC frames without
   changing the preview/capture path.
5. Make detection presentation timestamp-aware so results are associated with
   the source frame that produced them.
6. Verify Qualcomm QNN/HTP partitioning on Galaxy Z Fold 7 from runtime logs
   (`DispatchDelegate` versus CPU/XNNPACK), then benchmark actual NPU
   latency and any fallback partitions.
7. Use the fixed Testvideo replay for repeatable detector throughput and
   stage-latency comparisons; separately validate detection quality and
   confidence on representative people/vehicle frames. The replay is not a
   tracking benchmark. Select AI input dimensions (960 and 1280 profiles) and
   inference-rate defaults from on-device measurements of latency, power and
   thermal behavior.


## On-device benchmark snapshot (17 December 2026)

Primary qualification device: Samsung Galaxy Z Fold 7 (SM-F966B), Snapdragon
8 Elite / Adreno 830, Android 17. These are observed measurements, not guaranteed
performance targets. The Galaxy S21+ with Exynos 2100 is not the reference
platform for AI performance qualification.

### USB/UVC + Qualcomm HTP

A 1920x1080 NV21 UVC stream was negotiated through the HDMI capture adapter.
The adapter reported a 60 FPS Probe/Commit interval, while the observed frame
arrival rate in this run was 36.1 FPS. The test scene was a static street image
shown on a laptop display; it validates the detector path, not object tracking.

- Capture: 36.1 FPS; median frame interval 27.4 ms; no reported long gaps.
- AI: 21.8 completed inferences/s; 1,343 processed and 1,639 replaced frames.
- Callback-to-result age: 59.9 ms.
- HTP run: 39.56 ms; Vulkan preprocessing: 1.48 ms; input write: 1.19 ms;
  output read: 0.69 ms; decode wall time: 3.73 ms.
- Detector E2E: 46.86 ms. Reduced-copy contract: one copy to HTP input,
  no FloatArray input path, no CPU fallback reported.

The 60 FPS negotiated interval is not evidence of 60 FPS delivered frames.
The measured 36.1 FPS is the observed rate for this adapter/source setup.

### Camera2 + Qualcomm HTP

A separate phone-camera run measured 61.3 capture FPS and 45.5 AI FPS.
Reported frame age was 105.1 ms, including 75.3 ms from sensor to analyzer;
HTP inference was 19.2 ms. Stage instrumentation reported prep 10.0 ms,
write 0.8 ms, run 13.0 ms, read 4.0 ms, and decode 1.4 ms. These stage
measurements and the backend-reported inference interval use different timing
boundaries and must not be summed as if they were the same metric.

This result demonstrates throughput, not low end-to-end latency: frame age
was about 105 ms, with sensor-to-analyzer delay dominating. Thermal status was
reported as SEVERE during the run, but throttling was not independently proven.

### Interpretation and next optimization

The UVC run shows HTP execution dominates the detector cycle; preprocessing,
input transfer, output read and decode are comparatively small. Therefore the
next optimization stage targets the model and HTP execution (including reduced
precision such as W8A16, subject to detection-quality validation), not a second
Vulkan preprocessing pipeline. The camera result also shows that capture FPS,
AI FPS and frame age must always be reported separately.

The repeatable Testvideo MP4 benchmark is a separate offline/replay workload.
Its CI build must pass and the benchmark must run on the Fold 7 before its
results are added here. Detector throughput alone does not establish people /
vehicle detection quality, temporal tracking, target-ID persistence or
obstacle avoidance.


## Production HTP profile and next stage (18 December 2026)

The production UVC detector is configured for **YOLO11n FP32, 960x960,
HTP BURST, VTCM MAX**, using the qualified Vulkan CHW FP32 preprocessing
and FastRPC one-copy input path. In the detector constructor,
`htpVtcmSizeMb = -1` selects explicit MAX; `0` means the backend default
(skip the VTCM setter), not an explicit zero-sized VTCM allocation.
The production model remains `yolo11n-960.tflite`; W16A32 and 1280x1280
remain non-production benchmark candidates.

The 18 December Test Lab replay completed all eight 960/1280 FP32/W16A32
and VTCM DEFAULT/MAX profiles on the Galaxy Z Fold 7, with 960 measured
frames per profile after 30 warmup frames. Every profile passed the
same-size FP32 agreement gate at IoU >= 0.95 (100% precision/recall and
0.00 confidence delta in this replay); this is a consistency comparison,
not ground-truth mAP. The report confirmed the intended non-CPU HTP path,
FastRPC input/output, one HTP input copy, Vulkan parity and no CPU fallback.
Because the phone was charging and thermally heated during the sequence,
the measurements are not a controlled cool-start A/B comparison. FP32
960 VTCM MAX is adopted as the production profile by engineering decision;
the observed latency differences are small and should not be attributed
solely to VTCM without a thermally controlled repeat.

**Next implementation stage: Target Lock MVP**, not another round of
preprocessing or model-size tuning. Add source-independent target state and
tracking contracts in `:ai-core`, then connect detector results to
operator-selected target initialization, temporal tracking, LOST /
REACQUIRED state transitions and timestamp-matched overlay. Keep detector
re-detection available after track loss. Do not send flight commands in
this stage: guidance and MAVLink remain later, separately gated work.

## Native YOLO score reduction

For the YOLO11n channels-first output, the ARM NEON score reducer scans each class plane sequentially across candidates. It maintains per-candidate best scores and class indices in reusable output arrays, then compacts only candidates meeting the confidence threshold. Geometry mapping and NMS remain in Kotlin. The native path is used only for class-only, non-activated channels-first scores; all other model contracts retain the generic Kotlin decoder. The scalar native tail/fallback preserves first-class tie behavior and ignores non-finite scores. Performance claims require on-device profiling against the Kotlin baseline.

## Fold 7 memory-sharing qualification

The following Vulkan-to-HTP sharing routes were tested on the Galaxy Z Fold 7
(SM-F966B, Adreno 830, Android 17) with the Qualcomm Dispatch 2.4.1 setup and
are not production candidates for this configuration:

- **AHardwareBuffer → LiteRT Dispatch:** rejected because the Dispatch input
  and output requirements advertise FastRPC and DMA-BUF, not AHWB.
- **FastRPC FD → Vulkan opaque-FD import:** rejected because the FastRPC FD
  has no Vulkan-compatible memory type on this device.
- **DMA-BUF heap → Vulkan import:** system-heap allocation succeeds, but the
  device does not advertise `VK_EXT_external_memory_dma_buf`; the Vulkan
  import route is unavailable.

These results rule out the tested sharing mechanisms, not every possible
shared-memory design on every Qualcomm device. Do not retry these probes
without a changed driver/runtime capability or a new documented API contract.
Do not use private native-handle extraction, guessed FD passing, or
`CreateFromHostMemory` as a substitute for a supported Dispatch input type.

The current engineering direction is reduced-copy, not a claim of zero-copy:
Vulkan preprocessing with explicit readback followed by one copy into a
qualified managed FastRPC/DMA-BUF input, and NEON preprocessing directly into
a managed input where supported. Managed TensorBuffer `Lock/Unlock` success
does not by itself prove that the runtime avoids internal staging copies.
Output mapping and copy behavior must be qualified separately.

The Test Lab no longer exposes the rejected AHWB, FastRPC-import, and
DMA-BUF-import probes as routine tests. Their conclusions are retained here.
