#!/usr/bin/env python3
"""Patch LiteRT 2.4.1 OpenCL FetchContent to the supported CMake API."""
from pathlib import Path
import sys

if len(sys.argv) != 2:
    raise SystemExit("usage: patch_litert_opencl_cmake.py <litert_cc_sdk_dir>")
root = Path(sys.argv[1]).resolve()
candidates = list(root.rglob("opencl_headers.cmake"))
if len(candidates) != 1:
    raise SystemExit(f"expected one opencl_headers.cmake below {root}, found {len(candidates)}")
path = candidates[0]
text = path.read_text()
old = """OverridableFetchContent_GetProperties(opencl_headers)
if(NOT opencl_headers)
  OverridableFetchContent_Populate(opencl_headers)
endif()"""
new = """# Use the modern FetchContent API; MakeAvailable populates the declared
# content and adds its CMake project when one is present.
include(FetchContent)
FetchContent_MakeAvailable(opencl_headers)"""
if old in text:
    patched = text.replace(old, new)
elif "FetchContent_MakeAvailable(opencl_headers)" in text:
    patched = text
else:
    raise SystemExit(f"OpenCL FetchContent anchor not found in {path}")

if patched != text:
    # Archives can preserve read-only permissions. The extracted SDK is a
    # disposable CI workspace, so add owner-write before applying the patch.
    path.chmod(path.stat().st_mode | 0o200)
    path.write_text(patched)
print(f"Patched {path}")
