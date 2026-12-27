//! Shared upstream Ultralytics Tracker core for Test Lab and Production.
//!
//! Upstream: ultralytics/inference 85c0149ec0231663b033a855d2bca3e4b1d1cc60 (AGPL-3.0).
//! Sparse optical-flow GMC is deliberately disabled in this first extraction;
//! frame-motion compensation is added only after the Y-plane adapter is validated.

mod gmc;
mod matching;
mod ultralytics_tracker;

use std::time::Instant;

// Upstream tracker module expects this alias in its parent module.
type Warp = [[f64; 3]; 2];

#[cfg(test)]
const IDENTITY: Warp = [[1.0, 0.0, 0.0], [0.0, 1.0, 0.0]];

// Four sampled P3 points from the legacy 64-channel or VisDrone 128-channel feature map.
const DESCRIPTOR_LEN: usize = 256;
const VISDRONE_DESCRIPTOR_LEN: usize = 512;
const DEFAULT_DT_SECONDS: f64 = 1.0 / 30.0;

#[derive(Debug, Clone, Copy)]
pub struct Detection {
    pub xyxy: [f32; 4],
    pub confidence: f32,
    pub class_id: i32,
}

#[derive(Debug, Clone, Copy, PartialEq)]
pub struct TrackedDetection {
    pub detection_index: i32,
    pub xyxy: [f32; 4],
    pub track_id: u64,
    pub confidence: f32,
    pub class_id: i32,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum TrackerError {
    InvalidFrameSize,
    InvalidConfidenceThreshold,
    InvalidGmcFlow,
    NonIncreasingSequence,
    InvalidDescriptorLength { expected: usize, actual: usize },
}

impl std::fmt::Display for TrackerError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::InvalidFrameSize => write!(f, "frame width and height must be positive"),
            Self::InvalidConfidenceThreshold => write!(f, "confidence threshold must be finite and in [0, 1]"),
            Self::InvalidGmcFlow => write!(f, "GPU GMC flow could not produce a valid camera-motion transform"),
            Self::NonIncreasingSequence => write!(f, "source frame sequence must increase strictly"),
            Self::InvalidDescriptorLength { expected, actual } => {
                write!(f, "P3 descriptor length mismatch: expected {expected}, got {actual}")
            }
        }
    }
}

impl std::error::Error for TrackerError {}

/// Stateful upstream Ultralytics Tracker core, without an external ReID model.
///
/// Input detections and P3 descriptor rows must have identical ordering. Each
/// descriptor is four-point P3: 64 channels (256 FP32 values) or VisDrone 128 channels (512).
/// Timestamp is source presentation time in nanoseconds, not processing time.
pub struct Tracker {
    inner: ultralytics_tracker::UltralyticsTracker,
    confidence_threshold: f32,
    last_pts_ns: Option<u64>,
    last_sequence_number: Option<u64>,
    gmc: gmc::Gmc,
    last_gmc_ransac_ms: f64,
    last_tracker_update_ms: f64,
}

impl Tracker {
    pub fn new(confidence_threshold: f32) -> Result<Self, TrackerError> {
        if !confidence_threshold.is_finite() || !(0.0..=1.0).contains(&confidence_threshold) {
            return Err(TrackerError::InvalidConfidenceThreshold);
        }
        let mut inner = ultralytics_tracker::UltralyticsTracker::new();
        inner.conf = f64::from(confidence_threshold);
        inner.nms = Some((0.45, 100));
        Ok(Self {
            inner,
            confidence_threshold,
            last_pts_ns: None,
            last_sequence_number: None,
            gmc: gmc::Gmc::default(),
            last_gmc_ransac_ms: 0.0,
            last_tracker_update_ms: 0.0,
        })
    }

    pub fn reset(&mut self) {
        self.inner = ultralytics_tracker::UltralyticsTracker::new();
        self.inner.conf = f64::from(self.confidence_threshold);
        self.last_pts_ns = None;
        self.last_sequence_number = None;
        self.gmc = gmc::Gmc::default();
        self.last_gmc_ransac_ms = 0.0;
        self.last_tracker_update_ms = 0.0;
    }

    pub fn last_timing_info(&self) -> String {
        format!(
            "rustGmcRansacMs={:.3};rustTrackerUpdateMs={:.3}",
            self.last_gmc_ransac_ms,
            self.last_tracker_update_ms,
        )
    }

    /// Process one source frame. A non-increasing PTS starts a fresh track epoch.
    pub fn update(
        &mut self,
        pts_ns: u64,
        frame_width: usize,
        frame_height: usize,
        detections: &[Detection],
        recovery_candidates: &[Detection],
        p3_descriptors: Option<&[f32]>,
        gmc_flow: &[[f32; 4]],
    ) -> Result<Vec<TrackedDetection>, TrackerError> {
        self.update_with_sequence(0, pts_ns, frame_width, frame_height, detections, recovery_candidates, p3_descriptors, gmc_flow)
    }

    pub fn update_with_sequence(
        &mut self,
        sequence_number: u64,
        pts_ns: u64,
        frame_width: usize,
        frame_height: usize,
        detections: &[Detection],
        recovery_candidates: &[Detection],
        p3_descriptors: Option<&[f32]>,
        gmc_flow: &[[f32; 4]],
    ) -> Result<Vec<TrackedDetection>, TrackerError> {
        if sequence_number > 0 && self.last_sequence_number.map_or(false, |previous| sequence_number <= previous) {
            return Err(TrackerError::NonIncreasingSequence);
        }
        if frame_width == 0 || frame_height == 0 {
            return Err(TrackerError::InvalidFrameSize);
        }
        let features = if let Some(values) = p3_descriptors {
            let descriptor_len = if detections.is_empty() {
                if !values.is_empty() {
                    return Err(TrackerError::InvalidDescriptorLength {
                        expected: 0,
                        actual: values.len(),
                    });
                }
                DESCRIPTOR_LEN
            } else {
                if values.len() % detections.len() != 0 {
                    return Err(TrackerError::InvalidDescriptorLength {
                        expected: detections.len() * DESCRIPTOR_LEN,
                        actual: values.len(),
                    });
                }
                let row_len = values.len() / detections.len();
                if row_len != DESCRIPTOR_LEN && row_len != VISDRONE_DESCRIPTOR_LEN {
                    let expected_row_len = if row_len > DESCRIPTOR_LEN {
                        VISDRONE_DESCRIPTOR_LEN
                    } else {
                        DESCRIPTOR_LEN
                    };
                    return Err(TrackerError::InvalidDescriptorLength {
                        expected: detections.len() * expected_row_len,
                        actual: values.len(),
                    });
                }
                row_len
            };
            Some(
                ndarray::Array2::from_shape_vec(
                    (detections.len(), descriptor_len),
                    values.to_vec(),
                )
                .expect("validated descriptor matrix shape"),
            )
        } else {
            None
        };

        let dt = match self.last_pts_ns {
            Some(previous) if pts_ns > previous => (pts_ns - previous) as f64 / 1_000_000_000.0,
            Some(_) => {
                self.reset();
                DEFAULT_DT_SECONDS
            }
            None => DEFAULT_DT_SECONDS,
        };
        self.last_pts_ns = Some(pts_ns);
        if sequence_number > 0 { self.last_sequence_number = Some(sequence_number); }

        let boxes: Vec<[f32; 4]> = detections.iter().map(|d| d.xyxy).collect();
        let confidence: Vec<f32> = detections.iter().map(|d| d.confidence).collect();
        let classes: Vec<f32> = detections.iter().map(|d| d.class_id as f32).collect();
        let recovery_boxes: Vec<[f32; 4]> = recovery_candidates.iter().map(|d| d.xyxy).collect();
        let recovery_confidence: Vec<f32> = recovery_candidates.iter().map(|d| d.confidence).collect();
        let recovery_classes: Vec<f32> = recovery_candidates.iter().map(|d| d.class_id as f32).collect();
        let recovery = (!recovery_candidates.is_empty()).then_some((
            recovery_boxes.as_slice(), recovery_confidence.as_slice(), recovery_classes.as_slice(),
        ));

        let follow = !self.inner.is_empty();
        let gmc_started = Instant::now();
        let warp = self.gmc.apply_external_flow(gmc_flow, follow).ok_or(TrackerError::InvalidGmcFlow)?;
        let gmc_elapsed_ms = gmc_started.elapsed().as_secs_f64() * 1000.0;
        let tracker_started = Instant::now();
        let hits = self.inner.update(
            (&boxes, &confidence, &classes),
            (frame_height, frame_width),
            &warp,
            dt,
            (0.1, 0.25, 10.0),
            features.as_ref().map(|f| (f, true)),
            recovery,
        );
        let tracker_elapsed_ms = tracker_started.elapsed().as_secs_f64() * 1000.0;
        self.last_gmc_ransac_ms = gmc_elapsed_ms;
        self.last_tracker_update_ms = tracker_elapsed_ms;

        Ok(hits
            .into_iter()
            .filter_map(|hit| {
                Some(TrackedDetection {
                    detection_index: hit.idx.map_or(-1, |index| index as i32),
                    xyxy: hit.xyxy,
                    track_id: hit.id,
                    confidence: hit.score,
                    class_id: hit.cls as i32,
                })
            })
            .collect())
    }

    #[cfg(test)]
    fn last_pts_ns(&self) -> Option<u64> { self.last_pts_ns }

    #[cfg(test)]
    fn last_sequence_number(&self) -> Option<u64> { self.last_sequence_number }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rejects_descriptor_rows_that_do_not_match_detections() {
        let mut tracker = Tracker::new(0.25).unwrap();
        let detection = Detection {
            xyxy: [1.0, 1.0, 20.0, 20.0],
            confidence: 0.9,
            class_id: 0,
        };
        let error = tracker.update(1, 640, 480, &[detection], &[], Some(&[0.0; 255]), &[]).unwrap_err();
        assert_eq!(error, TrackerError::InvalidDescriptorLength { expected: 256, actual: 255 });
        assert_eq!(tracker.last_pts_ns(), None);
    }

    #[test]
    fn accepts_legacy_64_channel_four_point_descriptors() {
        let mut tracker = Tracker::new(0.25).unwrap();
        let detection = Detection {
            xyxy: [1.0, 1.0, 20.0, 20.0],
            confidence: 0.9,
            class_id: 0,
        };
        assert!(tracker.update(
            1,
            640,
            480,
            &[detection],
            &[],
            Some(&[0.0; 256]),
            &[],
        ).is_ok());
    }

    #[test]
    fn accepts_visdrone_128_channel_four_point_descriptors() {
        let mut tracker = Tracker::new(0.25).unwrap();
        let detection = Detection {
            xyxy: [1.0, 1.0, 20.0, 20.0],
            confidence: 0.9,
            class_id: 0,
        };
        assert!(tracker.update(
            1,
            640,
            480,
            &[detection],
            &[],
            Some(&[0.0; 512]),
            &[],
        ).is_ok());
    }

    #[test]
    fn rejects_incomplete_visdrone_128_channel_descriptor() {
        let mut tracker = Tracker::new(0.25).unwrap();
        let detection = Detection {
            xyxy: [1.0, 1.0, 20.0, 20.0],
            confidence: 0.9,
            class_id: 0,
        };
        let error = tracker.update(1, 640, 480, &[detection], &[], Some(&[0.0; 511]), &[]).unwrap_err();
        assert_eq!(error, TrackerError::InvalidDescriptorLength { expected: 512, actual: 511 });
        assert_eq!(tracker.last_pts_ns(), None);
    }

    #[test]
    fn empty_frame_advances_source_timestamp() {
        let mut tracker = Tracker::new(0.25).unwrap();
        assert!(tracker.update(1_000_000_000, 640, 480, &[], &[], Some(&[]), &[]).unwrap().is_empty());
        assert!(tracker.update(1_033_333_333, 640, 480, &[], &[], Some(&[]), &[]).unwrap().is_empty());
        assert_eq!(tracker.last_pts_ns(), Some(1_033_333_333));
    }

    #[test]
    fn non_monotonic_pts_starts_new_epoch() {
        let mut tracker = Tracker::new(0.4).unwrap();
        tracker.update(2_000, 640, 480, &[], &[], None, &[]).unwrap();
        tracker.update(1_000, 640, 480, &[], &[], None, &[]).unwrap();
        assert_eq!(tracker.last_pts_ns(), Some(1_000));
        assert!(tracker.inner.is_empty());
        assert!((tracker.inner.conf - f64::from(0.4_f32)).abs() < f64::EPSILON);
    }

    #[test]
    fn rejects_non_increasing_frame_sequence() {
        let mut tracker = Tracker::new(0.25).unwrap();
        assert!(tracker.update_with_sequence(9, 1_000, 640, 480, &[], &[], Some(&[]), &[]).is_ok());
        assert_eq!(tracker.last_sequence_number(), Some(9));
        let error = tracker.update_with_sequence(9, 2_000, 640, 480, &[], &[], Some(&[]), &[]).unwrap_err();
        assert_eq!(error, TrackerError::NonIncreasingSequence);
    }
    #[test]
    fn upstream_lost_box_recovery_is_enabled_with_normal_nms_limits() {
        let tracker = Tracker::new(0.25).unwrap();
        assert_eq!(tracker.inner.nms, Some((0.45, 100)));
    }

    #[test]
    fn reset_preserves_detector_confidence_threshold() {
        let mut tracker = Tracker::new(0.4).unwrap();
        tracker.reset();
        assert!((tracker.inner.conf - f64::from(0.4_f32)).abs() < f64::EPSILON);
    }
}


#[allow(non_snake_case)]
#[unsafe(no_mangle)]
pub extern "system" fn Java_ru_dronegcs_ai_backend_litert_UltralyticsTrackerNative_nativeCreate(
    mut env: jni::JNIEnv<'_>,
    _class: jni::objects::JClass<'_>,
    confidence_threshold: jni::sys::jfloat,
) -> jni::sys::jlong {
    match Tracker::new(confidence_threshold) {
        Ok(tracker) => Box::into_raw(Box::new(tracker)) as jni::sys::jlong,
        Err(error) => {
            let message = error.to_string();
            let _ = env.throw_new("java/lang/IllegalArgumentException", message.as_str());
            0
        }
    }
}

#[allow(non_snake_case)]
#[unsafe(no_mangle)]
pub extern "system" fn Java_ru_dronegcs_ai_backend_litert_UltralyticsTrackerNative_nativeReset(
    _env: jni::JNIEnv<'_>,
    _class: jni::objects::JClass<'_>,
    handle: jni::sys::jlong,
) {
    if handle != 0 {
        // The Kotlin session serializes access and owns this handle until close().
        unsafe { (&mut *(handle as *mut Tracker)).reset() };
    }
}

#[allow(non_snake_case)]
#[unsafe(no_mangle)]
pub extern "system" fn Java_ru_dronegcs_ai_backend_litert_UltralyticsTrackerNative_nativeDestroy(
    _env: jni::JNIEnv<'_>,
    _class: jni::objects::JClass<'_>,
    handle: jni::sys::jlong,
) {
    if handle != 0 {
        // The handle is created by nativeCreate and destroyed exactly once by the session.
        unsafe { drop(Box::from_raw(handle as *mut Tracker)) };
    }
}

#[allow(non_snake_case)]
#[unsafe(no_mangle)]
pub extern "system" fn Java_ru_dronegcs_ai_backend_litert_UltralyticsTrackerNative_nativeGetLastTimingInfo(
    mut env: jni::JNIEnv<'_>,
    _class: jni::objects::JClass<'_>,
    handle: jni::sys::jlong,
) -> jni::sys::jstring {
    if handle == 0 {
        return env.new_string("tracker handle is closed")
            .map(|value| value.into_raw())
            .unwrap_or(std::ptr::null_mut());
    }
    let tracker = unsafe { &*(handle as *const Tracker) };
    env.new_string(tracker.last_timing_info())
        .map(|value| value.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[allow(non_snake_case)]
#[unsafe(no_mangle)]
pub extern "system" fn Java_ru_dronegcs_ai_backend_litert_UltralyticsTrackerNative_nativeUpdate(
    mut env: jni::JNIEnv<'_>,
    _class: jni::objects::JClass<'_>,
    handle: jni::sys::jlong,
    pts_ns: jni::sys::jlong,
    sequence_number: jni::sys::jlong,
    frame_width: jni::sys::jint,
    frame_height: jni::sys::jint,
    detection_rows: jni::objects::JFloatArray<'_>,
    recovery_rows: jni::objects::JFloatArray<'_>,
    p3_descriptors: jni::objects::JFloatArray<'_>,
    gmc_flow_rows: jni::objects::JFloatArray<'_>,
    output_rows: jni::objects::JFloatArray<'_>,
    output_ids: jni::objects::JLongArray<'_>,
) -> jni::sys::jint {
    use jni::JNIEnv;

    fn fail(env: &mut JNIEnv<'_>, message: &str) -> jni::sys::jint {
        let _ = env.throw_new("java/lang/IllegalArgumentException", message);
        -1
    }

    if handle == 0 {
        return fail(&mut env, "tracker handle is closed");
    }
    if pts_ns < 0 || sequence_number < 0 || frame_width <= 0 || frame_height <= 0 {
        return fail(&mut env, "invalid source timestamp or frame dimensions");
    }

    let detection_len = match env.get_array_length(&detection_rows) {
        Ok(value) => value as usize,
        Err(error) => return fail(&mut env, &error.to_string()),
    };
    if detection_len % 6 != 0 {
        return fail(&mut env, "detection array must contain six floats per row");
    }
    let recovery_len = match env.get_array_length(&recovery_rows) {
        Ok(value) => value as usize,
        Err(error) => return fail(&mut env, &error.to_string()),
    };
    if recovery_len % 6 != 0 {
        return fail(&mut env, "recovery array must contain six floats per row");
    }
    let feature_len = match env.get_array_length(&p3_descriptors) {
        Ok(value) => value as usize,
        Err(error) => return fail(&mut env, &error.to_string()),
    };
    let flow_len = match env.get_array_length(&gmc_flow_rows) {
        Ok(value) => value as usize,
        Err(error) => return fail(&mut env, &error.to_string()),
    };
    if flow_len > 2000 || flow_len % 5 != 0 {
        return fail(&mut env, "GPU GMC flow must contain up to 400 five-float records");
    }
    let output_len = match env.get_array_length(&output_rows) {
        Ok(value) => value as usize,
        Err(error) => return fail(&mut env, &error.to_string()),
    };
    let ids_len = match env.get_array_length(&output_ids) {
        Ok(value) => value as usize,
        Err(error) => return fail(&mut env, &error.to_string()),
    };
    let detection_count = detection_len / 6;
    if output_len < detection_count * 7 || ids_len < detection_count {
        return fail(&mut env, "output arrays are smaller than the detection count");
    }

    let mut raw_detections = vec![0.0_f32; detection_len];
    if let Err(error) = env.get_float_array_region(&detection_rows, 0, &mut raw_detections) {
        return fail(&mut env, &error.to_string());
    }
    let mut raw_recovery = vec![0.0_f32; recovery_len];
    if let Err(error) = env.get_float_array_region(&recovery_rows, 0, &mut raw_recovery) {
        return fail(&mut env, &error.to_string());
    }
    let mut raw_features = vec![0.0_f32; feature_len];
    if let Err(error) = env.get_float_array_region(&p3_descriptors, 0, &mut raw_features) {
        return fail(&mut env, &error.to_string());
    }
    let mut raw_flow = vec![0.0_f32; flow_len];
    if let Err(error) = env.get_float_array_region(&gmc_flow_rows, 0, &mut raw_flow) {
        return fail(&mut env, &error.to_string());
    }
    let flow_pairs: Vec<[f32; 4]> = raw_flow.chunks_exact(5)
        .filter(|row| row[4] > 0.5 && row[..4].iter().all(|v| v.is_finite()))
        .map(|row| [row[0], row[1], row[2], row[3]])
        .collect();

    let mut detections = Vec::with_capacity(detection_count);
    for row in raw_detections.chunks_exact(6) {
        if !row[5].is_finite() || row[5] < 0.0 || row[5] > i32::MAX as f32 {
            return fail(&mut env, "invalid detection class id");
        }
        detections.push(Detection {
            xyxy: [row[0], row[1], row[2], row[3]],
            confidence: row[4],
            class_id: row[5] as i32,
        });
    }

    let mut recovery_candidates = Vec::with_capacity(recovery_len / 6);
    for row in raw_recovery.chunks_exact(6) {
        if !row[5].is_finite() || row[5] < 0.0 || row[5] > i32::MAX as f32 {
            return fail(&mut env, "invalid recovery class id");
        }
        recovery_candidates.push(Detection {
            xyxy: [row[0], row[1], row[2], row[3]],
            confidence: row[4],
            class_id: row[5] as i32,
        });
    }

    let features = if raw_features.is_empty() { None } else { Some(raw_features.as_slice()) };
    let tracker = unsafe { &mut *(handle as *mut Tracker) };
    let hits = match tracker.update_with_sequence(
        sequence_number as u64,
        pts_ns as u64,
        frame_width as usize,
        frame_height as usize,
        &detections,
        &recovery_candidates,
        features,
        &flow_pairs,
    ) {
        Ok(value) => value,
        Err(error) => return fail(&mut env, &error.to_string()),
    };

    let output_capacity = (output_len / 7).min(ids_len);
    let visible_hits = hits.iter().take(output_capacity);
    let mut flat_rows = Vec::with_capacity(output_capacity * 7);
    let mut ids = Vec::with_capacity(output_capacity);
    for hit in visible_hits {
        flat_rows.extend_from_slice(&[
            hit.detection_index as f32,
            hit.xyxy[0],
            hit.xyxy[1],
            hit.xyxy[2],
            hit.xyxy[3],
            hit.confidence,
            hit.class_id as f32,
        ]);
        ids.push(hit.track_id as jni::sys::jlong);
    }
    if let Err(error) = env.set_float_array_region(&output_rows, 0, &flat_rows) {
        return fail(&mut env, &error.to_string());
    }
    if let Err(error) = env.set_long_array_region(&output_ids, 0, &ids) {
        return fail(&mut env, &error.to_string());
    }
    ids.len() as jni::sys::jint
}


/// Test Lab diagnostic entry point for the exact Rust GMC RANSAC implementation.
/// Input rows are [x_prev, y_prev, x_next, y_next, valid], in half-resolution pixels.
/// Output is [success, inliers, a, b, tx_full, ty_full, mean_inlier_error_full_px, pair_count].
#[allow(non_snake_case)]
#[unsafe(no_mangle)]
pub extern "system" fn Java_ru_dronegcs_ai_backend_litert_UltralyticsTrackerNative_nativeEstimateGmc(
    mut env: jni::JNIEnv<'_>,
    _class: jni::objects::JClass<'_>,
    flow_rows: jni::objects::JFloatArray<'_>,
    output: jni::objects::JFloatArray<'_>,
) -> jni::sys::jint {
    use jni::JNIEnv;

    fn fail(env: &mut JNIEnv<'_>, message: &str) -> jni::sys::jint {
        let _ = env.throw_new("java/lang/IllegalArgumentException", message);
        -1
    }

    let flow_len = match env.get_array_length(&flow_rows) {
        Ok(value) => value as usize,
        Err(error) => return fail(&mut env, &error.to_string()),
    };
    let output_len = match env.get_array_length(&output) {
        Ok(value) => value as usize,
        Err(error) => return fail(&mut env, &error.to_string()),
    };
    if flow_len > 2000 || flow_len % 5 != 0 || output_len < 8 {
        return fail(&mut env, "GMC diagnostics require up to 400 five-float flow rows and eight output floats");
    }

    let mut raw = vec![0.0_f32; flow_len];
    if let Err(error) = env.get_float_array_region(&flow_rows, 0, &mut raw) {
        return fail(&mut env, &error.to_string());
    }
    let pairs: Vec<[f32; 4]> = raw.chunks_exact(5)
        .filter(|row| row[4] > 0.5 && row[..4].iter().all(|value| value.is_finite()))
        .map(|row| [row[0], row[1], row[2], row[3]])
        .collect();

    let mut result = [0.0_f32; 8];
    result[7] = pairs.len() as f32;
    if let Some((warp, inliers, mean_error)) = gmc::estimate_external_flow_diagnostics(&pairs) {
        result[0] = 1.0;
        result[1] = inliers as f32;
        result[2] = warp[0][0] as f32;
        result[3] = warp[1][0] as f32;
        result[4] = warp[0][2] as f32;
        result[5] = warp[1][2] as f32;
        result[6] = mean_error as f32;
    }
    if let Err(error) = env.set_float_array_region(&output, 0, &result) {
        return fail(&mut env, &error.to_string());
    }
    0
}
