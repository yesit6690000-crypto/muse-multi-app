package com.custom.multimuse.bridge

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Base64
import android.webkit.JavascriptInterface
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.FileProvider
import com.custom.multimuse.MainActivity
import com.custom.multimuse.web.MuseWebHardening
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * One bridge per account WebView, exposed to JS as `MuseBridge`.
 *
 * Security model (the original bundle exposed every method to every frame):
 *  - every JS-callable method requires the per-WebView secret NONCE (only injected into trusted origins)
 *  - the current main-frame host must be trusted (muse / meta hosts)
 *  - notification flood control, download-count cap, chunk-size cap
 *
 * Downloads are streamed straight to MediaStore (Android 10+) or public Downloads/Muse (Android 9-),
 * never held in memory, with progress notifications, partial-file cleanup and RFC 5987 (Unicode) file names.
 */
class MuseHardcoreBridge(
    private val context: Context,
    private val slot: Int,
    private val accountLabel: String,
    private val nonce: String,
    private val callbacks: Callbacks
) {

    interface Callbacks {
        fun isTrustedHost(host: String?): Boolean
        fun cookiesFor(url: String): String
        fun isUserLookingAtSlot(slot: Int): Boolean
        fun notificationsEnabled(): Boolean
        fun hasLegacyStoragePermission(): Boolean
        fun requestLegacyStoragePermission()
        fun onSignupBlocked(slot: Int)
        fun onDownloadSaved(name: String, mime: String, uri: String, size: Long)
        fun onHealthTelemetry(
            slot: Int,
            state: String,
            openWs: Int,
            activeTasks: Int,
            stuckSendSec: Int,
            fetchErrors: Int,
            detail: String
        )
    }

    private class DownloadSession(
        val id: String,
        val fileName: String,
        val mimeType: String,
        val out: OutputStream,
        val mediaUri: Uri?,
        val legacyFile: File?,
        val totalBytes: Long
    ) {
        @Volatile var written: Long = 0L
        val startedAt: Long = SystemClock.elapsedRealtime()
        @Volatile var lastProgressAt: Long = 0L
        val notifId: Int = 600_000 + (id.hashCode() and 0x0FFFFF)
    }

    private val activeDownloads = ConcurrentHashMap<String, DownloadSession>()
    private val lastNotifyAt = ConcurrentHashMap<String, Long>()
    @Volatile private var lastAnyNotifyAt = 0L
    @Volatile private var mainFrameUrl: String? = null
    @Volatile private var mainFrameHost: String? = null
    @Volatile private var closed = false

    companion object {
        const val ALERT_CHANNEL_ID = "muse_task_alerts"
        const val DOWNLOAD_CHANNEL_ID = "muse_downloads"
        const val PROGRESS_CHANNEL_ID = "muse_download_progress"
        const val EXTRA_OPEN_SLOT = "open_slot"
        const val ACTION_OPEN_SLOT = "com.custom.multimuse.OPEN_SLOT"

        private const val MAX_CHUNK_BASE64 = 4_000_000
        private const val MAX_PARALLEL_DOWNLOADS = 4
        private const val DEFAULT_UA =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8 Pro) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/133.0.0.0 Mobile Safari/537.36"

        private val mainHandler = Handler(Looper.getMainLooper())
        private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        // One shared client for all 40 accounts (the original created one client + thread pool per WebView).
        private val http: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(60, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.MINUTES)
                .writeTimeout(10, TimeUnit.MINUTES)
                .followRedirects(true)
                .followSslRedirects(true)
                .build()
        }

        fun ensureChannels(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val nm = context.getSystemService(NotificationManager::class.java) ?: return
                nm.createNotificationChannel(
                    NotificationChannel(ALERT_CHANNEL_ID, "Muse Task & Reply Alerts", NotificationManager.IMPORTANCE_HIGH).apply {
                        description = "Notifies when Muse completes a generation or task in background"
                        enableVibration(true)
                    }
                )
                nm.createNotificationChannel(
                    NotificationChannel(DOWNLOAD_CHANNEL_ID, "Muse File Downloads", NotificationManager.IMPORTANCE_DEFAULT).apply {
                        description = "Download completion status"
                    }
                )
                nm.createNotificationChannel(
                    NotificationChannel(PROGRESS_CHANNEL_ID, "Muse Download Progress", NotificationManager.IMPORTANCE_LOW).apply {
                        description = "Live progress of large downloads"
                        setShowBadge(false)
                    }
                )
            }
        }
    }

    init {
        ensureChannels(context)
    }

    // ---------------------------------------------------------------------------------------------
    // Native-side API (not exposed to JS)
    // ---------------------------------------------------------------------------------------------

    fun onMainFrameUrl(url: String?) {
        mainFrameUrl = url
        mainFrameHost = runCatching { Uri.parse(url).host?.lowercase() }.getOrNull()
    }

    fun shutdown() {
        closed = true
        activeDownloads.values.toList().forEach { abortSession(it, "Closed") }
        activeDownloads.clear()
    }

    private fun authorized(token: String?): Boolean =
        !closed && token != null && token == nonce && callbacks.isTrustedHost(mainFrameHost)

    private fun toast(message: String) {
        mainHandler.post {
            runCatching { Toast.makeText(context, message, Toast.LENGTH_SHORT).show() }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 1. NATIVE PUSH NOTIFICATIONS
    // ---------------------------------------------------------------------------------------------

    @JavascriptInterface
    fun showWebNotification(token: String?, title: String?, body: String?, tag: String?) {
        if (!authorized(token) || !callbacks.notificationsEnabled()) return
        if (callbacks.isUserLookingAtSlot(slot)) return

        val safeTag = (tag ?: "").take(80).ifBlank { "muse_$slot" }
        val now = SystemClock.elapsedRealtime()
        if (now - lastAnyNotifyAt < 800L) return
        val previous = lastNotifyAt[safeTag]
        if (previous != null && now - previous < 3_000L) return
        lastAnyNotifyAt = now
        if (lastNotifyAt.size > 64) lastNotifyAt.clear()
        lastNotifyAt[safeTag] = now

        try {
            val cleanTitle = (title ?: "").take(120).ifBlank { accountLabel }
            val cleanBody = (body ?: "").take(1000)
            val displayTitle = if (cleanTitle.contains(accountLabel, ignoreCase = true)) cleanTitle else "[$accountLabel] $cleanTitle"

            val openIntent = Intent(context, MainActivity::class.java).apply {
                action = ACTION_OPEN_SLOT
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK
                putExtra(EXTRA_OPEN_SLOT, slot)
            }
            val pending = PendingIntent.getActivity(
                context,
                slot * 100 + (safeTag.hashCode() and 0x7F),
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val notification = NotificationCompat.Builder(context, ALERT_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(displayTitle)
                .setContentText(cleanBody.ifBlank { "Task completed in $accountLabel" })
                .setStyle(NotificationCompat.BigTextStyle().bigText(cleanBody.ifBlank { "Task completed in $accountLabel" }))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                .setAutoCancel(true)
                .setContentIntent(pending)
                .build()

            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(slot * 10_000 + (safeTag.hashCode() and 0x0FFF), notification)
        } catch (_: Throwable) {
            // POST_NOTIFICATIONS denied or channel blocked: silently ignore.
        }
    }

    @JavascriptInterface
    fun onSignupBlocked(token: String?) {
        if (!authorized(token)) return
        callbacks.onSignupBlocked(slot)
    }

    @JavascriptInterface
    fun notifyError(token: String?, message: String?) {
        if (!authorized(token)) return
        toast((message ?: "Error").take(140))
    }

    @JavascriptInterface
    fun reportHealthState(
        token: String?,
        state: String?,
        openWs: Int,
        activeTasks: Int,
        stuckSendSec: Int,
        fetchErrors: Int,
        detail: String?
    ) {
        if (!authorized(token)) return
        callbacks.onHealthTelemetry(
            slot = slot,
            state = (state ?: "OK").take(32),
            openWs = openWs.coerceIn(0, 64),
            activeTasks = activeTasks.coerceIn(0, 32),
            stuckSendSec = stuckSendSec.coerceIn(0, 86400),
            fetchErrors = fetchErrors.coerceIn(0, 9999),
            detail = (detail ?: "").take(160)
        )
    }

    // ---------------------------------------------------------------------------------------------
    // 2. CHUNKED STREAMING BLOB DOWNLOADER (100 MB+ without OOM)
    // ---------------------------------------------------------------------------------------------

    @JavascriptInterface
    fun startChunkedDownload(token: String?, downloadId: String?, fileName: String?, mimeType: String?, totalBytes: Long): Boolean {
        if (!authorized(token) || downloadId.isNullOrBlank()) return false
        if (activeDownloads.size >= MAX_PARALLEL_DOWNLOADS) {
            toast("Too many downloads running — wait for one to finish")
            return false
        }
        return try {
            val session = createOutputTarget(downloadId, fileName.orEmpty(), mimeType.orEmpty(), totalBytes)
            activeDownloads[downloadId] = session
            toast("Downloading ${session.fileName}…")
            true
        } catch (e: Exception) {
            toast("Download init failed: ${e.message}")
            false
        }
    }

    @JavascriptInterface
    fun appendDownloadChunk(token: String?, downloadId: String?, base64Chunk: String?): Boolean {
        if (!authorized(token) || downloadId == null || base64Chunk == null) return false
        val session = activeDownloads[downloadId] ?: return false
        if (base64Chunk.length > MAX_CHUNK_BASE64) {
            abortSession(session, "Chunk too large")
            activeDownloads.remove(downloadId)
            return false
        }
        return try {
            val bytes = Base64.decode(base64Chunk, Base64.DEFAULT)
            session.out.write(bytes)
            session.written += bytes.size
            postProgress(session)
            true
        } catch (e: Exception) {
            activeDownloads.remove(downloadId)
            abortSession(session, friendlyError(e))
            false
        }
    }

    @JavascriptInterface
    fun finishChunkedDownload(token: String?, downloadId: String?): Boolean {
        if (!authorized(token) || downloadId == null) return false
        val session = activeDownloads.remove(downloadId) ?: return false
        return try {
            if (session.totalBytes > 0 && session.written != session.totalBytes) {
                abortSession(session, "Incomplete file (${session.written} of ${session.totalBytes} bytes) — please retry")
                return false
            }
            session.out.flush()
            session.out.close()
            finalizeOutputTarget(session)
            toast("Saved: ${session.fileName}")
            postDownloadCompleteNotification(session)
            recordSaved(session)
            true
        } catch (e: Exception) {
            abortSession(session, e.message ?: "Finalize failed")
            false
        }
    }

    @JavascriptInterface
    fun cancelChunkedDownload(token: String?, downloadId: String?, reason: String?) {
        if (!authorized(token) || downloadId == null) return
        val session = activeDownloads.remove(downloadId) ?: return
        abortSession(session, (reason ?: "cancelled").take(80))
    }

    // ---------------------------------------------------------------------------------------------
    // 3. OKHTTP DOWNLOADER FOR SIGNED HTTP(S) URLS (EPUB, PDF, ZIP ...)
    // ---------------------------------------------------------------------------------------------

    @JavascriptInterface
    fun downloadUrlNatively(token: String?, url: String?, userAgent: String?, contentDisposition: String?, mimeType: String?) {
        if (!authorized(token) || url.isNullOrBlank()) return
        if (!url.startsWith("https://", ignoreCase = true) && !url.startsWith("http://", ignoreCase = true)) return
        downloadUrl(url, userAgent.orEmpty(), contentDisposition.orEmpty(), mimeType.orEmpty(), null)
    }

    /**
     * Native entry point (also used by the WebView DownloadListener). Cookies come from the account's own
     * isolated profile, so HttpOnly session cookies work - something JS document.cookie can never supply.
     * [onFallback] runs on the main thread when the request fails before any byte was written.
     */
    fun downloadUrl(url: String, userAgent: String, contentDisposition: String, mimeType: String, onFallback: (() -> Unit)?) {
        if (closed) return
        ioScope.launch {
            var session: DownloadSession? = null
            var streamStarted = false
            try {
                val builder = Request.Builder()
                    .url(url)
                    .header("User-Agent", userAgent.ifBlank { DEFAULT_UA })

                val targetHost = runCatching { Uri.parse(url).host }.getOrNull()
                if (callbacks.isTrustedHost(targetHost)) {
                    builder.header("Referer", mainFrameUrl ?: "https://muse.ai/")
                }
                val cookies = callbacks.cookiesFor(url)
                if (cookies.isNotBlank()) builder.header("Cookie", cookies)

                executeWithRetry(builder.build()).use { response ->
                    if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
                    val body = response.body ?: throw IOException("Empty response body")
                    val disposition = response.header("Content-Disposition") ?: contentDisposition
                    val headerMime = response.header("Content-Type")?.substringBefore(';')?.trim().orEmpty()
                    val serverMime = headerMime.ifBlank { mimeType.ifBlank { "application/octet-stream" } }
                    val name = MuseWebHardening.resolveFileName(url, disposition, serverMime)
                    val effectiveMime =
                        if (serverMime == "application/octet-stream") MuseWebHardening.mimeFromName(name, serverMime) else serverMime

                    val s = createOutputTarget("http_${System.nanoTime()}", name, effectiveMime, body.contentLength())
                    session = s
                    streamStarted = true
                    activeDownloads[s.id] = s
                    toast("Downloading ${s.fileName}…")

                    body.byteStream().use { input ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            if (closed) throw IOException("Closed")
                            val read = input.read(buffer)
                            if (read == -1) break
                            s.out.write(buffer, 0, read)
                            s.written += read
                            postProgress(s)
                        }
                    }
                    if (body.contentLength() > 0 && s.written != body.contentLength()) {
                        throw IOException("Incomplete download (${s.written} of ${body.contentLength()} bytes)")
                    }
                    s.out.flush()
                    s.out.close()
                    activeDownloads.remove(s.id)
                    finalizeOutputTarget(s)
                    toast("Saved to Downloads/Muse: ${s.fileName}")
                    postDownloadCompleteNotification(s)
                    recordSaved(s)
                }
            } catch (e: Exception) {
                session?.let {
                    activeDownloads.remove(it.id)
                    abortSession(it, friendlyError(e))
                }
                if (!streamStarted && onFallback != null) {
                    mainHandler.post { runCatching { onFallback() } }
                } else if (session == null) {
                    toast("Download failed: ${friendlyError(e)}")
                }
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Storage helpers
    // ---------------------------------------------------------------------------------------------

    /** Human-readable reason instead of raw exception text. */
    private fun friendlyError(e: Throwable): String = when (e) {
        is java.net.UnknownHostException -> "No internet connection"
        is java.net.SocketTimeoutException -> "The server took too long to respond"
        is javax.net.ssl.SSLException -> "Secure connection failed"
        is java.net.ConnectException -> "Could not reach the server"
        else -> {
            val m = e.message.orEmpty()
            when {
                m.startsWith("HTTP 401") || m.startsWith("HTTP 403") ->
                    "$m — the link expired or needs a fresh sign-in; re-open it from Muse"
                m.startsWith("HTTP 404") || m.startsWith("HTTP 410") -> "$m — the file is no longer available"
                m.contains("ENOSPC", ignoreCase = true) || m.contains("No space left", ignoreCase = true) ->
                    "Not enough free storage on this phone"
                m.isBlank() -> e.javaClass.simpleName
                else -> m
            }
        }
    }

    /** Up to 3 attempts with back-off for network hiccups and 5xx answers; 4xx answers are returned immediately. */
    private suspend fun executeWithRetry(request: Request): okhttp3.Response {
        var attempt = 0
        var last: IOException? = null
        while (attempt < 3) {
            try {
                val response = http.newCall(request).execute()
                if (response.code in 500..599 && attempt < 2) {
                    response.close()
                    throw IOException("HTTP ${response.code}")
                }
                return response
            } catch (e: IOException) {
                last = e
                attempt++
                if (attempt < 3 && !closed) delay(700L * attempt)
            }
        }
        throw last ?: IOException("Network error")
    }

    private fun recordSaved(session: DownloadSession) {
        val uri: String = when {
            session.mediaUri != null -> session.mediaUri.toString()
            session.legacyFile != null -> runCatching {
                FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", session.legacyFile).toString()
            }.getOrNull().orEmpty()
            else -> ""
        }
        callbacks.onDownloadSaved(session.fileName, session.mimeType, uri, session.written)
    }

    private fun createOutputTarget(id: String, rawName: String, rawMime: String, totalBytes: Long): DownloadSession {
        if (totalBytes > 0) {
            val free = runCatching {
                android.os.StatFs(Environment.getExternalStorageDirectory().path).availableBytes
            }.getOrDefault(Long.MAX_VALUE)
            if (free < totalBytes + 32L * 1024L * 1024L) {
                val fmt = { b: Long -> android.text.format.Formatter.formatShortFileSize(context, b) }
                throw IllegalStateException("Not enough free storage (needs ${fmt(totalBytes)}, ${fmt(free)} free)")
            }
        }
        val safeMime = rawMime.substringBefore(';').trim().ifBlank { "application/octet-stream" }
        val safeName = MuseWebHardening.sanitizeFileName(rawName, safeMime)

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, safeName)
                put(MediaStore.Downloads.MIME_TYPE, safeMime)
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/Muse")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("MediaStore insert returned null")
            val out = resolver.openOutputStream(uri)
            if (out == null) {
                runCatching { resolver.delete(uri, null, null) }
                throw IllegalStateException("Failed to open MediaStore stream")
            }
            DownloadSession(id, safeName, safeMime, out, uri, null, totalBytes)
        } else {
            if (!callbacks.hasLegacyStoragePermission()) {
                callbacks.requestLegacyStoragePermission()
                throw IllegalStateException("Storage permission needed — allow it, then retry")
            }
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Muse")
            if (!dir.exists()) dir.mkdirs()
            var file = File(dir, safeName)
            if (file.exists()) {
                val stem = safeName.substringBeforeLast('.', safeName)
                val ext = safeName.substringAfterLast('.', "")
                var n = 1
                while (file.exists() && n < 500) {
                    file = File(dir, if (ext.isNotEmpty()) "$stem ($n).$ext" else "$stem ($n)")
                    n++
                }
            }
            DownloadSession(id, file.name, safeMime, FileOutputStream(file), null, file, totalBytes)
        }
    }

    private fun finalizeOutputTarget(session: DownloadSession) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && session.mediaUri != null) {
            val update = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
            context.contentResolver.update(session.mediaUri, update, null, null)
        } else if (session.legacyFile != null) {
            MediaScannerConnection.scanFile(
                context,
                arrayOf(session.legacyFile.absolutePath),
                arrayOf(session.mimeType),
                null
            )
        }
    }

    /** Closes the stream, deletes the half-written file, clears the progress notification and tells the user. */
    private fun abortSession(session: DownloadSession, reason: String) {
        runCatching { session.out.close() }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && session.mediaUri != null) {
                context.contentResolver.delete(session.mediaUri, null, null)
            } else {
                session.legacyFile?.delete()
            }
        } catch (_: Throwable) {
        }
        cancelNotification(session.notifId)
        toast("Download error: $reason")
    }

    private fun cancelNotification(id: Int) {
        runCatching {
            (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(id)
        }
    }

    private fun postProgress(session: DownloadSession) {
        val now = SystemClock.elapsedRealtime()
        // Tiny exports finish instantly: only show progress for downloads that take a while or are large.
        if (now - session.startedAt < 1_200L && session.totalBytes in 0..5_000_000L) return
        if (now - session.lastProgressAt < 600L) return
        session.lastProgressAt = now
        try {
            val total = session.totalBytes
            val builder = NotificationCompat.Builder(context, PROGRESS_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle("Downloading ($accountLabel)")
                .setContentText(session.fileName)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
            if (total > 0) {
                val pct = ((session.written * 100L) / total).toInt().coerceIn(0, 100)
                builder.setProgress(100, pct, false)
            } else {
                builder.setProgress(0, 0, true)
            }
            (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(session.notifId, builder.build())
        } catch (_: Throwable) {
        }
    }

    private fun postDownloadCompleteNotification(session: DownloadSession) {
        cancelNotification(session.notifId)
        try {
            val viewUri: Uri? = when {
                session.mediaUri != null -> session.mediaUri
                session.legacyFile != null -> runCatching {
                    FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", session.legacyFile)
                }.getOrNull()
                else -> null
            }

            val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                if (viewUri != null) setDataAndType(viewUri, session.mimeType)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val pending = PendingIntent.getActivity(
                context,
                session.notifId,
                viewIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val notification = NotificationCompat.Builder(context, DOWNLOAD_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle("Download complete ($accountLabel)")
                .setContentText(session.fileName)
                .setAutoCancel(true)
                .setContentIntent(pending)
                .build()
            (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(session.notifId + 1, notification)
        } catch (_: Throwable) {
        }
    }
}
