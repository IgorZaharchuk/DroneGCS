# VisDrone YOLO26s W8A8 / HTP validation plan

**Status:** engineering specification; no quantized model export or Production switch is implemented by this document.

## Goal

Qualify a repeatable **1024×1024 W8A8** VisDrone YOLO26s profile for Qualcomm HTP on the Galaxy Z Fold 7 (SM-F966B / Snapdragon 8 Elite). Keep the existing FP32 export as the Test Lab accuracy reference. Do not select a Production model until the quality, tensor-contract, HTP-execution, latency and thermal gates below pass.

## Current repository baseline (checked on 2026-12-23)

- Branch: `feature/testlab-production-parity`.
- HEAD at inspection: `0c8d44af97bb14483e0d108e48cfcb37dd4f91e8`.
- `testlab/scripts/export_visdrone_yolo26_litert.py` exports the two-output YOLO26 one-to-one graph and currently converts a FP32 PyTorch wrapper to LiteRT. It records actual input/output dtype, shape and quantization metadata in a JSON sidecar.
- `testlab/notebooks/export_visdrone_yolo26_litert_colab.ipynb` currently documents the 1024 FP32 export only.
- `ai-backend-litert` depends on LiteRT 2.4.1 and the Qualcomm plugin; CI stages QAIRT 2.52.0 libraries.
- `VisDroneDetector` currently describes and initializes a 1024 FP32 two-output FastRPC HTP session. The current native preprocessor supplies FP32 input. There is no checked-in W8A8 calibration/export flow in the inspected paths.
- The model contract is two outputs: raw one-to-one detections `[1,14,N]` and spatial NCHW stride-8 P3. At 1024, N is 21,504. P3 channels must be read from the actual exported model; do not assume a channel count in new tooling.
- No checkpoint, calibrated model, calibration images or generated model weights are to be committed to GitHub or bundled as a public CI artifact.

## Model profile and experiment order

1. **Reference:** current FP32 1024 export, used only in Test Lab for paired quality and output-contract comparison.
2. **Primary candidate:** 1024 W8A8 (8-bit weights and 8-bit internal activations), compiled/executed on HTP.
3. **Conditional candidate:** 960 W8A8, only as a separate export with its own calibration, manifest, quality/performance report and HTP proof. It is not an automatic runtime fallback and must not silently replace 1024.
4. **Precision alternatives:** W8A16 or W16A32 only if paired results isolate a material W8A8 quantization regression, and only for the affected graph/profile. Do not create a speculative profile matrix before evidence identifies the problem.

FP32 is a reference in Test Lab, not a Production fallback. No CPU inference fallback is permitted. If strict HTP initialization, graph partition/compilation or execution cannot be proven, the candidate fails closed.

## Calibration data requirements

- Start with at least 300–500 representative, unique frames; increase the set if class/scale/lighting coverage is inadequate.
- Include both VisDrone-like aerial imagery and real target-camera imagery from the intended Walksnail/UVC pipeline. Cover day/night or low light where relevant, exposure variation, motion blur, compression, altitude/distance and small/far objects.
- Ensure all ten original VisDrone source classes are represented where practical. Explicitly audit small-object and rare-class coverage; do not let abundant road scenes dominate calibration.
- Calibration images may be unlabeled, but every frame must have a stable ID, source, video/session ID, dimensions, preprocessing version and SHA-256. Do not fabricate or synthetically relabel real calibration examples.
- Keep calibration and quality-evaluation sets disjoint by source video/session, not merely by adjacent frame. Use a separate annotated evaluation set for recall/precision and box matching.
- COCO, COCO128, COCO weights, COCO calibration assets and COCO rollback paths are prohibited. The project is VisDrone-only.

## Export and artifact contract

The quantized exporter must:
- Verify the source checkpoint SHA-256 and exact ten-class VisDrone source-class order before loading/exporting.
- Pin and record PyTorch, Ultralytics, LiteRT exporter, QAIRT/QNN and converter versions.
- Record calibration manifest hash, ordered frame IDs, preprocessing contract and quantization method/options.
- Produce a model plus machine-readable sidecar manifest. Keep weights private and out of Git.
- Inspect the exported graph, rather than assuming dtypes or tensor order. Record every tensor's name, shape, shape signature, dtype, scales, zero-points and quantized dimension.
- Preserve both outputs: raw detections `[1,14,21504]` for 1024 and spatial stride-8 NCHW P3. Verify output semantics/order against the FP32 graph using deterministic inputs.
- Explicitly record whether the model input and both outputs are float or quantized. Do not infer W8A8 from an INT8 filename or weight dtype alone.
- Reject unsupported, missing, per-axis or per-tensor quantization metadata rather than silently assuming scale/zero-point values.
- Preserve the existing RGB NCHW input range and YUYV/YUV preprocessing parity. If the HTP graph accepts float input while quantizing internal ops, document that exact contract; if it requires INT8 input, implement and test the exact quantize/dequantize boundary without adding Bitmap/NV21 copies.

The manifest must include at least: profile ID, input size, source checkpoint SHA-256, model SHA-256, calibration manifest SHA-256, toolchain versions, input tensor contract, detection tensor contract, P3 tensor contract, quantization metadata, and export timestamp.

## HTP execution gate

- Run through the Qualcomm LiteRT plugin / FastRPC HTP path on SM-F966B.
- Capture the delegate/partition diagnostic that proves the intended graph operations are delegated to HTP. Record unsupported operations and partition boundaries; do not accept a model merely because session initialization returned success.
- For every measured inference, record backend identity, HTP execution status, delegate partition evidence, model SHA-256 and profile ID.
- A CPU execution or CPU partition used for model inference is a FAIL. Vulkan preprocessing/GMC and the Rust tracker remain separate stages and are not HTP inference.
- Preserve the active path: YUYV or CameraX YUV → Vulkan preprocessing/GMC → HTP → decode/NMS → P3 sampling → shared Rust tracker. No Bitmap, NV21 detour, CPU model inference or Production-only fork.

## Paired quality evaluation

Run FP32 1024 and W8A8 1024 on exactly the same held-out annotated frames, with identical preprocessing, decoder, NMS and tracker settings.

Report:
- precision, recall and AP/matched-box agreement overall and per original VisDrone source class;
- small-object/far-object recall by object-size bins and confidence thresholds;
- false positives and confidence calibration (including score distributions);
- detection box coordinate/size error and candidate-count differences;
- P3 feature agreement: cosine-similarity distributions, norm/scale distributions, intra-object versus inter-object separation, descriptor stability across adjacent frames;
- tracking continuity, ID fragmentation/reacquisition and class-history stability using the original source class plus canonical groups.

Do not hide source-class regressions by reporting only canonical groups. Canonical groups remain for NMS/association; original VisDrone class and history remain in metadata.

Acceptance thresholds must be agreed before reviewing final candidate results and recorded with the report. A quality gate cannot be waived solely because latency improves.

## Performance and thermal evaluation

- Measure warm and cold initialization separately.
- Capture p50/p95 for preprocessing, HTP wall time, HTP run, decode/NMS, P3 sampling, tracker update, complete detector pipeline and callback-to-result/frame age. Keep GPU timestamps distinct from wall-clock wait time; do not add nested timings as if sequential.
- Report capture FPS, processed FPS, replaced/dropped frames and end-to-end frame age, not just model inference FPS.
- Run a sustained 3–5 minute minimum after warm-up, logging Android thermal status, battery temperature and RootCore CPU/GPU/HTP telemetry where the driver exposes it. Mark unavailable counters honestly; battery temperature is not SoC temperature.
- Repeat comparable runs at a controlled initial thermal state. Compare 1024 W8A8 with FP32 reference on the same device and input sequence.
- A 30 ms full-cycle target is a performance objective, not a pass criterion until the measured stages and frame age demonstrate it.

## Promotion gates

A candidate may be proposed for Production only after all of these are true:
1. Source checkpoint and calibration set identities are reproducible.
2. Exported detection and P3 tensor contracts pass automated checks.
3. Paired quality evaluation meets predeclared overall, per-class and small-object thresholds.
4. P3 descriptor/tracker behavior remains within agreed thresholds.
5. HTP partition and per-inference execution evidence prove strict HTP use with no CPU inference fallback.
6. Z Fold 7 latency, frame age, sustained thermal behavior and stability meet predeclared targets.
7. Test Lab and Production package parity/build checks pass; Test Lab diagnostics remain physically excluded from Production.
8. The user explicitly approves the Production profile change.

Until then, keep the current Production profile unchanged. Do not add a silent runtime switch or an automatic 960 fallback.

## Implementation sequence

1. Add a calibration-manifest validator and dataset audit (hashes, unique frames, source/session split, dimensions, class/size coverage when labels exist).
2. Add a pinned, reproducible W8A8 export/calibration path beside the existing FP32 reference exporter. Do not alter the FP32 exporter semantics.
3. Add graph/tensor-manifest validation for input, detections and P3, including exact quantization metadata and numerical comparison against FP32.
4. Extend Test Lab model import/selection and diagnostics to identify profile/model/calibration hashes and report HTP partition/execution proof.
5. Add paired FP32-vs-W8A8 quality and P3/tracker comparison tooling.
6. Run export and host-side tests; then run the physical SM-F966B HTP/thermal qualification. Only evidence from these stages can authorize a Production profile proposal.

## Explicit non-goals

- No Production switch as part of the initial implementation.
- No FP32 Production fallback, CPU inference fallback or automatic profile fallback.
- No COCO model, dataset, calibration set or rollback implementation.
- No committing model weights or private calibration imagery.
- No W8A16/W16A32 or 960 export unless the primary W8A8 evidence justifies it.
