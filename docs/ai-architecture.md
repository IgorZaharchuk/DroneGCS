# AI engine architecture

The existing capture projects (`:libausbc`, `:libuvc`, and `:libnative`)
remain the only UVC capture implementation. AI modules must not depend on them.

## Modules

- `:ai-core`: source-independent frame, detector, and detection contracts.
- `:ai-preprocess`: stride-aware NV21/YUV_420_888 reading, configurable BT.601/BT.709 limited-range conversion, CHW RGB tensors, and bilinear letterbox resize with inverse coordinate mapping.
- `:ai-yolo`: explicit YOLO output tensor contracts, YOLOv5-style objectness and YOLOv8-style class-score decoding, coordinate mapping, and class-aware or class-agnostic NMS.
- `:ai-backend-litert`: LiteRT with Qualcomm QNN/HTP execution.
- `:ai-backend-ncnn`: ncnn Vulkan/CPU execution.

The app connects the existing UVC output and a temporary CameraX source to the
same `VideoFrame` contract. The phone-camera test source is only an input
adapter, not a second capture engine.

## Independent video and inference pipelines

The on-screen video path has priority and preserves the best format supported
by the complete HDMI/UVC/display chain. The target is full-frame 1920x1080 at
60 FPS (1080p60); this is a target, not a claim that the currently tested
capture adapter has already demonstrated 60 FPS. The existing verified mode
is 1920x1080 at 30 FPS. Do not reduce preview resolution, crop the displayed
frame, or throttle preview to satisfy AI inference.

AI inference is a separate, best-effort consumer of captured frames. It may
choose its own model input dimensions, tensor format, and inference rate
according to detection quality and device load. If inference cannot keep up,
drop stale AI frames and process the newest available frame; never queue an
unbounded backlog and never block UVC capture, decoding, or display. Prefer
reducing AI inference frequency before changing its input dimensions. Model
input sizing (including 640, 960, or 1280 square inputs) remains an empirical
benchmark decision and must not be hardcoded as a video-preview setting.

Each inference result must retain the source frame timestamp, in addition to
inference start and completion timestamps, so detections and overlays can be
associated with the frame that produced them rather than the time inference
finished.

## Frame ownership and latency

A `VideoFrame` exposes the original plane layout, row stride, pixel stride,
and monotonic source timestamp. The source owns its buffers until `close()`;
the consumer must close every accepted or dropped frame. The pipeline will
use a bounded latest-frame policy so inference cannot build an unbounded
queue or block the UVC callback.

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

The backend adapter must match this contract to the actual exported model.
Other output structures (multi-head/anchor outputs, segmentation, pose, OBB,
or model-specific decoded outputs) require explicit adapters rather than
implicit shape guessing.

## Current prototype status

- `ai-core`: source-independent frame/result contracts and the bounded latest-frame processor are implemented.
- `ai-preprocess`: stride-aware YUV readers, color conversion, letterbox transforms and tests are implemented.
- The CameraX test activity feeds phone-camera frames into the same frame contract and reports pipeline throughput. It currently uses a diagnostic probe detector; it does not load a model or perform inference.
- `ai-yolo`: backend-independent decoding and NMS are implemented and covered by unit tests. No model is loaded yet.
- `ai-backend-litert` and `ai-backend-ncnn` remain module foundations; real backend inference remains to be implemented.
- Existing UVC capture and preview remain separate and unchanged.

## Implementation order

1. Keep the frame ownership/lifecycle contract stable and cover races with tests.
2. Implement and validate the model-specific output adapter against the actual exported YOLO model.
3. Implement LiteRT/QNN inference and verify actual HTP execution on Galaxy Z Fold 7.
4. Implement ncnn Vulkan/CPU using the same detector contract.
5. Route UVC frames into the AI consumer without modifying capture, decode or preview behavior.
6. Benchmark detection quality, confidence, frame age, inference FPS, power and thermal behavior on Galaxy Z Fold 7. Select AI input dimensions and inference-rate defaults from those measurements.
