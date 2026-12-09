# Initial architecture

## Platform

- Language: Kotlin
- UI: Jetpack Compose
- Android baseline: API 35 (Android 15) for the first implementation
- Native code: Android NDK/C++ only where profiling justifies it

The project should remain compatible with newer Android releases. The baseline is a development target, not a reason to use deprecated APIs.

## Main components

### Android application
Owns lifecycle, permissions, dependency wiring and navigation. UI observes state exposed by domain-facing interfaces and must not own USB or MAVLink protocol logic.

### Video input
Responsible for USB host device discovery, permission requests, UVC stream negotiation, frame delivery and device lifecycle.

Keep the capture backend behind an interface so the implementation can be replaced if a library does not work reliably with the selected capture hardware or Android version.

### Video diagnostics
Every delivered frame should carry a monotonic capture/arrival timestamp and sequence information where available. Track:
- negotiated resolution and pixel format;
- measured frame rate;
- dropped or delayed frames;
- time spent in application processing;
- frame age at the point where a vision result is produced.

Do not label USB arrival-to-processing time as true camera-to-display latency. End-to-end latency requires a suitable external measurement method, such as a visible synchronized timer or LED test.

### Computer vision
Consumes timestamped frames and publishes results independently of the UI. OpenCV and an inference runtime are candidates, not fixed dependencies. Select models and acceleration backends only after measurements on the Exynos 2100 device.

### MAVLink
Owns transport, MAVLink parsing, telemetry state and command interfaces. Keep ArduPilot-specific behavior explicit rather than assuming every MAVLink implementation behaves identically.

Initial scope is telemetry reception and display. Command transmission and any guidance logic require separate review and staged testing.

### Flight safety boundary
ArduPilot remains responsible for stabilization, motor outputs, arming checks and failsafes. Android is not a flight-critical stabilization controller. Loss of video, target tracking, app process or MAVLink must not bypass configured autopilot failsafes.

## Initial data flow

`UVC device -> capture backend -> timestamped frames -> preview / diagnostics -> vision pipeline`

MAVLink is an independent path:

`ArduPilot -> MAVLink transport -> telemetry state -> UI`

Later, vision results and rangefinder data may be consumed by a separately specified guidance layer. That layer is out of scope for the first prototype.

## Dependency policy

Before adopting a library, verify:
- active maintenance and Android compatibility;
- license and redistribution obligations;
- support for the required UVC formats and frame rates;
- whether frames can be accessed without unnecessary copies or conversions;
- behavior on the actual Galaxy S21+ and capture adapter.

Avoid committing to a library based only on a sample preview application or advertised feature list.
