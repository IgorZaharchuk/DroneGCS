package ru.dronegcs

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.SystemClock
import android.util.Size
import android.graphics.Color
import android.graphics.Typeface
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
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
import ru.dronegcs.ai.backend.litert.Yolo11nLiteRtDetector
import ru.dronegcs.ai.core.FramePlane
import ru.dronegcs.ai.core.LatestFrameProcessor
import ru.dronegcs.ai.core.PixelFormat
import ru.dronegcs.ai.core.VideoFrame
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Temporary phone-camera input for validating real YOLO inference independently
 * from the HDMI/UVC path. Preview and analysis remain separate CameraX use cases.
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
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }
        statusView = TextView(this).apply {
            text = "Phone camera AI test\\nLoading YOLO11n COCO / LiteRT CPU…"
            setTextColor(Color.WHITE)
            textSize = 10f
            typeface = Typeface.MONOSPACE
            includeFontPadding = false
            maxLines = 14
            setPadding(12, 9, 12, 9)
            setBackgroundColor(0xB3000000.toInt())
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL,
            ).apply {
                setMargins(8, (64 * resources.displayMetrics.density).toInt(), 8, 0)
            }
        }
        val root = FrameLayout(this).apply {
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
                    detector = Yolo11nLiteRtDetector(this),
                    onResult = { result ->
                        receivedFrames++
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastUpdateMs >= 500) {
                            val fps = (receivedFrames - lastCount) * 1000.0 /
                                (now - lastUpdateMs).coerceAtLeast(1)
                            lastCount = receivedFrames
                            lastUpdateMs = now
                            val inferenceMs =
                                (result.inferenceCompletedNs - result.inferenceStartedNs) / 1_000_000.0
                            val detections = result.detections
                            val previewText = detections.take(5).joinToString(", ") {
                                "${it.label} ${(it.confidence * 100).toInt()}%"
                            }.ifEmpty { "none" }
                            runOnUiThread {
                                statusView.text =
                                    "Phone camera AI test\n" +
                                    "Frames: $receivedFrames  |  Inference: %.1f FPS\n".format(fps) +
                                    "Frame: ${result.sourceWidth}×${result.sourceHeight}\n" +
                                    "YOLO11n / LiteRT CPU: %.1f ms\n".format(inferenceMs) +
                                    "Objects: ${detections.size}\n$previewText\n" +
                                    (result.diagnostics ?: "No backend diagnostics")
                            }
                        }
                    },
                    onError = { error ->
                        runOnUiThread {
                            statusView.text = "YOLO / LiteRT error: ${error.message}"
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
                statusView.text =
                    "Phone camera AI test\nLoading YOLO11n COCO / LiteRT CPU…\n" +
                    "Requested: 1920×1080 (actual size will be reported below)."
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
}
