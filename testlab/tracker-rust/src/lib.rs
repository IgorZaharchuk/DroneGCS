//! Shared upstream Ultralytics Tracker core for Test Lab and Production.
//!
//! Upstream: ultralytics/inference 85c0149ec0231663b033a855d2bca3e4b1d1cc60 (AGPL-3.0).
//! CPU luma GMC remains the reference/fallback. Test Lab may provide Vulkan-produced
//! sparse LK correspondences; similarity fitting and tracker state remain on CPU.

mod gmc;
mod matching;
mod ultralytics_tracker;

// Upstream tracker module expects this alias in its parent module.
type Warp = [[f64; 3]; 2];

#[cfg(test)]
const IDENTITY: Warp = [[1.0, 0.0, 0.0], [0.0, 1.0, 0.0]];

const DESCRIPTOR_LEN: usize = 256;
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
    InvalidLumaFrame,
    InvalidConfidenceThreshold,
    InvalidDescriptorLength { expected: usize, actual: usize },
}

impl std::fmt::Display for TrackerError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::InvalidFrameSize => write!(f, "frame width and height must be positive"),
            Self::InvalidLumaFrame => write!(f, "luma plane must cover frame dimensions and row stride"),
            Self::InvalidConfidenceThreshold => write!(f, "confidence threshold must be finite and in [0, 1]"),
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
/// descriptor is the four-point, 64-channel P3 vector (256 FP32 values).
/// Timestamp is source presentation time in nanoseconds, not processing time.
pub struct Tracker {
    inner: ultralytics_tracker::UltralyticsTracker,
    confidence_threshold: f32,
    last_pts_ns: Option<u64>,
    gmc: gmc::Gmc,
}

impl Tracker {
    pub fn new(confidence_threshold: f32) -> Result<Self, TrackerError> {
        if !confidence_threshold.is_finite() || !(0.0..=1.0).contains(&confidence_threshold) {
            return Err(TrackerError::InvalidConfidenceThreshold);
        }
        let mut inner = ultralytics_tracker::UltralyticsTracker::new();
        inner.conf = f64::from(confidence_threshold);
        inner.nms = Some((0.45, 100));
        Ok(Self { inner, confidence_threshold, last_pts_ns: None, gmc: gmc::Gmc::default() })
    }

    pub fn reset(&mut self) {
        self.inner = ultralytics_tracker::UltralyticsTracker::new();
        self.inner.conf = f64::from(self.confidence_threshold);
        self.last_pts_ns = None;
        self.gmc = gmc::Gmc::default();
    }

    /// Process one source frame. A non-increasing PTS starts a fresh track epoch.
    pub fn update(
        &mut self,
        pts_ns: u64,
        frame_width: usize,
        frame_height: usize,
        luma: &[u8],
        luma_stride: usize,
        detections: &[Detection],
        recovery_candidates: &[Detection],
        p3_descriptors: Option<&[f32]>,
    ) -> Result<Vec<TrackedDetection>, TrackerError> {
        self.update_internal(pts_ns, frame_width, frame_height, luma, luma_stride,
            detections, recovery_candidates, p3_descriptors, None)
    }

    /// Test Lab path: use GPU-produced LK pairs for camera motion while keeping
    /// the exact same CPU RANSAC and Ultralytics tracker update.
    pub fn update_with_gmc_flow(
        &mut self,
        pts_ns: u64,
        frame_width: usize,
        frame_height: usize,
        luma: &[u8],
        luma_stride: usize,
        detections: &[Detection],
        recovery_candidates: &[Detection],
        p3_descriptors: Option<&[f32]>,
        gmc_flow: &[[f32; 4]],
    ) -> Result<Vec<TrackedDetection>, TrackerError> {
        self.update_internal(pts_ns, frame_width, frame_height, luma, luma_stride,
            detections, recovery_candidates, p3_descriptors, Some(gmc_flow))
    }

    fn update_internal(
        &mut self,
        pts_ns: u64,
        frame_width: usize,
        frame_height: usize,
        luma: &[u8],
        luma_stride: usize,
        detections: &[Detection],
        recovery_candidates: &[Detection],
        p3_descriptors: Option<&[f32]>,
        gmc_flow: Option<&[[f32; 4]]>,
    ) -> Result<Vec<TrackedDetection>, TrackerError> {
        if frame_width == 0 || frame_height == 0 {
            return Err(TrackerError::InvalidFrameSize);
        }
        if luma_stride < frame_width || luma.len() < luma_stride.saturating_mul(frame_height) {
            return Err(TrackerError::InvalidLumaFrame);
        }

        let features = if let Some(values) = p3_descriptors {
            let expected = detections.len().saturating_mul(DESCRIPTOR_LEN);
            if values.len() != expected {
                return Err(TrackerError::InvalidDescriptorLength {
                    expected,
                    actual: values.len(),
                });
            }
            Some(
                ndarray::Array2::from_shape_vec(
                    (detections.len(), DESCRIPTOR_LEN),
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
        let warp = if let Some(flow) = gmc_flow {
            self.gmc.apply_external_flow(flow, follow)
        } else {
            self.gmc.apply_luma(luma, frame_width, frame_height, luma_stride, follow)
        };
        let hits = self.inner.update(
            (&boxes, &confidence, &classes),
            (frame_height, frame_width),
            &warp,
            dt,
            (0.1, 0.25, 10.0),
            features.as_ref().map(|f| (f, true)),
            recovery,
        );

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
    fn last_pts_ns(&self) -> Option<u64> {
        self.last_pts_ns
    }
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
        let error = tracker.update(1, 640, 480, &[0; 640 * 480], 640, &[detection], &[], Some(&[0.0; 255])).unwrap_err();
        assert_eq!(error, TrackerError::InvalidDescriptorLength { expected: 256, actual: 255 });
        assert_eq!(tracker.last_pts_ns(), None);
    }

    #[test]
    fn empty_frame_advances_source_timestamp() {
        let mut tracker = Tracker::new(0.25).unwrap();
        assert!(tracker.update(1_000_000_000, 640, 480, &[0; 640 * 480], 640, &[], &[], Some(&[])).unwrap().is_empty());
        assert!(tracker.update(1_033_333_333, 640, 480, &[0; 640 * 480], 640, &[], &[], Some(&[])).unwrap().is_empty());
        assert_eq!(tracker.last_pts_ns(), Some(1_033_333_333));
    }

    #[test]
    fn non_monotonic_pts_starts_new_epoch() {
        let mut tracker = Tracker::new(0.4).unwrap();
        tracker.update(2_000, 640, 480, &[0; 640 * 480], 640, &[], &[], None).unwrap();
        tracker.update(1_000, 640, 480, &[0; 640 * 480], 640, &[], &[], None).unwrap();
        assert_eq!(tracker.last_pts_ns(), Some(1_000));
        assert!(tracker.inner.is_empty());
        assert!((tracker.inner.conf - f64::from(0.4_f32)).abs() < f64::EPSILON);
    }

    #[test]
    fn upstream_lost_box_recovery_is_enabled_with_normal_nms_limits() {
        let tracker = Tracker::new(0.25).unwrap();
        assert_eq!(tracker.inner.nms, Some((0.45, 100)));
    }

    #[test]
    fn rejects_short_luma_plane_without_advancing_epoch() {
        let mut tracker = Tracker::new(0.25).unwrap();
        let error = tracker.update(1, 640, 480, &[0; 128], 640, &[], &[], None).unwrap_err();
        assert_eq!(error, TrackerError::InvalidLumaFrame);
        assert_eq!(tracker.last_pts_ns(), None);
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
pub extern "system" fn Java_ru_dronegcs_testlab_UltralyticsTrackerNative_nativeCreate(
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
pub extern "system" fn Java_ru_dronegcs_testlab_UltralyticsTrackerNative_nativeReset(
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
pub extern "system" fn Java_ru_dronegcs_testlab_UltralyticsTrackerNative_nativeDestroy(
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
pub extern "system" fn Java_ru_dronegcs_testlab_UltralyticsTrackerNative_nativeEstimateGmcWarp(
    mut env: jni::JNIEnv<'_>,
    _class: jni::objects::JClass<'_>,
    flow_rows: jni::objects::JFloatArray<'_>,
    output_warp: jni::objects::JFloatArray<'_>,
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
    if flow_len % 4 != 0 {
        return fail(&mut env, "GMC RANSAC input must contain four floats per correspondence");
    }
    let output_len = match env.get_array_length(&output_warp) {
        Ok(value) => value as usize,
        Err(error) => return fail(&mut env, &error.to_string()),
    };
    if output_len < 6 {
        return fail(&mut env, "GMC warp output must contain six floats");
    }
    let mut raw = vec![0.0_f32; flow_len];
    if let Err(error) = env.get_float_array_region(&flow_rows, 0, &mut raw) {
        return fail(&mut env, &error.to_string());
    }
    let pairs: Vec<[f32; 4]> = raw.chunks_exact(4)
        .map(|row| [row[0], row[1], row[2], row[3]])
        .collect();
    let warp = gmc::estimate_external_flow(&pairs);
    let output = [
        warp[0][0] as f32, warp[0][1] as f32, warp[0][2] as f32,
        warp[1][0] as f32, warp[1][1] as f32, warp[1][2] as f32,
    ];
    if let Err(error) = env.set_float_array_region(&output_warp, 0, &output) {
        return fail(&mut env, &error.to_string());
    }
    0
}

#[allow(non_snake_case)]
#[unsafe(no_mangle)]
pub extern "system" fn Java_ru_dronegcs_testlab_UltralyticsTrackerNative_nativeUpdate(
    mut env: jni::JNIEnv<'_>,
    _class: jni::objects::JClass<'_>,
    handle: jni::sys::jlong,
    pts_ns: jni::sys::jlong,
    frame_width: jni::sys::jint,
    frame_height: jni::sys::jint,
    luma_buffer: jni::objects::JByteBuffer<'_>,
    luma_stride: jni::sys::jint,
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
    if pts_ns < 0 || frame_width <= 0 || frame_height <= 0 || luma_stride < frame_width {
        return fail(&mut env, "invalid source timestamp or frame dimensions");
    }

    let required_luma = (luma_stride as usize).saturating_mul(frame_height as usize);
    let luma_capacity = match env.get_direct_buffer_capacity(&luma_buffer) {
        Ok(value) => value,
        Err(error) => return fail(&mut env, &error.to_string()),
    };
    if luma_capacity < required_luma {
        return fail(&mut env, "direct luma buffer is shorter than rowStride * frameHeight");
    }
    let luma_ptr = match env.get_direct_buffer_address(&luma_buffer) {
        Ok(value) => value,
        Err(error) => return fail(&mut env, &error.to_string()),
    };
    if luma_ptr.is_null() {
        return fail(&mut env, "luma input must be a direct ByteBuffer");
    }
    let luma = unsafe { std::slice::from_raw_parts(luma_ptr, required_luma) };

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
        return fail(&mut env, "GPU GMC flow array must contain up to 400 five-float records");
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
    let mut gmc_pairs = Vec::with_capacity(flow_len / 5);
    for row in raw_flow.chunks_exact(5) {
        if !row[4].is_finite() {
            return fail(&mut env, "GPU GMC flow validity flag is not finite");
        }
        if row[4] > 0.5 {
            if !row[..4].iter().all(|value| value.is_finite()) {
                return fail(&mut env, "GPU GMC correspondence contains non-finite coordinates");
            }
            gmc_pairs.push([row[0], row[1], row[2], row[3]]);
        }
    }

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
    let update_result = if flow_len == 0 {
        tracker.update(
            pts_ns as u64, frame_width as usize, frame_height as usize, luma,
            luma_stride as usize, &detections, &recovery_candidates, features,
        )
    } else {
        tracker.update_with_gmc_flow(
            pts_ns as u64, frame_width as usize, frame_height as usize, luma,
            luma_stride as usize, &detections, &recovery_candidates, features, &gmc_pairs,
        )
    };
    let hits = match update_result {
        Ok(value) => value,
        Err(error) => return fail(&mut env, &error.to_string()),
    };

    let mut flat_rows = Vec::with_capacity(hits.len() * 7);
    let mut ids = Vec::with_capacity(hits.len());
    for hit in &hits {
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
    hits.len() as jni::sys::jint
}
