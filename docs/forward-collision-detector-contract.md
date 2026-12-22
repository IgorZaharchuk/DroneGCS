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

**Naming decision:** `light_vehicle` is the approved canonical name. It intentionally groups bicycles, motorcycles, mopeds, scooters, tricycles and comparable light personal transport; source-specific subclasses remain metadata only. Freeze its numeric ID only in the versioned taxonomy manifest.

### VisDrone mapping

- `pedestrian`, `people` → `person`
- `bicycle`, `motor`, `tricycle`, `awning-tricycle` → `light_vehicle`
- `car`, `van`, `truck`, `bus` → `road_vehicle`

Keep original dataset class ID/name and subclass metadata alongside the canonical ID in detections and track metadata. The canonical group is an additional stable semantic key for class-aware NMS and tracker association; it must not overwrite the source class. A source-class change between frames must not by itself break an otherwise geometrically/motion-consistent track. Preserve source-class history (and per-observation source class where practical) so downstream threat assessment can use subclass information when validated to be useful.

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
- source class ID/name and subclass metadata retained in detection and track metadata for audit and optional downstream use;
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

Canonical class mapping must happen before class-aware NMS and tracker association. The canonical class is the stable association category; the original source class remains attached as metadata/history and may change between observations without forcing a track break when geometry and motion support continuity. Tracker must retain stable IDs through detector refresh gaps and ROI boundary transitions; target reacquisition must not silently replace the selected identity.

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


## 12. Manifest schema v1 — proposed Gate 0 baseline

The following JSON Schema is the proposed structural contract for exported detector manifests. It is intentionally model-neutral: tensor names and dimensions are declared by each artifact, not guessed from filenames or hardcoded as YOLO/COCO assumptions. Schema validation is necessary but not sufficient; cross-field and runtime conformance checks below are mandatory.

**Status:** schema shape proposed for review; taxonomy numeric IDs and taxonomy version are not frozen by this document. The class list in an actual manifest must be ordered and contiguous from zero; JSON Schema alone cannot reliably enforce that invariant.

        {
          "$schema": "https://json-schema.org/draft/2020-12/schema",
          "$id": "https://dronegcs.ru/schemas/model-manifest-1.0.0.json",
          "title": "DroneGCS detector model manifest",
          "type": "object",
          "additionalProperties": false,
          "required": [
            "manifest_schema_version",
            "contract_version",
            "taxonomy",
            "model",
            "provenance",
            "input",
            "outputs",
            "decoder",
            "nms",
            "tracker",
            "profiles"
          ],
          "properties": {
            "manifest_schema_version": {
              "const": "1.0.0"
            },
            "contract_version": {
              "type": "string",
              "minLength": 1
            },
            "taxonomy": {
              "type": "object",
              "additionalProperties": false,
              "required": [
                "version",
                "classes"
              ],
              "properties": {
                "version": {
                  "type": "string",
                  "minLength": 1
                },
                "classes": {
                  "type": "array",
                  "minItems": 1,
                  "items": {
                    "type": "object",
                    "additionalProperties": false,
                    "required": [
                      "id",
                      "name"
                    ],
                    "properties": {
                      "id": {
                        "type": "integer",
                        "minimum": 0
                      },
                      "name": {
                        "type": "string",
                        "pattern": "^[a-z][a-z0-9_]*$"
                      }
                    }
                  }
                }
              }
            },
            "model": {
              "type": "object",
              "additionalProperties": false,
              "required": [
                "model_id",
                "architecture",
                "task"
              ],
              "properties": {
                "model_id": {
                  "type": "string",
                  "minLength": 1
                },
                "architecture": {
                  "type": "string",
                  "minLength": 1
                },
                "task": {
                  "const": "object_detection"
                }
              }
            },
            "provenance": {
              "type": "object",
              "additionalProperties": false,
              "required": [
                "checkpoint",
                "datasets",
                "exporter",
                "artifact_sha256"
              ],
              "properties": {
                "checkpoint": {
                  "type": "object",
                  "additionalProperties": false,
                  "required": [
                    "uri",
                    "revision",
                    "sha256"
                  ],
                  "properties": {
                    "uri": {
                      "type": "string",
                      "minLength": 1
                    },
                    "revision": {
                      "type": "string",
                      "minLength": 1
                    },
                    "sha256": {
                      "type": "string",
                      "pattern": "^[a-fA-F0-9]{64}$"
                    }
                  }
                },
                "datasets": {
                  "type": "array",
                  "minItems": 1,
                  "items": {
                    "type": "object",
                    "additionalProperties": false,
                    "required": [
                      "name",
                      "version",
                      "license"
                    ],
                    "properties": {
                      "name": {
                        "type": "string",
                        "minLength": 1
                      },
                      "version": {
                        "type": "string",
                        "minLength": 1
                      },
                      "split": {
                        "type": "string"
                      },
                      "license": {
                        "type": "string",
                        "minLength": 1
                      },
                      "access_terms": {
                        "type": "string",
                        "minLength": 1
                      }
                    }
                  }
                },
                "exporter": {
                  "type": "object",
                  "additionalProperties": false,
                  "required": [
                    "name",
                    "version",
                    "command"
                  ],
                  "properties": {
                    "name": {
                      "type": "string",
                      "minLength": 1
                    },
                    "version": {
                      "type": "string",
                      "minLength": 1
                    },
                    "command": {
                      "type": "string",
                      "minLength": 1
                    },
                    "converter_version": {
                      "type": "string"
                    },
                    "quantizer_version": {
                      "type": "string"
                    }
                  }
                },
                "artifact_sha256": {
                  "type": "string",
                  "pattern": "^[a-fA-F0-9]{64}$"
                }
              }
            },
            "input": {
              "$ref": "#/$defs/tensor"
            },
            "outputs": {
              "type": "array",
              "minItems": 1,
              "items": {
                "$ref": "#/$defs/tensor"
              }
            },
            "decoder": {
              "type": "object",
              "additionalProperties": false,
              "required": [
                "format",
                "class_count",
                "score_activation",
                "box_encoding",
                "coordinate_space",
                "class_order"
              ],
              "properties": {
                "format": {
                  "enum": [
                    "raw_channel_first",
                    "raw_channel_last",
                    "nms_detections"
                  ]
                },
                "class_count": {
                  "type": "integer",
                  "minimum": 1
                },
                "score_activation": {
                  "enum": [
                    "none",
                    "sigmoid",
                    "softmax"
                  ]
                },
                "box_encoding": {
                  "enum": [
                    "xywh",
                    "xyxy"
                  ]
                },
                "coordinate_space": {
                  "enum": [
                    "input_pixels",
                    "normalized_input",
                    "source_pixels",
                    "normalized_source"
                  ]
                },
                "class_order": {
                  "type": "array",
                  "minItems": 1,
                  "items": {
                    "type": "integer",
                    "minimum": 0
                  },
                  "uniqueItems": true
                },
                "source_to_canonical": {
                  "type": "array",
                  "items": {
                    "type": "object",
                    "additionalProperties": false,
                    "required": [
                      "source_class_id",
                      "canonical_class_id"
                    ],
                    "properties": {
                      "source_class_id": {
                        "type": "integer",
                        "minimum": 0
                      },
                      "source_class_name": {
                        "type": "string"
                      },
                      "canonical_class_id": {
                        "type": "integer",
                        "minimum": 0
                      }
                    }
                  }
                }
              }
            },
            "nms": {
              "type": "object",
              "additionalProperties": false,
              "required": [
                "mode",
                "class_aware"
              ],
              "properties": {
                "mode": {
                  "enum": [
                    "external",
                    "embedded"
                  ]
                },
                "class_aware": {
                  "type": "boolean"
                },
                "confidence_threshold": {
                  "type": "number",
                  "minimum": 0,
                  "maximum": 1
                },
                "iou_threshold": {
                  "type": "number",
                  "minimum": 0,
                  "maximum": 1
                },
                "max_detections": {
                  "type": "integer",
                  "minimum": 1
                }
              }
            },
            "tracker": {
              "type": "object",
              "additionalProperties": false,
              "required": [
                "descriptor"
              ],
              "properties": {
                "descriptor": {
                  "type": "object",
                  "additionalProperties": false,
                  "required": [
                    "present",
                    "length",
                    "sampling",
                    "normalization",
                    "similarity"
                  ],
                  "properties": {
                    "present": {
                      "type": "boolean"
                    },
                    "length": {
                      "type": "integer",
                      "minimum": 0
                    },
                    "sampling": {
                      "type": "string"
                    },
                    "normalization": {
                      "type": "string"
                    },
                    "similarity": {
                      "type": "string"
                    }
                  }
                }
              }
            },
            "profiles": {
              "type": "array",
              "minItems": 1,
              "items": {
                "type": "object",
                "additionalProperties": false,
                "required": [
                  "profile_id",
                  "width",
                  "height",
                  "backend"
                ],
                "properties": {
                  "profile_id": {
                    "type": "string",
                    "minLength": 1
                  },
                  "width": {
                    "type": "integer",
                    "minimum": 1
                  },
                  "height": {
                    "type": "integer",
                    "minimum": 1
                  },
                  "backend": {
                    "enum": [
                      "litert_cpu",
                      "litert_gpu",
                      "qualcomm_htp"
                    ]
                  },
                  "device_validation": {
                    "type": "string"
                  }
                }
              }
            }
          },
          "$defs": {
            "tensor": {
              "type": "object",
              "additionalProperties": false,
              "required": [
                "name",
                "shape",
                "layout",
                "dtype",
                "semantic"
              ],
              "properties": {
                "name": {
                  "type": "string",
                  "minLength": 1
                },
                "shape": {
                  "type": "array",
                  "minItems": 1,
                  "items": {
                    "anyOf": [
                      {
                        "type": "integer",
                        "minimum": 1
                      },
                      {
                        "type": "string",
                        "enum": [
                          "N",
                          "C",
                          "H",
                          "W",
                          "A",
                          "K",
                          "D"
                        ]
                      }
                    ]
                  }
                },
                "layout": {
                  "enum": [
                    "NCHW",
                    "NHWC",
                    "NCH",
                    "NHC",
                    "N6",
                    "unknown_declared"
                  ]
                },
                "dtype": {
                  "enum": [
                    "float32",
                    "float16",
                    "int8",
                    "uint8",
                    "int32"
                  ]
                },
                "quantization": {
                  "type": "object",
                  "additionalProperties": false,
                  "required": [
                    "scheme",
                    "scales",
                    "zero_points"
                  ],
                  "properties": {
                    "scheme": {
                      "enum": [
                        "none",
                        "per_tensor",
                        "per_axis"
                      ]
                    },
                    "scales": {
                      "type": "array",
                      "items": {
                        "type": "number",
                        "exclusiveMinimum": 0
                      }
                    },
                    "zero_points": {
                      "type": "array",
                      "items": {
                        "type": "integer"
                      }
                    },
                    "axis": {
                      "type": "integer"
                    }
                  }
                },
                "semantic": {
                  "type": "string"
                },
                "color_order": {
                  "enum": [
                    "RGB",
                    "BGR"
                  ]
                },
                "normalization": {
                  "type": "string"
                }
              }
            }
          }
        }

### Manifest invariants not expressible by the schema alone

1. taxonomy.classes IDs are unique, contiguous 0..C-1, and array order equals model output channel order. Names are unique; v1 canonical names include person, light_vehicle, road_vehicle, other_drone, pole, wire, branch, tree, wall, fence when the model actually supports them. A model may declare a supported subset; it must not claim unsupported classes.
2. decoder.class_count equals taxonomy.classes.length; decoder.class_order exactly equals the ordered taxonomy IDs. Every source_to_canonical.canonical_class_id exists. Source IDs/names remain provenance metadata and are never mistaken for canonical IDs.
3. Every tensor name is unique within the model interface. All dimensions are positive integers or explicitly named symbolic dimensions. For a selected profile, symbols resolve to concrete dimensions before interpreter allocation.
4. Quantization scheme none requires empty scales/zero_points; per_tensor requires exactly one scale and one zero point; per_axis requires equal nonzero scale/zero-point counts and a valid axis. Scales must be finite and positive; zero points must fit the declared dtype.
5. decoder.format raw_channel_first requires a detection tensor with declared channel/class dimensions consistent with 4 + C (or an explicitly declared extra-objectness field in a future schema version). nms_detections must declare its row layout/column semantics through tensor semantic; no implicit conversion between [1,4+C,N] and [1,K,6] is allowed.
6. External NMS requires a raw detection output and explicit thresholds/max detections. Embedded NMS must declare that the graph already performs suppression; the adapter must not run a second NMS.
7. If tracker.descriptor.present is false, length must be zero and no P3/embedding output may be selected. If true, length must be positive and the descriptor output, extraction, normalization and similarity contract must be declared. Descriptor length must equal the adapter's produced vector length exactly.
8. For the current tracker adapter only, the legacy compatibility profile is P3 [1,64,H/8,W/8] and four sampled 64-value points → 256 values. INT8 scale 0.020, zero-point -114 is not a schema default; it is accepted only when the artifact metadata and target HTP runtime report those exact values. Any different P3 contract requires a new adapter/version and explicit tracker validation.
9. Every declared profile must resolve all symbolic dimensions and match the actual interpreter tensor metadata for that profile. A profile is not HTP-supported merely because the manifest says qualcomm_htp; a device validation record and successful execution are required before it can be marked qualified.
10. Checkpoint and final model artifact hashes are mandatory provenance gates. Dataset license/access terms must be reviewed independently; a syntactically valid license string does not grant usage or redistribution rights.

## 13. Adapter conformance test plan

Run the same manifest and artifact conformance suite for Test Lab candidates before any Production plan is considered.

### A. Static manifest tests (host-side, fast)

- JSON parses as UTF-8 and validates against the pinned Draft 2020-12 schema.
- Reject unknown fields, missing required fields, unsupported schema versions and invalid hashes.
- Check contiguous/unique taxonomy IDs, unique names, ordered class channels, class-count equality and complete source-to-canonical references.
- Check tensor-name uniqueness, dimension resolution, dtype/layout enums and quantization cardinality/ranges.
- Check decoder format ↔ output tensor semantics ↔ NMS mode consistency.
- Check descriptor presence/length/output declaration consistency and profile completeness.
- Verify checkpoint/artifact SHA-256 against the actual files; record exporter/converter/quantizer versions and exact command.

### B. LiteRT artifact inspection tests (export/CI host)

- Load each .tflite artifact and enumerate actual input/output tensor names, shapes, layouts, dtypes and quantization metadata.
- Compare actual metadata exactly with the selected manifest profile; fail closed on missing, reordered or extra outputs unless explicitly declared.
- Verify expected input shape, color order and normalization contract; run allocation and one deterministic smoke inference.
- Verify all output values are finite and dimensions match declared decoder semantics; test candidate count and class-channel count rather than assuming 80.
- Verify P3 tensor identity, shape, dtype, scale/zero point and descriptor extraction length independently from detection output.
- Emit a machine-readable conformance report containing artifact hash, manifest hash, interpreter version and per-check results.

### C. Adapter behavior tests (JVM/native unit tests)

- Synthetic raw channel-first, raw channel-last and declared NMS-row fixtures decode to the same canonical detections.
- VisDrone mapping merges pedestrian/people → person, bicycle/motor/tricycle/awning-tricycle → light_vehicle, and car/van/truck/bus → road_vehicle before class-aware NMS.
- Overlapping bicycle and motor boxes collapse through canonical class-aware NMS; mapping-after-NMS fixture must demonstrate why that ordering is rejected.
- Preserve source class ID/name metadata while emitting canonical IDs; reject unknown source IDs unless an explicit ignore policy is declared.
- Cover score activation (none/sigmoid/softmax), xywh/xyxy, coordinate transforms, letterbox/ROI inverse mapping, clipping, NaN/Inf and degenerate boxes.
- Reject tensor rank/shape/layout/dtype/quantization mismatch; never infer or silently coerce.
- Verify embedded NMS is not applied twice and external NMS is applied exactly once.
- Verify descriptor sampling, normalization, length and invalid/missing P3 handling; no truncation, padding or reinterpretation.

### D. HTP / Fold 7 qualification tests (device-required)

- Confirm the actual selected LiteRT/QNN/HTP delegate and report backend; CPU fallback is a hard failure for an HTP-qualified profile.
- Confirm input/output tensor metadata and quantization at the HTP boundary, including the actual P3 scale/zero point.
- Run repeated inference and compare finite outputs and canonical detections against the CPU/reference adapter within declared tolerances.
- Measure preprocessing, FastRPC transfer, HTP execution, output decode, P3 sampling and tracker stages separately; record E2E frame age p50/p95.
- Exercise empty detections, maximum candidates, malformed metadata, dropped/stale frames and tracker refresh gaps.
- Verify descriptor continuity/IDF1/HOTA and selected-target lock on a versioned forward-FPV holdout; run controlled sustained/thermal tests on Galaxy Z Fold 7.

### E. Mandatory negative fixtures

The suite must prove rejection of: old COCO C=80 assumptions when manifest says another count; [1,84,N] supplied for a non-80 taxonomy; candidate (1,300,6) interpreted as raw channels; wrong class order; missing source mapping; duplicate/non-contiguous IDs; incorrect P3 channel count; changed P3 quantization; descriptor length mismatch; unknown output tensor; unsupported profile; checksum mismatch; and undeclared CPU fallback.

### Gate 0 exit criteria

- Schema and invariants reviewed and approved; taxonomy numeric IDs/version explicitly frozen in a separate decision.
- At least one candidate artifact has complete provenance and passes static + LiteRT inspection tests.
- HTP/P3 feasibility is reported from actual device/runtime evidence, not inferred from schema or model-card claims.
- No Production runtime/model/asset change is implied by passing these documentation/design checks.


## 14. Production artifact inspection — observed baseline

### Artifact identity and evidence

A real Production APK artifact was downloaded from successful GitHub Actions run [50974421948](https://github.com/IgorZaharchuk/DroneGCS/actions/runs/50974421948), branch feature/testlab-production-parity, source commit d766c335792ad72ebb3b033ea3239fc35976fa16. The APK contains the exact asset used by the Production staging step:

- Asset: yolo26n-1280-w8a8-ultralytics-tracker.tflite
- Size: 3,346,880 bytes
- SHA-256: bda09b25b59f7ba8b33494d2bf0c4eb4e50e21d5008b97f1d66adc7686f4860c

The asset was extracted from the APK and its FlatBuffer input/output tensor metadata was independently inspected. The CI export log for the same run reports the same artifact size and SHA-256. This is an observed baseline artifact, not proof that the pending workflow for the current HEAD has completed.

### Observed main-subgraph tensors

| Role | Tensor name | Shape | Layout | Dtype | Quantization |
|---|---|---:|---|---|---|
| Input | serving_default_args_0 | [1, 3, 1280, 1280] | NCHW | FP32 | none |
| Detection output | serving_default_output_0_output | [1, 84, 33600] | NCH | FP32 | none |
| P3 output | serving_default_output_1_output_quantized | [1, 64, 160, 160] | NCHW | INT8 | per-tensor scale 0.02013753168284893; zero-point -114 |

Export log provenance observed for this run:

- Model/checkpoint identifier: yolo26n.pt (checkpoint file SHA-256 was not recorded by the workflow).
- Ultralytics: 8.4.248.
- litert_torch: 0.12.0.
- Input profile: 1280, batch 1, CPU export, embed=1, NMS disabled, quantize=8.
- Calibration argument: data=coco128.yaml, fraction=1.0; export log warns that only 128 calibration images were found.
- Model artifact SHA-256 is recorded above. The source checkpoint hash, exact checkpoint revision, dataset/license provenance and exporter environment lock are still missing and must be captured before a complete provenance manifest can pass Gate 0.

### Interpretation and compatibility

- Detection output remains raw channel-first YOLO layout: 4 box channels + 80 class channels. This confirms the current Production detector's COCO-specific 80-class assumption is still present in the model artifact.
- P3 remains [1,64,160,160] INT8; four 64-value samples yield the current 256-value tracker descriptor.
- The observed P3 scale is 0.02013753168284893, not exactly 0.020. The current runtime's tolerance check accepts it. The manifest must store the exact exported value and the adapter must compare against manifest-defined quantization, not use a rounded global default.
- Input tensor name/shape/dtype and output tensor names were read from the FlatBuffer. Color order and numerical input normalization are not encoded in these tensor names/shapes; those must be declared from the preprocessing implementation and verified with a reference input/output test, not guessed from NCHW.
- The workflow's export verifier allocates the interpreter and checks shapes/dtypes/quantization. It does not currently execute a deterministic inference sample, so an inference smoke test remains an explicit missing conformance test.
- The inspected successful artifact was built from commit d766c335... The current branch export script later changed only the deprecated end2end=False argument to nms=None, and the shared Production detector source hash is unchanged. Nevertheless, do not claim byte-identical current-HEAD output until the current-HEAD CI run produces and verifies its own artifact.

### Manifest completeness decision

Do not publish a fully populated production manifest yet: checkpoint SHA-256/revision, complete dataset/license provenance, explicit input color/normalization, and current-HEAD artifact confirmation are still absent. The snapshot above is sufficient to ground the tensor portion of a future manifest, but it does not pass the full provenance gate.

### Schema refinement

The schema now permits NCH layouts for channel-first detection tensors and symbolic A/K/D dimensions for candidate/row/descriptor axes. A three-dimensional [N,C,A] tensor must not be mislabeled as generic NC.


## 13. VisDrone migration decision — 2026-12-22

**Decision:** VisDrone2019-DET is the primary labeled detection dataset for the replacement detector in both Test Lab and Production. COCO is no longer the target taxonomy or calibration source for this detector.

### Training and label policy

- Train/fine-tune a new detector against the original 10 VisDrone-DET source classes. A COCO-pretrained checkpoint may be used only as an initialization checkpoint if provenance and license terms are recorded; it does not make the resulting detector a COCO detector. The final classification head, training labels, validation metrics and deployment manifest must describe VisDrone.
- Do not use COCO128 or COCO labels for VisDrone model calibration. INT8 calibration must use a pinned, representative sample from the approved VisDrone training distribution (or separately approved forward-FPV data), with source IDs and hashes recorded.
- Preserve the original VisDrone class ID/name through evaluation and export metadata. Map source scores to the approved canonical classes **before class-aware NMS and tracker association**:
  - pedestrian + people → person
  - bicycle + motor + tricycle + awning-tricycle → light_vehicle
  - car + van + truck + bus → road_vehicle
- The adapter must combine source-class scores into canonical scores using a documented, tested rule (initial candidate: maximum source score per canonical class); retain the winning source class as audit metadata. Do not silently relabel after NMS.
- VisDrone does not train the remaining FPV obstacle classes (other_drone, pole, wire, branch, tree, wall, fence). These remain explicitly unsupported by the VisDrone-only detector until independently sourced/annotated forward-FPV data is added. Do not fabricate labels or claim full obstacle coverage.

### Dataset provenance and rights

- Pin the exact VisDrone2019-DET archive/source revision, split, file inventory and per-archive SHA-256. Keep train/validation/test-dev separated; do not use test-dev for training or calibration.
- The official VisDrone repository and current Ultralytics dataset documentation do not state a clear dataset license for VisDrone2019-DET. Non-commercial intent alone is not a license grant. Record the rights/access terms obtained from the dataset owner before redistributing images, annotations or derived dataset bundles.
- Record Ultralytics/framework/exporter versions and the license terms applicable to training code and resulting artifacts separately from dataset rights.
- References: https://github.com/VisDrone/VisDrone-Dataset and https://docs.ultralytics.com/datasets/detect/visdrone/

### Model/export/runtime acceptance

- Do not assume a 14-channel detection tensor, a particular tensor layout, a 64-channel P3 tensor, or the legacy P3 INT8 scale. Inspect the actual exported artifact and generate its manifest from measured tensor metadata.
- Prefer preserving the current P3 64-channel / 256-value descriptor contract only if the VisDrone-trained export actually supplies it and quality/HTP tests pass. Otherwise version the descriptor contract and revalidate tracker association; no truncation, padding or reinterpretation.
- Verify deterministic inference, raw output semantics, canonical score aggregation, pre-NMS mapping, NMS, P3 sampling, tracker identity and HTP-only execution on the target Fold 7.
- Compare 960 and 1280 profiles on the same held-out data, reporting per-source and canonical metrics, small-object recall, false positives and tracking continuity.

### Staged rollout

1. **Gate 0 — dataset and training contract:** complete provenance/rights audit, pin splits, implement a read-only VisDrone annotation audit and deterministic conversion tests, freeze taxonomy/manifest semantics.
2. **Gate 1 — Test Lab candidate:** train/export the VisDrone model, add manifest-driven adapter and conformance tests, validate P3/tracker/HTP and physical Fold 7 performance. Production remains on its current artifact during this gate.
3. **Gate 2 — Production cutover plan:** after Gate 1 passes, prepare a separate, reviewable Production diff and rollback plan. The user's direction authorizes VisDrone as the target for Production too, but does not authorize an unverified or automatic cutover.
4. **Gate 3 — controlled Production rollout:** perform only after the cutover plan and evidence are reviewed; preserve the old artifact for rollback until acceptance.

No model weights, dataset files, runtime code, Gradle configuration, workflow, APK or Production behavior are changed by recording this decision.