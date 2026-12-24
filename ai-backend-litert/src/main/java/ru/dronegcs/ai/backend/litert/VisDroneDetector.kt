package ru.dronegcs.ai.backend.litert

import android.os.SystemClock
import org.json.JSONObject
import ru.dronegcs.ai.core.Detection
import ru.dronegcs.ai.core.CadencedDetector
import ru.dronegcs.ai.core.InferenceResult
import ru.dronegcs.ai.core.NormalizedBox
import ru.dronegcs.ai.core.PixelFormat
import ru.dronegcs.ai.core.VideoFrame
import ru.dronegcs.ai.preprocess.SourcePixelCrop
import ru.dronegcs.ai.preprocess.VulkanYuvPreprocessor
import ru.dronegcs.ai.yolo.VisDroneLabels
import ru.dronegcs.ai.yolo.VisDroneYolo26Profile
import ru.dronegcs.ai.yolo.YoloOutputTensor
import java.io.File
import java.security.MessageDigest

/**
 * Shared VisDrone YOLO26s backend. Test Lab supplies a privately imported model
 * path; Production can use the same implementation after its later acceptance gate.
 *
 * The active frame path stays packed YUYV or CameraX YUV420 -> Vulkan CHW FP32
 * -> persistent FastRPC HTP -> YOLO decode/NMS -> sampled spatial P3 -> Rust tracker.
 * No Bitmap conversion, CPU inference, or COCO fallback is used.
 */
class VisDroneDetector(
    private val modelPath: String,
    private val nativeLibraryDir: String,
    private val onInitializationStage: (String) -> Unit = {},
) : CadencedDetector {
    private var closed = false
    private var initialized = false
    private var tracker: UltralyticsTrackerSession? = null
    private var detectionCoordinatesNormalized = false
    private val decoder = VisDroneYolo26Profile.createDecoder()
    // Reuse large per-frame buffers; HTP and GMC are serialized by LatestFrameProcessor.
    private val detectionOutput = FloatArray(
        VisDroneYolo26Profile.DETECTION_ATTRIBUTES * VisDroneYolo26Profile.DETECTION_CANDIDATES,
    )
    private val gmcFlowRows = FloatArray(400 * 5)

    override val backendName: String =
        "VisDrone YOLO26s W8A8 / adaptive 5-10 Hz HTP + 15-20 Hz Vulkan GMC/Rust tracker"

    override fun initialize() {
        check(!closed) { "VisDrone detector is closed" }
        check(!initialized) { "VisDrone detector is already initialized" }
        val model = File(modelPath)
        check(model.isFile && model.length() > 0L) {
            "VisDrone W8A8 model is missing: $modelPath. Import the verified W8A8 model package (.zip) from the Test Lab panel."
        }
        detectionCoordinatesNormalized = validateW8a8Manifest(model)
        onInitializationStage("VisDrone: validating 1024 W8A8 model and initializing two-output FastRPC HTP session")
        val report = VulkanYuvPreprocessor.initializeFastRpcReducedCopyHtpSessionWithP3(
            modelPath = model.absolutePath,
            nativeLibraryDir = nativeLibraryDir,
            inputSize = VisDroneYolo26Profile.INPUT_SIZE,
            vtcmSizeMb = -1,
        )
        check(report.startsWith("PASS | ")) {
            "VisDrone HTP/P3 initialization failed: $report"
        }
        try {
            tracker = UltralyticsTrackerSession(confidenceThreshold = 0.25f)
            initialized = true
            onInitializationStage(report)
        } catch (error: Throwable) {
            VulkanYuvPreprocessor.shutdown()
            throw error
        }
    }


    private fun validateW8a8Manifest(model: File): Boolean {
        val manifestFile = File(model.parentFile, model.name + ".json")
        check(manifestFile.isFile && manifestFile.length() > 0L) {
            "W8A8 model manifest is missing: ${manifestFile.absolutePath}"
        }
        val manifest = JSONObject(manifestFile.readText(Charsets.UTF_8))
        check(manifest.optString("profile") == VisDroneYolo26Profile.W8A8_PROFILE_ID) {
            "Unexpected VisDrone model profile: ${manifest.optString("profile")}"
        }
        check(manifest.optString("precision") == "w8a8") {
            "The live detector accepts only the W8A8 profile"
        }
        check(manifest.optString("checkpoint_sha256") == VisDroneYolo26Profile.SOURCE_CHECKPOINT_SHA256) {
            "W8A8 model was exported from an unexpected VisDrone checkpoint"
        }
        val expectedModelSha = manifest.optString("model_sha256")
        check(expectedModelSha.matches(Regex("[0-9a-f]{64}")) && expectedModelSha == sha256(model)) {
            "W8A8 model SHA-256 does not match its sidecar manifest"
        }
        val quantization = manifest.getJSONObject("quantization")
        check(quantization.optString("scheme") == "static_wi8_ai8") {
            "W8A8 model does not declare static INT8 weights + INT8 activations"
        }
        check(quantization.optString("graph_boundary_dtype") == "float32") {
            "W8A8 model graph boundary must be FP32 for the native HTP ABI"
        }
        val outputs = manifest.getJSONObject("outputs")
        val detectionTensor = outputs.getJSONObject("detections")
        check(detectionTensor.optString("dtype") == "float32") {
            "W8A8 detection output must remain FP32 at the graph boundary"
        }
        val detectionShape = detectionTensor.getJSONArray("shape")
        check(detectionShape.length() == 3 && detectionShape.getInt(0) == 1 &&
            detectionShape.getInt(1) == 14 && detectionShape.getInt(2) == 21_504
        ) { "W8A8 detection output must be [1,14,21504]" }
        val coordinateUnits = outputs.getJSONObject("detections_contract").optString("box_units")
        check(coordinateUnits == "normalized_0_1") {
            "Unsupported W8A8 detection coordinate contract: $coordinateUnits"
        }
        val p3 = outputs.getJSONObject("p3")
        check(p3.optString("dtype") == "float32") { "W8A8 P3 output must remain FP32" }
        val p3Shape = p3.getJSONArray("shape")
        check(p3Shape.length() == 4 && p3Shape.getInt(0) == 1 &&
            p3Shape.getInt(1) > 0 && p3Shape.getInt(2) == 128 && p3Shape.getInt(3) == 128
        ) { "W8A8 P3 output must be [1,C,128,128]" }
        return true
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { source ->
            val buffer = ByteArray(1024 * 1024)
            while (true) {
                val count = source.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    /**
     * One frame is one serial CV transaction: GMC first; optional YOLO/HTP and
     * decode next; tracker.update only after detector output is ready. On tracker-only
     * frames the YOLO stage is skipped entirely. Keep this method serialized because
     * detector scratch buffers, GMC history and tracker state are shared.
     */
    @Synchronized
    override fun detect(frame: VideoFrame, runNeuralInference: Boolean): InferenceResult {
        check(initialized && !closed) { "VisDrone detector is not initialized" }
        val inferenceStartedNs = SystemClock.elapsedRealtimeNanos()
        val crop = SourcePixelCrop.bottomCenteredSquare(
            sourceWidth = frame.width,
            sourceHeight = frame.height,
            size = VisDroneYolo26Profile.INPUT_SIZE,
        )
        val output = detectionOutput
        val gmcFlow = gmcFlowRows
        gmcFlow.fill(0f)

        var gmcWallMs = 0.0
        var htpWallMs = 0.0
        val gmcValidCount: Int
        var htpReport = "SKIPPED | detector cadence"
        when (frame.pixelFormat) {
            PixelFormat.YUYV -> {
                val plane = frame.planes.singleOrNull()
                    ?: error("Packed YUYV frame must contain exactly one plane")
                require(plane.pixelStride == 2 && plane.buffer.isDirect) {
                    "YUYV frame must use a direct buffer with pixelStride=2"
                }
                val gmcStartedNs = SystemClock.elapsedRealtimeNanos()
                gmcValidCount = VulkanYuvPreprocessor.processGmcFrameYuyvDirect(
                    input = plane.buffer,
                    offset = plane.buffer.position(),
                    limit = plane.buffer.limit(),
                    rowStride = plane.rowStride,
                    width = frame.width,
                    height = frame.height,
                    flowOutput = gmcFlow,
                )
                check(gmcValidCount >= 0) { "GPU YUYV GMC failed" }
                gmcWallMs = (SystemClock.elapsedRealtimeNanos() - gmcStartedNs) / 1_000_000.0
                if (runNeuralInference) {
                    val inputOffset = plane.buffer.position() + crop.yuyvByteOffset(plane.rowStride)
                    val htpStartedNs = SystemClock.elapsedRealtimeNanos()
                    htpReport = VulkanYuvPreprocessor.runReducedCopyYuyvHtp(
                        input = plane.buffer,
                        inputOffset = inputOffset,
                        inputLimit = plane.buffer.limit(),
                        rowStride = plane.rowStride,
                        width = crop.width,
                        height = crop.height,
                        rotationDegrees = frame.rotationDegrees,
                        outputSize = VisDroneYolo26Profile.INPUT_SIZE,
                        output = output,
                    )
                    htpWallMs = (SystemClock.elapsedRealtimeNanos() - htpStartedNs) / 1_000_000.0
                }
            }

            PixelFormat.YUV_420_888 -> {
                require(frame.planes.size == 3) {
                    "YUV_420_888 frame must contain Y, U and V planes"
                }
                val y = frame.planes[0]
                val u = frame.planes[1]
                val v = frame.planes[2]
                require(y.pixelStride == 1) {
                    "YUV_420_888 luma plane must have pixelStride=1 for GPU GMC"
                }
                require(listOf(y, u, v).all { it.buffer.isDirect }) {
                    "YUV_420_888 planes must be direct ByteBuffers"
                }
                val gmcStartedNs = SystemClock.elapsedRealtimeNanos()
                gmcValidCount = VulkanYuvPreprocessor.processGmcFrameDirect(
                    luma = y.buffer,
                    offset = y.buffer.position(),
                    limit = y.buffer.limit(),
                    rowStride = y.rowStride,
                    width = frame.width,
                    height = frame.height,
                    flowOutput = gmcFlow,
                )
                check(gmcValidCount >= 0) { "GPU YUV420 GMC failed" }
                gmcWallMs = (SystemClock.elapsedRealtimeNanos() - gmcStartedNs) / 1_000_000.0
                if (runNeuralInference) {
                    val htpStartedNs = SystemClock.elapsedRealtimeNanos()
                    htpReport = VulkanYuvPreprocessor.runReducedCopyYuv420Htp(
                        yBuffer = y.buffer,
                        yPosition = y.buffer.position() + crop.yPlaneByteOffset(y.rowStride, y.pixelStride),
                        yLimit = y.buffer.limit(),
                        yRowStride = y.rowStride,
                        yPixelStride = y.pixelStride,
                        uBuffer = u.buffer,
                        uPosition = u.buffer.position() + crop.chromaPlaneByteOffset(u.rowStride, u.pixelStride),
                        uLimit = u.buffer.limit(),
                        uRowStride = u.rowStride,
                        uPixelStride = u.pixelStride,
                        vBuffer = v.buffer,
                        vPosition = v.buffer.position() + crop.chromaPlaneByteOffset(v.rowStride, v.pixelStride),
                        vLimit = v.buffer.limit(),
                        vRowStride = v.rowStride,
                        vPixelStride = v.pixelStride,
                        width = crop.width,
                        height = crop.height,
                        rotationDegrees = frame.rotationDegrees,
                        outputSize = VisDroneYolo26Profile.INPUT_SIZE,
                        output = output,
                    )
                    htpWallMs = (SystemClock.elapsedRealtimeNanos() - htpStartedNs) / 1_000_000.0
                }
            }

        }
        var motionMagnitudeSum = 0.0
        var motionMagnitudeCount = 0
        var gmcOutputValidFlags = 0
        var gmcFinitePairs = 0
        var gmcNonZeroPairs = 0
        // Count sparse output flags independently from the native return value.
        for (index in 0 until minOf(128, gmcFlow.size / 5)) {
            val base = index * 5
            if (gmcFlow[base + 4] > 0.5f) {
                gmcOutputValidFlags++
                val valuesFinite = (0..3).all { gmcFlow[base + it].isFinite() }
                if (valuesFinite) {
                    gmcFinitePairs++
                    val dx = gmcFlow[base + 2] - gmcFlow[base]
                    val dy = gmcFlow[base + 3] - gmcFlow[base + 1]
                    val magnitude = kotlin.math.sqrt(dx * dx + dy * dy)
                    if (magnitude.isFinite()) {
                        if (magnitude > 0.001f) gmcNonZeroPairs++
                        motionMagnitudeSum += magnitude
                        motionMagnitudeCount++
                    }
                }
            }
        }
        val gmcMotionMagnitudePx = if (motionMagnitudeCount > 0) {
            (motionMagnitudeSum / motionMagnitudeCount).toFloat()
        } else 0f
        if (runNeuralInference) {
            check(htpReport.startsWith("PASS | ")) { "VisDrone HTP inference failed: $htpReport" }
        }
        val decodeStartedNs = SystemClock.elapsedRealtimeNanos()
        val decoded = if (runNeuralInference) {
            if (detectionCoordinatesNormalized) {
                VisDroneYolo26Profile.restoreNormalizedDetectionCoordinates(output)
            }
            val outputTensor = YoloOutputTensor(
                shape = intArrayOf(
                    1,
                    VisDroneYolo26Profile.DETECTION_ATTRIBUTES,
                    VisDroneYolo26Profile.DETECTION_CANDIDATES,
                ),
                values = output,
            )
            VisDroneYolo26Profile.validateDetectionOutput(outputTensor)
            decoder.decodeProfiled(
                output = outputTensor,
                transform = VisDroneYolo26Profile.cropTransform(),
            )
        } else {
            null
        }
        val decodeWallMs = (SystemClock.elapsedRealtimeNanos() - decodeStartedNs) / 1_000_000.0
        val p3StartedNs = SystemClock.elapsedRealtimeNanos()
        val detectorCandidates = decoded?.trackerCandidates.orEmpty()
        val p3Points = VisDroneYolo26Profile.p3SamplePoints(detectorCandidates)
        val p3Descriptors = if (detectorCandidates.isEmpty()) {
            FloatArray(0)
        } else {
            FloatArray(
                detectorCandidates.size *
                    VisDroneYolo26Profile.DESCRIPTOR_VALUES_PER_DETECTION,
            ).also { features ->
                val sampleReport = VulkanYuvPreprocessor.sampleP3Features(p3Points, features)
                check(sampleReport.startsWith("PASS | ")) {
                    "VisDrone P3 sampling failed: $sampleReport"
                }
            }
        }

        val p3WallMs = (SystemClock.elapsedRealtimeNanos() - p3StartedNs) / 1_000_000.0
        // Decoder boxes are crop-local. The tracker receives full-source normalized
        // boxes, while P3 sample points remain in the model's 128x128 grid.
        val trackerCandidates = detectorCandidates.map {
            it.copy(box = crop.toSource(it.box, frame.rotationDegrees))
        }
        val recoveryCandidates = decoded?.recoveryCandidates.orEmpty().map {
            it.copy(box = crop.toSource(it.box, frame.rotationDegrees))
        }
        val yoloCandidates = trackerCandidates + recoveryCandidates
        val trackerStartedNs = SystemClock.elapsedRealtimeNanos()
        val tracked = requireNotNull(tracker).update(
            ptsNs = frame.timestampNs,
            sequenceNumber = frame.sequenceNumber,
            frameWidth = frame.width,
            frameHeight = frame.height,
            detections = trackerCandidates,
            recoveryCandidates = recoveryCandidates,
            p3Descriptors = p3Descriptors,
            gmcFlowRows = gmcFlow,
            classGroupIds = VisDroneLabels.canonicalGroupIds,
        )
        val trackerWallMs = (SystemClock.elapsedRealtimeNanos() - trackerStartedNs) / 1_000_000.0
        val resultMappingStartedNs = SystemClock.elapsedRealtimeNanos()
        val detections = tracked.mapNotNull { hit ->
            val sourceDetection = trackerCandidates.getOrNull(hit.detectionIndex)
            val sourceClassId = hit.sourceClassId
                ?: hit.sourceClassHistory.lastOrNull()
                ?: sourceDetection?.classId
                ?: return@mapNotNull null
            val label = VisDroneLabels.names.getOrNull(sourceClassId)
                ?: return@mapNotNull null
            if (!hit.confidence.isFinite()) return@mapNotNull null
            val box = runCatching {
                NormalizedBox(
                    (hit.left / frame.width).coerceIn(0f, 1f),
                    (hit.top / frame.height).coerceIn(0f, 1f),
                    (hit.right / frame.width).coerceIn(0f, 1f),
                    (hit.bottom / frame.height).coerceIn(0f, 1f),
                )
            }.getOrNull() ?: return@mapNotNull null
            Detection(
                classId = sourceClassId,
                label = label,
                confidence = hit.confidence,
                box = box,
                trackId = hit.trackId,
                canonicalClassId = hit.canonicalClassId,
                sourceClassHistory = hit.sourceClassHistory,
            )
        }
        val completedNs = SystemClock.elapsedRealtimeNanos()
        val resultMappingWallMs = (completedNs - resultMappingStartedNs) / 1_000_000.0
        val processingWallMs = (completedNs - inferenceStartedNs) / 1_000_000.0
        val captureToResultMs = if (frame.receivedAtNs > 0L && completedNs >= frame.receivedAtNs) {
            (completedNs - frame.receivedAtNs) / 1_000_000.0
        } else Double.NaN
        val queueWaitMs = if (frame.receivedAtNs > 0L && inferenceStartedNs >= frame.receivedAtNs) {
            (inferenceStartedNs - frame.receivedAtNs) / 1_000_000.0
        } else Double.NaN
        val yuvInputProbe = if (frame.pixelFormat == PixelFormat.YUV_420_888) {
            val y = frame.planes[0]
            val u = frame.planes[1]
            val v = frame.planes[2]
            "yuvInput=direct:${y.buffer.isDirect},${u.buffer.isDirect},${v.buffer.isDirect}" +
                ";positions=${y.buffer.position()},${u.buffer.position()},${v.buffer.position()}" +
                ";limits=${y.buffer.limit()},${u.buffer.limit()},${v.buffer.limit()}" +
                ";strides=${y.rowStride}/${y.pixelStride},${u.rowStride}/${u.pixelStride},${v.rowStride}/${v.pixelStride}" +
                ";crop=${crop.left},${crop.top},${crop.width},${crop.height}" +
                ";rotation=${frame.rotationDegrees};ptsNs=${frame.timestampNs};receivedNs=${frame.receivedAtNs}"
        } else "inputFormat=${frame.pixelFormat}"
        val diagnostics = buildString {
            append("$yuvInputProbe;")
            append("pipelineMs=%.2f;captureToResultMs=%.2f;queueWaitMs=%.2f;gmcWallMs=%.2f;htpWallMs=%.2f;decodeWallMs=%.2f;p3WallMs=%.2f;trackerWallMs=%.2f;resultMapMs=%.2f;".format(
                processingWallMs, captureToResultMs, queueWaitMs, gmcWallMs, htpWallMs,
                decodeWallMs, p3WallMs, trackerWallMs, resultMappingWallMs,
            ))
            append(htpReport)
            append("; detectorExecuted=$runNeuralInference; decoderCandidates=${decoded?.candidatesScanned ?: 0}")
            append("; aboveFloor=${decoded?.candidatesAboveThreshold ?: 0}")
            append("; trackerCandidates=${decoded?.trackerCandidates?.size ?: 0}")
            append("; recoveryCandidates=${decoded?.recoveryCandidates?.size ?: 0}")
            append("; p3Channels=${VisDroneYolo26Profile.P3_CHANNELS}")
            append("; p3Descriptors=${p3Descriptors.size}")
            append("; gmcNativeReturnedPairs=$gmcValidCount; gmcOutputValidFlags=$gmcOutputValidFlags; gmcFinitePairs=$gmcFinitePairs; gmcNonZeroPairs=$gmcNonZeroPairs; gmcOutputSlots=128; gmcMotionMeanPx=%.2f".format(gmcMotionMagnitudePx))
            append("; gmcGpuStages=")
            append(VulkanYuvPreprocessor.gmcTimingInfo())
            append("; decodeStagesMs=%.2f".format(
                (decoded?.scoreScanMs ?: 0.0) + (decoded?.boxMapMs ?: 0.0) + (decoded?.nmsMs ?: 0.0),
            ))
        }
        return InferenceResult(
            detectorExecuted = runNeuralInference,
            gmcMotionMagnitudePx = gmcMotionMagnitudePx,
            yoloCandidates = yoloCandidates,
            frameTimestampNs = frame.timestampNs,
            frameSequenceNumber = frame.sequenceNumber,
            inferenceStartedNs = inferenceStartedNs,
            inferenceCompletedNs = completedNs,
            detections = detections,
            sourceWidth = frame.width,
            sourceHeight = frame.height,
            diagnostics = diagnostics,
            sourceRotationDegrees = frame.rotationDegrees,
            frameReceivedNs = frame.receivedAtNs,
        )
    }

    /**
     * Reset temporal state between independent Test Lab video scenarios while
     * keeping the expensive persistent HTP session alive.
     */
    @Synchronized
    fun resetTrackingState() {
        check(initialized && !closed) { "VisDrone detector is not initialized" }
        requireNotNull(tracker).reset()
        VulkanYuvPreprocessor.resetGmcHistory()
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        initialized = false
        tracker?.close()
        tracker = null
        VulkanYuvPreprocessor.resetGmcHistory()
        VulkanYuvPreprocessor.shutdown()
    }
}
