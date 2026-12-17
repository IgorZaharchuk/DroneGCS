#!/usr/bin/env python3
"""Stage Qualcomm QAIRT QNN runtime libraries for LiteRT HTP.

QAIRT binaries are downloaded in CI and are not committed to this repository.
They must be packaged only under the applicable Qualcomm SDK license.
"""
from __future__ import annotations

import argparse
import shutil
import sys
from pathlib import Path

from remotezip import RemoteZip

# LiteRT's Qualcomm plugin requires QNN System API >= 1.16.0.
# Qualcomm's API history maps QNN System 1.16.0 to QAIRT SDK 2.52.0.
QAIRT_VERSION = "2.52.0.261104"
QAIRT_URL = (
    "https://softwarecenter.qualcomm.com/api/download/software/sdks/"
    f"Qualcomm_AI_Runtime_Community/All/{QAIRT_VERSION}/v{QAIRT_VERSION}.zip"
)
TARGETS = (
    "aarch64-android",
    "hexagon-v79/unsigned",
)

REQUIRED = {
    "libQnnSystem.so",
    "libQnnHtp.so",
    "libQnnHtpPrepare.so",
    "libQnnHtpV79Stub.so",
    "libQnnHtpV79Skel.so",
}


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--output", default="build/qairt-2.52.0")
    args = parser.parse_args()
    output = Path(args.output).resolve()
    if output.exists():
        shutil.rmtree(output)
    output.mkdir(parents=True)

    print(f"Inspecting QAIRT {QAIRT_VERSION} remote archive")
    extracted: set[str] = set()
    with RemoteZip(QAIRT_URL) as archive:
        for name in archive.namelist():
            normalized = name.replace("\\", "/")
            if not normalized.endswith(".so"):
                continue
            if not any(f"/{target}/" in f"/{normalized}" for target in TARGETS):
                continue
            filename = Path(normalized).name
            if not filename.startswith("libQnn") or filename in extracted:
                continue
            destination = output / "arm64-v8a" / filename
            destination.parent.mkdir(parents=True, exist_ok=True)
            with archive.open(name) as source, destination.open("wb") as target:
                shutil.copyfileobj(source, target)
            extracted.add(filename)
            print(f"Extracted {filename} ({destination.stat().st_size} bytes)")

    missing = sorted(REQUIRED - extracted)
    if missing:
        print("ERROR: QAIRT archive is missing required HTP files: " + ", ".join(missing), file=sys.stderr)
        return 2
    print(f"Staged {len(extracted)} QNN libraries into {output}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
