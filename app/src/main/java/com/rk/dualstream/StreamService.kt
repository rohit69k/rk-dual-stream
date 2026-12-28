package com.rk.dualstream

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat

class StreamService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var isStreaming = false
    private var activeEndpoint: String? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            startForeground(NOTIFICATION_ID, buildNotification("Service active (waiting for PiBOX UVC)"))
        } catch (_: Exception) {
            stopSelf()
            return START_NOT_STICKY
        }
        acquireLocksSafe()

        when (intent?.action) {
            ACTION_START_STREAM -> {
                val url = intent.getStringExtra(EXTRA_RTMP_URL).orEmpty().trim().trimEnd('/')
                val key = intent.getStringExtra(EXTRA_STREAM_KEY).orEmpty().trim()
                if (url.isNotEmpty() && key.isNotEmpty()) {
                    activeEndpoint = "$url/$key"
                    isStreaming = true
                    updateNotification("Stream armed (UVC decoder pending)")
                }
            }
            ACTION_STOP_STREAM -> {
                isStreaming = false
                activeEndpoint = null
                updateNotification("Service active (waiting for PiBOX UVC)")
            }
        }
        return START_STICKY
    }

    private fun acquireLocksSafe() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (wakeLock == null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "RkDualStream:CpuLock")
                wakeLock?.acquire(6 * 60 * 60 * 1000L)
            }
        } catch (_: Exception) {
        }

        try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            if (wifiLock == null) {
                @Suppress("DEPRECATION")
                wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "RkDualStream:WifiLock")
                wifiLock?.acquire()
            }
        } catch (_: Exception) {
        }
    }

    private fun buildNotification(text: String): Notification {
        val channelId = "rk_live_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                channelId,
                "RK Dual Stream",
                NotificationManager.IMPORTANCE_LOW
            )
            val nm = getSystemService(NotificationManager::class.java)
            nm?.createNotificationChannel(ch)
        }
        return NotificationCompat.Builder(this, channelId)
            .setContentTitle(if (isStreaming) "RK Dual Stream Armed" else "RK Dual Stream Ready")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(text: String) {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIFICATION_ID, buildNotification(text))
        } catch (_: Exception) {
        }
    }

    override fun onDestroy() {
        isStreaming = false
        activeEndpoint = null
        try {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        } catch (_: Exception) {
        }
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val NOTIFICATION_ID = 1001
        const val ACTION_START_STREAM = "com.rk.dualstream.ACTION_START_STREAM"
        const val ACTION_STOP_STREAM = "com.rk.dualstream.ACTION_STOP_STREAM"
        const val EXTRA_RTMP_URL = "extra_rtmp_url"
        const val EXTRA_STREAM_KEY = "extra_stream_key"
    }
}
