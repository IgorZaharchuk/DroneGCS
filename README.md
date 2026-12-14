# DroneGCS

Android ground-control application for an ArduPilot-based aircraft, with low-latency video capture and onboard computer vision.

## Primary development target

- Phone: **Samsung Galaxy Z Fold 7** (Snapdragon 8 Elite, SM8750)
- Android: API 35 baseline; compatible with newer Android versions
- Flight controller: ArduPilot
- Video source: Walksnail Avatar VRX HDMI output through an HDMI-to-USB UVC capture device
- Secondary compatibility target: Samsung Galaxy S21+ (Exynos 2100), subject to backend support and testing

The application is developed in Kotlin. Native C++ components may be introduced where profiling demonstrates a need, especially for image processing.

## Development priorities

1. **Video input and preview** — stable UVC capture, full-quality display and lifecycle handling.
2. **Video diagnostics** — negotiated format, frame rate, dropped frames, timestamps and measured frame age.
3. **Computer vision** — independent, source-agnostic inference pipeline with replaceable model runtimes.
4. **MAVLink telemetry** — receive and display ArduPilot telemetry; begin with SITL and bench testing.
5. **Ground-control UI** — flight data, video, map and configuration screens.

## Engineering principles

- Keep capture, preview, AI processing, MAVLink and UI separated by clear interfaces.
- Preserve the best video mode supported by the complete source-to-display chain. 1080p60 is a target, not a confirmed capability of the currently tested capture adapter; 1080p30 is the verified mode.
- AI inference must not reduce preview resolution or block capture/rendering. It uses a bounded latest-frame queue and may select its own input dimensions and inference rate based on measured detection quality and device load.
- Measure frame age and dropped frames; do not optimize only for preview smoothness.
- Keep ArduPilot responsible for stabilization, failsafes and motor control.
- No autonomous flight control in the initial prototype. Validate incrementally with recorded video, SITL and bench tests.

## AI architecture

The AI engine is split into source-independent modules: `:ai-core`, `:ai-preprocess`, `:ai-yolo`, `:ai-backend-litert` and `:ai-backend-ncnn`. The existing UVC capture modules remain separate and are not replaced by the AI pipeline. See [docs/ai-architecture.md](docs/ai-architecture.md).

## Documentation

See [docs/architecture.md](docs/architecture.md) for the system architecture and [docs/roadmap.md](docs/roadmap.md) for development milestones.
