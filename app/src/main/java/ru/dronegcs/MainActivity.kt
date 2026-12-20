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
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            // Android may update deviceList slightly after delivering the USB broadcast.
            refreshUsbDevices()
            mainHandler.postDelayed({ refreshUsbDevices() }, 350)
            mainHandler.postDelayed({ refreshUsbDevices() }, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        refreshUsbDevices()
        setContent {
            MaterialTheme {
                UsbDiagnosticsScreen(
                    devices = usbDevices.value,
                    onRefresh = ::refreshUsbDevices,
                    onOpenPhoneCamera = {
                        startActivity(Intent(this, CameraAiTestActivity::class.java))
                    },
                    onOpenCamera = {
                        startActivity(Intent(this, UvcCaptureActivity::class.java))
                    }
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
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
        refreshUsbDevices()
    }

    override fun onStop() {
        if (usbReceiverRegistered) {
            unregisterReceiver(usbReceiver)
            usbReceiverRegistered = false
        }
        super.onStop()
    }

    private fun refreshUsbDevices() {
        usbDevices.value = readUsbDevices(this)
    }
}

@Composable
private fun UsbDiagnosticsScreen(
    devices: List<UsbDevice>,
    onRefresh: () -> Unit,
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

            Button(onClick = onRefresh) {
                Text("Refresh USB devices")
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
