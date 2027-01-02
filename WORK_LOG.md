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
- Active work branch: `feature/testlab-buffer-output-experimental`.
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


## Stop automatic video-file looping — 2027-01-01
- Build 1859 source review confirmed that `beginVideoPlayback()` explicitly called `restartVideoFilePlayback(uri, "source_eof")` after every completed file pass. This recreated the decoder and restarted the selected clip from its beginning.
- Removed the EOF auto-restart path. Playback now records `video_file_playback_eof`, updates the UI to “Video playback finished,” and releases the playback-start guard so the user can manually select/replay the file. Normal decoder EOF handling and the shared display/AI frame routing are unchanged.
- Implemented on `fix/testlab-video-eof-stop-1859`, commit `f3508f5bba4c1a92df727d1a4c70181d07520105`.
- **CI not run; APK not built; physical-device playback not verified.** Live logs were reported by the user to be writing two files, so no logging changes were made. `main` and PR #43 remain unchanged.


## HWC DEVICE/CLIENT composition diagnostics — 2027-01-01
- Replaced the previous 64-line filtered SurfaceFlinger excerpt with a complete, unfiltered `dumpsys SurfaceFlinger` capture. RootCore now gzip+Base64 encodes the dump for Binder transport (up to 4 MiB raw); the app decodes and stores the complete text as `surfaceflinger-dump.txt` in the Test Lab archive.
- Removed the invalid `filtered=true` completeness condition. A capture is complete only when dumpsys exits successfully, the payload decodes, the dump is non-empty, and the raw output was not truncated.
- Reworked per-layer analysis to match the unique generated probe layer, parse explicit composition fields and the HWC layer table, and report DEVICE, CLIENT, MIXED, OTHER, or INCONCLUSIVE separately. No inference is made from HardwareBuffer allocation or successful SurfaceControl submission.
- Updated the Test Lab instructions to distinguish synthetic probe evidence from production video-layer evidence.
- Added a separate search/report for the Test Lab video output layer `DroneGCS-TestLab-BufferVideo`; synthetic probe evidence and production-path evidence are stored independently. If the video layer is absent, the report says so instead of treating the synthetic probe as production proof. Follow-up commits: `011ab85`, `a7d85c1`, `f10d64c` (app SurfaceView layer inventory). Production HWC remains unproven until the same capture is performed while the actual 1920x1080 production layer is active.
- Commits on `main`: `26a1f74` (full dump transport), `4e18311` (composition parser), `79b7b52` (diagnostic instructions).
- **Implemented in source; CI/build not run; no physical-device capture performed.** The next device run must produce an unfiltered dump and a concrete per-layer result or an explicit inconclusive reason.

- Added a dedicated `HWC` button to the active `CameraAiTestActivity` diagnostics header. It captures the full dump while the video is actually running, inspects the `CameraAiTestActivity` SurfaceView and `DroneGCS-TestLab-BufferVideo` rows, writes the raw dump into the archive input, and reports DEVICE/CLIENT/MIXED/NOT_EXPOSED/NOT_FOUND. The Test Lab home-screen synthetic probe is no longer the only way to collect evidence. Commits: `c696242`, `a1a0ff8`, `e5ca4c9`.

## YOLO26n Hybrid 10-class W8A8 Colab notebook hardening — 2027-01-02
- Replaced the fragile six-code-cell notebook with one self-contained execution cell. It mounts Drive, locates the named 10-class checkpoint, validates/reuses a prior calibration manifest and every frame SHA-256, otherwise extracts and persists a new 300-frame calibration set, installs exact dependency versions, fetches the exporter, runs export in one clean subprocess, and verifies/packages the output.
- Removed cross-cell variable dependencies, duplicate checkpoint loading, and the previous module-name-based dependency checks. Re-running after a Colab runtime reset no longer requires variables from earlier cells and reuses a complete calibration run.
- Notebook commit: fd2b2960468daf492f0e3915ed72205a6a3ff857 on feature/yolo26n-hybrid-int8-production.
- Static GitHub read-back verified valid notebook JSON (nbformat 4), three cells, exactly one code cell, persistent calibration recovery logic, pinned package versions, no duplicate in-process checkpoint load, and ZIP CRC verification.
- **Not run in a live Colab runtime.** Export, W8A8 graph/tensor contract, and Drive persistence remain unverified until a real Colab execution completes. No model artifact was generated by this change. No Android build or device verification. main unchanged.

## W8A8 exporter failure diagnostics — 2027-01-02
- The live Colab run reached the exporter subprocess but the notebook surfaced only Python's generic `CalledProcessError`; the child process traceback was not captured in the cell output. The available output does **not** identify the exporter's root cause, and no model artifact is confirmed.
- Updated the one-cell Colab notebook to stream combined exporter stdout/stderr into the cell and persist the complete output as `exporter.log` in the selected Drive run folder. On failure it prints the last 160 log lines and raises a concise error pointing to the persistent log.
- Notebook diagnostics commits: `db97fb26f0ec9c1114bed7cbca340c6c9f5e7d8f` (persist/stream child output) and `8e02b6162661cf0af016ccc387fc69403800c39f` (remove stale partial model/sidecar/intermediate artifacts before retry) on `feature/yolo26n-hybrid-int8-production`.
- Verified by GitHub read-back that the notebook remains valid nbformat 4 JSON with exactly one code cell and the subprocess logging wrapper in place. **Not yet rerun in Colab; exporter root cause and W8A8 artifact remain unverified.** No Android build or device validation. `main` unchanged.

## YOLO26n native P3 width correction — 2027-01-02
- Live Colab exporter log identified the actual source-contract mismatch: the checkpoint's P3 tensor is `[1,64,128,128]`, while the custom exporter incorrectly hard-coded `[1,128,128,128]`. This is the YOLO26n checkpoint's native P3 width, not a Colab or dependency failure.
- Updated `validate_source_shapes` to validate NCHW rank, positive channel count, and stride-8 spatial grid while preserving the actual model channel width. The later LiteRT graph validation still compares exported P3 shape against the PyTorch source shape, so an altered or reordered output is not silently accepted.
- Updated the notebook's stated expected checkpoint contract to P3 `[1,64,128,128]`.
- Commits: exporter `3992ea58621dca48805820247b7e6ab090e6170c`; notebook `929744e307eaa9096dc78b9c95ce320c26329379`.
- **Important compatibility boundary:** the existing Android VisDrone runtime profile and native HTP initialization currently require 128 P3 channels at 1024 input and use 128-channel descriptors. Therefore this custom YOLO26n export, even if it now succeeds, is not yet Android-runtime compatible. Do not import it into the current VisDrone runtime. Native/runtime profile migration and device validation are separate work.
- The corrected exporter has not yet been rerun in Colab. No W8A8 artifact, Android build, or physical-device validation is confirmed. `main` unchanged.

## Enforce YOLO26n native P3=64 export ABI — 2027-01-02
- Fixed the remaining hard-coded [1,128,128,128] check in the LiteRT graph validator. The earlier PyTorch source-shape validator already accepted the YOLO26n width, but the post-conversion LiteRT validator still rejected it; this was the exact remaining blocker after the live Colab traceback.
- Exporter now requires the intended YOLO26n P3 shape [1,64,imgsz/8,imgsz/8] at source and verifies that the exported LiteRT P3 exactly matches the source tensor and the 64-channel contract. No padding, truncation, or runtime adaptation is performed here.
- Updated the one-click notebook to read the generated sidecar and refuse packaging unless input [1,3,1024,1024], detections [1,14,21504], and P3 [1,64,128,128] all match exactly.
- Exporter commit: ee3432cc09d13ca23b0fda119fd99ffc55cca2a2; notebook commit: a4713dd63cc444166cc00f8678e8ad888012b4ae on feature/yolo26n-hybrid-int8-production.
- GitHub source edits completed. Static source/read-back verification pending; live Colab export, model artifact, Android runtime compatibility, CI and physical-device validation are not verified. main unchanged.


## Calibration audit metadata compatibility — 2027-01-02
- Live Colab run completed W8A8 quantization (reported quantized model size 2.82 MiB) and then failed while assembling the sidecar audit: calibration manifest frame records did not contain the optional `source` field; the exporter also assumed every frame had an `id`.
- Updated audit serialization to use a stable frame identifier fallback (`id`, then manifest-relative image path, then index) and include session labels only when both `source` and `session_id` are actually present. Required calibration image/hash validation and model tensor checks are unchanged.
- Exporter commit: 29b5fe60cc21844f310d7cef3b76fff43a0a850d on `feature/yolo26n-hybrid-int8-production`. The notebook fetches the exporter from this branch at runtime, so rerun the same notebook to pick up the fix.
- **Source change committed; no live rerun after this fix.** The 2.82 MiB quantization log confirms the quantizer stage ran, but final exporter success, sidecar generation, packaged artifact, Android compatibility, CI and physical-device validation remain unverified. `main` unchanged.


## Colab calibration reuse scan performance — 2027-01-02
- Diagnosed the apparent pause after checkpoint SHA output: the notebook checksum-verifies every frame in every discovered calibration run, and the previous list comprehension continued scanning older runs even after finding a valid newest run. There was no progress display.
- Updated the notebook to stop at the first valid run in newest-first order and show a tqdm progress bar while verifying frame hashes. Calibration integrity checks are retained.
- Notebook commit: e38436eb89e4e76f6ef317327360a87ffcf98476 on `feature/yolo26n-hybrid-int8-production`.
- GitHub read-back verified valid notebook JSON, one code cell, progress reporting and early-stop logic. **This fixes the scan logic statically; it has not yet been rerun in Colab.** The currently running old notebook cell does not receive this change; rerun the updated notebook to use it. No export or device validation claimed. `main` unchanged.
