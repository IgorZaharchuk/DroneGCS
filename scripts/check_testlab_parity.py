#!/usr/bin/env python3
"""Verify Production-shared resources and tracker binary parity in the Test Lab APK."""

from __future__ import annotations

import argparse
import hashlib
import zipfile
from pathlib import Path

REPO = Path(__file__).resolve().parents[1]
TRACKER_ENTRY = "lib/arm64-v8a/libdronegcs_ultralytics_tracker.so"


def sha256(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def check_resources() -> None:
    checked = 0
    for kind in ("res", "assets"):
        production_root = REPO / "app" / "src" / "main" / kind
        testlab_root = REPO / "testlab" / "src" / "main" / kind
        if not production_root.exists():
            continue
        for source in sorted(path for path in production_root.rglob("*") if path.is_file()):
            relative = source.relative_to(production_root)
            target = testlab_root / relative
            if not target.is_file():
                raise SystemExit(f"Missing Test Lab {kind} counterpart: {relative}")
            if sha256(source.read_bytes()) != sha256(target.read_bytes()):
                raise SystemExit(f"Production/Test Lab {kind} mismatch: {relative}")
            checked += 1
    print(f"Production-shared resources/assets: PASS ({checked} files mirrored byte-for-byte)")


def tracker_digest(apk_path: Path) -> str:
    if not apk_path.is_file():
        raise SystemExit(f"APK not found: {apk_path}")
    with zipfile.ZipFile(apk_path) as apk:
        matches = [name for name in apk.namelist() if name == TRACKER_ENTRY]
        if len(matches) != 1:
            raise SystemExit(
                f"{apk_path}: expected exactly one {TRACKER_ENTRY}, found {len(matches)}"
            )
        return sha256(apk.read(TRACKER_ENTRY))


def check_tracker_apks(production_apk: Path, testlab_apk: Path) -> None:
    production_hash = tracker_digest(production_apk)
    testlab_hash = tracker_digest(testlab_apk)
    print(f"Production tracker SHA-256: {production_hash}")
    print(f"Test Lab tracker SHA-256:   {testlab_hash}")
    if production_hash != testlab_hash:
        raise SystemExit("Production/Test Lab tracker binaries differ")
    print("Production/Test Lab tracker binary parity: PASS")


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("mode", choices=("resources", "tracker-apks"))
    parser.add_argument("apks", nargs="*", type=Path)
    args = parser.parse_args()
    if args.mode == "resources":
        if args.apks:
            parser.error("resources mode does not accept APK paths")
        check_resources()
    else:
        if len(args.apks) != 2:
            parser.error("tracker-apks mode requires Production APK and Test Lab APK")
        check_tracker_apks(args.apks[0], args.apks[1])


if __name__ == "__main__":
    main()
