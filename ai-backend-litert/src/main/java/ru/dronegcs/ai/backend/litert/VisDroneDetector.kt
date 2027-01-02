package ru.dronegcs.ai.backend.litert

import android.os.SystemClock
import android.os.Debug
import android.os.Process
import android.content.Context
import org.json.JSONObject
import ru.dronegcs.ai.core.Detection
import ru.dronegcs.ai.core.ExistingLkFlowQuality
import ru.dronegcs.ai.core.DelegatingPreparedAiFrame
import ru.dronegcs.ai.core.PipelinedDetector
import ru.dronegcs.ai.core.PreparedAiFrame
import ru.dronegcs.ai.core.InferenceResult
import ru.dronegcs.ai.core.NormalizedBox
import ru.dronegcs.ai.core.PixelFormat
import ru.dronegcs.ai.core.VideoFrame
import ru.dronegcs.ai.preprocess.SourcePixelCrop
import ru.dronegcs.ai.preprocess.VulkanYuvPreprocessor
import ru.dronegcs.ai.yolo.Yolo26nHybridProfile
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
 * YOLO26n Hybrid 10-class backend. Test Lab supplies a privately imported model
 * path; Production can use the same implementation after its later acceptance gate.
 *
 * The active frame path stays packed YUYV or CameraX YUV420 -> Vulkan CHW FP32
 * -> persistent FastRPC HTP -> YOLO decode/NMS -> sampled spatial P3 -> Rust tracker.
 * No Bitmap conversion, CPU inference, or COCO fallback is used.
 */
class Yolo26HybridDetector(
    private val modelPath: String,
    private val nativeLibraryDir: String,
    context: Context,
    private val onInitializationStage: (String) -> Unit = {},
) : PipelinedDetector {
    @Volatile private var closed = false
    private val performanceManager = AdaptivePerformanceManager(context.applicationContext)
    @Volatile private var initialized = false
    private var tracker: UltralyticsTrackerSession? = null
    private var detectionCoordinatesNormalized = false
    private val decoder = Yolo26nHybridProfile.createDecoder()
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
    private data class GmcTaskResult(val validCount: Int, val wallMs: Double, val cpuNs: Long)
    private data class YoloTaskResult(val slotToken: Long?, val cpuNs: Long, val wallNs: Long)
    private data class TrackedTaskResult(val detections: List<NativeTrackedDetection>, val cpuNs: Long)
    private data class ParallelPreprocessResult(
        val gmc: GmcTaskResult,
        val yoloCpuNs: Long,
        val yoloWallNs: Long,
        val slotToken: Long?,
        val prepareFailure: String?,
    )
    // Detection tensor is consumed only by the single inference executor.
    private val detectionOutput = FloatArray(
        Yolo26nHybridProfile.DETECTION_ATTRIBUTES * Yolo26nHybridProfile.DETECTION_CANDIDATES,
    )

    override val backendName: String =
        "YOLO26n Hybrid W8A8 / independent adaptive detector and confirmed-track cadence"

    override fun initialize() {
        check(!closed) { "YOLO26n Hybrid detector is closed" }
        check(!initialized) { "YOLO26n Hybrid detector is already initialized" }
        val model = File(modelPath)
        check(model.isFile && model.length() > 0L) {
            "YOLO26n Hybrid W8A8 model is missing: $modelPath. Import the verified W8A8 model package (.zip) from the Test Lab panel."
        }
        detectionCoordinatesNormalized = validateW8a8Manifest(model)
        onInitializationStage("YOLO26n Hybrid: validating 1024 W8A8 model and initializing two-output FastRPC HTP session")
        val report = VulkanYuvPreprocessor.initializeFastRpcReducedCopyHtpSessionWithP3(
            modelPath = model.absolutePath,
            nativeLibraryDir = nativeLibraryDir,
            inputSize = Yolo26nHybridProfile.INPUT_SIZE,
            vtcmSizeMb = -1,
        )
        check(report.startsWith("PASS | ")) {
            "YOLO26n Hybrid HTP/P3 initialization failed: $report"
        }
        try {
            tracker = UltralyticsTrackerSession(confidenceThreshold = 0.25f)
            val adpfWorkerTids = intArrayOf(
                gmcExecutor.submit<Int> { Process.myTid() }.get(),
                yoloPreprocessExecutor.submit<Int> { Process.myTid() }.get(),
                cpuPostprocessExecutor.submit<Int> { Process.myTid() }.get(),
            )
            val apmStatus = performanceManager.initialize(adpfWorkerTids)
            initialized = true
            onInitializationStage("$report; APM=$apmStatus; policy=UNIFIED_WORKLOAD_AWARE")
        } catch (error: Throwable) {
            performanceManager.close()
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
        check(manifest.optString("profile") == Yolo26nHybridProfile.W8A8_PROFILE_ID) {
            "Unexpected YOLO26n Hybrid model profile: ${manifest.optString("profile")}"
        }
        check(manifest.optString("precision") == "w8a8") {
            "The live detector accepts only the W8A8 profile"
        }
        check(manifest.optString("checkpoint_sha256") == Yolo26nHybridProfile.SOURCE_CHECKPOINT_SHA256) {
            "W8A8 model was exported from an unexpected YOLO26n Hybrid checkpoint"
        }
        val expectedModelSha = manifest.optString("model_sha256")
        check(expectedModelSha == Yolo26nHybridProfile.MODEL_SHA256 && expectedModelSha == sha256(model)) {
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
            p3Shape.getInt(1) == Yolo26nHybridProfile.P3_CHANNELS && p3Shape.getInt(2) == 128 && p3Shape.getInt(3) == 128
        ) { "YOLO26n Hybrid W8A8 P3 output must be [1,64,128,128]" }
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
        val preprocessStartedUptimeNs: Long,
        val crop: SourcePixelCrop,
        val gmcFlowRows: FloatArray,
        val gmcValidCount: Int,
        val gmcWallMs: Double,
        val gmcCpuNs: Long,
        val yoloCpuNs: Long,
        val yoloWallNs: Long,
        val gmcTiming: String,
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
        check(initialized && !closed) { "YOLO26n Hybrid detector is not initialized" }
        val preprocessStartedNs = SystemClock.elapsedRealtimeNanos()
        val preprocessStartedUptimeNs = SystemClock.uptimeNanos()
        val crop = SourcePixelCrop.fullHeightCenteredSquare(
            sourceWidth = frame.width,
            sourceHeight = frame.height,
        )
        val gmcFlow = FloatArray(400 * 5)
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
                preprocessStartedUptimeNs = preprocessStartedUptimeNs,
                crop = crop,
                gmcFlowRows = gmcFlow,
                gmcValidCount = 0,
                gmcWallMs = 0.0,
                gmcCpuNs = 0L,
                yoloCpuNs = 0L,
                yoloWallNs = 0L,
                gmcTiming = VulkanYuvPreprocessor.gmcTimingInfo(),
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
            preprocessStartedUptimeNs = preprocessStartedUptimeNs,
            crop = crop,
            gmcFlowRows = gmcFlow,
            gmcValidCount = parallel.gmc.validCount,
            gmcWallMs = parallel.gmc.wallMs,
            gmcCpuNs = parallel.gmc.cpuNs,
            yoloCpuNs = parallel.yoloCpuNs,
            yoloWallNs = parallel.yoloWallNs,
            gmcTiming = VulkanYuvPreprocessor.gmcTimingInfo(),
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
        val gmcFuture = gmcExecutor.submit<GmcTaskResult> {
            val startedNs = SystemClock.elapsedRealtimeNanos()
            val cpuStartedNs = Debug.threadCpuTimeNanos()
            val count = runGmc(frame, gmcFlow)
            val cpuEndedNs = Debug.threadCpuTimeNanos()
            GmcTaskResult(
                count,
                (SystemClock.elapsedRealtimeNanos() - startedNs) / 1_000_000.0,
                if (cpuStartedNs > 0L && cpuEndedNs >= cpuStartedNs) cpuEndedNs - cpuStartedNs else 0L,
            )
        }
        var yoloSubmissionFailure: Throwable? = null
        val yoloFuture: Future<YoloTaskResult>? = if (runNeuralInference) {
            try {
                yoloPreprocessExecutor.submit<YoloTaskResult> {
                    val wallStartedNs = SystemClock.elapsedRealtimeNanos()
                    val cpuStartedNs = Debug.threadCpuTimeNanos()
                    val token = prepareYoloTensor(frame, crop)
                    val cpuEndedNs = Debug.threadCpuTimeNanos()
                    val wallEndedNs = SystemClock.elapsedRealtimeNanos()
                    YoloTaskResult(
                        token,
                        if (cpuStartedNs > 0L && cpuEndedNs >= cpuStartedNs) cpuEndedNs - cpuStartedNs else 0L,
                        (wallEndedNs - wallStartedNs).coerceAtLeast(0L),
                    )
                }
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

        var slotToken: Long? = null
        var yoloCpuNs = 0L
        var yoloWallNs = 0L
        var prepareFailure: String? = yoloSubmissionFailure?.let {
            it.message ?: it.javaClass.simpleName
        }
        if (yoloFuture != null) {
            try {
                val yoloResult = yoloFuture.get()
                slotToken = yoloResult.slotToken
                yoloCpuNs = yoloResult.cpuNs
                yoloWallNs = yoloResult.wallNs
            } catch (error: Throwable) {
                val cause = (error as? ExecutionException)?.cause ?: error
                prepareFailure = cause.message ?: cause.javaClass.simpleName
            }
        }

        if (gmcFailure != null) {
            slotToken?.let { VulkanYuvPreprocessor.releasePreparedPreprocessSlot(it) }
            throw gmcFailure
        }
        val completedGmc = requireNotNull(gmcResult) { "GMC task completed without a result" }
        if (completedGmc.validCount < 0) {
            slotToken?.let { VulkanYuvPreprocessor.releasePreparedPreprocessSlot(it) }
            error("GPU GMC failed")
        }
        return ParallelPreprocessResult(completedGmc, yoloCpuNs, yoloWallNs, slotToken, prepareFailure)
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
                frameSequenceNumber = frame.sequenceNumber,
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
                frameSequenceNumber = frame.sequenceNumber,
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
                inputSize = Yolo26nHybridProfile.INPUT_SIZE,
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
                inputSize = Yolo26nHybridProfile.INPUT_SIZE,
                timestampNs = frame.timestampNs,
                sequenceNumber = frame.sequenceNumber,
            )
        }
    }

    override fun detectPrepared(frame: PreparedAiFrame): InferenceResult {
        check(initialized && !closed) { "YOLO26n Hybrid detector is not initialized" }
        var unwrappedFrame = frame
        while (unwrappedFrame is DelegatingPreparedAiFrame) {
            unwrappedFrame = unwrappedFrame.delegate
        }
        val prepared = unwrappedFrame as? PreparedFrame
            ?: error("Unexpected prepared frame type: ${frame::class.java.name}")
        check(prepared.frameSequenceNumber == frame.frameSequenceNumber) {
            "Prepared-frame wrapper sequence ${frame.frameSequenceNumber} does not match payload sequence ${prepared.frameSequenceNumber}"
        }
        performanceManager.includeCurrentInferenceThread()
        val inferenceStartedNs = SystemClock.elapsedRealtimeNanos()
        val inferenceCpuStartedNs = Debug.threadCpuTimeNanos()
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
                if (detectionCoordinatesNormalized) Yolo26nHybridProfile.restoreNormalizedDetectionCoordinates(output)
                val outputTensor = YoloOutputTensor(
                    shape = intArrayOf(1,Yolo26nHybridProfile.DETECTION_ATTRIBUTES,Yolo26nHybridProfile.DETECTION_CANDIDATES),
                    values = output,
                )
                Yolo26nHybridProfile.validateDetectionOutput(outputTensor)
                decoder.decodeProfiled(output = outputTensor,transform = Yolo26nHybridProfile.cropTransform())
            }.onSuccess { decodeReport = "PASS" }
                .onFailure { decodeReport = "FAIL | decode: ${it.message ?: it.javaClass.simpleName}" }
                .getOrNull()
        } else null
        val decodeWallMs = (SystemClock.elapsedRealtimeNanos() - decodeStartedNs) / 1_000_000.0
        val p3StartedNs = SystemClock.elapsedRealtimeNanos()
        val decodedCandidates = decoded?.trackerCandidates.orEmpty()
        val p3Points = Yolo26nHybridProfile.p3SamplePoints(decodedCandidates)
        var p3Report = "SKIPPED"
        val p3Descriptors = if (decodedCandidates.isEmpty()) {
            FloatArray(0)
        } else {
            val features = FloatArray(decodedCandidates.size * Yolo26nHybridProfile.DESCRIPTOR_VALUES_PER_DETECTION)
            p3Report = runCatching { VulkanYuvPreprocessor.sampleP3Features(p3Points,features) }
                .getOrElse { "FAIL | P3 sampling: ${it.message ?: it.javaClass.simpleName}" }
            if (p3Report.startsWith("PASS | ")) features else FloatArray(0)
        }
        val p3WallMs = (SystemClock.elapsedRealtimeNanos() - p3StartedNs) / 1_000_000.0
        val detectorCandidates = if (decodedCandidates.isEmpty() || p3Report.startsWith("PASS | ")) decodedCandidates else emptyList()
        val rawTrackerCandidates = detectorCandidates.map {
            it.copy(box = prepared.crop.toSource(it.box,prepared.sourceRotationDegrees))
        }
        val recoveryCandidates = decoded?.recoveryCandidates.orEmpty().map {
            it.copy(box = prepared.crop.toSource(it.box,prepared.sourceRotationDegrees))
        }
        val yoloCandidates = rawTrackerCandidates + recoveryCandidates
        // Every YOLO detection reaches Rust. Rust owns tentative/established
        // lifecycle and emits only reportable (confirmed) identities as Hits.
        // P3 descriptors stay index-aligned with the unfiltered detection list.
        val trackerCandidates = rawTrackerCandidates
        val trackerStartedNs = SystemClock.elapsedRealtimeNanos()
        val trackedTask: TrackedTaskResult = cpuPostprocessExecutor.submit(Callable {
            val cpuStartedNs = Debug.threadCpuTimeNanos()
            val result = synchronized(trackerLock) {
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
                    classGroupIds = Yolo26nHybridProfile.CANONICAL_GROUP_IDS,
                )
            }
            val cpuEndedNs = Debug.threadCpuTimeNanos()
            TrackedTaskResult(result, if (cpuStartedNs > 0L && cpuEndedNs >= cpuStartedNs) cpuEndedNs - cpuStartedNs else 0L)
        }).get()
        val tracked = trackedTask.detections
        val trackerWallMs = (SystemClock.elapsedRealtimeNanos() - trackerStartedNs) / 1_000_000.0
        val resultMappingStartedNs = SystemClock.elapsedRealtimeNanos()
        val detections = tracked.mapNotNull { hit ->
            val sourceDetection = trackerCandidates.getOrNull(hit.detectionIndex)
            val sourceClassId = hit.sourceClassId ?: hit.sourceClassHistory.lastOrNull() ?: sourceDetection?.classId
                ?: return@mapNotNull null
            val label = Yolo26nHybridProfile.CLASS_NAMES.getOrNull(sourceClassId) ?: return@mapNotNull null
            if (!hit.confidence.isFinite()) return@mapNotNull null
            val box = runCatching {
                NormalizedBox(
                    (hit.left / prepared.sourceWidth).coerceIn(0f,1f),
                    (hit.top / prepared.sourceHeight).coerceIn(0f,1f),
                    (hit.right / prepared.sourceWidth).coerceIn(0f,1f),
                    (hit.bottom / prepared.sourceHeight).coerceIn(0f,1f),
                )
            }.getOrNull() ?: return@mapNotNull null
            val lk = ExistingLkFlowQuality.measure(box, prepared.sourceWidth, prepared.sourceHeight, gmcFlow)
            Detection(classId=sourceClassId,label=label,confidence=hit.confidence,box=box,trackId=hit.trackId,
                canonicalClassId=hit.canonicalClassId,sourceClassHistory=hit.sourceClassHistory,
                lkSupport=lk.support,lkCoherence=lk.coherence)
        }
        val completedNs = SystemClock.elapsedRealtimeNanos()
        val completedUptimeNs = SystemClock.uptimeNanos()
        val inferenceCpuEndedNs = Debug.threadCpuTimeNanos()
        val inferenceCpuNs = if (inferenceCpuStartedNs > 0L && inferenceCpuEndedNs >= inferenceCpuStartedNs) {
            inferenceCpuEndedNs - inferenceCpuStartedNs
        } else 0L
        // Actual per-thread CPU execution from distinct GMC, YOLO-preprocess, tracker,
        // and inference-caller workers. Never estimate CPU as wall duration minus GPU time.
        val measuredCpuNs = prepared.gmcCpuNs + prepared.yoloCpuNs + trackedTask.cpuNs + inferenceCpuNs
        val gpuTimingForFrame = VulkanYuvPreprocessor.gpuWorkDurationForFrame(
            prepared.frameSequenceNumber,
            requireYolo = prepared.slotToken != null,
        )
        val gmcProcessingNs = ((prepared.gmcWallMs + trackerWallMs) * 1_000_000.0)
            .toLong().coerceAtLeast(0L)
        val gmcCpuNs = prepared.gmcCpuNs + trackedTask.cpuNs
        val yoloProcessingNs = prepared.yoloWallNs + ((htpWallMs + decodeWallMs + p3WallMs) * 1_000_000.0).toLong()
            .coerceAtLeast(0L)
        val yoloCpuNs = prepared.yoloCpuNs + inferenceCpuNs
        val apmReport = performanceManager.reportFrame(
            frameStartUptimeNs = prepared.preprocessStartedUptimeNs,
            frameEndUptimeNs = completedUptimeNs,
            expectedFrameSequenceNumber = prepared.frameSequenceNumber,
            frameReceivedElapsedNs = prepared.frameReceivedNs,
            frameCompletedElapsedNs = completedNs,
            measuredCpuNs = measuredCpuNs,
            gpuTimingForFrame = gpuTimingForFrame,
            gmcProcessingNs = gmcProcessingNs,
            gmcCpuNs = gmcCpuNs,
            yoloProcessingNs = yoloProcessingNs,
            yoloCpuNs = yoloCpuNs,
            yoloExecuted = prepared.slotToken != null,
        )
        val resultMappingWallMs = (completedNs-resultMappingStartedNs)/1_000_000.0
        val preprocessWallMs = (prepared.preprocessCompletedNs-prepared.preprocessStartedNs)/1_000_000.0
        val pipelineWallMs = (completedNs-prepared.preprocessStartedNs)/1_000_000.0
        val inferenceWallMs = (completedNs-inferenceStartedNs)/1_000_000.0
        val captureToResultMs = if(prepared.frameReceivedNs>0L&&completedNs>=prepared.frameReceivedNs)
            (completedNs-prepared.frameReceivedNs)/1_000_000.0 else Double.NaN
        val preprocessQueueWaitMs = if(prepared.frameReceivedNs>0L&&prepared.preprocessStartedNs>=prepared.frameReceivedNs)
            (prepared.preprocessStartedNs-prepared.frameReceivedNs)/1_000_000.0 else Double.NaN
        val inferenceQueueWaitMs = if(prepared.preprocessCompletedNs>0L&&inferenceStartedNs>=prepared.preprocessCompletedNs)
            (inferenceStartedNs-prepared.preprocessCompletedNs)/1_000_000.0 else Double.NaN
        val diagnostics = buildString {
            append(prepared.inputProbe).append(';')
            append("pipelineMs=%.2f;preprocessMs=%.2f;inferenceMs=%.2f;captureToResultMs=%.2f;preprocessQueueWaitMs=%.2f;inferenceQueueWaitMs=%.2f;gmcWallMs=%.2f;htpWallMs=%.2f;decodeWallMs=%.2f;p3WallMs=%.2f;trackerWallMs=%.2f;resultMapMs=%.2f;".format(
                pipelineWallMs,preprocessWallMs,inferenceWallMs,captureToResultMs,preprocessQueueWaitMs,inferenceQueueWaitMs,
                prepared.gmcWallMs,htpWallMs,decodeWallMs,p3WallMs,trackerWallMs,resultMappingWallMs,
            ))
            append(htpReport).append(";decode=$decodeReport;p3=$p3Report")
            append(";detectorRequested=${prepared.detectorRequested};detectorExecuted=$detectorExecuted;decoderCandidates=${decoded?.candidatesScanned ?: 0}")
            append(";aboveFloor=${decoded?.candidatesAboveThreshold ?: 0};trackerCandidates=${decoded?.trackerCandidates?.size ?: 0};recoveryCandidates=${decoded?.recoveryCandidates?.size ?: 0}")
            append(";p3Channels=${Yolo26nHybridProfile.P3_CHANNELS};p3Descriptors=${p3Descriptors.size}")
            append(";trackerVisibility=RUST_ESTABLISHED_ONLY")
            append(";gmcNativeReturnedPairs=${prepared.gmcValidCount};gmcOutputValidFlags=$gmcOutputValidFlags;gmcFinitePairs=$gmcFinitePairs;gmcNonZeroPairs=$gmcNonZeroPairs;gmcOutputSlots=128;gmcMotionMeanPx=%.2f".format(gmcMotionMagnitudePx))
            append(";gpuParallelFrameSequence=${prepared.frameSequenceNumber};gmcYoloDispatch=concurrent-workers;gmcGpuStages=${prepared.gmcTiming}")
            append(";cpuThreadNs=$measuredCpuNs;cpuThreadCoverage=GMC+YOLO_PREPROCESS+TRACKER+INFERENCE_CALLER")
            append(";apm=$apmReport")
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
        )
    }
    /**
     * Reset temporal state between independent Test Lab video scenarios while
     * keeping the expensive persistent HTP session alive.
     */
    @Synchronized
    fun resetTrackingState() {
        check(initialized && !closed) { "YOLO26n Hybrid detector is not initialized" }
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
        performanceManager.close()
        VulkanYuvPreprocessor.resetGmcHistory()
        VulkanYuvPreprocessor.shutdown()
    }
}
