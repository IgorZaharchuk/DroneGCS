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
6. Benchmark on Galaxy Z Fold 7 before selecting defaults.
