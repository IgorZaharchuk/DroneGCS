# Forward Collision Perception — detector and threat contract

**Status:** architecture specification; not implemented.  
**Scope:** shared detection/tracking contract for Test Lab and Production migration away from COCO toward VisDrone plus forward-FPV data.  
**Target device for performance validation:** Galaxy Z Fold 7 (SM-F966B / SM8750).  
**Rule:** this document does not authorize an automatic Production cutover or PR merge.

## 1. Design goals and non-goals

The primary task is to estimate whether an observed object may intersect the aircraft's future swept volume. This is not a general-purpose scene-understanding benchmark and not a promise of certified collision avoidance.

The pipeline must:
- preserve individual detections and stable track identities for tracking, tap-to-select and Follow;
- use object geometry, relative motion, trajectory intersection and uncertainty for threat assessment;
- keep semantic scene context separate from instance identity;
- reuse existing capture, preprocessing, inference and tracking stages where possible;
- optimize end-to-end frame age and track continuity, not isolated model FPS;
- keep the full video preview independent of the smaller AI input/ROI.

It must not:
- assign threat solely from class ID or confidence;
- treat monocular depth or GMC/optical flow as a metric range sensor;
- run detection, segmentation and depth concurrently on every frame by default;
- silently switch a selected target's track ID;
- describe an unvalidated obstacle estimate as a safety-rated avoidance system.

## 2. Canonical runtime taxonomy

The agreed functional taxonomy is:

| Canonical ID (symbolic) | Label | Meaning |
|---|---|---|
| 0 | `person` | Person or group represented by a dataset instance |
| 1 | `light_vehicle` | Bicycle, motorcycle, moped, scooter, tricycle and comparable light personal transport |
| 2 | `road_vehicle` | Car, van, truck, bus and comparable road vehicles |
| 3 | `other_drone` | Other UAVs/drones |
| 4 | `pole` | Poles and narrow upright supports |
| 5 | `wire` | Wires, cables and similar thin linear obstacles |
| 6 | `branch` | Branches and overhanging thin vegetation |
| 7 | `tree` | Tree trunks/crowns where represented as an instance |
| 8 | `wall` | Walls and facades |
| 9 | `fence` | Fences and rail-like barriers |

The numeric IDs above are **provisional contract examples**, not a declaration that existing model channel order already matches them. Freeze numeric IDs only in a versioned taxonomy manifest and model artifact metadata.

**Naming note:** `light_vehicle` is the currently agreed name, but it includes tricycles. Before freezing the manifest, decide whether to retain this historical name or rename it to a semantically broader `light_vehicle` / `small_road_vehicle`. Do not change runtime IDs or labels implicitly during model export.

### VisDrone mapping

- `pedestrian`, `people` → `person`
- `bicycle`, `motor`, `tricycle`, `awning-tricycle` → `light_vehicle`
- `car`, `van`, `truck`, `bus` → `road_vehicle`

Keep original dataset class ID/name and optional subclass metadata alongside the canonical ID for training audit and per-source evaluation. Do not let source subclass distinctions leak into runtime association unless a measured threat-assessment benefit justifies it.

VisDrone does not provide sufficient coverage for `other_drone`, `pole`, `wire`, `branch`, `tree`, `wall` and `fence` in the required forward-FPV operating domain. These need independently licensed sources and/or project-collected forward/oblique FPV data with explicit annotation policy. UAVid semantic segmentation remains a separate scene-context task, not a substitute for instance detections or track IDs.

## 3. Versioned model manifest

Every exported model must ship with a machine-readable manifest (for example JSON) and immutable provenance. The manifest is the source of truth; runtime code must not infer model semantics from a filename.

Required fields:

- `contract_version`, `taxonomy_version`, `model_id`, architecture and task;
- source checkpoint URI/revision and SHA-256; dataset names/versions, split identifiers and license/access terms;
- exporter, framework, converter and quantizer versions/commands;
- input tensor names, shape, layout, dtype, color/pixel interpretation, normalization and coordinate convention;
- output tensor names, count, shapes, layouts, dtypes and quantization parameters;
- class count and ordered canonical class IDs/names;
- score activation (none/sigmoid/softmax), box encoding and coordinate space;
- NMS mode (embedded or external), class-aware/agnostic behavior, thresholds and maximum candidate count;
- optional feature/embedding tensor description and tracker compatibility declaration;
- supported input profiles and device/backend validation records.

The model loader must reject incompatible or incomplete manifests. It must not silently guess tensor layout, class count, score activation, quantization or NMS semantics.

## 4. Input contract

The logical detector input is a bounded, owned image tensor derived from the current capture frame. Its physical source may be raw UVC YUYV or another explicitly supported camera path.

The manifest must declare:
- tensor layout (for example NCHW), channel order, dtype and normalization;
- exact width/height/profile and resize/letterbox/crop policy;
- source-frame dimensions and ROI transform needed to map boxes back to full-preview coordinates;
- pixel format conversion and colorimetry assumptions;
- buffer ownership/lifetime and synchronization boundary.

For the UVC fast path, preserve raw YUYV → Vulkan preprocessing → HTP where supported. Do not introduce Bitmap, an NV21 detour, an avoidable full-resolution crop copy, or an unbounded frame queue. Apply central/trajectory-aware ROI during existing preprocessing, not as a second inference. The full preview remains independent.

Compare 1280 and 960 profiles on the same holdout; 640 is diagnostic only unless measurements justify otherwise. ROI is accepted only if end-to-end frame age/cost improves without unacceptable loss of tiny/thin obstacle recall or target continuity.

## 5. Detection output contract

The runtime-facing detection is model-independent:

- canonical class ID and canonical label;
- confidence/score with declared activation and calibration semantics;
- bounding geometry in a declared coordinate space, mapped to full-frame coordinates before downstream use;
- optional polygon/mask or oriented geometry only when the model actually supplies and validates it;
- source class ID/name and subclass metadata for audit (not required by the runtime threat scorer);
- optional per-detection feature reference/embedding, with explicit validity.

The model adapter must normalize raw model outputs into this representation before class-aware NMS and tracker association.

Important: when source classes are merged (e.g. VisDrone bicycle + motor), merge their class scores/labels into canonical classes **before class-aware NMS**. Mapping only after NMS can leave duplicate overlapping detections from source subclasses.

The adapter must explicitly handle both raw channel-first outputs such as `[1, 4 + C, N]` and post-NMS outputs such as `[1, K, 6]` only when declared by the manifest. These formats are not interchangeable. The previously reviewed VisDrone candidate's `(1,300,6)` output is not a drop-in replacement for the current `[1,84,N]` Production decoder.

## 6. P3 / appearance descriptor and tracker contract

The existing path has a concrete legacy constraint:
- P3 feature tensor currently expected as `[1,64,H/8,W/8]`;
- tracker descriptor length is currently 256 values (four 64-channel feature points);
- native Vulkan preprocessing currently assumes 64 P3 channels;
- Production has a model-specific INT8 P3 quantization check (scale 0.020, zero-point -114).

These values are **legacy implementation facts**, not universal properties of VisDrone or YOLO26. They must move into the model manifest and adapter validation rather than remain hidden assumptions.

A model is tracker-compatible only after verifying:
1. P3 tensor name, shape, layout, dtype and quantization;
2. descriptor extraction algorithm and resulting descriptor length;
3. normalization and similarity metric;
4. stability across frames, scale/ROI changes and lighting;
5. native Vulkan and HTP support on the target device;
6. memory and latency cost.

The initial migration should prefer preserving the existing 64-channel P3 / 256-value descriptor contract if a suitable model can be trained/exported and validated without degrading detection. If not, introduce an explicitly versioned descriptor adapter and retrain/revalidate tracker association; never truncate, pad or reinterpret descriptors silently.

Canonical class mapping must happen before tracker association because the current tracker requires stable class identity across observations. Tracker must retain stable IDs through detector refresh gaps and ROI boundary transitions; target reacquisition must not silently replace the selected identity.

## 7. Threat assessment contract

Threat assessment is a separate deterministic/validated layer consuming tracks and available geometry. It does not redefine detections and does not create new identities.

Per-track input should include, when available:
- track ID, canonical class, current box/polygon and confidence;
- observation timestamp and age;
- image-plane position/scale history and relative motion estimate;
- camera/vehicle motion estimate with validity and uncertainty;
- optional depth/range/3D geometry with provenance, calibration and validity flags;
- object extent/shape estimate and its uncertainty;
- selected-target state, if relevant.

Aircraft input should include:
- current motion/attitude and coordinate-frame metadata;
- commanded or estimated future trajectory;
- aircraft body/rotor swept-volume geometry for the active configuration;
- prediction horizon and uncertainty bounds.

Threat output per track should include:
- threat state: `unknown`, `clear`, `potential`, `high`, `critical`;
- whether the predicted object volume intersects the predicted aircraft swept volume;
- time interval / closest-approach estimate only when the underlying geometry and timebase support it;
- relative-motion and geometry validity flags;
- uncertainty/confidence and reason codes;
- timestamp and age of all source observations.

A missing or invalid metric range must remain unknown; do not synthesize metres from monocular scale, bounding-box size, GMC or optical flow. Image-plane overlap may be used as a conservative cue, but must be labelled as such and must not be presented as validated 3D collision prediction.

Class is a prior for object-shape expectations, not a threat verdict. A small wire/branch intersecting the swept volume may be more critical than a large vehicle outside it. Thin-object recall and uncertainty calibration require dedicated evaluation.

## 8. Runtime scheduling and resource policy

- Keep full-resolution preview independent from AI input.
- Use bounded queues and discard stale frames rather than accumulating latency.
- Run tracker updates at suitable frame cadence; schedule detector refresh adaptively to preserve identity and recover missed tracks.
- Do not run segmentation/depth on every frame by default. Semantic segmentation is a lower-frequency scene-context path and must not block detection/tracking or Tap-to-Follow.
- Under thermal pressure, reduce segmentation/background work first, then adapt detector cadence/input profile based on measured quality; preserve selected-target lock.
- Avoid hidden CPU fallback for the primary inference path. Report backend and fallback state explicitly.
- Do not set FPS/latency targets as achieved until repeated Fold 7 measurements establish them.

## 9. Required evaluation and acceptance gates

Use a versioned, reproducible forward-FPV holdout with scene/video-level separation from training data. Include daylight, low light, motion blur, vibration, altitude/angle changes, clutter, thin wires/branches, poles, trees, fences, walls, other drones and moving traffic.

Report:
- per-class precision/recall and AP where meaningful; false positives per frame/sequence;
- tiny-object and thin-obstacle recall separately;
- canonical mapping confusion and source-subclass audit;
- IDF1/HOTA, ID switches, fragmentation, target-lock continuity and reacquisition;
- threat false-negative/false-positive rates, uncertainty calibration and time-to-intersection error only where ground truth supports them;
- capture/detector/tracker/segmentation FPS; frame age and E2E latency p50/p95; stale/dropped frames and queue depth;
- preprocessing, HTP, transfer, decode/NMS, tracker and context-path timings;
- peak/steady RAM, buffer occupancy/copies, CPU/GPU/HTP use, power and thermal state;
- sustained-run behavior under controlled and repeatable thermal conditions.

A migration gate is not passed by model-card metrics or CI alone. It requires dataset/license review, artifact provenance, output-contract tests, HTP/P3 validation, forward-FPV holdout quality, tracker identity tests and physical Fold 7 runtime/performance tests.

## 10. Migration sequence

### Gate 0 — contract and provenance
- Taxonomy naming is approved: `light_vehicle`. Freeze numeric IDs/version in the versioned manifest.
- Select candidate training data and document license/access/derivative/redistribution rights.
- Freeze model manifest schema and adapter conformance tests.
- Decide whether preserving the current YOLO26n P3 contract is feasible.

### Gate 1 — Test Lab adapter and candidate
- Implement the manifest-driven adapter in Test Lab only.
- Export candidate and verify tensor shapes/layouts/dtypes/quantization and canonical mapping before NMS.
- Validate HTP execution, P3 descriptor compatibility and tracker behavior.
- Compare 960/1280 and ROI profiles on the same holdout.
- Run quality, identity, thermal and sustained physical tests on Fold 7.

### Gate 2 — Production migration plan
- Only after Gate 1 passes, prepare a separate Production change plan covering model artifact generation, runtime adapter, rollback strategy, diagnostics and compatibility.
- Keep old Production model/artifacts available for rollback until the new path passes acceptance.
- Obtain explicit user approval before implementing the Production cutover.

### Gate 3 — controlled Production rollout
- Implement and validate Production independently; do not infer Production readiness from Test Lab success.
- Verify Release build/artifact, runtime backend, P3/tracker parity, physical Fold 7 behavior and rollback.
- Do not merge PR #15 until the user explicitly says «сливаем».

## 11. Current implementation gap

The audited code currently provides detection, tracking and GMC, but does not yet implement the full trajectory/swept-volume threat assessment defined here. Existing `Detection` carries class, label, confidence, box and track ID; it does not yet provide validated metric range, relative 3D motion, threat state or uncertainty.

The current Production/Test Lab detector paths still contain COCO-specific assumptions (80 classes, `CocoLabels`, `[1,84,N]` output); the generic decoder/reducer/NMS/core detection abstractions are more reusable. P3 64-channel / 256-descriptor / model-specific quantization are the principal integration constraints to resolve.

This specification is a design baseline. No model, weights, runtime code, APK or production behavior is changed by adding it.
