package com.rk.dualstream

import android.Manifest
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private lateinit var tvStatus: TextView
    private lateinit var usbManager: UsbManager
    private var usbReceiverRegistered = false

    private val actionUsbPermission = "com.rk.dualstream.USB_PERMISSION"

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val denied = grants.filterValues { !it }.keys
        if (denied.isEmpty()) {
            startStreamServiceSafe()
        } else {
            tvStatus.text = "Permissions needed: ${denied.joinToString()}"
        }
    }

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> scanAndRequestUsb()
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    tvStatus.text = "waiting for PiBOX UVC"
                }
                actionUsbPermission -> {
                    val device: UsbDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                    }
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    if (granted && device != null) {
                        tvStatus.text = "PiBOX UVC ready: ${device.productName ?: device.deviceName}"
                    } else {
                        tvStatus.text = "USB permission denied"
                    }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            setContentView(R.layout.activity_main)
            tvStatus = findViewById(R.id.tvStatus)
            val btnStart = findViewById<Button>(R.id.btnStartService)
            usbManager = getSystemService(Context.USB_SERVICE) as UsbManager

            btnStart.setOnClickListener {
                requestNeededPermissionsAndStart()
            }

            registerUsbReceiverSafe()
            scanAndRequestUsb()
        } catch (e: Exception) {
            Toast.makeText(this, "Init error: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) {
            scanAndRequestUsb()
        }
    }

    override fun onDestroy() {
        if (usbReceiverRegistered) {
            try {
                unregisterReceiver(usbReceiver)
            } catch (_: Exception) {
            }
            usbReceiverRegistered = false
        }
        super.onDestroy()
    }

    private fun registerUsbReceiverSafe() {
        if (usbReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            addAction(actionUsbPermission)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(usbReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(usbReceiver, filter)
        }
        usbReceiverRegistered = true
    }

    private fun scanAndRequestUsb() {
        val devices = usbManager.deviceList.values
        val uvcDevice = devices.firstOrNull { isLikelyUvc(it) } ?: devices.firstOrNull()
        if (uvcDevice == null) {
            tvStatus.text = "waiting for PiBOX UVC"
            return
        }
        if (usbManager.hasPermission(uvcDevice)) {
            tvStatus.text = "PiBOX UVC ready: ${uvcDevice.productName ?: uvcDevice.deviceName}"
        } else {
            tvStatus.text = "Requesting USB permission..."
            val permIntent = Intent(actionUsbPermission).setPackage(packageName)
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                PendingIntent.FLAG_IMMUTABLE
            } else {
                0
            }
            val pi = PendingIntent.getBroadcast(this, 0, permIntent, flags)
            usbManager.requestPermission(uvcDevice, pi)
        }
    }

    private fun isLikelyUvc(device: UsbDevice): Boolean {
        if (device.deviceClass == 239 || device.deviceClass == 14) return true
        for (i in 0 until device.interfaceCount) {
            val cls = device.getInterface(i).interfaceClass
            if (cls == 14 || cls == 1) return true
        }
        return false
    }

    private fun requestNeededPermissionsAndStart() {
        val needed = mutableListOf(
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            startStreamServiceSafe()
        } else {
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    private fun startStreamServiceSafe() {
        val intent = Intent(this, StreamService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
        tvStatus.text = "Service Started"
        scanAndRequestUsb()
    }
}
