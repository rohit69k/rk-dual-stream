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
import com.serenegiant.usb.USBMonitor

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

    private var usbMonitor: USBMonitor? = null
    private var uvcCamera: Any? = null
    private var currentCtrlBlock: USBMonitor.UsbControlBlock? = null

    private val actionUsbPermission = "com.rk.dualstream.USB_PERMISSION"

    private val deviceConnectListener = object : USBMonitor.OnDeviceConnectListener {
        override fun onAttach(device: UsbDevice?) {
            if (device != null && isLikelyUvc(device)) {
                currentDevice = device
                runOnUiThread {
                    tvStatus.text = "PiBOX attached: ${device.deviceName}"
                }
                usbMonitor?.requestPermission(device)
            }
        }

        override fun onDeviceOpen(
            device: UsbDevice?,
            ctrlBlock: USBMonitor.UsbControlBlock?,
            createNew: Boolean
        ) {
            if (ctrlBlock == null) return
            releaseCamera()
            currentCtrlBlock = ctrlBlock
            currentDevice = device
            isUsbReady = true

            runOnUiThread {
                tvStatus.text = "Opening PiBOX UVC..."
                refreshGoLiveButton()
            }

            try {
                val camera = createUvcCameraSafe()
                callMethod0(camera, "open")
                callMethod1(camera, "open", ctrlBlock)
                configurePreviewSizeSafe(camera)
                uvcCamera = camera
                if (surfaceReady) {
                    attachPreviewSurface(surfacePreview.holder.surface)
                }
            } catch (e: Throwable) {
                runOnUiThread {
                    tvStatus.text = "UVC open failed: ${e.message}"
                }
            }
        }

        override fun onCancel(device: UsbDevice?) {
            runOnUiThread {
                isUsbReady = false
                tvStatus.text = "USB permission cancelled"
                refreshGoLiveButton()
            }
        }

        override fun onDetach(device: UsbDevice?) {
            releaseCamera()
            runOnUiThread {
                currentDevice = null
                isUsbReady = false
                stopLiveUi()
                tvStatus.text = "waiting for PiBOX UVC"
                refreshGoLiveButton()
            }
        }

        override fun onDeviceClose(
            device: UsbDevice?,
            ctrlBlock: USBMonitor.UsbControlBlock?
        ) {
            releaseCamera()
            runOnUiThread {
                isUsbReady = false
                tvStatus.text = "PiBOX disconnected"
                refreshGoLiveButton()
            }
        }
    }

    private val surfaceCallback = object : SurfaceHolder.Callback {
        override fun surfaceCreated(holder: SurfaceHolder) {
            surfaceReady = true
            attachPreviewSurface(holder.surface)
        }

        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            surfaceReady = true
            attachPreviewSurface(holder.surface)
        }

        override fun surfaceDestroyed(holder: SurfaceHolder) {
            surfaceReady = false
            stopCameraPreviewOnly()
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
                    releaseCamera()
                    currentDevice = null
                    isUsbReady = false
                    permissionDialogOpen = false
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
                        usbMonitor?.requestPermission(device)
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

            usbMonitor = USBMonitor(this, deviceConnectListener)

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
                    tvStatus.text = "Streaming started"
                    Toast.makeText(this, "Endpoint sent to service.", Toast.LENGTH_SHORT).show()
                } else {
                    val intent = Intent(this, StreamService::class.java).apply {
                        action = StreamService.ACTION_STOP_STREAM
                    }
                    startService(intent)

                    stopLiveUi()
                    tvStatus.text = if (isUsbReady && currentDevice != null) {
                        "PiBOX UVC live: ${currentDevice?.deviceName}"
                    } else {
                        "waiting for PiBOX UVC"
                    }
                }
                refreshGoLiveButton()
            }

            registerUsbReceiverSafe()
            usbMonitor?.register()
            scanAndRequestUsb(allowPrompt = true)
            refreshGoLiveButton()
        } catch (e: Exception) {
            Toast.makeText(this, "Init error: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    override fun onStart() {
        super.onStart()
        usbMonitor?.register()
    }

    override fun onStop() {
        stopCameraPreviewOnly()
        usbMonitor?.unregister()
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        if (::usbManager.isInitialized) {
            scanAndRequestUsb(allowPrompt = false)
        }
        if (surfaceReady) {
            attachPreviewSurface(surfacePreview.holder.surface)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) {
            scanAndRequestUsb(allowPrompt = true)
        }
    }

    override fun onDestroy() {
        releaseCamera()
        usbMonitor?.destroy()
        usbMonitor = null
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

    private fun createUvcCameraSafe(): Any {
        val clazz = Class.forName("com.serenegiant.usb.UVCCamera")
        val noArgCtor = clazz.declaredConstructors.firstOrNull { it.parameterCount == 0 }
        if (noArgCtor != null) {
            noArgCtor.isAccessible = true
            return noArgCtor.newInstance()
        }
        val anyCtor = clazz.declaredConstructors.firstOrNull()
            ?: throw IllegalStateException("No UVCCamera constructor found")
        anyCtor.isAccessible = true
        val args = arrayOfNulls<Any>(anyCtor.parameterTypes.size)
        return anyCtor.newInstance(*args)
    }

    private fun callMethod0(target: Any, methodName: String) {
        val m = target.javaClass.methods.firstOrNull {
            it.name == methodName && it.parameterCount == 0
        } ?: return
        m.invoke(target)
    }

    private fun callMethod1(target: Any, methodName: String, arg: Any) {
        val m = target.javaClass.methods.firstOrNull {
            it.name == methodName && it.parameterCount == 1
        } ?: return
        m.invoke(target, arg)
    }

    private fun callMethod2(target: Any, methodName: String, a: Int, b: Int) {
        val m = target.javaClass.methods.firstOrNull {
            it.name == methodName && it.parameterCount == 2
        } ?: return
        m.invoke(target, a, b)
    }

    private fun callMethod3(target: Any, methodName: String, a: Int, b: Int, c: Int) {
        val m = target.javaClass.methods.firstOrNull {
            it.name == methodName && it.parameterCount == 3
        } ?: return
        m.invoke(target, a, b, c)
    }

    private fun configurePreviewSizeSafe(camera: Any) {
        val presets = listOf(
            Triple(1280, 720, 1),
            Triple(640, 480, 1),
            Triple(1280, 720, 0),
            Triple(640, 480, 0)
        )
        for ((w, h, mode) in presets) {
            try {
                callMethod3(camera, "setPreviewSize", w, h, mode)
                return
            } catch (_: Throwable) {
            }
        }
        try {
            callMethod2(camera, "setPreviewSize", 640, 480)
        } catch (_: Throwable) {
        }
    }

    private fun attachPreviewSurface(surface: Surface) {
        val cam = uvcCamera ?: return
        if (!surface.isValid) return
        try {
            callMethod1(cam, "setPreviewDisplay", surface)
            callMethod0(cam, "startPreview")
            runOnUiThread {
                tvStatus.text = "PiBOX UVC live: ${currentDevice?.deviceName ?: "connected"}"
            }
        } catch (e: Throwable) {
            runOnUiThread {
                tvStatus.text = "Preview start failed: ${e.message}"
            }
        }
    }

    private fun stopCameraPreviewOnly() {
        val cam = uvcCamera ?: return
        try {
            callMethod0(cam, "stopPreview")
        } catch (_: Throwable) {
        }
    }

    private fun releaseCamera() {
        val cam = uvcCamera
        if (cam != null) {
            try {
                callMethod0(cam, "stopPreview")
            } catch (_: Throwable) {
            }
            try {
                callMethod0(cam, "destroy")
            } catch (_: Throwable) {
            }
        }
        uvcCamera = null
        try {
            currentCtrlBlock?.close()
        } catch (_: Throwable) {
        }
        currentCtrlBlock = null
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
            usbMonitor?.requestPermission(uvcDevice)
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
