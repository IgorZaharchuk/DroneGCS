# DroneGCS system architecture

## Platform and primary hardware

- Language: Kotlin
- UI: Jetpack Compose
- Android baseline: API 35; remain compatible with newer Android releases
- Primary phone: Samsung Galaxy Z Fold 7, Snapdragon 8 Elite (SM8750)
- Secondary compatibility target: Samsung Galaxy S21+ (Exynos 2100), not the performance baseline
- Flight controller: ArduPilot
- Video source: Walksnail Avatar VRX HDMI output through an HDMI-to-USB UVC capture device

Native Android NDK/C++ components are introduced only where profiling justifies them.

## Main components

### Android application

Owns application lifecycle, permissions, dependency wiring and navigation. UI observes state exposed by domain-facing interfaces and must not own USB protocol or MAVLink transport logic.

### Video capture

The existing UVC implementation is maintained in `:libausbc`, `:libuvc` and `:libnative`. It owns USB host discovery, permission requests, UVC negotiation, frame delivery and device lifecycle. AI modules must remain independent of these implementation modules.

The app may also use a temporary CameraX source for AI development and testing. CameraX is an alternate frame source, not a replacement for the UVC path.

### Video presentation and diagnostics

The preview path preserves the best format supported by the complete HDMI/UVC/display chain. The target is full-frame 1920x1080 at 60 FPS (1080p60), but this is not yet confirmed on the current capture adapter. The verified operating mode remains 1920x1080 at 30 FPS.

Track negotiated resolution and pixel format, measured frame rate, dropped/delayed frames, processing time and frame age. Do not label USB arrival-to-processing time as true camera-to-display latency. End-to-end latency requires an external measurement method, such as a visible synchronized timer or LED test.

### Computer vision

Consumes timestamped frames independently of preview and publishes results independently of the UI. The source-independent contracts and AI pipeline are described in [ai-architecture.md](ai-architecture.md).

The primary hardware acceleration candidate is LiteRT with Qualcomm QNN/HTP on Snapdragon 8 Elite. ncnn with Vulkan/CPU is retained as an alternative backend and for broader device compatibility. Backend selection must be based on successful runtime initialization and measured inference, not merely on packaged libraries or capability flags.

AI inference must never dictate preview resolution or block capture, decoding or rendering. It uses a bounded latest-frame policy and selects model input dimensions and inference frequency through accuracy/latency/device-load benchmarks.

### MAVLink

Owns transport, MAVLink parsing, telemetry state and command interfaces. Keep ArduPilot-specific behavior explicit rather than assuming every MAVLink implementation behaves identically.

Initial scope is telemetry reception and display. Command transmission and any guidance logic require separate review and staged testing. The phone's USB-C port may be occupied by video capture, so the initial MAVLink transport should be planned independently (for example Wi-Fi/UDP); do not assume a second wired USB peripheral can be attached without a suitable hub.

### Flight safety boundary

ArduPilot remains responsible for stabilization, motor outputs, arming checks and failsafes. Android is not a flight-critical stabilization controller. Loss of video, target tracking, app process or MAVLink must not bypass configured autopilot failsafes.

## Data flow

Video is split into independent paths:

`HDMI/UVC or CameraX -> timestamped VideoFrame -> preview/display`

`timestamped VideoFrame -> bounded latest-frame AI processor -> preprocessing -> selected inference backend -> detections`

MAVLink is independent:

`ArduPilot -> MAVLink transport -> telemetry state -> UI`

Later, vision results and rangefinder data may be consumed by a separately specified guidance layer. That layer is out of scope for the initial prototype.

## Dependency policy

Before adopting a library, verify maintenance, Android compatibility, license and redistribution obligations, required format support, memory-copy behavior and performance on the actual Galaxy Z Fold 7. Do not assume a sample preview or advertised accelerator support proves end-to-end performance.
