# Vulkan GMC Test Lab

## Scope

This experiment adds an optional Vulkan implementation of the image-processing part of sparse optical-flow GMC for Test Lab only. The existing Rust CPU implementation remains the correctness reference and fallback.

Out of scope:
- USB Capture and its frame path;
- FastRPC one-copy and HTP tensor transport;
- YOLO preprocessing and detector outputs;
- production tracker behavior or defaults;
- zero-copy transport.

## CPU reference contract

The reference is `testlab/tracker-rust/src/gmc.rs`:
- luma is reduced to half resolution;
- up to 400 corners are selected with quality level 0.01 and 3x3 structure-tensor response;
- pyramidal LK uses a 21x21 window, up to 3 pyramid reductions (4 images total), 30 iterations and epsilon 0.01;
- a similarity transform is estimated from valid point pairs by the existing CPU RANSAC;
- translation is scaled back to full-resolution coordinates.

GPU output must preserve the same coordinate convention: point pairs are in half-resolution image coordinates. CPU RANSAC and warp scaling remain unchanged.

## GPU stages

Implemented in the Test Lab-only lazy pipelines of the existing Vulkan YUV Runtime (same VkInstance/VkDevice/queue):
- `vulkan_gmc_half_gray.comp`: luma-plane resampling to CPU-reference half-size grayscale, including row stride and round-to-even fixed-point weights.
- `vulkan_gmc_corner_response.comp`: Sobel structure-tensor minimum-eigenvalue response.
- `vulkan_gmc_corner_compact.comp`: 1%-of-maximum threshold and 3x3 local-maximum candidate compaction; bounded 32768-candidate scratch list, then strongest 400 selected entirely on GPU by bitonic sorting and a GPU materialization pass; no candidate or selected-corner readback occurs.
- `vulkan_gmc_pyrdown.comp`: 5x5 Gaussian pyramid reduction.
- `vulkan_gmc_scharr.comp`: packed signed-int16 Scharr derivatives for each pyramid level.
- `vulkan_gmc_lk.comp`: sparse pyramidal LK, one cooperative 32-, 64- or 128-lane workgroup per previous-frame corner (64 lanes remains the default), using the CPU reference's 21x21 window, up to 4 image levels and 30 iterations. It uses FP32 interpolation/accumulation rather than the CPU's fixed-point rounding, so numerical parity must be measured.

The Kotlin/JNI direct-luma API runs these stages, retains double-buffered pyramid/derivative resources and previous-frame corners, and returns compact LK correspondences. On a GPU-stage failure the Test Lab caller explicitly resets temporal GPU history before falling back to CPU GMC, preventing stale two-frame LK pairs. The GMC pipelines initialize lazily, so the existing production YUV path does not create these pipelines unless the Test Lab GMC API is called. A dedicated Test Lab video benchmark first checks a synthetic +6-pixel luma translation (expected +3 pixels at half resolution), then exercises the full frame-to-frame path on `testvideo-v1.mp4`; it reports wall time, caller-thread CPU time and thermal start/end.

1. Upload/copy the visible luma plane with its row stride.
2. Build the half-resolution grayscale frame, Gaussian pyramid and Scharr derivatives on GPU (implemented).
3. Compute corner scores, threshold at 1% of the frame maximum, perform 3x3 local-maximum suppression and select the strongest 400 points (implemented; candidate overflow fails closed; Test Lab resets GPU history and uses CPU GMC fallback).
4. Run sparse pyramidal Lucas-Kanade on GPU using the existing 21x21 / up-to-3-level / 30-iteration settings (implemented with FP32 arithmetic; fixed-point parity still requires validation).
5. Read back at most 400 compact point correspondences/statuses (implemented).
6. Pass valid pairs into the existing Rust similarity RANSAC; keep the warp fit and tracker state on CPU. GPU flow is passed through a Test Lab-only tracker API; CPU luma GMC remains the fallback/reference when GPU processing fails or fewer than five valid LK pairs remain. The Test Lab resets GPU temporal history before CPU fallback. Kalman filtering, association, lifecycle and track IDs are unchanged.

The previous frame pyramid and selected corners should remain in persistent GPU buffers between calls. A reset or frame-size change clears GMC history.

## Adreno optimization experiment (Test Lab only)

The optimization branch targets at least 2x lower full-call GMC wall time on Galaxy Z Fold 7 (Snapdragon 8 Elite / Adreno), aiming for p50 <= 7.2 ms from the approximately 14.4 ms benchmark baseline. This is a target, not a claimed result.

### Profiling first

The current optimization branch now creates a lazy 8-query timestamp pool when the selected compute queue advertises non-zero `timestampValidBits`. It records seven GPU intervals in the existing GMC command buffer and reads them only after the existing submission fence: half-gray, corner response, compaction, combined sort+select, pyramid, Scharr and LK. The benchmark CSVs append `gpu_stage_ms` / `gmc_gpu_stage_ms`. The first frame reports LK as not executed. If timestamp queries are unsupported, the CSV records `gpuTimestamp=unsupported`; full-call wall and caller CPU timing remain available.

Add Vulkan timestamp-query instrumentation around:
1. half-gray conversion;
2. corner response;
3. threshold + NMS + candidate compaction;
4. candidate ordering and top-400 materialization;
5. Gaussian pyramid construction;
6. Scharr gradients;
7. pyramidal LK;
8. final flow visibility/readback and fence wait.

Record timestamp support and valid timestamp bits. Keep full-call wall time and caller-thread CPU time separate. Retrieve all query results after the existing submission fence; do not add a per-stage wait or extra submission merely for profiling.

### Current corner-selection baseline

The standalone `gmc-sort-ablation` test has been removed. Fused 256-lane workgroup bitonic remains the selected GPU top-400 baseline and is not changed by the LK optimization suite. Candidate ordering, score/pixel tie-breaks, overflow handling and GPU-only corner residency remain fixed while LK variants are compared.

### Candidate-selection alternatives

The first code optimization is a fused-workgroup bitonic network: each 256-lane workgroup performs the initial 2..256 local network in shared memory, while only cross-workgroup compare distances remain separate dispatches; the <=128 merge tail is fused into one local dispatch per global stage. This reduces the command sequence from 120 compare dispatches to 36 for 32,768 candidates (1 initial local + 28 cross-workgroup + 7 local merge-tail dispatches), preserving the bitonic comparator and score/pixel tie-break. A host-side algorithm simulation was checked against the original network for 512, 1,024, 2,048 and 32,768 keys; shader compilation and Adreno runtime parity still require validation.

Keep GPU bitonic as the correctness/performance baseline. Add independent Test Lab variants:
- hierarchical local top-K: each tile emits a bounded local winner set, followed by a small global merge;
- radix selection: find the top-K score boundary without fully sorting all candidates;
- current bitonic top-400.

Preserve deterministic tie-breaking (score then linear pixel index), candidate-overflow fail-closed behavior, and GPU-only candidate/selected-point residency. Never read candidate lists or selected corners back to CPU. Compare selector time and total GMC wall time; replace bitonic only when end-to-end GMC improves.

Assess spatial coverage, not just score ordering: report occupied image-grid cells, per-cell selected counts, selected-corner displacement/match rate against baseline, and downstream valid LK count. A faster selector that clusters points or destabilizes RANSAC is not acceptable.

### Unified LK optimization benchmark

The standalone `gmc-lk-ablation` and `gmc-sort-ablation` entries are replaced by one Test Lab entry: `gmc-lk-optimization-benchmark`. The current shared-tree LK reduction remains the baseline; subgroup arithmetic is disabled and is not part of the selected path.

The focused suite compares the baseline against one combined candidate, selected from the preceding independent measurements:
- combined candidate: 128-lane shared-tree workgroup plus tile reuse (skip reload when the integer LK window origin is unchanged) and incremental update (for a one-pixel shift, preserve the overlap and load only the newly exposed strip). The existing tileCache=3 mode already combines same-origin reuse and incremental one-pixel updates; larger shifts trigger a full refresh.
- workgroup-size selection: the combined candidate uses the existing 128-lane shader; the reference remains 64 lanes. The rejected 32-lane candidate is not rerun.
- convergence profiling remains enabled in the CSV; early-exit behavior is held constant between reference and candidate so the combined tile/workgroup effect is isolated.

The A/B runner decodes two identical source streams and alternates reference/candidate block order (AB/BA) in eight-frame blocks. Each pair is checked for matching source PTS and CRC32. The CSV records per-frame wall time, caller CPU time, GPU LK timestamp, valid-flow count, flow CRC32, per-level iteration averages, flow endpoint deltas, source-corner displacement, 4x4 corner coverage, thermal state and Rust CPU RANSAC warp deltas.

The suite also runs a synthetic known-translation check: a +6-pixel luma shift should produce approximately +3 pixels of half-resolution LK flow and approximately +6 pixels of full-resolution translation after the unchanged Rust similarity RANSAC. A candidate is marked rejected if it changes the valid-flow mask, flow endpoints, corner distribution or RANSAC warp beyond the configured tolerances. Speedup alone is not sufficient.

Each run writes a timestamp-unique `gmc-lk-optimization-*.csv`; all retained runs are included in the diagnostic ZIP. The test switches and experimental shader paths are Test Lab-only. The production USB/UVC path, FastRPC one-copy transfer, detector, tracker and guidance remain unchanged.

### Acceptance gates

A candidate is eligible only when:
- full-call GMC p50 is at least 2x faster on the same device, video, frame sequence and thermal conditions, or is reported honestly as a partial improvement;
- p95 and worst-case latency are also reported;
- valid LK flow count and spatial coverage remain adequate;
- camera-motion transform error vs CPU reference does not materially regress;
- track continuity / ID fragmentation does not materially regress on moving-camera footage;
- no intermediate GPU-to-CPU readback is introduced;
- production tracker, guidance, USB Capture and FastRPC one-copy paths remain unchanged.

All tuning switches and candidate implementations remain Test Lab-only until separately reviewed. The production path must not change as part of this experiment.

## Correctness and performance gates

Before considering the GPU path useful:
- compare GPU corner count/locations against CPU reference (report match rate and displacement);
- compare LK valid-point mask and point displacement;
- compare resulting 2x3 warp matrix against CPU reference;
- validate synthetic translations, rotations, scale changes, low-texture frames, borders, stride padding and frame-size resets;
- compare track ID persistence on moving-camera footage, not only a fixed-camera video;
- report GPU stage wall time, synchronization/readback time, tracker update time, process CPU core equivalents and thermal state separately.

No performance claim is accepted from shader timing alone. End-to-end CPU savings and total frame latency on the Galaxy Z Fold 7 are required.

## Vulkan implementation constraints

- Reuse the current YUV Runtime/device/queue and serialize access with its existing mutex.
- Keep GPU intermediate images, pyramids, corner scores and LK scratch buffers device-resident.
- Use explicit compute-to-compute and compute-to-host barriers.
- Flush/invalidate mapped memory when memory is non-coherent; do not assume UMA implies coherence.
- Keep readback bounded to compact correspondences; never read back full pyramid or response maps.
- Retain CPU fallback on Vulkan initialization, dispatch or validation failure.


### Combined LK candidate retest

The focused A/B run contains exactly one candidate: combined-tile-reuse-incremental-workgroup-128 (tileCache=3, workgroup=128, vectorized loads disabled, existing convergence early-exit unchanged). The reference is baseline-shared-tree (tileCache=1, workgroup=64). It retains the existing AB/BA eight-frame block interleave, matching PTS/source CRC checks, flow endpoint and valid-mask gates, 4x4 corner coverage, per-level iteration counters, thermal telemetry and Rust RANSAC warp comparison. No production path, subgroup reduction, FastRPC transport or zero-copy behavior changes.
