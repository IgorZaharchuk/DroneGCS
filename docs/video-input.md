# Video input detection and negotiation

## Current capture path

The first video backend uses Android USB Host and the AUSBC 3.6.0 UVC capture library.

At startup the app:

1. Finds a connected USB device with a Video Streaming interface (USB class `0x0E`, subclass `0x02`). It does not depend on a fixed VID/PID.
2. Requests Android camera permission and permission to access the selected USB device.
3. Opens the first matching UVC device.
4. Requests an MJPEG stream, with a 1920x1080 upper target, NORMAL rendering and raw-frame callbacks.
5. Waits for real frames. If the camera reports an open error or no frame arrives within seven seconds, it restarts once requesting YUY2/YUYV.
6. Delivers raw packed YUYV frames to the AI pipeline and displays measured callback FPS and frame dimensions.

The requested format and the USB transport format are different concepts. MJPEG is decoded by the capture library for preview; the DroneGCS AI input remains the raw packed YUYV callback.

## Current limitation: actual negotiated USB format

AUSBC 3.6.0 can internally retry the other UVC transport format when setting the requested preview format fails. Its public preview callback does not reliably expose the final USB transport format selected after this internal fallback. The AI path therefore uses the separately captured raw YUYV callback and does not route preview-decoded buffers into AI.

For that reason the app must not persist or report the initially requested MJPEG/YUY2 mode as the confirmed negotiated mode. The current UI reports received frame format and dimensions; the transport format remains unconfirmed.

The app now builds a local, customized copy of AUSBC 3.6.0 as part of CI. The preparation script downloads a pinned upstream commit and adds read-only getters for the low-level camera's current format and dimensions. After a successful native `setPreviewSize` call, the app displays this accepted mode as `Negotiated UVC`. This is stronger evidence than the originally requested mode, but it is not a dump of the raw UVC Probe/Commit structures and does not expose the selected frame interval.

The library's available-resolution list is also not a complete per-format/per-frame-rate descriptor report. It must not be presented as proof that every listed resolution is available in both MJPEG and YUY2.

## HDMI capture and Walksnail

The phone does not receive HDMI directly. The HDMI-to-USB capture adapter converts the HDMI input into a UVC stream. DroneGCS can inspect the UVC device and observe the frames delivered by that adapter.

The UVC output resolution and frame rate are not guaranteed to identify the original HDMI input mode: a capture adapter may scale, crop, convert or limit the incoming signal. Exact HDMI input timing can only be reported if the adapter exposes it through a standard or vendor-specific control that the app can read.

The intended signal chain is:

`Walksnail Avatar VRX HDMI output -> HDMI-to-USB capture adapter -> USB UVC -> DroneGCS`

The USB webcam is a development/test source only. The exit test for this milestone is the actual HDMI capture adapter connected to the Walksnail VRX.

## Next engineering steps

1. Expose the raw UVC Probe/Commit result and selected frame interval; current local getters report the format and dimensions accepted by the low-level camera API.
2. Enumerate format-specific frame descriptors rather than relying on one aggregated resolution list.
3. Select a mode from the real descriptor set, then confirm it by receiving frames.
4. Add reconnect handling and tests for unplug/replug, background/foreground and repeated start/stop.
5. Validate measured FPS, frame age and latency with the Walksnail VRX and the intended capture adapter.

Do not claim that HDMI input format, end-to-end latency or negotiated UVC transport format is known until the hardware/API provides evidence for it.
