package ru.dronegcs

import android.Manifest
import android.content.Context
import android.content.ClipData
import android.content.ClipboardManager
import android.content.pm.PackageManager
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.graphics.Color
import android.os.Bundle
import android.os.BatteryManager
import android.os.PowerManager
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.ScrollView
import android.widget.Toast
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import androidx.fragment.app.FragmentActivity
import androidx.activity.result.contract.ActivityResultContracts
import com.jiangdg.ausbc.MultiCameraClient
import com.jiangdg.ausbc.base.CameraFragment
import com.jiangdg.ausbc.camera.CameraUVC
import com.jiangdg.ausbc.callback.ICameraStateCallBack
import com.jiangdg.ausbc.callback.IPreviewDataCallBack
import com.jiangdg.uvc.IRawFrameCallback
import com.jiangdg.ausbc.camera.bean.CameraRequest
import com.jiangdg.ausbc.widget.AspectRatioTextureView
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.ArrayDeque
import java.util.Locale
import ru.dronegcs.ai.backend.litert.VisDroneDetector
import ru.dronegcs.ai.core.AdaptiveCvCadenceController
import ru.dronegcs.ai.core.FramePlane
import ru.dronegcs.ai.core.LatestFrameProcessor
import ru.dronegcs.ai.core.PixelFormat
import ru.dronegcs.ai.core.VideoFrame
import java.nio.ByteBuffer

private const val USB_VIDEO_CLASS = 0x0E
private const val USB_VIDEO_STREAMING_SUBCLASS = 0x02

private fun isUvcVideoDevice(device: UsbDevice): Boolean {
    return (0 until device.interfaceCount).any { index ->
        val usbInterface = device.getInterface(index)
        usbInterface.interfaceClass == USB_VIDEO_CLASS &&
            usbInterface.interfaceSubclass == USB_VIDEO_STREAMING_SUBCLASS
    }
}

class UvcCaptureActivity : FragmentActivity() {
    private lateinit var statusText: TextView
    private lateinit var retryButton: Button
    private lateinit var statusOverlay: LinearLayout
    private val cameraContainerId = View.generateViewId()
    private var permissionReceiverRegistered = false
    private val permissionAction by lazy { "$packageName.USB_PERMISSION" }
    private val preferences by lazy {
        getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
    }

    private var usbLifecycleReceiverRegistered = false
    private var reconnectGeneration = 0
    private var activeUsbDeviceId: Int? = null
    private var pendingFormatRetry: Runnable? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var lastThermalStatus: Int? = null
    private val thermalLogTask = object : Runnable {
        override fun run() {
            if (isFinishing || isDestroyed) return
            logThermalSnapshot()
            mainHandler.postDelayed(this, 5_000L)
        }
    }

    private val permissionReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context, intent: android.content.Intent) {
            if (intent.action != permissionAction) return
            val requestGeneration = intent.getIntExtra(EXTRA_SESSION_GENERATION, -1)
            val requestedDeviceId = intent.getIntExtra(EXTRA_DEVICE_ID, -1)
            if (requestGeneration != reconnectGeneration) return

            val usbManager = getSystemService(Context.USB_SERVICE) as UsbManager
            val currentDevice = usbManager.deviceList.values.firstOrNull {
                it.deviceId == requestedDeviceId && isUvcVideoDevice(it)
            }
            if (currentDevice == null) {
                showPermissionState("USB device disconnected before permission was granted.")
                return
            }

            val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
            if (granted && usbManager.hasPermission(currentDevice)) {
                showCameraFragment(requestGeneration, requestedDeviceId)
            } else {
                showPermissionState("USB permission denied. Connect the capture device and retry.")
            }
        }
    }
    private val usbLifecycleReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val device = getUsbDeviceExtra(intent) ?: return
            if (!isUvcVideoDevice(device)) return

            when (intent.action) {
                UsbManager.ACTION_USB_DEVICE_DETACHED -> handleUvcDeviceDetached()
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> scheduleUvcReconnect()
            }
        }
    }

    private fun scheduleUvcReconnect() {
        val generation = ++reconnectGeneration

        fun checkForDevice(attempt: Int) {
            if (generation != reconnectGeneration || isFinishing || isDestroyed ||
                !usbLifecycleReceiverRegistered
            ) return

            val usbManager = getSystemService(Context.USB_SERVICE) as UsbManager
            val device = usbManager.deviceList.values.firstOrNull(::isUvcVideoDevice)
            if (device != null) {
                // A detach/attach cycle requires a fresh AUSBC session and fresh USB permission check.
                val oldFragment = supportFragmentManager.findFragmentByTag(CAMERA_TAG)
                if (oldFragment != null) {
                    supportFragmentManager.beginTransaction()
                        .remove(oldFragment)
                        .commitNowAllowingStateLoss()
                }
                requestCameraPermission()
                return
            }

            if (attempt < 20) {
                mainHandler.postDelayed({ checkForDevice(attempt + 1) }, 300)
            } else {
                showPermissionState("USB device did not become available. Connect it and tap Retry detection.")
            }
        }

        mainHandler.postDelayed({ checkForDevice(0) }, 250)
    }

    private fun getUsbDeviceExtra(intent: Intent): UsbDevice? {
        return if (android.os.Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
        }
    }

    override fun onStart() {
        super.onStart()
        if (!usbLifecycleReceiverRegistered) {
            val filter = android.content.IntentFilter().apply {
                addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
                addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            }
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                registerReceiver(usbLifecycleReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                registerReceiver(usbLifecycleReceiver, filter)
            }
            usbLifecycleReceiverRegistered = true
        }
        DeviceTelemetryManager.start(this)
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            (getSystemService(Context.POWER_SERVICE) as PowerManager)
                .addThermalStatusListener(mainExecutor, thermalStatusListener)
        }
        mainHandler.removeCallbacks(thermalLogTask)
        logThermalSnapshot()
        mainHandler.postDelayed(thermalLogTask, 5_000L)
    }

    private val thermalStatusListener = PowerManager.OnThermalStatusChangedListener { status ->
        val name = when (status) {
            PowerManager.THERMAL_STATUS_NONE -> "NONE"
            PowerManager.THERMAL_STATUS_LIGHT -> "LIGHT"
            PowerManager.THERMAL_STATUS_MODERATE -> "MODERATE"
            PowerManager.THERMAL_STATUS_SEVERE -> "SEVERE"
            PowerManager.THERMAL_STATUS_CRITICAL -> "CRITICAL"
            PowerManager.THERMAL_STATUS_EMERGENCY -> "EMERGENCY"
            PowerManager.THERMAL_STATUS_SHUTDOWN -> "SHUTDOWN"
            else -> "UNKNOWN"
        }
        lastThermalStatus = status
        AppFileLogger.log(
            this, "device_thermal_change",
            "thermal_status=$name($status);source=PowerManagerListener;event=immediate",
            if (status >= PowerManager.THERMAL_STATUS_SEVERE) "WARN" else "INFO",
        )
    }

    private fun logThermalSnapshot() {
        if (!AppFileLogger.isEnabled(this)) return
        val batteryIntent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val batteryTenthsC = batteryIntent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
            ?: Int.MIN_VALUE
        val batteryC = if (batteryTenthsC != Int.MIN_VALUE) {
            "%.1f".format(java.util.Locale.US, batteryTenthsC / 10.0)
        } else "unavailable"
        val thermalStatus = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            (getSystemService(Context.POWER_SERVICE) as PowerManager).currentThermalStatus
        } else -1
        val thermalName = when (thermalStatus) {
            PowerManager.THERMAL_STATUS_NONE -> "NONE"
            PowerManager.THERMAL_STATUS_LIGHT -> "LIGHT"
            PowerManager.THERMAL_STATUS_MODERATE -> "MODERATE"
            PowerManager.THERMAL_STATUS_SEVERE -> "SEVERE"
            PowerManager.THERMAL_STATUS_CRITICAL -> "CRITICAL"
            PowerManager.THERMAL_STATUS_EMERGENCY -> "EMERGENCY"
            PowerManager.THERMAL_STATUS_SHUTDOWN -> "SHUTDOWN"
            else -> "UNKNOWN"
        }
        val changed = lastThermalStatus != thermalStatus
        lastThermalStatus = thermalStatus
        AppFileLogger.log(
            this, "device_thermal",
            "thermal_status=$thermalName($thermalStatus);battery_temp_c=$batteryC;sample_interval_s=5;status_changed=$changed",
            if (thermalStatus >= PowerManager.THERMAL_STATUS_SEVERE) "WARN" else "INFO",
        )
    }

    override fun onResume() {
        super.onResume()
        reconcileUsbSession()
    }

    override fun onStop() {
        mainHandler.removeCallbacks(thermalLogTask)
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            (getSystemService(Context.POWER_SERVICE) as PowerManager)
                .removeThermalStatusListener(thermalStatusListener)
        }
        DeviceTelemetryManager.stop()
        if (usbLifecycleReceiverRegistered) {
            unregisterReceiver(usbLifecycleReceiver)
            usbLifecycleReceiverRegistered = false
        }
        super.onStop()
    }

    private fun reconcileUsbSession() {
        if (!::statusOverlay.isInitialized || isFinishing || isDestroyed) return
        val usbManager = getSystemService(Context.USB_SERVICE) as UsbManager
        val currentDevice = usbManager.deviceList.values.firstOrNull(::isUvcVideoDevice)
        val currentId = currentDevice?.deviceId
        val fragment = supportFragmentManager.findFragmentByTag(CAMERA_TAG)

        if (activeUsbDeviceId != null && currentId != activeUsbDeviceId) {
            invalidatePendingCameraWork()
            if (fragment != null) {
                supportFragmentManager.beginTransaction()
                    .remove(fragment)
                    .commitNowAllowingStateLoss()
            }
            activeUsbDeviceId = null
            if (currentDevice == null) {
                showPermissionState("USB capture device is not connected.")
            } else {
                requestCameraPermission()
            }
        } else if (activeUsbDeviceId == null && currentDevice != null &&
            fragment == null && statusOverlay.visibility == View.GONE
        ) {
            requestCameraPermission()
        }
    }

    private fun invalidatePendingCameraWork() {
        reconnectGeneration++
        pendingFormatRetry?.let(mainHandler::removeCallbacks)
        pendingFormatRetry = null
    }

    private fun handleUvcDeviceDetached() {
        AppFileLogger.log(this, "uvc_device_detached", "active_device_id=$activeUsbDeviceId", "WARN")
        invalidatePendingCameraWork()
        activeUsbDeviceId = null
        val cameraFragment = supportFragmentManager.findFragmentByTag(CAMERA_TAG)
        if (cameraFragment != null) {
            supportFragmentManager.beginTransaction()
                .remove(cameraFragment)
                .commitNowAllowingStateLoss()
        }
        showPermissionState("USB capture device disconnected. UVC stream stopped; camera resources released.")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppFileLogger.log(this, "uvc_activity_lifecycle", "state=created")

        applyImmersiveMode()

        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }

        // Keep the camera host edge-to-edge; permission/status UI is only an overlay.
        val container = FrameLayout(this).apply { id = cameraContainerId }
        root.addView(container, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        ))

        statusText = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 15f
            text = "Detecting USB video capture device…"
        }
        retryButton = Button(this).apply {
            text = "Retry detection"
            setOnClickListener { requestCameraPermission() }
        }
        statusOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setBackgroundColor(Color.argb(190, 0, 0, 0))
            addView(statusText)
            addView(retryButton)
        }
        root.addView(statusOverlay, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP
        ).apply {
            setMargins(dp(8), dp(8), dp(8), 0)
        })
        setContentView(root)

        if (savedInstanceState == null) requestCameraPermission()
    }

    private fun applyImmersiveMode() {
        window.statusBarColor = Color.BLACK
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility =
            View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyImmersiveMode()
    }

    private fun requestCameraPermission() {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            showPermissionState("Camera permission is required for USB video. Allow it to continue.")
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
            showPermissionState("Camera permission denied. Allow Camera access in Android settings, then retry.")
        }
    }

    private fun requestUsbPermission() {
        val requestGeneration = reconnectGeneration
        val usbManager = getSystemService(Context.USB_SERVICE) as UsbManager
        val device = usbManager.deviceList.values.firstOrNull(::isUvcVideoDevice)
        if (device == null) {
            showPermissionState("No USB UVC video capture device found. Connect the HDMI-to-USB adapter.")
            return
        }

        AppFileLogger.log(this, "uvc_device_selected", "device_id=${device.deviceId}; vid=%04X; pid=%04X; permission=${usbManager.hasPermission(device)}".format(device.vendorId, device.productId))
        if (usbManager.hasPermission(device)) {
            showCameraFragment(requestGeneration, device.deviceId)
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

            val permissionIntent = android.content.Intent(permissionAction)
                .setPackage(packageName)
                .putExtra(EXTRA_SESSION_GENERATION, requestGeneration)
                .putExtra(EXTRA_DEVICE_ID, device.deviceId)
            val flags = android.app.PendingIntent.FLAG_UPDATE_CURRENT or
                if (android.os.Build.VERSION.SDK_INT >= 31) android.app.PendingIntent.FLAG_MUTABLE else 0
            val pendingIntent = android.app.PendingIntent.getBroadcast(
                this, device.deviceId, permissionIntent, flags
            )
            showPermissionState("Requesting USB permission for ${device.productName ?: "UVC capture device"}…")
            usbManager.requestPermission(device, pendingIntent)
        } catch (error: Exception) {
            showPermissionState("USB permission request failed: ${error.javaClass.simpleName}: ${error.message}")
        }
    }

    private fun showCameraFragment(expectedGeneration: Int, expectedDeviceId: Int) {
        if (expectedGeneration != reconnectGeneration) return
        val usbManager = getSystemService(Context.USB_SERVICE) as UsbManager
        val currentDevice = usbManager.deviceList.values.firstOrNull {
            it.deviceId == expectedDeviceId && isUvcVideoDevice(it)
        } ?: run {
            showPermissionState("USB device is no longer available. Reconnect it and retry.")
            return
        }
        if (!usbManager.hasPermission(currentDevice)) {
            showPermissionState("USB permission is no longer available. Retry detection.")
            return
        }
        activeUsbDeviceId = expectedDeviceId
        AppFileLogger.log(this, "uvc_session_open_requested", "device_id=$expectedDeviceId; format=$FORMAT_MJPEG; target=1920x1080@60")
        statusOverlay.visibility = View.GONE
        // Start with MJPEG, then retry YUY2/YUYV if no frames arrive.
        // AUSBC may silently fall back internally; do not persist an unverified transport format.
        preferences.edit().putString(KEY_ACTIVE_FORMAT, FORMAT_MJPEG).apply()
        if (supportFragmentManager.findFragmentByTag(CAMERA_TAG) == null) {
            supportFragmentManager.beginTransaction()
                .replace(cameraContainerId, UvcCaptureFragment(), CAMERA_TAG)
                .commit()
        }
    }

    internal fun retryWithNextFormat(currentFormat: String, reason: String) {
        val nextFormat = when (currentFormat) {
            FORMAT_MJPEG -> FORMAT_YUYV
            else -> null
        }
        if (nextFormat == null) {
            AppFileLogger.log(this, "uvc_format_negotiation_failed", "format=$currentFormat; reason=$reason", "ERROR")
            statusText.text = "Automatic UVC setup failed. Last attempt: $reason"
            return
        }

        AppFileLogger.log(this, "uvc_format_retry", "from=$currentFormat; to=$nextFormat; reason=$reason", "WARN")
        statusText.text = "MJPEG did not produce frames. Retrying with YUY2/YUYV…"
        preferences.edit().putString(KEY_ACTIVE_FORMAT, nextFormat).apply()
        pendingFormatRetry?.let(mainHandler::removeCallbacks)
        val retryGeneration = reconnectGeneration
        val retry = Runnable {
            pendingFormatRetry = null
            if (retryGeneration != reconnectGeneration || isFinishing || isDestroyed) return@Runnable
            val usbManager = getSystemService(Context.USB_SERVICE) as UsbManager
            val device = usbManager.deviceList.values.firstOrNull(::isUvcVideoDevice)
            if (device == null || device.deviceId != activeUsbDeviceId || !usbManager.hasPermission(device)) {
                showPermissionState("USB device is no longer available. Reconnect it and retry.")
                return@Runnable
            }
            supportFragmentManager.beginTransaction()
                .replace(cameraContainerId, UvcCaptureFragment(), CAMERA_TAG)
                .commit()
        }
        pendingFormatRetry = retry
        mainHandler.postDelayed(retry, 500)
    }

    private fun showPermissionState(message: String) {
        statusText.text = message
        retryButton.visibility = View.VISIBLE
        statusOverlay.visibility = View.VISIBLE
    }

    override fun onDestroy() {
        AppFileLogger.log(this, "uvc_activity_lifecycle", "state=destroyed; active_device_id=$activeUsbDeviceId")
        invalidatePendingCameraWork()
        if (permissionReceiverRegistered) {
            unregisterReceiver(permissionReceiver)
            permissionReceiverRegistered = false
        }
        if (usbLifecycleReceiverRegistered) {
            unregisterReceiver(usbLifecycleReceiver)
            usbLifecycleReceiverRegistered = false
        }
        super.onDestroy()
    }

    companion object {
        private const val CAMERA_PERMISSION_REQUEST = 2311
        private const val EXTRA_SESSION_GENERATION = "extra_usb_session_generation"
        private const val EXTRA_DEVICE_ID = "extra_usb_device_id"
        private const val CAMERA_TAG = "uvc-camera"
        private const val PREFERENCES_NAME = "uvc_camera_settings"
        internal const val KEY_ACTIVE_FORMAT = "active_format"
        internal const val FORMAT_MJPEG = "FORMAT_MJPEG"
        internal const val FORMAT_YUYV = "FORMAT_YUYV"
    }
}

class UvcCaptureFragment : CameraFragment() {
    private lateinit var previewContainer: FrameLayout
    private lateinit var statusText: TextView
    private lateinit var frameStatsText: TextView
    private lateinit var deviceInfoText: TextView
    private lateinit var modesText: TextView
    private lateinit var aiStatsText: TextView
    private lateinit var detectionOverlay: UvcDetectionOverlayView
    private lateinit var copyDiagnosticsButton: Button
    private var latestAiReport = "USB AI: waiting for frames…"
    @Volatile private var aiFrameProcessor: LatestFrameProcessor? = null
    @Volatile private var aiModelGeneration = 0
    private var aiClosePending = false
    private var aiStartPending = false
    private val aiResultCount = AtomicLong(0)
    private val aiDetectorResultCount = AtomicLong(0)
    private val cvGateAcceptedCount = AtomicLong(0)
    private val cvGateRejectedCount = AtomicLong(0)
    private val cvBufferAcquireFailedCount = AtomicLong(0)
    private val cvSubmittedCount = AtomicLong(0)
    private val yoloGateRunCount = AtomicLong(0)
    private val yoloGateSkipCount = AtomicLong(0)
    private val invalidSourceTimestampCount = AtomicLong(0)
    private val nonMonotonicSourceTimestampCount = AtomicLong(0)
    private val lastSourceTimestampNs = AtomicLong(Long.MIN_VALUE)
    @Volatile private var rateWindowAtNs = 0L
    @Volatile private var rateWindowCapture = 0L
    @Volatile private var rateWindowCvAccepted = 0L
    @Volatile private var rateWindowCvSubmitted = 0L
    @Volatile private var rateWindowCvCompleted = 0L
    @Volatile private var rateWindowYoloRequested = 0L
    @Volatile private var rateWindowYoloCompleted = 0L
    @Volatile private var lastRateMetrics = "warming"
    @Volatile private var lastRateWindowSeconds = 0.0
    @Volatile private var lastYoloCompletedFps = 0.0
    @Volatile private var aiStartedAtMs = 0L
    private val cvCadence = AdaptiveCvCadenceController()
    @Volatile private var aiLastResultAtMs = 0L
    @Volatile private var aiLastResultCount = 0L
    private lateinit var previewView: AspectRatioTextureView

    private val modelImportLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && isAdded) {
            try {
                val model = VisDroneModelStore.importModel(requireContext(), uri)
                val profile = VisDroneModelStore.profile(model)
                AppFileLogger.log(requireContext(), "visdrone_model_import", "profile=$profile; sha256=${VisDroneModelStore.sha256(model)}; bytes=${model.length()}")
                if (profile == "W8A8") {
                    Toast.makeText(requireContext(), "VisDrone W8A8 проверена и готова к HTP", Toast.LENGTH_LONG).show()
                } else {
                    Toast.makeText(requireContext(), "FP32 reference сохранена отдельно; live inference остаётся только на W8A8", Toast.LENGTH_LONG).show()
                }
                if (VisDroneModelStore.hasW8a8Model(requireContext())) {
                    startUsbAiProcessor()
                } else {
                    aiStatsText.text = "USB AI: FP32 reference сохранена отдельно. Для live inference импортируй W8A8 package (.zip); FP32 fallback отключён."
                }
            } catch (error: Throwable) {
                AppFileLogger.log(requireContext(), "visdrone_model_import_failed", error.message ?: error.javaClass.simpleName, "ERROR")
                Toast.makeText(requireContext(), "Импорт модели отклонён: ${error.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val frameCount = AtomicLong(0)
    private val aiFrameBufferPool = UvcNv21BufferPool()
    private val aiRawFrameBufferPool = UvcYuyvBufferPool()
    private val lastUiUpdate = AtomicLong(0)
    private val fallbackStarted = AtomicBoolean(false)
    @Volatile private var lastFrameSize = 0
    @Volatile private var lastFrameFormat = "—"
    private var lastDisplayedFrameCount = 0L
    private var lastFileLogAtMs = 0L
    private var lastAiFileLogAtMs = 0L
    private var lastOverlayFileLogAtMs = 0L
    private var lastDisplayedAt = 0L
    @Volatile private var testStartedAtMs = 0L
    private var lastCpuSampleAtMs = 0L
    private var lastProcessCpuTimeMs = 0L
    private val frameTimingLock = Any()
    private val frameIntervalsNanos = ArrayDeque<Long>()
    private var lastCallbackFrameNanos = 0L
    private var longFrameGaps = 0L
    @Volatile private var worstFrameIntervalMs = 0.0
    @Volatile private var worstCallbackOverheadMs = 0.0
    @Volatile private var peakAppCpuPercent = 0.0
    @Volatile private var minimumFps = Double.POSITIVE_INFINITY

    private val preferences by lazy {
        requireContext().getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
    }

    private val useRawUvcAi: Boolean
        get() = context?.packageName == "ru.dronegcs.testlab"

    private val requestedFormat: String
        get() = preferences.getString(UvcCaptureActivity.KEY_ACTIVE_FORMAT, UvcCaptureActivity.FORMAT_MJPEG)
            ?: UvcCaptureActivity.FORMAT_MJPEG

    private val rawFrameCallback = object : IRawFrameCallback {
        override fun onFrame(
            data: ByteBuffer,
            format: Int,
            width: Int,
            height: Int,
            timestampNs: Long,
            actualBytes: Int,
        ) {
            if (!useRawUvcAi || format != IRawFrameCallback.FORMAT_YUYV || width <= 0 || height <= 0) return
            val callbackStartedNanos = SystemClock.elapsedRealtimeNanos()
            val receivedCount = frameCount.incrementAndGet()
            if (timestampNs <= 0L) {
                invalidSourceTimestampCount.incrementAndGet()
            } else {
                val previousTimestamp = lastSourceTimestampNs.getAndSet(timestampNs)
                if (previousTimestamp != Long.MIN_VALUE && timestampNs <= previousTimestamp) {
                    nonMonotonicSourceTimestampCount.incrementAndGet()
                }
            }
            if (receivedCount == 1L) {
                testStartedAtMs = SystemClock.elapsedRealtime()
                (activity as? UvcCaptureActivity)?.let {
                    AppFileLogger.log(it, "uvc_first_frame", "size=${width}x${height}; format=YUYV; bytes=$actualBytes")
                }
                updateStatus("Raw YUYV stream active; GPU preprocessing enabled")
                mainHandler.post { if (isAdded) refreshSupportedModes() }
            }
            lastFrameSize = actualBytes
            lastFrameFormat = "YUYV"
            val logNow = SystemClock.elapsedRealtime()
            if (logNow - lastFileLogAtMs >= 1_000L) {
                lastFileLogAtMs = logNow
                (activity as? UvcCaptureActivity)?.let {
                    AppFileLogger.log(
                        it, "uvc_capture_metrics",
                        "frames=$receivedCount; size=${width}x${height}; format=YUYV; bytes=$actualBytes; " +
                            "long_gaps=$longFrameGaps; worst_interval_ms=%.1f; callback_overhead_ms=%.2f".format(
                                Locale.US, worstFrameIntervalMs, worstCallbackOverheadMs
                            )
                    )
                }
            }

            // Native preview memory is valid only until this callback returns.
            // Copy synchronously into a bounded, Kotlin-owned direct-buffer pool.
            aiFrameProcessor?.let { processor ->
                // Use the callback-arrival monotonic clock for cadence. The UVC
                // library timestamp is diagnostic-only because its clock domain
                // and zero/reset behaviour are not part of our contract.
                if (cvCadence.shouldSubmitFrame(callbackStartedNanos)) {
                    cvGateAcceptedCount.incrementAndGet()
                    val frame = aiRawFrameBufferPool.acquire(
                        data, actualBytes, width, height, callbackStartedNanos, callbackStartedNanos
                    )
                    if (frame == null) {
                        cvBufferAcquireFailedCount.incrementAndGet()
                    } else {
                        cvSubmittedCount.incrementAndGet()
                        processor.submit(frame)
                    }
                } else {
                    cvGateRejectedCount.incrementAndGet()
                }
            }

            val frameNowNanos = SystemClock.elapsedRealtimeNanos()
            synchronized(frameTimingLock) {
                if (lastCallbackFrameNanos != 0L) {
                    val interval = frameNowNanos - lastCallbackFrameNanos
                    worstFrameIntervalMs = maxOf(worstFrameIntervalMs, interval / 1_000_000.0)
                    if (frameIntervalsNanos.size >= 8) {
                        val sorted = frameIntervalsNanos.toList().sorted()
                        val median = sorted[sorted.size / 2]
                        if (median > 0L && interval > median * 1.8) longFrameGaps++
                    }
                    frameIntervalsNanos.addLast(interval)
                    while (frameIntervalsNanos.size > 60) frameIntervalsNanos.removeFirst()
                }
                lastCallbackFrameNanos = frameNowNanos
            }

            val callbackOverheadMs =
                (SystemClock.elapsedRealtimeNanos() - callbackStartedNanos) / 1_000_000.0
            worstCallbackOverheadMs = maxOf(worstCallbackOverheadMs, callbackOverheadMs)
            val now = SystemClock.elapsedRealtime()
            val previous = lastUiUpdate.get()
            if (now - previous >= 1000 && lastUiUpdate.compareAndSet(previous, now)) {
                val processCpuNowMs = android.os.Process.getElapsedCpuTime()
                val appCpuPercent = if (lastCpuSampleAtMs == 0L) {
                    null
                } else {
                    val wallDelta = (now - lastCpuSampleAtMs).coerceAtLeast(1L)
                    val cpuDelta = (processCpuNowMs - lastProcessCpuTimeMs).coerceAtLeast(0L)
                    (cpuDelta * 100.0 / wallDelta /
                        Runtime.getRuntime().availableProcessors().coerceAtLeast(1)).coerceIn(0.0, 100.0)
                }
                lastCpuSampleAtMs = now
                lastProcessCpuTimeMs = processCpuNowMs
                if (appCpuPercent != null) peakAppCpuPercent = maxOf(peakAppCpuPercent, appCpuPercent)
                mainHandler.post {
                    if (!isAdded || !::frameStatsText.isInitialized) return@post
                    val count = frameCount.get()
                    val elapsed = (now - lastDisplayedAt).coerceAtLeast(1)
                    val hasPreviousFpsSample = lastDisplayedAt != 0L
                    val fps = if (!hasPreviousFpsSample) 0.0
                    else (count - lastDisplayedFrameCount) * 1000.0 / elapsed
                    lastDisplayedFrameCount = count
                    lastDisplayedAt = now
                    if (hasPreviousFpsSample) minimumFps = minOf(minimumFps, fps)
                    val timingSnapshot = synchronized(frameTimingLock) {
                        val sorted = frameIntervalsNanos.toList().sorted()
                        val medianMs = if (sorted.isEmpty()) 0.0 else sorted[sorted.size / 2] / 1_000_000.0
                        Triple(longFrameGaps, medianMs, worstFrameIntervalMs)
                    }
                    val elapsedMinutes = ((now - testStartedAtMs).coerceAtLeast(1L)) / 60_000.0
                    val gapsPerMinute = timingSnapshot.first / elapsedMinutes
                    val cpuLabel = appCpuPercent?.let { "%.1f%%".format(it) } ?: "sampling…"
                    val peakCpuLabel = if (peakAppCpuPercent > 0.0) "%.1f%%".format(peakAppCpuPercent) else "—"
                    val minFpsLabel = if (minimumFps.isFinite()) "%.1f".format(minimumFps) else "sampling…"
                    val batteryIntent = requireContext().registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                    val batteryTempTenths = batteryIntent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
                        ?: Int.MIN_VALUE
                    val batteryTempLabel = if (batteryTempTenths != Int.MIN_VALUE) {
                        "%.1f°C".format(batteryTempTenths / 10.0)
                    } else "n/a"
                    frameStatsText.text =
                        "Frames: $count  |  FPS: ${"%.1f".format(fps)}  |  Min: $minFpsLabel\n" +
                            "Frame: ${width}×${height}  |  YUYV  |  ${lastFrameSize} bytes\n" +
                            "Long gaps: ${timingSnapshot.first}  |  ${"%.1f".format(gapsPerMinute)}/min\n" +
                            "Median interval: ${"%.1f".format(timingSnapshot.second)} ms  |  Max: ${"%.1f".format(timingSnapshot.third)} ms\n" +
                            "App CPU: $cpuLabel  |  Peak: $peakCpuLabel\n" +
                            "Callback: ${"%.2f".format(callbackOverheadMs)} ms  |  Max: ${"%.2f".format(worstCallbackOverheadMs)} ms\n" +
                            "Battery temperature: $batteryTempLabel"
                }
            }
        }
    }

    private val previewCallback = object : IPreviewDataCallBack {
        override fun onPreviewData(
            data: ByteArray?,
            width: Int,
            height: Int,
            format: IPreviewDataCallBack.DataFormat
        ) {
            if (data == null) return
            val callbackStartedNanos = SystemClock.elapsedRealtimeNanos()

            val receivedCount = frameCount.incrementAndGet()
            if (receivedCount == 1L) {
                testStartedAtMs = SystemClock.elapsedRealtime()
                (activity as? UvcCaptureActivity)?.let { AppFileLogger.log(it, "uvc_first_frame", "size=${width}x${height}; format=${format.name}; bytes=${data.size}") }
                updateStatus("Video stream active; decoded frames are arriving")
                mainHandler.post { if (isAdded) refreshSupportedModes() }
            }
            lastFrameSize = data.size
            lastFrameFormat = format.name
            val logNow = SystemClock.elapsedRealtime()
            if (logNow - lastFileLogAtMs >= 1_000L) {
                lastFileLogAtMs = logNow
                (activity as? UvcCaptureActivity)?.let { AppFileLogger.log(it, "uvc_capture_metrics", "frames=$receivedCount; size=${width}x${height}; format=${format.name}; bytes=${data.size}; long_gaps=$longFrameGaps; worst_interval_ms=%.1f; callback_overhead_ms=%.2f".format(Locale.US, worstFrameIntervalMs, worstCallbackOverheadMs)) }
            }

            // AUSBC exposes packed NV21 as a heap ByteArray. Copy it into a
            // bounded direct-buffer pool so JNI/Vulkan can consume it without
            // per-frame native-buffer allocation; preview remains independent.
            if (!useRawUvcAi && format == IPreviewDataCallBack.DataFormat.NV21) {
                val processor = aiFrameProcessor
                if (processor != null) {
                    aiFrameBufferPool.acquire(data, width, height, callbackStartedNanos)?.let(processor::submit)
                }
            }

            val frameNowNanos = SystemClock.elapsedRealtimeNanos()
            synchronized(frameTimingLock) {
                if (lastCallbackFrameNanos != 0L) {
                    val interval = frameNowNanos - lastCallbackFrameNanos
                    worstFrameIntervalMs = maxOf(worstFrameIntervalMs, interval / 1_000_000.0)
                    if (frameIntervalsNanos.size >= 8) {
                        val sorted = frameIntervalsNanos.toList().sorted()
                        val median = sorted[sorted.size / 2]
                        if (median > 0L && interval > median * 1.8) longFrameGaps++
                    }
                    frameIntervalsNanos.addLast(interval)
                    while (frameIntervalsNanos.size > 60) frameIntervalsNanos.removeFirst()
                }
                lastCallbackFrameNanos = frameNowNanos
            }

            val callbackOverheadMs = (SystemClock.elapsedRealtimeNanos() - callbackStartedNanos) / 1_000_000.0
            worstCallbackOverheadMs = maxOf(worstCallbackOverheadMs, callbackOverheadMs)
            val now = SystemClock.elapsedRealtime()
            val previous = lastUiUpdate.get()
            if (now - previous >= 1000 && lastUiUpdate.compareAndSet(previous, now)) {
                val processCpuNowMs = android.os.Process.getElapsedCpuTime()
                val appCpuPercent = if (lastCpuSampleAtMs == 0L) {
                    null
                } else {
                    val wallDelta = (now - lastCpuSampleAtMs).coerceAtLeast(1L)
                    val cpuDelta = (processCpuNowMs - lastProcessCpuTimeMs).coerceAtLeast(0L)
                    (cpuDelta * 100.0 / wallDelta /
                        Runtime.getRuntime().availableProcessors().coerceAtLeast(1)).coerceIn(0.0, 100.0)
                }
                lastCpuSampleAtMs = now
                lastProcessCpuTimeMs = processCpuNowMs
                if (appCpuPercent != null) {
                    peakAppCpuPercent = maxOf(peakAppCpuPercent, appCpuPercent)
                }
                mainHandler.post {
                    if (!isAdded || !::frameStatsText.isInitialized) return@post
                    val count = frameCount.get()
                    val elapsed = (now - lastDisplayedAt).coerceAtLeast(1)
                    val hasPreviousFpsSample = lastDisplayedAt != 0L
                    val fps = if (!hasPreviousFpsSample) 0.0
                    else (count - lastDisplayedFrameCount) * 1000.0 / elapsed
                    lastDisplayedFrameCount = count
                    lastDisplayedAt = now
                    if (hasPreviousFpsSample) minimumFps = minOf(minimumFps, fps)
                    val timingSnapshot = synchronized(frameTimingLock) {
                        val sorted = frameIntervalsNanos.toList().sorted()
                        val medianMs = if (sorted.isEmpty()) 0.0 else sorted[sorted.size / 2] / 1_000_000.0
                        Triple(longFrameGaps, medianMs, worstFrameIntervalMs)
                    }
                    val elapsedMinutes = ((now - testStartedAtMs).coerceAtLeast(1L)) / 60_000.0
                    val gapsPerMinute = timingSnapshot.first / elapsedMinutes
                    val cpuLabel = appCpuPercent?.let { "%.1f%%".format(it) } ?: "sampling…"
                    val peakCpuLabel = if (peakAppCpuPercent > 0.0) "%.1f%%".format(peakAppCpuPercent) else "—"
                    val minFpsLabel = if (minimumFps.isFinite()) "%.1f".format(minimumFps) else "sampling…"
                    val batteryIntent = requireContext().registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                    val batteryTempTenths = batteryIntent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
                        ?: Int.MIN_VALUE
                    val batteryTempLabel = if (batteryTempTenths != Int.MIN_VALUE) {
                        "%.1f°C".format(batteryTempTenths / 10.0)
                    } else {
                        "n/a"
                    }
                    frameStatsText.text =
                        "Frames: $count  |  FPS: ${"%.1f".format(fps)}  |  Min: $minFpsLabel\n" +
                            "Frame: ${width}×${height}  |  ${lastFrameFormat}  |  ${lastFrameSize} bytes\n" +
                            "Long gaps: ${timingSnapshot.first}  |  ${"%.1f".format(gapsPerMinute)}/min\n" +
                            "Median interval: ${"%.1f".format(timingSnapshot.second)} ms  |  Max: ${"%.1f".format(timingSnapshot.third)} ms\n" +
                            "App CPU: $cpuLabel  |  Peak: $peakCpuLabel\n" +
                            "Callback: ${"%.2f".format(callbackOverheadMs)} ms  |  Max: ${"%.2f".format(worstCallbackOverheadMs)} ms\n" +
                            "Battery temperature: $batteryTempLabel"
                }
            }
        }
    }

    override fun getRootView(inflater: LayoutInflater, container: ViewGroup?): View {
        val context = requireContext()
        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()

        val root = FrameLayout(context).apply {
            setBackgroundColor(Color.BLACK)
        }

        // Camera preview stays full-screen; detections are drawn in a separate overlay.
        previewContainer = FrameLayout(context).apply { setBackgroundColor(Color.BLACK) }
        root.addView(previewContainer, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))
        detectionOverlay = UvcDetectionOverlayView(context).apply {
            // Keep the overlay in the same container as AUSBC's TextureView.
            // Re-raise it after the camera view is attached (AUSBC may add its view later).
            elevation = dp(20).toFloat()
            setWillNotDraw(false)
        }
        previewContainer.addView(detectionOverlay, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))

        statusText = TextView(context).apply {
            setTextColor(Color.WHITE)
            textSize = 14f
            text = "Waiting for UVC stream…"
        }
        deviceInfoText = TextView(context).apply {
            setTextColor(Color.LTGRAY)
            textSize = 11f
            text = "USB video device: detecting…"
        }
        frameStatsText = TextView(context).apply {
            setTextColor(Color.WHITE)
            textSize = 11f
            text = "Waiting for first video frame…"
            setPadding(0, dp(3), 0, dp(4))
        }
        modesText = TextView(context).apply {
            setTextColor(Color.LTGRAY)
            textSize = 10f
            text = "Negotiated UVC modes: reading…"
        }
        aiStatsText = TextView(context).apply {
            setTextColor(Color.WHITE)
            textSize = 10f
            text = "USB AI: waiting for frames…"
            setPadding(0, dp(3), 0, 0)
        }

        fun sectionCard(view: TextView): LinearLayout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(9), dp(7), dp(9), dp(7))
            background = GradientDrawable().apply {
                setColor(Color.argb(225, 12, 18, 26))
                cornerRadius = dp(7).toFloat()
                setStroke(dp(1), Color.argb(150, 110, 135, 155))
            }
            addView(view)
        }
        val panelHeader = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val panelTitle = TextView(context).apply {
            text = "USB CAPTURE DIAGNOSTICS"
            setTextColor(Color.WHITE)
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, dp(40), 1f)
        }
        copyDiagnosticsButton = Button(context).apply {
            text = "Копировать"
            textSize = 11f
            minHeight = dp(40)
            setPadding(dp(8), 0, dp(8), 0)
            setOnClickListener { copyDiagnosticsReport() }
        }
        lateinit var diagnosticsPanel: LinearLayout
        lateinit var showDiagnosticsButton: Button
        val hideDiagnosticsButton = Button(context).apply {
            text = "×"
            textSize = 20f
            minWidth = dp(40)
            minHeight = dp(40)
            setPadding(0, 0, 0, 0)
            setOnClickListener {
                diagnosticsPanel.visibility = View.GONE
                showDiagnosticsButton.visibility = View.VISIBLE
            }
        }
        val importModelButton = Button(context).apply {
            text = "Модель"
            textSize = 10f
            minHeight = dp(40)
            minWidth = dp(58)
            setPadding(dp(5), 0, dp(5), 0)
            setOnClickListener { modelImportLauncher.launch(arrayOf("*/*")) }
        }
        panelHeader.addView(panelTitle)
        panelHeader.addView(importModelButton)
        panelHeader.addView(copyDiagnosticsButton)
        panelHeader.addView(hideDiagnosticsButton)
        val panelContent = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(5), 0, 0)
            addView(sectionCard(statusText))
            addView(sectionCard(deviceInfoText))
            addView(sectionCard(frameStatsText))
            addView(sectionCard(modesText))
            addView(sectionCard(aiStatsText))
        }
        val diagnosticsScroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = true
            addView(panelContent)
        }
        diagnosticsPanel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(6), dp(8), dp(8))
            background = GradientDrawable().apply {
                setColor(Color.argb(220, 0, 0, 0))
                cornerRadius = dp(9).toFloat()
                setStroke(dp(1), Color.argb(210, 150, 175, 195))
            }
            addView(panelHeader)
            addView(diagnosticsScroll, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (resources.displayMetrics.heightPixels * 0.62f).toInt()
            ))
        }
        val panelParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP
        ).apply { setMargins(dp(8), dp(40), dp(8), 0) }
        root.addView(diagnosticsPanel, panelParams)

        showDiagnosticsButton = Button(context).apply {
            text = "DIAG"
            textSize = 10f
            minWidth = dp(52)
            minHeight = dp(40)
            setPadding(dp(6), 0, dp(6), 0)
            visibility = View.GONE
            setOnClickListener {
                diagnosticsPanel.visibility = View.VISIBLE
                visibility = View.GONE
            }
        }
        val showParams = FrameLayout.LayoutParams(
            dp(58), dp(44), Gravity.TOP or Gravity.END
        ).apply {
            setMargins(0, dp(40), dp(8), 0)
        }
        root.addView(showDiagnosticsButton, showParams)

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
        return usbManager.deviceList.values.firstOrNull(::isUvcVideoDevice)
    }

    override fun getCameraRequest(): CameraRequest {
        val format = if (requestedFormat == UvcCaptureActivity.FORMAT_YUYV) {
            CameraRequest.PreviewFormat.FORMAT_YUYV
        } else {
            CameraRequest.PreviewFormat.FORMAT_MJPEG
        }

        // Request strict Full HD at 60 FPS for the primary video path.
        // CameraUVC rejects a different negotiated resolution instead of silently downscaling.
        return CameraRequest.Builder()
            .setPreviewWidth(1920)
            .setPreviewHeight(1080)
            .setPreviewFpsRange(60, 60)
            .setRenderMode(CameraRequest.RenderMode.NORMAL)
            // Disable AUSBC's aspect-ratio measurement: keep TextureView full-screen.
            .setAspectRatioShow(false)
            .setPreviewFormat(format)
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
                (activity as? UvcCaptureActivity)?.let { AppFileLogger.log(it, "uvc_camera_state", "state=OPENED; message=$msg; format=$requestedFormat") }
                // AUSBC may rebuild/clear the preview container while attaching its TextureView.
                // Reattach the overlay after camera startup instead of assuming it survived.
                ensureDetectionOverlayAttached()
                detectionOverlay.invalidate()
                startUsbAiProcessor()
                if (useRawUvcAi) {
                    (getCurrentCamera() as? CameraUVC)?.setRawFrameCallback(rawFrameCallback)
                } else {
                    addPreviewDataCallBack(previewCallback)
                }
                val usbDevice = getCurrentCamera()?.device ?: getDefaultCamera()
                val deviceName = usbDevice?.productName ?: usbDevice?.deviceName ?: "UVC capture device"
                val vendor = usbDevice?.vendorId?.toString(16)?.padStart(4, '0')
                val product = usbDevice?.productId?.toString(16)?.padStart(4, '0')
                deviceInfoText.text = "Device: $deviceName  |  VID:PID ${vendor ?: "????"}:${product ?: "????"}"
                updateStatus("Requesting 1920×1080 @ 60 FPS (${requestedFormat.removePrefix("FORMAT_")}); verifying UVC PROBE/COMMIT…")
                refreshSupportedModes()

                mainHandler.postDelayed({
                    if (isAdded && frameCount.get() == 0L && fallbackStarted.compareAndSet(false, true)) {
                        (activity as? UvcCaptureActivity)?.retryWithNextFormat(
                            requestedFormat,
                            "camera opened but no frames arrived"
                        )
                    }
                }, 7000)
            }
            ICameraStateCallBack.State.CLOSED -> {
                (activity as? UvcCaptureActivity)?.let { AppFileLogger.log(it, "uvc_camera_state", "state=CLOSED; message=$msg") }
                (getCurrentCamera() as? CameraUVC)?.setRawFrameCallback(null)
                removePreviewDataCallBack(previewCallback)
                stopUsbAiProcessor()
                updateStatus("UVC camera closed")
            }
            ICameraStateCallBack.State.ERROR -> {
                (activity as? UvcCaptureActivity)?.let { AppFileLogger.log(it, "uvc_camera_state", "state=ERROR; message=$msg", "ERROR") }
                if (fallbackStarted.compareAndSet(false, true)) {
                    (activity as? UvcCaptureActivity)?.retryWithNextFormat(
                        requestedFormat,
                        msg ?: "camera open error"
                    )
                }
            }
        }
    }

    override fun clear() {
        (activity as? UvcCaptureActivity)?.let { AppFileLogger.log(it, "uvc_fragment_lifecycle", "state=cleared; captured_frames=${frameCount.get()}; ai_frames=${aiResultCount.get()}") }
        (getCurrentCamera() as? CameraUVC)?.setRawFrameCallback(null)
        removePreviewDataCallBack(previewCallback)
        stopUsbAiProcessor()
        super.clear()
    }

    /**
     * AUSBC owns and may rebuild previewContainer's child hierarchy when opening UVC.
     * Keep the detection layer attached after those changes and above the TextureView.
     */
    private fun ensureDetectionOverlayAttached() {
        if (!::previewContainer.isInitialized || !::detectionOverlay.isInitialized) return
        val currentParent = detectionOverlay.parent as? ViewGroup
        if (currentParent !== previewContainer) {
            currentParent?.removeView(detectionOverlay)
            previewContainer.addView(
                detectionOverlay,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
        }
        detectionOverlay.elevation = 20f * resources.displayMetrics.density
        detectionOverlay.bringToFront()
        previewContainer.invalidate()
    }

    private fun startUsbAiProcessor() {
        aiStartPending = true
        if (aiClosePending) return
        val previous = aiFrameProcessor
        aiFrameProcessor = null
        if (previous != null) {
            aiClosePending = true
            previous.closeAsync {
                mainHandler.post {
                    aiClosePending = false
                    if (isAdded && aiStartPending) {
                        aiStartPending = false
                        startUsbAiProcessorAfterClose()
                    }
                }
            }
            return
        }
        aiStartPending = false
        startUsbAiProcessorAfterClose()
    }

    private fun startUsbAiProcessorAfterClose() {
        val generation = ++aiModelGeneration
        aiResultCount.set(0)
        aiDetectorResultCount.set(0)
        cvGateAcceptedCount.set(0)
        cvGateRejectedCount.set(0)
        cvBufferAcquireFailedCount.set(0)
        cvSubmittedCount.set(0)
        yoloGateRunCount.set(0)
        yoloGateSkipCount.set(0)
        invalidSourceTimestampCount.set(0)
        nonMonotonicSourceTimestampCount.set(0)
        lastSourceTimestampNs.set(Long.MIN_VALUE)
        rateWindowAtNs = SystemClock.elapsedRealtimeNanos()
        rateWindowCapture = frameCount.get()
        rateWindowCvAccepted = 0L
        rateWindowCvSubmitted = 0L
        rateWindowCvCompleted = 0L
        rateWindowYoloRequested = 0L
        rateWindowYoloCompleted = 0L
        lastRateMetrics = "warming"
        lastRateWindowSeconds = 0.0
        lastYoloCompletedFps = 0.0
        cvCadence.reset()
        aiStartedAtMs = SystemClock.elapsedRealtime()
        aiLastResultAtMs = aiStartedAtMs
        aiLastResultCount = 0
        val modelFile = VisDroneModelStore.modelFile(requireContext())
        if (!VisDroneModelStore.hasW8a8Model(requireContext())) {
            aiStatsText.text = "USB AI: import the verified W8A8 model package (.zip). FP32 is reference-only; no inference fallback."
            AppFileLogger.log(requireContext(), "uvc_ai_start_rejected", "generation=$generation; reason=W8A8 model package missing")
            return
        }
        aiStatsText.text = "USB AI: initializing VisDrone YOLO26s W8A8 / HTP…"
        AppFileLogger.log(requireContext(), "uvc_ai_initializing", "generation=$generation; model=VisDrone-YOLO26s-W8A8; backend=FastRPC HTP + P3 + Rust tracker")
        val detector = VisDroneDetector(
            modelPath = modelFile.absolutePath,
            nativeLibraryDir = requireContext().applicationInfo.nativeLibraryDir,
        ) { stage ->
            AppFileLogger.log(requireContext(), "uvc_ai_initialization_stage", "generation=$generation; $stage")
        }
        aiFrameProcessor = LatestFrameProcessor(
            detector = detector,
            onResult = { result ->
                val count = aiResultCount.incrementAndGet()
                cvCadence.onTrackingResult(
                    result.frameTimestampNs,
                    result.detections.groupBy { it.classId }.mapValues { (_, items) ->
                        items.mapNotNull { it.trackId }.toSet()
                    },
                    result.gmcMotionMagnitudePx,
                    result.detectorExecuted,
                    result.yoloCandidates.map { it.classId }.toSet(),
                )
                if (result.detectorExecuted) aiDetectorResultCount.incrementAndGet()
                val now = SystemClock.elapsedRealtime()
                val nowNs = SystemClock.elapsedRealtimeNanos()
                val elapsed = (now - aiLastResultAtMs).coerceAtLeast(1L)
                val fps = if (elapsed >= 500L) {
                    val value = (count - aiLastResultCount) * 1000.0 / elapsed
                    aiLastResultCount = count
                    aiLastResultAtMs = now
                    value
                } else null
                val rateWindowNs = (nowNs - rateWindowAtNs).coerceAtLeast(1L)
                val rateWindowSeconds = rateWindowNs / 1_000_000_000.0
                val captureTotal = frameCount.get()
                val cvAcceptedTotal = cvGateAcceptedCount.get()
                val cvSubmittedTotal = cvSubmittedCount.get()
                val cvCompletedTotal = aiResultCount.get()
                val yoloRequestedTotal = yoloGateRunCount.get()
                val yoloCompletedTotal = aiDetectorResultCount.get()
                val rateMetrics = if (rateWindowNs >= 1_000_000_000L) {
                    val value = "capture_fps=%.2f;cv_gate_fps=%.2f;cv_submit_fps=%.2f;cv_complete_fps=%.2f;yolo_gate_fps=%.2f;yolo_complete_fps=%.2f".format(
                        Locale.US,
                        (captureTotal - rateWindowCapture).coerceAtLeast(0L) / rateWindowSeconds,
                        (cvAcceptedTotal - rateWindowCvAccepted).coerceAtLeast(0L) / rateWindowSeconds,
                        (cvSubmittedTotal - rateWindowCvSubmitted).coerceAtLeast(0L) / rateWindowSeconds,
                        (cvCompletedTotal - rateWindowCvCompleted).coerceAtLeast(0L) / rateWindowSeconds,
                        (yoloRequestedTotal - rateWindowYoloRequested).coerceAtLeast(0L) / rateWindowSeconds,
                        (yoloCompletedTotal - rateWindowYoloCompleted).coerceAtLeast(0L) / rateWindowSeconds,
                    )
                    lastRateMetrics = value
                    lastRateWindowSeconds = rateWindowSeconds
                    lastYoloCompletedFps = (yoloCompletedTotal - rateWindowYoloCompleted).coerceAtLeast(0L) / rateWindowSeconds
                    rateWindowAtNs = nowNs
                    rateWindowCapture = captureTotal
                    rateWindowCvAccepted = cvAcceptedTotal
                    rateWindowCvSubmitted = cvSubmittedTotal
                    rateWindowCvCompleted = cvCompletedTotal
                    rateWindowYoloRequested = yoloRequestedTotal
                    rateWindowYoloCompleted = yoloCompletedTotal
                    value
                } else lastRateMetrics
                val detections = result.detections.take(5).joinToString(", ") {
                    "${it.label}#${it.trackId ?: "—"} ${(it.confidence * 100).toInt()}%"
                }.ifEmpty { "none" }
                val trackClassSummary = result.detections.groupBy { it.label }
                    .toSortedMap()
                    .entries.joinToString(", ") { (label, items) ->
                        "$label=${items.size} (tracked=${items.count { it.trackId != null }})"
                    }.ifEmpty { "none" }
                val yoloClassSummary = result.yoloCandidates.groupBy { it.label }
                    .toSortedMap()
                    .entries.joinToString(", ") { (label, items) -> "$label=${items.size}" }
                    .ifEmpty { "none" }
                val yoloTrace = result.yoloCandidates.take(64).joinToString("|") {
                    "${it.label}@${(it.confidence * 100).toInt()}"
                }.ifEmpty { "none" }
                val trackTrace = result.detections.take(64).joinToString("|") {
                    "${it.label}#${it.trackId ?: 0}@${(it.confidence * 100).toInt()}"
                }.ifEmpty { "none" }
                val ageMs = if (result.frameReceivedNs > 0L) {
                    (result.inferenceCompletedNs - result.frameReceivedNs).coerceAtLeast(0L) / 1_000_000.0
                } else {
                    (result.inferenceCompletedNs - result.frameTimestampNs).coerceAtLeast(0L) / 1_000_000.0
                }
                val resultReadyNs = SystemClock.elapsedRealtimeNanos()
                val processor = aiFrameProcessor
                if (now - lastAiFileLogAtMs >= 1_000L) {
                    lastAiFileLogAtMs = now
                    (activity as? UvcCaptureActivity)?.let {
                        val gmcMotion = "%.2f".format(Locale.US, result.gmcMotionMagnitudePx)
                        val frameAge = "%.2f".format(Locale.US, ageMs)
                        val lifetimeYoloFps = yoloCompletedTotal * 1000.0 /
                            (now - aiStartedAtMs).coerceAtLeast(1L)
                        AppFileLogger.log(
                            it,
                            "uvc_ai_metrics",
                            "cv_fps=${fps?.let { value -> "%.2f".format(Locale.US, value) } ?: "warming"};" +
                                "detector_lifetime_avg_fps=%.2f;frame_age_ms=$frameAge;gmc_motion_mean_px=$gmcMotion;".format(Locale.US, lifetimeYoloFps) +
                                "rate_window_s=%.2f;$rateMetrics;".format(Locale.US, lastRateWindowSeconds) +
                                "capture_total=$captureTotal;cv_gate_accepted=$cvAcceptedTotal;cv_gate_rejected=${cvGateRejectedCount.get()};" +
                                "cv_buffer_acquire_failed=${cvBufferAcquireFailedCount.get()};cv_submitted=$cvSubmittedTotal;cv_completed=$cvCompletedTotal;" +
                                "yolo_gate_requested=$yoloRequestedTotal;yolo_gate_skipped=${yoloGateSkipCount.get()};yolo_completed=$yoloCompletedTotal;" +
                                "processor_submitted=${processor?.submittedFrames ?: 0};processor_replaced=${processor?.replacedFrames ?: 0};" +
                                "processor_processed=${processor?.processedFrames ?: 0};processor_failed=${processor?.failedFrames ?: 0};processor_dropped=${processor?.droppedFrames ?: 0};" +
                                "source_timestamp_invalid=${invalidSourceTimestampCount.get()};source_timestamp_non_monotonic=${nonMonotonicSourceTimestampCount.get()};" +
                                "yolo_candidates=${result.yoloCandidates.size};yolo_classes=$yoloClassSummary;yolo_trace=$yoloTrace;" +
                                "tracked_objects=${result.detections.size};track_classes=$trackClassSummary;tracks=${result.detections.count { it.trackId != null }};" +
                                "track_trace=$trackTrace;detector_executed=${result.detectorExecuted};cadence=${if (cvCadence.isStableTracking()) "stable" else "search"};" +
                                "controller=${cvCadence.diagnosticsSnapshot(nowNs)};gmc_target_pairs=128;" +
                                "frame=${result.sourceWidth}x${result.sourceHeight};backend=${result.diagnostics ?: "n/a"}"
                        )
                    }
                }
                val text = buildString {
                    append("USB AI: ")
                    append("CV %.1f FPS | YOLO %.1f FPS | %s | age %.1f ms".format(
                        Locale.US, fps ?: 0.0,
                        lastYoloCompletedFps,
                        if (cvCadence.isStableTracking()) "stable" else "search", ageMs,
                    ))
                    append("\nRolling rates: $rateMetrics")
                    append("\nCV gate accepted/rejected: $cvAcceptedTotal/${cvGateRejectedCount.get()} | submitted: $cvSubmittedTotal | completed: $cvCompletedTotal")
                    append("\nYOLO gate requested/skipped/completed: $yoloRequestedTotal/${yoloGateSkipCount.get()}/$yoloCompletedTotal")
                    append("\nTimestamp anomalies: invalid=${invalidSourceTimestampCount.get()} non_monotonic=${nonMonotonicSourceTimestampCount.get()}")
                    append("\nTimestamp source: AUSBC callback arrival; UVC sensor timestamp unavailable")
                    append("\nAI submitted: ${processor?.submittedFrames ?: 0} | replaced: ${processor?.replacedFrames ?: 0} | processed: ${processor?.processedFrames ?: 0} | failed: ${processor?.failedFrames ?: 0} | dropped: ${processor?.droppedFrames ?: 0}")
                    append("\nYOLO candidates: ${result.yoloCandidates.size} | $yoloClassSummary")
                    append("\nTracks: ${result.detections.size} | $detections")
                    append("\n")
                    append(result.diagnostics ?: "No backend diagnostics")
                }
                mainHandler.post {
                    if (isAdded && generation == aiModelGeneration && ::aiStatsText.isInitialized) {
                        ensureDetectionOverlayAttached()
                        detectionOverlay.setDetections(result.detections, result.sourceWidth, result.sourceHeight, result.sourceRotationDegrees)
                        val overlayDeliveryMs = (SystemClock.elapsedRealtimeNanos() - resultReadyNs) / 1_000_000.0
                        val captureToOverlayMs = if (result.frameReceivedNs > 0L) {
                            (SystemClock.elapsedRealtimeNanos() - result.frameReceivedNs) / 1_000_000.0
                        } else Double.NaN
                        if (now - lastOverlayFileLogAtMs >= 1_000L) {
                            lastOverlayFileLogAtMs = now
                            AppFileLogger.log(
                                requireContext(), "uvc_overlay_metrics",
                                "overlay_delivery_ms=%.2f;capture_to_overlay_ms=%.2f;processed=${processor?.processedFrames ?: 0};replaced=${processor?.replacedFrames ?: 0}".format(
                                    Locale.US, overlayDeliveryMs, captureToOverlayMs,
                                ),
                            )
                        }
                        val overlayState = "Overlay: attached=${detectionOverlay.parent === previewContainer} " +
                            "${detectionOverlay.width}×${detectionOverlay.height} px | boxes=${result.detections.size}"
                        latestAiReport = "$text\n$overlayState"
                        aiStatsText.text = latestAiReport
                    }
                }
            },
            onError = { error ->
                (activity as? UvcCaptureActivity)?.let { AppFileLogger.log(it, "uvc_ai_stopped", "error=${error.javaClass.simpleName}: ${error.message}", "ERROR") }
                mainHandler.post {
                    if (isAdded && generation == aiModelGeneration && ::aiStatsText.isInitialized) {
                        if (::detectionOverlay.isInitialized) {
                            detectionOverlay.setDetections(emptyList(), 0, 0, 0)
                        }
                        latestAiReport = "USB AI unavailable: the verified VisDrone model is missing or HTP initialization failed. Use the Model button to import the SHA-256-verified file.\n${error.message}\nVideo capture remains available; no COCO fallback is used."
                        aiStatsText.text = latestAiReport
                    }
                }
            },
            stopOnError = true,
            shouldRunNeuralInference = { frame ->
                val run = cvCadence.shouldRunDetector(frame.timestampNs)
                if (run) yoloGateRunCount.incrementAndGet() else yoloGateSkipCount.incrementAndGet()
                run
            },
        )
    }

    private fun copyDiagnosticsReport() {
        if (!::statusText.isInitialized) return
        val report = buildString {
            appendLine("DroneGCS USB capture diagnostics")
            appendLine("Status: ${statusText.text}")
            appendLine(deviceInfoText.text)
            appendLine(frameStatsText.text)
            appendLine(modesText.text)
            appendLine(latestAiReport)
        }
        val clipboard = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("DroneGCS USB diagnostics", report))
        Toast.makeText(requireContext(), "USB-диагностика скопирована", Toast.LENGTH_SHORT).show()
    }

    private fun stopUsbAiProcessor() {
        aiStartPending = false
        val processor = aiFrameProcessor
        aiFrameProcessor = null
        if (processor != null && !aiClosePending) {
            aiClosePending = true
            processor.closeAsync {
                mainHandler.post {
                    aiClosePending = false
                    if (isAdded && aiStartPending) {
                        aiStartPending = false
                        startUsbAiProcessorAfterClose()
                    }
                }
            }
        }
    }

    private fun refreshSupportedModes() {
        val modes = getAllPreviewSizes()
            ?.map { "${it.width}x${it.height}" }
            ?.distinct()
            .orEmpty()
        val camera = getCurrentCamera() as? CameraUVC
        val negotiated = camera?.getNegotiatedPreviewInfo() ?: "not exposed"
        val streamInfo = camera?.getNegotiatedStreamInfo() ?: "waiting for native PROBE"
        mainHandler.post {
            if (!isAdded || !::modesText.isInitialized) return@post
            val resolutions = if (modes.isEmpty()) {
                "not reported by AUSBC"
            } else {
                modes.joinToString(" · ")
            }
            modesText.text = "Negotiated UVC: $negotiated\n$streamInfo\nResolutions reported by AUSBC: $resolutions"
        }
    }

    private fun updateStatus(message: String) {
        mainHandler.post {
            if (isAdded && ::statusText.isInitialized) statusText.text = message
        }
    }

    companion object {
        private const val PREFERENCES_NAME = "uvc_camera_settings"
        private const val KEY_LAST_GOOD_FORMAT = "last_good_format"
    }
}



/** Draws detector boxes over the live UVC preview using center-crop coordinates. */
private class UvcDetectionOverlayView(context: Context) : View(context) {
    private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.GREEN
        style = Paint.Style.STROKE
        strokeWidth = 3f * resources.displayMetrics.density
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 12f * resources.displayMetrics.density
        typeface = Typeface.DEFAULT_BOLD
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xCC008000.toInt()
        style = Paint.Style.FILL
    }
    @Volatile private var detections = emptyList<ru.dronegcs.ai.core.Detection>()
    @Volatile private var sourceWidth = 0
    @Volatile private var sourceHeight = 0
    @Volatile private var rotationDegrees = 0

    fun setDetections(detections: List<ru.dronegcs.ai.core.Detection>, width: Int, height: Int, rotation: Int) {
        this.detections = detections
        sourceWidth = width
        sourceHeight = height
        rotationDegrees = ((rotation % 360) + 360) % 360
        visibility = View.VISIBLE
        postInvalidateOnAnimation()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val sw = sourceWidth
        val sh = sourceHeight
        if (sw <= 0 || sh <= 0 || width <= 0 || height <= 0) return
        // The UVC TextureView is MATCH_PARENT and aspect-ratio adjustment is disabled
        // in CameraRequest. Android therefore maps the complete preview buffer to the
        // complete view bounds; applying center-crop here shifts boxes horizontally.
        // Detector boxes are already normalized back into source-frame coordinates.
        detections.forEach { detection ->
            val box = detection.box
            val left = box.left * width
            val top = box.top * height
            val right = box.right * width
            val bottom = box.bottom * height
            if (right <= left || bottom <= top) return@forEach
            canvas.drawRect(RectF(left, top, right, bottom), boxPaint)
            val trackLabel = detection.trackId?.let { "#$it " } ?: ""
            val label = "$trackLabel${detection.label} ${(detection.confidence * 100).toInt()}%"
            val labelTop = (top - textPaint.textSize - 8f).coerceAtLeast(0f)
            canvas.drawRect(left, labelTop, left + textPaint.measureText(label) + 12f,
                labelTop + textPaint.textSize + 8f, labelPaint)
            canvas.drawText(label, left + 6f, labelTop + textPaint.textSize + 2f, textPaint)
        }
    }
}

/** Bounded direct-buffer pool for the AUSBC ByteArray callback. */
private class UvcNv21BufferPool(
    private val maxBuffers: Int = 3,
) {
    private val lock = Any()
    private val available = ArrayDeque<ByteBuffer>()
    private var allocated = 0

    fun acquire(data: ByteArray, width: Int, height: Int, timestampNs: Long): VideoFrame? {
        require(width > 0 && height > 0 && width % 2 == 0 && height % 2 == 0)
        require(data.size == width * height * 3 / 2) {
            "Invalid packed NV21 frame: ${data.size} bytes for ${width}x${height}"
        }
        val buffer = synchronized(lock) {
            val reusable = available.firstOrNull { it.capacity() >= data.size }
            when {
                reusable != null -> {
                    available.remove(reusable)
                    reusable
                }
                allocated < maxBuffers -> {
                    allocated++
                    ByteBuffer.allocateDirect(data.size)
                }
                available.isNotEmpty() -> {
                    // Replace a free undersized buffer after a UVC resolution change.
                    available.removeFirst()
                    ByteBuffer.allocateDirect(data.size)
                }
                else -> null
            }
        } ?: return null

        buffer.clear()
        buffer.limit(data.size)
        buffer.put(data)
        buffer.flip()
        return UvcNv21VideoFrame(buffer, width, height, timestampNs) { release(buffer) }
    }

    private fun release(buffer: ByteBuffer) {
        synchronized(lock) {
            buffer.clear()
            if (available.size < maxBuffers) available.addLast(buffer)
        }
    }
}

/** Direct NV21 frame retained until the inference worker finishes with it. */
private class UvcNv21VideoFrame(
    private val buffer: ByteBuffer,
    override val width: Int,
    override val height: Int,
    override val timestampNs: Long,
    private val releaseBuffer: (ByteBuffer) -> Unit,
) : VideoFrame {
    private val released = AtomicBoolean(false)
    override val pixelFormat: PixelFormat = PixelFormat.NV21
    override val receivedAtNs: Long = timestampNs
    override val planes: List<FramePlane> = listOf(
        FramePlane(buffer, rowStride = width, pixelStride = 1)
    )

    override fun close() {
        if (released.compareAndSet(false, true)) releaseBuffer(buffer)
    }
}
/** Bounded direct-buffer pool for raw packed YUYV callback frames. */
private class UvcYuyvBufferPool(
    private val maxBuffers: Int = 3,
) {
    private val lock = Any()
    private val available = ArrayDeque<ByteBuffer>()
    private var allocated = 0

    fun acquire(
        source: ByteBuffer,
        actualBytes: Int,
        width: Int,
        height: Int,
        timestampNs: Long,
        receivedAtNs: Long,
    ): VideoFrame? {
        if (width <= 0 || height <= 0 || width % 2 != 0 ||
            width > Int.MAX_VALUE / 2 || height > Int.MAX_VALUE / (width * 2)
        ) return null
        val requiredBytes = width * height * 2
        if (actualBytes < requiredBytes || actualBytes > source.remaining()) return null
        val buffer = synchronized(lock) {
            val reusable = available.firstOrNull { it.capacity() >= requiredBytes }
            when {
                reusable != null -> {
                    available.remove(reusable)
                    reusable
                }
                allocated < maxBuffers -> {
                    allocated++
                    ByteBuffer.allocateDirect(requiredBytes)
                }
                available.isNotEmpty() -> {
                    available.removeFirst().also {
                        if (it.capacity() < requiredBytes) return@synchronized ByteBuffer.allocateDirect(requiredBytes)
                    }
                }
                else -> null
            }
        } ?: return null

        buffer.clear()
        buffer.limit(requiredBytes)
        val view = source.duplicate()
        view.limit(view.position() + requiredBytes)
        buffer.put(view)
        buffer.flip()
        return UvcYuyvVideoFrame(buffer, width, height, timestampNs, receivedAtNs) { release(buffer) }
    }

    private fun release(buffer: ByteBuffer) {
        synchronized(lock) {
            buffer.clear()
            if (available.size < maxBuffers) available.addLast(buffer)
        }
    }
}

/** Kotlin-owned packed YUYV frame retained until the inference worker finishes with it. */
private class UvcYuyvVideoFrame(
    private val buffer: ByteBuffer,
    override val width: Int,
    override val height: Int,
    override val timestampNs: Long,
    override val receivedAtNs: Long,
    private val releaseBuffer: (ByteBuffer) -> Unit,
) : VideoFrame {
    private val released = AtomicBoolean(false)
    override val pixelFormat: PixelFormat = PixelFormat.YUYV
    override val planes: List<FramePlane> = listOf(
        FramePlane(buffer, rowStride = width * 2, pixelStride = 2)
    )

    override fun close() {
        if (released.compareAndSet(false, true)) releaseBuffer(buffer)
    }
}
