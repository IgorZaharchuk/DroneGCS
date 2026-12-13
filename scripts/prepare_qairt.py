#!/usr/bin/env python3
"""Stage the Qualcomm QAIRT 2.50 QNN runtime libraries needed by LiteRT 2.3.0.

The SDK is fetched only in CI. Qualcomm's proprietary shared libraries are
never committed to this repository; they are packaged into the application
under the applicable Qualcomm SDK license.
"""
from __future__ import annotations

import argparse
import os
import shutil
import sys
from pathlib import Path

from remotezip import RemoteZip

QAIRT_VERSION = "2.50.0.260828"
QAIRT_URL = (
    "https://softwarecenter.qualcomm.com/api/download/software/sdks/"
    f"Qualcomm_AI_Runtime_Community/All/{QAIRT_VERSION}/v{QAIRT_VERSION}.zip"
)
TARGETS = (
    ("aarch64-android", "arm64-v8a"),
    ("hexagon-v79/unsigned", "arm64-v8a"),
)


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--output", default="build/qairt-2.50")
    args = parser.parse_args()
    output = Path(args.output).resolve()
    if output.exists():
        shutil.rmtree(output)
    output.mkdir(parents=True)

    print(f"Inspecting QAIRT {QAIRT_VERSION} remote archive (HTTP range requests)")
    extracted: set[str] = set()
    with RemoteZip(QAIRT_URL) as archive:
        names = archive.namelist()
        for relative_dir, abi in TARGETS:
            marker = "/" + relative_dir + "/"
            for name in names:
                normalized = name.replace("\\", "/")
                if marker not in "/" + normalized or not normalized.endswith(".so"):
                    continue
                filename = Path(normalized).name
                if not filename.startswith("libQnn"):
                    continue
                destination = output / abi / filename
                if filename in extracted:
                    continue
                destination.parent.mkdir(parents=True, exist_ok=True)
                with archive.open(name) as source, destination.open("wb") as target:
                    shutil.copyfileobj(source, target)
                extracted.add(filename)
                print(f"Extracted {filename} ({destination.stat().st_size} bytes)")

    required = {
        "libQnnSystem.so",
        "libQnnHtp.so",
        "libQnnHtpV79Stub.so",
        "libQnnHtpV79Skel.so",
    }
    missing = sorted(required - extracted)
    if missing:
        print("ERROR: QAIRT archive is missing required V79 files: " + ", ".join(missing), file=sys.stderr)
        return 2
    print(f"Staged {len(extracted)} QNN libraries into {output}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
