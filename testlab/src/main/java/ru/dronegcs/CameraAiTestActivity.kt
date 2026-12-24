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
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.net.Uri
import android.content.res.Configuration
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
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.widget.VideoView
import android.widget.MediaController
import androidx.fragment.app.FragmentActivity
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
import ru.dronegcs.ai.backend.litert.VisDroneDetector
import ru.dronegcs.ai.core.Detection
import ru.dronegcs.ai.core.AdaptiveCvCadenceController
import ru.dronegcs.ai.core.FramePlane
import ru.dronegcs.ai.core.SharedAiPipeline
import ru.dronegcs.ai.core.PixelFormat
import ru.dronegcs.ai.core.VideoFrame
import ru.dronegcs.testlab.VirtualVideoSource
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
class CameraAiTestActivity : UvcCaptureHostActivity() {
    private lateinit var previewView: PreviewView
    private lateinit var videoView: VideoView
    private var selectedVideoUri: Uri? = null
    @Volatile private var fileSourceActive = false
    @Volatile private var detectorReady = false
    private val videoPlaybackStarted = AtomicBoolean(false)
    private val fileSourceExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val cvCadence = AdaptiveCvCadenceController()
    private lateinit var statusView: TextView
    private lateinit var sourceStatusView: TextView
    private lateinit var diagnosticsPanel: LinearLayout
    private lateinit var collapseButton: Button
    private lateinit var expandDiagnosticsButton: Button
    private lateinit var detectionOverlay: DetectionOverlayView
    private var diagnosticsCollapsed = false
    private val cameraExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    @Volatile private var frameProcessor: SharedAiPipeline? = null
    @Volatile private var usbSourceActive = false
    private val captureSourceId: String
        get() = when {
            usbSourceActive -> "usb_uvc"
            selectedVideoUri != null -> "video_file"
            else -> "phone_camera"
        }
    private var cameraProvider: ProcessCameraProvider? = null
    private var cameraPreviewUseCase: Preview? = null
    private var cameraAnalysisUseCase: ImageAnalysis? = null
    private var cameraSensorOrientation = 0
    private var receivedFrames = 0L
    private var lastUpdateMs = 0L
    private var lastCount = 0L
    private var lastCaptureCount = 0L
    private var lastFileLogAtMs = 0L
    private val captureFrameCount = java.util.concurrent.atomic.AtomicLong(0L)
    private val acquiredFrameCount = java.util.concurrent.atomic.AtomicLong(0L)
    private val rejectedFrameCount = java.util.concurrent.atomic.AtomicLong(0L)
    private val submittedFrameCount = java.util.concurrent.atomic.AtomicLong(0L)
    @Volatile private var detectorInitializationStage = "Waiting for detector initialization"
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

    private val videoPicker =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
                replaceCaptureSource(uri)
            }
        }

    private val modelImportLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) try {
                val model = VisDroneModelStore.importModel(this, uri)
                val profile = VisDroneModelStore.profile(model)
                AppFileLogger.log(this, "visdrone_model_import", "profile=$profile; sha256=${VisDroneModelStore.sha256(model)}; bytes=${model.length()}")
                if (profile == "W8A8") {
                    val previous = frameProcessor
                    frameProcessor = null
                    val restart = { createAiProcessor() }
                    if (previous != null) previous.closeAsync { runOnUiThread(restart) } else restart()
                    Toast.makeText(this, "VisDrone W8A8 проверена и готова к HTP", Toast.LENGTH_LONG).show()
                } else {
                    Toast.makeText(this, "FP32 reference сохранена отдельно; live inference остаётся только на W8A8", Toast.LENGTH_LONG).show()
                }
            } catch (error: Throwable) {
                AppFileLogger.log(this, "visdrone_model_import_failed", error.message ?: error.javaClass.simpleName, "ERROR")
                Toast.makeText(this, "Импорт модели отклонён: ${error.message}", Toast.LENGTH_LONG).show()
            }
        }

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
        selectedVideoUri = intent.data
        val startWithUsb = intent.getBooleanExtra(UvcCaptureHostActivity.EXTRA_SOURCE_USB, false)
        usbSourceActive = startWithUsb
        cameraTimestampSource = when {
            startWithUsb -> "UVC_CALLBACK"
            selectedVideoUri != null -> "VIDEO_PTS"
            else -> "UNKNOWN"
        }
        cameraModeDiagnostics = when {
            startWithUsb -> "USB UVC · raw YUYV / GPU preprocessing"
            selectedVideoUri != null -> "Video file · MediaCodec YUV_420_888"
            else -> "Phone camera · CameraX YUV_420_888"
        }
        AppFileLogger.beginTrackHistorySession(this)
        AppFileLogger.log(this, "capture_ai_lifecycle", "state=created; source=$captureSourceId; model=VisDrone-10-class")

        previewView = PreviewView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }
        videoView = VideoView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            visibility = if (selectedVideoUri == null) View.GONE else View.VISIBLE
        }
        statusView = TextView(this).apply {
            text = "Common AI pipeline: initializing…"
            setTextColor(Color.WHITE)
            textSize = 10f
            typeface = Typeface.MONOSPACE
            includeFontPadding = false
            maxLines = 24
            setPadding(12, 8, 12, 9)
        }
        sourceStatusView = TextView(this).apply {
            text = cameraModeDiagnostics
            setTextColor(Color.LTGRAY)
            textSize = 10f
            typeface = Typeface.MONOSPACE
            includeFontPadding = false
            maxLines = 14
            setPadding(12, 4, 12, 9)
        }
        collapseButton = Button(this).apply {
            text = "Свернуть"
            textSize = 10f
            minHeight = (34 * resources.displayMetrics.density).toInt()
            setPadding(8, 0, 8, 0)
            setOnClickListener { setDiagnosticsCollapsed(!diagnosticsCollapsed) }
        }
        val sourceButton = Button(this).apply {
            text = if (startWithUsb || selectedVideoUri != null) "Камера" else "Видеофайл"
            textSize = 10f
            minHeight = (34 * resources.displayMetrics.density).toInt()
            setPadding(8, 0, 8, 0)
            setOnClickListener {
                if (startWithUsb || selectedVideoUri != null) replaceCaptureSource(null)
                else videoPicker.launch(arrayOf("video/*"))
            }
        }
        val usbButton = Button(this).apply {
            text = "USB"
            textSize = 10f
            minHeight = (34 * resources.displayMetrics.density).toInt()
            setPadding(8, 0, 8, 0)
            setOnClickListener {
                if (startWithUsb) replaceCaptureSource(null, useUsb = false)
                else replaceCaptureSource(null, useUsb = true)
            }
        }
        val modelButton = Button(this).apply {
            text = "Модель"
            textSize = 10f
            minHeight = (34 * resources.displayMetrics.density).toInt()
            setPadding(8, 0, 8, 0)
            setOnClickListener { modelImportLauncher.launch(arrayOf("*/*")) }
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
            addView(sourceButton)
            addView(usbButton)
            addView(modelButton)
            addView(copyButton)
            addView(collapseButton)
        }
        diagnosticsPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xB3000000.toInt())
            addView(panelHeader)
            val diagnosticsContent = LinearLayout(this@CameraAiTestActivity).apply {
                orientation = LinearLayout.VERTICAL
                addView(statusView)
                addView(sourceStatusView)
            }
            addView(ScrollView(this@CameraAiTestActivity).apply {
                isVerticalScrollBarEnabled = true
                addView(diagnosticsContent)
            }, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (resources.displayMetrics.heightPixels * 0.62f).toInt()
            ))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL,
            ).apply {
                setMargins(8, (64 * resources.displayMetrics.density).toInt(), 8, 0)
            }
        }
        detectionOverlay = DetectionOverlayView(this).apply {
            fitCenter = selectedVideoUri != null
            stretchToBounds = startWithUsb
        }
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
            addView(videoView)
            addView(FrameLayout(this@CameraAiTestActivity).apply { id = cameraContainerId; visibility = if (startWithUsb) View.VISIBLE else View.GONE })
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
        statusText = TextView(this).apply {
            text = "Detecting USB video device…"
            setTextColor(Color.WHITE)
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setPadding(10, 7, 10, 7)
        }
        retryButton = Button(this).apply {
            text = "Retry USB"
            textSize = 10f
            setOnClickListener { requestCameraPermission() }
        }
        statusOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xCC000000.toInt())
            setPadding(8, 6, 8, 6)
            addView(statusText)
            addView(retryButton)
            visibility = if (startWithUsb) View.VISIBLE else View.GONE
        }
        root.addView(statusOverlay, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM
        ).apply {
            setMargins(8, 0, 8, 8)
        })
        setContentView(root)

        val videoUri = selectedVideoUri
        if (startWithUsb) {
            previewView.visibility = View.GONE
            videoView.visibility = View.GONE
            detectionOverlay.visibility = View.VISIBLE
            sourceStatusView.text = "USB UVC · waiting for device permission and stream…"
            createAiProcessor()
            startUvcCapture()
        } else if (videoUri != null) {
            previewView.visibility = View.GONE
            videoView.visibility = View.VISIBLE
            startVideoFile(videoUri)
        } else if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            startCamera()
        } else {
            permissionRequest.launch(Manifest.permission.CAMERA)
        }
    }


    private fun replaceCaptureSource(uri: Uri?, useUsb: Boolean = false) {
        fileSourceActive = false
        stopUvcCapture()
        if (::videoView.isInitialized) videoView.stopPlayback()
        cameraProvider?.unbindAll()
        val processor = frameProcessor
        frameProcessor = null
        val launchReplacement = {
            val intent = Intent(this, CameraAiTestActivity::class.java)
            if (uri != null) intent.setData(uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            intent.putExtra(UvcCaptureHostActivity.EXTRA_SOURCE_USB, useUsb)
            startActivity(intent)
            finish()
        }
        if (processor != null) processor.closeAsync {
            runOnUiThread { launchReplacement() }
        } else {
            launchReplacement()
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
        val text = buildString {
            appendLine("DroneGCS capture diagnostics")
            appendLine("Source: $captureSourceId")
            appendLine(statusView.text?.toString().orEmpty())
            appendLine(sourceStatusView.text?.toString().orEmpty())
            appendLine(deviceDiagnostics.snapshot())
        }
        if (text.isBlank()) return
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("DroneGCS capture diagnostics", text))
        Toast.makeText(this, "Диагностика скопирована", Toast.LENGTH_SHORT).show()
    }


    internal override fun onUvcFrameCaptured() {
        captureFrameCount.incrementAndGet()
    }

    internal override fun onUvcSourceStopped() {
        if (!usbSourceActive || isFinishing || isDestroyed) return
        val previous = frameProcessor
        frameProcessor = null
        detectionOverlay.setDetections(emptyList(), 0, 0, 0)
        if (previous != null) {
            previous.closeAsync {
                runOnUiThread {
                    if (usbSourceActive && !isFinishing && !isDestroyed) createAiProcessor()
                }
            }
        }
    }

    internal override fun submitUvcFrame(frame: VideoFrame, arrivalTimeNs: Long): Boolean {
        val processor = frameProcessor
        if (processor == null) {
            frame.close()
            return false
        }
        return try {
            if (!processor.shouldAcceptFrame(arrivalTimeNs)) {
                rejectedFrameCount.incrementAndGet()
                frame.close()
                false
            } else {
                processor.submitAccepted(frame)
                submittedFrameCount.incrementAndGet()
                true
            }
        } catch (error: Throwable) {
            frame.close()
            AppFileLogger.log(this, "uvc_shared_pipeline_submit_failed",
                "error=${error.javaClass.simpleName}: ${error.message}", "ERROR")
            false
        }
    }

    internal override fun publishUvcSourceDiagnostics(report: String) {
        runOnUiThread {
            if (::sourceStatusView.isInitialized && usbSourceActive) sourceStatusView.text = report
        }
    }

    private fun createAiProcessor() {
        if (frameProcessor != null) return
        cvCadence.reset()
        if (!VisDroneModelStore.hasW8a8Model(this)) {
            detectorReady = false
            statusView.text = "VisDrone W8A8 package missing. Import the verified W8A8 model from this diagnostics panel; FP32 remains reference-only."
            AppFileLogger.log(this, "capture_ai_init_rejected", "source=$captureSourceId; reason=W8A8 model package missing", "WARN")
            return
        }
        val modelFile = VisDroneModelStore.modelFile(this@CameraAiTestActivity)
        frameProcessor = SharedAiPipeline(
            detector = VisDroneDetector(
                modelPath = modelFile.absolutePath,
                nativeLibraryDir = applicationInfo.nativeLibraryDir,
            ) { stage ->
                detectorInitializationStage = stage
                if (stage.startsWith("PASS |")) {
                    detectorReady = true
                    selectedVideoUri?.let { uri ->
                        runOnUiThread { if (fileSourceActive) beginVideoPlayback(uri) }
                    }
                }
                AppFileLogger.log(this@CameraAiTestActivity, "${captureSourceId}_ai_init_stage", "stage=$stage")
                runOnUiThread {
                    statusView.text = "COMMON AI PIPELINE · $captureSourceId\n$stage…\n" +
                        "$cameraModeDiagnostics\n" +
                        "Captured: ${captureFrameCount.get()} | acquired: ${acquiredFrameCount.get()} | " +
                        "submitted: ${submittedFrameCount.get()} | rejected: ${rejectedFrameCount.get()} | AI results: $receivedFrames"
                }
            },
            cadence = cvCadence,
            onResult = { result ->
                receivedFrames++
                AppFileLogger.logTrackHistoryResult(
                    this@CameraAiTestActivity,
                    captureSourceId,
                    receivedFrames,
                    result,
                )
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
                    val frameAgeMs = when (cameraTimestampSource) {
                        "REALTIME" -> (result.inferenceCompletedNs - result.frameTimestampNs).coerceAtLeast(0L) / 1_000_000.0
                        "VIDEO_PTS", "UVC_CALLBACK" -> if (result.frameReceivedNs > 0L)
                            (result.inferenceCompletedNs - result.frameReceivedNs).coerceAtLeast(0L) / 1_000_000.0
                            else Double.NaN
                        else -> Double.NaN
                    }
                    val queueWaitMs = if (result.frameReceivedNs > 0L && result.inferenceStartedNs >= result.frameReceivedNs)
                        (result.inferenceStartedNs - result.frameReceivedNs) / 1_000_000.0 else Double.NaN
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
                    if (cameraTimestampSource == "REALTIME") {
                        val matchedMetadata = synchronized(captureMetadataLock) {
                            captureMetadataByTimestamp.remove(result.frameTimestampNs)
                        }
                        if (matchedMetadata != null) matchedCaptureResults++ else unmatchedCaptureResults++
                        camera2SensorDiagnostics = matchedMetadata?.let { metadata ->
                            "Camera2 matched: exposure=${metadata.exposureNs.toMillisOrNA()} | " +
                                "frameDuration=${metadata.frameDurationNs.toMillisOrNA()} | " +
                                "rollingShutterSkew=${metadata.rollingShutterSkewNs.toMillisOrNA()} | " +
                                "pipelineDepth=${metadata.pipelineDepth ?: "n/a"} | " +
                                "matches=$matchedCaptureResults misses=$unmatchedCaptureResults"
                        } ?: "Camera2 result timestamp not matched | matches=$matchedCaptureResults misses=$unmatchedCaptureResults"
                    } else if (cameraTimestampSource == "UVC_CALLBACK") {
                        camera2SensorDiagnostics = "USB callback-arrival timestamp; UVC sensor timestamp unavailable"
                    } else {
                        camera2SensorDiagnostics = "Video PTS timestamp; Camera2 sensor metadata not applicable"
                    }
                    val processorStats = frameProcessor
                    val dropped = processorStats?.replacedFrames ?: 0L
                    val submitted = processorStats?.submittedFrames ?: 0L
                    val detections = result.detections
                    val candidateTrace = result.yoloCandidates.joinToString("|") { d ->
                        "${d.classId},${d.confidence},${d.box.left},${d.box.top},${d.box.right},${d.box.bottom}"
                    }
                    val trackTrace = detections.joinToString("|") { d ->
                        "${d.trackId ?: -1},${d.classId},${d.canonicalClassId ?: -1},${d.confidence}," +
                            "${d.box.left},${d.box.top},${d.box.right},${d.box.bottom},history=${d.sourceClassHistory.joinToString(",")}"
                    }
                    AppFileLogger.log(this@CameraAiTestActivity, "cv_frame_result",
                        "seq=$receivedFrames;source=$captureSourceId;" +
                            "pts_ns=${result.frameTimestampNs};received_ns=${result.frameReceivedNs};" +
                            "inference_start_ns=${result.inferenceStartedNs};inference_end_ns=${result.inferenceCompletedNs};" +
                            "detector_executed=${result.detectorExecuted};width=${result.sourceWidth};height=${result.sourceHeight};" +
                            "rotation=${result.sourceRotationDegrees};yolo_candidates=${result.yoloCandidates.size};tracks=${detections.size};" +
                            "capture_frames=${captureFrameCount.get()};processor_submitted=$submitted;processor_replaced=$dropped;" +
                            "acquired=${acquiredFrameCount.get()};rejected=${rejectedFrameCount.get()};" +
                            "frame_age_ms=${frameAgeMs.formatOrNA()};queue_wait_ms=${queueWaitMs.formatOrNA()};" +
                            "candidate_boxes=$candidateTrace;track_boxes=$trackTrace;backend=${result.diagnostics ?: "n/a"}")
                    if (now - lastFileLogAtMs >= 1_000L) {
                        lastFileLogAtMs = now
                        val metrics = (
                            "source_fps=%.1f; ai_fps=%.1f; inference_ms=%.1f; preprocess_ms=%s; frame_age_ms=%s; " +
                                "sensor_to_analyzer_ms=%s; analyzer_to_preprocess_ms=%s; preprocess_to_inference_ms=%s; " +
                                "submitted=$submitted; replaced=$dropped; acquired=${acquiredFrameCount.get()}; rejected=${rejectedFrameCount.get()}; " +
                                "detections=${detections.size}; frame=${result.sourceWidth}x${result.sourceHeight}; backend=${result.diagnostics ?: "n/a"}"
                            ).format(Locale.US, captureFps, fps, aiWorkMs, preprocessMs.formatOrNA(), frameAgeMs.formatOrNA(),
                                cameraToAnalyzerMs.formatOrNA(), analyzerToPreprocessMs.formatOrNA(), preprocessToInferenceMs.formatOrNA())
                        AppFileLogger.log(this@CameraAiTestActivity, "capture_ai_metrics", metrics)
                    }
                    val overlayDetections = if (detections.isNotEmpty()) detections
                        else if (result.detectorExecuted) result.yoloCandidates else emptyList()
                    runOnUiThread {
                        detectionOverlay.setDetections(
                            detections = overlayDetections,
                            sourceWidth = result.sourceWidth,
                            sourceHeight = result.sourceHeight,
                            rotationDegrees = result.sourceRotationDegrees,
                        )
                        AppFileLogger.log(this@CameraAiTestActivity, "cv_overlay_applied",
                            "seq=$receivedFrames;pts_ns=${result.frameTimestampNs};boxes=${overlayDetections.size};" +
                                "tracks=${detections.size};yolo_candidates=${result.yoloCandidates.size};" +
                                "width=${result.sourceWidth};height=${result.sourceHeight};rotation=${result.sourceRotationDegrees}")
                    }
                    val previewText = overlayDetections.take(5).joinToString(", ") {
                        "${it.label} ${(it.confidence * 100).toInt()}%"
                    }.ifEmpty { "none" }
                    runOnUiThread {
                        if (captureSourceId != "usb_uvc") {
                            sourceStatusView.text = cameraModeDiagnostics + "\n" + camera2SensorDiagnostics
                        }
                        statusView.text =
                            "COMMON AI PIPELINE · $captureSourceId\n" +
                            "Capture: %.1f FPS | AI: %.1f FPS\n".format(captureFps, fps) +
                            "AI submitted: $submitted | replaced: $dropped\n" +
                            "Frame age: %.1f ms\n".format(frameAgeMs) +
                            (if (cameraTimestampSource == "VIDEO_PTS") "Video queue: %.1f ms | decode→result: %.1f ms\n".format(queueWaitMs, frameAgeMs) else "") +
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
                            "Frame: ${result.sourceWidth}×${result.sourceHeight} | rotation=${result.sourceRotationDegrees}°\n" +
                            "$cameraModeDiagnostics\n" +
                            "VisDrone / HTP: %.1f ms\n".format(inferenceMs) +
                            "Tracks: ${detections.size} | YOLO boxes: ${result.yoloCandidates.size}\n$previewText\n" +
                            (result.diagnostics ?: "No backend diagnostics") + "\n" +
                            camera2SensorDiagnostics + "\n" +
                            "Pipeline submitted=${frameProcessor?.submittedFrames ?: 0} replaced=${frameProcessor?.replacedFrames ?: 0} " +
                            "processed=${frameProcessor?.processedFrames ?: 0} failed=${frameProcessor?.failedFrames ?: 0}\n" +
                            deviceDiagnostics.snapshot()
                    }
                }
            },
            onError = { error ->
                AppFileLogger.log(this@CameraAiTestActivity, "${captureSourceId}_ai_stopped", "error=${error.javaClass.simpleName}: ${error.message}", "ERROR")
                runOnUiThread {
                    detectionOverlay.setDetections(emptyList(), 0, 0, 0)
                    statusView.text = "Shared VisDrone / HTP / Vulkan pipeline stopped for $captureSourceId: ${error.message}\nReinitialize the capture source after correcting the reported error."
                }
            },
            stopOnError = true,
        )
    }

    private fun startVideoFile(uri: Uri) {
        usbSourceActive = false
        fileSourceActive = true
        cameraTimestampSource = "VIDEO_PTS"
        cameraModeDiagnostics = "Video file source · MediaCodec YUV_420_888"
        camera2SensorDiagnostics = "Camera2 sensor metadata: not applicable to file source"
        sourceStatusView.text = "VIDEO FILE SOURCE\nName: ${uri.lastPathSegment ?: "selected video"}\n" +
            cameraModeDiagnostics + "\n" + camera2SensorDiagnostics + "\nPTS: waiting for first decoded frame"
        statusView.text = "COMMON AI PIPELINE · video_file\nInitializing VisDrone / Vulkan / HTP before playback…"
        createAiProcessor()
        if (detectorReady) beginVideoPlayback(uri)
    }

    /** Start display and paced YUV decoding only after the persistent HTP/GPU session is ready. */
    private fun beginVideoPlayback(uri: Uri) {
        if (!fileSourceActive || !detectorReady || !videoPlaybackStarted.compareAndSet(false, true)) return
        videoView.setMediaController(MediaController(this))
        videoView.setOnPreparedListener { player ->
            player.isLooping = false
            videoView.start()
        }
        videoView.setOnCompletionListener {
            fileSourceActive = false
            AppFileLogger.log(this, "video_file_playback_complete", "source=${uri.lastPathSegment}")
        }
        videoView.setVideoURI(uri)
        AppFileLogger.log(this, "video_file_common_capture_start", "source=${uri.lastPathSegment}; display=CameraAiTestActivity; ai_processor=LatestFrameProcessor; cadence=adaptive")
        fileSourceExecutor.execute {
            try {
                VirtualVideoSource(this, uri).use { source ->
                    var firstPtsNs = -1L
                    var wallStartNs = 0L
                    var selected = 0L
                    var submitted = 0L
                    var stale = 0L
                    while (fileSourceActive && !Thread.currentThread().isInterrupted) {
                        val frame = source.nextFrameOrNull { timestampNs ->
                            frameProcessor?.shouldAcceptFrame(timestampNs) ?: false
                        } ?: break
                        selected++
                        val ptsNs = frame.timestampNs
                        if (firstPtsNs < 0L) {
                            firstPtsNs = ptsNs
                            wallStartNs = SystemClock.elapsedRealtimeNanos()
                        }
                        val dueNs = wallStartNs + (ptsNs - firstPtsNs).coerceAtLeast(0L)
                        val waitNs = dueNs - SystemClock.elapsedRealtimeNanos()
                        if (waitNs > 0L) {
                            try {
                                Thread.sleep(waitNs / 1_000_000L, (waitNs % 1_000_000L).toInt())
                            } catch (_: InterruptedException) {
                                frame.close()
                                Thread.currentThread().interrupt()
                                break
                            }
                        }
                        if (!fileSourceActive) {
                            frame.close()
                            break
                        }
                        if (dueNs + 250_000_000L < SystemClock.elapsedRealtimeNanos()) {
                            stale++
                            frame.close()
                            continue
                        }
                        captureFrameCount.incrementAndGet()
                        frameProcessor?.submitAccepted(frame) ?: frame.close()
                        submitted++
                        if (selected % 120L == 0L) {
                            runOnUiThread {
                                if (fileSourceActive) {
                                    sourceStatusView.text =
                                        "VIDEO FILE SOURCE\nName: ${uri.lastPathSegment ?: "selected video"}\n" +
                                        "$cameraModeDiagnostics\n" +
                                        "Decoder: MediaCodec YUV_420_888\n" +
                                        "PTS: ${ptsNs / 1_000_000L} ms | Playback: ${videoView.currentPosition}/${videoView.duration} ms\n" +
                                        "Decoded: ${source.decodedFrames} | selected: $selected | submitted: $submitted | stale dropped: $stale\n" +
                                        "Cadence skipped: ${source.cadenceSkippedFrames}"
                                }
                            }
                            AppFileLogger.log(this, "video_file_common_capture_progress",
                                "decoded=${source.decodedFrames}; cadence_skipped=${source.cadenceSkippedFrames}; selected=$selected; submitted=$submitted; stale_dropped=$stale; " +
                                    "processor_submitted=${frameProcessor?.submittedFrames ?: 0}; " +
                                    "replaced=${frameProcessor?.replacedFrames ?: 0}; pts_ns=$ptsNs")
                        }
                    }
                    AppFileLogger.log(this, "video_file_common_capture_complete",
                        "decoded=${source.decodedFrames}; cadence_skipped=${source.cadenceSkippedFrames}; selected=$selected; submitted=$submitted; stale_dropped=$stale; " +
                            "processed=${frameProcessor?.processedFrames ?: 0}; failed=${frameProcessor?.failedFrames ?: 0}")
                }
            } catch (error: Throwable) {
                if (fileSourceActive) {
                    AppFileLogger.log(this, "video_file_common_capture_failed",
                        "error=${error.javaClass.simpleName}: ${error.message}", "ERROR")
                    runOnUiThread { statusView.text = "Video source failed: ${error.message}" }
                }
            }
        }
    }


    @OptIn(ExperimentalCamera2Interop::class)
    private fun startCamera() {
        usbSourceActive = false
        cameraTimestampSource = "UNKNOWN"
        AppFileLogger.log(this, "phone_camera_start", "requested=1920x1080; model=VisDrone-10-class")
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
                @Suppress("DEPRECATION")
                val displayRotation = windowManager.defaultDisplay.rotation
                val displayRotationDegrees = when (displayRotation) {
                    Surface.ROTATION_0 -> 0
                    Surface.ROTATION_90 -> 90
                    Surface.ROTATION_180 -> 180
                    Surface.ROTATION_270 -> 270
                    else -> 0
                }
                cameraSensorOrientation = sensorOrientation
                cameraDisplayRotationDegrees = relativeCameraRotation(sensorOrientation, displayRotationDegrees)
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
                    // Keep native three-plane YUV_420_888 buffers; do not repack to NV21.
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
                    // Match analysis rotation to PreviewView. Vulkan rotates YUV on-GPU;
                    // GMC/tracker coordinates are mapped back to the sensor frame.
                    .setTargetRotation(displayRotation)
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                // ImageAnalysis.Builder has no target-FPS API. The Preview use case
                // requests the session frame rate; ImageAnalysis receives frames from
                // that same camera session and keeps only the latest pending frame.
                val analysis = analysisBuilder.build()
                cameraPreviewUseCase = preview
                cameraAnalysisUseCase = analysis

                createAiProcessor()

                analysis.setAnalyzer(cameraExecutor) { image ->
                    val captured = captureFrameCount.incrementAndGet()
                    val processor = frameProcessor
                    if (processor == null) {
                        image.close()
                    } else {
                        try {
                            val timestampNs = image.imageInfo.timestamp
                            if (!processor.shouldAcceptFrame(timestampNs)) {
                                rejectedFrameCount.incrementAndGet()
                                image.close()
                                return@setAnalyzer
                            }
                            val crop = image.cropRect
                            val planes = image.planes
                            val frame = CameraXVideoFrame(image)
                            acquiredFrameCount.incrementAndGet()
                            if (captured <= 3L) {
                                AppFileLogger.log(
                                    this@CameraAiTestActivity,
                                    "phone_camera_frame_geometry",
                                    "image=${image.width}x${image.height}; crop=${crop.left},${crop.top},${crop.right},${crop.bottom}; " +
                                        "planes=${planes.size}; y_pixel_stride=${planes.getOrNull(0)?.pixelStride}; " +
                                        "y_row_stride=${planes.getOrNull(0)?.rowStride}; rotation=${image.imageInfo.rotationDegrees}"
                                )
                            }
                            processor.submitAccepted(frame)
                            val submitted = submittedFrameCount.incrementAndGet()
                            if (captured % 120L == 0L) {
                                val detail = "captured=$captured; acquired=${acquiredFrameCount.get()}; " +
                                    "submitted=$submitted; rejected=${rejectedFrameCount.get()}; " +
                                    "processor_submitted=${processor.submittedFrames}; replaced=${processor.replacedFrames}; " +
                                    "ai_results=$receivedFrames; stage=$detectorInitializationStage"
                                AppFileLogger.log(this@CameraAiTestActivity, "phone_camera_frame_flow", detail)
                                runOnUiThread {
                                    if (receivedFrames == 0L) {
                                        statusView.text = "Phone camera AI test\n$detectorInitializationStage\n" +
                                            "$cameraModeDiagnostics\n" + detail.replace("; ", "\n")
                                    }
                                }
                            }
                        } catch (error: Throwable) {
                            rejectedFrameCount.incrementAndGet()
                            image.close()
                            processor.close()
                            frameProcessor = null
                            AppFileLogger.log(
                                this@CameraAiTestActivity,
                                "phone_camera_frame_acquire_failed",
                                "error=${error.javaClass.simpleName}: ${error.message}; captured=$captured; " +
                                    "acquired=${acquiredFrameCount.get()}; rejected=${rejectedFrameCount.get()}",
                                "ERROR",
                            )
                            runOnUiThread {
                                detectionOverlay.setDetections(emptyList(), 0, 0, 0)
                                statusView.text = "Camera YUV_420_888 frame acquisition failed: ${error.message}"
                            }
                        }
                    }
                }

                lastUpdateMs = SystemClock.elapsedRealtime()
                lastCount = receivedFrames
                lastCaptureCount = captureFrameCount.get()
                previewView.post {
                    try {
                        // The display may rotate while CameraX is being initialized.
                        // Read the settled rotation after PreviewView has been laid out.
                        val bindRotation = previewView.display?.rotation ?: displayRotation
                        preview.targetRotation = bindRotation
                        analysis.targetRotation = bindRotation
                        cameraDisplayRotationDegrees = relativeCameraRotation(
                            cameraSensorOrientation,
                            surfaceRotationDegrees(bindRotation),
                        )
                        bindCameraUseCases(
                            provider = provider,
                            preview = preview,
                            analysis = analysis,
                            unbindAll = true,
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
                            "Preview=$actualPreviewSize | Analysis=$actualAnalysisSize | " +
                                "viewport=${previewView.width}×${previewView.height} FILL_CENTER | " +
                                "AE FPS=$requestedFpsRange | rotation=$cameraDisplayRotationDegrees°"
                        sourceStatusView.text = cameraModeDiagnostics + "\n" + camera2SensorDiagnostics
                        AppFileLogger.log(this@CameraAiTestActivity, "phone_camera_mode",
                            "preview=$actualPreviewSize; analysis=$actualAnalysisSize; " +
                                "viewport=${previewView.width}x${previewView.height}; ae_fps=$requestedFpsRange; " +
                                "timestamp_source=$cameraTimestampSource; rotation=$cameraDisplayRotationDegrees")
                        statusView.text =
                            "COMMON AI PIPELINE · $captureSourceId\nVerified VisDrone W8A8 model missing or HTP initialization failed. Import it from this diagnostics panel.\n" +
                            "Requested 1920×1080; negotiated Preview=$actualPreviewSize, " +
                            "Analysis=$actualAnalysisSize; AE FPS range=$requestedFpsRange."
                    } catch (error: Exception) {
                        AppFileLogger.log(this@CameraAiTestActivity, "phone_camera_bind_failed",
                            "error=${error.javaClass.simpleName}: ${error.message}", "ERROR")
                        statusView.text = "Camera bind failed: ${error.message}"
                        sourceStatusView.text = cameraModeDiagnostics + "\nCamera bind failed: ${error.message}"
                    }
                }
            } catch (error: Exception) {
                AppFileLogger.log(this@CameraAiTestActivity, "phone_camera_start_failed", "error=${error.javaClass.simpleName}: ${error.message}", "ERROR")
                statusView.text = "Camera start failed: ${error.message}"
                sourceStatusView.text = cameraModeDiagnostics + "\nCamera start failed: ${error.message}"
            }
        }, ContextCompat.getMainExecutor(this))
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (selectedVideoUri != null) {
            // VideoView is backed by a SurfaceView. Re-measure it and the overlay
            // after Fold posture/orientation changes so both keep the same FIT_CENTER transform.
            videoView.post {
                videoView.requestLayout()
                videoView.invalidate()
                detectionOverlay.requestLayout()
                detectionOverlay.invalidate()
                AppFileLogger.log(this, "video_file_display_rotation",
                    "orientation=" + newConfig.orientation + "; viewport=" + videoView.width + "x" + videoView.height)
            }
            return
        }
        val provider = cameraProvider ?: return
        val preview = cameraPreviewUseCase ?: return
        val analysis = cameraAnalysisUseCase ?: return
        @Suppress("DEPRECATION")
        val rotation = previewView.display?.rotation ?: windowManager.defaultDisplay.rotation
        previewView.post {
            try {
                preview.targetRotation = rotation
                analysis.targetRotation = rotation
                bindCameraUseCases(
                    provider = provider,
                    preview = preview,
                    analysis = analysis,
                    unbindAll = false,
                )
                val rotationDegrees = surfaceRotationDegrees(rotation)
                cameraDisplayRotationDegrees = relativeCameraRotation(cameraSensorOrientation, rotationDegrees)
                cameraModeDiagnostics =
                    "Preview=${preview.resolutionInfo?.resolution} | Analysis=${analysis.resolutionInfo?.resolution} | " +
                        "viewport=${previewView.width}×${previewView.height} FILL_CENTER | rotation=$cameraDisplayRotationDegrees°"
                AppFileLogger.log(this, "phone_camera_rotation",
                    "display_rotation=$rotationDegrees; sensor_orientation=$cameraSensorOrientation; " +
                        "frame_rotation=$cameraDisplayRotationDegrees; viewport=${previewView.width}x${previewView.height}")
            } catch (error: Exception) {
                AppFileLogger.log(this, "phone_camera_rotation_failed",
                    "error=${error.javaClass.simpleName}: ${error.message}", "ERROR")
                runOnUiThread {
                    statusView.text = "Camera rotation update failed: ${error.message}"
                }
            }
        }
    }

    private fun bindCameraUseCases(
        provider: ProcessCameraProvider,
        preview: Preview,
        analysis: ImageAnalysis,
        unbindAll: Boolean,
    ) {
        // Match the previously validated independent Preview/Analysis binding.
        // A shared ViewPort can alter crop geometry and chroma alignment for the
        // direct YUV 4:2:0 GPU input path.
        if (unbindAll) provider.unbindAll() else provider.unbind(preview, analysis)
        provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
    }

    private fun surfaceRotationDegrees(rotation: Int): Int = when (rotation) {
        Surface.ROTATION_0 -> 0
        Surface.ROTATION_90 -> 90
        Surface.ROTATION_180 -> 180
        Surface.ROTATION_270 -> 270
        else -> 0
    }

    private fun relativeCameraRotation(sensorOrientation: Int, displayRotationDegrees: Int): Int =
        ((sensorOrientation - displayRotationDegrees) % 360 + 360) % 360

    override fun onDestroy() {
        val sourceAtDestroy = captureSourceId
        fileSourceActive = false
        usbSourceActive = false
        stopUvcCapture()
        if (::videoView.isInitialized) videoView.stopPlayback()
        fileSourceExecutor.shutdownNow()
        AppFileLogger.log(this, "capture_ai_lifecycle", "state=destroyed; source=$sourceAtDestroy; captured_frames=${captureFrameCount.get()}; ai_frames=$receivedFrames")
        cameraPreviewUseCase = null
        cameraAnalysisUseCase = null
        cameraProvider?.unbindAll()
        frameProcessor?.close()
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
        override val planes: List<FramePlane> = image.planes.mapIndexed { index, plane ->
            // Preserve native CameraX YUV planes and their strides, as in the
            // previously working direct ImageProxy path.
            val chromaPlane = index > 0
            val left = if (chromaPlane) crop.left / 2 else crop.left
            val top = if (chromaPlane) crop.top / 2 else crop.top
            val buffer = plane.buffer.duplicate().apply {
                position(position() + top * plane.rowStride + left * plane.pixelStride)
            }
            FramePlane(buffer, plane.rowStride, plane.pixelStride)
        }
        private val released = AtomicBoolean(false)

        init {
            require(width > 0 && height > 0 && width % 2 == 0 && height % 2 == 0) {
                "Camera YUV crop must have positive even dimensions: ${width}x${height}"
            }
            require(crop.left % 2 == 0 && crop.top % 2 == 0) {
                "Camera YUV crop origin must be chroma-aligned: left=${crop.left}, top=${crop.top}"
            }
            require(image.planes.size == 3) {
                "Expected three YUV_420_888 planes, got ${image.planes.size}"
            }
            require(image.planes[0].pixelStride == 1) {
                "Camera Y plane must have pixelStride=1; got ${image.planes[0].pixelStride}"
            }
        }

        override val pixelFormat: PixelFormat = PixelFormat.YUV_420_888
        override val timestampNs: Long get() = image.imageInfo.timestamp
        override val receivedAtNs: Long = SystemClock.elapsedRealtimeNanos()
        override val rotationDegrees: Int get() = image.imageInfo.rotationDegrees

        override fun close() {
            if (released.compareAndSet(false, true)) image.close()
        }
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
    var fitCenter: Boolean = false
    var stretchToBounds: Boolean = false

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
        // CameraX PreviewView uses FILL_CENTER; VideoView letterboxes with FIT_CENTER.
        val scale = if (fitCenter) minOf(width / frameWidth, height / frameHeight)
            else maxOf(width / frameWidth, height / frameHeight)
        val scaleX = if (stretchToBounds) width / frameWidth else scale
        val scaleY = if (stretchToBounds) height / frameHeight else scale
        val offsetX = if (stretchToBounds) 0f else (width - frameWidth * scale) / 2f
        val offsetY = if (stretchToBounds) 0f else (height - frameHeight * scale) / 2f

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
            val left = offsetX + displayBox[0] * frameWidth * scaleX
            val top = offsetY + displayBox[1] * frameHeight * scaleY
            val right = offsetX + displayBox[2] * frameWidth * scaleX
            val bottom = offsetY + displayBox[3] * frameHeight * scaleY
            if (right <= left || bottom <= top) return@forEach

            val rect = RectF(left, top, right, bottom)
            canvas.drawRect(rect, boxPaint)

            // Compact category pictogram + track ID; source class names/confidence
            // remain in diagnostics, not on the crowded live preview.
            val categoryIcon = when (detection.canonicalClassId) {
                0 -> "👤" // person (pedestrian + people)
                1 -> "🚲" // light vehicle
                2 -> "🚗" // road vehicle
                else -> "•"
            }
            val trackSuffix = detection.trackId?.let { " #$it" }.orEmpty()
            val label = categoryIcon + trackSuffix
            val textWidth = labelPaint.measureText(label)
            val textHeight = labelPaint.textSize
            val badgeLeft = left.coerceAtMost((width - textWidth - 10f).coerceAtLeast(0f))
            val badgeTop = top.coerceAtMost((height - textHeight - 6f).coerceAtLeast(0f))
            val badgeRect = RectF(
                badgeLeft,
                badgeTop,
                badgeLeft + textWidth + 10f,
                badgeTop + textHeight + 6f,
            )
            canvas.drawRoundRect(badgeRect, 5f, 5f, labelBackgroundPaint)
            canvas.drawText(label, badgeLeft + 5f, badgeTop + textHeight + 1f, labelPaint)
        }
    }

}

private fun Long?.toMillisOrNA(): String =
    this?.let { "%.3f ms".format(Locale.US, it / 1_000_000.0) } ?: "n/a"

private fun Double.formatOrNA(): String =
    if (isNaN()) "n/a" else "%.1f".format(Locale.US, this)
