# DroneGCS Work Log

## Journal policy
- Keep this file as the concise current index and active engineering log.
- Record each substantial change with: decision/rationale, implementation, affected branch/commit, CI status, device evidence, and unresolved work.
- Track defects, investigations, design ideas and follow-up work in GitHub Issues; link issue numbers from journal entries.
- Rotate this file when it becomes unwieldy (rough guide: >100 KB or >1,000 lines). Before truncating, copy the complete old journal into `docs/work-log/WORK_LOG-ARCHIVE-YYYY-MM-DD.md`, verify the archive exists, then replace this file with an index and current status. Never discard historical entries.
- Distinguish strictly: implemented in source ≠ CI passed ≠ physically verified.

## Archive
- Full chronological journal through 2027-01-01 was preserved in [WORK_LOG-ARCHIVE-2027-01-01.md](docs/work-log/WORK_LOG-ARCHIVE-2027-01-01.md) (6,121 lines; 698,938 characters).
- Older records remain in their previously referenced dated archives. This file is now the active index.

## Current branch and release discipline
- Active work branch: `feature/yolo26n-hybrid-apk` (branched from `feature/testlab-buffer-output-experimental` for the YOLO26n Hybrid APK migration).
- Draft PR #43 remains unmerged; `main` must not be changed without explicit approval.
- Test Lab is a diagnostics layer; Production APK retains only its minimal shell.
- APK versions use `v0.1.x`; increment the patch digit and Android `versionCode` monotonically for each new APK build.
- CI build procedure: use the established temporary `push` workflow trigger, commit/push the target branch, then restore `workflow_dispatch` in a separate commit. Verify the trigger is restored and inspect the exact run/commit before reporting results.

## Active engineering decisions

### AI crop contract — 2027-01-01
- One canonical square crop for phone CameraX, video-file and USB/UVC.
- Landscape: square side = source height, horizontal centre, `top=0`; portrait: square side = source width, vertical centre; square: whole frame. Keep chroma coordinates even-aligned.
- Crop source pixels first, then Vulkan resize to the current VisDrone model tensor **1024×1024**. Do not stretch the full frame.
- Detector, Vulkan preprocessing, ROI overlay, detection-coordinate restoration and tap-to-follow must share the same crop transform.
- 1088×1088 is a future model migration only, after training/export and a separately verified runtime migration. Do not alter current tensors/buffers.
- CameraX source-size selection remains viewport-adaptive; crop geometry is independent of the selected camera resolution.
- Implementation is on the active feature branch. Unit tests cover common landscape/portrait geometries, coordinate mapping, rotation and YUV/YUYV offsets.
- CI #1842 failed on a pre-correction commit at the CameraX static guard. The selector and stale diagnostics were corrected afterwards. **No successful CI run for the corrected HEAD is recorded yet.**
- Physical validation still required on Fold 7 for phone camera, video file and Walksnail USB/UVC. Check visible ROI and overlay alignment on cover and unfolded displays.

### Test Lab acceptance — ADPF and HWC
- ADPF session test (30 samples, target-duration changes) is present in Test Lab. It proves API-level session/report acceptance only; it does not prove Power HAL response or a frequency change.
- HWC HardwareBuffer capability test and SurfaceControl probe with automatic RootCore `dumpsys SurfaceFlinger` capture / exact probe-layer DEVICE analysis are present.
- A DEVICE result for the generated probe layer is not proof that the real Walksnail video layer is DEVICE-composed.
- CI and Fold 7 evidence for these tests remain required. Related tracking: issues #41 (HWC), #44 (ADPF), #46 (UVC).


- Crop/overlay implementation and acceptance evidence are tracked in [#47 — AI-ROI-001](https://github.com/IgorZaharchuk/DroneGCS/issues/47); related issue updates were posted to #35, #41, #44 and #46.

## Open verification queue
1. Run Android CI against the corrected feature-branch HEAD; record exact commit, run number, conclusion and artifacts. Do not use failed pre-correction #1842 as evidence.
2. On Galaxy Z Fold 7, validate phone CameraX, video-file and Walksnail UVC paths; archive logs and compare crop/overlay/tap geometry.
3. Run ADPF test and inspect session/report/error/thermal evidence; do not infer Power HAL response from accepted API calls.
4. Run HWC SurfaceControl test; inspect exact probe-layer composition and separately validate real video layer composition.
5. Continue full repository dead-code audit (#45); keep implementation, CI and physical verification statuses separate.

## Issue tracking conventions
- Bugs, uncertain root causes, performance investigations and design ideas belong in GitHub Issues, not only in chat or the work log.
- Update the existing issue when a finding belongs to its scope; create a new issue for a distinct workstream. Include evidence level, exact commit/build, reproduction steps, expected/actual behavior, acceptance criteria and dependencies.
- Link every relevant issue in the corresponding journal entry. Close only when its acceptance criteria are evidenced.

## Video output and HWC capture follow-up — 2027-01-01
- Compared working build 0.1.1823 with problematic 0.1.1850. The latter source had lost the unconditional `sharedVideoFrameRouter` subscription that feeds `offerDisplayFrame`; AI subscription remained. Restoring that display subscription is the separate video-regression fix; do not conflate it with HWC composition.
- Removed the Test Lab 60-second video viewing timeout from `CameraAiTestActivity`: no automatic Activity finish, no timeout-based playback/restart rejection, and no persisted viewing-limit state. Removed `VideoViewingSessionPolicy` and its tests. CI and device playback verification pending.
- HWC capture failure diagnosis: `RootTelemetryProbe.surfaceFlingerDump()` previously returned up to 300 KiB of `dumpsys SurfaceFlinger` text through RootCore Binder. Fold 7 archive reported `IllegalArgumentException: String too large`; Test Lab therefore received no JSON payload and correctly marked evidence `CAPTURE_INCOMPLETE`. This is a transport-size failure, not evidence of CLIENT composition or absence of DEVICE.
- Changed privileged capture to filter around the unique `DroneGCS-HWC-Probe-*` layer inside the RootCore UID-0 process and return at most 12 KiB plus metadata. Test Lab records `filtered`, `layerFound`, source/returned byte counts and saves the bounded excerpt. The exact layer still must be present and expose a recognized DEVICE token before DEVICE is reported.
- Branch: `feature/testlab-buffer-output-experimental`. Source changes are implemented but **not CI-tested and not physically re-tested**. No new APK build was started. `main` and PR merge state unchanged.


## Restore video display subscription — 2027-01-01
- Restored the unconditional `sharedVideoFrameRouter` display consumer in `CameraAiTestActivity` immediately after `setContentView(root)`. Each published frame is again offered to `offerDisplayFrame`; the AI subscriber remains independent and retains its own adaptive cadence.
- Added a lifecycle diagnostic `surfacecontrol_display_subscription active=true` to make subscription activation explicit in the next archive.
- Source commit: `bbb31c5` on `feature/testlab-buffer-output-experimental`. The temporary branch-scoped `push` trigger was used for this commit and then restored to `workflow_dispatch` only in `d9a3afc`.
- Android CI was triggered by the source commit; result and APK artifacts must be checked before claiming build success. No physical Fold 7 playback verification yet. `main` and PR merge state unchanged.


## Android CI 1858 failure and playback guard correction — 2027-01-01
- CI run #1858 (`53148999976`) failed at `:testlab:compileDebugKotlin`; the first parser errors were at `CameraAiTestActivity.kt:977` and `:1012`. Root cause: orphaned `return` statements and closing braces remained in `restartVideoFilePlayback` and `beginVideoPlayback` after removal of the 60-second viewing policy. The many unresolved references below those lines were cascading parser errors, not independent missing members.
- Removed the orphan statements/braces and stale “Viewing limit: 60 seconds” UI text. Correction commit: `4e3c4f3`.
- Re-triggered the Android workflow using the branch-scoped temporary `push` trigger, then restored `workflow_dispatch` only in `1070fb3`. New CI run #1859 (`53150535443`) is in progress on the corrected source. APK build and tests are not yet confirmed.
- Display subscription restoration remains in `bbb31c5`; no device playback validation yet. `main` unchanged; no PR merge.

## Raw landscape HWC geometry experiment — 2027-01-02
- Confirmed CameraAiTestActivity already requests fixed SCREEN_ORIENTATION_LANDSCAPE in both source and Test Lab manifest. The earlier HWC dump showing a portrait display frame therefore cannot be fixed merely by adding another orientation request; the actual SurfaceView viewport must be measured in the new session.
- Added a Test Lab-only RAW 1:1 toggle to the active video diagnostics screen. When enabled, the existing SurfaceControl renderer submits the source-sized buffer with conversion rotation forced to 0, layer scale fixed to 1:1, and centered placement; no renderer crop/fit transform is applied. Detection overlay is hidden during this diagnostic mode to avoid overlay geometry confusion.
- This experiment still performs the existing YUV/YUYV-to-RGBA_8888 conversion into HardwareBuffer. It isolates rotation/scaling/crop geometry; it does not yet test direct native YUV/decoder-buffer overlay.
- AI crop, detector, tracker, and production APK are unchanged. Existing fixed landscape Activity policy is unchanged.
- Branch: feature/testlab-buffer-output-experimental. Source implementation only; CI/build not run and Fold 7 physical validation not performed. Next archive must include viewport dimensions, raw_landscape=true, and the video HWC layer row to compare DEVICE/CLIENT.

## YOLO26n Hybrid W8A8 Test Lab APK migration — 2027-01-02

- User-selected artifact: Google Drive file `1k1rIGwfhDzNKdkfztjgdYvAAyaQ_yZKM`, package `DroneGCS_YOLO26n_Hybrid_10class_W8A8_1024.zip`.
- Pinned model SHA-256: `4c4b23909c3052a7596280fab2f735c5f00c26dcdf6a5902a74cfdadcc1d9feb`; source checkpoint SHA-256: `e8c71ca6321f3bd5eb46e2a4c29e94522e7461a4d60b1e527baab396d55dc5ff`.
- Model contract: YOLO26n Hybrid 10-class; input `[1,3,1024,1024]`; detections `[1,14,21504]`; P3 `[1,64,128,128]`; FP32 graph boundaries with internal static W8A8.
- Source class order is pinned as `person, car, bus, truck, two_three_wheeler, airplane, bird, train, boat, animal`. Detection source IDs/labels remain intact. Association/NMS groups person, light vehicle, road vehicles and keeps airplane, bird, train, boat and animal as separate groups.
- Added `Yolo26nHybridProfile` and unit tests for class order, detection ABI, normalized-coordinate restoration and 64-channel/four-point P3 descriptor size (256 FP32 values per detection).
- Added `Yolo26HybridDetector` based on the existing Vulkan CHW FP32 → one FastRPC copy → HTP → decode/NMS → P3 → Rust tracker path. The Rust tracker already accepts both 256-value (64-channel) and 512-value (128-channel) descriptors.
- Native HTP P3 validation previously contained a contradictory 1024-input guard that rejected 64 channels despite also listing 64 as supported. Removed that restriction; 64- and 128-channel stride-8 P3 outputs remain shape-checked and are sampled using the runtime channel count.
- Test Lab model store now pins the Hybrid checkpoint/model digests and validates the Hybrid sidecar contract. Android import consumes a normalized two-entry ZIP (`model.tflite`, `manifest.json`).
- Android CI now downloads the exact user-provided Drive file ID, verifies the original three-entry export ZIP, model/checkpoint/calibration SHA-256 values, toolchain, tensor ABI and W8A8 contract, then normalizes it for the Test Lab APK asset. Production APK remains its minimal shell; this migration targets the full Test Lab APK.
- Branch: `feature/yolo26n-hybrid-apk`. `main` unchanged; no merge performed.
- **Implemented in source:** yes, pending CI.
- **CI/build:** Android CI run #1862 (`53291140989`) stopped at the model-bundle validation step before Gradle build. The supplied Drive ID downloaded a 17.1 MB ZIP containing `YOLO26n_Hybrid_10class_Coco__best.tflite`, `YOLO26n_Hybrid_10class_Coco__last.tflite`, `YOLO26n_Hybrid_10class_Coco__epoch_source_validation.json` and `tflite_tensor_report.json`, not the expected 2,394,127-byte export ZIP. No APK artifacts were built. Awaiting the correct Drive link/file ID.
- **Physical Galaxy Z Fold 7 verification:** not run. HTP graph compilation, live inference, P3 sampling, tracker quality and thermal/performance behaviour remain unverified on device.


### Replacement Hybrid artifact submitted to CI — 2027-01-02
- User supplied replacement Google Drive file ID: `1mZzaGrUWUJmYbwnEKfcZ5kbzKjLFekOG`.
- Updated the branch-scoped Android workflow to use this ID and temporarily enabled push only for `feature/yolo26n-hybrid-apk`. Trigger commit: `87cb188cfee2cea48f76d72da56928ede58dc66d`.
- Android CI run #1863 (`53292546578`) was created and is queued. The workflow was restored to `workflow_dispatch` in a separate commit `b8c715e9d7f80a58be8b26d03960655c6e5e4575`; no further build was triggered by the restoration.
- Artifact identity, ZIP entries, pinned hashes and ABI are not yet confirmed for this replacement link. CI must pass the model-bundle validation step before Gradle/build can be considered started.
- `main` unchanged; no merge. Physical Galaxy Z Fold 7 verification not run.


### CI #1863 failure and compile fix — 2027-01-02
- The replacement Drive artifact passed the complete model-bundle validation, resource parity, QAIRT/LiteRT staging, Rust tracker tests and YOLO profile unit tests.
- CI #1863 (`53292546578`) failed in `:testlab:compileDebugKotlin`: `UvcCaptureHostActivity.kt` still referenced the removed `VisDroneModelStore` at lines 524–532. This was a stale model-import UI reference, not a model ZIP/hash/ABI failure.
- Updated the UVC capture host model-import callback to use `HybridModelStore` and changed its event label to Hybrid. Fix commit: `1402e93d2fc20af28bf6aa21d6c5b6958e589888`.
- No APK build or upload occurred in #1863 because Kotlin compilation failed before release signing/build. Re-running CI on the corrected branch is required.
- `main` unchanged; no merge. Physical device verification not run.


## NVIDIA T4 one-click benchmark environment bootstrap — 2027-01-02
- User clarified that the former A10 server is no longer available. The replacement server has an NVIDIA T4, transferred/reworked contents from the T10 environment, and no installed/configured software environment yet.
- Created `scripts/t4/setup.sh` and `scripts/t4/README.md` on `feature/t4-one-click-setup`, branched from `feature/yolo26n-hybrid-apk`. The script is re-runnable, targets Ubuntu/Debian and Python 3.10+, creates `~/dronegcs-work` directories and a virtual environment, installs pinned PyTorch 2.6.0/torchvision 0.21.0 CUDA 12.4 wheels, Ultralytics 8.4.90, ai-edge-litert 2.5.0 and Pillow 12.1.0, then records GPU/CUDA/package/disk diagnostics.
- The script does not download or alter datasets, videos, checkpoints or model exports; it does not change NVIDIA drivers or server/container configuration. It exits with code 2 if PyTorch cannot see CUDA. T4 compute capability 7.5 is checked and reported.
- One-command invocation from a repository checkout: `bash scripts/t4/setup.sh`. Direct invocation from GitHub is documented in `scripts/t4/README.md`.
- **Implemented in GitHub:** yes. Branch commits: `80b5835` (script), `0d8b86a` (usage docs), `7766133` (remove unused cache directory), `c06f4e8` (docs alignment).
- **CI / execution:** not run. Script has not yet been executed on the actual T4 host; package installation and CUDA availability are unverified.
- **Next:** run the one-command setup on the T4, inspect `~/dronegcs-work/logs/t4-setup-report.txt`, then inventory transferred model/data/video artifacts before downloading or duplicating anything. `main` unchanged; no merge.


### T4 bootstrap correction: bare Linux / NVIDIA driver missing — 2027-01-02
- User clarified that the replacement T4 host is a bare Linux installation with no NVIDIA driver; only the contents of the former T10 home directory were copied over. The earlier setup script incorrectly treated a missing driver as a warning and would proceed to install CUDA PyTorch anyway.
- Updated `scripts/t4/setup.sh`: verifies NVIDIA PCI visibility first; if no NVIDIA PCI device is visible, stops and asks for GPU passthrough/instance assignment to be fixed. On Ubuntu, if the driver is absent or not loaded, installs Ubuntu's recommended driver via `ubuntu-drivers` and exits with code 10, requiring reboot and rerun before Python setup. On Debian, stops safely rather than modifying APT sources or guessing a driver version.
- Updated `scripts/t4/README.md` to document driver stage and reboot sequence.
- **Implemented in GitHub:** yes. Commits: `9f69153` (driver stage), `98a3555` (documentation).
- **Execution/verification:** not run on the T4 host. Actual distribution, PCI passthrough, driver installation, reboot and CUDA availability remain unverified.
- **Correction to prior scope note:** the bootstrap now intentionally installs the NVIDIA driver on Ubuntu when missing; it does not change drivers on Debian or other distributions.


### T4 bootstrap fix after first host run — 2027-01-02
- User ran the installer on the replacement host. The log confirmed the NVIDIA PCI device is visible and identified as Tesla T4 (PCI device ID `10DE:1EB8`).
- Driver installation stopped because the script invoked `ubuntu-drivers install` without privilege escalation. Updated the Ubuntu path to run it with `sudo` for a normal user or directly when already root.
- Changed the default workspace from `~/dronegcs-work` to the isolated `~/dronegcs-t4-work`. This avoids reusing a potentially non-portable virtualenv or colliding with files copied from the old T10 home directory. Existing transferred home-directory contents are left untouched. Custom paths remain supported through `DRONEGCS_WORK_DIR` and `DRONEGCS_VENV_DIR`.
- Updated the README to match the new paths and privileged driver command.
- **Implemented in GitHub:** yes, commit `9321f78` for the script; README update committed separately in this sequence.
- **Host execution:** the first attempt reached NVIDIA driver installation and confirmed PCI visibility, but driver installation did not complete. The corrected script has not yet been rerun; driver load, reboot, PyTorch CUDA visibility and benchmark readiness remain unverified.
- `main` unchanged; no merge.


### T4 driver installer follow-up — 2027-01-02
- The second host run again reached `ubuntu-drivers devices`, identified Tesla T4 and marked `nvidia-driver-620-open` as recommended, but `ubuntu-drivers install` still failed its root check. The preceding `aplay command not found` diagnostic is unrelated.
- Replaced the failing `ubuntu-drivers install` wrapper with direct installation of the explicitly recommended package using the script's privilege-aware APT command: `sudo apt-get install -y nvidia-driver-620-open` for a normal user (or apt-get directly as root).
- Updated setup documentation. The script still stops after driver installation and requires reboot before Python/CUDA setup.
- **Implemented in GitHub:** yes, script commit `cf2c692`; README updated in a separate commit.
- **Host execution:** the driver package has not yet been installed/verified; user needs to rerun the updated script. No reboot, `nvidia-smi`, PyTorch CUDA or benchmark verification yet.
- `main` unchanged; no merge.


### T4 bootstrap fix: missing Python ensurepip/venv package — 2027-01-02
- Actual T4 host successfully loaded NVIDIA driver 620.85.02; `nvidia-smi` identified Tesla T4 with 15,360 MiB VRAM and loaded NVIDIA kernel modules.
- Python setup then failed because the minimal Ubuntu image lacked `python3.12-venv`/`ensurepip`. The prior script checked `python -m venv --help`, which is insufficient because help succeeds even when ensurepip is absent.
- Updated `scripts/t4/setup.sh` to test `import ensurepip` and install the matching `pythonX.Y-venv` package (plus `python3-venv` and `python3-pip`) when needed. A partially created virtualenv is preserved under an `.incomplete.<timestamp>` name before retrying creation.
- Updated README with the corrected prerequisite detection and current driver package path.
- **Implemented in GitHub:** yes, script commit `58cd6bdc5d072bcc8148c5372cd9c126b491c273`; README updated in a separate commit immediately after.
- **Host verification:** NVIDIA driver/module verified by user via `nvidia-smi` and `lsmod`. Python venv fix has not yet been run on the host. PyTorch CUDA visibility, package consistency and benchmark readiness remain unverified.
- `main` unchanged; no merge.
