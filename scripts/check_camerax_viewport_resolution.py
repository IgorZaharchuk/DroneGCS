#!/usr/bin/env python3
"""Guard the bounded CameraX YUV analysis resolution contract."""
from pathlib import Path

source = Path("testlab/src/main/java/ru/dronegcs/CameraAiTestActivity.kt").read_text()

checks = {
    "Camera2 advertises YUV_420_888 output sizes":
        "getOutputSizes(ImageFormat.YUV_420_888)" in source,
    "analysis stream is capped at 1920x1080 pixel area":
        "val maxWidth = 1920" in source and
        "val maxHeight = 1080" in source and
        "it.width.toLong() * it.height.toLong() <= maxArea" in source,
    "selection prefers the closest supported 16:9 stream under the cap":
        "val targetAspect = maxWidth.toDouble() / maxHeight" in source and
        "closest_supported_16_9_within_analysis_area_cap" in source,
    "if no advertised stream fits, the smallest valid stream is selected":
        "if (valid.isNotEmpty())" in source and
        "minByOrNull { it.width.toLong() * it.height.toLong() }" in source,
    "CameraX is asked for the selected size with fallback disabled":
        "ResolutionStrategy(selectedYuvSize, ResolutionStrategy.FALLBACK_RULE_NONE)" in source,
    "CameraX negotiated size is checked against the selected size":
        "val actualAnalysisSize = analysis.resolutionInfo?.resolution" in source and
        "check(actualAnalysisSize == selectedYuvSize)" in source,
    "selected size, cap and fallback decision are logged":
        "analysis_cap=1920x1080" in source and
        "over_cap_fallback=${selectedArea > maxAnalysisArea}" in source,
    "analysis remains YUV_420_888 with latest-frame backpressure":
        "ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888" in source and
        "ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST" in source,
    "requested AE frame-rate range remains configured":
        "CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, requestedFpsRange" in source,
    "legacy viewport-adaptive selection is absent":
        "selectAdaptiveCameraYuvSize(" not in source and
        "targetViewportSize" not in source,
}

failed = [name for name, passed in checks.items() if not passed]
for name, passed in checks.items():
    print(("PASS" if passed else "FAIL") + " | " + name)
if failed:
    raise SystemExit(1)
