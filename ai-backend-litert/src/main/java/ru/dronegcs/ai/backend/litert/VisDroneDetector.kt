package ru.dronegcs.ai.backend.litert

import android.os.SystemClock
import org.json.JSONObject
import ru.dronegcs.ai.core.Detection
import ru.dronegcs.ai.core.DelegatingPreparedAiFrame
import ru.dronegcs.ai.core.PipelinedDetector
import ru.dronegcs.ai.core.PreparedAiFrame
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
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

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
) : PipelinedDetector {
    @Volatile private var closed = false
    @Volatile private var initialized = false
    private var tracker: UltralyticsTrackerSession? = null
    private var detectionCoordinatesNormalized = false
    private val decoder = VisDroneYolo26Profile.createDecoder()
    private val trackerLock = Any()
    // GMC keeps its temporal state on one ordered worker. YOLO Vulkan preparation
    // uses a different worker so both independent command buffers can be submitted
    // without one host thread waiting for the other's fence.
    private val gmcExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "dronegcs-gmc-submit").apply { isDaemon = true }
    }
    private val yoloPreprocessExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "dronegcs-yolo-vulkan").apply { isDaemon = true }
    }
    // Rust tracking and CPU-side postprocessing have a persistent serial worker,
    // independent from the HTP caller and the two Vulkan submission workers.
    private val cpuPostprocessExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "dronegcs-cpu-postprocess").apply { isDaemon = true }
    }
    private data class WorkerTiming(
        val submittedNs: Long,
        val startedNs: Long,
        val completedNs: Long,
    ) {
        val queueWaitMs: Double get() = (startedNs - submittedNs).coerceAtLeast(0L) / 1_000_000.0
        val wallMs: Double get() = (completedNs - startedNs).coerceAtLeast(0L) / 1_000_000.0
    }
    private data class GmcTaskResult(val validCount: Int, val timing: WorkerTiming)
    private data class YoloTaskResult(val slotToken: Long?, val timing: WorkerTiming)
    private data class TrackerTaskResult(
        val detections: List<NativeTrackedDetection>,
        val workerStartedNs: Long,
        val workerCompletedNs: Long,
        val nativeTimingInfo: String,
    )
    private data class ParallelPreprocessResult(
        val gmc: GmcTaskResult,
        val slotToken: Long?,
        val prepareFailure: String?,
        val diagnostics: String,
    )
    // Detection tensor is consumed only by the single inference executor.
    private val detectionOutput = FloatArray(
        VisDroneYolo26Profile.DETECTION_ATTRIBUTES * VisDroneYolo26Profile.DETECTION_CANDIDATES,
    )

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
            gmcExecutor.shutdown()
            yoloPreprocessExecutor.shutdown()
            cpuPostprocessExecutor.shutdown()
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

    private inner class PreparedFrame(
        override val frameTimestampNs: Long,
        override val frameSequenceNumber: Long,
        override val frameReceivedNs: Long,
        override val sourceWidth: Int,
        override val sourceHeight: Int,
        override val sourceRotationDegrees: Int,
        override val preprocessStartedNs: Long,
        override val preprocessCompletedNs: Long,
        override val processorSubmittedNs: Long,
        override val preprocessWorkerStartedNs: Long,
        val crop: SourcePixelCrop,
        val gmcFlowRows: FloatArray,
        val gmcValidCount: Int,
        val gmcWallMs: Double,
        val gmcTiming: String,
        val parallelDiagnostics: String,
        val resetTrackerBeforeUpdate: Boolean,
        val slotToken: Long?,
        val detectorRequested: Boolean,
        val prepareReport: String,
        val inputProbe: String,
    ) : PreparedAiFrame {
        private val released = AtomicBoolean(false)
        override fun close() {
            if (released.compareAndSet(false, true) && slotToken != null) {
                check(VulkanYuvPreprocessor.releasePreparedPreprocessSlot(slotToken)) {
                    "Prepared Vulkan slot $slotToken was not in a releasable state"
                }
            }
        }
    }

    override fun preprocess(frame: VideoFrame): PreparedAiFrame = preprocess(frame, runNeuralInference = true)

    /**
     * GMC and YOLO tensor preparation are submitted concurrently to dedicated workers.
     * Each native stage owns independent Vulkan execution resources and waits only on its own fence.
     * A READY slot owns its output until detectPrepared consumes it or latest-frame replacement closes it.
     */
    override fun preprocess(frame: VideoFrame, runNeuralInference: Boolean): PreparedAiFrame {
        check(initialized && !closed) { "VisDrone detector is not initialized" }
        val preprocessStartedNs = SystemClock.elapsedRealtimeNanos()
        val crop = SourcePixelCrop.bottomCenteredSquare(
            sourceWidth = frame.width,
            sourceHeight = frame.height,
            size = VisDroneYolo26Profile.INPUT_SIZE,
        )
        // 2000 flow values plus 1600 shader iteration counters (128 points x 4 levels).
        val gmcFlow = FloatArray(3600)
        val inputProbe = when (frame.pixelFormat) {
            PixelFormat.YUYV -> {
                val plane = frame.planes.singleOrNull()
                    ?: error("Packed YUYV frame must contain exactly one plane")
                require(plane.pixelStride == 2 && plane.buffer.isDirect) {
                    "YUYV frame must use a direct buffer with pixelStride=2"
                }
                "inputFormat=YUYV;direct=${plane.buffer.isDirect};position=${plane.buffer.position()};limit=${plane.buffer.limit()};rowStride=${plane.rowStride};crop=${crop.left},${crop.top},${crop.width},${crop.height};rotation=${frame.rotationDegrees};ptsNs=${frame.timestampNs};receivedNs=${frame.receivedAtNs}"
            }
            PixelFormat.YUV_420_888 -> {
                require(frame.planes.size == 3) { "YUV_420_888 frame must contain Y, U and V planes" }
                val y = frame.planes[0]
                val u = frame.planes[1]
                val v = frame.planes[2]
                require(y.pixelStride == 1) { "YUV_420_888 luma plane must have pixelStride=1 for GPU GMC" }
                require(listOf(y, u, v).all { it.buffer.isDirect }) {
                    "YUV_420_888 planes must be direct ByteBuffers"
                }
                "yuvInput=direct:${y.buffer.isDirect},${u.buffer.isDirect},${v.buffer.isDirect};positions=${y.buffer.position()},${u.buffer.position()},${v.buffer.position()};limits=${y.buffer.limit()},${u.buffer.limit()},${v.buffer.limit()};strides=${y.rowStride}/${y.pixelStride},${u.rowStride}/${u.pixelStride},${v.rowStride}/${v.pixelStride};crop=${crop.left},${crop.top},${crop.width},${crop.height};rotation=${frame.rotationDegrees};ptsNs=${frame.timestampNs};receivedNs=${frame.receivedAtNs}"
            }
        }

        val parallel = try {
            runParallelPreprocess(frame, crop, runNeuralInference, gmcFlow)
        } catch (error: Throwable) {
            VulkanYuvPreprocessor.resetGmcHistory()
            gmcFlow.fill(0f)
            return PreparedFrame(
                frameTimestampNs = frame.timestampNs,
                frameSequenceNumber = frame.sequenceNumber,
                frameReceivedNs = frame.receivedAtNs,
                sourceWidth = frame.width,
                sourceHeight = frame.height,
                sourceRotationDegrees = frame.rotationDegrees,
                preprocessStartedNs = preprocessStartedNs,
                preprocessCompletedNs = SystemClock.elapsedRealtimeNanos(),
                processorSubmittedNs = frame.processorSubmittedNs,
                preprocessWorkerStartedNs = frame.preprocessWorkerStartedNs,
                crop = crop,
                gmcFlowRows = gmcFlow,
                gmcValidCount = 0,
                gmcWallMs = 0.0,
                gmcTiming = VulkanYuvPreprocessor.gmcTimingInfo(),
                parallelDiagnostics = "parallelTasks=failed",
                resetTrackerBeforeUpdate = true,
                slotToken = null,
                detectorRequested = runNeuralInference,
                prepareReport = "FAIL | GMC reset: ${error.message ?: error.javaClass.simpleName}",
                inputProbe = inputProbe,
            )
        }

        val prepareReport = when {
            !runNeuralInference -> "SKIPPED | detector cadence"
            parallel.prepareFailure != null -> "FAIL | Vulkan preprocessing: ${parallel.prepareFailure}"
            parallel.slotToken == null -> "SKIPPED | no free Vulkan preprocessing slot"
            else -> "READY | preparedSlotToken=${parallel.slotToken}"
        }
        val preprocessCompletedNs = SystemClock.elapsedRealtimeNanos()
        return PreparedFrame(
            frameTimestampNs = frame.timestampNs,
            frameSequenceNumber = frame.sequenceNumber,
            frameReceivedNs = frame.receivedAtNs,
            sourceWidth = frame.width,
            sourceHeight = frame.height,
            sourceRotationDegrees = frame.rotationDegrees,
            preprocessStartedNs = preprocessStartedNs,
            preprocessCompletedNs = preprocessCompletedNs,
            processorSubmittedNs = frame.processorSubmittedNs,
            preprocessWorkerStartedNs = frame.preprocessWorkerStartedNs,
            crop = crop,
            gmcFlowRows = gmcFlow,
            gmcValidCount = parallel.gmc.validCount,
            gmcWallMs = parallel.gmc.timing.wallMs,
            gmcTiming = VulkanYuvPreprocessor.gmcTimingInfo(),
            parallelDiagnostics = parallel.diagnostics,
            resetTrackerBeforeUpdate = false,
            slotToken = parallel.slotToken,
            detectorRequested = runNeuralInference,
            prepareReport = prepareReport,
            inputProbe = inputProbe,
        )
    }

    private fun runParallelPreprocess(
        frame: VideoFrame,
        crop: SourcePixelCrop,
        runNeuralInference: Boolean,
        gmcFlow: FloatArray,
    ): ParallelPreprocessResult {
        val gmcSubmittedNs = SystemClock.elapsedRealtimeNanos()
        val gmcFuture = gmcExecutor.submit(Callable {
            val startedNs = SystemClock.elapsedRealtimeNanos()
            val count = runGmc(frame, gmcFlow)
            GmcTaskResult(count, WorkerTiming(gmcSubmittedNs, startedNs, SystemClock.elapsedRealtimeNanos()))
        })
        var yoloSubmissionFailure: Throwable? = null
        val yoloSubmittedNs = if (runNeuralInference) SystemClock.elapsedRealtimeNanos() else 0L
        val yoloFuture: Future<YoloTaskResult>? = if (runNeuralInference) {
            try {
                yoloPreprocessExecutor.submit(Callable {
                    val startedNs = SystemClock.elapsedRealtimeNanos()
                    val token = prepareYoloTensor(frame, crop)
                    YoloTaskResult(token, WorkerTiming(yoloSubmittedNs, startedNs, SystemClock.elapsedRealtimeNanos()))
                })
            } catch (error: Throwable) {
                yoloSubmissionFailure = error
                null
            }
        } else null

        var gmcResult: GmcTaskResult? = null
        var gmcFailure: Throwable? = null
        try {
            gmcResult = gmcFuture.get()
        } catch (error: Throwable) {
            gmcFailure = (error as? ExecutionException)?.cause ?: error
        }
        var yoloResult: YoloTaskResult? = null
        var prepareFailure: String? = yoloSubmissionFailure?.let {
            it.message ?: it.javaClass.simpleName
        }
        if (yoloFuture != null) {
            try {
                yoloResult = yoloFuture.get()
            } catch (error: Throwable) {
                val cause = (error as? ExecutionException)?.cause ?: error
                prepareFailure = cause.message ?: cause.javaClass.simpleName
            }
        }
        val slotToken = yoloResult?.slotToken
        if (gmcFailure != null) {
            slotToken?.let { VulkanYuvPreprocessor.releasePreparedPreprocessSlot(it) }
            throw gmcFailure
        }
        val completedGmc = requireNotNull(gmcResult) { "GMC task completed without a result" }
        if (completedGmc.validCount < 0) {
            slotToken?.let { VulkanYuvPreprocessor.releasePreparedPreprocessSlot(it) }
            error("GPU GMC failed")
        }
        val gmcTiming = completedGmc.timing
        val yoloTiming = yoloResult?.timing
        val overlapNs = if (yoloTiming != null) {
            (minOf(gmcTiming.completedNs, yoloTiming.completedNs) -
                maxOf(gmcTiming.startedNs, yoloTiming.startedNs)).coerceAtLeast(0L)
        } else 0L
        val shorterTaskNs = if (yoloTiming != null) {
            minOf(
                (gmcTiming.completedNs - gmcTiming.startedNs).coerceAtLeast(0L),
                (yoloTiming.completedNs - yoloTiming.startedNs).coerceAtLeast(0L),
            )
        } else 0L
        val overlapPct = if (shorterTaskNs > 0L) overlapNs * 100.0 / shorterTaskNs else 0.0
        val startSkewMs = if (yoloTiming != null) {
            (yoloTiming.startedNs - gmcTiming.startedNs) / 1_000_000.0
        } else Double.NaN
        val diagnostics = buildString {
            append("gmcWorkerQueueWaitMs=%.3f;gmcWorkerWallMs=%.3f;".format(
                java.util.Locale.US, gmcTiming.queueWaitMs, gmcTiming.wallMs,
            ))
            append("gmcWorkerStartNs=${gmcTiming.startedNs};gmcWorkerEndNs=${gmcTiming.completedNs};")
            if (yoloTiming != null) {
                append("yoloWorkerQueueWaitMs=%.3f;yoloWorkerWallMs=%.3f;".format(
                    java.util.Locale.US, yoloTiming.queueWaitMs, yoloTiming.wallMs,
                ))
                append("yoloWorkerStartNs=${yoloTiming.startedNs};yoloWorkerEndNs=${yoloTiming.completedNs};")
                append("gmcYoloHostStartSkewMs=%.3f;gmcYoloHostOverlapMs=%.3f;".format(
                    java.util.Locale.US, startSkewMs, overlapNs / 1_000_000.0,
                ))
                append("gmcYoloHostOverlapPctOfShorter=%.1f;gmcYoloHostParallelObserved=${overlapNs > 0L};".format(
                    java.util.Locale.US, overlapPct,
                ))
            } else {
                append("yoloWorker=not_submitted;gmcYoloHostOverlapMs=unavailable;")
            }
            append("gmcWorkerThread=dronegcs-gmc-submit;yoloWorkerThread=dronegcs-yolo-vulkan;")
            append("parallelWaitOrder=gmc_future_then_yolo_future;")
        }
        return ParallelPreprocessResult(completedGmc, slotToken, prepareFailure, diagnostics)
    }

    private fun runGmc(frame: VideoFrame, flowOutput: FloatArray): Int = when (frame.pixelFormat) {
        PixelFormat.YUYV -> {
            val plane = frame.planes.single()
            VulkanYuvPreprocessor.processGmcFrameYuyvDirect(
                input = plane.buffer,
                offset = plane.buffer.position(),
                limit = plane.buffer.limit(),
                rowStride = plane.rowStride,
                width = frame.width,
                height = frame.height,
                flowOutput = flowOutput,
            )
        }
        PixelFormat.YUV_420_888 -> {
            val y = frame.planes[0]
            VulkanYuvPreprocessor.processGmcFrameDirect(
                luma = y.buffer,
                offset = y.buffer.position(),
                limit = y.buffer.limit(),
                rowStride = y.rowStride,
                width = frame.width,
                height = frame.height,
                flowOutput = flowOutput,
            )
        }
    }

    private fun prepareYoloTensor(frame: VideoFrame, crop: SourcePixelCrop): Long? = when (frame.pixelFormat) {
        PixelFormat.YUYV -> {
            val plane = frame.planes.single()
            val inputOffset = plane.buffer.position() + crop.yuyvByteOffset(plane.rowStride)
            VulkanYuvPreprocessor.prepareReducedCopyYuyvHtp(
                input = plane.buffer,
                inputOffset = inputOffset,
                inputLimit = plane.buffer.limit(),
                rowStride = plane.rowStride,
                width = crop.width,
                height = crop.height,
                rotationDegrees = frame.rotationDegrees,
                inputSize = VisDroneYolo26Profile.INPUT_SIZE,
                timestampNs = frame.timestampNs,
                sequenceNumber = frame.sequenceNumber,
            )
        }
        PixelFormat.YUV_420_888 -> {
            val y = frame.planes[0]
            val u = frame.planes[1]
            val v = frame.planes[2]
            VulkanYuvPreprocessor.prepareReducedCopyYuv420Htp(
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
                inputSize = VisDroneYolo26Profile.INPUT_SIZE,
                timestampNs = frame.timestampNs,
                sequenceNumber = frame.sequenceNumber,
            )
        }
    }

    override fun detectPrepared(frame: PreparedAiFrame): InferenceResult {
        check(initialized && !closed) { "VisDrone detector is not initialized" }
        var unwrappedFrame = frame
        while (unwrappedFrame is DelegatingPreparedAiFrame) {
            unwrappedFrame = unwrappedFrame.delegate
        }
        val prepared = unwrappedFrame as? PreparedFrame
            ?: error("Unexpected prepared frame type: ${frame::class.java.name}")
        check(prepared.frameSequenceNumber == frame.frameSequenceNumber) {
            "Prepared-frame wrapper sequence ${frame.frameSequenceNumber} does not match payload sequence ${prepared.frameSequenceNumber}"
        }
        val inferenceStartedNs = SystemClock.elapsedRealtimeNanos()
        val output = detectionOutput
        var htpWallMs = 0.0
        var htpReport = prepared.prepareReport
        var detectorExecuted = false
        if (prepared.slotToken != null) {
            val htpStartedNs = SystemClock.elapsedRealtimeNanos()
            htpReport = runCatching {
                VulkanYuvPreprocessor.runPreparedReducedCopyHtp(
                    token = prepared.slotToken,
                    timestampNs = prepared.frameTimestampNs,
                    sequenceNumber = prepared.frameSequenceNumber,
                    output = output,
                )
            }.getOrElse { "FAIL | HTP inference: ${it.message ?: it.javaClass.simpleName}" }
            htpWallMs = (SystemClock.elapsedRealtimeNanos() - htpStartedNs) / 1_000_000.0
            detectorExecuted = htpReport.startsWith("PASS | ")
        }
        val gmcFlow = prepared.gmcFlowRows
        val gmcIterationDiagnostics = formatGmcIterationMetrics(gmcFlow)
        var motionMagnitudeSum = 0.0
        var motionMagnitudeCount = 0
        var gmcOutputValidFlags = 0
        var gmcFinitePairs = 0
        var gmcNonZeroPairs = 0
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
        val decodeStartedNs = SystemClock.elapsedRealtimeNanos()
        var decodeReport = "SKIPPED"
        val decoded = if (detectorExecuted) {
            runCatching {
                if (detectionCoordinatesNormalized) VisDroneYolo26Profile.restoreNormalizedDetectionCoordinates(output)
                val outputTensor = YoloOutputTensor(
                    shape = intArrayOf(1,VisDroneYolo26Profile.DETECTION_ATTRIBUTES,VisDroneYolo26Profile.DETECTION_CANDIDATES),
                    values = output,
                )
                VisDroneYolo26Profile.validateDetectionOutput(outputTensor)
                decoder.decodeProfiled(output = outputTensor,transform = VisDroneYolo26Profile.cropTransform())
            }.onSuccess { decodeReport = "PASS" }
                .onFailure { decodeReport = "FAIL | decode: ${it.message ?: it.javaClass.simpleName}" }
                .getOrNull()
        } else null
        val decodeWallMs = (SystemClock.elapsedRealtimeNanos() - decodeStartedNs) / 1_000_000.0
        val p3StartedNs = SystemClock.elapsedRealtimeNanos()
        val decodedCandidates = decoded?.trackerCandidates.orEmpty()
        val p3Points = VisDroneYolo26Profile.p3SamplePoints(decodedCandidates)
        var p3Report = "SKIPPED"
        val p3Descriptors = if (decodedCandidates.isEmpty()) {
            FloatArray(0)
        } else {
            val features = FloatArray(decodedCandidates.size * VisDroneYolo26Profile.DESCRIPTOR_VALUES_PER_DETECTION)
            p3Report = runCatching { VulkanYuvPreprocessor.sampleP3Features(p3Points,features) }
                .getOrElse { "FAIL | P3 sampling: ${it.message ?: it.javaClass.simpleName}" }
            if (p3Report.startsWith("PASS | ")) features else FloatArray(0)
        }
        val p3WallMs = (SystemClock.elapsedRealtimeNanos() - p3StartedNs) / 1_000_000.0
        val detectorCandidates = if (decodedCandidates.isEmpty() || p3Report.startsWith("PASS | ")) decodedCandidates else emptyList()
        val trackerCandidates = detectorCandidates.map {
            it.copy(box = prepared.crop.toSource(it.box,prepared.sourceRotationDegrees))
        }
        val recoveryCandidates = decoded?.recoveryCandidates.orEmpty().map {
            it.copy(box = prepared.crop.toSource(it.box,prepared.sourceRotationDegrees))
        }
        val yoloCandidates = trackerCandidates + recoveryCandidates
        val trackerSubmittedNs = SystemClock.elapsedRealtimeNanos()
        val trackerTask = cpuPostprocessExecutor.submit(Callable {
            val workerStartedNs = SystemClock.elapsedRealtimeNanos()
            val trackedRows = synchronized(trackerLock) {
                if (prepared.resetTrackerBeforeUpdate) requireNotNull(tracker).reset()
                requireNotNull(tracker).update(
                    ptsNs = prepared.frameTimestampNs,
                    sequenceNumber = prepared.frameSequenceNumber,
                    frameWidth = prepared.sourceWidth,
                    frameHeight = prepared.sourceHeight,
                    detections = trackerCandidates,
                    recoveryCandidates = recoveryCandidates,
                    p3Descriptors = p3Descriptors,
                    gmcFlowRows = gmcFlow,
                    classGroupIds = VisDroneLabels.canonicalGroupIds,
                )
            }
            val nativeTimingInfo = requireNotNull(tracker).lastTimingInfo()
            TrackerTaskResult(trackedRows, workerStartedNs, SystemClock.elapsedRealtimeNanos(), nativeTimingInfo)
        })
        val trackerResult = trackerTask.get()
        val tracked = trackerResult.detections
        val trackerCompletedNs = SystemClock.elapsedRealtimeNanos()
        val trackerWallMs = (trackerCompletedNs - trackerSubmittedNs) / 1_000_000.0
        val trackerExecutorQueueWaitMs =
            (trackerResult.workerStartedNs - trackerSubmittedNs).coerceAtLeast(0L) / 1_000_000.0
        val trackerWorkerMs =
            (trackerResult.workerCompletedNs - trackerResult.workerStartedNs).coerceAtLeast(0L) / 1_000_000.0
        val rustGmcRansacMs = Regex("rustGmcRansacMs=([0-9.]+)")
            .find(trackerResult.nativeTimingInfo)?.groupValues?.getOrNull(1)?.toDoubleOrNull() ?: Double.NaN
        val rustTrackerUpdateMs = Regex("rustTrackerUpdateMs=([0-9.]+)")
            .find(trackerResult.nativeTimingInfo)?.groupValues?.getOrNull(1)?.toDoubleOrNull() ?: Double.NaN
        val trackerOutsideRustCoreMs = if (rustGmcRansacMs.isFinite() && rustTrackerUpdateMs.isFinite()) {
            (trackerWorkerMs - rustGmcRansacMs - rustTrackerUpdateMs).coerceAtLeast(0.0)
        } else Double.NaN
        val resultMappingStartedNs = SystemClock.elapsedRealtimeNanos()
        val detections = tracked.mapNotNull { hit ->
            val sourceDetection = trackerCandidates.getOrNull(hit.detectionIndex)
            val sourceClassId = hit.sourceClassId ?: hit.sourceClassHistory.lastOrNull() ?: sourceDetection?.classId
                ?: return@mapNotNull null
            val label = VisDroneLabels.names.getOrNull(sourceClassId) ?: return@mapNotNull null
            if (!hit.confidence.isFinite()) return@mapNotNull null
            val box = runCatching {
                NormalizedBox(
                    (hit.left / prepared.sourceWidth).coerceIn(0f,1f),
                    (hit.top / prepared.sourceHeight).coerceIn(0f,1f),
                    (hit.right / prepared.sourceWidth).coerceIn(0f,1f),
                    (hit.bottom / prepared.sourceHeight).coerceIn(0f,1f),
                )
            }.getOrNull() ?: return@mapNotNull null
            Detection(classId=sourceClassId,label=label,confidence=hit.confidence,box=box,trackId=hit.trackId,
                canonicalClassId=hit.canonicalClassId,sourceClassHistory=hit.sourceClassHistory)
        }
        val completedNs = SystemClock.elapsedRealtimeNanos()
        val resultMappingWallMs = (completedNs-resultMappingStartedNs)/1_000_000.0
        val preprocessWallMs = (prepared.preprocessCompletedNs-prepared.preprocessStartedNs)/1_000_000.0
        val pipelineWallMs = (completedNs-prepared.preprocessStartedNs)/1_000_000.0
        val inferenceWallMs = (completedNs-inferenceStartedNs)/1_000_000.0
        val captureToResultMs = if(prepared.frameReceivedNs>0L&&completedNs>=prepared.frameReceivedNs)
            (completedNs-prepared.frameReceivedNs)/1_000_000.0 else Double.NaN
        val sourceReadyToSubmitMs = if(prepared.frameReceivedNs>0L&&prepared.processorSubmittedNs>=prepared.frameReceivedNs)
            (prepared.processorSubmittedNs-prepared.frameReceivedNs)/1_000_000.0 else Double.NaN
        val preprocessQueueWaitMs = if(prepared.processorSubmittedNs>0L&&prepared.preprocessWorkerStartedNs>=prepared.processorSubmittedNs)
            (prepared.preprocessWorkerStartedNs-prepared.processorSubmittedNs)/1_000_000.0 else Double.NaN
        val preprocessWorkerDispatchMs = if(prepared.preprocessWorkerStartedNs>0L&&prepared.preprocessStartedNs>=prepared.preprocessWorkerStartedNs)
            (prepared.preprocessStartedNs-prepared.preprocessWorkerStartedNs)/1_000_000.0 else Double.NaN
        val frameReadyToPreprocessMs = if(prepared.frameReceivedNs>0L&&prepared.preprocessStartedNs>=prepared.frameReceivedNs)
            (prepared.preprocessStartedNs-prepared.frameReceivedNs)/1_000_000.0 else Double.NaN
        val inferenceQueueWaitMs = if(prepared.preprocessCompletedNs>0L&&inferenceStartedNs>=prepared.preprocessCompletedNs)
            (inferenceStartedNs-prepared.preprocessCompletedNs)/1_000_000.0 else Double.NaN
        val diagnostics = buildString {
            append(prepared.inputProbe).append(';')
            append("pipelineMs=%.2f;preprocessMs=%.2f;inferenceMs=%.2f;captureToResultMs=%.2f;sourceReadyToSubmitMs=%.2f;preprocessQueueWaitMs=%.2f;preprocessWorkerDispatchMs=%.2f;frameReadyToPreprocessMs=%.2f;inferenceQueueWaitMs=%.2f;gmcWallMs=%.2f;htpWallMs=%.2f;decodeWallMs=%.2f;p3WallMs=%.2f;trackerWallMs=%.2f;trackerExecutorQueueWaitMs=%.2f;trackerWorkerMs=%.2f;resultMapMs=%.2f;".format(
                java.util.Locale.US,
                pipelineWallMs,preprocessWallMs,inferenceWallMs,captureToResultMs,sourceReadyToSubmitMs,preprocessQueueWaitMs,preprocessWorkerDispatchMs,frameReadyToPreprocessMs,inferenceQueueWaitMs,
                prepared.gmcWallMs,htpWallMs,decodeWallMs,p3WallMs,trackerWallMs,trackerExecutorQueueWaitMs,trackerWorkerMs,resultMappingWallMs,
            ))
            append(prepared.parallelDiagnostics).append(';')
            append("trackerRustStages=${trackerResult.nativeTimingInfo};trackerOutsideRustCoreMs=%.3f;".format(
                java.util.Locale.US, trackerOutsideRustCoreMs,
            ))
            append(htpReport).append(";decode=$decodeReport;p3=$p3Report")
            append(";detectorRequested=${prepared.detectorRequested};detectorExecuted=$detectorExecuted;decoderCandidates=${decoded?.candidatesScanned ?: 0}")
            append(";aboveFloor=${decoded?.candidatesAboveThreshold ?: 0};trackerCandidates=${decoded?.trackerCandidates?.size ?: 0};recoveryCandidates=${decoded?.recoveryCandidates?.size ?: 0}")
            append(";p3Channels=${VisDroneYolo26Profile.P3_CHANNELS};p3Descriptors=${p3Descriptors.size}")
            append(";gmcNativeReturnedPairs=${prepared.gmcValidCount};gmcOutputValidFlags=$gmcOutputValidFlags;gmcFinitePairs=$gmcFinitePairs;gmcNonZeroPairs=$gmcNonZeroPairs;gmcOutputSlots=128;gmcMotionMeanPx=%.2f".format(gmcMotionMagnitudePx))
            append(";gpuParallelFrameSequence=${prepared.frameSequenceNumber};gmcYoloDispatch=separate-host-workers;gmcGpuStages=${prepared.gmcTiming}")
            append(";gmcLkIterationMetrics=${gmcIterationDiagnostics}")
            append(";gmcConfig=${VulkanYuvPreprocessor.gmcStatus()}")
            append(";vulkanSyncValidation=${VulkanYuvPreprocessor.validationReport()}")
            append(";decodeStagesMs=%.2f".format((decoded?.scoreScanMs ?: 0.0)+(decoded?.boxMapMs ?: 0.0)+(decoded?.nmsMs ?: 0.0)))
        }
        return InferenceResult(
            detectorExecuted = detectorExecuted,
            gmcMotionMagnitudePx = gmcMotionMagnitudePx,
            yoloCandidates = yoloCandidates,
            frameTimestampNs = prepared.frameTimestampNs,
            frameSequenceNumber = prepared.frameSequenceNumber,
            inferenceStartedNs = inferenceStartedNs,
            inferenceCompletedNs = completedNs,
            detections = detections,
            sourceWidth = prepared.sourceWidth,
            sourceHeight = prepared.sourceHeight,
            diagnostics = diagnostics,
            sourceRotationDegrees = prepared.sourceRotationDegrees,
            frameReceivedNs = prepared.frameReceivedNs,
            processorSubmittedNs = prepared.processorSubmittedNs,
            preprocessWorkerStartedNs = prepared.preprocessWorkerStartedNs,
            preprocessStartedNs = prepared.preprocessStartedNs,
            preprocessCompletedNs = prepared.preprocessCompletedNs,
        )
    }
    private fun formatGmcIterationMetrics(flow: FloatArray): String {
        if (flow.size < 3600) return "enabled=false;reason=flow_buffer_too_small;size=${flow.size}"
        val iterationCounts = IntArray(4)
        val iterationSums = LongArray(4)
        val iterationMaxima = IntArray(4)
        val exitCounts = Array(4) { IntArray(6) }
        val finalDeltaMagnitudes = Array(4) { ArrayList<Float>(128) }
        var pointsWithMetrics = 0
        for (point in 0 until 128) {
            var pointHasMetrics = false
            for (level in 0 until 4) {
                val metricIndex = point * 4 + level
                val iterations = flow[2000 + metricIndex]
                val reason = flow[2512 + metricIndex]
                val finalDelta = flow[3024 + metricIndex]
                if (iterations.isFinite() && reason.isFinite()) {
                    val count = iterations.toInt().coerceIn(0, 30)
                    val rawReason = reason.toInt().coerceIn(0, 5)
                    // The native command buffer zero-fills the metrics region when LK is skipped.
                    val exitReason = if (rawReason == 0 && count < 30) 5 else rawReason
                    iterationCounts[level]++
                    iterationSums[level] += count
                    iterationMaxima[level] = maxOf(iterationMaxima[level], count)
                    exitCounts[level][exitReason]++
                    pointHasMetrics = true
                    if (finalDelta.isFinite() && finalDelta >= 0f) {
                        finalDeltaMagnitudes[level].add(finalDelta)
                    }
                }
            }
            if (pointHasMetrics) pointsWithMetrics++
        }
        fun average(level: Int): String =
            if (iterationCounts[level] == 0) "na"
            else "%.2f".format(java.util.Locale.US, iterationSums[level].toDouble() / iterationCounts[level])
        fun percentile(values: List<Float>, fraction: Double): String {
            if (values.isEmpty()) return "na"
            val sorted = values.sorted()
            val index = kotlin.math.ceil(fraction * sorted.size).toInt().coerceIn(1, sorted.size) - 1
            return "%.4f".format(java.util.Locale.US, sorted[index])
        }
        return "enabled=true;points=${pointsWithMetrics};" +
            (0..3).joinToString(";") { level ->
                val deltas = finalDeltaMagnitudes[level]
                "level${level}_samples=${iterationCounts[level]};" +
                    "level${level}_avg=${average(level)};level${level}_max=${iterationMaxima[level]};" +
                    "level${level}_exit_cap=${exitCounts[level][0]};" +
                    "level${level}_exit_delta_small=${exitCounts[level][1]};" +
                    "level${level}_exit_oscillation=${exitCounts[level][2]};" +
                    "level${level}_exit_outside=${exitCounts[level][3]};" +
                    "level${level}_exit_low_texture=${exitCounts[level][4]};" +
                    "level${level}_exit_not_run_or_invalid=${exitCounts[level][5]};" +
                    "level${level}_last_delta_p50=${percentile(deltas, 0.50)};" +
                    "level${level}_last_delta_p90=${percentile(deltas, 0.90)};" +
                    "level${level}_last_delta_max=${percentile(deltas, 1.0)}"
            }
    }

    /**
     * Reset temporal state between independent Test Lab video scenarios while
     * keeping the expensive persistent HTP session alive.
     */
    @Synchronized
    fun resetTrackingState() {
        check(initialized && !closed) { "VisDrone detector is not initialized" }
        synchronized(trackerLock) { requireNotNull(tracker).reset() }
        VulkanYuvPreprocessor.resetGmcHistory()
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        initialized = false
        cpuPostprocessExecutor.shutdown()
        check(cpuPostprocessExecutor.awaitTermination(30, TimeUnit.SECONDS)) {
            "CPU postprocess worker did not stop before tracker shutdown"
        }
        synchronized(trackerLock) {
            tracker?.close()
            tracker = null
        }
        gmcExecutor.shutdown()
        yoloPreprocessExecutor.shutdown()
        check(gmcExecutor.awaitTermination(30, TimeUnit.SECONDS)) {
            "GMC Vulkan worker did not stop before native shutdown"
        }
        check(yoloPreprocessExecutor.awaitTermination(30, TimeUnit.SECONDS)) {
            "YOLO Vulkan worker did not stop before native shutdown"
        }
        VulkanYuvPreprocessor.resetGmcHistory()
        VulkanYuvPreprocessor.shutdown()
    }
}
