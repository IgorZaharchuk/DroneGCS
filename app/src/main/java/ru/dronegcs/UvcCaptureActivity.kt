package ru.dronegcs

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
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
    private lateinit var statusText: TextView
    private lateinit var retryButton: android.widget.Button
    private val cameraContainerId = View.generateViewId()
    private var permissionReceiverRegistered = false
    private val permissionAction by lazy { "$packageName.USB_PERMISSION" }
    private val permissionReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context, intent: android.content.Intent) {
            if (intent.action != permissionAction) return
            val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
            if (granted) {
                showCameraFragment()
            } else {
                showPermissionState("USB permission was denied. Tap below to request it again.")
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.statusBarColor = Color.BLACK
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_VISIBLE

        val density = resources.displayMetrics.density
        val horizontalPadding = (24 * density).toInt()
        val baseTopPadding = (24 * density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(horizontalPadding, baseTopPadding, horizontalPadding, horizontalPadding)
            setBackgroundColor(Color.BLACK)
            setOnApplyWindowInsetsListener { view, insets ->
                val statusBarInset = if (android.os.Build.VERSION.SDK_INT >= 30) {
                    insets.getInsets(android.view.WindowInsets.Type.statusBars()).top
                } else {
                    @Suppress("DEPRECATION")
                    insets.systemWindowInsetTop
                }
                view.setPadding(
                    horizontalPadding,
                    baseTopPadding + statusBarInset,
                    horizontalPadding,
                    horizontalPadding
                )
                insets
            }
        }
        statusText = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 16f
        }
        retryButton = android.widget.Button(this).apply {
            text = "Request USB permission"
            setOnClickListener { requestCameraPermission() }
        }
        val container = FrameLayout(this).apply {
            id = cameraContainerId
        }
        root.addView(statusText)
        root.addView(retryButton)
        root.addView(container, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ))
        setContentView(root)

        if (savedInstanceState == null) {
            requestCameraPermission()
        }
    }

    private fun requestCameraPermission() {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            showPermissionState("Camera permission is required for USB video. Tap below to allow it.")
            requestPermissions(arrayOf(Manifest.permission.CAMERA), CAMERA_PERMISSION_REQUEST)
            return
        }
        requestUsbPermission()
    }

    @Deprecated("Use the permission result API")
    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != CAMERA_PERMISSION_REQUEST) return
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            requestUsbPermission()
        } else {
            showPermissionState("Camera permission denied. Allow Camera access in Android app settings, then retry.")
        }
    }

    private fun requestUsbPermission() {
        val usbManager = getSystemService(Context.USB_SERVICE) as UsbManager
        val device = usbManager.deviceList.values.firstOrNull {
            it.vendorId == TARGET_VENDOR_ID && it.productId == TARGET_PRODUCT_ID
        }
        if (device == null) {
            showPermissionState("UVC adapter not found (VID 1908 / PID 2311). Connect the adapter and try again.")
            return
        }

        if (usbManager.hasPermission(device)) {
            showCameraFragment()
            return
        }

        try {
            if (!permissionReceiverRegistered) {
                val filter = android.content.IntentFilter(permissionAction)
                if (android.os.Build.VERSION.SDK_INT >= 33) {
                    registerReceiver(permissionReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
                } else {
                    @Suppress("DEPRECATION")
                    registerReceiver(permissionReceiver, filter)
                }
                permissionReceiverRegistered = true
            }

            val permissionIntent = android.content.Intent(permissionAction).setPackage(packageName)
            val flags = android.app.PendingIntent.FLAG_UPDATE_CURRENT or
                if (android.os.Build.VERSION.SDK_INT >= 31) android.app.PendingIntent.FLAG_MUTABLE else 0
            val pendingIntent = android.app.PendingIntent.getBroadcast(
                this, 19082311, permissionIntent, flags
            )
            showPermissionState("Requesting Android USB permission…")
            usbManager.requestPermission(device, pendingIntent)
        } catch (error: Exception) {
            showPermissionState("USB permission request failed: ${error.javaClass.simpleName}: ${error.message}")
        }
    }

    private fun showCameraFragment() {
        retryButton.visibility = View.GONE
        statusText.text = "USB permission granted. Starting UVC camera…"
        if (supportFragmentManager.findFragmentByTag("uvc-camera") == null) {
            supportFragmentManager.beginTransaction()
                .replace(cameraContainerId, UvcCaptureFragment(), "uvc-camera")
                .commit()
        }
    }

    private fun showPermissionState(message: String) {
        statusText.text = message
        retryButton.visibility = View.VISIBLE
    }

    override fun onDestroy() {
        if (permissionReceiverRegistered) {
            unregisterReceiver(permissionReceiver)
            permissionReceiverRegistered = false
        }
        super.onDestroy()
    }

    companion object {
        private const val CAMERA_PERMISSION_REQUEST = 2311
        private const val TARGET_VENDOR_ID = 0x1908
        private const val TARGET_PRODUCT_ID = 0x2311
    }
}

class UvcCaptureFragment : CameraFragment() {
    private lateinit var previewContainer: FrameLayout
    private lateinit var statusText: TextView
    private lateinit var frameStatsText: TextView
    private lateinit var modesText: TextView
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

            val receivedCount = frameCount.incrementAndGet()
            if (receivedCount == 1L) {
                updateStatus("First UVC frame received")
            }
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
        modesText = TextView(requireContext()).apply {
            setTextColor(Color.LTGRAY)
            textSize = 12f
            text = "Supported UVC modes: waiting for camera open…"
            setPadding(0, 0, 0, 8)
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
            modesText,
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
            .setPreviewWidth(640)
            .setPreviewHeight(480)
            .setRenderMode(CameraRequest.RenderMode.NORMAL)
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
                val supportedModes = getAllPreviewSizes()
                    ?.joinToString(separator = "\n") { size -> "${size.width}×${size.height}" }
                    .orEmpty()
                mainHandler.post {
                    if (::modesText.isInitialized) {
                        modesText.text = if (supportedModes.isBlank()) {
                            "Supported UVC modes: not reported by AUSBC"
                        } else {
                            "Supported MJPEG modes:\n$supportedModes"
                        }
                    }
                }
                updateStatus("UVC camera opened; waiting for first frame…")
                mainHandler.postDelayed({
                    if (isAdded && frameCount.get() == 0L) {
                        updateStatus("Camera opened, but no frames arrived. Check supported modes and format.")
                    }
                }, 5000)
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
