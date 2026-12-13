# AI engine architecture

The existing capture projects (`:libausbc`, `:libuvc`, and `:libnative`)
remain the only UVC capture implementation. AI modules must not depend on them.

## Modules

- `:ai-core`: source-independent frame, detector, and detection contracts.
- `:ai-preprocess`: stride-aware NV21/YUV_420_888 reading, configurable BT.601/BT.709 limited-range conversion, CHW RGB tensors, and bilinear letterbox resize with inverse coordinate mapping.
- `:ai-yolo`: model-output decoding, coordinate mapping, and NMS.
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

## Implementation order

1. Stabilize and test the frame contract.
2. Implement NV21 and YUV_420_888 preprocessing with stride-aware tests.
3. Add YOLO output decoding and NMS.
4. Implement LiteRT/QNN and ncnn adapters independently.
5. Connect CameraX first, then adapt UVC frames without changing capture/preview.
6. Benchmark on Galaxy Z Fold 7 before selecting AI input-size and inference-rate defaults.
