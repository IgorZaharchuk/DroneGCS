#!/usr/bin/env python3
"""Static guard for callback-scoped UVC memory and native frame-slot ownership."""
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
CPP = (ROOT / "ai-preprocess/src/main/cpp/vulkan_yuv_preprocessor.cpp").read_text()
KOTLIN_API = (ROOT / "ai-preprocess/src/main/java/ru/dronegcs/ai/preprocess/VulkanYuvPreprocessor.kt").read_text()
UVC = (ROOT / "testlab/src/main/java/ru/dronegcs/UvcCaptureHostActivity.kt").read_text()

def require(condition: bool, message: str) -> None:
    if not condition:
        raise SystemExit(message)

require("kNativeUvcFrameSlotCount = 3" in CPP, "Native UVC pool must remain bounded to three slots")
require("kNativeUvcFrameMaxBytes = 32u * 1024u * 1024u" in CPP, "Native UVC frame byte bound changed")
require("std::mutex gNativeUvcFramePoolMutex" in CPP, "Native UVC pool synchronization is missing")
require("GetDirectBufferAddress(sourceBuffer)" in CPP, "Native UVC source must be a direct buffer")
require("std::memcpy(selected->bytes.get(), source + sourceOffset" in CPP, "Native UVC slot must copy before callback return")
require("new (std::nothrow) uint8_t[static_cast<size_t>(byteCount)]" in CPP, "Native UVC slots must allocate without C++ exceptions")
require("NewDirectByteBuffer(selected->bytes.data(), byteCount)" in CPP, "Native slot must be exposed as a direct ByteBuffer")
require("nativeReleaseUvcYuyvFrame" in CPP and "slot.inUse = false" in CPP, "Native slot release is missing")
require("nativeAcquireUvcYuyvFrame" in KOTLIN_API and "nativeReleaseUvcYuyvFrame" in KOTLIN_API, "Kotlin JNI acquire/release declarations are missing")
require("VulkanYuvPreprocessor.acquireUvcYuyvFrame(" in UVC, "UVC adapter is not acquiring a native-owned slot")
require("VulkanYuvPreprocessor.releaseUvcYuyvFrame(buffer)" in UVC, "UVC frame close does not release its native slot")
require("buffer.put(view)" not in UVC, "Kotlin full-frame ByteBuffer copy has regressed")
require("sharedVideoFrameRouter?.publish(frame)" in UVC, "UVC frame must continue through the shared router")
require("copy_path=native_memcpy_to_bounded_slot" in UVC, "UVC diagnostics do not identify native copy ownership")
print("PASS: UVC callback data is copied once by native memcpy into a bounded leased slot; no Kotlin payload copy.")
