#!/usr/bin/env python3
"""Guard the CameraX viewport-adaptive YUV stream selection contract."""
from pathlib import Path

source = Path("testlab/src/main/java/ru/dronegcs/CameraAiTestActivity.kt").read_text()
checks = {
    "viewport uses measured SurfaceView pixel width and height":
        "videoSurfaceView?.width?.takeIf { it > 0 }" in source and
        "videoSurfaceView?.height?.takeIf { it > 0 }" in source,
    "active Surface dimensions are available before source start":
        "?: activePresentationWidth" in source and "?: activePresentationHeight" in source,
    "YUV stream is selected against viewport target":
        "selectAdaptiveCameraYuvSize(" in source and "targetViewportSize" in source,
    "selector requests exact selected size without CameraX downgrade":
        "ResolutionStrategy(selectedYuvSize, ResolutionStrategy.FALLBACK_RULE_NONE)" in source,
    "undersized camera mode is explicitly diagnosed":
        "undersized=${selectedArea < targetArea}" in source,
    "Surface resize restarts CameraX negotiation":
        "reason=surface_viewport_changed" in source and "replaceCaptureSource(null, useUsb = false)" in source,
    "maximum-resolution-only selection is removed":
        "selectMaximumYuv420OutputSize" not in source and "maximumYuvSize" not in source,
}
failed = [name for name, passed in checks.items() if not passed]
for name, passed in checks.items():
    print(("PASS" if passed else "FAIL") + " | " + name)
if failed:
    raise SystemExit(1)
