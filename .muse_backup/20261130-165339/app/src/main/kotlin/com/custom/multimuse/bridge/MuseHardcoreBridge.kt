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
import android.provider.MediaStore
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.URLUtil
import android.widget.Toast
import androidx.core.app.NotificationCompat
import com.custom.multimuse.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

class MuseHardcoreBridge(
    private val context: Context,
    private val accountIndex: Int,
    private val accountLabelProvider: () -> String,
    private val cookieProvider: (String) -> String?
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val okHttpClient = OkHttpClient.Builder()
        .connectTimeout(60, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.MINUTES)
        .writeTimeout(10, TimeUnit.MINUTES)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private data class ActiveDownload(
        val fileName: String,
        val mimeType: String,
        val outputStream: OutputStream,
        val mediaUri: Uri?,
        val legacyFile: File?
    )

    private val activeDownloads = ConcurrentHashMap<String, ActiveDownload>()

    companion object {
        const val ALERT_CHANNEL_ID = "muse_task_alerts"
        const val DOWNLOAD_CHANNEL_ID = "muse_downloads"
        const val EXTRA_TARGET_ACCOUNT = "target_account_index"
    }

    init {
        ensureChannels()
    }

    private fun currentLabel(): String = accountLabelProvider().ifBlank { "Account $accountIndex" }

    private fun ensureChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = context.getSystemService(NotificationManager::class.java)
            val alertChannel = NotificationChannel(
                ALERT_CHANNEL_ID,
                "Muse Task & Reply Alerts",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Notifies when Muse completes a generation or task in background"
                enableVibration(true)
            }
            val dlChannel = NotificationChannel(
                DOWNLOAD_CHANNEL_ID,
                "Muse File Downloads",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "Download progress and completion status"
            }
            nm.createNotificationChannel(alertChannel)
            nm.createNotificationChannel(dlChannel)
        }
    }

    private fun showToast(msg: String) {
        mainHandler.post {
            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
        }
    }

    // =========================================================================
    // 1. NATIVE PUSH NOTIFICATION WHEN BACKGROUND TASK FINISHES
    // =========================================================================
    @JavascriptInterface
    fun showWebNotification(
        title: String,
        body: String,
        tag: String,
        accIndex: Int,
        accName: String
    ) {
        val resolvedSlot = if (accIndex > 0) accIndex else accountIndex
        val resolvedName = accName.ifBlank { currentLabel() }
        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_TARGET_ACCOUNT, resolvedSlot)
            putExtra("open_slot", resolvedSlot)
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            resolvedSlot * 100 + (tag.hashCode() and 0x7F),
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val displayTitle = if (title.contains(resolvedName, ignoreCase = true)) {
            title
        } else {
            "[$resolvedName] $title"
        }

        val notification = NotificationCompat.Builder(context, ALERT_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(displayTitle)
            .setContentText(body.ifBlank { "Task completed in $resolvedName" })
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .build()

        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify((resolvedSlot * 10000) + (tag.hashCode() and 0x0FFF), notification)
    }

    // =========================================================================
    // 2. CHUNKED STREAMING BLOB DOWNLOADER (HANDLES 100MB+ FILES WITHOUT OOM)
    // =========================================================================
    @JavascriptInterface
    fun startChunkedDownload(
        downloadId: String,
        fileName: String,
        mimeType: String,
        totalBytes: Long
    ) {
        try {
            showToast("Downloading $fileName...")
            val session = createOutputTarget(fileName, mimeType)
            activeDownloads[downloadId] = session
        } catch (e: Exception) {
            showToast("Download init failed: ${e.message}")
        }
    }

    @JavascriptInterface
    fun appendDownloadChunk(downloadId: String, base64Chunk: String) {
        val session = activeDownloads[downloadId] ?: return
        try {
            val bytes = Base64.decode(base64Chunk, Base64.DEFAULT)
            session.outputStream.write(bytes)
        } catch (e: Exception) {
            cancelChunkedDownload(downloadId, e.message ?: "Chunk write error")
        }
    }

    @JavascriptInterface
    fun finishChunkedDownload(downloadId: String) {
        val session = activeDownloads.remove(downloadId) ?: return
        try {
            session.outputStream.flush()
            session.outputStream.close()
            finalizeOutputTarget(session)
            showToast("Saved to Downloads/Muse: ${session.fileName}")
            postDownloadCompleteNotification(session.fileName, session.mediaUri)
        } catch (e: Exception) {
            showToast("Finalize failed: ${e.message}")
        }
    }

    @JavascriptInterface
    fun cancelChunkedDownload(downloadId: String, reason: String) {
        val session = activeDownloads.remove(downloadId) ?: return
        try {
            session.outputStream.close()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && session.mediaUri != null) {
                context.contentResolver.delete(session.mediaUri, null, null)
            } else {
                session.legacyFile?.delete()
            }
        } catch (_: Exception) {}
        showToast("Download error: $reason")
    }

    @JavascriptInterface
    fun notifyError(msg: String) {
        showToast(msg)
    }

    // =========================================================================
    // 3. NATIVE OKHTTP DOWNLOADER FOR SIGNED HTTP/HTTPS URLS (EPUB, PDF, ZIP)
    // =========================================================================
    @JavascriptInterface
    fun downloadUrlNatively(
        url: String,
        userAgent: String,
        contentDisposition: String,
        mimeType: String,
        cookies: String
    ) {
        ioScope.launch {
            val guessedName = URLUtil.guessFileName(
                url,
                contentDisposition.takeIf { it.isNotBlank() },
                mimeType.takeIf { it.isNotBlank() }
            )
            showToast("Downloading $guessedName...")

            var session: ActiveDownload? = null
            try {
                val reqBuilder = Request.Builder()
                    .url(url)
                    .header("User-Agent", userAgent.ifBlank {
                        "Mozilla/5.0 (Linux; Android 14; Pixel 8 Pro) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.6998.39 Mobile Safari/537.36"
                    })
                    .header("Referer", "https://muse.ai/")

                val resolvedCookies = cookies.ifBlank { cookieProvider(url).orEmpty() }
                if (resolvedCookies.isNotBlank()) {
                    reqBuilder.header("Cookie", resolvedCookies)
                }

                okHttpClient.newCall(reqBuilder.build()).execute().use { response ->
                    if (!response.isSuccessful) {
                        throw IllegalStateException("HTTP ${response.code}")
                    }
                    val body = response.body ?: throw IllegalStateException("Empty response body")
                    val serverDisp = response.header("Content-Disposition") ?: contentDisposition
                    val serverMime = response.header("Content-Type") ?: mimeType.ifBlank { "application/octet-stream" }
                    val finalName = URLUtil.guessFileName(url, serverDisp, serverMime)

                    session = createOutputTarget(finalName, serverMime)
                    body.byteStream().use { input ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read == -1) break
                            session!!.outputStream.write(buffer, 0, read)
                        }
                    }
                    session!!.outputStream.flush()
                    session!!.outputStream.close()
                    finalizeOutputTarget(session!!)

                    showToast("Saved to Downloads/Muse: $finalName")
                    postDownloadCompleteNotification(finalName, session!!.mediaUri)
                }
            } catch (e: Exception) {
                session?.let {
                    try { it.outputStream.close() } catch (_: Exception) {}
                }
                showToast("Download failed: ${e.message}")
            }
        }
    }

    private fun createOutputTarget(fileName: String, mimeType: String): ActiveDownload {
        val safeName = fileName.replace(Regex("""[\/:*?"<>|]"""), "_").ifBlank { "Muse_Export_${System.currentTimeMillis()}" }
        val safeMime = mimeType.substringBefore(';').trim().ifBlank { "application/octet-stream" }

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
                ?: throw IllegalStateException("Failed to open MediaStore stream")
            ActiveDownload(safeName, safeMime, out, uri, null)
        } else {
            @Suppress("DEPRECATION")
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "Muse"
            )
            if (!dir.exists()) dir.mkdirs()
            val file = File(dir, safeName)
            val out = FileOutputStream(file)
            ActiveDownload(safeName, safeMime, out, null, file)
        }
    }

    private fun finalizeOutputTarget(session: ActiveDownload) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && session.mediaUri != null) {
            val update = ContentValues().apply {
                put(MediaStore.Downloads.IS_PENDING, 0)
            }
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

    private fun postDownloadCompleteNotification(fileName: String, fileUri: Uri?) {
        val label = currentLabel()
        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
            if (fileUri != null) {
                setDataAndType(fileUri, "*/*")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
        val pending = PendingIntent.getActivity(
            context,
            fileName.hashCode(),
            viewIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notif = NotificationCompat.Builder(context, DOWNLOAD_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("Download Complete ($label)")
            .setContentText(fileName)
            .setAutoCancel(true)
            .setContentIntent(pending)
            .build()

        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(fileName.hashCode(), notif)
    }
}
