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
- [ ] Preserve the independent 1080p preview path while AI processes only the newest available frame; never queue stale frames or let inference block capture, decode or rendering.

## Milestone 3 — MAVLink telemetry
- [ ] Select and validate a maintained MAVLink library.
- [ ] Connect to ArduPilot SITL.
- [ ] Parse heartbeat, attitude, GPS, battery and vehicle status.
- [ ] Display telemetry without blocking the video pipeline.
- [ ] Verify the actual bidirectional MAVLink transport and its loss/reconnect behavior independently from the RC control link.

## Milestone 4 — computer vision foundation
- [ ] Add a replaceable frame-processing interface.
- [ ] Integrate OpenCV only where useful.
- [ ] Benchmark inference runtimes and acceleration options on Snapdragon 8 Elite / Qualcomm HTP (Galaxy Z Fold 7).
- [x] Add a fixed MP4 release-video source and repeatable production HTP detector benchmark in Test Lab.
- [ ] Run the recorded-video benchmark on Galaxy Z Fold 7 and review detection quality for people and vehicles; keep S21+ as secondary compatibility hardware only.
- [ ] Add a separate tracking evaluation for target ID continuity, temporary occlusion and reacquisition; detector-only results do not satisfy this criterion.
- [x] Fix production detector to YOLO26n W8A8 1280 on Qualcomm HTP; remove the previous YOLO11n model, selector, export/staging and obsolete phone-camera test path. Validate detection quality and tracking on representative moving-camera flight footage before release.
- [ ] Develop target-lock behavior: select a detected object, initialize tracking, maintain target ID/state, detect loss and reacquisition, and show lock/lost status in the preview.
- [ ] Extend perception in separately evaluated stages: relevant people/vehicles/bicycles and airborne objects; obstacle awareness including thin and large obstacles; free-space/unknown-space estimation. Do not treat unknown or unobserved regions as safe.
- [ ] Evaluate additional sensors as independent inputs to perception/guidance. Current vehicle setup includes the downward MTF-02P optical-flow/range sensor; a forward MicoAir MT-06 rangefinder is planned. Verify exact interfaces, configuration, units and data freshness from the actual hardware before integration. GPS and flight-controller barometer remain vehicle telemetry sources.

## Milestone 5 — integrated ground station and Guided control
- [ ] Build the flight display, vehicle status presentation, map/mission functions, configuration and diagnostics.
- [ ] Keep the physical RC transmitter as the pilot's primary control and intervention path.
- [ ] Add a dedicated physical transmitter switch to request Guided ON/OFF. The switch is the pilot's explicit authorization for phone-side guidance; the phone must not independently enable Guided against the switch state.
- [ ] Verify the switch channel mapping, ArduPilot mode mapping, RC override/priority behavior and actual firmware configuration in SITL and then on the vehicle. Do not assume a particular RC channel or failsafe behavior until verified.
- [ ] Implement a MAVLink mode-state monitor and a **Guided Control Gate**. Permit movement setpoints only when the physical switch requests Guided, telemetry confirms the vehicle is actually in Guided, the MAVLink link is healthy, and all required health/arming/state checks pass.
- [ ] When Guided is not authorized or not confirmed, send no phone-generated movement setpoints. On switch OFF, stop guidance setpoints and verify transition to the configured pilot-controlled mode.
- [ ] Keep manual RC control and Guided setpoint control as distinct command paths. Do not continuously mix virtual-stick/RC-axis commands with Guided velocity, position or attitude targets.
- [ ] In Guided, let the phone send bounded high-level MAVLink setpoints (initially carefully limited velocity/position commands); ArduPilot remains responsible for stabilization, EKF/navigation state, motor outputs and flight-critical safety functions.
- [ ] Add explicit limits and validation for speed, altitude, acceleration, command freshness, setpoint timeout and permitted operating states. Select the exact MAVLink message types and coordinate frames only after confirming ArduPilot firmware support and vehicle configuration.
- [ ] Define and test pilot takeover, Guided disable, stale-command rejection, phone/app crash, video loss, target loss, MAVLink loss/reconnect, RC loss and autopilot failsafe behavior. Loss of phone-side perception or communication must never leave an indefinitely repeated stale command in effect.
- [ ] Validate the configured ArduPilot Guided timeout and RC failsafe. The RC transmitter remains the pilot's authority; test the real priority and mode transitions rather than relying on assumptions.
- [ ] Keep a clear separation between Detector, Tracker, TargetSelector, TargetState, GuidanceEngine, MAVLink Gateway, Guided Control Gate and health/fail policy. UI code must not send flight commands directly.
- [ ] Start with target-lock and operator-supervised guidance. Only consider more advanced following or obstacle-avoidance assistance after perception, tracking, command limits and pilot takeover are repeatably validated.

## Milestone 6 — flight-assistance qualification
- [ ] Validate in ArduPilot SITL before propeller-off bench tests and controlled flight tests.
- [ ] Qualify the system across indoor and outdoor conditions, including unreliable or unavailable GPS. The existing MTF-02P-based indoor position-hold setup must be preserved and tested; do not assume Guided_NoGPS is equivalent to position-hold.
- [ ] Test representative camera heights and viewing angles: the forward camera is fixed and tilted slightly upward; intended operation is primarily low altitude but may include climbs to approximately 100 m.
- [ ] Measure perception quality, track continuity, command latency, thermal stability, link health and safe pilot takeover across repeatable scenarios.
- [ ] Treat obstacle/free-space output as advisory input to the guidance layer, not as a replacement for ArduPilot's flight-critical safety systems. Unknown space is not certified free space.

Primary AI qualification hardware is Samsung Galaxy Z Fold 7 (SM-F966B, Snapdragon 8 Elite / Adreno 830, Android 17); Galaxy S21+ (Exynos 2100) is secondary compatibility hardware, not the performance baseline. Latest on-device UVC measurements on the Fold 7: 1920x1080 raw YUYV, observed capture 36.1 FPS despite a negotiated 60 FPS interval, AI 21.8 FPS, HTP run 39.56 ms, detector E2E 46.86 ms and callback-to-result age 59.9 ms. A separate Camera2 run reached 61.3 capture / 45.5 AI FPS but reported 105.1 ms frame age, mostly sensor-to-analyzer delay. These are different workloads and must not be compared as if equivalent. Full stage breakdown and limitations are in [AI engine architecture](ai-architecture.md).

The current fixed replay asset is the [Testvideo GitHub release](https://github.com/IgorZaharchuk/DroneGCS/releases/tag/Testvideo). Test Lab downloads and verifies the pinned MP4, decodes it with Android MediaCodec, and decodes YUV_420_888 frames once and shares each decoded frame between the centered GPU display renderer and the VisDrone AI pipeline (Vulkan preprocessing, HTP inference, P3 sampling, Rust tracking and GPU GMC). The benchmark measures replay throughput and stage latency; it does not pace frames at the clip's nominal frame rate or establish live capture latency or moving-UAV tracking quality. See [AI engine architecture](ai-architecture.md) for the exact path and limitations.

## Safety boundary and non-goals
- The phone is an intelligent ground-station/perception/guidance companion, not a replacement flight controller or an autonomous motor controller.
- No direct motor-output control from Android.
- ArduPilot remains the single authoritative flight controller for stabilization, EKF, navigation state, arming checks, motor outputs, geofence and configured failsafes.
- RC remains available as the pilot's primary control and takeover path. Guided is enabled/disabled by the pilot's physical transmitter switch.
- Phone-side guidance is permitted only through the guarded MAVLink Guided interface and only while explicitly authorized and confirmed.
- Video, target tracking, app or MAVLink failure must lead to a defined safe handover/stop behavior and must not bypass ArduPilot failsafes.
- Do not assume monocular video provides reliable metric depth or that unobserved/unknown space is obstacle-free.

## Milestone 2A — unified Vulkan video backend and concurrent pipeline

- [ ] Replace the temporary GLES video-file renderer with a Vulkan presentation backend; do not merge or remove the current path until parity and performance are demonstrated.
- [ ] Add Android Vulkan presentation support (Android surface, swapchain, present queue, resize/recreate and lifecycle handling) alongside the existing compute backend.
- [ ] Define source adapters for CameraX YUV_420_888, UVC YUYV, UVC MJPEG and MediaCodec-decoded frames. Preserve each source's native capture/ownership contract until a measured better path is proven.
- [ ] Keep both UVC transport formats: prefer raw YUYV when it meets throughput/latency goals; retain MJPEG and select hardware JPEG decode when available, otherwise a measured supported decoder path.
- [ ] Evaluate AHardwareBuffer import for CameraX and MediaCodec outputs; do not claim zero-copy until import, synchronization, lifetime and performance are verified on Galaxy Z Fold 7.
- [ ] Build shared Vulkan transforms for crop, rotation, scaling, color conversion, presentation and AI input. Evaluate one compute pass producing display output and CHW FP32; retain separate passes if a fused pass regresses latency or correctness.
- [ ] Introduce bounded, latest-frame queues and independent workers for capture, presentation, detector, GMC/tracker, telemetry and logging. Capture and presentation must never wait for inference; detector cadence and tracker cadence remain independently configurable.
- [ ] Add explicit frame ownership/release, fence/semaphore synchronization, back-pressure/drop counters and source-switch/lifecycle tests.
- [ ] Benchmark each source independently and concurrently: capture FPS, displayed FPS, detector/tracker FPS, frame age, per-stage latency, CPU/GPU/HTP utilization, memory bandwidth, thermal state and dropped/replaced frames.
- [ ] Keep the existing GLES/file and current CameraX/UVC paths available until the Vulkan path passes CI and device validation without performance regression.

**Exit criteria:** one Vulkan presentation/compute backend serves file, CameraX and UVC sources; YUYV and MJPEG both work; concurrency is bounded and observable; no source is slower or less stable than its accepted baseline on the Fold 7.

## Milestone 2B — multi-task scheduling and resource arbitration

- [ ] Implement a shared scheduler with independent cadence controls and latest-frame semantics for display, detector, GMC/tracker, telemetry and diagnostics.
- [ ] Prioritize capture and display deadlines over detector work; allow detector frames to be skipped/replaced instead of accumulating stale work.
- [ ] Keep GMC/tracker updates independent from detector inference so tracks can advance between detections; re-detect based on cadence and track quality.
- [ ] Add CPU/GPU/HTP admission control and thermal-aware quality/cadence adaptation without blocking the capture thread.
- [ ] Ensure logging and ZIP export consume snapshots asynchronously and never stall video or AI workers.
- [ ] Add deterministic concurrency tests for queue bounds, cancellation, frame lifetime, source changes, worker shutdown/restart and overload behavior.

**Dependency:** start the scheduler interfaces and concurrency tests in parallel with Vulkan backend work, but integrate them only through explicit frame/ownership contracts.

