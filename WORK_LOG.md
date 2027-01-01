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
