package ru.dronegcs.ai.backend.litert

import android.os.SystemClock
import ru.dronegcs.ai.core.Detection
import ru.dronegcs.ai.core.Detector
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

/**
 * Shared VisDrone YOLO26s backend. Test Lab supplies a privately imported model
 * path; Production can use the same implementation after its later acceptance gate.
 *
 * The active frame path stays packed YUYV or CameraX YUV420 -> Vulkan CHW FP32
 * -> persistent FastRPC HTP -> YOLO decode/NMS -> sampled spatial P3 -> Rust tracker.
 * No Bitmap, NV21 conversion, CPU inference, or COCO fallback is used.
 */
class VisDroneDetector(
    private val modelPath: String,
    private val nativeLibraryDir: String,
    private val onInitializationStage: (String) -> Unit = {},
) : Detector {
    private var closed = false
    private var initialized = false
    private var tracker: UltralyticsTrackerSession? = null
    private val decoder = VisDroneYolo26Profile.createDecoder()
    // Reuse large per-frame buffers; HTP and GMC are serialized by LatestFrameProcessor.
    private val detectionOutput = FloatArray(
        VisDroneYolo26Profile.DETECTION_ATTRIBUTES * VisDroneYolo26Profile.DETECTION_CANDIDATES,
    )
    private val gmcFlowRows = FloatArray(400 * 5)

    override val backendName: String =
        "VisDrone YOLO26s / 10 source classes / LiteRT FastRPC HTP + P3 + Rust tracker"

    override fun initialize() {
        check(!closed) { "VisDrone detector is closed" }
        check(!initialized) { "VisDrone detector is already initialized" }
        val model = File(modelPath)
        check(model.isFile && model.length() > 0L) {
            "VisDrone LiteRT model is missing: $modelPath. Import the verified yolo26s_visdrone_1024.tflite from the Test Lab panel."
        }
        onInitializationStage("VisDrone: initializing 1024 FP32 two-output FastRPC HTP session")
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

    @Synchronized
    override fun detect(frame: VideoFrame): InferenceResult {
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

        val gmcValidCount: Int
        val htpReport: String
        when (frame.pixelFormat) {
            PixelFormat.YUYV -> {
                val plane = frame.planes.singleOrNull()
                    ?: error("Packed YUYV frame must contain exactly one plane")
                require(plane.pixelStride == 2 && plane.buffer.isDirect) {
                    "YUYV frame must use a direct buffer with pixelStride=2"
                }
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
                val inputOffset = plane.buffer.position() + crop.yuyvByteOffset(plane.rowStride)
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
            }

            PixelFormat.NV21 -> error(
                "NV21 is not part of the active VisDrone Test Lab path; use packed YUYV or YUV_420_888",
            )
        }
        check(htpReport.startsWith("PASS | ")) { "VisDrone HTP inference failed: $htpReport" }
        val outputTensor = YoloOutputTensor(
            shape = intArrayOf(
                1,
                VisDroneYolo26Profile.DETECTION_ATTRIBUTES,
                VisDroneYolo26Profile.DETECTION_CANDIDATES,
            ),
            values = output,
        )
        VisDroneYolo26Profile.validateDetectionOutput(outputTensor)
        val decoded = decoder.decodeProfiled(
            output = outputTensor,
            transform = VisDroneYolo26Profile.cropTransform(),
        )
        val p3Points = VisDroneYolo26Profile.p3SamplePoints(decoded.trackerCandidates)
        val p3Descriptors = if (decoded.trackerCandidates.isEmpty()) {
            FloatArray(0)
        } else {
            FloatArray(
                decoded.trackerCandidates.size *
                    VisDroneYolo26Profile.DESCRIPTOR_VALUES_PER_DETECTION,
            ).also { features ->
                val sampleReport = VulkanYuvPreprocessor.sampleP3Features(p3Points, features)
                check(sampleReport.startsWith("PASS | ")) {
                    "VisDrone P3 sampling failed: $sampleReport"
                }
            }
        }

        // Decoder boxes are crop-local. The tracker receives full-source normalized
        // boxes, while P3 sample points remain in the model's 128x128 grid.
        val trackerCandidates = decoded.trackerCandidates.map {
            it.copy(box = crop.toSource(it.box, frame.rotationDegrees))
        }
        val recoveryCandidates = decoded.recoveryCandidates.map {
            it.copy(box = crop.toSource(it.box, frame.rotationDegrees))
        }
        val tracked = requireNotNull(tracker).update(
            ptsNs = frame.timestampNs,
            frameWidth = frame.width,
            frameHeight = frame.height,
            detections = trackerCandidates,
            recoveryCandidates = recoveryCandidates,
            p3Descriptors = p3Descriptors,
            gmcFlowRows = gmcFlow,
            classGroupIds = VisDroneLabels.canonicalGroupIds,
        )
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
        val diagnostics = buildString {
            append(htpReport)
            append("; decoderCandidates=${decoded.candidatesScanned}")
            append("; aboveFloor=${decoded.candidatesAboveThreshold}")
            append("; trackerCandidates=${decoded.trackerCandidates.size}")
            append("; recoveryCandidates=${decoded.recoveryCandidates.size}")
            append("; p3Channels=${VisDroneYolo26Profile.P3_CHANNELS}")
            append("; p3Descriptors=${p3Descriptors.size}")
            append("; gmcValidPairs=$gmcValidCount")
            append("; gmcGpuStages=")
            append(VulkanYuvPreprocessor.gmcTimingInfo())
            append("; decodeMs=%.2f".format(
                decoded.scoreScanMs + decoded.boxMapMs + decoded.nmsMs,
            ))
        }
        return InferenceResult(
            frameTimestampNs = frame.timestampNs,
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
