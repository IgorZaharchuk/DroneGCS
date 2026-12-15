# AI engine architecture

The existing capture projects (`:libausbc`, `:libuvc`, and `:libnative`)
remain the only UVC capture implementation. AI modules must not depend on them.

## Modules

- `:ai-core`: source-independent frame, detector, and detection contracts.
- `:ai-preprocess`: stride-aware NV21/YUV_420_888 reading, configurable BT.601/BT.709 limited-range conversion, CHW RGB tensors, and bilinear letterbox resize with inverse coordinate mapping.
- `:ai-yolo`: explicit YOLO output tensor contracts, YOLOv5-style objectness and YOLOv8-style class-score decoding, coordinate mapping, and class-aware or class-agnostic NMS.
- `:ai-backend-litert`: LiteRT CompiledModel backend; YOLO11n requests Qualcomm NPU/HTP with automatic CPU fallback disabled. Initialization fails rather than silently switching to CPU; actual HTP partition execution still requires on-device Logcat verification.
- `:ai-backend-ncnn`: ncnn Vulkan/CPU execution foundation; inference is not yet connected.

## Models and export

The CI workflow exports the pinned Ultralytics YOLO11n COCO checkpoint to a
640x640 FP32 LiteRT model and places the generated `yolo11n.tflite` in the
app assets directory before Android compilation. The export script verifies
the exact model contract expected by the Kotlin adapter: NCHW RGB float32
input `[1,3,640,640]` and raw detection output `[1,84,8400]`.
The binary model is generated in CI and is not committed to the repository.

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

1. Keep the frame ownership/lifecycle contract stable and cover races with tests.
2. Validate real YOLO11n CPU inference and detections using the phone camera.
3. Add a timestamp-correct bounding-box overlay, then connect UVC frames without modifying capture, decode, or preview behavior.
4. Verify Qualcomm QNN/HTP partitioning on Galaxy Z Fold 7 from runtime logs (`DispatchDelegate` versus CPU/XNNPACK), then benchmark actual NPU latency and CPU fallback partitions.
5. Implement ncnn Vulkan/CPU using the same detector contract.
6. Benchmark detection quality, confidence, frame age, inference FPS, power and thermal behavior on Galaxy Z Fold 7. Select AI input dimensions and inference-rate defaults from those measurements.

## Native YOLO score reduction

For the YOLO11n channels-first output `[1,84,8400]`, the ARM NEON score reducer scans each class plane sequentially across candidates. It maintains per-candidate best scores and class indices in reusable output arrays, then compacts only candidates meeting the confidence threshold. Geometry mapping and NMS remain in Kotlin. The native path is used only for class-only, non-activated channels-first scores; all other model contracts retain the generic Kotlin decoder. The scalar native tail/fallback preserves first-class tie behavior and ignores non-finite scores. Performance claims require on-device profiling against the Kotlin baseline.
