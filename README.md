# DroneGCS

Android ground-control application for an ArduPilot-based aircraft, with low-latency video capture and onboard computer vision.

## Initial development target

- Phone: Samsung Galaxy S21+ (Exynos 2100)
- Initial Android baseline: Android 15
- Flight controller: ArduPilot
- Video source: Walksnail Avatar VRX HDMI output through an HDMI-to-USB UVC capture device

The application will be developed in Kotlin. Native C++ components may be introduced where profiling demonstrates a need, especially for image processing.

## Development priorities

1. **UVC video input** — USB host discovery, permissions, supported formats, frame delivery and stable preview.
2. **Video diagnostics** — frame rate, dropped frames, frame timestamps and latency measurements.
3. **MAVLink telemetry** — receive and display ArduPilot telemetry; begin with SITL and bench testing.
4. **Computer vision** — integrate image-processing and inference components behind replaceable interfaces.
5. **Ground-control UI** — flight data, video, map and configuration screens.

## Engineering principles

- Prefer maintained, well-tested libraries over custom implementations.
- Keep hardware I/O, video processing, MAVLink and UI separated by clear interfaces.
- Measure end-to-end frame age and dropped frames; do not optimize only for preview smoothness.
- Keep the flight controller responsible for stabilization, failsafes and motor control.
- No autonomous flight control in the initial prototype. Validate incrementally with recorded video, SITL and bench tests.

## Repository status

Project initialization. The first implementation milestone is a minimal Android application that can enumerate and open a UVC capture device and deliver frames to the app.

## Documentation

See [docs/architecture.md](docs/architecture.md) for the initial architecture and [docs/roadmap.md](docs/roadmap.md) for development milestones.
