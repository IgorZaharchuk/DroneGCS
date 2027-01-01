# DroneGCS Test Lab — validation gaps

## Current build gates — 2027-01-01

### Implemented in source; CI/device evidence pending

- Vulkan native runtime is compute-only: GMC QF0/queue2, YOLO QF1/queue0, Vulkan Present/swapchain removed. QF0/queue0 and queue1 are allocated but unused because queue indices are contiguous.
- Test Lab display uses its separate SurfaceControl child layer; Production display routing has not been migrated to HWC.
- One Adaptive Performance Manager / ADPF session coordinates GMC/LK/Rust tracker and YOLO. Processing time, frame age, CPU/GPU timings and deadline misses remain separate per-workload signals.
- Read-only SurfaceFlinger context for `DroneGCS-TestLab-BufferVideo` is sampled every 10 seconds when device telemetry/logging is active.
- Existing UVC viewing session is limited to 60 seconds; the full Walksnail validation archive still needs to be collected from the Fold 7.

### Physical-device validation still required

1. Confirm actual GMC/YOLO queue family/index and actual QF0 global-priority acceptance/application.
2. Confirm ADPF target/hint transitions under compute pressure, backlog-only frame age, deadline misses and thermal stress.
3. Confirm SurfaceFlinger reports DEVICE/CLIENT/MIXED for the exact Test Lab layer on both displays; no DEVICE result is assumed.
4. Collect one complete 60-second Walksnail UVC archive with capture FPS, frame age, processing timings, GMC/LK/YOLO, CPU/GPU, HTP, thermal and ADPF logs.
5. Verify no capture stalls, unbounded buffer growth, frame drops or regressions.
6. Keep Segmentation, Orientation and Depth out of this build; they are future-version work only.

### Evidence labels

- `implemented`: source changes are present.
- `CI-passed`: current branch-head CI succeeds.
- `device-verified`: a real Fold 7 archive or live test confirms the behavior.

Do not promote a result to CI-passed or device-verified without the corresponding evidence.

---

# Production tracker validation gaps

This file is the executable-test inventory for the issues reviewed against the current
`feature/production-gpu-gmc-yolo26` head. Ignored tests are deliberate known-gap markers:
they document expected behavior but do not make the current CI red. Remove each ignore only
after the implementation and its device evidence satisfy the gate.

## GMC / RANSAC

- [x] Clean similarity transform with rotation + scale + translation (Rust unit test).
- [x] Repeated-source degeneracy rejection (Rust unit test).
- [ ] Insufficient flow returns a distinguishable `Unavailable`, not a successful identity warp.
- [ ] Outlier-dominant flow (20 coherent pairs among 400) is rejected rather than fitting a weak model.
- [ ] Minimum inlier count and ratio are enforced; candidate thresholds must be benchmarked on
      static, translating, rotating, scaling and moving-object-dominant footage before adoption.
- [ ] Scale and translation plausibility gates are exercised at boundary and out-of-range values.
- [ ] Collinear / near-collinear and near-zero-baseline samples are covered separately from
      repeated-point degeneracy.
- [ ] GPU LK and CPU reference agree on half-pixel coordinates, valid-pair masks and final warp
      on the same deterministic image fixtures.
- [ ] Tracker-level test proves the chosen unavailable policy: suppress output/reset temporal
      state OR explicitly continue with identity. The policy must match the production spec.

## Synthetic virtual-camera device benchmark

- [x] Test Lab harness added for deterministic pan, fast pan, yaw/roll, zoom, combined
      manoeuvre and reversing-jitter trajectories. It records exact inter-frame similarity
      ground truth, GPU LK timings/valid pairs, production Rust RANSAC inliers and residuals,
      transform error, and synthetic single-object track-ID continuity.
- [ ] Run the harness on the Galaxy Z Fold 7 and inspect every scenario's CSV before setting
      numeric accuracy/performance acceptance thresholds.
- [ ] Extend the controlled affine test with depth-layer parallax, perspective change and
      rolling-shutter distortion. The current global similarity warp deliberately does not
      model those effects and is not flight qualification.

## Build boundary and runtime architecture

- [ ] Move CPU luma/LK reference implementation into a `#[cfg(test)]` module and make Rayon a
      dev-dependency; inspect release `.so` symbols/dependencies to prove no CPU runtime path.
- [ ] Verify Production and Test Lab link the exact same Rust crate revision.
- [ ] HTP lifecycle test measures cold init, same-process detector recreation, activity recreation
      and failure/recovery separately; assert persistent-session reuse only where lifecycle-safe.
- [ ] HTP stage timings separate QNN environment, model/context creation, graph finalization,
      FastRPC allocation/copy and P3 output setup. Compare AOT context-binary only after this split.
- [ ] Vulkan overlap benchmark compares one queue vs independent queues with fence/resource
      correctness checks; report end-to-end preprocessing + GMC p50/p95, not summed stage timers.

## Model / tracker quality gates

- [ ] FP32-1280 vs W8A8-1280 per-class precision, recall and matched-box agreement on the same
      annotated frames; include person and small-object strata.
- [ ] P3 FP32 vs INT8 cosine-similarity distributions, intra-object vs inter-object separation,
      and reacquisition/ID-switch results. Tensor scale/zero-point validation alone is insufficient.
- [ ] Cross-class near-duplicate NMS gate paired with a positive control for legitimate overlapping
      different-class objects. Do not enable blanket cross-class suppression without both.
- [ ] Record the effective normal and recovery NMS settings in one shared config and test them.

## Parity-gated performance switches

- [ ] Vectorized loads, early exit and subgroup LK each require separate opt-in parity runs.
- [ ] Each run compares valid-flow masks, per-pair flow deltas, corner spatial distribution and
      final RANSAC warp; a speed-only result cannot pass the gate.
- [ ] GPU corner top-K alternatives (bitonic, hierarchical/local, radix) are compared end-to-end
      and must preserve corner distribution, valid LK flow and camera-motion accuracy.

## Device evidence required

Synthetic Rust/JVM tests cannot prove QNN startup, Vulkan queue overlap, P3 quantization quality,
or GPU/CPU parity on the Galaxy Z Fold 7. Those gates require device runs with versioned model
artifacts, source video/frame fixtures, CSV outputs and raw stage timings. Do not report them as
passed based only on host CI.
