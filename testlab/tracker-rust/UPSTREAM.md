# Shared Ultralytics Tracker core

This crate is the shared native tracker core used by Test Lab and the production DroneGCS app. The Test Lab JNI adapter and production JNI adapter call the same Rust implementation.

## Upstream source

- Repository: https://github.com/ultralytics/inference
- Pinned commit: `85c0149ec0231663b033a855d2bca3e4b1d1cc60`
- Upstream crate version at the pinned commit: `0.0.71`
- License: GNU AGPL-3.0 (the repository root LICENSE is the corresponding license text).

Vendored algorithm files:
- `src/ultralytics_tracker.rs`: upstream `src/tracker/ultralytics_tracker.rs`, retained as source.
- `src/matching.rs`: upstream Jonker-Volgenant `assign`/`lapjv` implementation, extracted from `src/tracker/matching.rs`.

The extraction excludes the general tracker dispatcher, other tracker families, model loading, ONNX Runtime, image/video I/O, and external ReID model support.

## Current integration

- Android JNI exports are exposed through `UltralyticsTrackerNative.java`; the Kotlin `UltralyticsTrackerSession` owns the native handle and serializes access.
- The JNI library is built for `aarch64-linux-android`; Test Lab and Production package their respective JNI adapters against the same Rust crate.
- Inputs are source-frame XYXY tracker rows, low-score NMS rows, loose-NMS recovery rows, classes, confidence values, PTS nanoseconds, a borrowed direct Y-plane ByteBuffer with row stride, and optional row-aligned P3 descriptors.
- Each descriptor is 256 FP32 values (four sampled P3 points × 64 channels). The upstream tracker normalizes the full descriptor and pools each group of four adjacent values to its 64-value scene-relative feature vector.
- Timestamp deltas come from source PTS. Non-increasing PTS resets the tracking epoch.
- The wrapper uses the upstream tracker thresholds `low=0.1`, `new=0.25`, `max_age=10s`; the detector confidence threshold is passed to the tracker.
- No second detector inference and no separate ReID model are used.

## Implementation and validation status

- Sparse optical-flow GMC is ported from the pinned upstream implementation and borrows the NV21/YUV luma plane from a direct ByteBuffer (no full-frame Java byte-array copy, RGB or Bitmap conversion). It estimates a similarity warp with pyramidal Lucas–Kanade flow and RANSAC; validation against synthetic motion and Fold 7 video remains required.
- Tracker association receives low-score NMS rows down to 0.065. A separate loose-NMS set (IoU 0.8, capped at 300) is passed to the upstream lost-box recovery path; the normal NMS contract remains IoU 0.45/max 100.
- Visual playback, YOLO11n-vs-YOLO26n tracker comparison and track-quality evaluation remain pending.
- No production detector, preview, navigation, guidance or MAVLink behavior is changed.

## Build and tests

```sh
cargo test --manifest-path testlab/tracker-rust/Cargo.toml
cargo build --manifest-path testlab/tracker-rust/Cargo.toml --release --target aarch64-linux-android
```

CI runs the host Rust unit tests, builds the Android arm64 JNI library, and builds the Test Lab APK. A Fold 7 run is still required to validate the JNI smoke test on-device.
