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
source-independent `VideoFrame` contract. Camera2 on the Galaxy Z Fold 7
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
workflow and Kotlin adapter; do not rely on stale 640x640 assumptions.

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
before changing its input dimensions. Model input sizing (including 640, 960,
or 1280 square inputs) remains an empirical benchmark decision and must not be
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
`[1,84,8400]` output: channels-first, center/width/height boxes in model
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
2. Use Camera2 on Galaxy Z Fold 7 as the primary live test source. Verify the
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

## Native YOLO score reduction

For the YOLO11n channels-first output `[1,84,8400]`, the ARM NEON score reducer scans each class plane sequentially across candidates. It maintains per-candidate best scores and class indices in reusable output arrays, then compacts only candidates meeting the confidence threshold. Geometry mapping and NMS remain in Kotlin. The native path is used only for class-only, non-activated channels-first scores; all other model contracts retain the generic Kotlin decoder. The scalar native tail/fallback preserves first-class tie behavior and ignores non-finite scores. Performance claims require on-device profiling against the Kotlin baseline.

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
