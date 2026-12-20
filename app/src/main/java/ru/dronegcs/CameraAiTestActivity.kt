package ru.dronegcs

import android.Manifest
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.util.Range
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.SystemClock
import android.util.Size
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.view.Gravity
import android.view.Surface
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import ru.dronegcs.ai.backend.litert.TrackedYoloDetector
import ru.dronegcs.ai.core.Detection
import ru.dronegcs.ai.core.FramePlane
import ru.dronegcs.ai.core.LatestFrameProcessor
import ru.dronegcs.ai.core.PixelFormat
import ru.dronegcs.ai.core.VideoFrame
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.Locale
import java.util.TreeMap
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Temporary phone-camera input for validating real YOLO inference independently
 * from the HDMI/UVC path. Preview and analysis remain separate CameraX use cases.
 */
class CameraAiTestActivity : ComponentActivity() {
    private lateinit var previewView: PreviewView
    private lateinit var statusView: TextView
    private lateinit var diagnosticsPanel: LinearLayout
    private lateinit var collapseButton: Button
    private lateinit var expandDiagnosticsButton: Button
    private lateinit var detectionOverlay: DetectionOverlayView
    private var diagnosticsCollapsed = false
    private val cameraExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private var frameProcessor: LatestFrameProcessor? = null
    private var cameraProvider: ProcessCameraProvider? = null
    private var receivedFrames = 0L
    private var lastUpdateMs = 0L
    private var lastCount = 0L
    private var lastCaptureCount = 0L
    private var lastFileLogAtMs = 0L
    private val captureFrameCount = java.util.concurrent.atomic.AtomicLong(0L)
    @Volatile private var cameraTimestampSource = "UNKNOWN"
    @Volatile private var cameraDisplayRotationDegrees = 0
    @Volatile private var cameraModeDiagnostics = "Camera mode: pending"
    @Volatile private var camera2SensorDiagnostics = "Camera2 sensor: waiting for matched capture results"
    private val captureMetadataLock = Any()
    private val captureMetadataByTimestamp = TreeMap<Long, CaptureMetadata>()
    @Volatile private var matchedCaptureResults = 0L
    @Volatile private var unmatchedCaptureResults = 0L
    private val deviceDiagnostics by lazy { DeviceDiagnostics(this) }

    private data class CaptureMetadata(
        val exposureNs: Long?,
        val frameDurationNs: Long?,
        val rollingShutterSkewNs: Long?,
        val pipelineDepth: Int?,
    )

    private val permissionRequest =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) startCamera()
            else {
                AppFileLogger.log(this, "phone_camera_permission", "granted=false", "WARN")
                statusView.text = "Camera permission denied."
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppFileLogger.log(this, "phone_camera_ai_lifecycle", "state=created; model=YOLO26n-W8A8-1280")

        previewView = PreviewView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }
        statusView = TextView(this).apply {
            text = "Phone camera AI test\nLoading YOLO26n W8A8 1280 / HTP BURST diagnostic…"
            setTextColor(Color.WHITE)
            textSize = 10f
            typeface = Typeface.MONOSPACE
            includeFontPadding = false
            maxLines = 24
            setPadding(12, 8, 12, 9)
        }
        collapseButton = Button(this).apply {
            text = "Свернуть"
            textSize = 10f
            minHeight = (34 * resources.displayMetrics.density).toInt()
            setPadding(8, 0, 8, 0)
            setOnClickListener { setDiagnosticsCollapsed(!diagnosticsCollapsed) }
        }
        val copyButton = Button(this).apply {
            text = "Копировать"
            textSize = 10f
            minHeight = (34 * resources.displayMetrics.density).toInt()
            setPadding(8, 0, 8, 0)
            setOnClickListener { copyDiagnostics() }
        }
        val panelHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(6, 2, 6, 2)
            setBackgroundColor(0xE6000000.toInt())
            addView(TextView(this@CameraAiTestActivity).apply {
                text = "AI DIAGNOSTICS"
                setTextColor(Color.WHITE)
                textSize = 10f
                typeface = Typeface.DEFAULT_BOLD
                setPadding(6, 0, 6, 0)
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(copyButton)
            addView(collapseButton)
        }
        diagnosticsPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xB3000000.toInt())
            addView(panelHeader)
            addView(statusView)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL,
            ).apply {
                setMargins(8, (64 * resources.displayMetrics.density).toInt(), 8, 0)
            }
        }
        detectionOverlay = DetectionOverlayView(this)
        expandDiagnosticsButton = Button(this).apply {
            text = "DIAG"
            textSize = 10f
            minWidth = (52 * resources.displayMetrics.density).toInt()
            minHeight = (40 * resources.displayMetrics.density).toInt()
            setPadding(8, 0, 8, 0)
            visibility = View.GONE
            setOnClickListener { setDiagnosticsCollapsed(false) }
        }
        val root = FrameLayout(this).apply {
            addView(previewView)
            addView(detectionOverlay)
            addView(diagnosticsPanel)
            addView(expandDiagnosticsButton, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END,
            ).apply {
                setMargins(0, (64 * resources.displayMetrics.density).toInt(), 8, 0)
            })
        }
        setContentView(root)

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            startCamera()
        } else {
            permissionRequest.launch(Manifest.permission.CAMERA)
        }
    }

    private fun setDiagnosticsCollapsed(collapsed: Boolean) {
        diagnosticsCollapsed = collapsed
        // Hide the complete panel, including its black background and header.
        // Keep only a small floating reopen control over the video.
        diagnosticsPanel.visibility = if (collapsed) View.GONE else View.VISIBLE
        expandDiagnosticsButton.visibility = if (collapsed) View.VISIBLE else View.GONE
        collapseButton.text = "Свернуть"
    }

    private fun copyDiagnostics() {
        val text = statusView.text?.toString().orEmpty()
        if (text.isBlank()) return
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("DroneGCS camera diagnostics", text))
        Toast.makeText(this, "Диагностика скопирована", Toast.LENGTH_SHORT).show()
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun startCamera() {
        AppFileLogger.log(this, "phone_camera_start", "requested=1920x1080; model=YOLO26n-W8A8-1280")
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            try {
                val provider = providerFuture.get()
                cameraProvider = provider

                // Prefer an exact 60 FPS AE range; otherwise use the highest range Camera2 advertises.
                val backCameraInfo = provider.availableCameraInfos.firstOrNull {
                    it.lensFacing == CameraSelector.LENS_FACING_BACK
                } ?: error("Back camera is unavailable")
                val camera2Info = Camera2CameraInfo.from(backCameraInfo)
                val sensorOrientation = camera2Info.getCameraCharacteristic(
                    CameraCharacteristics.SENSOR_ORIENTATION
                ) ?: error("Camera sensor orientation is unavailable")
                val sensorTargetRotation = when (sensorOrientation) {
                    0 -> Surface.ROTATION_0
                    90 -> Surface.ROTATION_90
                    180 -> Surface.ROTATION_180
                    270 -> Surface.ROTATION_270
                    else -> error("Unsupported camera sensor orientation: $sensorOrientation")
                }
                @Suppress("DEPRECATION")
                val displayRotation = windowManager.defaultDisplay.rotation
                val displayRotationDegrees = when (displayRotation) {
                    Surface.ROTATION_0 -> 0
                    Surface.ROTATION_90 -> 90
                    Surface.ROTATION_180 -> 180
                    Surface.ROTATION_270 -> 270
                    else -> 0
                }
                cameraDisplayRotationDegrees =
                    ((sensorOrientation - displayRotationDegrees) % 360 + 360) % 360
                val timestampSource = camera2Info.getCameraCharacteristic(
                    CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE
                )
                cameraTimestampSource = when (timestampSource) {
                    CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME -> "REALTIME"
                    CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_UNKNOWN -> "UNKNOWN"
                    else -> "UNAVAILABLE"
                }
                val supportedFpsRanges = camera2Info
                    .getCameraCharacteristic(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                    .orEmpty()
                val requestedFpsRange = supportedFpsRanges
                    .firstOrNull { it.lower == 60 && it.upper == 60 }
                    ?: supportedFpsRanges.maxByOrNull { it.upper * 1000 + it.lower }
                    ?: error("Camera does not advertise an AE FPS range")

                // Prefer Full HD, but allow CameraX to select a supported lower mode.
                // Report the negotiated size and FPS rather than refusing to start.
                val fullHdSelector = ResolutionSelector.Builder()
                    .setResolutionStrategy(
                        ResolutionStrategy(Size(1920, 1080), ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER)
                    )
                    .build()

                val previewBuilder = Preview.Builder()
                    .setResolutionSelector(fullHdSelector)
                    .setTargetRotation(displayRotation)
                Camera2Interop.Extender(previewBuilder).setSessionCaptureCallback(
                    object : CameraCaptureSession.CaptureCallback() {
                        override fun onCaptureCompleted(
                            session: CameraCaptureSession,
                            request: CaptureRequest,
                            result: TotalCaptureResult,
                        ) {
                            val sensorTimestampNs = result.get(CaptureResult.SENSOR_TIMESTAMP)
                            if (sensorTimestampNs != null) {
                                val metadata = CaptureMetadata(
                                    exposureNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME),
                                    frameDurationNs = result.get(CaptureResult.SENSOR_FRAME_DURATION),
                                    rollingShutterSkewNs = result.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW),
                                    pipelineDepth = result.get(CaptureResult.REQUEST_PIPELINE_DEPTH)?.toInt(),
                                )
                                synchronized(captureMetadataLock) {
                                    captureMetadataByTimestamp[sensorTimestampNs] = metadata
                                    while (captureMetadataByTimestamp.size > 180) {
                                        captureMetadataByTimestamp.pollFirstEntry()
                                    }
                                }
                            }
                        }
                    }
                )
                requestedFpsRange.let(previewBuilder::setTargetFrameRate)
                val preview = previewBuilder.build().also {
                    it.surfaceProvider = previewView.surfaceProvider
                }
                val analysisBuilder = ImageAnalysis.Builder()
                    .setResolutionSelector(fullHdSelector)
                    // CameraX 1.5+ emits NV21-formatted YUV_420_888 planes.
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_NV21)
                    // Keep analysis in sensor-native orientation so GPU GMC and tracker
                    // share one unrotated coordinate system.
                    .setTargetRotation(sensorTargetRotation)
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                // ImageAnalysis.Builder has no target-FPS API. The Preview use case
                // requests the session frame rate; ImageAnalysis receives frames from
                // that same camera session and keeps only the latest pending frame.
                val analysis = analysisBuilder.build()

                frameProcessor = LatestFrameProcessor(
                    detector = TrackedYoloDetector(this),
                    onResult = { result ->
                        receivedFrames++
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastUpdateMs >= 500) {
                            val fps = (receivedFrames - lastCount) * 1000.0 /
                                (now - lastUpdateMs).coerceAtLeast(1)
                            lastCount = receivedFrames
                            val captureCount = captureFrameCount.get()
                            val captureFps = (captureCount - lastCaptureCount) * 1000.0 /
                                (now - lastUpdateMs).coerceAtLeast(1)
                            lastCaptureCount = captureCount
                            lastUpdateMs = now
                            val inferenceMs =
                                (result.inferenceCompletedNs - result.inferenceStartedNs) / 1_000_000.0
                            val frameAgeMs = if (cameraTimestampSource == "REALTIME")
                                (result.inferenceCompletedNs - result.frameTimestampNs).coerceAtLeast(0L) / 1_000_000.0
                            else Double.NaN
                            val cameraToAnalyzerMs = if (
                                cameraTimestampSource == "REALTIME" && result.frameReceivedNs > 0L
                            ) (result.frameReceivedNs - result.frameTimestampNs).coerceAtLeast(0L) / 1_000_000.0
                            else Double.NaN
                            val analyzerToPreprocessMs = if (
                                result.frameReceivedNs > 0L && result.preprocessStartedNs > 0L
                            ) (result.preprocessStartedNs - result.frameReceivedNs).coerceAtLeast(0L) / 1_000_000.0
                            else Double.NaN
                            val preprocessMs = if (
                                result.preprocessStartedNs > 0L && result.preprocessCompletedNs > 0L
                            ) (result.preprocessCompletedNs - result.preprocessStartedNs).coerceAtLeast(0L) / 1_000_000.0
                            else Double.NaN
                            val preprocessToInferenceMs = if (
                                result.preprocessCompletedNs > 0L
                            ) (result.inferenceStartedNs - result.preprocessCompletedNs).coerceAtLeast(0L) / 1_000_000.0
                            else Double.NaN
                            val aiWorkMs = (result.inferenceCompletedNs - result.inferenceStartedNs)
                                .coerceAtLeast(0L) / 1_000_000.0
                            val matchedMetadata = synchronized(captureMetadataLock) {
                                captureMetadataByTimestamp.remove(result.frameTimestampNs)
                            }
                            if (matchedMetadata != null) matchedCaptureResults++
                            else unmatchedCaptureResults++
                            camera2SensorDiagnostics = matchedMetadata?.let { metadata ->
                                "Camera2 matched: exposure=${metadata.exposureNs.toMillisOrNA()} | " +
                                    "frameDuration=${metadata.frameDurationNs.toMillisOrNA()} | " +
                                    "rollingShutterSkew=${metadata.rollingShutterSkewNs.toMillisOrNA()} | " +
                                    "pipelineDepth=${metadata.pipelineDepth ?: "n/a"} | " +
                                    "matches=$matchedCaptureResults misses=$unmatchedCaptureResults"
                            } ?: "Camera2 result timestamp not matched | matches=$matchedCaptureResults misses=$unmatchedCaptureResults"
                            val processorStats = frameProcessor
                            val dropped = processorStats?.replacedFrames ?: 0L
                            val submitted = processorStats?.submittedFrames ?: 0L
                            val detections = result.detections
                            if (now - lastFileLogAtMs >= 5_000L) {
                                lastFileLogAtMs = now
                                AppFileLogger.log(this@CameraAiTestActivity, "phone_camera_ai_metrics",
                                    "capture_fps=%.1f; ai_fps=%.1f; inference_ms=%.1f; preprocess_ms=%s; frame_age_ms=%s; submitted=$submitted; replaced=$dropped; detections=${detections.size}; frame=${result.sourceWidth}x${result.sourceHeight}; backend=${result.diagnostics ?: "n/a"}".format(Locale.US, captureFps, fps, aiWorkMs, preprocessMs.formatOrNA(), frameAgeMs.formatOrNA()))
                            }
                            runOnUiThread {
                                detectionOverlay.setDetections(
                                    detections = detections,
                                    sourceWidth = result.sourceWidth,
                                    sourceHeight = result.sourceHeight,
                                    rotationDegrees = cameraDisplayRotationDegrees,
                                )
                            }
                            val previewText = detections.take(5).joinToString(", ") {
                                "${it.label} ${(it.confidence * 100).toInt()}%"
                            }.ifEmpty { "none" }
                            runOnUiThread {
                                statusView.text =
                                    "Phone camera AI test\n" +
                                    "Capture: %.1f FPS | AI: %.1f FPS\n".format(captureFps, fps) +
                                    "AI submitted: $submitted | replaced: $dropped\n" +
                                    "Frame age: %.1f ms\n".format(frameAgeMs) +
                                    "Age split ms: sensor→analyzer=%s | analyzer→prep=%s | prep=%s\n".format(
                                        cameraToAnalyzerMs.formatOrNA(),
                                        analyzerToPreprocessMs.formatOrNA(),
                                        preprocessMs.formatOrNA(),
                                    ) +
                                    "Pipeline ms: prep→inference=%s | inference=%s\n".format(
                                        preprocessToInferenceMs.formatOrNA(),
                                        aiWorkMs.formatOrNA(),
                                    ) +
                                    "Camera timestamp source: $cameraTimestampSource\n" +
                                    "Frame: ${result.sourceWidth}×${result.sourceHeight}\n" +
                                    "$cameraModeDiagnostics\n" +
                                    "YOLO26n W8A8 1280 / HTP: %.1f ms\n".format(inferenceMs) +
                                    "Objects: ${detections.size}\n$previewText\n" +
                                    (result.diagnostics ?: "No backend diagnostics") + "\n" +
                                    camera2SensorDiagnostics + "\n\n" +
                                    deviceDiagnostics.snapshot()
                            }
                        }
                    },
                    onError = { error ->
                        AppFileLogger.log(this@CameraAiTestActivity, "phone_camera_ai_stopped", "error=${error.javaClass.simpleName}: ${error.message}", "ERROR")
                        runOnUiThread {
                            detectionOverlay.setDetections(emptyList(), 0, 0, 0)
                            statusView.text = "YOLO26n / HTP / Vulkan stopped: ${error.message}\nRestart the phone-camera test to reinitialize the same hardware path."
                        }
                    },
                    stopOnError = true,
                )

                analysis.setAnalyzer(cameraExecutor) { image ->
                    captureFrameCount.incrementAndGet()
                    val processor = frameProcessor
                    if (processor == null) {
                        image.close()
                    } else {
                        val frame = try {
                            CameraXVideoFrame.acquire(image)
                        } catch (error: Throwable) {
                            processor.close()
                            frameProcessor = null
                            runOnUiThread {
                                detectionOverlay.setDetections(emptyList(), 0, 0, 0)
                                AppFileLogger.log(this@CameraAiTestActivity, "phone_camera_frame_conversion_failed", "error=${error.javaClass.simpleName}: ${error.message}", "ERROR")
                            statusView.text = "Camera YUV→NV21 conversion failed: ${error.message}"
                            }
                            null
                        }
                        if (frame == null) image.close() else processor.submit(frame)
                    }
                }

                provider.unbindAll()
                lastUpdateMs = SystemClock.elapsedRealtime()
                lastCount = receivedFrames
                lastCaptureCount = captureFrameCount.get()
                provider.bindToLifecycle(
                    this,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview,
                    analysis,
                )
                val actualPreviewSize = preview.resolutionInfo?.resolution
                    ?: error("CameraX did not report the negotiated Preview resolution")
                val actualAnalysisSize = analysis.resolutionInfo?.resolution
                    ?: error("CameraX did not report the negotiated Analysis resolution")
                check(actualPreviewSize.width > 0 && actualPreviewSize.height > 0 &&
                    actualAnalysisSize.width > 0 && actualAnalysisSize.height > 0) {
                    "CameraX returned an invalid negotiated resolution"
                }
                cameraModeDiagnostics =
                    "Preview=$actualPreviewSize | Analysis=$actualAnalysisSize | AE FPS=$requestedFpsRange | displayRotation=$cameraDisplayRotationDegrees°"
                AppFileLogger.log(this@CameraAiTestActivity, "phone_camera_mode",
                    "preview=$actualPreviewSize; analysis=$actualAnalysisSize; ae_fps=$requestedFpsRange; timestamp_source=$cameraTimestampSource; rotation=$cameraDisplayRotationDegrees")
                statusView.text =
                    "Phone camera AI test\nLoading YOLO26n W8A8 1280 / HTP BURST diagnostic…\n" +
                    "Requested 1920×1080; negotiated Preview=$actualPreviewSize, Analysis=$actualAnalysisSize; AE FPS range=$requestedFpsRange."
            } catch (error: Exception) {
                AppFileLogger.log(this@CameraAiTestActivity, "phone_camera_start_failed", "error=${error.javaClass.simpleName}: ${error.message}", "ERROR")
                statusView.text = "Camera start failed: ${error.message}"
            }
        }, ContextCompat.getMainExecutor(this))
    }

    override fun onDestroy() {
        AppFileLogger.log(this, "phone_camera_ai_lifecycle", "state=destroyed; captured_frames=${captureFrameCount.get()}; ai_frames=$receivedFrames")
        cameraProvider?.unbindAll()
        frameProcessor?.close()
        frameProcessor = null
        cameraExecutor.shutdown()
        super.onDestroy()
    }

    private class CameraXVideoFrame private constructor(
        private val image: ImageProxy,
        private val buffer: ByteBuffer,
        override val width: Int,
        override val height: Int,
    ) : VideoFrame {
        private val released = AtomicBoolean(false)
        override val pixelFormat: PixelFormat = PixelFormat.NV21
        override val timestampNs: Long get() = image.imageInfo.timestamp
        override val receivedAtNs: Long = SystemClock.elapsedRealtimeNanos()
        override val rotationDegrees: Int = 0
        override val planes: List<FramePlane> = listOf(
            FramePlane(buffer = buffer, rowStride = width, pixelStride = 1)
        )

        override fun close() {
            if (released.compareAndSet(false, true)) {
                PhoneCameraNv21Pool.release(buffer)
                image.close()
            }
        }

        companion object {
            fun acquire(image: ImageProxy): CameraXVideoFrame? {
                val crop = image.cropRect
                val width = crop.width()
                val height = crop.height()
                if (width <= 0 || height <= 0 || width % 2 != 0 || height % 2 != 0 ||
                    crop.left % 2 != 0 || crop.top % 2 != 0 || image.planes.size != 3
                ) return null
                val size = width * height * 3 / 2
                val output = PhoneCameraNv21Pool.acquire(size) ?: return null
                try {
                    val yPlane = image.planes[0]
                    val vuPlane = image.planes[2]
                    require(yPlane.pixelStride == 1 && vuPlane.pixelStride == 2) {
                        "CameraX NV21 output has unexpected plane strides: Y=${yPlane.pixelStride}, VU=${vuPlane.pixelStride}"
                    }
                    val y = yPlane.buffer.duplicate()
                    val vu = vuPlane.buffer.duplicate()
                    val yBase = y.position()
                    val vuBase = vu.position()
                    val yRow = ByteArray(width)
                    val vuRow = ByteArray(width)
                    output.clear()
                    output.limit(size)

                    // CameraX documents plane[2] as the interleaved VU byte stream.
                    // Copy visible rows into one packed direct NV21 buffer; no RGB or Bitmap path.
                    for (row in 0 until height) {
                        y.position(yBase + (crop.top + row) * yPlane.rowStride + crop.left)
                        y.get(yRow)
                        output.put(yRow)
                    }
                    for (row in 0 until height / 2) {
                        vu.position(vuBase + (crop.top / 2 + row) * vuPlane.rowStride + crop.left)
                        vu.get(vuRow)
                        output.put(vuRow)
                    }
                    output.flip()
                    return CameraXVideoFrame(image, output, width, height)
                } catch (error: Throwable) {
                    PhoneCameraNv21Pool.release(output)
                    throw error
                }
            }
        }
    }
}

/** Small bounded pool: at most one in-flight frame plus two CameraX buffers. */
private object PhoneCameraNv21Pool {
    private const val MAX_BUFFERS = 3
    private val lock = Any()
    private val available = ArrayDeque<ByteBuffer>()
    private var allocated = 0

    fun acquire(size: Int): ByteBuffer? = synchronized(lock) {
        val reusable = available.firstOrNull { it.capacity() >= size }
        when {
            reusable != null -> {
                available.remove(reusable)
                reusable
            }
            allocated < MAX_BUFFERS -> {
                allocated++
                ByteBuffer.allocateDirect(size)
            }
            available.isNotEmpty() -> {
                available.removeFirst()
                ByteBuffer.allocateDirect(size)
            }
            else -> null
        }
    }

    fun release(buffer: ByteBuffer) = synchronized(lock) {
        buffer.clear()
        if (available.size < MAX_BUFFERS) available.addLast(buffer)
    }
}


/** Draws source-frame detections in the same center-cropped space as PreviewView. */
private class DetectionOverlayView(context: android.content.Context) : View(context) {
    private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.GREEN
        style = Paint.Style.STROKE
        strokeWidth = 3f * resources.displayMetrics.density
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 12f * resources.displayMetrics.density
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val labelBackgroundPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xCC00A000.toInt()
        style = Paint.Style.FILL
    }
    private var detections: List<Detection> = emptyList()
    private var sourceWidth = 0
    private var sourceHeight = 0
    private var rotationDegrees = 0

    fun setDetections(
        detections: List<Detection>,
        sourceWidth: Int,
        sourceHeight: Int,
        rotationDegrees: Int,
    ) {
        this.detections = detections
        this.sourceWidth = sourceWidth
        this.sourceHeight = sourceHeight
        this.rotationDegrees = ((rotationDegrees % 360) + 360) % 360
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (sourceWidth <= 0 || sourceHeight <= 0 || width <= 0 || height <= 0) return

        val rotated = rotationDegrees == 90 || rotationDegrees == 270
        val frameWidth = if (rotated) sourceHeight.toFloat() else sourceWidth.toFloat()
        val frameHeight = if (rotated) sourceWidth.toFloat() else sourceHeight.toFloat()
        // PreviewView.ScaleType.FILL_CENTER: scale uniformly, then crop the excess.
        val scale = maxOf(width / frameWidth, height / frameHeight)
        val offsetX = (width - frameWidth * scale) / 2f
        val offsetY = (height - frameHeight * scale) / 2f

        detections.forEach { detection ->
            val box = detection.box
            // Detector/GMC operate in the sensor's native unrotated coordinates.
            // Rotate only the overlay coordinates to match PreviewView's display transform.
            val displayBox = when (rotationDegrees) {
                90 -> floatArrayOf(1f - box.bottom, box.left, 1f - box.top, box.right)
                180 -> floatArrayOf(1f - box.right, 1f - box.bottom, 1f - box.left, 1f - box.top)
                270 -> floatArrayOf(box.top, 1f - box.right, box.bottom, 1f - box.left)
                else -> floatArrayOf(box.left, box.top, box.right, box.bottom)
            }
            val left = offsetX + displayBox[0] * frameWidth * scale
            val top = offsetY + displayBox[1] * frameHeight * scale
            val right = offsetX + displayBox[2] * frameWidth * scale
            val bottom = offsetY + displayBox[3] * frameHeight * scale
            if (right <= left || bottom <= top) return@forEach

            val rect = RectF(left, top, right, bottom)
            canvas.drawRect(rect, boxPaint)

            val label = "${detection.label} ${(detection.confidence * 100).toInt()}%"
            val textWidth = labelPaint.measureText(label)
            val textHeight = labelPaint.textSize
            val labelTop = (top - textHeight - 8f).coerceAtLeast(0f)
            canvas.drawRect(
                left,
                labelTop,
                left + textWidth + 12f,
                labelTop + textHeight + 8f,
                labelBackgroundPaint,
            )
            canvas.drawText(label, left + 6f, labelTop + textHeight + 2f, labelPaint)
        }
    }

}

private fun Long?.toMillisOrNA(): String =
    this?.let { "%.3f ms".format(Locale.US, it / 1_000_000.0) } ?: "n/a"

private fun Double.formatOrNA(): String =
    if (isNaN()) "n/a" else "%.1f".format(Locale.US, this)
