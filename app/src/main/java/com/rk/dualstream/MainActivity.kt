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
import android.text.Editable
import android.text.TextWatcher
import android.view.SurfaceView
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.pedro.common.ConnectChecker
import com.pedro.library.generic.RtmpOnly

class MainActivity : AppCompatActivity(), ConnectChecker {

    private lateinit var surfacePreview: SurfaceView
    private lateinit var tvStatus: TextView
    private lateinit var btnStartService: Button
    private lateinit var etRtmpUrl: EditText
    private lateinit var etStreamKey: EditText
    private lateinit var btnGoLive: Button
    private lateinit var usbManager: UsbManager

    private var rtmpOnly: RtmpOnly? = null
    private var usbReceiverRegistered = false
    private var isUsbReady = false
    private var isStreaming = false
    private var currentDevice: UsbDevice? = null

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
                    currentDevice = null
                    isUsbReady = false
                    stopStreamSafe()
                    tvStatus.text = "waiting for PiBOX UVC"
                    refreshGoLiveButton()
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
                        currentDevice = device
                        isUsbReady = true
                        tvStatus.text = "PiBOX UVC ready: ${device.deviceName}"
                    } else {
                        currentDevice = null
                        isUsbReady = false
                        tvStatus.text = "USB permission denied"
                    }
                    refreshGoLiveButton()
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            setContentView(R.layout.activity_main)
            surfacePreview = findViewById(R.id.surfacePreview)
            tvStatus = findViewById(R.id.tvStatus)
            btnStartService = findViewById(R.id.btnStartService)
            etRtmpUrl = findViewById(R.id.etRtmpUrl)
            etStreamKey = findViewById(R.id.etStreamKey)
            btnGoLive = findViewById(R.id.btnGoLive)
            usbManager = getSystemService(Context.USB_SERVICE) as UsbManager

            rtmpOnly = RtmpOnly(this)

            btnStartService.setOnClickListener {
                requestNeededPermissionsAndStart()
            }

            val watcher = object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    refreshGoLiveButton()
                }
                override fun afterTextChanged(s: Editable?) {}
            }
            etRtmpUrl.addTextChangedListener(watcher)
            etStreamKey.addTextChangedListener(watcher)

            btnGoLive.setOnClickListener {
                if (!isStreaming) {
                    startSingleRtmpStream()
                } else {
                    stopStreamSafe()
                }
            }

            registerUsbReceiverSafe()
            scanAndRequestUsb()
            refreshGoLiveButton()
        } catch (e: Exception) {
            Toast.makeText(this, "Init error: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun startSingleRtmpStream() {
        val baseUrl = etRtmpUrl.text.toString().trim().trimEnd('/')
        val key = etStreamKey.text.toString().trim()
        if (baseUrl.isEmpty() || key.isEmpty()) return

        val endpoint = "$baseUrl/$key"
        try {
            val encoder = rtmpOnly ?: return
            val audioReady = encoder.prepareAudio()
            val videoReady = encoder.prepareVideo(1280, 720, 30, 2500 * 1024, 0, 2)
            if (!audioReady || !videoReady) {
                tvStatus.text = "Encoder prepare failed"
                return
            }
            isStreaming = true
            btnGoLive.text = "STOP STREAM"
            tvStatus.text = "Connecting RTMP..."
            encoder.startStream(endpoint)
            refreshGoLiveButton()
        } catch (e: Exception) {
            stopLiveUi()
            tvStatus.text = "RTMP error: ${e.message}"
            refreshGoLiveButton()
        }
    }

    private fun stopStreamSafe() {
        try {
            if (rtmpOnly?.isStreaming == true) {
                rtmpOnly?.stopStream()
            }
        } catch (_: Exception) {
        }
        stopLiveUi()
        tvStatus.text = if (isUsbReady && currentDevice != null) {
            "PiBOX UVC ready: ${currentDevice?.deviceName}"
        } else {
            "waiting for PiBOX UVC"
        }
        refreshGoLiveButton()
    }

    override fun onConnectionStarted(url: String) {
        runOnUiThread { tvStatus.text = "Connecting..." }
    }

    override fun onConnectionSuccess() {
        runOnUiThread {
            tvStatus.text = "LIVE (Single RTMP connected)"
            Toast.makeText(this, "RTMP Connected", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onConnectionFailed(reason: String) {
        runOnUiThread {
            stopLiveUi()
            tvStatus.text = "RTMP failed: $reason"
            refreshGoLiveButton()
        }
    }

    override fun onNewBitrate(bitrate: Long) {}

    override fun onDisconnect() {
        runOnUiThread {
            stopLiveUi()
            tvStatus.text = if (isUsbReady && currentDevice != null) {
                "PiBOX UVC ready: ${currentDevice?.deviceName}"
            } else {
                "Disconnected"
            }
            refreshGoLiveButton()
        }
    }

    override fun onAuthError() {
        runOnUiThread {
            stopLiveUi()
            tvStatus.text = "RTMP auth error"
            refreshGoLiveButton()
        }
    }

    override fun onAuthSuccess() {
        runOnUiThread { tvStatus.text = "RTMP auth OK" }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) {
            scanAndRequestUsb()
        }
    }

    override fun onDestroy() {
        stopStreamSafe()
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
            currentDevice = null
            isUsbReady = false
            tvStatus.text = "waiting for PiBOX UVC"
            refreshGoLiveButton()
            return
        }
        if (usbManager.hasPermission(uvcDevice)) {
            currentDevice = uvcDevice
            isUsbReady = true
            tvStatus.text = "PiBOX UVC ready: ${uvcDevice.deviceName}"
            refreshGoLiveButton()
        } else {
            currentDevice = null
            isUsbReady = false
            tvStatus.text = "Requesting USB permission..."
            refreshGoLiveButton()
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
        tvStatus.text = if (isUsbReady && currentDevice != null) {
            "PiBOX UVC ready: ${currentDevice?.deviceName}"
        } else {
            "Service Started"
        }
        scanAndRequestUsb()
    }

    private fun refreshGoLiveButton() {
        val hasUrl = etRtmpUrl.text.toString().trim().isNotEmpty()
        val hasKey = etStreamKey.text.toString().trim().isNotEmpty()
        btnGoLive.isEnabled = isStreaming || (isUsbReady && hasUrl && hasKey)
    }

    private fun stopLiveUi() {
        isStreaming = false
        btnGoLive.text = "GO LIVE (SINGLE STREAM)"
    }
}
