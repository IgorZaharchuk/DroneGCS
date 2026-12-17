#!/usr/bin/env python3
import pathlib
import struct
import sys

source = pathlib.Path(sys.argv[1])
target = pathlib.Path(sys.argv[2])
data = source.read_bytes()
if not data or len(data) % 4:
    raise SystemExit(f"Invalid SPIR-V byte length: {len(data)}")
words = struct.unpack("<" + "I" * (len(data) // 4), data)
symbol = sys.argv[3] if len(sys.argv) > 3 else "kVulkanSmokeShaderSpirv"
lines = [
    "#pragma once",
    "#include <cstdint>",
    "namespace dronegcs::vulkan {",
    f"inline constexpr uint32_t {symbol}[] = {{",
]
for start in range(0, len(words), 8):
    lines.append("    " + ", ".join(f"0x{word:08x}u" for word in words[start:start + 8]) + ",")
lines += ["};", "}  // namespace dronegcs::vulkan", ""]
target.parent.mkdir(parents=True, exist_ok=True)
target.write_text("\n".join(lines), encoding="utf-8")
