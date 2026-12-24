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
