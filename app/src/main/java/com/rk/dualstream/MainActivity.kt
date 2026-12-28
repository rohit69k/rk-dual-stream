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
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private lateinit var surfacePreview: SurfaceView
    private lateinit var tvStatus: TextView
    private lateinit var btnStartService: Button
    private lateinit var etRtmpUrl: EditText
    private lateinit var etStreamKey: EditText
    private lateinit var btnGoLive: Button
    private lateinit var usbManager: UsbManager

    private var usbReceiverRegistered = false
    private var isUsbReady = false
    private var isStreaming = false
    private var currentDevice: UsbDevice? = null
    private var permissionDialogOpen = false
    private var surfaceReady = false
    private var uvcClient: Any? = null

    private val actionUsbPermission = "com.rk.dualstream.USB_PERMISSION"

    private val surfaceCallback = object : SurfaceHolder.Callback {
        override fun surfaceCreated(holder: SurfaceHolder) {
            surfaceReady = true
            tryStartUvcPreview(holder.surface)
        }

        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            surfaceReady = true
            tryStartUvcPreview(holder.surface)
        }

        override fun surfaceDestroyed(holder: SurfaceHolder) {
            surfaceReady = false
            stopUvcPreviewSafe()
        }
    }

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
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> scanAndRequestUsb(allowPrompt = true)
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    currentDevice = null
                    isUsbReady = false
                    permissionDialogOpen = false
                    stopUvcPreviewSafe()
                    stopLiveUi()
                    tvStatus.text = "waiting for PiBOX UVC"
                    refreshGoLiveButton()
                }
                actionUsbPermission -> {
                    permissionDialogOpen = false
                    val device: UsbDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                    } ?: findUvcDevice()

                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    val hasPermNow = device != null && usbManager.hasPermission(device)

                    if (device != null && (granted || hasPermNow)) {
                        currentDevice = device
                        isUsbReady = true
                        tvStatus.text = "PiBOX UVC ready: ${device.deviceName}"
                        if (surfaceReady) {
                            tryStartUvcPreview(surfacePreview.holder.surface)
                        }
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

            surfacePreview.holder.addCallback(surfaceCallback)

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
                    val baseUrl = etRtmpUrl.text.toString().trim().trimEnd('/')
                    val key = etStreamKey.text.toString().trim()
                    if (baseUrl.isEmpty() || key.isEmpty()) return@setOnClickListener

                    val intent = Intent(this, StreamService::class.java).apply {
                        action = StreamService.ACTION_START_STREAM
                        putExtra(StreamService.EXTRA_RTMP_URL, baseUrl)
                        putExtra(StreamService.EXTRA_STREAM_KEY, key)
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        startForegroundService(intent)
                    } else {
                        startService(intent)
                    }

                    isStreaming = true
                    btnGoLive.text = "STOP STREAM"
                    tvStatus.text = "Target ready (UVC decoder pending)"
                    Toast.makeText(this, "Endpoint sent to service.", Toast.LENGTH_SHORT).show()
                } else {
                    val intent = Intent(this, StreamService::class.java).apply {
                        action = StreamService.ACTION_STOP_STREAM
                    }
                    startService(intent)

                    stopLiveUi()
                    tvStatus.text = if (isUsbReady && currentDevice != null) {
                        "PiBOX UVC ready: ${currentDevice?.deviceName}"
                    } else {
                        "waiting for PiBOX UVC"
                    }
                }
                refreshGoLiveButton()
            }

            registerUsbReceiverSafe()
            scanAndRequestUsb(allowPrompt = true)
            refreshGoLiveButton()
        } catch (e: Exception) {
            Toast.makeText(this, "Init error: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    override fun onResume() {
        super.onResume()
        if (::usbManager.isInitialized) {
            scanAndRequestUsb(allowPrompt = false)
        }
        if (isUsbReady && surfaceReady) {
            tryStartUvcPreview(surfacePreview.holder.surface)
        }
    }

    override fun onPause() {
        stopUvcPreviewSafe()
        super.onPause()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) {
            scanAndRequestUsb(allowPrompt = true)
        }
    }

    override fun onDestroy() {
        stopUvcPreviewSafe()
        surfacePreview.holder.removeCallback(surfaceCallback)
        if (usbReceiverRegistered) {
            try {
                unregisterReceiver(usbReceiver)
            } catch (_: Exception) {
            }
            usbReceiverRegistered = false
        }
        super.onDestroy()
    }

    private fun tryStartUvcPreview(surface: Surface) {
        val device = currentDevice ?: return
        if (!isUsbReady || !surface.isValid) return
        try {
            if (uvcClient == null) {
                val candidates = listOf(
                    "com.herohan.uvcapp.CameraClient",
                    "com.serenegiant.usb.UVCCamera"
                )
                for (name in candidates) {
                    try {
                        val clazz = Class.forName(name)
                        uvcClient = clazz.getDeclaredConstructor().newInstance()
                        break
                    } catch (_: Throwable) {
                    }
                }
            }
            val client = uvcClient ?: return
            for (methodName in listOf("setPreviewSurface", "setSurface", "startPreview")) {
                try {
                    val m = client.javaClass.methods.firstOrNull {
                        it.name == methodName && it.parameterCount == 1
                    }
                    m?.invoke(client, surface)
                } catch (_: Throwable) {
                }
            }
            tvStatus.text = "PiBOX UVC preview hook attached: ${device.deviceName}"
        } catch (_: Throwable) {
        }
    }

    private fun stopUvcPreviewSafe() {
        val client = uvcClient ?: return
        for (methodName in listOf("stopPreview", "close", "release")) {
            try {
                val m = client.javaClass.methods.firstOrNull {
                    it.name == methodName && it.parameterCount == 0
                }
                m?.invoke(client)
            } catch (_: Throwable) {
            }
        }
        uvcClient = null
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

    private fun findUvcDevice(): UsbDevice? {
        val devices = usbManager.deviceList.values
        return devices.firstOrNull { isLikelyUvc(it) } ?: devices.firstOrNull()
    }

    private fun scanAndRequestUsb(allowPrompt: Boolean) {
        val uvcDevice = findUvcDevice()
        if (uvcDevice == null) {
            currentDevice = null
            isUsbReady = false
            permissionDialogOpen = false
            tvStatus.text = "waiting for PiBOX UVC"
            refreshGoLiveButton()
            return
        }
        if (usbManager.hasPermission(uvcDevice)) {
            currentDevice = uvcDevice
            isUsbReady = true
            permissionDialogOpen = false
            tvStatus.text = "PiBOX UVC ready: ${uvcDevice.deviceName}"
            if (surfaceReady) {
                tryStartUvcPreview(surfacePreview.holder.surface)
            }
            refreshGoLiveButton()
        } else if (allowPrompt && !permissionDialogOpen) {
            currentDevice = null
            isUsbReady = false
            permissionDialogOpen = true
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
        scanAndRequestUsb(allowPrompt = true)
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
