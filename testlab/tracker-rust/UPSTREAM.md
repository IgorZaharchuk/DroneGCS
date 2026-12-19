# Test Lab Ultralytics Tracker extraction

This crate is isolated under Test Lab. It is not linked into the production DroneGCS app path.

## Upstream source

- Repository: https://github.com/ultralytics/inference
- Pinned commit: `85c0149ec0231663b033a855d2bca3e4b1d1cc60`
- Upstream crate version at the pinned commit: `0.0.71`
- License: GNU AGPL-3.0 (the repository root LICENSE is the corresponding license text).

Vendored algorithm files:
- `src/ultralytics_tracker.rs`: upstream `src/tracker/ultralytics_tracker.rs`, retained as source.
- `src/matching.rs`: upstream Jonker-Volgenant `assign`/ `lapjv` implementation, extracted from `src/tracker/matching.rs`.

The extraction intentionally excludes the general tracker dispatcher, other tracker families, model loading, ONNX Runtime, image/video I/O, and external ReID model support. Detector-native P3 descriptors are supplied by the existing LiteRT/HTP path.

## Current adaptation boundary

- `UltralyticsTracker` core and assignment solver are upstream source.
- Inputs are source-frame XYXY detections, classes, confidence values, and optional row-aligned 256-value P3 descriptors.
- PTS is used to derive elapsed frame time. Non-increasing PTS resets the tracker epoch.
- Camera-motion warp is currently identity. Upstream sparse optical-flow GMC is not yet ported; it will be added only after the Android Y-plane adaptation is validated.
- No second detector inference and no separate ReID model are used.
- This is a tracker-core extraction, not yet JNI-connected or wired into the visual comparison UI.

## Build locally

```sh
cargo test --manifest-path testlab/tracker-rust/Cargo.toml
cargo test --manifest-path testlab/tracker-rust/Cargo.toml --release
```
