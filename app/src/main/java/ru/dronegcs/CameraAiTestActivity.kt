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
import ru.dronegcs.ai.backend.litert.Yolo11nLiteRtDetector
import ru.dronegcs.ai.core.Detection
import ru.dronegcs.ai.core.FramePlane
import ru.dronegcs.ai.core.LatestFrameProcessor
import ru.dronegcs.ai.core.PixelFormat
import ru.dronegcs.ai.core.VideoFrame
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.Locale
import java.util.TreeMap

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
    private lateinit var modelSwitchButton: Button
    private lateinit var detectionOverlay: DetectionOverlayView
    private var diagnosticsCollapsed = false
    private var activeAiModel = AiModelSelection.MODEL_YOLO11
    private var modelSwitching = false
    @Volatile private var aiModelGeneration = 0
    private val cameraExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private var frameProcessor: LatestFrameProcessor? = null
    private var cameraProvider: ProcessCameraProvider? = null
    private var receivedFrames = 0L
    private var lastUpdateMs = 0L
    private var lastCount = 0L
    private var lastCaptureCount = 0L
    private val captureFrameCount = java.util.concurrent.atomic.AtomicLong(0L)
    @Volatile private var cameraTimestampSource = "UNKNOWN"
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
            else statusView.text = "Camera permission denied."
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        activeAiModel = AiModelSelection.load(this)

        previewView = PreviewView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }
        statusView = TextView(this).apply {
            text = "Phone camera AI test\\nLoading $activeAiModel COCO / LiteRT NPU-only diagnostic…"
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
        modelSwitchButton = Button(this).apply {
            text = activeAiModel
            textSize = 10f
            minHeight = (34 * resources.displayMetrics.density).toInt()
            setPadding(8, 0, 8, 0)
            isEnabled = false
            setOnClickListener { switchAiModel() }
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
            addView(modelSwitchButton)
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
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            try {
                val provider = providerFuture.get()
                cameraProvider = provider

                // Select a real Camera2-supported 60 FPS range; never invent one.
                val backCameraInfo = provider.availableCameraInfos.firstOrNull {
                    it.lensFacing == CameraSelector.LENS_FACING_BACK
                } ?: error("Back camera is unavailable")
                val camera2Info = Camera2CameraInfo.from(backCameraInfo)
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
                    .filter { it.lower == 60 && it.upper == 60 }
                    .firstOrNull()
                    ?: error("Camera does not advertise an exact 60 FPS AE range: $supportedFpsRanges")

                // Full HD is a strict requirement for the production camera profile.
                // Do not silently bind a different resolution.
                val fullHdSelector = ResolutionSelector.Builder()
                    .setResolutionStrategy(
                        ResolutionStrategy(Size(1920, 1080), ResolutionStrategy.FALLBACK_RULE_NONE)
                    )
                    .build()

                val previewBuilder = Preview.Builder()
                    .setResolutionSelector(fullHdSelector)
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
                requestedFpsRange?.let(previewBuilder::setTargetFrameRate)
                val preview = previewBuilder.build().also {
                    it.surfaceProvider = previewView.surfaceProvider
                }
                val analysisBuilder = ImageAnalysis.Builder()
                    .setResolutionSelector(fullHdSelector)
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                // ImageAnalysis.Builder has no target-FPS API. The Preview use case
                // requests the session frame rate; ImageAnalysis receives frames from
                // that same camera session and keeps only the latest pending frame.
                val analysis = analysisBuilder.build()

                val modelForRun = activeAiModel
                val generation = aiModelGeneration
                frameProcessor = LatestFrameProcessor(
                    detector = Yolo11nLiteRtDetector(
                        this,
                        inputSize = 960,
                        modelAsset = AiModelSelection.modelAsset(modelForRun),
                    ),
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
                            if (generation == aiModelGeneration) runOnUiThread {
                                detectionOverlay.setDetections(
                                    detections = detections,
                                    sourceWidth = result.sourceWidth,
                                    sourceHeight = result.sourceHeight,
                                    rotationDegrees = result.sourceRotationDegrees,
                                )
                            }
                            val previewText = detections.take(5).joinToString(", ") {
                                "${it.label} ${(it.confidence * 100).toInt()}%"
                            }.ifEmpty { "none" }
                            if (generation == aiModelGeneration) runOnUiThread {
                                statusView.text =
                                    "Phone camera AI test · $modelForRun\n" +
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
                                    "$modelForRun / LiteRT NPU-only diagnostic: %.1f ms\n".format(inferenceMs) +
                                    "Objects: ${detections.size}\n$previewText\n" +
                                    (result.diagnostics ?: "No backend diagnostics") + "\n" +
                                    camera2SensorDiagnostics + "\n\n" +
                                    deviceDiagnostics.snapshot()
                            }
                        }
                    },
                    onError = { error ->
                        if (generation == aiModelGeneration) runOnUiThread {
                            statusView.text = "$modelForRun / LiteRT error: ${error.message}"
                        }
                    },
                )

                analysis.setAnalyzer(cameraExecutor) { image ->
                    captureFrameCount.incrementAndGet()
                    val processor = frameProcessor
                    if (processor == null) image.close()
                    else processor.submit(CameraXVideoFrame(image))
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
                check(actualPreviewSize == Size(1920, 1080) && actualAnalysisSize == Size(1920, 1080)) {
                    "Strict 1080p60 profile unavailable: Preview=$actualPreviewSize, Analysis=$actualAnalysisSize, requested FPS=$requestedFpsRange"
                }
                modelSwitchButton.text = activeAiModel
                modelSwitchButton.isEnabled = true
                modelSwitching = false
                statusView.text =
                    "Phone camera AI test\nLoading $activeAiModel COCO / LiteRT NPU-only diagnostic…\n" +
                    "Requested/negotiated: Preview 1920×1080, Analysis 1920×1080; AE FPS range: $requestedFpsRange."
            } catch (error: Exception) {
                modelSwitching = false
                if (::modelSwitchButton.isInitialized) {
                    modelSwitchButton.text = activeAiModel
                    modelSwitchButton.isEnabled = true
                }
                statusView.text = "Camera start failed: ${error.message}"
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun switchAiModel() {
        if (modelSwitching || !::modelSwitchButton.isInitialized || !modelSwitchButton.isEnabled) return
        modelSwitching = true
        modelSwitchButton.isEnabled = false
        activeAiModel = if (activeAiModel == AiModelSelection.MODEL_YOLO11) {
            AiModelSelection.MODEL_YOLO26
        } else {
            AiModelSelection.MODEL_YOLO11
        }
        AiModelSelection.save(this, activeAiModel)
        aiModelGeneration++
        modelSwitchButton.text = "$activeAiModel…"
        statusView.text = "Switching to $activeAiModel · closing previous HTP session…"

        cameraProvider?.unbindAll()
        val previous = frameProcessor
        frameProcessor = null
        val restartCamera = {
            runOnUiThread {
                if (!isFinishing && !isDestroyed) startCamera()
            }
        }
        if (previous == null) restartCamera() else previous.closeAsync(restartCamera)
    }

    override fun onDestroy() {
        cameraProvider?.unbindAll()
        frameProcessor?.closeAsync()
        frameProcessor = null
        cameraExecutor.shutdown()
        super.onDestroy()
    }

    private class CameraXVideoFrame(
        private val image: ImageProxy,
    ) : VideoFrame {
        private val crop = image.cropRect
        override val width: Int = crop.width()
        override val height: Int = crop.height()
        override val pixelFormat: PixelFormat = PixelFormat.YUV_420_888
        override val timestampNs: Long get() = image.imageInfo.timestamp
        override val receivedAtNs: Long = SystemClock.elapsedRealtimeNanos()
        override val rotationDegrees: Int get() = image.imageInfo.rotationDegrees
        override val planes: List<FramePlane> = image.planes.mapIndexed { index, plane ->
            // ImageProxy planes describe the full buffer. Shift each plane view
            // to the crop origin while retaining its original row/pixel strides.
            val chromaPlane = index > 0
            val left = if (chromaPlane) crop.left / 2 else crop.left
            val top = if (chromaPlane) crop.top / 2 else crop.top
            val buffer = plane.buffer.duplicate().apply {
                position(position() + top * plane.rowStride + left * plane.pixelStride)
            }
            FramePlane(
                buffer = buffer,
                rowStride = plane.rowStride,
                pixelStride = plane.pixelStride,
            )
        }

        override fun close() = image.close()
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
            // Preprocessing now rotates the image into upright coordinates, so
            // detections are already expressed in the same orientation as PreviewView.
            val corners = arrayOf(
                box.left to box.top,
                box.right to box.top,
                box.right to box.bottom,
                box.left to box.bottom,
            )
            val left = corners.minOf { offsetX + it.first * frameWidth * scale }
            val top = corners.minOf { offsetY + it.second * frameHeight * scale }
            val right = corners.maxOf { offsetX + it.first * frameWidth * scale }
            val bottom = corners.maxOf { offsetY + it.second * frameHeight * scale }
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
