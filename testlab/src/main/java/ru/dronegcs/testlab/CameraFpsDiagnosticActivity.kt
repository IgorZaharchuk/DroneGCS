package ru.dronegcs.testlab

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.os.Bundle
import android.os.SystemClock
import android.util.Range
import android.util.Size
import android.view.ViewGroup
import android.widget.Button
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
import androidx.camera.core.Preview
import androidx.camera.core.UseCase
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import java.util.ArrayDeque
import java.util.LinkedHashMap
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/** Measures sensor cadence and separates Camera2 callback delivery from ImageAnalysis delivery. */
class CameraFpsDiagnosticActivity : ComponentActivity() {
    private lateinit var previewView: PreviewView
    private lateinit var infoView: TextView
    private val cameraExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private var provider: ProcessCameraProvider? = null
    private var diagnosticGeneration = 0L
    @Volatile private var analysisSize: Size? = null
    private var analysisEnabled = false
    private var requestedSize = Size(1920, 1080)
    private var frameCount = 0L
    private var analysisCount = 0L
    @Volatile private var captureCallbackCount = 0L
    @Volatile private var analyzerCallbackCount = 0L
    private var matchedTimestampCount = 0L
    private var lastUiMs = 0L
    private var lastFrameCount = 0L
    private var lastAnalysisCount = 0L
    private var cameraId = "?"
    private var timestampSource = "UNKNOWN"
    private var supportedRanges: List<Range<Int>> = emptyList()
    private var selectedRange: Range<Int>? = null
    @Volatile private var actualRange: Range<Int>? = null
    private var yuvSizes: List<Size> = emptyList()
    private var previewSizes: List<Size> = emptyList()
    private var pipelineMaxDepth: Int? = null
    private val sensorTimestamps = ArrayDeque<Long>(120)
    private val analysisTimestamps = ArrayDeque<Long>(120)
    private val timingLock = Any()
    private val captureStartedTimes = LinkedHashMap<Long, Long>()
    private val captureCallbackTimes = LinkedHashMap<Long, Long>()
    private val analyzerCallbackTimes = LinkedHashMap<Long, Long>()
    private val sensorToCaptureStartedMs = ArrayDeque<Double>(120)
    private val captureStartedToCompletedMs = ArrayDeque<Double>(120)
    private val sensorToCaptureCallbackMs = ArrayDeque<Double>(120)
    private val captureCallbackToAnalyzerMs = ArrayDeque<Double>(120)
    private val sensorToAnalyzerMs = ArrayDeque<Double>(120)
    private val exposureTimeMs = ArrayDeque<Double>(120)
    private val frameDurationMs = ArrayDeque<Double>(120)
    private val rollingShutterSkewMs = ArrayDeque<Double>(120)
    private val pipelineDepthSamples = ArrayDeque<Double>(120)

    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) bindCamera() else infoView.text = "Camera permission denied"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        previewView = PreviewView(this).apply { scaleType = PreviewView.ScaleType.FILL_CENTER }
        infoView = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 10f
            setPadding(10, 8, 10, 8)
            setBackgroundColor(0xCC000000.toInt())
            typeface = android.graphics.Typeface.MONOSPACE
            text = "Camera FPS diagnostic — choose a mode"
        }
        val controls = LinearLayout(this).apply {
            addView(button("Preview only") { analysisEnabled = false; bindCamera() }, weight())
            addView(button("Preview + Analysis") { analysisEnabled = true; bindCamera() }, weight())
        }
        val sizes = LinearLayout(this).apply {
            addView(button("1920×1080") { requestedSize = Size(1920, 1080); bindCamera() }, weight())
            addView(button("Stop") { stopCamera() }, weight())
        }
        val copyControls = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.END
            addView(button("Копировать панель") { copyDiagnostics() })
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(controls)
            addView(sizes)
            addView(copyControls)
            addView(previewView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(infoView)
        }
        setContentView(root)
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            bindCamera()
        } else permission.launch(Manifest.permission.CAMERA)
    }

    private fun button(label: String, action: () -> Unit) = Button(this).apply {
        text = label
        textSize = 10f
        setOnClickListener { action() }
    }

    private fun weight() = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)

    private fun copyDiagnostics() {
        val text = infoView.text?.toString().orEmpty()
        if (text.isBlank()) return
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("Camera FPS diagnostics", text))
        Toast.makeText(this, "Диагностика скопирована", Toast.LENGTH_SHORT).show()
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun bindCamera() {
        val generation = ++diagnosticGeneration
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                if (generation != diagnosticGeneration || isFinishing) return@addListener
                val cameraProvider = future.get()
                provider = cameraProvider
                cameraProvider.unbindAll()
                resetMeasurements()
                val cameraInfo = cameraProvider.availableCameraInfos.firstOrNull {
                    it.lensFacing == CameraSelector.LENS_FACING_BACK
                } ?: error("Back camera unavailable")
                val camera2Info = Camera2CameraInfo.from(cameraInfo)
                cameraId = camera2Info.cameraId
                timestampSource = when (camera2Info.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE)) {
                    CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME -> "REALTIME"
                    CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_UNKNOWN -> "UNKNOWN"
                    else -> "UNAVAILABLE"
                }
                supportedRanges = camera2Info.getCameraCharacteristic(
                    CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES
                )?.toList().orEmpty()
                selectedRange = supportedRanges.firstOrNull { it.lower == 60 && it.upper == 60 }
                    ?: error("Camera does not advertise an exact 60 FPS AE range: $supportedRanges")
                val streamMap = camera2Info.getCameraCharacteristic(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                yuvSizes = streamMap?.getOutputSizes(android.graphics.ImageFormat.YUV_420_888)?.toList().orEmpty()
                previewSizes = streamMap?.getOutputSizes(SurfaceTexture::class.java)?.toList().orEmpty()
                pipelineMaxDepth = camera2Info.getCameraCharacteristic(CameraCharacteristics.REQUEST_PIPELINE_MAX_DEPTH)?.toInt()

                val selector = ResolutionSelector.Builder().setResolutionStrategy(
                    ResolutionStrategy(requestedSize, ResolutionStrategy.FALLBACK_RULE_NONE)
                ).build()
                val previewBuilder = Preview.Builder().setResolutionSelector(selector)
                selectedRange?.let(previewBuilder::setTargetFrameRate)
                Camera2Interop.Extender(previewBuilder).setSessionCaptureCallback(
                    object : CameraCaptureSession.CaptureCallback() {
                        override fun onCaptureStarted(
                            session: CameraCaptureSession,
                            request: CaptureRequest,
                            timestamp: Long,
                            frameNumber: Long,
                        ) {
                            val callbackNs = SystemClock.elapsedRealtimeNanos()
                            if (timestampSource == "REALTIME") {
                                synchronized(timingLock) {
                                    addSample(sensorToCaptureStartedMs, (callbackNs - timestamp) / 1_000_000.0)
                                    captureStartedTimes[timestamp] = callbackNs
                                    trimPendingLocked()
                                }
                            }
                        }

                        override fun onCaptureCompleted(
                            session: CameraCaptureSession,
                            request: CaptureRequest,
                            result: TotalCaptureResult
                        ) {
                            captureCallbackCount++
                            val callbackNs = SystemClock.elapsedRealtimeNanos()
                            result.get(CaptureResult.SENSOR_TIMESTAMP)?.let { timestamp ->
                                synchronized(sensorTimestamps) {
                                    if (sensorTimestamps.size == 120) sensorTimestamps.removeFirst()
                                    sensorTimestamps.addLast(timestamp)
                                    frameCount++
                                }
                                if (timestampSource == "REALTIME") {
                                    synchronized(timingLock) {
                                        // Measure capture-result dispatch independently of ImageAnalysis.
                                        addSample(sensorToCaptureCallbackMs, (callbackNs - timestamp) / 1_000_000.0)
                                        captureCallbackTimes[timestamp] = callbackNs
                                        captureStartedTimes.remove(timestamp)?.let { startedNs ->
                                            addSample(captureStartedToCompletedMs, (callbackNs - startedNs) / 1_000_000.0)
                                        }
                                        matchTimestampsLocked(timestamp)
                                        trimPendingLocked()
                                    }
                                }
                            }
                            synchronized(timingLock) {
                                result.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { addSample(exposureTimeMs, it / 1_000_000.0) }
                                result.get(CaptureResult.SENSOR_FRAME_DURATION)?.let { addSample(frameDurationMs, it / 1_000_000.0) }
                                result.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW)?.let { addSample(rollingShutterSkewMs, it / 1_000_000.0) }
                                result.get(CaptureResult.REQUEST_PIPELINE_DEPTH)?.let { addSample(pipelineDepthSamples, it.toDouble()) }
                            }
                            actualRange = result.get(CaptureResult.CONTROL_AE_TARGET_FPS_RANGE)
                        }
                    }
                )
                val preview = previewBuilder.build().also { it.surfaceProvider = previewView.surfaceProvider }
                val selectedCamera = CameraSelector.Builder().addCameraFilter { infos ->
                    infos.filter { Camera2CameraInfo.from(it).cameraId == cameraId }
                }.build()
                val useCases = mutableListOf<UseCase>(preview)
                if (analysisEnabled) {
                    val analysis = ImageAnalysis.Builder()
                        .setResolutionSelector(selector)
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .build()
                    analysis.setAnalyzer(cameraExecutor) { image ->
                        analyzerCallbackCount++
                        val callbackNs = SystemClock.elapsedRealtimeNanos()
                        val timestamp = image.imageInfo.timestamp
                        synchronized(analysisTimestamps) {
                            if (analysisTimestamps.size == 120) analysisTimestamps.removeFirst()
                            analysisTimestamps.addLast(timestamp)
                            analysisCount++
                            analysisSize = Size(image.width, image.height)
                        }
                        if (timestampSource == "REALTIME") {
                            synchronized(timingLock) {
                                analyzerCallbackTimes[timestamp] = callbackNs
                                matchTimestampsLocked(timestamp)
                                trimPendingLocked()
                            }
                        }
                        image.close()
                    }
                    useCases += analysis
                }
                cameraProvider.bindToLifecycle(this, selectedCamera, *useCases.toTypedArray())
                val actualPreviewSize = preview.resolutionInfo?.resolution
                    ?: error("CameraX did not report the negotiated Preview resolution")
                val actualAnalysisSize = if (analysisEnabled) {
                    useCases.filterIsInstance<ImageAnalysis>().first().resolutionInfo?.resolution
                        ?: error("CameraX did not report the negotiated Analysis resolution")
                } else null
                check(actualPreviewSize == Size(1920, 1080) &&
                    (!analysisEnabled || actualAnalysisSize == Size(1920, 1080))) {
                    "Strict 1080p60 profile unavailable: Preview=$actualPreviewSize, Analysis=$actualAnalysisSize, AE range=$selectedRange"
                }
                infoView.text = report("Starting", actualPreviewSize.toString())
                previewView.postDelayed(object : Runnable {
                    override fun run() {
                        if (generation != diagnosticGeneration || isFinishing || provider == null) return
                        val now = SystemClock.elapsedRealtime()
                        val frames = synchronized(sensorTimestamps) { frameCount }
                        val analyses = synchronized(analysisTimestamps) { analysisCount }
                        val elapsed = (now - lastUiMs).coerceAtLeast(1)
                        val sensorFps = (frames - lastFrameCount) * 1000.0 / elapsed
                        val analysisFps = (analyses - lastAnalysisCount) * 1000.0 / elapsed
                        lastUiMs = now
                        lastFrameCount = frames
                        lastAnalysisCount = analyses
                        val status = String.format(Locale.US, "Sensor %.1f FPS | Analysis %.1f FPS", sensorFps, analysisFps)
                        infoView.text = report(status, preview.resolutionInfo?.resolution?.toString() ?: "pending")
                        previewView.postDelayed(this, 1000)
                    }
                }, 1000)
            } catch (error: Exception) {
                infoView.text = "Camera diagnostic failed: " + error.javaClass.simpleName + ": " + error.message
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun matchTimestampsLocked(timestamp: Long) {
        val captureNs = captureCallbackTimes[timestamp] ?: return
        val analyzerNs = analyzerCallbackTimes[timestamp] ?: return
        captureCallbackTimes.remove(timestamp)
        analyzerCallbackTimes.remove(timestamp)
        matchedTimestampCount++
        // Signed delta: a negative value means ImageAnalysis delivered the frame
        // before CameraX dispatched the corresponding Camera2 capture callback.
        addSample(captureCallbackToAnalyzerMs, (analyzerNs - captureNs) / 1_000_000.0)
        addSample(sensorToAnalyzerMs, (analyzerNs - timestamp) / 1_000_000.0)
    }

    private fun trimPendingLocked() {
        while (captureStartedTimes.size > 240) captureStartedTimes.remove(captureStartedTimes.keys.first())
        while (captureCallbackTimes.size > 240) captureCallbackTimes.remove(captureCallbackTimes.keys.first())
        while (analyzerCallbackTimes.size > 240) analyzerCallbackTimes.remove(analyzerCallbackTimes.keys.first())
    }

    private fun addSample(queue: ArrayDeque<Double>, value: Double) {
        if (!value.isFinite()) return
        if (queue.size == 120) queue.removeFirst()
        queue.addLast(value)
    }

    private fun report(status: String, actualSize: String): String = buildString {
        appendLine("Camera FPS Diagnostic — " + status)
        appendLine("Camera ID=" + cameraId + " facing=BACK")
        appendLine("Requested=" + requestedSize + " Preview actual=" + actualSize)
        appendLine("Mode=" + if (analysisEnabled) "Preview + YUV Analysis" else "Preview only")
        appendLine("Analysis actual=" + (analysisSize?.toString() ?: "not active"))
        appendLine("Timestamp source=" + timestampSource)
        appendLine("AE ranges=" + supportedRanges.joinToString())
        appendLine("Requested range=" + (selectedRange ?: "none reaching 60") + " result=" + actualRange)
        appendLine("Sensor timestamp intervals: " + formatStats(intervals(sensorTimestamps)))
        appendLine("Analysis timestamp intervals: " + formatStats(intervals(analysisTimestamps)))
        val timing = synchronized(timingLock) {
            listOf(
                sensorToCaptureStartedMs.toList(),
                captureStartedToCompletedMs.toList(),
                sensorToCaptureCallbackMs.toList(),
                captureCallbackToAnalyzerMs.toList(),
                sensorToAnalyzerMs.toList(),
                exposureTimeMs.toList(),
                frameDurationMs.toList(),
                rollingShutterSkewMs.toList(),
                pipelineDepthSamples.toList(),
            )
        }
        appendLine("Camera2 capture callbacks: " + captureCallbackCount)
        appendLine("ImageAnalysis callbacks: " + analyzerCallbackCount)
        appendLine("Matched timestamp pairs: " + matchedTimestampCount)
        if (timestampSource == "REALTIME") {
            appendLine("Sensor→onCaptureStarted callback: " + formatStats(timing[0]))
            appendLine("CaptureStarted→onCaptureCompleted: " + formatStats(timing[1]))
            appendLine("Sensor→onCaptureCompleted callback: " + formatStats(timing[2]))
            appendLine("Analyzer vs Camera2 completed callback (signed): " + if (analysisEnabled) formatStats(timing[3]) else "n/a (Preview only)")
            appendLine("Sensor→Analyzer total: " + if (analysisEnabled) formatStats(timing[4]) else "n/a (Preview only)")
            appendLine("Exposure time: " + formatStats(timing[5]))
            appendLine("Sensor frame duration: " + formatStats(timing[6]))
            appendLine("Rolling shutter skew: " + formatStats(timing[7]))
            appendLine("Request pipeline depth (stages): " + formatCountStats(timing[8]) + " | max=" + (pipelineMaxDepth?.toString() ?: "n/a"))
        } else {
            appendLine("Callback latency split: n/a (sensor clock is not REALTIME)")
        }
        appendLine("YUV sizes >=720p=" + yuvSizes.filter { it.width >= 1280 }.sortedByDescending { it.width * it.height }.take(12).joinToString())
        appendLine("Preview sizes >=720p=" + previewSizes.filter { it.width >= 1280 }.sortedByDescending { it.width * it.height }.take(12).joinToString())
        append("Run each mode for 15 seconds; stop before switching.")
    }

    private fun intervals(queue: ArrayDeque<Long>): List<Double> = synchronized(queue) {
        queue.toList().zipWithNext { a, b -> (b - a) / 1_000_000.0 }.filter { it > 0.0 }
    }

    private fun formatStats(values: List<Double>): String {
        if (values.isEmpty()) return "warming up"
        val sorted = values.sorted()
        return String.format(Locale.US, "n=%d mean=%.2fms p95=%.2fms", values.size, values.average(), sorted[((sorted.size - 1) * 0.95).toInt()])
    }

    private fun formatCountStats(values: List<Double>): String {
        if (values.isEmpty()) return "warming up"
        val sorted = values.sorted()
        return String.format(Locale.US, "n=%d mean=%.2f p95=%.2f", values.size, values.average(), sorted[((sorted.size - 1) * 0.95).toInt()])
    }

    private fun resetMeasurements() {
        captureCallbackCount = 0
        analyzerCallbackCount = 0
        synchronized(sensorTimestamps) { sensorTimestamps.clear(); frameCount = 0 }
        synchronized(analysisTimestamps) { analysisTimestamps.clear(); analysisCount = 0 }
        synchronized(timingLock) {
            captureStartedTimes.clear()
            captureCallbackTimes.clear()
            analyzerCallbackTimes.clear()
            sensorToCaptureStartedMs.clear()
            captureStartedToCompletedMs.clear()
            sensorToCaptureCallbackMs.clear()
            captureCallbackToAnalyzerMs.clear()
            sensorToAnalyzerMs.clear()
            exposureTimeMs.clear()
            frameDurationMs.clear()
            rollingShutterSkewMs.clear()
            pipelineDepthSamples.clear()
            matchedTimestampCount = 0
        }
        analysisSize = null
        lastUiMs = SystemClock.elapsedRealtime()
        lastFrameCount = 0
        lastAnalysisCount = 0
    }

    private fun stopCamera() {
        diagnosticGeneration++
        provider?.unbindAll()
        provider = null
        infoView.text = "Camera stopped"
    }

    override fun onDestroy() {
        stopCamera()
        cameraExecutor.shutdown()
        super.onDestroy()
    }
}
