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
- [ ] Benchmark inference runtimes and acceleration options on Exynos 2100.
- [ ] Add recorded-video test cases and repeatable performance reports.

## Milestone 5 — integrated ground station
- [ ] Flight display and status presentation.
- [ ] Map and mission functionality.
- [ ] Configuration and diagnostics.
- [ ] Define and test safety behavior before considering any command or guidance features.

## Out of scope for the first prototype

- Autonomous flight or obstacle-avoidance commands.
- Replacing ArduPilot stabilization or failsafes.
- Assuming monocular video provides reliable metric depth.
