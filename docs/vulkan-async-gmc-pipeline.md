# Vulkan asynchronous GMC pipeline — investigation and implementation plan

## Scope and invariants

Goal: reduce end-to-end frame age and CPU blocking by overlapping independent CPU, Vulkan-compute, and FastRPC HTP work. This is not a request to run dependent GMC frames concurrently or to increase GPU contention blindly.

Preserve:
- VisDrone-YOLO26s-W8A8, FastRPC HTP, P3 contract, GMC top-K=128 and WIN=21.
- Strict frame/PTS ordering for GMC history and Rust tracker updates.
- No CPU GMC fallback, no NV21 UVC AI path, no COCO path.
- Bounded latest-frame behavior; stale frames may be replaced, but buffers must never be reused while a GPU submission or inference still owns them.
- No claims of Fold 7 validation without a physical test.

## Findings from the merged main snapshot

Audited at merge commit `0376782dfde7953177b0547f5849eba43a6fbae3`.

### 1. GMC currently has a single blocking Vulkan submission path

In `ai-preprocess/src/main/cpp/vulkan_yuv_preprocessor.cpp`:
- `Runtime` owns one `VkQueue`, one primary `VkCommandBuffer` and one `VkFence` (roughly lines 72–82).
- GMC resources are attached to the same Runtime. The comment at line 90 explicitly says GMC shares the Runtime device, queue, command buffer and fence.
- `runGmcCornerPipeline` (roughly lines 512 onward) uses shared scratch buffers (`gmcLuma`, scores, maximum, candidates, candidate count and flow). Only the history pyramids/gradients/points use two ping-pong slots.
- Each GMC call records into the one command buffer, submits to the one queue and immediately calls `vkWaitForFences(..., UINT64_MAX)` (roughly lines 879–887). It then reads query results and copies the flow back to the JNI array before advancing `gmcPreviousSlot`.
- The ordinary Vulkan YUV dispatch also reuses the same command buffer/fence and waits synchronously (roughly lines 956–1009).

### 2. A global native mutex serializes GMC and HTP entry points

The same translation unit has one global `gMutex` (around line 183). JNI entry points for GMC and the reduced-copy HTP path take this mutex. In particular, GMC frame entry points and `nativeRunReducedCopy*Htp` both lock it. Therefore moving Kotlin calls onto different executors alone will not create GPU/HTP overlap: the native mutex and shared Runtime resources serialize them.

### 3. Current detector call graph is serial

- `VisDroneDetector` implements `CadencedDetector`, not `PipelinedDetector`.
- Its `detect(frame, runNeuralInference)` performs GMC first, then (when scheduled) the reduced-copy Vulkan/HTP path, then decode/P3 sampling and Rust tracker update.
- `LatestFrameProcessor` only uses its separate preprocess and inference executors for an actual `PipelinedDetector`. With the current VisDrone detector it follows the single serial detector worker path.
- The generic two-stage interface exists, but it is not currently used by this detector.

### 4. GMC has a real temporal dependency

`runGmcCornerPipeline` chooses the previous history slot, uses its points and pyramid for LK, and only advances the history slot after GPU completion and host readback. A naive three-command-buffer/three-fence change is unsafe while scratch buffers, selected-point count, history metadata and output flow remain shared. GMC submissions must preserve frame order and the N→N+1 history dependency.

## Proposed implementation sequence

### Phase A — establish ownership and observability (first implementation step)
1. Add explicit native timing for mutex wait, command recording, queue submit-to-fence, GPU timestamps and readback/copy. Do not infer queue wait from the whole detector wall time.
2. Define per-in-flight-slot ownership for input staging, GMC scratch/output, descriptor state, command buffer and fence. Keep temporal history as an ordered ping-pong chain; do not allow slot reuse before its fence and host readback complete.
3. Separate HTP session synchronization from Vulkan GMC synchronization only after all shared Vulkan resources used by the HTP preprocessing path have explicit ownership. A mutex split by itself is not sufficient.

### Phase B — asynchronous Vulkan submission
1. Add a bounded ring (initially 2–3 slots) with one command buffer and fence per slot.
2. Submit work without an immediate infinite wait; poll/wait only when the corresponding slot result is required by the next ordered consumer.
3. Keep all GMC frames submitted in PTS order. Use explicit Vulkan memory dependencies between sequential submissions where a later GMC frame reads the previous frame's history.
4. Never reuse mapped input, descriptors, output buffers or query ranges until the owning fence is signaled and readback has completed.
5. Keep shutdown/reset/reinitialization safe: drain in-flight slots before destroying Runtime or resetting GMC history.

### Phase C — overlap independent stages
1. Split VisDrone processing into an ordered GMC/preprocess stage and an ordered HTP/decode/tracker stage only after the native ownership model permits safe overlap.
2. Let the next frame's GMC GPU work overlap the previous frame's FastRPC HTP execution where the Qualcomm session API and buffer lifetimes permit it.
3. Keep Rust tracker updates serialized in frame PTS order; each prepared frame owns its GMC flow and metadata until consumed.
4. Retain latest-frame replacement with explicit close/release semantics for dropped prepared frames.

### Phase D — validation
- Compare identical clips and device conditions before/after: frame age p50/p95, queue wait, GMC wall/fence wait, GPU timestamps, HTP wall, tracker wall, submitted/replaced counts, detector FPS and tracker FPS.
- Add native stress tests or deterministic test seams for slot reuse, out-of-order completion handling, reset/close with work in flight, and dropped-frame cleanup.
- CI must pass before any device build is called ready. Fold 7 validation must verify correctness and thermal/power behavior.

## First decision

Do not immediately parallelize multiple GMC frames. First make per-submission resource ownership explicit and measure native mutex wait separately. The likely safe first win is overlapping one frame's HTP execution with the next frame's ordered GMC work, not concurrent mutation of the GMC history chain.


## Instrumentation now present on the work branch

The first measurement-only implementation adds:
- `nativeMutexWaitMs` and `nativeMutexHoldMs` to GMC timing and reduced-copy HTP reports.
- Separate host timings for `queue_submit` and `fence_wait`, while retaining the existing `submit_fence_wait` aggregate for compatibility.
- `gpuTimestampMs.total` from the first to last GMC GPU timestamp, alongside the existing per-stage GPU timings.

This should let the next device log distinguish (a) waiting to enter the global native mutex, (b) time spent in `vkQueueSubmit`, (c) actual host wait for the fence, and (d) GPU timestamp span. It does not yet make submissions asynchronous.


# Expanded scope: whole-SoC task graph (CPU + Adreno + HTP)

The goal is broader than asynchronous GMC. DroneGCS should schedule every eligible stage across CPU, Adreno GPU and Qualcomm HTP, with bounded in-flight work and explicit dependencies. This is a task-graph/pipeline project, not "put every function on another thread".

## Current VisDrone frame task inventory

| Stage | Current execution resource | Dependency / safe concurrency |
|---|---|---|
| MediaCodec decode and source delivery | MediaCodec / Android codec threads | Can run ahead of AI within a bounded queue; source output buffer must be copied or retained until consumers finish. |
| Source YUV/YUYV acquisition and ownership transfer | Source thread + direct buffers | Can overlap compute for older frames; never mutate/recycle a buffer still referenced by GPU/HTP. |
| GMC luma preparation, pyramid, Scharr, corners, sorting, selection, LK | Adreno Vulkan | GMC temporal history is ordered N→N+1. Independent stateless preprocessing may overlap only with distinct owned resources and correct queue synchronization. |
| YUV→CHW FP32 preprocessing | Adreno Vulkan | Candidate to overlap with previous-frame HTP, once separate command/resource slots and mutex domains exist. |
| FastRPC input transfer + YOLO26s W8A8 | Qualcomm HTP + native host call | Detector cadence already skips many frames. HTP session calls must remain serialized unless runtime explicitly documents safe concurrent executions with separate IO buffers/session. |
| Detection output decode, thresholding and NMS | CPU | Can operate on frame N after HTP completion while GPU begins independent work for N+1, provided output storage is frame-owned. |
| P3 feature sampling | Adreno Vulkan | Currently occurs after YOLO decode and uses shared Runtime/lock. Can be scheduled after candidate coordinates exist; must complete before tracker association if tracker consumes descriptors. |
| Rust tracker association/update | CPU / Rust | Strict frame PTS order; consumes that frame's GMC flow, detections and P3 descriptors. Keep serialized. |
| Result mapping, diagnostics and UI callback | CPU | Mapping/diagnostics can run after tracker result; UI callback must not block compute workers. |
| Device telemetry / logger | CPU background | Periodic and low priority; must not contend with frame-critical workers or write synchronously in the hot path. |

## Key architectural correction

The existing `PipelinedDetector` contract and `LatestFrameProcessor` already support one generic overlap: preprocessing on a dedicated worker while inference is serialized on another worker. However, the active `VisDroneDetector` implements only `CadencedDetector`, and its `@Synchronized detect()` performs GMC → optional Vulkan preprocessing + HTP → CPU decode → GPU P3 sampling → Rust tracker in one serial call. Therefore the generic two-stage path is currently unused by the production VisDrone runtime.

The first useful refactor is not to blindly make `VisDroneDetector` implement `PipelinedDetector`. Its current preprocessing method bundles Vulkan work and HTP execution under one global native mutex and shared Runtime. Instead, introduce explicit frame-owned stage products and a scheduler contract with typed dependencies:

1. `FrameInput`: immutable frame identity (PTS, source clock, dimensions, format) and owned source planes.
2. `GmcResult`: frame identity + ordered GMC flow/history completion token.
3. `PreparedTensor`: frame identity + owned CHW staging slot and HTP input transfer state.
4. `DetectionOutput`: frame identity + owned detector output tensor.
5. `P3Descriptors`: frame identity + descriptor buffer.
6. `TrackedResult`: frame identity + tracker output.

The task graph should allow:
- CPU source/decode for N+2 while GPU GMC for N+1 is running.
- GPU GMC for N+1 to overlap HTP inference for N, once native lock/resource ownership is split safely.
- CPU decode/NMS for N after HTP completion while the next eligible frame is being prepared.
- P3 sampling for N after detections are known, with tracker N waiting only on its own GMC + P3 + detection dependencies.
- UI/telemetry/logging to consume immutable completed results without holding native or tracker locks.

It must NOT allow:
- GMC history updates out of PTS order.
- Rust tracker updates out of PTS order.
- Reuse of source planes, CHW input, HTP output, descriptor buffers, command buffers, descriptor sets, query ranges or fences while an in-flight task still owns them.
- Unbounded queues. Latest-frame replacement remains the policy for work not yet started; in-flight work is drained or safely discarded only at explicit ownership boundaries.

## Scheduler and resource-pool design

Use bounded, stage-specific pools rather than a single global executor:
- source/decode: Android-owned, bounded handoff;
- CPU prep/decode: small fixed worker pool, measured before increasing parallelism;
- Vulkan: one queue initially, per-slot command buffer/fence/descriptors/scratch; serialize only temporal GMC history mutation;
- HTP: one serialized session worker initially, with per-frame IO ownership; investigate multi-execution only if QAIRT/FastRPC API and hardware support are proven;
- Rust tracker: one ordered consumer;
- diagnostics: low-priority asynchronous consumer.

A slot has an explicit lifecycle (FREE → WRITING → SUBMITTED → GPU_COMPLETE → HOST_CONSUMED → FREE). Cancellation/replacement may happen only before submission or after completion/readback; never recycle an in-flight slot. Each result carries PTS/frame sequence so stale or out-of-order completions cannot corrupt tracking.

## Revised implementation phases

### Phase A — measure and map (current)
- Separate native mutex wait/hold, Vulkan queue submit, fence wait, GPU timestamp span.
- Add/verify per-stage CPU timing and source queue timing.
- Map every native shared resource and lock owner, including P3 sampling, HTP session init/run/close and GMC reset/configuration.
- Establish same-clip baseline p50/p95 and thermal/power baseline.

### Phase B — resource ownership and lock domains
- Give Vulkan submissions explicit per-slot resources.
- Separate HTP session lifetime/serialization from Vulkan command/resource synchronization; do not remove locks until each shared object has a replacement ownership rule.
- Keep GMC history as an ordered state machine independent from per-submission scratch/output slots.
- Make P3 and preprocessing APIs consume/produce frame-owned buffers.

### Phase C — stage graph
- Split VisDrone into GMC, tensor preparation, HTP, CPU decode/NMS, P3, ordered Rust tracker and result mapping stages.
- Schedule only dependency-ready tasks; bound each queue and expose queue depth/wait/drop counters.
- First target overlap: GMC(N+1) + HTP(N); then CPU decode(N) + GPU prep(N+1); then P3/tracker handoff.
- Preserve adaptive detector cadence and latest-frame semantics.

### Phase D — optimize and validate
- Tune CPU worker count and thread priorities only from measured CPU contention; do not starve MediaCodec, UI or USB capture.
- Tune GPU queue depth and slot count (2 then 3) from p95 frame age and thermal/power, not assumptions.
- Investigate parallel HTP executions only after confirming API/session concurrency guarantees.
- Validate result identity/order, no buffer reuse races, no leaks on close/reset/error, and tracker continuity.
- Compare p50/p95 capture-to-result age, source queue wait, per-stage CPU/GPU/HTP timings, frame replacements, detector/tracker FPS, CPU/GPU utilization, thermal and battery drain.

## Acceptance criteria

A change is accepted only if it improves end-to-end p50/p95 frame age or sustainable throughput under the same clip and device conditions, without reducing detection/tracking quality, losing frame order, introducing unbounded buffering, raising thermal throttling, or breaking source lifecycle. Lower isolated stage latency alone is not sufficient.
