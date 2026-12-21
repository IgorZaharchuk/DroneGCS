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
