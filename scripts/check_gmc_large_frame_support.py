#!/usr/bin/env python3
"""Static guard for adaptive large-frame Vulkan GMC analysis geometry."""
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
CPP = (ROOT / "ai-preprocess/src/main/cpp/vulkan_yuv_preprocessor.cpp").read_text()
SHADER = (ROOT / "ai-preprocess/src/main/cpp/shaders/vulkan_gmc_half_gray.comp").read_text()

def require(condition: bool, message: str) -> None:
    if not condition:
        raise SystemExit(message)

require("kGmcMaxAnalysisPixels=2000000ull" in CPP, "GMC analysis pixel ceiling changed")
require("baseWidth*multiplier" in CPP and "baseHeight*multiplier" in CPP, "Large-frame GMC must preserve source aspect ratio")
require("flowToHalfScaleX=float(width)/(2.0f*float(halfWidth))" in CPP, "GMC X flow scale conversion is missing")
require("flowToHalfScaleY=float(height)/(2.0f*float(halfHeight))" in CPP, "GMC Y flow scale conversion is missing")
require("flowValues[base+0u]*=flowToHalfScaleX" in CPP and "flowValues[base+3u]*=flowToHalfScaleY" in CPP, "Adaptive LK coordinates are not converted to Rust half-resolution coordinates")
require("analysisGrid=" in CPP and "flowToHalfScale=" in CPP, "GMC adaptive grid diagnostics are missing")
require("axisTaps(p.width, p.halfWidth" in SHADER and "axisTaps(p.height, p.halfHeight" in SHADER, "GPU luma resampler must support arbitrary aspect-preserving analysis dimensions")
print("PASS: GMC accepts high-resolution sources via bounded aspect-preserving Vulkan resampling and preserves full-resolution warp coordinates.")
