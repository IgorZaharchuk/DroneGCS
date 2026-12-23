package ru.dronegcs

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import android.widget.Toast
import java.util.concurrent.Executors
import ru.dronegcs.testlab.TestLabArchiveExporter
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

private const val USB_VIDEO_CLASS = 0x0E
private const val USB_VIDEO_STREAMING_SUBCLASS = 0x02

private fun UsbDevice.hasUvcStreamingInterface(): Boolean =
    (0 until interfaceCount).any { index ->
        val usbInterface = getInterface(index)
        usbInterface.interfaceClass == USB_VIDEO_CLASS &&
            usbInterface.interfaceSubclass == USB_VIDEO_STREAMING_SUBCLASS
    }

class MainActivity : ComponentActivity() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var usbReceiverRegistered = false
    private val usbDevices = androidx.compose.runtime.mutableStateOf<List<UsbDevice>>(emptyList())
    private val fileLoggingEnabled = androidx.compose.runtime.mutableStateOf(false)
    private val visDroneModelImported = androidx.compose.runtime.mutableStateOf(false)
    private val fp32ReferenceImported = androidx.compose.runtime.mutableStateOf(false)
    private val archiveExporting = androidx.compose.runtime.mutableStateOf(false)
    private val archiveExecutor = Executors.newSingleThreadExecutor()

    private val modelImportLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            try {
                val model = VisDroneModelStore.importModel(this, uri)
                visDroneModelImported.value = VisDroneModelStore.hasW8a8Model(this)
                fp32ReferenceImported.value = VisDroneModelStore.hasFp32Reference(this)
                val profile = VisDroneModelStore.profile(model)
                AppFileLogger.log(this, "visdrone_model_import", "profile=$profile; sha256=${VisDroneModelStore.sha256(model)}; bytes=${model.length()}; source=home")
                val message = if (profile == "W8A8") {
                    "VisDrone W8A8 проверена и готова к HTP-тестам"
                } else {
                    "FP32 reference сохранена отдельно; для live AI нужен W8A8 package"
                }
                Toast.makeText(this, message, Toast.LENGTH_LONG).show()
            } catch (error: Throwable) {
                AppFileLogger.log(this, "visdrone_model_import_failed", error.message ?: error.javaClass.simpleName, "ERROR")
                Toast.makeText(this, "Импорт модели отклонён: ${error.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private val videoFileLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            AppFileLogger.log(this, "video_file_selected", "uri_scheme=${uri.scheme}; source=${uri.lastPathSegment}")
            startActivity(Intent(this, CameraAiTestActivity::class.java).setData(uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        }
    }
    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            AppFileLogger.log(context, "usb_broadcast", "action=${intent.action}")
            // Android may update deviceList slightly after delivering the USB broadcast.
            refreshUsbDevices()
            mainHandler.postDelayed({ refreshUsbDevices() }, 350)
            mainHandler.postDelayed({ refreshUsbDevices() }, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        fileLoggingEnabled.value = AppFileLogger.isEnabled(this)
        visDroneModelImported.value = VisDroneModelStore.hasW8a8Model(this)
        fp32ReferenceImported.value = VisDroneModelStore.hasFp32Reference(this)
        AppFileLogger.log(this, "app_created", "version=0.1.0; device=${Build.MODEL}")
        // A bundled model is installed off the UI thread and validated through
        // the same transactional importer used by the manual ZIP picker.
        Thread({
            try {
                val installed = VisDroneModelStore.installBundledW8a8(this)
                if (installed != null) {
                    AppFileLogger.log(
                        this,
                        "visdrone_model_bundled_install",
                        "profile=W8A8; sha256=${VisDroneModelStore.sha256(installed)}; bytes=${installed.length()}",
                    )
                }
                mainHandler.post {
                    visDroneModelImported.value = VisDroneModelStore.hasW8a8Model(this)
                    fp32ReferenceImported.value = VisDroneModelStore.hasFp32Reference(this)
                }
            } catch (error: Throwable) {
                AppFileLogger.log(
                    this,
                    "visdrone_model_bundled_install_failed",
                    error.message ?: error.javaClass.simpleName,
                    "ERROR",
                )
            }
        }, "visdrone-model-install").start()
        refreshUsbDevices()
        setContent {
            MaterialTheme {
                UsbDiagnosticsScreen(
                    devices = usbDevices.value,
                    fileLoggingEnabled = fileLoggingEnabled.value,
                    visDroneModelImported = visDroneModelImported.value,
                    fp32ReferenceImported = fp32ReferenceImported.value,
                    archiveExporting = archiveExporting.value,
                    onImportVisDroneModel = { modelImportLauncher.launch(arrayOf("application/zip", "application/octet-stream", "application/x-tflite", "*/*")) },
                    onFileLoggingChanged = { enabled ->
                        AppFileLogger.setEnabled(this, enabled)
                        fileLoggingEnabled.value = enabled
                    },
                    onRefresh = ::refreshUsbDevices,
                    onExportLogs = ::exportDiagnosticZip,
                    onOpenVideoFile = { videoFileLauncher.launch(arrayOf("video/*")) },
                    onOpenPhoneCamera = {
                        AppFileLogger.log(this, "diagnostic_activity_open", "activity=phone_camera_ai")
                        startActivity(Intent(this, CameraAiTestActivity::class.java))
                    },
                    onOpenCamera = {
                        AppFileLogger.log(this, "diagnostic_activity_open", "activity=usb_uvc_camera")
                        startActivity(Intent(this, CameraAiTestActivity::class.java).putExtra(UvcCaptureHostActivity.EXTRA_SOURCE_USB, true))
                    }
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        AppFileLogger.log(this, "app_lifecycle", "state=started")
        if (!usbReceiverRegistered) {
            val filter = IntentFilter().apply {
                addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
                addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            }
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(usbReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                registerReceiver(usbReceiver, filter)
            }
            usbReceiverRegistered = true
        }
        refreshUsbDevices()
    }

    override fun onResume() {
        super.onResume()
        visDroneModelImported.value = VisDroneModelStore.hasW8a8Model(this)
        fp32ReferenceImported.value = VisDroneModelStore.hasFp32Reference(this)
        refreshUsbDevices()
    }

    override fun onStop() {
        AppFileLogger.log(this, "app_lifecycle", "state=stopped")
        if (usbReceiverRegistered) {
            unregisterReceiver(usbReceiver)
            usbReceiverRegistered = false
        }
        super.onStop()
    }

    private fun exportDiagnosticZip() {
        if (archiveExporting.value) return
        archiveExporting.value = true
        AppFileLogger.log(this, "diagnostic_archive_requested", "source=home")
        archiveExecutor.execute {
            try {
                val uri = TestLabArchiveExporter.exportHomeSnapshot(this)
                mainHandler.post {
                    archiveExporting.value = false
                    Toast.makeText(this, "Диагностический ZIP сохранён в Downloads/DroneGCS", Toast.LENGTH_LONG).show()
                    AppFileLogger.log(this, "diagnostic_archive_saved", "source=home; uri=$uri")
                }
            } catch (error: Throwable) {
                mainHandler.post {
                    archiveExporting.value = false
                    Toast.makeText(this, "Не удалось создать ZIP: ${error.message}", Toast.LENGTH_LONG).show()
                    AppFileLogger.log(this, "diagnostic_archive_failed", error.message ?: error.javaClass.simpleName, "ERROR")
                }
            }
        }
    }

    private fun refreshUsbDevices() {
        usbDevices.value = readUsbDevices(this)
        AppFileLogger.log(this, "usb_devices_snapshot", "count=${usbDevices.value.size}; devices=${usbDevices.value.joinToString { "%04X:%04X".format(it.vendorId, it.productId) }}")
    }
}

@Composable
private fun UsbDiagnosticsScreen(
    devices: List<UsbDevice>,
    fileLoggingEnabled: Boolean,
    visDroneModelImported: Boolean,
    fp32ReferenceImported: Boolean,
    archiveExporting: Boolean,
    onImportVisDroneModel: () -> Unit,
    onFileLoggingChanged: (Boolean) -> Unit,
    onRefresh: () -> Unit,
    onExportLogs: () -> Unit,
    onOpenVideoFile: () -> Unit,
    onOpenPhoneCamera: () -> Unit,
    onOpenCamera: () -> Unit
) {
    val context = LocalContext.current
    val usbHostSupported = context.packageManager.hasSystemFeature("android.hardware.usb.host")

    Surface(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text("DroneGCS", style = MaterialTheme.typography.headlineMedium)
            Text("USB / UVC diagnostics", style = MaterialTheme.typography.titleMedium)
            Text("USB Host: ${if (usbHostSupported) "supported" else "not reported"}")

            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Save diagnostic log")
                            Text("Download/DroneGCS", style = MaterialTheme.typography.bodySmall)
                        }
                        Switch(checked = fileLoggingEnabled, onCheckedChange = onFileLoggingChanged)
                    }
                    Text(
                        if (fileLoggingEnabled) "Recording app, USB/UVC and AI diagnostic events" else "Logging is off",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }

            Button(onClick = onRefresh) {
                Text("Refresh USB devices")
            }

            Button(onClick = onExportLogs, enabled = !archiveExporting) {
                Text(if (archiveExporting) "Создание диагностического ZIP…" else "Скопировать логи в ZIP")
            }

            Button(onClick = onImportVisDroneModel) {
                Text(if (visDroneModelImported) "W8A8 model imported — replace" else "Import W8A8 package / FP32 reference")
            }
            Text(
                when {
                    visDroneModelImported -> "Verified 1024 W8A8 model is active for HTP inference."
                    fp32ReferenceImported -> "FP32 reference is stored separately. Live AI requires a W8A8 .zip package; no FP32 fallback is used."
                    else -> "Import the calibrated W8A8 .zip package before starting live AI. A FP32 .tflite is reference-only."
                },
                style = MaterialTheme.typography.bodySmall,
            )

            Button(onClick = onOpenVideoFile) {
                Text("Open video file · AI pipeline")
            }

            Button(onClick = onOpenPhoneCamera) {
                Text("Open phone camera AI test")
            }

            Button(
                onClick = onOpenCamera,
                enabled = devices.any { it.hasUvcStreamingInterface() }
            ) {
                Text("Open UVC camera test")
            }

            // The shared Production home screen exposes the lab-only diagnostics entry
            // only in the separate Test Lab applicationId.
            if (context.packageName == "ru.dronegcs.testlab") {
                Button(onClick = {
                    context.startActivity(
                        Intent().setClassName(context, "ru.dronegcs.testlab.TestLabActivity")
                    )
                }) {
                    Text("Open Test Lab diagnostics and tests")
                }
            }

            if (devices.isEmpty()) {
                Text("No USB devices detected.")
            } else {
                Text("Connected devices: ${devices.size}")
                LazyColumn(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(devices, key = { it.deviceName }) { device ->
                        UsbDeviceCard(device)
                    }
                }
            }
        }
    }
}

@Composable
private fun UsbDeviceCard(device: UsbDevice) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(device.deviceName, style = MaterialTheme.typography.titleSmall)
            Text("VID: %04X  PID: %04X".format(device.vendorId, device.productId))
            Text("Interfaces: ${device.interfaceCount}")
            (0 until device.interfaceCount).forEach { index ->
                val usbInterface = device.getInterface(index)
                Text(
                    "Interface $index: class=%02X subclass=%02X protocol=%02X".format(
                        usbInterface.interfaceClass,
                        usbInterface.interfaceSubclass,
                        usbInterface.interfaceProtocol
                    ),
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }
    }
}

private fun readUsbDevices(context: Context): List<UsbDevice> {
    val usbManager = context.getSystemService(Context.USB_SERVICE) as UsbManager
    return usbManager.deviceList.values.sortedWith(
        compareBy<UsbDevice>({ it.vendorId }, { it.productId }, { it.deviceName })
    )
}
