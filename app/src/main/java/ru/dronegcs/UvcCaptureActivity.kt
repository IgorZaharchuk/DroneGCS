package ru.dronegcs

import android.content.Context
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.fragment.app.FragmentActivity
import com.jiangdg.ausbc.MultiCameraClient
import com.jiangdg.ausbc.base.CameraFragment
import com.jiangdg.ausbc.callback.ICameraStateCallBack
import com.jiangdg.ausbc.callback.IPreviewDataCallBack
import com.jiangdg.ausbc.camera.bean.CameraRequest
import com.jiangdg.ausbc.widget.AspectRatioTextureView
import java.util.concurrent.atomic.AtomicLong

class UvcCaptureActivity : FragmentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val container = FrameLayout(this).apply {
            id = View.generateViewId()
        }
        setContentView(container)

        if (savedInstanceState == null) {
            supportFragmentManager.beginTransaction()
                .replace(container.id, UvcCaptureFragment())
                .commit()
        }
    }
}

class UvcCaptureFragment : CameraFragment() {
    private lateinit var previewContainer: FrameLayout
    private lateinit var statusText: TextView
    private lateinit var frameStatsText: TextView
    private lateinit var previewView: AspectRatioTextureView

    private val mainHandler = Handler(Looper.getMainLooper())
    private val frameCount = AtomicLong(0)
    private val lastUiUpdate = AtomicLong(0)
    @Volatile private var lastFrameSize = 0
    @Volatile private var lastFrameFormat = "—"
    private var lastDisplayedFrameCount = 0L
    private var lastDisplayedAt = 0L

    private val previewCallback = object : IPreviewDataCallBack {
        override fun onPreviewData(
            data: ByteArray?,
            width: Int,
            height: Int,
            format: IPreviewDataCallBack.DataFormat
        ) {
            if (data == null) return

            frameCount.incrementAndGet()
            lastFrameSize = data.size
            lastFrameFormat = format.name

            val now = SystemClock.elapsedRealtime()
            val previous = lastUiUpdate.get()
            if (now - previous >= 1000 && lastUiUpdate.compareAndSet(previous, now)) {
                mainHandler.post {
                    if (!isAdded || !::frameStatsText.isInitialized) return@post
                    val count = frameCount.get()
                    val elapsed = (now - lastDisplayedAt).coerceAtLeast(1)
                    val fps = if (lastDisplayedAt == 0L) 0.0
                    else (count - lastDisplayedFrameCount) * 1000.0 / elapsed
                    lastDisplayedFrameCount = count
                    lastDisplayedAt = now
                    frameStatsText.text =
                        "Frames: $count  |  FPS: %.1f\nFrame: ${width}×${height}  |  ${lastFrameFormat}  |  ${lastFrameSize} bytes".format(fps)
                }
            }
        }
    }

    override fun getRootView(inflater: LayoutInflater, container: ViewGroup?): View {
        val root = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            setPadding(16, 16, 16, 16)
        }

        statusText = TextView(requireContext()).apply {
            setTextColor(Color.WHITE)
            textSize = 16f
            text = "Waiting for USB permission and UVC camera…"
        }
        frameStatsText = TextView(requireContext()).apply {
            setTextColor(Color.LTGRAY)
            textSize = 13f
            text = "No frames received"
            setPadding(0, 8, 0, 12)
        }
        previewContainer = FrameLayout(requireContext()).apply {
            setBackgroundColor(Color.BLACK)
        }

        root.addView(
            statusText,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        root.addView(
            frameStatsText,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        root.addView(
            previewContainer,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        )
        return root
    }

    override fun getCameraView(): AspectRatioTextureView {
        previewView = AspectRatioTextureView(requireContext())
        return previewView
    }

    override fun getCameraViewContainer(): ViewGroup = previewContainer

    override fun getGravity(): Int = Gravity.CENTER

    override fun getDefaultCamera(): UsbDevice? {
        val usbManager = requireContext().getSystemService(Context.USB_SERVICE) as UsbManager
        return usbManager.deviceList.values.firstOrNull {
            it.vendorId == TARGET_VENDOR_ID && it.productId == TARGET_PRODUCT_ID
        }
    }

    override fun getCameraRequest(): CameraRequest {
        return CameraRequest.Builder()
            .setPreviewWidth(1280)
            .setPreviewHeight(720)
            .setRenderMode(CameraRequest.RenderMode.OPENGL)
            .setPreviewFormat(CameraRequest.PreviewFormat.FORMAT_MJPEG)
            .setRawPreviewData(true)
            .setAudioSource(CameraRequest.AudioSource.NONE)
            .create()
    }

    override fun onCameraState(
        self: MultiCameraClient.ICamera,
        code: ICameraStateCallBack.State,
        msg: String?
    ) {
        when (code) {
            ICameraStateCallBack.State.OPENED -> {
                addPreviewDataCallBack(previewCallback)
                updateStatus("UVC camera opened — receiving frames…")
            }
            ICameraStateCallBack.State.CLOSED -> {
                removePreviewDataCallBack(previewCallback)
                updateStatus("Camera closed")
            }
            ICameraStateCallBack.State.ERROR -> {
                updateStatus("Camera error: ${msg ?: "unknown error"}")
            }
        }
    }

    override fun clear() {
        removePreviewDataCallBack(previewCallback)
        super.clear()
    }

    private fun updateStatus(message: String) {
        mainHandler.post {
            if (isAdded && ::statusText.isInitialized) {
                statusText.text = message
            }
        }
    }

    companion object {
        private const val TARGET_VENDOR_ID = 0x1908
        private const val TARGET_PRODUCT_ID = 0x2311
    }
}
