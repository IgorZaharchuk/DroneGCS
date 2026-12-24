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
import androidx.fragment.app.FragmentActivity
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
import ru.dronegcs.ai.core.FramePlane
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

open class UvcCaptureHostActivity : FragmentActivity() {
    protected lateinit var statusText: TextView
    protected lateinit var retryButton: Button
    protected lateinit var statusOverlay: LinearLayout
    protected val cameraContainerId = View.generateViewId()
    private var permissionReceiverRegistered = false
    private val permissionAction by lazy { "$packageName.USB_PERMISSION" }
    private val preferences by lazy {
        getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
    }

    private var usbLifecycleReceiverRegistered = false
    private var uvcModeActive = false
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
                UsbManager.ACTION_USB_DEVICE_DETACHED -> if (uvcModeActive) handleUvcDeviceDetached()
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> if (uvcModeActive) scheduleUvcReconnect()
            }
        }
    }

    private fun scheduleUvcReconnect() {
        val generation = ++reconnectGeneration

        fun checkForDevice(attempt: Int) {
            if (!uvcModeActive || generation != reconnectGeneration || isFinishing || isDestroyed ||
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
        if (uvcModeActive) reconcileUsbSession()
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
        if (!uvcModeActive || !::statusOverlay.isInitialized || isFinishing || isDestroyed) return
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

    internal open fun submitUvcFrame(frame: VideoFrame, arrivalTimeNs: Long): Boolean {
        frame.close()
        return false
    }

    internal open fun publishUvcSourceDiagnostics(report: String) {}

    protected fun startUvcCapture() {
        uvcModeActive = true
        AppFileLogger.log(this, "capture_source_selected", "source=usb_uvc;screen=CameraAiTestActivity")
        requestCameraPermission()
    }

    protected fun stopUvcCapture() {
        uvcModeActive = false
        invalidatePendingCameraWork()
        activeUsbDeviceId = null
        supportFragmentManager.findFragmentByTag(CAMERA_TAG)?.let { fragment ->
            supportFragmentManager.beginTransaction().remove(fragment).commitNowAllowingStateLoss()
        }
    }

    protected fun requestCameraPermission() {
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
            publishUvcSourceDiagnostics("USB UVC SOURCE\nNegotiation failed: $reason")
            return
        }

        AppFileLogger.log(this, "uvc_format_retry", "from=$currentFormat; to=$nextFormat; reason=$reason", "WARN")
        statusText.text = "MJPEG did not produce frames. Retrying with YUY2/YUYV…"
        publishUvcSourceDiagnostics("USB UVC SOURCE\nRetrying transport: $FORMAT_MJPEG → $nextFormat; reason=$reason")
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
        publishUvcSourceDiagnostics("USB UVC SOURCE\nPermission / connection: $message\nRetry action is available below.")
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
        const val EXTRA_SOURCE_USB = "extra_capture_source_usb"
    }
}

class UvcCaptureFragment : CameraFragment() {
    private lateinit var previewContainer: FrameLayout
    private lateinit var statusText: TextView
    private lateinit var frameStatsText: TextView
    private lateinit var deviceInfoText: TextView
    private lateinit var modesText: TextView
    private val cvGateAcceptedCount = AtomicLong(0)
    private val cvGateRejectedCount = AtomicLong(0)
    private val cvBufferAcquireFailedCount = AtomicLong(0)
    private val cvSubmittedCount = AtomicLong(0)
    private lateinit var previewView: AspectRatioTextureView

    private val mainHandler = Handler(Looper.getMainLooper())
    private val frameCount = AtomicLong(0)
    private val aiRawFrameBufferPool = UvcYuyvBufferPool()
    private val lastUiUpdate = AtomicLong(0)
    private val fallbackStarted = AtomicBoolean(false)
    @Volatile private var lastFrameSize = 0
    @Volatile private var lastFrameFormat = "—"
    private var lastDisplayedFrameCount = 0L
    private var lastFileLogAtMs = 0L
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
        get() = preferences.getString(UvcCaptureHostActivity.KEY_ACTIVE_FORMAT, UvcCaptureHostActivity.FORMAT_MJPEG)
            ?: UvcCaptureHostActivity.FORMAT_MJPEG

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
                (activity as? UvcCaptureHostActivity)?.let {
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
                (activity as? UvcCaptureHostActivity)?.let {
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
            // Copy callback-owned YUYV memory into a bounded pool and submit it
            // to the single Activity-owned AI pipeline.
            val frame = aiRawFrameBufferPool.acquire(
                data, actualBytes, width, height, callbackStartedNanos, callbackStartedNanos
            )
            if (frame == null) {
                cvBufferAcquireFailedCount.incrementAndGet()
            } else {
                val accepted = (activity as? UvcCaptureHostActivity)
                    ?.submitUvcFrame(frame, callbackStartedNanos) == true
                if (accepted) {
                    cvGateAcceptedCount.incrementAndGet()
                    cvSubmittedCount.incrementAndGet()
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
                    publishSourceDiagnostics()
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
                (activity as? UvcCaptureHostActivity)?.let { AppFileLogger.log(it, "uvc_first_frame", "size=${width}x${height}; format=${format.name}; bytes=${data.size}") }
                updateStatus("Video stream active; decoded frames are arriving")
                mainHandler.post { if (isAdded) refreshSupportedModes() }
            }
            lastFrameSize = data.size
            lastFrameFormat = format.name
            val logNow = SystemClock.elapsedRealtime()
            if (logNow - lastFileLogAtMs >= 1_000L) {
                lastFileLogAtMs = logNow
                (activity as? UvcCaptureHostActivity)?.let { AppFileLogger.log(it, "uvc_capture_metrics", "frames=$receivedCount; size=${width}x${height}; format=${format.name}; bytes=${data.size}; long_gaps=$longFrameGaps; worst_interval_ms=%.1f; callback_overhead_ms=%.2f".format(Locale.US, worstFrameIntervalMs, worstCallbackOverheadMs)) }
            }

            // Packed NV21 is deliberately not an AI input. USB AI uses only the raw YUYV GPU path.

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
                    publishSourceDiagnostics()
                }
            }
        }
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
        val format = if (requestedFormat == UvcCaptureHostActivity.FORMAT_YUYV) {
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
                (activity as? UvcCaptureHostActivity)?.let { AppFileLogger.log(it, "uvc_camera_state", "state=OPENED; message=$msg; format=$requestedFormat") }
                // AUSBC may rebuild/clear the preview container while attaching its TextureView.
                // Reattach the overlay after camera startup instead of assuming it survived.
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
                publishSourceDiagnostics()
                updateStatus("Requesting 1920×1080 @ 60 FPS (${requestedFormat.removePrefix("FORMAT_")}); verifying UVC PROBE/COMMIT…")
                refreshSupportedModes()

                mainHandler.postDelayed({
                    if (isAdded && frameCount.get() == 0L && fallbackStarted.compareAndSet(false, true)) {
                        (activity as? UvcCaptureHostActivity)?.retryWithNextFormat(
                            requestedFormat,
                            "camera opened but no frames arrived"
                        )
                    }
                }, 7000)
            }
            ICameraStateCallBack.State.CLOSED -> {
                (activity as? UvcCaptureHostActivity)?.let { AppFileLogger.log(it, "uvc_camera_state", "state=CLOSED; message=$msg") }
                (getCurrentCamera() as? CameraUVC)?.setRawFrameCallback(null)
                removePreviewDataCallBack(previewCallback)
                updateStatus("UVC camera closed")
            }
            ICameraStateCallBack.State.ERROR -> {
                (activity as? UvcCaptureHostActivity)?.let { AppFileLogger.log(it, "uvc_camera_state", "state=ERROR; message=$msg", "ERROR") }
                if (fallbackStarted.compareAndSet(false, true)) {
                    (activity as? UvcCaptureHostActivity)?.retryWithNextFormat(
                        requestedFormat,
                        msg ?: "camera open error"
                    )
                }
            }
        }
    }

    override fun clear() {
        (activity as? UvcCaptureHostActivity)?.let { AppFileLogger.log(it, "uvc_fragment_lifecycle", "state=cleared; captured_frames=${frameCount.get()}; ai_pipeline=activity_owned") }
        (getCurrentCamera() as? CameraUVC)?.setRawFrameCallback(null)
        removePreviewDataCallBack(previewCallback)
        super.clear()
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
            publishSourceDiagnostics()
        }
    }

    private fun publishSourceDiagnostics() {
        if (!isAdded || !::statusText.isInitialized) return
        val report = buildString {
            appendLine("USB UVC SOURCE")
            appendLine("Status: ${statusText.text}")
            if (::deviceInfoText.isInitialized) appendLine(deviceInfoText.text)
            if (::frameStatsText.isInitialized) appendLine(frameStatsText.text)
            if (::modesText.isInitialized) appendLine(modesText.text)
            appendLine("Common pipeline submission: accepted=${cvGateAcceptedCount.get()} " +
                "rejected=${cvGateRejectedCount.get()} buffer_unavailable=${cvBufferAcquireFailedCount.get()}")
            appendLine("AI owner: CameraAiTestActivity · SharedAiPipeline")
        }
        (activity as? UvcCaptureHostActivity)?.publishUvcSourceDiagnostics(report)
    }

    private fun updateStatus(message: String) {
        mainHandler.post {
            if (isAdded && ::statusText.isInitialized) {
                statusText.text = message
                publishSourceDiagnostics()
            }
        }
    }

    companion object {
        private const val PREFERENCES_NAME = "uvc_camera_settings"
        private const val KEY_LAST_GOOD_FORMAT = "last_good_format"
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
}    override fun getRootView(inflater: LayoutInflater, container: ViewGroup?): View {
        val context = requireContext()
        previewContainer = FrameLayout(context).apply { setBackgroundColor(Color.BLACK) }
        val root = FrameLayout(context).apply {
            setBackgroundColor(Color.BLACK)
            addView(previewContainer, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ))
        }

        // These are data holders only. The Activity renders them in its one shared
        // diagnostics panel; the fragment owns no diagnostics UI or detection overlay.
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
        }
        modesText = TextView(context).apply {
            setTextColor(Color.LTGRAY)
            textSize = 10f
            text = "Negotiated UVC modes: reading…"
        }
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
        val format = if (requestedFormat == UvcCaptureHostActivity.FORMAT_YUYV) {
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
                (activity as? UvcCaptureHostActivity)?.let { AppFileLogger.log(it, "uvc_camera_state", "state=OPENED; message=$msg; format=$requestedFormat") }
                // AUSBC may rebuild/clear the preview container while attaching its TextureView.
                // Reattach the overlay after camera startup instead of assuming it survived.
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
                publishSourceDiagnostics()
                updateStatus("Requesting 1920×1080 @ 60 FPS (${requestedFormat.removePrefix("FORMAT_")}); verifying UVC PROBE/COMMIT…")
                refreshSupportedModes()

                mainHandler.postDelayed({
                    if (isAdded && frameCount.get() == 0L && fallbackStarted.compareAndSet(false, true)) {
                        (activity as? UvcCaptureHostActivity)?.retryWithNextFormat(
                            requestedFormat,
                            "camera opened but no frames arrived"
                        )
                    }
                }, 7000)
            }
            ICameraStateCallBack.State.CLOSED -> {
                (activity as? UvcCaptureHostActivity)?.let { AppFileLogger.log(it, "uvc_camera_state", "state=CLOSED; message=$msg") }
                (getCurrentCamera() as? CameraUVC)?.setRawFrameCallback(null)
                removePreviewDataCallBack(previewCallback)
                updateStatus("UVC camera closed")
            }
            ICameraStateCallBack.State.ERROR -> {
                (activity as? UvcCaptureHostActivity)?.let { AppFileLogger.log(it, "uvc_camera_state", "state=ERROR; message=$msg", "ERROR") }
                if (fallbackStarted.compareAndSet(false, true)) {
                    (activity as? UvcCaptureHostActivity)?.retryWithNextFormat(
                        requestedFormat,
                        msg ?: "camera open error"
                    )
                }
            }
        }
    }

    override fun clear() {
        (activity as? UvcCaptureHostActivity)?.let { AppFileLogger.log(it, "uvc_fragment_lifecycle", "state=cleared; captured_frames=${frameCount.get()}; ai_pipeline=activity_owned") }
        (getCurrentCamera() as? CameraUVC)?.setRawFrameCallback(null)
        removePreviewDataCallBack(previewCallback)
        super.clear()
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
            publishSourceDiagnostics()
        }
    }

    private fun publishSourceDiagnostics() {
        if (!isAdded || !::statusText.isInitialized) return
        val report = buildString {
            appendLine("USB UVC SOURCE")
            appendLine("Status: ${statusText.text}")
            if (::deviceInfoText.isInitialized) appendLine(deviceInfoText.text)
            if (::frameStatsText.isInitialized) appendLine(frameStatsText.text)
            if (::modesText.isInitialized) appendLine(modesText.text)
            appendLine("Common pipeline submission: accepted=${cvGateAcceptedCount.get()} " +
                "rejected=${cvGateRejectedCount.get()} buffer_unavailable=${cvBufferAcquireFailedCount.get()}")
            appendLine("AI owner: CameraAiTestActivity · SharedAiPipeline")
        }
        (activity as? UvcCaptureHostActivity)?.publishUvcSourceDiagnostics(report)
    }

    private fun updateStatus(message: String) {
        mainHandler.post {
            if (isAdded && ::statusText.isInitialized) {
                statusText.text = message
                publishSourceDiagnostics()
            }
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
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 12f * resources.displayMetrics.density
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val labelBackgroundPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xCC00A000.toInt()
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
            // Match the common camera/video overlay: canonical category pictogram
            // plus track ID. Source label and confidence stay in diagnostics.
            val categoryIcon = when (detection.canonicalClassId) {
                0 -> "👤"
                1 -> "🚲"
                2 -> "🚗"
                else -> "•"
            }
            val label = categoryIcon + (detection.trackId?.let { " #$it" } ?: "")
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
