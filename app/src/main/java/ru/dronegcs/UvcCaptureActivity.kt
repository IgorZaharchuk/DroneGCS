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
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.Switch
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
    private lateinit var retryButton: Button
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
        retryButton = Button(this).apply {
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

    internal fun restartCameraFragment() {
        supportFragmentManager.beginTransaction()
            .replace(cameraContainerId, UvcCaptureFragment(), "uvc-camera")
            .commit()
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
    private lateinit var formatSpinner: Spinner
    private lateinit var resolutionSpinner: Spinner
    private lateinit var renderSpinner: Spinner
    private lateinit var rawFramesSwitch: Switch

    private val mainHandler = Handler(Looper.getMainLooper())
    private val frameCount = AtomicLong(0)
    private val lastUiUpdate = AtomicLong(0)
    @Volatile private var lastFrameSize = 0
    @Volatile private var lastFrameFormat = "—"
    private var lastDisplayedFrameCount = 0L
    private var lastDisplayedAt = 0L

    private val preferences by lazy {
        requireContext().getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
    }

    private val previewCallback = object : IPreviewDataCallBack {
        override fun onPreviewData(
            data: ByteArray?,
            width: Int,
            height: Int,
            format: IPreviewDataCallBack.DataFormat
        ) {
            if (data == null) return

            val receivedCount = frameCount.incrementAndGet()
            if (receivedCount == 1L) updateStatus("First UVC frame received")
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
        val context = requireContext()
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            setPadding(12, 8, 12, 8)
        }

        statusText = TextView(context).apply {
            setTextColor(Color.WHITE)
            textSize = 15f
            text = "Waiting for USB permission and UVC camera…"
        }

        formatSpinner = createSpinner(listOf("MJPEG", "YUYV"), selectedFormatLabel())
        resolutionSpinner = createSpinner(listOf(selectedResolution()), selectedResolution())
        renderSpinner = createSpinner(listOf("NORMAL", "OPENGL"), selectedRenderLabel())
        rawFramesSwitch = Switch(context).apply {
            text = "Raw frames callback"
            setTextColor(Color.WHITE)
            isChecked = preferences.getBoolean(KEY_RAW_FRAMES, true)
            setOnCheckedChangeListener { _, checked ->
                preferences.edit().putBoolean(KEY_RAW_FRAMES, checked).apply()
                frameStatsText.text = if (checked) "Waiting for raw frames…" else "Raw frames callback disabled"
            }
        }

        val settings = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 6, 0, 4)
        }
        addSettingRow(settings, "Format", formatSpinner)
        addSettingRow(settings, "Resolution", resolutionSpinner)
        addSettingRow(settings, "Rendering", renderSpinner)
        settings.addView(rawFramesSwitch)

        formatSpinner.onItemSelectedListener = preferenceListener(KEY_FORMAT) { label ->
            if (label == "MJPEG") "FORMAT_MJPEG" else "FORMAT_YUYV"
        }
        resolutionSpinner.onItemSelectedListener = preferenceListener(KEY_RESOLUTION) { it }
        renderSpinner.onItemSelectedListener = preferenceListener(KEY_RENDER) { it }

        val applyButton = Button(context).apply {
            text = "Apply and restart camera"
            setOnClickListener {
                updateStatus("Restarting camera with selected settings…")
                (activity as? UvcCaptureActivity)?.restartCameraFragment()
            }
        }

        frameStatsText = TextView(context).apply {
            setTextColor(Color.LTGRAY)
            textSize = 12f
            text = if (preferences.getBoolean(KEY_RAW_FRAMES, true)) {
                "No frames received"
            } else {
                "Raw frames callback disabled"
            }
            setPadding(0, 4, 0, 6)
        }
        modesText = TextView(context).apply {
            setTextColor(Color.LTGRAY)
            textSize = 11f
            text = "Camera modes: waiting for camera open…"
            setPadding(0, 0, 0, 6)
        }
        previewContainer = FrameLayout(context).apply {
            setBackgroundColor(Color.BLACK)
        }

        root.addView(statusText)
        root.addView(settings)
        root.addView(applyButton)
        root.addView(frameStatsText)
        root.addView(modesText)
        root.addView(previewContainer, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ))
        return root
    }

    private fun createSpinner(options: List<String>, selected: String): Spinner {
        val spinner = Spinner(requireContext())
        setSpinnerOptions(spinner, options, selected)
        return spinner
    }

    private fun setSpinnerOptions(spinner: Spinner, options: List<String>, selected: String) {
        val adapter = ArrayAdapter(
            requireContext(),
            android.R.layout.simple_spinner_item,
            options
        ).also { it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        spinner.adapter = adapter
        val index = options.indexOf(selected).let { if (it >= 0) it else 0 }
        spinner.setSelection(index, false)
    }

    private fun addSettingRow(parent: LinearLayout, label: String, spinner: Spinner) {
        val row = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        row.addView(TextView(requireContext()).apply {
            text = label
            setTextColor(Color.LTGRAY)
            textSize = 13f
        }, LinearLayout.LayoutParams(104, ViewGroup.LayoutParams.WRAP_CONTENT))
        row.addView(spinner, LinearLayout.LayoutParams(0, 42, 1f))
        parent.addView(row)
    }

    private fun preferenceListener(
        key: String,
        transform: (String) -> String
    ): AdapterView.OnItemSelectedListener = object : AdapterView.OnItemSelectedListener {
        override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
            val value = parent?.getItemAtPosition(position)?.toString() ?: return
            preferences.edit().putString(key, transform(value)).apply()
        }

        override fun onNothingSelected(parent: AdapterView<*>?) = Unit
    }

    private fun selectedFormatLabel(): String =
        if (preferences.getString(KEY_FORMAT, "FORMAT_YUYV") == "FORMAT_MJPEG") "MJPEG" else "YUYV"

    private fun selectedRenderLabel(): String =
        preferences.getString(KEY_RENDER, "NORMAL") ?: "NORMAL"

    private fun selectedResolution(): String =
        preferences.getString(KEY_RESOLUTION, "640x480") ?: "640x480"

    private fun refreshSupportedModes() {
        val modes = getAllPreviewSizes()
            ?.map { "${it.width}x${it.height}" }
            ?.distinct()
            .orEmpty()
        mainHandler.post {
            if (!isAdded || !::modesText.isInitialized) return@post
            if (modes.isEmpty()) {
                modesText.text = "Supported modes: not reported by AUSBC"
            } else {
                modesText.text = "Supported ${selectedFormatLabel()} modes: ${modes.joinToString(" · ")}"
                val selected = selectedResolution()
                val options = (modes + selected).distinct()
                setSpinnerOptions(resolutionSpinner, options, selected)
                resolutionSpinner.onItemSelectedListener = preferenceListener(KEY_RESOLUTION) { it }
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
        return usbManager.deviceList.values.firstOrNull {
            it.vendorId == TARGET_VENDOR_ID && it.productId == TARGET_PRODUCT_ID
        }
    }

    override fun getCameraRequest(): CameraRequest {
        val format = when (preferences.getString(KEY_FORMAT, "FORMAT_YUYV")) {
            "FORMAT_MJPEG" -> CameraRequest.PreviewFormat.FORMAT_MJPEG
            else -> CameraRequest.PreviewFormat.FORMAT_YUYV
        }
        val renderMode = when (preferences.getString(KEY_RENDER, "NORMAL")) {
            "OPENGL" -> CameraRequest.RenderMode.OPENGL
            else -> CameraRequest.RenderMode.NORMAL
        }
        val resolution = selectedResolution().split("x")
        val width = resolution.getOrNull(0)?.toIntOrNull() ?: 640
        val height = resolution.getOrNull(1)?.toIntOrNull() ?: 480

        return CameraRequest.Builder()
            .setPreviewWidth(width)
            .setPreviewHeight(height)
            .setRenderMode(renderMode)
            .setPreviewFormat(format)
            .setRawPreviewData(preferences.getBoolean(KEY_RAW_FRAMES, true))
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
                if (preferences.getBoolean(KEY_RAW_FRAMES, true)) {
                    addPreviewDataCallBack(previewCallback)
                }
                refreshSupportedModes()
                updateStatus("UVC camera opened; checking preview…")
                if (preferences.getBoolean(KEY_RAW_FRAMES, true)) {
                    mainHandler.postDelayed({
                        if (isAdded && frameCount.get() == 0L) {
                            updateStatus("Camera opened, but no raw frames arrived.")
                        }
                    }, 5000)
                } else {
                    frameStatsText.text = "Raw frames callback disabled — check the preview image"
                }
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
            if (isAdded && ::statusText.isInitialized) statusText.text = message
        }
    }

    companion object {
        private const val TARGET_VENDOR_ID = 0x1908
        private const val TARGET_PRODUCT_ID = 0x2311
        private const val PREFERENCES_NAME = "uvc_camera_settings"
        private const val KEY_FORMAT = "format"
        private const val KEY_RESOLUTION = "resolution"
        private const val KEY_RENDER = "render"
        private const val KEY_RAW_FRAMES = "raw_frames"
    }
}
