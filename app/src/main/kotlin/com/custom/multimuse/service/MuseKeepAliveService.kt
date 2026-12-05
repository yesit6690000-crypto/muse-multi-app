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
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import com.custom.multimuse.MainActivity
import com.custom.multimuse.bridge.MuseHardcoreBridge

/**
 * Foreground "background engine" v11 Ultra.
 *
 * Upgrades over v10:
 *  - Live dynamic telemetry in the ongoing notification (open WebSockets, active tasks, degraded/stalled warnings)
 *  - One-tap "Reconnect" action directly in the notification shade (heals zombie WebSockets without losing drafts)
 *  - "Stop" action cleanly persists keep_alive=false & notifies MainActivity so the UI stays in sync
 *  - Android 15 dataSync onTimeout() posts an explicit high-priority alert instead of silently dying
 *  - Timed WakeLock + WiFi low-latency lock with renewal loop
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
        const val NOTIF_TIMEOUT_ID = 1002
        const val ACTION_STOP = "com.custom.multimuse.STOP_ENGINE"
        const val ACTION_RECONNECT = "com.custom.multimuse.RECONNECT_ENGINE"
        const val ACTION_UPDATE_STATUS = "com.custom.multimuse.UPDATE_ENGINE_STATUS"
        const val EXTRA_STATUS_TEXT = "status_text"
        const val EXTRA_DEGRADED = "degraded"

        private const val WAKELOCK_TIMEOUT_MS = 10 * 60 * 1000L
        private const val RENEW_INTERVAL_MS = 9 * 60 * 1000L
        private const val MIN_UPDATE_INTERVAL_MS = 4_000L

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        var startedAtMs: Long = 0L
            private set

        @Volatile
        var liveStatusText: String = "Engine live • monitoring sockets & alerts"
            private set

        @Volatile
        var isDegraded: Boolean = false
            private set

        @Volatile
        private var lastNotifUpdateMs: Long = 0L

        @Volatile
        var onReconnectRequested: (() -> Unit)? = null

        @Volatile
        var onStoppedByUser: (() -> Unit)? = null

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

        /** Updates the ongoing foreground notification with live socket/task telemetry (rate-limited). */
        fun updateStatus(context: Context, statusText: String, degraded: Boolean = false, force: Boolean = false) {
            val changed = statusText != liveStatusText || degraded != isDegraded
            liveStatusText = statusText
            isDegraded = degraded
            if (!isRunning) return
            val now = SystemClock.elapsedRealtime()
            if (!force && !changed) return
            if (!force && now - lastNotifUpdateMs < MIN_UPDATE_INTERVAL_MS) return
            lastNotifUpdateMs = now
            runCatching {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
                nm.notify(NOTIF_ID, buildNotificationFor(context, statusText, degraded))
            }
        }

        internal fun buildNotificationFor(context: Context, statusText: String, degraded: Boolean): Notification {
            val label = runCatching {
                context.applicationInfo.loadLabel(context.packageManager).toString()
            }.getOrDefault("Muse")

            val openIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK
            }
            val pendingOpen = PendingIntent.getActivity(
                context, 0, openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val reconnectIntent = Intent(context, MuseKeepAliveService::class.java).apply {
                action = ACTION_RECONNECT
            }
            val pendingReconnect = PendingIntent.getService(
                context, 2, reconnectIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val stopIntent = Intent(context, MuseKeepAliveService::class.java).apply {
                action = ACTION_STOP
            }
            val pendingStop = PendingIntent.getService(
                context, 1, stopIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val title = if (degraded) "$label • Connection needs heal" else "$label active in background"

            return NotificationCompat.Builder(context, CHANNEL_ID)
                .setContentTitle(title)
                .setContentText(statusText)
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .setContentIntent(pendingOpen)
                .addAction(0, "Reconnect", pendingReconnect)
                .addAction(0, "Stop", pendingStop)
                .build()
        }
    }

    override fun onCreate() {
        super.onCreate()
        ensureChannel(this)
        isRunning = true
        startedAtMs = SystemClock.elapsedRealtime()
        acquireLocks()
        handler.postDelayed(renewRunnable, RENEW_INTERVAL_MS)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                persistKeepAliveOff()
                onStoppedByUser?.invoke()
                shutdown()
                return START_NOT_STICKY
            }
            ACTION_RECONNECT -> {
                val cb = onReconnectRequested
                if (cb != null) {
                    handler.post { runCatching { cb.invoke() } }
                } else {
                    runCatching {
                        val open = Intent(this, MainActivity::class.java).apply {
                            action = ACTION_RECONNECT
                            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        startActivity(open)
                    }
                }
                updateStatus(this, "Reconnecting & healing sockets…", degraded = false, force = true)
                return START_STICKY
            }
            ACTION_UPDATE_STATUS -> {
                val txt = intent.getStringExtra(EXTRA_STATUS_TEXT) ?: liveStatusText
                val deg = intent.getBooleanExtra(EXTRA_DEGRADED, false)
                updateStatus(this, txt, deg, force = true)
                return START_STICKY
            }
        }

        val notification = buildNotificationFor(this, liveStatusText, isDegraded)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(NOTIF_ID, notification)
            }
        } catch (_: Throwable) {
            shutdown()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    /** Android 15+: dataSync foreground services have a time budget; alert the user clearly when it expires. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        postTimeoutAlert()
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

    private fun persistKeepAliveOff() {
        runCatching {
            val prefsName = "mm_enterprise_prefs_" + packageName.replace(".", "_")
            getSharedPreferences(prefsName, Context.MODE_PRIVATE)
                .edit()
                .putBoolean("keep_alive", false)
                .apply()
        }
    }

    private fun postTimeoutAlert() {
        runCatching {
            MuseHardcoreBridge.ensureChannels(this)
            val label = runCatching { applicationInfo.loadLabel(packageManager).toString() }.getOrDefault("Muse")
            val openIntent = Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK
            }
            val pending = PendingIntent.getActivity(
                this, 3, openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val alert = NotificationCompat.Builder(this, MuseHardcoreBridge.ALERT_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_dialog_alert)
                .setContentTitle("$label background limit reached")
                .setContentText("Android paused the background engine — tap to resume and reconnect Muse")
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(pending)
                .build()
            (getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)?.notify(NOTIF_TIMEOUT_ID, alert)
        }
    }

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
}
