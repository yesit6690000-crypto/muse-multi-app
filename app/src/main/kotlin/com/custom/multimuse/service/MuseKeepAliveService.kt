package com.custom.multimuse.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.custom.multimuse.MainActivity

/**
 * Foreground "background engine".
 *
 * Keeps the process, WebView sockets and generation tasks alive while the user is in another app.
 * Hardening over the original fix-pack:
 *  - every start is wrapped (Android 12+ ForegroundServiceStartNotAllowedException can no longer crash the app)
 *  - WakeLock uses a timeout + renewal loop instead of an unbounded acquire() (no stuck wakelock if the service dies)
 *  - Android 15 dataSync timeout handled through onTimeout()
 *  - a "Stop" action on the notification so the user can always turn it off
 *  - no blind restart in onTaskRemoved (WebViews die with the task, so a restarted service would keep nothing alive)
 */
class MuseKeepAliveService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private val handler = Handler(Looper.getMainLooper())

    private val renewRunnable = object : Runnable {
        override fun run() {
            acquireLocks()
            handler.postDelayed(this, RENEW_INTERVAL_MS)
        }
    }

    companion object {
        const val CHANNEL_ID = "muse_background_engine"
        const val NOTIF_ID = 1001
        const val ACTION_STOP = "com.custom.multimuse.STOP_ENGINE"

        private const val WAKELOCK_TIMEOUT_MS = 10 * 60 * 1000L
        private const val RENEW_INTERVAL_MS = 9 * 60 * 1000L

        @Volatile
        var isRunning: Boolean = false
            private set

        fun ensureChannel(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    "Muse Background Session Engine",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Keeps Muse WebSockets, background generation, and alerts active"
                    setShowBadge(false)
                }
                context.getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
            }
        }

        /** Returns false when Android refused to start the service (never throws). */
        fun start(context: Context): Boolean {
            return try {
                val intent = Intent(context, MuseKeepAliveService::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
                true
            } catch (_: Throwable) {
                false
            }
        }

        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, MuseKeepAliveService::class.java)) }
        }
    }

    override fun onCreate() {
        super.onCreate()
        ensureChannel(this)
        isRunning = true
        acquireLocks()
        handler.postDelayed(renewRunnable, RENEW_INTERVAL_MS)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            shutdown()
            return START_NOT_STICKY
        }

        val notification = buildServiceNotification()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(NOTIF_ID, notification)
            }
        } catch (_: Throwable) {
            // Foreground start refused by the OS: stop cleanly instead of crashing the process.
            shutdown()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    /** Android 15+: dataSync foreground services have a time budget; stop gracefully when it expires. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        shutdown()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        shutdown()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        isRunning = false
        handler.removeCallbacksAndMessages(null)
        releaseLocks()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun shutdown() {
        isRunning = false
        handler.removeCallbacksAndMessages(null)
        releaseLocks()
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        stopSelf()
    }

    private fun acquireLocks() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (wakeLock == null) {
                wakeLock = pm.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    "MuseMulti::BackgroundWebViewWakeLock"
                ).apply { setReferenceCounted(false) }
            }
            wakeLock?.acquire(WAKELOCK_TIMEOUT_MS)

            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            if (wm != null) {
                if (wifiLock == null) {
                    val lockMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                    } else {
                        @Suppress("DEPRECATION")
                        WifiManager.WIFI_MODE_FULL_HIGH_PERF
                    }
                    wifiLock = wm.createWifiLock(lockMode, "MuseMulti::BackgroundWifiLock").apply {
                        setReferenceCounted(false)
                    }
                }
                if (wifiLock?.isHeld != true) wifiLock?.acquire()
            }
        } catch (_: Throwable) {
            // Locks are best-effort: never let them take the app down.
        }
    }

    private fun releaseLocks() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Throwable) {
        }
        try {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        } catch (_: Throwable) {
        }
    }

    private fun buildServiceNotification(): Notification {
        val label = runCatching { applicationInfo.loadLabel(packageManager).toString() }.getOrDefault("Muse")

        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK
        }
        val pendingOpen = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, MuseKeepAliveService::class.java).apply { action = ACTION_STOP }
        val pendingStop = PendingIntent.getService(
            this, 1, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("$label active in background")
            .setContentText("WebSockets & push alerts running • Tap to return")
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(pendingOpen)
            .addAction(0, "Stop", pendingStop)
            .build()
    }
}
