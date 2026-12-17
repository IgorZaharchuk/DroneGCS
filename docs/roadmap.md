# Development roadmap

## Milestone 0 — project foundation
- [x] Create repository and document project scope.
- [ ] Create the Android Studio project and establish a reproducible Gradle build.
- [ ] Add a minimal Compose screen and app-level diagnostics.

## Milestone 1 — UVC capture proof of concept
- [x] Review the AUSBC candidate library and its Apache 2.0 license.
- [x] Verify USB host discovery and permission flow on the Galaxy S21+ using a UVC webcam.
- [ ] Enumerate format-specific capture descriptors, resolutions and frame intervals.
- [ ] Open the intended Walksnail HDMI capture adapter and display a stable preview.
- [x] Deliver frames to application code, not only to a preview surface.
- [ ] Record frame timestamps, measured FPS and dropped frames.
- [ ] Test reconnect, unplug, app background/foreground and repeated open/close.
- [x] Report the UVC format and dimensions accepted by the low-level camera API.
- [ ] Expose raw UVC Probe/Commit details and the selected frame interval.

See [video input detection and negotiation](video-input.md) for current behavior and limitations.

**Exit criteria:** repeatable capture from the intended HDMI-to-UVC adapter, with documented format/FPS and reliable frame delivery.

## Milestone 2 — video performance
- [ ] Measure capture-to-app and processing latency.
- [ ] Add frame-age monitoring and stale-frame rejection.
- [ ] Profile CPU, GPU, memory use, thermal behavior and battery drain.
- [ ] Compare pixel formats and copy/conversion paths.

## Milestone 3 — MAVLink telemetry
- [ ] Select and validate a maintained MAVLink library.
- [ ] Connect to ArduPilot SITL.
- [ ] Parse heartbeat, attitude, GPS, battery and vehicle status.
- [ ] Display telemetry without blocking the video pipeline.

## Milestone 4 — computer vision foundation
- [ ] Add a replaceable frame-processing interface.
- [ ] Integrate OpenCV only where useful.
- [ ] Benchmark inference runtimes and acceleration options on Snapdragon 8 Elite / Qualcomm HTP (Galaxy Z Fold 7).
- [x] Add a fixed MP4 release-video source and repeatable production HTP detector benchmark in Test Lab.
- [ ] Run the recorded-video benchmark on Galaxy Z Fold 7 and review detection quality for people and vehicles; keep S21+ as secondary compatibility hardware only.
- [ ] Add a separate tracking evaluation for target ID continuity, temporary occlusion and reacquisition; detector-only results do not satisfy this criterion.

## Milestone 5 — integrated ground station
- [ ] Flight display and status presentation.
- [ ] Map and mission functionality.
- [ ] Configuration and diagnostics.
- [ ] Define and test safety behavior before considering any command or guidance features.

Primary AI qualification hardware is Samsung Galaxy Z Fold 7 (SM-F966B, Snapdragon 8 Elite / Adreno 830, Android 17); Galaxy S21+ (Exynos 2100) is secondary compatibility hardware, not the performance baseline. Latest on-device UVC measurements on the Fold 7: 1920x1080 NV21, observed capture 36.1 FPS despite a negotiated 60 FPS interval, AI 21.8 FPS, HTP run 39.56 ms, detector E2E 46.86 ms and callback-to-result age 59.9 ms. A separate Camera2 run reached 61.3 capture / 45.5 AI FPS but reported 105.1 ms frame age, mostly sensor-to-analyzer delay. These are different workloads and must not be compared as if equivalent. Full stage breakdown and limitations are in [AI engine architecture](ai-architecture.md).

The current fixed replay asset is the [Testvideo GitHub release](https://github.com/IgorZaharchuk/DroneGCS/releases/tag/Testvideo). Test Lab downloads and verifies the pinned MP4, decodes it with Android MediaCodec, and feeds NV21 frames to the production 960x960 Vulkan-to-HTP detector. The benchmark measures detector throughput and stage latency; it does not pace frames at the clip's nominal frame rate and does not measure live capture latency or tracking quality. See [AI engine architecture](ai-architecture.md) for the exact path and limitations.

## Out of scope for the first prototype

- Autonomous flight or obstacle-avoidance commands.
- Replacing ArduPilot stabilization or failsafes.
- Assuming monocular video provides reliable metric depth.
