package ru.dronegcs

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.SystemClock
import android.util.Size
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import ru.dronegcs.ai.core.Detector
import ru.dronegcs.ai.core.FramePlane
import ru.dronegcs.ai.core.InferenceResult
import ru.dronegcs.ai.core.LatestFrameProcessor
import ru.dronegcs.ai.core.PixelFormat
import ru.dronegcs.ai.core.VideoFrame
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Temporary phone-camera input for validating the source-independent AI frame path.
 * This intentionally uses a probe detector: no model/backend is loaded yet.
 */
class CameraAiTestActivity : ComponentActivity() {
    private lateinit var previewView: PreviewView
    private lateinit var statusView: TextView
    private val cameraExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private var frameProcessor: LatestFrameProcessor? = null
    private var cameraProvider: ProcessCameraProvider? = null
    private var receivedFrames = 0L
    private var lastUpdateMs = 0L
    private var lastCount = 0L

    private val permissionRequest =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) startCamera()
            else statusView.text = "Camera permission denied."
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        previewView = PreviewView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }
        statusView = TextView(this).apply {
            text = "Phone camera input test\nNo AI model loaded — checking frame delivery only."
            setPadding(16, 12, 16, 16)
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(previewView)
            addView(statusView)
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

    private fun startCamera() {
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            try {
                val provider = providerFuture.get()
                cameraProvider = provider

                // Request Full HD for both use cases. CameraX may negotiate a lower
                // size when the camera cannot provide this combination concurrently.
                val fullHdSelector = ResolutionSelector.Builder()
                    .setResolutionStrategy(
                        ResolutionStrategy(
                            Size(1920, 1080),
                            ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER,
                        )
                    )
                    .build()

                val preview = Preview.Builder()
                    .setResolutionSelector(fullHdSelector)
                    .build().also {
                    it.surfaceProvider = previewView.surfaceProvider
                }
                val analysis = ImageAnalysis.Builder()
                    .setResolutionSelector(fullHdSelector)
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()

                frameProcessor = LatestFrameProcessor(
                    detector = FrameIngressProbe(),
                    onResult = { result ->
                        receivedFrames++
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastUpdateMs >= 500) {
                            val fps = (receivedFrames - lastCount) * 1000.0 /
                                (now - lastUpdateMs).coerceAtLeast(1)
                            lastCount = receivedFrames
                            lastUpdateMs = now
                            runOnUiThread {
                                statusView.text =
                                    "Phone camera input test\n" +
                                    "Frames: $receivedFrames  |  Pipeline: %.1f FPS\n".format(fps) +
                                    "Frame: ${result.sourceWidth}×${result.sourceHeight}\n" +
                                    "Model: not loaded — this screen tests frame delivery only."
                            }
                        }
                    },
                    onError = { error ->
                        runOnUiThread {
                            statusView.text = "AI frame pipeline error: ${error.message}"
                        }
                    },
                )

                analysis.setAnalyzer(cameraExecutor) { image ->
                    val processor = frameProcessor
                    if (processor == null) image.close()
                    else processor.submit(CameraXVideoFrame(image))
                }

                provider.unbindAll()
                provider.bindToLifecycle(
                    this,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview,
                    analysis,
                )
                statusView.text = "Starting phone camera…\nRequested: 1920×1080 (actual size will be reported below)."
            } catch (error: Exception) {
                statusView.text = "Camera start failed: ${error.message}"
            }
        }, ContextCompat.getMainExecutor(this))
    }

    override fun onDestroy() {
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
        override val pixelFormat: PixelFormat = PixelFormat.YUV_420_888
        override val timestampNs: Long get() = image.imageInfo.timestamp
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

    private class FrameIngressProbe : Detector {
        override val backendName: String = "CameraX frame-ingress probe"
        override fun initialize() = Unit

        override fun detect(frame: VideoFrame): InferenceResult {
            val started = SystemClock.elapsedRealtimeNanos()
            // No model or pixel processing: validate ownership, timestamps and frame delivery.
            val completed = SystemClock.elapsedRealtimeNanos()
            return InferenceResult(
                frameTimestampNs = frame.timestampNs,
                inferenceStartedNs = started,
                inferenceCompletedNs = completed,
                detections = emptyList(),
                sourceWidth = frame.width,
                sourceHeight = frame.height,
            )
        }

        override fun close() = Unit
    }
}
