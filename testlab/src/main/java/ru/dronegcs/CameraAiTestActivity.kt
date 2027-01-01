package ru.dronegcs

import android.Manifest
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.net.Uri
import android.content.res.Configuration
import android.os.SystemClock
import android.util.Size
import android.graphics.Color
import android.graphics.ImageFormat
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.fragment.app.FragmentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.AspectRatio
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import ru.dronegcs.ai.backend.litert.VisDroneDetector
import ru.dronegcs.ai.preprocess.VulkanYuvPreprocessor
import ru.dronegcs.ai.core.Detection
import ru.dronegcs.ai.core.NormalizedBox
import ru.dronegcs.ai.preprocess.SourcePixelCrop
import ru.dronegcs.ai.core.AdaptiveCvCadenceController
import ru.dronegcs.ai.core.FramePlane
import ru.dronegcs.ai.core.LatestVideoFrameSlot
import ru.dronegcs.ai.core.SharedAiPipeline
import ru.dronegcs.ai.core.PixelFormat
import ru.dronegcs.ai.core.VideoFrame
import ru.dronegcs.ai.core.VideoFrameRouter
import ru.dronegcs.ai.core.VideoColorMetadata
import ru.dronegcs.testlab.VirtualVideoSource
import ru.dronegcs.testlab.SurfaceControlVideoOutput
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.Locale
import java.util.TreeMap
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Temporary phone-camera input for validating real YOLO inference independently
 * from the HDMI/UVC path. CameraX ImageAnalysis is the sole camera use case.
 */
class CameraAiTestActivity : UvcCaptureHostActivity() {
    companion object {
        const val EXTRA_CADENCE_COMPARISON = "ru.dronegcs.extra.CADENCE_COMPARISON"
        private const val EXTRA_CADENCE_PASS_INDEX = "ru.dronegcs.extra.CADENCE_PASS_INDEX"
        private const val EXTRA_CADENCE_SUMMARIES = "ru.dronegcs.extra.CADENCE_SUMMARIES"
        private const val EXTRA_CADENCE_PREVIEW_ONLY = "ru.dronegcs.extra.CADENCE_PREVIEW_ONLY"
        @Volatile private var pendingCadenceActivityIntent: Intent? = null
        const val MAX_VIDEO_VIEWING_DURATION_MS = VideoViewingSessionPolicy.MAX_DURATION_MS
        private const val STATE_VIDEO_VIEWING_STARTED_AT_MS = "video_viewing_started_at_elapsed_ms"
        private const val STATE_VIDEO_VIEWING_PHASE = "video_viewing_phase"
    }
    private var selectedVideoUri: Uri? = null
    @Volatile private var fileSourceActive = false
    @Volatile private var detectorReady = false
    private val videoPlaybackStarted = AtomicBoolean(false)
    private val videoViewingHandler = Handler(Looper.getMainLooper())
    private val videoViewingStopRequested = AtomicBoolean(false)
    private val filePlaybackStopRequested = AtomicBoolean(false)
    @Volatile private var videoViewingStartedAtMs = 0L
    @Volatile private var videoViewingPhase = "single_test"
    private var videoViewingTimeout: Runnable? = null
    private val fileSourceExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private var cvCadence = AdaptiveCvCadenceController()
    private var cadenceComparisonEnabled = false
    private var cadencePreviewOnly = false
    private data class CadenceComparisonConfig(
        val label: String,
        val gmcWorkgroup: Int,
        val gmcEarlyExit: Boolean,
        val displayEnabled: Boolean = true,
    )
    private val cadenceComparisonConfigs = listOf(
        CadenceComparisonConfig("ADAPTIVE_WG128_E0", 128, false),
        CadenceComparisonConfig("ADAPTIVE_WG32_E1", 32, true),
        CadenceComparisonConfig("ADAPTIVE_WG128_E0_DISPLAY_OFF", 128, false, displayEnabled = false),
    )
    private var cadenceComparisonPass = 0
    private val cadenceComparisonSummaries = mutableListOf<String>()
    private val cadenceComparisonMetricsLock = Any()
    private var cadenceComparisonResults = 0L
    private var cadenceComparisonDetectorRuns = 0L
    private var cadenceComparisonTrackObservations = 0L
    private var cadenceComparisonYoloCandidates = 0L
    private var cadenceComparisonExitedEvents = 0L
    private var cadenceComparisonLostEvents = 0L
    private var cadenceComparisonReacquiredEvents = 0L
    private var cadenceComparisonNewTrackEvents = 0L
    private var cadenceComparisonEnteredFovEvents = 0L
    private data class TrackLifetime(
        val firstSeenNs: Long,
        var lastSeenNs: Long,
        var observations: Long,
    )
    private val cadenceComparisonTracks = LinkedHashMap<Long, TrackLifetime>()
    private val cadenceComparisonInferenceMs = ArrayList<Double>()
    private val cadenceComparisonFrameAgeMs = ArrayList<Double>()
    private val cadenceComparisonTrackerIntervalsMs = ArrayList<Double>()
    private val cadenceComparisonDetectorIntervalsMs = ArrayList<Double>()
    private var cadenceComparisonLastTrackerTimestampNs = Long.MIN_VALUE
    private var cadenceComparisonLastDetectorTimestampNs = Long.MIN_VALUE
    private val displayAbSkippedFrames = java.util.concurrent.atomic.AtomicLong(0L)
    private lateinit var statusView: TextView
    private lateinit var sourceStatusView: TextView
    private lateinit var diagnosticsPanel: LinearLayout
    private lateinit var detectionOverlay: DetectionOverlayView
    private lateinit var collapseButton: Button
    private lateinit var expandDiagnosticsButton: Button
    private var diagnosticsCollapsed = false
    private val cameraExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private var frameProcessor: SharedAiPipeline? = null
    @Volatile private var uvcPipelineClosePending = false
    @Volatile private var uvcRestartPending = false
    private val displayFrameSlot = LatestVideoFrameSlot()
    private val presentationExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val presentationDrainScheduled = AtomicBoolean(false)
    private var displayFrameSubscription: AutoCloseable? = null
    private val displaySubmittedFrames = java.util.concurrent.atomic.AtomicLong(0L)
    @Volatile private var presentationLatency = PresentationLatencyWindow()
    private val displayDroppedFrames = java.util.concurrent.atomic.AtomicLong(0L)
    private val displayFailedFrames = java.util.concurrent.atomic.AtomicLong(0L)
    private val lastPresentationDiagnosticsAtMs = java.util.concurrent.atomic.AtomicLong(0L)
    private val unsupportedDisplayColorLogged = AtomicBoolean(false)
    private var aiFrameSubscription: AutoCloseable? = null
    private var videoSurfaceView: SurfaceView? = null
    @Volatile private var bufferVideoOutput: SurfaceControlVideoOutput? = null
    @Volatile private var activePresentationSurface: Surface? = null
    @Volatile private var activePresentationWidth = 0
    @Volatile private var activePresentationHeight = 0
    private var pendingSourceStart: (() -> Unit)? = null
    private val videoSurfaceCallback = object : SurfaceHolder.Callback {
        override fun surfaceCreated(holder: SurfaceHolder) {
            activePresentationSurface = holder.surface
        }

        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            if (width <= 0 || height <= 0) return
            val surface = holder.surface
            activePresentationSurface = surface
            activePresentationWidth = width
            activePresentationHeight = height
            val configuredViewport = cameraConfiguredViewportSize
            if (configuredViewport != null && configuredViewport != Size(width, height) &&
                cameraProvider != null && selectedVideoUri == null
            ) {
                AppFileLogger.log(this@CameraAiTestActivity, "phone_camera_adaptive_reconfigure",
                    "reason=surface_viewport_changed; previous=$configuredViewport; current=${width}x${height}; action=restart_camera_session")
                // Recreate ImageAnalysis only after the new Surface has its final
                // pixel extent; CameraX will then select the matching advertised YUV mode.
                videoSurfaceView?.post {
                    if (!isFinishing && !isDestroyed && selectedVideoUri == null && cameraProvider != null) {
                        replaceCaptureSource(null, useUsb = false)
                    }
                }
            }
            @Suppress("DEPRECATION")
            val displayRotation = videoSurfaceView?.display?.rotation ?: windowManager.defaultDisplay.rotation
            landscapeVideoTargetRotationDegrees = resolveLandscapeVideoTargetRotationDegrees(
                surfaceRotationDegrees(displayRotation), landscapeVideoTargetRotationDegrees,
            )
            if (::detectionOverlay.isInitialized) {
                detectionOverlay.setPresentationGeometry(null)
                detectionOverlay.postInvalidate()
            }
            AppFileLogger.log(this@CameraAiTestActivity, "buffer_video_viewport",
                "event=surface_changed; viewport=${width}x${height}; aspect=${"%.4f".format(Locale.US, width.toDouble() / height)}; " +
                    "configuration_orientation=${resources.configuration.orientation}; fit=CENTER_CROP")
            val renderer = runCatching {
                SurfaceControlVideoOutput(videoSurfaceView ?: error("Video SurfaceView is unavailable"))
            }.onFailure { error ->
                AppFileLogger.log(this@CameraAiTestActivity, "buffer_surface_attach",
                    "FAIL | ${error.javaClass.simpleName}:${error.message}", "ERROR")
            }.getOrNull()
            bufferVideoOutput?.close()
            bufferVideoOutput = renderer
            AppFileLogger.log(this@CameraAiTestActivity, "buffer_surface_attach",
                if (renderer != null) "READY | backend=SurfaceControl;format=RGBA_8888;source=shared_video_router"
                else "FAIL | renderer_unavailable;gpu_fallback=disabled", if (renderer != null) "INFO" else "ERROR")
            startPendingCaptureSource()
        }

        override fun surfaceDestroyed(holder: SurfaceHolder) {
            AppFileLogger.log(this@CameraAiTestActivity, "video_surface_lifecycle",
                "event=surfaceDestroyed; source=" + activeSourceId() +
                    "; file_source_active=" + fileSourceActive +
                    "; finishing=" + isFinishing +
                    "; changing_configurations=" + isChangingConfigurations +
                    "; captured_frames=" + captureFrameCount.get() +
                    "; display_presented=" + displaySubmittedFrames.get() +
                    "; display_dropped=" + displayDroppedFrames.get())
            activePresentationSurface = null
            activePresentationWidth = 0
            activePresentationHeight = 0
            bufferVideoOutput?.close()
            bufferVideoOutput = null
            AppFileLogger.log(this@CameraAiTestActivity, "buffer_surface_detach", "surfaceDestroyed")
        }
    }
    private fun startPendingCaptureSource() {
        val start = pendingSourceStart ?: return
        pendingSourceStart = null
        start()
    }

    private var cameraProvider: ProcessCameraProvider? = null
    private var cameraAnalysisUseCase: ImageAnalysis? = null
    @Volatile private var cameraConfiguredViewportSize: Size? = null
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
    @Volatile private var landscapeVideoTargetRotationDegrees = 0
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
        // This Activity is the video-viewing mode for CameraX, UVC and files.
        // Lock the device display to either landscape direction; do not let a
        // portrait sensor reading rotate the phone while video is on screen.
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        AppFileLogger.log(this, "video_activity_orientation",
            "requested=${ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE}; policy=SENSOR_LANDSCAPE; sources=camerax,uvc,file")
        selectedVideoUri = intent.data
        cadenceComparisonEnabled = intent.getBooleanExtra(EXTRA_CADENCE_COMPARISON, false) && selectedVideoUri != null
        cadencePreviewOnly = intent.getBooleanExtra(EXTRA_CADENCE_PREVIEW_ONLY, false) && selectedVideoUri != null
        cadenceComparisonPass = intent.getIntExtra(EXTRA_CADENCE_PASS_INDEX, 0).coerceIn(0, cadenceComparisonConfigs.lastIndex)
        cadenceComparisonSummaries.clear()
        cadenceComparisonSummaries.addAll(intent.getStringArrayListExtra(EXTRA_CADENCE_SUMMARIES).orEmpty())
        val restoredViewingStartedAtMs = savedInstanceState?.getLong(STATE_VIDEO_VIEWING_STARTED_AT_MS) ?: 0L
        val restoredViewingPhase = savedInstanceState?.getString(STATE_VIDEO_VIEWING_PHASE) ?: "single_test"
        if (restoredViewingStartedAtMs > 0L || !cadenceComparisonEnabled) {
            startVideoViewingLimit(restoredViewingStartedAtMs, restoredViewingPhase)
        }
        val startWithUsb = intent.getBooleanExtra(UvcCaptureHostActivity.EXTRA_SOURCE_USB, false)
        AppFileLogger.beginTrackHistorySession(this)
        // Request before SurfaceView callbacks can lazily create VkInstance; keep the request in this session archive.
        val validationRequest = VulkanYuvPreprocessor.requestSynchronizationValidation()
        AppFileLogger.log(this,"vulkan_sync_validation_request",validationRequest,
            if(validationRequest.startsWith("REQUESTED |") || validationRequest.contains("ACTIVE_SYNC")) "INFO" else "WARN")
        AppFileLogger.log(this, "capture_ai_lifecycle", "state=created; source=${if (startWithUsb) "usb_uvc" else if (selectedVideoUri == null) "phone_camera" else "video_file"}; model=VisDrone-10-class")

        // One SurfaceView hosts the SurfaceControl child layer; AI keeps its independent cadence.
        statusView = TextView(this).apply {
            text = "Phone camera AI test\nImport the verified VisDrone model from the Test Lab home screen…"
            setTextColor(Color.WHITE)
            textSize = 10f
            typeface = Typeface.MONOSPACE
            includeFontPadding = false
            maxLines = 24
            setPadding(12, 8, 12, 9)
        }
        sourceStatusView = TextView(this).apply {
            text = "Source diagnostics: waiting"
            setTextColor(Color.WHITE)
            textSize = 10f
            typeface = Typeface.MONOSPACE
            includeFontPadding = false
            setPadding(12, 4, 12, 8)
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
            addView(android.widget.ScrollView(this@CameraAiTestActivity).apply {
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
        expandDiagnosticsButton = Button(this).apply {
            text = "DIAG"
            textSize = 10f
            minWidth = (52 * resources.displayMetrics.density).toInt()
            minHeight = (40 * resources.displayMetrics.density).toInt()
            setPadding(8, 0, 8, 0)
            visibility = View.GONE
            setOnClickListener { setDiagnosticsCollapsed(false) }
        }
        val surfaceView = SurfaceView(this).also { view ->
            view.holder.addCallback(videoSurfaceCallback)
            view.layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        videoSurfaceView = surfaceView
        detectionOverlay = DetectionOverlayView(this)
        val root = FrameLayout(this).apply {
            if (selectedVideoUri != null) setBackgroundColor(Color.BLACK)
            addView(surfaceView, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ))
            addView(FrameLayout(this@CameraAiTestActivity).apply { id = cameraContainerId; visibility = if (startWithUsb) View.VISIBLE else View.GONE })
            // Keep the tap-selection overlay above the UVC fragment's container as well as the video SurfaceView.
            addView(detectionOverlay, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ))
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
        val videoUri = selectedVideoUri
        pendingSourceStart = {
            if (startWithUsb) {
                cameraTimestampSource = "UVC_CALLBACK"
                cameraModeDiagnostics = "USB UVC · shared frame router · BUFFER/SurfaceControl"
                createAiProcessor()
                startUvcCapture()
            } else if (videoUri != null) {
                startVideoFile(videoUri)
            } else if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
            ) {
                startCamera()
            } else {
                permissionRequest.launch(Manifest.permission.CAMERA)
            }
        }
        // Keep the Activity-owned diagnostics panel common to CameraX, file and UVC.

        setContentView(root)

        if (isDisplayEnabledForCurrentPass()) {
            displayFrameSubscription = sharedVideoFrameRouter.subscribe { frame -> offerDisplayFrame(frame) }
        } else {
            AppFileLogger.log(this, "surfacecontrol_display_submit",
                "disabled=true;reason=cadence_comparison_pass_5;display_subscription=not_created;SurfaceControl_submit=not_called")
        }
    }

    private fun isDisplayEnabledForCurrentPass(): Boolean =
        !cadenceComparisonEnabled || cadencePreviewOnly ||
            cadenceComparisonConfigs.getOrNull(cadenceComparisonPass)?.displayEnabled != false

    /** Reattaches the current Surface after an SurfaceControl buffer submission error. */
    /** Recreates the Test Lab SurfaceControl child layer after a buffer-output failure. */
    private fun restoreSurfaceControlOutput(): String {
        val surface = activePresentationSurface
            ?: return "NOT_READY | No active SurfaceView surface"
        val view = videoSurfaceView
            ?: return "NOT_READY | Video SurfaceView is unavailable"
        if (!surface.isValid || activePresentationWidth <= 0 || activePresentationHeight <= 0 ||
            !view.isAttachedToWindow
        ) {
            return "NOT_READY | SurfaceView is not ready for SurfaceControl output"
        }
        runCatching { bufferVideoOutput?.close() }
        bufferVideoOutput = null
        val renderer = runCatching { SurfaceControlVideoOutput(view) }
            .getOrElse { return "FAIL | ${it.javaClass.simpleName}:${it.message}" }
        bufferVideoOutput = renderer
        return "READY | backend=SurfaceControl;format=RGBA_8888;recreated=yes"
    }

    /** Uses source-provided rotation metadata; never infer orientation from aspect ratio. */
    /** Receives a display lease forwarded by the UVC fragment's source router. */
    internal override fun onUvcFrameCaptured() { captureFrameCount.incrementAndGet() }
    internal override fun onUvcSourceStarted() {
        if (cameraTimestampSource != "UVC_CALLBACK" || frameProcessor != null) return
        if (uvcPipelineClosePending) {
            uvcRestartPending = true
        } else {
            createAiProcessor()
        }
    }

    internal override fun onUvcSourceStopped() {
        if (cameraTimestampSource != "UVC_CALLBACK") return
        val processor = frameProcessor ?: return
        frameProcessor = null
        aiFrameSubscription?.close()
        aiFrameSubscription = null
        detectorReady = false
        uvcRestartPending = false
        detectionOverlay.clearSelection("uvc_source_stopped")
        detectionOverlay.setDetections(emptyList(), 0, 0)
        uvcPipelineClosePending = true
        processor.closeAsync {
            runOnUiThread {
                uvcPipelineClosePending = false
                if (uvcRestartPending && cameraTimestampSource == "UVC_CALLBACK" &&
                    !isFinishing && !isDestroyed
                ) {
                    uvcRestartPending = false
                    createAiProcessor()
                }
            }
        }
    }


    internal override fun onUvcDiagnosticsSnapshot(report: String) {
        runOnUiThread { if (::sourceStatusView.isInitialized) sourceStatusView.text = report }
    }

    internal fun offerExternalDisplayFrame(frame: VideoFrame) = offerDisplayFrame(frame)

    private fun offerDisplayFrame(frame: VideoFrame) {
        if (displayFrameSlot.offer(frame)) schedulePresentationDrain()
    }

    private fun schedulePresentationDrain() {
        if (!presentationDrainScheduled.compareAndSet(false, true)) return
        try {
            presentationExecutor.execute {
                try {
                    while (true) {
                        val frame = displayFrameSlot.takeLatest() ?: break
                        try {
                            val presentStartedNs = SystemClock.elapsedRealtimeNanos()
                            val planes = frame.planes
                            val presentationRotation = presentationRotationDegrees(frame.rotationDegrees)
                            // The SDR display shader accepts only BT.601/BT.709.
                            // Preserve original source color metadata for AI, but do not
                            // discard an otherwise valid UVC frame when its descriptor
                            // advertises an unsupported/unspecified matrix.
                            val presentationColorStandard = resolveSdrPresentationColorStandard(
                                frame.colorStandard, frame.width, frame.height,
                            )
                            if (presentationColorStandard != frame.colorStandard &&
                                unsupportedDisplayColorLogged.compareAndSet(false, true)
                            ) {
                                AppFileLogger.log(this@CameraAiTestActivity, "video_display_color_fallback",
                                    "source_standard=${frame.colorStandard}; presentation_standard=$presentationColorStandard; " +
                                        "frame=${frame.width}x${frame.height}; metadata_source=${frame.colorMetadataSource}; " +
                                        "policy=BT709_for_HD_BT601_for_SD; ai_metadata_unchanged", "WARN")
                            }
                            val report = bufferVideoOutput?.submitFrame(
                                frame, presentationRotation, presentationColorStandard,
                            ) ?: "FAIL | buffer_output_unavailable;gpu_fallback=disabled"
                            val presentCompletedNs = SystemClock.elapsedRealtimeNanos()
                            when {

                                report.startsWith("DISPLAY_SUBMITTED") -> {
                                    displaySubmittedFrames.incrementAndGet()
                                    presentationLatency.record(
                                        frame.sequenceNumber,
                                        frame.timestampNs,
                                        frame.receivedAtNs,
                                        presentStartedNs,
                                        presentCompletedNs,
                                    )
                                }
                                report.startsWith("RECREATE_REQUIRED") -> {
                                    displayDroppedFrames.incrementAndGet()
                                    val recovery = runCatching { restoreSurfaceControlOutput() }
                                        .getOrElse { "FAIL | ${it.javaClass.simpleName}: ${it.message}" }
                                    AppFileLogger.log(this@CameraAiTestActivity,"surfacecontrol_output_recovery",
                                        "trigger=$report; result=$recovery",
                                        if (recovery.startsWith("READY")) "WARN" else "ERROR")
                                }
                                report.startsWith("NOT_READY") -> {
                                    val dropped = displayDroppedFrames.incrementAndGet()
                                    // A source may start after an unsuccessful first Surface attach.
                                    // Retry binding the live Android Surface instead of silently
                                    // dropping every subsequent UVC/CameraX/file display frame.
                                    val recovery = runCatching { restoreSurfaceControlOutput() }
                                        .getOrElse { "FAIL | ${it.javaClass.simpleName}: ${it.message}" }
                                    if (dropped == 1L || dropped % 60L == 0L) {
                                        AppFileLogger.log(this@CameraAiTestActivity,"surfacecontrol_output_not_ready_retry",
                                            "frame=${frame.width}x${frame.height}; trigger=$report; surfacecontrol_recreate=$recovery",
                                            if (recovery.startsWith("READY")) "WARN" else "ERROR")
                                    }
                                }
                                report.startsWith("DROPPED") ->
                                    displayDroppedFrames.incrementAndGet()
                                else -> {
                                    val failures = displayFailedFrames.incrementAndGet()
                                    if (failures == 1L || failures % 120L == 0L) {
                                        AppFileLogger.log(this@CameraAiTestActivity,"surfacecontrol_display_submit",report,"ERROR")
                                    }
                                }
                            }
                            if (report.startsWith("DISPLAY_SUBMITTED")) {
                                val geometry = parsePresentationViewportGeometry(report, frame.width, frame.height)
                                runOnUiThread {
                                    if (::detectionOverlay.isInitialized) {
                                        detectionOverlay.setPresentationGeometry(geometry)
                                    }
                                }
                            }
                            publishPresentationDiagnostics(frame, presentationRotation, report)
                            val total = displaySubmittedFrames.get() + displayDroppedFrames.get() + displayFailedFrames.get() + displayAbSkippedFrames.get()
                            if (total == 1L || total % 120L == 0L) {
                                AppFileLogger.log(this@CameraAiTestActivity,"buffer_video_flow",
                                    "presented=${displaySubmittedFrames.get()}; dropped=${displayDroppedFrames.get()}; failed=${displayFailedFrames.get()}; ab_skipped=${displayAbSkippedFrames.get()}; pending=${displayFrameSlot.hasPending}; offered=${displayFrameSlot.offeredFrames.get()}; taken=${displayFrameSlot.takenFrames.get()}; replaced=${displayFrameSlot.replacedFrames.get()}; format=${frame.pixelFormat}; source_rotation=${frame.rotationDegrees}; presentation_rotation=$presentationRotation; source_color_standard=${frame.colorStandard}; presentation_color_standard=$presentationColorStandard; color_metadata=${frame.colorMetadataSource}; frame=${frame.width}x${frame.height}; native_geometry=$report")
                            }
                        } catch (error: Throwable) {
                            displayFailedFrames.incrementAndGet()
                            AppFileLogger.log(this@CameraAiTestActivity,"surfacecontrol_display_submit_exception",
                                "${error.javaClass.simpleName}: ${error.message}","ERROR")
                        } finally {
                            frame.close()
                        }
                    }
                } finally {
                    presentationDrainScheduled.set(false)
                    if (displayFrameSlot.hasPending) schedulePresentationDrain()
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            presentationDrainScheduled.set(false)
            displayFrameSlot.close()
        }
    }

    private fun parsePresentationViewportGeometry(
        nativeReport: String,
        sourceWidth: Int,
        sourceHeight: Int,
    ): PresentationViewportGeometry? {
        fun field(name: String): String? =
            Regex("(?:^|[;|])\\s*" + Regex.escape(name) + "=([^;]+)").find(nativeReport)?.groupValues?.get(1)
        fun dimensions(name: String): Pair<Int, Int>? {
            val parts = field(name)?.split('x') ?: return null
            if (parts.size != 2) return null
            val width = parts[0].toIntOrNull() ?: return null
            val height = parts[1].toIntOrNull() ?: return null
            return if (width > 0 && height > 0) width to height else null
        }
        fun pair(name: String): Pair<Float, Float>? {
            val parts = field(name)?.split(',') ?: return null
            if (parts.size != 2) return null
            val x = parts[0].toFloatOrNull() ?: return null
            val y = parts[1].toFloatOrNull() ?: return null
            return if (x.isFinite() && y.isFinite()) x to y else null
        }
        fun floatDimensions(name: String): Pair<Float, Float>? {
            val parts = field(name)?.split('x') ?: return null
            if (parts.size != 2) return null
            val width = parts[0].toFloatOrNull() ?: return null
            val height = parts[1].toFloatOrNull() ?: return null
            return if (width.isFinite() && height.isFinite() && width > 0f && height > 0f)
                width to height else null
        }
        val source = dimensions("source") ?: return null
        if (source.first != sourceWidth || source.second != sourceHeight) return null
        val surfaceView = dimensions("surfaceView") ?: return null
        val viewport = floatDimensions("viewport") ?: return null
        val origin = pair("viewport_origin") ?: return null
        val rotation = field("composed_display_rotation")?.toIntOrNull() ?: return null
        if (rotation !in setOf(0, 90, 180, 270) || field("fit") != "CENTER_CROP") return null
        return PresentationViewportGeometry(
            sourceWidth = sourceWidth,
            sourceHeight = sourceHeight,
            composedRotationDegrees = rotation,
            surfaceViewWidth = surfaceView.first,
            surfaceViewHeight = surfaceView.second,
            viewportX = origin.first,
            viewportY = origin.second,
            viewportWidth = viewport.first,
            viewportHeight = viewport.second,
        )
    }

    /** Publishes shared SurfaceControl presentation diagnostics for all routed sources. */
    private fun publishPresentationDiagnostics(frame: VideoFrame, rotation: Int, nativeReport: String) {
        val now = SystemClock.elapsedRealtime()
        val previous = lastPresentationDiagnosticsAtMs.get()
        if (previous != 0L && now - previous < 1_000L) return
        if (!lastPresentationDiagnosticsAtMs.compareAndSet(previous, now)) return

        val report = buildString {
            append("BUFFER source: ").append(cameraTimestampSource)
            append(" · ").append(frame.pixelFormat)
            append("\nFrame: ").append(frame.width).append('×').append(frame.height)
            append(" · source rotation=").append(frame.rotationDegrees).append("°")
            append(" · presentation rotation=").append(rotation).append("°")
            append("\nPresented=").append(displaySubmittedFrames.get())
            append(" · dropped=").append(displayDroppedFrames.get())
            append(" · failed=").append(displayFailedFrames.get())
            append("\nNative: ").append(nativeReport)
        }
        runOnUiThread {
            if (::sourceStatusView.isInitialized && !isFinishing && !isDestroyed) {
                sourceStatusView.text = report
            }
        }
    }

    private fun replaceCaptureSource(uri: Uri?, useUsb: Boolean = false) {
        if (::detectionOverlay.isInitialized) detectionOverlay.clearSelection("source_switch")
        cameraTimestampSource = "SOURCE_SWITCHING"
        uvcRestartPending = false
        fileSourceActive = false
        stopUvcCapture()
        cameraProvider?.unbindAll()
        val processor = frameProcessor
        frameProcessor = null
        aiFrameSubscription?.close()
        aiFrameSubscription = null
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
        val text = statusView.text?.toString().orEmpty() + "\n\n" + sourceStatusView.text?.toString().orEmpty()
        if (text.isBlank()) return
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("DroneGCS camera diagnostics", text))
        Toast.makeText(this, "Диагностика скопирована", Toast.LENGTH_SHORT).show()
    }


    private fun activeSourceId(): String = when (cameraTimestampSource) {
        "UVC_CALLBACK" -> "usb_uvc"
        "VIDEO_PTS" -> "video_file"
        else -> "phone_camera"
    }

    private fun activeSourceLabel(): String = when (cameraTimestampSource) {
        "UVC_CALLBACK" -> "USB UVC AI test"
        "VIDEO_PTS" -> "Video file AI test"
        else -> "Phone camera AI test"
    }

    private fun createAiProcessor() {
        if (frameProcessor != null) return
        cvCadence.reset()
        val modelFile = VisDroneModelStore.modelFile(this@CameraAiTestActivity)
        if (!VisDroneModelStore.hasW8a8Model(this@CameraAiTestActivity)) {
            detectorReady = false
            statusView.text = "Verified VisDrone W8A8 model is missing. Import the model from Test Lab before enabling AI."
            AppFileLogger.log(this@CameraAiTestActivity, "ai_start_rejected", "source=$cameraTimestampSource; reason=verified W8A8 model missing", "WARN")
            return
        }
        val pipeline = SharedAiPipeline(
            detector = VisDroneDetector(
                modelPath = modelFile.absolutePath,
                nativeLibraryDir = applicationInfo.nativeLibraryDir,
                context = applicationContext,
            ) { stage ->
                detectorInitializationStage = stage
                if (stage.startsWith("PASS |")) {
                    detectorReady = true
                }
                AppFileLogger.log(this@CameraAiTestActivity, "${activeSourceId()}_ai_init_stage", "stage=$stage")
                runOnUiThread {
                    statusView.text = "${activeSourceLabel()}\n$stage…\n" +
                        "$cameraModeDiagnostics\n" +
                        "Captured: ${captureFrameCount.get()} | acquired: ${acquiredFrameCount.get()} | " +
                        "submitted: ${submittedFrameCount.get()} | rejected: ${rejectedFrameCount.get()} | AI results: $receivedFrames"
                }
            },
            cadence = cvCadence,
            onResult = { result ->
                receivedFrames++
                if (cadenceComparisonEnabled) synchronized(cadenceComparisonMetricsLock) {
                    cadenceComparisonResults++
                    val timestampNs = result.frameTimestampNs
                    if (cadenceComparisonLastTrackerTimestampNs != Long.MIN_VALUE && timestampNs > cadenceComparisonLastTrackerTimestampNs) {
                        cadenceComparisonTrackerIntervalsMs += (timestampNs - cadenceComparisonLastTrackerTimestampNs) / 1_000_000.0
                    }
                    cadenceComparisonLastTrackerTimestampNs = timestampNs
                    if (result.detectorExecuted) {
                        cadenceComparisonDetectorRuns++
                        if (cadenceComparisonLastDetectorTimestampNs != Long.MIN_VALUE && timestampNs > cadenceComparisonLastDetectorTimestampNs) {
                            cadenceComparisonDetectorIntervalsMs += (timestampNs - cadenceComparisonLastDetectorTimestampNs) / 1_000_000.0
                        }
                        cadenceComparisonLastDetectorTimestampNs = timestampNs
                    }
                    cadenceComparisonTrackObservations += result.detections.count { it.trackId != null }
                    cadenceComparisonYoloCandidates += result.yoloCandidates.size
                    result.detections.forEach { detection ->
                        val id = detection.trackId ?: return@forEach
                        val existing = cadenceComparisonTracks[id]
                        if (existing == null) {
                            cadenceComparisonTracks[id] = TrackLifetime(timestampNs, timestampNs, 1L)
                        } else {
                            existing.lastSeenNs = timestampNs
                            existing.observations++
                        }
                    }
                    val lifecycle = result.diagnostics.orEmpty()
                    cadenceComparisonExitedEvents += lifecycle.split("exited_fov(").size - 1L
                    cadenceComparisonLostEvents += lifecycle.split("temporarily_lost(").size - 1L
                    cadenceComparisonReacquiredEvents += lifecycle.split("track_reacquired(").size - 1L
                    cadenceComparisonNewTrackEvents += lifecycle.split("new_track_acquired(").size - 1L
                    cadenceComparisonEnteredFovEvents += lifecycle.split("object_entered_fov(").size - 1L
                    cadenceComparisonInferenceMs += (result.inferenceCompletedNs - result.inferenceStartedNs)
                        .coerceAtLeast(0L) / 1_000_000.0
                    if (result.frameReceivedNs > 0L) {
                        cadenceComparisonFrameAgeMs += (result.inferenceCompletedNs - result.frameReceivedNs)
                            .coerceAtLeast(0L) / 1_000_000.0
                    }
                }
                AppFileLogger.logTrackHistoryResult(
                    this@CameraAiTestActivity,
                    when (cameraTimestampSource) { "UVC_CALLBACK" -> "usb_uvc"; "VIDEO_PTS" -> "video_file"; else -> "phone_camera" },
                    receivedFrames,
                    result,
                )
                val preprocessMs = if (result.preprocessStartedNs > 0L && result.preprocessCompletedNs >= result.preprocessStartedNs)
                    (result.preprocessCompletedNs - result.preprocessStartedNs) / 1_000_000.0 else Double.NaN
                val yoloMs = if (result.inferenceStartedNs > 0L && result.inferenceCompletedNs >= result.inferenceStartedNs)
                    (result.inferenceCompletedNs - result.inferenceStartedNs) / 1_000_000.0 else Double.NaN
                val frameAgeMs = if (result.frameReceivedNs > 0L && result.inferenceCompletedNs >= result.frameReceivedNs)
                    (result.inferenceCompletedNs - result.frameReceivedNs) / 1_000_000.0 else Double.NaN
                val backendTiming = result.diagnostics.orEmpty().replace('\n', ' ').replace('\r', ' ').take(4096)
                fun backendMetric(name: String): String =
                    Regex("(?:^|;)" + Regex.escape(name) + "=([^;]+)").find(backendTiming)?.groupValues?.get(1) ?: "UNAVAILABLE"
                val gpuStageTiming = backendMetric("gpuTimestampMs")
                val lkGpuMs = Regex("(?:^|,)lk:([0-9.]+)").find(gpuStageTiming)?.groupValues?.get(1) ?: "UNAVAILABLE"
                val gmcGpuStageSumMs = Regex("[A-Za-z]+:([0-9.]+)").findAll(gpuStageTiming)
                    .mapNotNull { it.groupValues.getOrNull(1)?.toDoubleOrNull() }.sum()
                AppFileLogger.log(
                    this@CameraAiTestActivity,
                    "cv_stage_timing",
                    "seq=$receivedFrames;frame_seq=${result.frameSequenceNumber};pts_ns=${result.frameTimestampNs};received_ns=${result.frameReceivedNs};" +
                        "preprocess_start_ns=${result.preprocessStartedNs};preprocess_end_ns=${result.preprocessCompletedNs};" +
                        "preprocess_ms=${if (preprocessMs.isFinite()) "%.3f".format(Locale.US, preprocessMs) else "UNAVAILABLE"};" +
                        "pipeline_ms=${backendMetric("pipelineMs")};capture_to_result_ms=${backendMetric("captureToResultMs")};" +
                        "preprocess_queue_wait_ms=${backendMetric("preprocessQueueWaitMs")};inference_queue_wait_ms=${backendMetric("inferenceQueueWaitMs")};" +
                        "detector_executed=${result.detectorExecuted};inference_start_ns=${result.inferenceStartedNs};inference_end_ns=${result.inferenceCompletedNs};" +
                        "inference_stage_wall_ms=${if (yoloMs.isFinite()) "%.3f".format(Locale.US, yoloMs) else "UNAVAILABLE"};" +
                        "gmc_wall_ms=${backendMetric("gmcWallMs")};gmc_gpu_interval_ms=${backendMetric("gmcGpuIntervalMs")};htp_wall_ms=${backendMetric("htpWallMs")};tracker_wall_ms=${backendMetric("trackerWallMs")};" +
                        "result_map_ms=${backendMetric("resultMapMs")};" +
                        "gmc_gpu_stage_sum_ms=${if (gmcGpuStageSumMs > 0.0) "%.3f".format(Locale.US, gmcGpuStageSumMs) else "UNAVAILABLE"};" +
                        "gmc_gpu_stage_timestamps_ms=$gpuStageTiming;lk_gpu_ms=$lkGpuMs;" +
                        "lk_executed=${backendMetric("lkExecuted")};lk_points=${backendMetric("lkPoints")};previous_point_count=${backendMetric("previousPointCount")};" +
                        "gmc_valid_pairs=${backendMetric("gmcNativeReturnedPairs")};gmc_finite_pairs=${backendMetric("gmcFinitePairs")};" +
                        "frame_age_ms=${if (frameAgeMs.isFinite()) "%.3f".format(Locale.US, frameAgeMs) else "UNAVAILABLE"};" +
                        "tracks=${result.detections.size};yolo_candidates=${result.yoloCandidates.size};backend_diagnostics=$backendTiming"
                )
                // Only Rust-confirmed tracks reach the overlay and tap-to-follow.
                // Raw YOLO candidates remain diagnostics and stay invisible throughout quarantine.
                val detections = result.detections
                val overlayDetections = detections
                runOnUiThread {
                    detectionOverlay.setDetections(
                        detections = overlayDetections,
                        sourceWidth = result.sourceWidth,
                        sourceHeight = result.sourceHeight,
                    )
                    AppFileLogger.log(this@CameraAiTestActivity, "cv_overlay_applied",
                        "seq=$receivedFrames;pts_ns=${result.frameTimestampNs};boxes=${overlayDetections.size};" +
                            "tracks=${detections.size};rotation=${result.sourceRotationDegrees};presentation_rotation=${presentationRotationDegrees(result.sourceRotationDegrees)};" +
                            "frame=${result.sourceWidth}x${result.sourceHeight}")
                }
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
                        "UVC_CALLBACK" -> if (result.frameReceivedNs > 0L)
                            (result.inferenceCompletedNs - result.frameReceivedNs).coerceAtLeast(0L) / 1_000_000.0
                            else Double.NaN
                        "REALTIME" -> (result.inferenceCompletedNs - result.frameTimestampNs).coerceAtLeast(0L) / 1_000_000.0
                        "VIDEO_PTS" -> if (result.frameReceivedNs > 0L)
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
                    if (cameraTimestampSource == "UVC_CALLBACK") {
                        camera2SensorDiagnostics = "USB UVC callback-arrival timestamp; sensor timestamp unavailable"
                    } else if (selectedVideoUri == null) {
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
                    } else {
                        camera2SensorDiagnostics = "Video PTS timestamp; Camera2 sensor metadata not applicable"
                    }
                    val processorStats = frameProcessor
                    val dropped = processorStats?.replacedFrames ?: 0L
                    val submitted = processorStats?.submittedFrames ?: 0L
                    val candidateTrace = result.yoloCandidates.joinToString("|") { d ->
                        "${d.classId},${d.confidence},${d.box.left},${d.box.top},${d.box.right},${d.box.bottom}"
                    }
                    val trackTrace = detections.joinToString("|") { d ->
                        "${d.trackId ?: -1},${d.classId},${d.canonicalClassId ?: -1},${d.confidence}," +
                            "${d.box.left},${d.box.top},${d.box.right},${d.box.bottom},history=${d.sourceClassHistory.joinToString(",")}"
                    }
                    AppFileLogger.log(this@CameraAiTestActivity, "cv_frame_result",
                        "seq=$receivedFrames;source=${activeSourceId()};" +
                            "pts_ns=${result.frameTimestampNs};received_ns=${result.frameReceivedNs};" +
                            "inference_start_ns=${result.inferenceStartedNs};inference_end_ns=${result.inferenceCompletedNs};" +
                            "detector_executed=${result.detectorExecuted};width=${result.sourceWidth};height=${result.sourceHeight};" +
                            "rotation=${result.sourceRotationDegrees};presentation_rotation=${presentationRotationDegrees(result.sourceRotationDegrees)};yolo_candidates=${result.yoloCandidates.size};tracks=${detections.size};" +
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
                    runOnUiThread {
                        statusView.text =
                            "${if (selectedVideoUri == null) "Phone camera AI test" else "Video file AI test"}\n" +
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
                            "Presentation: rotation=${presentationRotationDegrees(result.sourceRotationDegrees)}° | target=${landscapeVideoTargetRotationDegrees}° | surface=${currentVideoSurfaceRotationDegrees()}°\n" +
                            "$cameraModeDiagnostics\n" +
                            "BUFFER display: presented=${displaySubmittedFrames.get()} | dropped=${displayDroppedFrames.get()} | failed=${displayFailedFrames.get()}\n" +
                            "Display latency (received→present submit): ${presentationLatency.snapshot()}\n" +
                            "VisDrone / HTP: %.1f ms\n".format(inferenceMs) +
                            "Tracks: ${detections.size} | YOLO boxes: ${result.yoloCandidates.size}\n" +
                            (result.diagnostics ?: "No backend diagnostics") + "\n" +
                            camera2SensorDiagnostics + "\n\n" +
                            deviceDiagnostics.snapshot()
                    }
                }
            },
            onError = { error ->
                AppFileLogger.log(this@CameraAiTestActivity, "${activeSourceId()}_ai_stopped", "error=${error.javaClass.simpleName}: ${error.message}", "ERROR")
                runOnUiThread {
                    detectionOverlay.clearSelection("ai_stopped")
                    detectionOverlay.setDetections(emptyList(), 0, 0)
                    statusView.text = "${activeSourceLabel()} VisDrone / HTP / BUFFER output stopped: ${error.message}\nRestart the capture source to reinitialize the same hardware path."
                }
            },
            stopOnError = true,
        )
        frameProcessor = pipeline
        aiFrameSubscription?.close()
        aiFrameSubscription = sharedVideoFrameRouter.subscribe { frame ->
            if (detectorReady && pipeline.shouldAcceptFrame(frame.timestampNs)) {
                pipeline.submitAccepted(frame)
            } else {
                rejectedFrameCount.incrementAndGet()
                frame.close()
            }
        }
    }

    private fun startVideoViewingLimit(
        restoredStartedAtMs: Long = 0L,
        phase: String = "single_test",
    ) {
        videoViewingTimeout?.let(videoViewingHandler::removeCallbacks)
        videoViewingTimeout = null
        videoViewingPhase = phase
        val now = SystemClock.elapsedRealtime()
        videoViewingStartedAtMs = restoredStartedAtMs.takeIf { it > 0L } ?: now
        val elapsed = (now - videoViewingStartedAtMs).coerceAtLeast(0L)
        val remaining = (MAX_VIDEO_VIEWING_DURATION_MS - elapsed).coerceAtLeast(0L)
        if (remaining == 0L) {
            if (cadenceComparisonEnabled) {
                filePlaybackStopRequested.set(true)
                AppFileLogger.log(this, "video_viewing_limit",
                    "phase=$videoViewingPhase;reason=deadline_expired_during_restore;action=advance_current_pass")
            } else {
                stopVideoViewingSession("max_viewing_duration_reached_after_restore")
            }
            return
        }
        videoViewingTimeout = Runnable {
            videoViewingTimeout = null
            if (cadenceComparisonEnabled) {
                AppFileLogger.log(this, "video_viewing_limit",
                    "phase=$videoViewingPhase;reason=max_duration_reached;elapsed_ms=$MAX_VIDEO_VIEWING_DURATION_MS;" +
                        "action=stop_current_pass_and_advance")
                filePlaybackStopRequested.set(true)
            } else {
                stopVideoViewingSession("max_viewing_duration_reached")
            }
        }.also { videoViewingHandler.postDelayed(it, remaining) }
        AppFileLogger.log(this, "video_viewing_limit",
            "started=true;phase=$videoViewingPhase;max_duration_ms=$MAX_VIDEO_VIEWING_DURATION_MS;" +
                "elapsed_ms=$elapsed;remaining_ms=$remaining;" +
                "timeout_action=${if (cadenceComparisonEnabled) "advance_cadence_pass" else "finish_activity"}")
    }

    /** Start a fresh independent 60-second budget for the next test or preview phase. */
    private fun startNextVideoViewingPhase(phase: String) {
        if (videoViewingStopRequested.get() || isFinishing || isDestroyed) return
        startVideoViewingLimit(phase = phase)
    }

    private fun hasVideoViewingTimeRemaining(): Boolean =
        VideoViewingSessionPolicy.hasTimeRemaining(
            videoViewingStartedAtMs,
            SystemClock.elapsedRealtime(),
        )

    private fun stopVideoViewingSession(reason: String) {
        if (!videoViewingStopRequested.compareAndSet(false, true)) return
        fileSourceActive = false
        videoPlaybackStarted.set(false)
        uvcRestartPending = false
        videoViewingTimeout?.let(videoViewingHandler::removeCallbacks)
        videoViewingTimeout = null
        AppFileLogger.log(this, "video_viewing_limit",
            "stopped=true;phase=$videoViewingPhase;reason=$reason;" +
                "elapsed_ms=${(SystemClock.elapsedRealtime() - videoViewingStartedAtMs).coerceAtLeast(0L)}")
        runOnUiThread {
            if (!isFinishing && !isDestroyed) {
                cameraProvider?.unbindAll()
                stopUvcCapture()
                if (::statusView.isInitialized) {
                    statusView.text = "Video viewing stopped after 60 seconds. Return to Test Lab to start a new session."
                }
                finish()
            }
        }
    }

    /**
     * Recreate the decoder from the beginning and explicitly reattach the SurfaceControl buffer output
     * presentation surface after a completed file pass.
     */
    private fun restartVideoFilePlayback(uri: Uri, reason: String) {
        if (!fileSourceActive || isFinishing || isDestroyed) return
        if (!hasVideoViewingTimeRemaining()) {
            stopVideoViewingSession("max_viewing_duration_reached_before_restart")
            return
        }
        videoPlaybackStarted.set(false)
        cameraExecutor.execute {
            val report = runCatching { restoreSurfaceControlOutput() }
                .getOrElse { "FAIL | ${it.javaClass.simpleName}: ${it.message}" }
            AppFileLogger.log(this, "video_file_preview_restart",
                "reason=$reason;surfacecontrol_restore=$report;elapsed_ms=${(SystemClock.elapsedRealtime() - videoViewingStartedAtMs).coerceAtLeast(0L)}",
                if (report.startsWith("FAIL") || report.startsWith("NOT_READY")) "ERROR" else "INFO")
            runOnUiThread {
                if (!fileSourceActive || isFinishing || isDestroyed) return@runOnUiThread
                if (report.startsWith("FAIL") || report.startsWith("NOT_READY")) {
                    statusView.text = "Video preview restart failed: $report"
                    AppFileLogger.log(this, "video_file_preview_restart_failed", "reason=$reason;$report", "ERROR")
                    return@runOnUiThread
                }
                statusView.text = "Video preview restarted from the beginning. Viewing limit: 60 seconds."
                beginVideoPlayback(uri)
            }
        }
    }

    private fun startVideoFile(uri: Uri) {
        fileSourceActive = true
        cameraTimestampSource = "VIDEO_PTS"
        cameraModeDiagnostics = "Video file source · MediaCodec YUV_420_888"
        camera2SensorDiagnostics = "Camera2 sensor metadata: not applicable to file source"
        if (cadenceComparisonEnabled) {
            statusView.text = "Three-pass adaptive cadence/GMC/Display comparison\nPreparing pass ${cadenceComparisonPass + 1}/${cadenceComparisonConfigs.size}…"
            if (cadenceComparisonPass == 0 && cadenceComparisonSummaries.isEmpty()) {
                AppFileLogger.log(this, "cadence_comparison_start",
                    "source=${uri.lastPathSegment};passes=${cadenceComparisonConfigs.size};same_uri_replayed_from_start=true;" +
                        "plan=ADAPTIVE_WG128_E0,ADAPTIVE_WG32_E1,ADAPTIVE_WG128_E0_DISPLAY_OFF;" +
                        "display_enabled_for_passes_1_to_2=true;display_enabled_for_pass_3=false;activity_restart_between_passes=true")
            }
            prepareCadenceComparisonPass(uri)
        } else if (cadencePreviewOnly) {
            statusView.text = "Post-comparison preview · no AI pipeline · 60 seconds"
            beginVideoPlayback(uri)
        } else {
            statusView.text = "Video file AI test\nInitializing VisDrone / BUFFER / HTP before playback…"
            createAiProcessor()
            beginVideoPlayback(uri)
        }
    }

    /**
     * Apply GMC shader parameters only between closed pipeline passes. For the
     * Display-off pass, retain the Vulkan compute device but do not attach a
     * skip SurfaceControl buffer submission for the display-off pass.
     */
    private fun prepareCadenceComparisonPass(uri: Uri) {
        val config = cadenceComparisonConfigs.getOrNull(cadenceComparisonPass) ?: return
        filePlaybackStopRequested.set(false)
        cameraExecutor.execute {
            // Pass 1 is the adaptive baseline; pass 2 changes GMC only; pass 3
            // restores baseline GMC settings and disables the display consumer.
            val workgroupReady = VulkanYuvPreprocessor.setGmcLkWorkgroupSize(config.gmcWorkgroup)
            val earlyExitReady = VulkanYuvPreprocessor.setGmcLkEarlyExit(config.gmcEarlyExit)
            val surfaceReport = if (config.displayEnabled) {
                runCatching { restoreSurfaceControlOutput() }
                    .getOrElse { "FAIL | ${it.javaClass.simpleName}: ${it.message}" }
            } else "SKIPPED | display_disabled; no_surfacecontrol_restore"
            val surfaceReady = !config.displayEnabled ||
                (!surfaceReport.startsWith("FAIL") && !surfaceReport.startsWith("NOT_READY"))
            val gmcStatus = VulkanYuvPreprocessor.gmcStatus()
            val configured = workgroupReady && earlyExitReady && surfaceReady
            AppFileLogger.log(
                this,
                "cadence_comparison_config",
                "pass=${cadenceComparisonPass + 1};label=${config.label};" +
                    "lk_workgroup=${config.gmcWorkgroup};early_exit=${config.gmcEarlyExit};workgroup_set=$workgroupReady;" +
                    "early_exit_set=$earlyExitReady;display_enabled=${config.displayEnabled};surface_restore=$surfaceReport;gmc_status=$gmcStatus;" +
                    "cadence_mode=adaptive;",
                if (configured) "INFO" else "ERROR",
            )
            runOnUiThread {
                if (isFinishing || isDestroyed || !fileSourceActive) return@runOnUiThread
                if (!configured) {
                    fileSourceActive = false
                    statusView.text = "GMC A/B setup failed\n$config\n$gmcStatus"
                    AppFileLogger.log(this, "cadence_comparison_failed",
                        "reason=gmc_configuration_rejected;pass=${cadenceComparisonPass + 1};$gmcStatus", "ERROR")
                    return@runOnUiThread
                }
                configureCadenceComparisonPass(config)
                statusView.text = "Pass ${cadenceComparisonPass + 1}/${cadenceComparisonConfigs.size}: ${config.label}\nDisplay=${if (config.displayEnabled) "ON" else "OFF"} · Initializing AI / HTP…"
                createAiProcessor()
                beginVideoPlayback(uri)
            }
        }
    }

    private fun configureCadenceComparisonPass(config: CadenceComparisonConfig) {
        // Every pass uses the same adaptive-only tracking and detector controller.
        cvCadence = AdaptiveCvCadenceController()
        synchronized(cadenceComparisonMetricsLock) {
            cadenceComparisonResults = 0L
            cadenceComparisonDetectorRuns = 0L
            cadenceComparisonTrackObservations = 0L
            cadenceComparisonYoloCandidates = 0L
            cadenceComparisonExitedEvents = 0L
            cadenceComparisonLostEvents = 0L
            cadenceComparisonReacquiredEvents = 0L
            cadenceComparisonNewTrackEvents = 0L
            cadenceComparisonEnteredFovEvents = 0L
            cadenceComparisonTracks.clear()
            cadenceComparisonInferenceMs.clear()
            cadenceComparisonFrameAgeMs.clear()
            cadenceComparisonTrackerIntervalsMs.clear()
            cadenceComparisonDetectorIntervalsMs.clear()
            cadenceComparisonLastTrackerTimestampNs = Long.MIN_VALUE
            cadenceComparisonLastDetectorTimestampNs = Long.MIN_VALUE
        }
    }


    private fun cadencePercentile(values: List<Double>, fraction: Double): String {
        if (values.isEmpty()) return "n/a"
        val sorted = values.sorted()
        return "%.2f".format(Locale.US, sorted[((sorted.size - 1) * fraction).toInt().coerceIn(0, sorted.lastIndex)])
    }

    private fun finishCadenceComparisonPass(uri: Uri, sourceSummary: String, playbackElapsedMs: Long) {
        val pipeline = frameProcessor
        if (pipeline == null) {
            fileSourceActive = false
            AppFileLogger.log(this, "cadence_comparison_failed", "reason=missing_pipeline; pass=$cadenceComparisonPass", "ERROR")
            return
        }
        aiFrameSubscription?.close()
        aiFrameSubscription = null
        videoViewingTimeout?.let(videoViewingHandler::removeCallbacks)
        videoViewingTimeout = null
        val config = cadenceComparisonConfigs[cadenceComparisonPass]
        pipeline.closeAsync {
            val metrics = synchronized(cadenceComparisonMetricsLock) {
                val elapsedSeconds = playbackElapsedMs / 1000.0
                val trackerHz = if (elapsedSeconds > 0.0) cadenceComparisonResults / elapsedSeconds else Double.NaN
                val detectorHz = if (elapsedSeconds > 0.0) cadenceComparisonDetectorRuns / elapsedSeconds else Double.NaN
                val trackObservations = cadenceComparisonTracks.values.map { it.observations.toDouble() }
                val trackLifetimesMs = cadenceComparisonTracks.values.map {
                    (it.lastSeenNs - it.firstSeenNs).coerceAtLeast(0L) / 1_000_000.0
                }
                "playback_elapsed_ms=$playbackElapsedMs;" +
                    "cadence_mode=adaptive;" +
                    "tracker_hz=${"%.2f".format(Locale.US, trackerHz)};" +
                    "detector_hz=${"%.2f".format(Locale.US, detectorHz)};" +
                    "tracker_interval_p50_ms=${cadencePercentile(cadenceComparisonTrackerIntervalsMs, 0.50)};" +
                    "detector_interval_p50_ms=${cadencePercentile(cadenceComparisonDetectorIntervalsMs, 0.50)};" +
                    "ai_results=$cadenceComparisonResults;detector_runs=$cadenceComparisonDetectorRuns;" +
                    "yolo_candidates=$cadenceComparisonYoloCandidates;track_observations=$cadenceComparisonTrackObservations;" +
                    "unique_track_ids=${cadenceComparisonTracks.size};tracks_3plus_observations=${cadenceComparisonTracks.values.count { it.observations >= 3L }};" +
                    "track_observations_per_id_p50=${cadencePercentile(trackObservations, 0.50)};" +
                    "track_lifetime_ms_p50=${cadencePercentile(trackLifetimesMs, 0.50)};" +
                    "track_lifetime_ms_p95=${cadencePercentile(trackLifetimesMs, 0.95)};" +
                    "exited_fov_events=$cadenceComparisonExitedEvents;temporarily_lost_events=$cadenceComparisonLostEvents;" +
                    "track_reacquired_events=$cadenceComparisonReacquiredEvents;" +
                    "new_track_acquired_events=$cadenceComparisonNewTrackEvents;object_entered_fov_events=$cadenceComparisonEnteredFovEvents;" +
                    "inference_p50_ms=${cadencePercentile(cadenceComparisonInferenceMs, 0.50)};" +
                    "inference_p95_ms=${cadencePercentile(cadenceComparisonInferenceMs, 0.95)};" +
                    "frame_age_p50_ms=${cadencePercentile(cadenceComparisonFrameAgeMs, 0.50)};" +
                    "frame_age_p95_ms=${cadencePercentile(cadenceComparisonFrameAgeMs, 0.95)}"
            }
            val summary = "pass=${config.label};gmc_lk_workgroup=${config.gmcWorkgroup};gmc_early_exit=${config.gmcEarlyExit};display_enabled=${config.displayEnabled};" +
                "$sourceSummary;$metrics;" +
                "pipeline_processed=${pipeline.processedFrames};pipeline_replaced=${pipeline.replacedFrames};" +
                "pipeline_failed=${pipeline.failedFrames};pipeline_dropped=${pipeline.droppedFrames};" +
                "display_presented=${displaySubmittedFrames.get()};display_dropped=${displayDroppedFrames.get()};" +
                "display_failed=${displayFailedFrames.get()};display_subscription_active=${displayFrameSubscription != null}"
            cadenceComparisonSummaries += summary
            AppFileLogger.log(this, "cadence_comparison_pass_complete", summary)
            runOnUiThread {
                frameProcessor = null
                detectorReady = false
                if (cadenceComparisonPass < cadenceComparisonConfigs.lastIndex) {
                    queueCadenceActivityRestart(uri, cadenceComparisonPass + 1, cadenceComparisonSummaries, previewOnly = false)
                } else {
                    val report = cadenceComparisonSummaries.joinToString("\n")
                    val comparisonReport = "Three-pass adaptive cadence/GMC/Display comparison · pass 3 disables display only\n$report"
                    val reportPrefs = getSharedPreferences("test_lab", Context.MODE_PRIVATE)
                    val previousReport = reportPrefs.getString("last_report", "").orEmpty()
                    reportPrefs.edit().putString(
                        "last_report",
                        listOf(previousReport, comparisonReport).filter { it.isNotBlank() }.joinToString("\n\n"),
                    ).apply()
                    AppFileLogger.log(this, "cadence_comparison_complete",
                        "source=${uri.lastPathSegment};passes=${cadenceComparisonConfigs.size};activity_restart_between_passes=true;final_preview=false\\n$report")
                    fileSourceActive = false
                    filePlaybackStopRequested.set(true)
                    statusView.text = "Three adaptive passes complete. Results saved. Display-off pass included."
                    finish()
                }
            }
        }
    }


    private fun queueCadenceActivityRestart(
        uri: Uri,
        nextPass: Int,
        summaries: List<String>,
        previewOnly: Boolean,
    ) {
        if (isFinishing || isDestroyed) return
        val next = Intent(this, CameraAiTestActivity::class.java).apply {
            data = uri
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            putExtra(EXTRA_CADENCE_COMPARISON, !previewOnly)
            putExtra(EXTRA_CADENCE_PREVIEW_ONLY, previewOnly)
            putExtra(EXTRA_CADENCE_PASS_INDEX, nextPass)
            putStringArrayListExtra(EXTRA_CADENCE_SUMMARIES, ArrayList(summaries))
        }
        pendingCadenceActivityIntent = next
        AppFileLogger.log(this, "cadence_activity_transition",
            "action=finish_then_launch_after_destroy;next_pass=${if (previewOnly) "preview" else nextPass + 1};" +
                "preview_only=$previewOnly;summaries=${summaries.size};uri=${uri.lastPathSegment}")
        videoViewingTimeout?.let(videoViewingHandler::removeCallbacks)
        videoViewingTimeout = null
        fileSourceActive = false
        filePlaybackStopRequested.set(true)
        videoPlaybackStarted.set(false)
        finish()
    }

    /** Start paced YUV decoding independently; AI joins the same router when HTP is ready. */
    private fun beginVideoPlayback(uri: Uri) {
        if (!fileSourceActive || !videoPlaybackStarted.compareAndSet(false, true)) return
        if (cadenceComparisonEnabled || cadencePreviewOnly) {
            val phase = if (cadencePreviewOnly) "post_comparison_preview" else
                "cadence_pass_${cadenceComparisonPass + 1}_of_${cadenceComparisonConfigs.size}"
            if (videoViewingPhase != phase || videoViewingStartedAtMs == 0L) {
                startNextVideoViewingPhase(phase)
            } else if (!hasVideoViewingTimeRemaining()) {
                filePlaybackStopRequested.set(true)
            }
        } else if (!hasVideoViewingTimeRemaining()) {
            stopVideoViewingSession("max_viewing_duration_reached_before_playback")
            return
        }
        AppFileLogger.log(this, "video_file_common_capture_start",
            "source=${uri.lastPathSegment}; display=${if (isDisplayEnabledForCurrentPass()) "SurfaceControlBufferPool" else "disabled_no_display"};" +
                "ai_processor=independent_when_ready;display_enabled=${isDisplayEnabledForCurrentPass()};" +
                "cadence=${if (cadenceComparisonEnabled) cadenceComparisonConfigs[cadenceComparisonPass].label else "adaptive"}")
        fileSourceExecutor.execute {
            try {
                VirtualVideoSource(this, uri).use { source ->
                    var firstPtsNs = -1L
                    var wallStartNs = 0L
                    var selected = 0L
                    var submitted = 0L
                    var stale = 0L
                    var aiCadenceSkipped = 0L
                    var lastUiProgressAtMs = 0L
                    while (fileSourceActive && !filePlaybackStopRequested.get() && !Thread.currentThread().isInterrupted) {
                        val frame = source.nextFrameOrNull() ?: break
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
                        if (!fileSourceActive || filePlaybackStopRequested.get()) {
                            frame.close()
                            break
                        }
                        if (dueNs + 250_000_000L < SystemClock.elapsedRealtimeNanos()) {
                            stale++
                            frame.close()
                            continue
                        }
                        // Publish every decoded frame; each consumer applies its own bounded cadence.
                        // Display will receive the full source cadence while AI samples in its subscriber.
                        captureFrameCount.incrementAndGet()
                        sharedVideoFrameRouter.publish(frame)
                        submitted++
                        val progressNowMs = SystemClock.elapsedRealtime()
                        if (selected == 1L || progressNowMs - lastUiProgressAtMs >= 500L) {
                            lastUiProgressAtMs = progressNowMs
                            val progressText =
                                "Video file · MediaCodec → ${if (isDisplayEnabledForCurrentPass()) "BUFFER / SurfaceControl" else "AI-only · Display OFF"}\n" +
                                "Decode: ${source.decodedFrames} frames | selected: $selected | published: $submitted\n" +
                                "Display: ${if (isDisplayEnabledForCurrentPass()) "presented=${displaySubmittedFrames.get()} | dropped=${displayDroppedFrames.get()} | failed=${displayFailedFrames.get()}" else "DISABLED (no display subscriber / no SurfaceControl submission)"}\n" +
                                "AI: ${if (detectorReady) "ready" else detectorInitializationStage} | results=$receivedFrames\n" +
                                "Frame: ${frame.width}×${frame.height} | PTS=${ptsNs / 1_000_000L} ms"
                            runOnUiThread {
                                if (::statusView.isInitialized && !isFinishing && !isDestroyed && receivedFrames == 0L) {
                                    statusView.text = progressText
                                }
                            }
                            runOnUiThread {
                                if (::sourceStatusView.isInitialized && !isFinishing && !isDestroyed) {
                                    sourceStatusView.text =
                                        "Source: VIDEO_PTS · YUV_420_888\n" +
                                        "Decoded=${source.decodedFrames} · published=$submitted · stale=$stale\n" +
                                        "Display: ${if (isDisplayEnabledForCurrentPass()) "presented=${displaySubmittedFrames.get()} · dropped=${displayDroppedFrames.get()} · failed=${displayFailedFrames.get()}" else "DISABLED · AI compute/tracker active"}\n" +
                                        "AI init: $detectorInitializationStage"
                                }
                            }
                        }
                        if (selected % 120L == 0L) {
                            val playbackLagMs = ((SystemClock.elapsedRealtimeNanos() - dueNs).coerceAtLeast(0L)) / 1_000_000.0
                            AppFileLogger.log(this, "video_file_common_capture_progress",
                                "decoded=${source.decodedFrames}; cadence_skipped=${source.cadenceSkippedFrames}; selected=$selected; submitted=$submitted; ai_cadence_skipped=$aiCadenceSkipped; stale_dropped=$stale; " +
                                    "playback_lag_ms=${"%.1f".format(Locale.US, playbackLagMs)}; surface_valid=${activePresentationSurface?.isValid == true}; " +
                                    "processor_submitted=${frameProcessor?.submittedFrames ?: 0}; " +
                                    "replaced=${frameProcessor?.replacedFrames ?: 0}; ${source.timingSummary()}; pts_ns=$ptsNs")
                        }
                    }
                    val playbackElapsedMs = if (wallStartNs > 0L)
                        (SystemClock.elapsedRealtimeNanos() - wallStartNs).coerceAtLeast(0L) / 1_000_000L else 0L
                    val sourceSummary =
                        "playback_elapsed_ms=$playbackElapsedMs;decoded=${source.decodedFrames};decoder_cadence_skipped=${source.cadenceSkippedFrames};" +
                            "selected=$selected;published=$submitted;ai_cadence_skipped=$aiCadenceSkipped;stale_dropped=$stale;" +
                            source.timingSummary()
                    AppFileLogger.log(this, "video_file_common_capture_complete",
                        "$sourceSummary; processed=${frameProcessor?.processedFrames ?: 0}; failed=${frameProcessor?.failedFrames ?: 0}")
                    if (cadenceComparisonEnabled && fileSourceActive) {
                        finishCadenceComparisonPass(uri, sourceSummary, playbackElapsedMs)
                    } else if (fileSourceActive && cadencePreviewOnly) {
                        stopVideoViewingSession("post_comparison_preview_eof")
                    } else if (fileSourceActive && !isFinishing && !isDestroyed) {
                        restartVideoFilePlayback(uri, "source_eof")
                    }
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


    /**
     * Pick the smallest advertised YUV stream that can cover the active video
     * viewport without upscaling. Prefer the closest aspect ratio; if the camera
     * has no stream large enough, use its closest-aspect largest stream and log
     * that it is undersized. The selected size is still requested exactly.
     */
    private fun selectAdaptiveCameraYuvSize(
        outputSizes: List<Size>,
        viewport: Size,
    ): Size {
        require(outputSizes.isNotEmpty()) { "Camera advertises no YUV_420_888 output sizes" }
        require(viewport.width > 0 && viewport.height > 0) { "Invalid video viewport: $viewport" }
        val targetAspect = maxOf(viewport.width, viewport.height).toDouble() /
            minOf(viewport.width, viewport.height)
        val targetArea = viewport.width.toLong() * viewport.height.toLong()
        val sufficient = outputSizes.filter {
            it.width > 0 && it.height > 0 && it.width.toLong() * it.height.toLong() >= targetArea
        }
        val candidates = sufficient.ifEmpty {
            outputSizes.filter { it.width > 0 && it.height > 0 }
        }
        return candidates.minWithOrNull(
            compareBy<Size> {
                kotlin.math.abs(
                    kotlin.math.ln(
                        (maxOf(it.width, it.height).toDouble() / minOf(it.width, it.height)) / targetAspect
                    )
                )
            }.thenBy {
                kotlin.math.abs(it.width.toLong() * it.height.toLong() - targetArea)
            }
        ) ?: error("Camera advertises no valid YUV_420_888 output size")
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun startCamera() {
        AppFileLogger.log(this, "phone_camera_start", "requested=max_advertised_yuv_420_888; model=VisDrone-10-class")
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
                val surfaceDisplayRotation = videoSurfaceView?.display?.rotation ?: windowManager.defaultDisplay.rotation
                val targetRotationDegrees = resolveLandscapeVideoTargetRotationDegrees(
                    surfaceRotationDegrees(surfaceDisplayRotation), landscapeVideoTargetRotationDegrees,
                )
                val targetRotation = surfaceRotationFromDegrees(targetRotationDegrees)
                cameraSensorOrientation = sensorOrientation
                landscapeVideoTargetRotationDegrees = targetRotationDegrees
                cameraDisplayRotationDegrees = relativeCameraRotation(sensorOrientation, targetRotationDegrees)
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

                // Size CameraX to the actual video viewport, not the camera's maximum
                // sensor mode. SurfaceView dimensions are physical pixels and already
                // reflect the active Fold display (inner or cover screen).
                val streamMap = camera2Info.getCameraCharacteristic(
                    CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP
                )
                val yuvOutputSizes = streamMap?.getOutputSizes(ImageFormat.YUV_420_888) ?: emptyArray()
                val viewportWidth = videoSurfaceView?.width?.takeIf { it > 0 } ?: activePresentationWidth
                val viewportHeight = videoSurfaceView?.height?.takeIf { it > 0 } ?: activePresentationHeight
                check(viewportWidth > 0 && viewportHeight > 0) {
                    "CameraX cannot select an adaptive stream before the video viewport has a measured size"
                }
                val targetViewportSize = Size(viewportWidth, viewportHeight)
                val selectedYuvSize = selectAdaptiveCameraYuvSize(
                    yuvOutputSizes.toList(), targetViewportSize,
                )
                val selectedArea = selectedYuvSize.width.toLong() * selectedYuvSize.height.toLong()
                val targetArea = viewportWidth.toLong() * viewportHeight.toLong()
                val availableYuvSizes = yuvOutputSizes
                    .sortedByDescending { it.width.toLong() * it.height.toLong() }
                    .joinToString(",") { "${it.width}x${it.height}" }
                val selectedAspectRatio = selectedYuvSize.width.toDouble() / selectedYuvSize.height
                val preferredAspectRatio = if (
                    kotlin.math.abs(selectedAspectRatio - 4.0 / 3.0) <=
                    kotlin.math.abs(selectedAspectRatio - 16.0 / 9.0)
                ) AspectRatio.RATIO_4_3 else AspectRatio.RATIO_16_9
                AppFileLogger.log(this@CameraAiTestActivity, "phone_camera_yuv_output_sizes",
                    "sizes_by_area_desc=$availableYuvSizes; viewport=${viewportWidth}x${viewportHeight}; " +
                        "target_area=$targetArea; selected=${selectedYuvSize.width}x${selectedYuvSize.height}; " +
                        "selected_area=$selectedArea; selection=closest_supported_at_or_above_viewport_area_then_aspect; " +
                        "undersized=${selectedArea < targetArea}; preferred_camera_x_aspect=$preferredAspectRatio")

                // Ask for the selected advertised size exactly. No CameraX fallback
                // may silently renegotiate a different stream.
                val adaptiveResolutionSelector = ResolutionSelector.Builder()
                    .setAspectRatioStrategy(
                        AspectRatioStrategy(preferredAspectRatio, AspectRatioStrategy.FALLBACK_RULE_AUTO)
                    )
                    .setResolutionStrategy(
                        ResolutionStrategy(selectedYuvSize, ResolutionStrategy.FALLBACK_RULE_NONE)
                    )
                    .build()

                val analysisBuilder = ImageAnalysis.Builder()
                    .setResolutionSelector(adaptiveResolutionSelector)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
                    .setTargetRotation(targetRotation)
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)

                Camera2Interop.Extender(analysisBuilder)
                    .setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, requestedFpsRange)
                    .setSessionCaptureCallback(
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

                val analysis = analysisBuilder.build()
                cameraAnalysisUseCase = analysis

                createAiProcessor()

                analysis.setAnalyzer(cameraExecutor) { image ->
                    val captured = captureFrameCount.incrementAndGet()
                    val processor = frameProcessor
                    try {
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
                                    "y_row_stride=${planes.getOrNull(0)?.rowStride}; rotation=${image.imageInfo.rotationDegrees}; presentation_rotation=${presentationRotationDegrees(frame.rotationDegrees)}; target_rotation=$landscapeVideoTargetRotationDegrees; surface_rotation=${currentVideoSurfaceRotationDegrees()}; " +
                                    "color_standard=${frame.colorStandard}; full_range=${frame.fullRange}; color_metadata=${frame.colorMetadataSource}"
                            )
                        }
                        sharedVideoFrameRouter.publish(frame)
                        val submitted = submittedFrameCount.incrementAndGet()
                        if (captured % 120L == 0L) {
                            val detail = "captured=$captured; acquired=${acquiredFrameCount.get()}; " +
                                "submitted=$submitted; rejected=${rejectedFrameCount.get()}; " +
                                "processor_submitted=${processor?.submittedFrames ?: 0}; replaced=${processor?.replacedFrames ?: 0}; " +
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
                        aiFrameSubscription?.close()
                        aiFrameSubscription = null
                        processor?.close()
                        if (frameProcessor === processor) frameProcessor = null
                        AppFileLogger.log(
                            this@CameraAiTestActivity,
                            "phone_camera_frame_acquire_failed",
                            "error=${error.javaClass.simpleName}: ${error.message}; captured=$captured; " +
                                "acquired=${acquiredFrameCount.get()}; rejected=${rejectedFrameCount.get()}",
                            "ERROR",
                        )
                        runOnUiThread {
                            statusView.text = "Camera YUV_420_888 frame acquisition failed: ${error.message}"
                        }
                    }
                }

                lastUpdateMs = SystemClock.elapsedRealtime()
                lastCount = receivedFrames
                lastCaptureCount = captureFrameCount.get()
                try {
                    analysis.targetRotation = targetRotation
                    cameraDisplayRotationDegrees = relativeCameraRotation(cameraSensorOrientation, landscapeVideoTargetRotationDegrees)
                    provider.unbindAll()
                    provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, analysis)
                    val actualAnalysisSize = analysis.resolutionInfo?.resolution
                        ?: error("CameraX did not report the negotiated Analysis resolution")
                    check(actualAnalysisSize == selectedYuvSize) {
                        "CameraX did not honor selected viewport-adaptive YUV_420_888 size $selectedYuvSize; negotiated $actualAnalysisSize"
                    }
                    cameraConfiguredViewportSize = targetViewportSize
                    cameraModeDiagnostics = "Analysis=$actualAnalysisSize (viewport target=$targetViewportSize) | AE FPS=$requestedFpsRange | rotation=$cameraDisplayRotationDegrees°"
                    AppFileLogger.log(this@CameraAiTestActivity, "phone_camera_mode",
                        "analysis=$actualAnalysisSize; requested_analysis=viewport_adaptive; target_viewport=$targetViewportSize; " +
                            "selected_yuv=$selectedYuvSize; selected_area=$selectedArea; target_area=$targetArea; undersized=${selectedArea < targetArea}; " +
                            "resolution_fallback=NONE; preferred_camera_x_aspect=$preferredAspectRatio; aspect_fallback=AUTO; ae_fps=$requestedFpsRange; " +
                            "timestamp_source=$cameraTimestampSource; sensor_orientation=$sensorOrientation; target_rotation=$targetRotationDegrees; " +
                            "surface_rotation=${currentVideoSurfaceRotationDegrees()}; presentation_offset=${landscapePresentationRotationOffsetDegrees()}; rotation=$cameraDisplayRotationDegrees")
                    statusView.text = "Phone camera AI test\nViewport-adaptive YUV source: $actualAnalysisSize for $targetViewportSize; AI crop remains independent; AE FPS range=$requestedFpsRange."
                } catch (error: Exception) {
                    AppFileLogger.log(this@CameraAiTestActivity, "phone_camera_bind_failed", "error=${error.javaClass.simpleName}: ${error.message}", "ERROR")
                    statusView.text = "Camera bind failed: ${error.message}"
                }
            } catch (error: Exception) {
                AppFileLogger.log(this@CameraAiTestActivity, "phone_camera_start_failed", "error=${error.javaClass.simpleName}: ${error.message}", "ERROR")
                statusView.text = "Camera start failed: ${error.message}"
            }
        }, ContextCompat.getMainExecutor(this))
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // Keep video layout independent from Activity diagnostics and refresh both
        // layers after Fold posture/display changes. Native CENTER_CROP uses the next
        // actual Surface extent and source frame dimensions; no fixed ratio is imposed.
        videoSurfaceView?.requestLayout()
        if (::detectionOverlay.isInitialized) {
            detectionOverlay.requestLayout()
            detectionOverlay.invalidate()
        }
        val viewportWidth = videoSurfaceView?.width ?: 0
        val viewportHeight = videoSurfaceView?.height ?: 0
        val aspect = if (viewportWidth > 0 && viewportHeight > 0)
            "%.4f".format(Locale.US, viewportWidth.toDouble() / viewportHeight) else "pending"
        AppFileLogger.log(this, "buffer_video_viewport",
            "event=configuration_changed; configuration_orientation=${newConfig.orientation}; " +
                "viewport=${viewportWidth}x${viewportHeight}; aspect=${aspect}; " +
                "fit=CENTER_CROP; fixed_aspect_ratio=none")
        @Suppress("DEPRECATION")
        val surfaceDisplayRotation = videoSurfaceView?.display?.rotation ?: windowManager.defaultDisplay.rotation
        val surfaceDisplayRotationDegrees = surfaceRotationDegrees(surfaceDisplayRotation)
        landscapeVideoTargetRotationDegrees = resolveLandscapeVideoTargetRotationDegrees(
            surfaceDisplayRotationDegrees, landscapeVideoTargetRotationDegrees,
        )
        if (selectedVideoUri != null) return
        val provider = cameraProvider ?: return
        val analysis = cameraAnalysisUseCase ?: return
        val targetRotation = surfaceRotationFromDegrees(landscapeVideoTargetRotationDegrees)
        try {
            analysis.targetRotation = targetRotation
            provider.unbind(analysis)
            provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, analysis)
            cameraDisplayRotationDegrees = relativeCameraRotation(cameraSensorOrientation, landscapeVideoTargetRotationDegrees)
            cameraModeDiagnostics = "Analysis=${analysis.resolutionInfo?.resolution} | landscapeTarget=${landscapeVideoTargetRotationDegrees}° | surface=${currentVideoSurfaceRotationDegrees()}° | presentationOffset=${landscapePresentationRotationOffsetDegrees()}°"
            AppFileLogger.log(this, "phone_camera_rotation", "surface_rotation=$surfaceDisplayRotationDegrees; target_rotation=$landscapeVideoTargetRotationDegrees; presentation_offset=${landscapePresentationRotationOffsetDegrees()}; sensor_orientation=$cameraSensorOrientation; frame_rotation=$cameraDisplayRotationDegrees")
        } catch (error: Exception) {
            AppFileLogger.log(this, "phone_camera_rotation_failed", "error=${error.javaClass.simpleName}: ${error.message}", "ERROR")
            statusView.text = "Camera rotation update failed: ${error.message}"
        }
    }

    private fun surfaceRotationFromDegrees(rotationDegrees: Int): Int = when (normalizeVideoRotationDegrees(rotationDegrees)) {
        90 -> Surface.ROTATION_90
        180 -> Surface.ROTATION_180
        270 -> Surface.ROTATION_270
        else -> Surface.ROTATION_0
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

    private fun currentVideoSurfaceRotationDegrees(): Int =
        videoSurfaceView?.display?.rotation?.let(::surfaceRotationDegrees) ?: landscapeVideoTargetRotationDegrees

    private fun landscapePresentationRotationOffsetDegrees(): Int =
        normalizeVideoRotationDegrees(landscapeVideoTargetRotationDegrees - currentVideoSurfaceRotationDegrees())

    /**
     * Map every source from the retained landscape video coordinate system into
     * the actual SurfaceView coordinates. This is presentation-only: the AI
     * pipeline continues to consume the original source rotation.
     */
    private fun presentationRotationDegrees(sourceRotationDegrees: Int): Int =
        resolveLandscapePresentationRotationDegrees(sourceRotationDegrees)

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putLong(STATE_VIDEO_VIEWING_STARTED_AT_MS, videoViewingStartedAtMs)
        outState.putString(STATE_VIDEO_VIEWING_PHASE, videoViewingPhase)
        super.onSaveInstanceState(outState)
    }

    override fun onPause() {
        AppFileLogger.log(this, "video_file_lifecycle",
            "state=onPause; source=" + activeSourceId() +
                "; file_source_active=" + fileSourceActive +
                "; finishing=" + isFinishing +
                "; changing_configurations=" + isChangingConfigurations +
                "; surface_valid=" + (activePresentationSurface?.isValid == true) +
                "; viewport=" + activePresentationWidth + "x" + activePresentationHeight +
                "; captured_frames=" + captureFrameCount.get() +
                "; display_presented=" + displaySubmittedFrames.get() +
                "; display_dropped=" + displayDroppedFrames.get())
        super.onPause()
    }

    override fun onStop() {
        AppFileLogger.log(this, "video_file_lifecycle",
            "state=onStop; source=" + activeSourceId() +
                "; file_source_active=" + fileSourceActive +
                "; finishing=" + isFinishing +
                "; changing_configurations=" + isChangingConfigurations +
                "; surface_valid=" + (activePresentationSurface?.isValid == true) +
                "; captured_frames=" + captureFrameCount.get() +
                "; display_presented=" + displaySubmittedFrames.get() +
                "; display_dropped=" + displayDroppedFrames.get())
        super.onStop()
    }

    override fun onDestroy() {
        videoViewingTimeout?.let(videoViewingHandler::removeCallbacks)
        videoViewingTimeout = null
        AppFileLogger.log(this, "video_file_lifecycle",
            "state=onDestroy; source=" + activeSourceId() +
                "; file_source_active_before_stop=" + fileSourceActive +
                "; finishing=" + isFinishing +
                "; changing_configurations=" + isChangingConfigurations +
                "; surface_valid=" + (activePresentationSurface?.isValid == true) +
                "; viewport=" + activePresentationWidth + "x" + activePresentationHeight +
                "; captured_frames=" + captureFrameCount.get() +
                "; display_presented=" + displaySubmittedFrames.get() +
                "; display_dropped=" + displayDroppedFrames.get())
        fileSourceActive = false
        fileSourceExecutor.shutdownNow()
        runCatching { fileSourceExecutor.awaitTermination(2, TimeUnit.SECONDS) }
        AppFileLogger.log(this, "capture_ai_lifecycle", "state=destroyed; source=" + activeSourceId() + "; captured_frames=" + captureFrameCount.get() + "; ai_frames=" + receivedFrames)
        cameraAnalysisUseCase = null
        videoSurfaceView?.holder?.removeCallback(videoSurfaceCallback)
        videoSurfaceView = null
        runCatching {
            cameraExecutor.submit {
                bufferVideoOutput?.close()
                bufferVideoOutput = null
                AppFileLogger.log(this, "buffer_surface_detach", "activityDestroyed")
            }.get(2, TimeUnit.SECONDS)
        }
        displayFrameSubscription?.close()
        displayFrameSubscription = null
        displayFrameSlot.close()
        presentationExecutor.shutdown()
        aiFrameSubscription?.close()
        aiFrameSubscription = null
        cameraProvider?.unbindAll()
        frameProcessor?.close()
        frameProcessor = null
        cameraExecutor.shutdown()
        runCatching { cameraExecutor.awaitTermination(2, TimeUnit.SECONDS) }
        super.onDestroy()
        val nextActivity = pendingCadenceActivityIntent
        if (isFinishing && nextActivity != null) {
            pendingCadenceActivityIntent = null
            Handler(Looper.getMainLooper()).post {
                runCatching {
                    nextActivity.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    applicationContext.startActivity(nextActivity)
                }.onFailure { error ->
                    AppFileLogger.log(applicationContext, "cadence_activity_transition_failed",
                        "error=${error.javaClass.simpleName}:${error.message}", "ERROR")
                }
            }
        }
    }

    @OptIn(ExperimentalGetImage::class)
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
        private val colorMetadata = VideoColorMetadata.fromAndroidDataSpace(
            if (android.os.Build.VERSION.SDK_INT >= 33) image.image?.dataSpace ?: 0 else 0,
            "camera_dataspace_unavailable_bt601_limited_assumption",
        )
        override val colorStandard: Int get() = colorMetadata.standard
        override val fullRange: Boolean get() = colorMetadata.fullRange
        override val colorMetadataSource: String get() = colorMetadata.source

        override fun close() {
            if (released.compareAndSet(false, true)) image.close()
        }
    }
}

private fun Long?.toMillisOrNA(): String =
    this?.let { "%.3f ms".format(Locale.US, it / 1_000_000.0) } ?: "n/a"

private fun Double.formatOrNA(): String =
    if (isNaN()) "n/a" else "%.1f".format(Locale.US, this)


/** Maps source-space detections through the SurfaceControl CENTER_CROP viewport. */
private class DetectionOverlayView(context: Context) : View(context) {
    private val appContext = context.applicationContext
    private var lastGeometrySignature = ""
    private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.GREEN
        style = Paint.Style.STROKE
        strokeWidth = 3f * resources.displayMetrics.density
    }
    private val selectedBoxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFB300.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 5f * resources.displayMetrics.density
    }
    private val roiPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF29B6F6.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * resources.displayMetrics.density
        pathEffect = android.graphics.DashPathEffect(floatArrayOf(8f, 5f), 0f)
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
    private var presentationGeometry: PresentationViewportGeometry? = null
    private var lastOverlayStatsSignature = ""
    private var selectedTrackId: Long? = null
    private var selectedTrackPresent = false
    private var lastRoiSignature = ""

    init {
        isClickable = true
    }

    fun setDetections(detections: List<Detection>, sourceWidth: Int, sourceHeight: Int) {
        this.detections = detections
        this.sourceWidth = sourceWidth
        this.sourceHeight = sourceHeight
        val nowPresent = selectedTrackId != null && detections.any { it.trackId == selectedTrackId }
        if (nowPresent != selectedTrackPresent) {
            selectedTrackPresent = nowPresent
            AppFileLogger.log(
                appContext,
                "video_selected_object_tracking",
                "track_id=${selectedTrackId ?: "none"};present=$nowPresent;detections=${detections.size};source=${sourceWidth}x${sourceHeight}",
                if (nowPresent) "INFO" else "WARN",
            )
        }
        invalidate()
    }

    fun clearSelection(reason: String) {
        val previous = selectedTrackId ?: return
        selectedTrackId = null
        selectedTrackPresent = false
        AppFileLogger.log(
            appContext,
            "video_selected_object_event",
            "event=selection_cleared;reason=$reason;previous_track_id=$previous",
        )
        invalidate()
    }

    fun setPresentationGeometry(geometry: PresentationViewportGeometry?) {
        if (presentationGeometry != geometry) {
            presentationGeometry = geometry
            lastOverlayStatsSignature = ""
            invalidate()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        lastOverlayStatsSignature = ""
        recordOverlayDiagnostics("view_size_changed", 0)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> return true
            MotionEvent.ACTION_UP -> {
                val geometry = presentationGeometry
                if (geometry == null || sourceWidth <= 0 || sourceHeight <= 0) {
                    AppFileLogger.log(appContext, "video_selected_object_event",
                        "event=tap_ignored;reason=geometry_unavailable;view=${width}x${height};source=${sourceWidth}x${sourceHeight}", "WARN")
                    return true
                }
                val hit = detections.mapNotNull { detection ->
                    if (detection.trackId == null) return@mapNotNull null
                    val mapped = mapDetectionBoxToPresentationViewport(
                        detection.box, geometry, sourceWidth, sourceHeight, width, height,
                    ) ?: return@mapNotNull null
                    if (event.x < mapped.left || event.x > mapped.right || event.y < mapped.top || event.y > mapped.bottom) return@mapNotNull null
                    val area = ((mapped.right - mapped.left).coerceAtLeast(0f) * (mapped.bottom - mapped.top).coerceAtLeast(0f)).toDouble()
                    Triple(detection, mapped, area).takeIf { area > 0.0 }
                }.minByOrNull { it.third }
                val previous = selectedTrackId
                selectedTrackId = hit?.first?.trackId
                selectedTrackPresent = hit != null
                val detection = hit?.first
                AppFileLogger.log(
                    appContext,
                    "video_selected_object_event",
                    if (detection == null) {
                        "event=${if (previous == null) "tap_empty" else "selection_cleared"};previous_track_id=${previous ?: "none"};tap=${event.x},${event.y};view=${width}x${height}"
                    } else {
                        "event=selected;previous_track_id=${previous ?: "none"};track_id=${detection.trackId};class_id=${detection.classId};label=${detection.label};confidence=${detection.confidence};box=${detection.box.left},${detection.box.top},${detection.box.right},${detection.box.bottom};mapped_box=${hit?.second?.let { "${it.left},${it.top},${it.right},${it.bottom}" } ?: "UNAVAILABLE"};tap=${event.x},${event.y};view=${width}x${height}"
                    },
                )
                invalidate()
                return true
            }
            MotionEvent.ACTION_CANCEL -> return true
        }
        return true
    }

    private fun recordOverlayDiagnostics(reason: String, mappedCount: Int) {
        val geometry = presentationGeometry
        val signature = "reason=$reason;view=${width}x${height};source=${sourceWidth}x${sourceHeight};" +
            "surfaceView=${geometry?.surfaceViewWidth ?: 0}x${geometry?.surfaceViewHeight ?: 0};" +
            "boxesReceived=${detections.size};boxesMapped=$mappedCount;boxesVisible=$mappedCount;" +
            "boxesNotVisible=${(detections.size - mappedCount).coerceAtLeast(0)};selectedTrackId=${selectedTrackId ?: "none"}"
        if (signature != lastOverlayStatsSignature) {
            lastOverlayStatsSignature = signature
            AppFileLogger.log(appContext, "video_overlay_mapping", signature)
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (sourceWidth <= 0 || sourceHeight <= 0 || width <= 0 || height <= 0) {
            recordOverlayDiagnostics("invalid_view_or_source", 0)
            return
        }
        val geometry = presentationGeometry
        if (geometry == null) {
            recordOverlayDiagnostics("presentation_geometry_missing", 0)
            return
        }
        if (geometry.sourceWidth != sourceWidth || geometry.sourceHeight != sourceHeight ||
            geometry.surfaceViewWidth <= 0 || geometry.surfaceViewHeight <= 0) {
            recordOverlayDiagnostics("source_or_surfaceView_geometry_mismatch", 0)
            return
        }
        val rotationDegrees = geometry.composedRotationDegrees
        val viewScaleX = width.toFloat() / geometry.surfaceViewWidth
        val viewScaleY = height.toFloat() / geometry.surfaceViewHeight
        val signature = "view=${width}x${height};source=${sourceWidth}x${sourceHeight};rotation=$rotationDegrees;" +
            "surfaceView=${geometry.surfaceViewWidth}x${geometry.surfaceViewHeight};" +
            "viewport=${geometry.viewportX},${geometry.viewportY},${geometry.viewportWidth},${geometry.viewportHeight};" +
            "view_scale=$viewScaleX,$viewScaleY;fit=CENTER_CROP"
        if (signature != lastGeometrySignature) {
            lastGeometrySignature = signature
            AppFileLogger.log(appContext, "video_overlay_geometry", signature)
        }

        // Match the exact same bottom-centred crop policy and model input size used by VisDroneDetector.
        val crop = runCatching {
            SourcePixelCrop.bottomCenteredSquare(sourceWidth, sourceHeight, 1024)
        }.getOrNull()
        if (crop != null) {
            val roiBox = NormalizedBox(
                crop.left / sourceWidth.toFloat(),
                crop.top / sourceHeight.toFloat(),
                (crop.left + crop.width) / sourceWidth.toFloat(),
                (crop.top + crop.height) / sourceHeight.toFloat(),
            )
            val mappedRoi = mapDetectionBoxToPresentationViewport(
                roiBox, geometry, sourceWidth, sourceHeight, width, height,
            )
            val roiSignature = "source=${sourceWidth}x${sourceHeight};crop=${crop.left},${crop.top},${crop.width},${crop.height};" +
                "rotation=$rotationDegrees;view=${width}x${height};mapped=${mappedRoi?.let { "${it.left},${it.top},${it.right},${it.bottom}" } ?: "unavailable"}"
            if (roiSignature != lastRoiSignature) {
                lastRoiSignature = roiSignature
                AppFileLogger.log(appContext, "video_detection_roi", "enabled=true;input=1024x1024;$roiSignature")
            }
            if (mappedRoi != null) canvas.drawRect(RectF(mappedRoi.left, mappedRoi.top, mappedRoi.right, mappedRoi.bottom), roiPaint)
        } else {
            if (lastRoiSignature != "unavailable:${sourceWidth}x${sourceHeight}") {
                lastRoiSignature = "unavailable:${sourceWidth}x${sourceHeight}"
                AppFileLogger.log(appContext, "video_detection_roi",
                    "enabled=false;reason=crop_does_not_fit_source;input=1024x1024;source=${sourceWidth}x${sourceHeight}", "WARN")
            }
        }

        var mappedCount = 0
        var selectedMapped: RectF? = null
        detections.forEach { detection ->
            val mapped = mapDetectionBoxToPresentationViewport(
                box = detection.box,
                geometry = geometry,
                sourceWidth = sourceWidth,
                sourceHeight = sourceHeight,
                viewWidth = width,
                viewHeight = height,
            ) ?: return@forEach
            mappedCount++
            if (detection.trackId != null && detection.trackId == selectedTrackId) {
                selectedMapped = RectF(mapped.left, mapped.top, mapped.right, mapped.bottom)
            }
            val left = mapped.left
            val top = mapped.top
            val right = mapped.right
            val bottom = mapped.bottom
            canvas.drawRect(RectF(left, top, right, bottom), boxPaint)
            val icon = when (detection.canonicalClassId) {
                0 -> "👤"
                1 -> "🚲"
                2 -> "🚗"
                else -> "•"
            }
            val label = icon + (detection.trackId?.let { " #$it" } ?: "")
            val textWidth = labelPaint.measureText(label)
            val textHeight = labelPaint.textSize
            val badgeLeft = left.coerceAtMost((width - textWidth - 10f).coerceAtLeast(0f))
            val badgeTop = top.coerceAtMost((height - textHeight - 6f).coerceAtLeast(0f))
            val badge = RectF(badgeLeft, badgeTop, badgeLeft + textWidth + 10f, badgeTop + textHeight + 6f)
            canvas.drawRoundRect(badge, 5f, 5f, labelBackgroundPaint)
            canvas.drawText(label, badgeLeft + 5f, badgeTop + textHeight + 1f, labelPaint)
        }
        selectedMapped?.let { canvas.drawRect(it, selectedBoxPaint) }
        recordOverlayDiagnostics("draw_complete", mappedCount)
    }
}


/**
 * Fixed-capacity presentation latency sample ring.
 *
 * The presentation worker performs only primitive writes; sorting and percentile
 * calculation happen when the diagnostics UI requests a snapshot. "Present" is
 * the successful SurfaceControl buffer submission boundary, not photon time.
 */
private class PresentationLatencyWindow(private val capacity: Int = 512) {
    private val sequence = LongArray(capacity)
    private val sourceTimestampNs = LongArray(capacity)
    private val receivedNs = LongArray(capacity)
    private val submitStartedNs = LongArray(capacity)
    private val submitCompletedNs = LongArray(capacity)
    private val slotSequence = java.util.concurrent.atomic.AtomicLongArray(capacity)
    private val cursor = java.util.concurrent.atomic.AtomicLong(0L)

    fun record(
        frameSequence: Long,
        sourceTimestamp: Long,
        receivedAt: Long,
        startedAt: Long,
        completedAt: Long,
    ) {
        if (receivedAt <= 0L || completedAt < receivedAt) return
        val index = cursor.getAndIncrement()
        val slot = (index % capacity).toInt()
        val publishedVersion = (index + 1L) shl 1
        slotSequence.set(slot, publishedVersion or 1L)
        sequence[slot] = frameSequence
        sourceTimestampNs[slot] = sourceTimestamp
        receivedNs[slot] = receivedAt
        submitStartedNs[slot] = startedAt
        submitCompletedNs[slot] = completedAt
        slotSequence.set(slot, publishedVersion)
    }

    fun snapshot(): String {
        val end = cursor.get()
        val start = (end - capacity).coerceAtLeast(0L)
        val deliveryAges = ArrayList<Double>(capacity)
        val submitTimes = ArrayList<Double>(capacity)
        var valid = 0
        var lastFrameSequence = 0L
        var lastSourceTimestamp = 0L
        for (index in start until end) {
            val slot = (index % capacity).toInt()
            val expectedVersion = (index + 1L) shl 1
            val before = slotSequence.get(slot)
            if (before != expectedVersion) continue
            val received = receivedNs[slot]
            val completed = submitCompletedNs[slot]
            val started = submitStartedNs[slot]
            val frameSequence = sequence[slot]
            val sourceTimestamp = sourceTimestampNs[slot]
            if (slotSequence.get(slot) != before) continue
            if (received <= 0L || completed < received || completed < started) continue
            deliveryAges += (completed - received) / 1_000_000.0
            submitTimes += (completed - started) / 1_000_000.0
            lastFrameSequence = frameSequence
            lastSourceTimestamp = sourceTimestamp
            valid++
        }
        if (valid == 0) return "samples=0"
        deliveryAges.sort()
        submitTimes.sort()
        fun percentile(values: List<Double>, p: Double): Double =
            values[((values.size - 1) * p).toInt().coerceIn(0, values.lastIndex)]
        return String.format(
            Locale.US,
            "samples=%d;receivedToPresentSubmitMs_p50=%.2f_p95=%.2f;presentCallMs_p50=%.2f_p95=%.2f;lastSeq=%d;sourceTs=%d",
            valid,
            percentile(deliveryAges, 0.50),
            percentile(deliveryAges, 0.95),
            percentile(submitTimes, 0.50),
            percentile(submitTimes, 0.95),
            lastFrameSequence,
            lastSourceTimestamp,
        )
    }
}
