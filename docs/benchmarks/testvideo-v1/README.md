# Testvideo v1 — intersection reference benchmark

Status: **video verified; preliminary motion proposals generated; object-level ground truth still pending**.

## Source

- GitHub release: [Testvideo](https://github.com/IgorZaharchuk/DroneGCS/releases/tag/Testvideo)
- Asset: `Screen_Recording_20261217_111637_YouTube.mp4`
- SHA-256: `5fde84dc63832eb28099b0ed3b690896479feca7ce43d69e339b5fe7c1ea3f42`
- File size: 20,549,518 bytes
- Decoded frame size: 2520 × 1080
- Decoded frame rate: 32.5446204827 FPS
- Decoded frame count: 1000
- Duration: 30.7270444 s

## Scope and annotation policy

This is a fixed-camera intersection scene containing road traffic, motorcycles/scooters, and pedestrians. The benchmark must distinguish:

1. **Detection instances** — one object annotation in one frame.
2. **Unique object tracks** — one physical object with one stable reference ID across the clip.
3. **Per-frame visible counts** — objects visible at a timestamp, not cumulative track totals.

Do not count parked motorcycles as moving tracks unless they move. Do not count people riding a motorcycle as separate pedestrian tracks while they are part of the rider/vehicle silhouette; annotate riders separately only when a person is independently visible and trackable. Keep vehicle subclasses where visually supportable; otherwise use a broader class and mark subtype as uncertain.

## Coordinate and time conventions

- Coordinates: original decoded frame pixels, origin at top-left.
- Boxes: `[x_min, y_min, x_max, y_max]`, clipped to frame bounds.
- Frame index: zero-based.
- Timestamp: seconds from first decoded frame; use frame PTS when available, otherwise frame_index / 32.5446204827.
- Track IDs: stable strings (`veh-0001`, `moto-0001`, `ped-0001`); never recycle an ID.
- Occlusion/truncation and class uncertainty must be explicit.

## Required deliverables

- `tracks.json`: one record per unique physical object, class, first/last visible frame, visibility intervals, and per-frame boxes.
- `instances.csv`: one row per annotated object/frame with frame, timestamp, track ID, class, box, visibility, occlusion, and confidence.
- `events.csv`: entry/exit/crossing events and direction where observable.
- `summary.json`: unique track counts by class, per-frame count series, total annotated instances, and annotation coverage.
- Optional review frames with rendered reference boxes and IDs.

## Current visual review

The complete MP4 was decoded and inspected at full resolution, including a one-second overview and selected full-resolution keyframes. The scene visibly contains passenger cars, vans/minibuses, motorcycles/scooters, and pedestrians. Traffic is present both on the upper through-road and on the foreground approach/turning lanes; a parked motorcycle queue is also visible beside the kiosk.

### Preliminary motion-proposal pass (not ground truth)

All 1000 frames were processed with OpenCV MOG2 foreground extraction at half resolution, morphological cleanup, and greedy centroid association with a maximum six-frame gap. The resulting proposal package contains:

- 1,422 raw provisional motion-component IDs;
- 1,126 provisional IDs with at least three observations;
- 42,869 per-frame motion-region boxes.

These values are **algorithm output counts, not physical-object counts**. The method has no semantic classifier. It can split one vehicle/person into multiple components, merge adjacent objects, follow shadows/reflections, and miss stationary objects. The provisional IDs are not validated physical-object identities. The output is useful only as a review aid and must not be used for detector precision/recall, IDF1, MOTA, class counts, or unique-object counts.

A VisDrone-trained YOLO26 checkpoint was identified as a potential detector for a subsequent proposal pass, but it could not be retrieved from the runtime because outbound DNS/network access was unavailable. No detector inference was performed in this pass. No local pretrained weights were available.

**No final unique-object count, per-class count, or stable track-ID inventory is published.** Those metrics remain pending human review and correction of object-level annotations.

## Comparison rules for DroneGCS

- Compare DroneGCS detections against reference boxes at matching source frame indices/timestamps.
- Report precision/recall at IoU thresholds 0.50 and 0.75, plus class confusion.
- Report IDF1, ID switches, fragmentation, mostly-tracked/mostly-lost tracks, and track coverage separately from detector metrics.
- Report per-class results and small-object results separately.
- A detection on a sampled frame is not a new unique object.
- Preserve the original source resolution and frame timing. Do not compare results from a different crop, resize, or temporal sample without recording that transform.
- This is a single-scene benchmark; results must not be presented as general real-world accuracy.

## Provenance

This document records source metadata, annotation contract, and preliminary unverified motion proposals. It is not a completed ground-truth dataset and must not be used to claim object counts or tracker accuracy until the required annotation files are populated and reviewed.
