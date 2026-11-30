package com.custom.multimuse.web

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.webkit.MimeTypeMap
import android.webkit.URLUtil
import android.webkit.WebChromeClient
import android.webkit.WebView
import java.net.URLDecoder

/**
 * Small, dependency-free helpers shared by MainActivity and the native bridge.
 * (Replaces the old HardcoreWebViewFactory: the WebView itself is now built once, in MainActivity.buildWebView.)
 */
object MuseWebHardening {

    /** Origin rules for document-start scripts: every host and all of its sub-domains, https only. */
    fun coreScriptOrigins(hosts: List<String>): Set<String> {
        val out = LinkedHashSet<String>()
        for (host in hosts) {
            val clean = host.trim().lowercase()
            if (clean.isEmpty()) continue
            out.add("https://$clean")
            out.add("https://*.$clean")
        }
        return out
    }

    /** Keep the renderer process at high priority even when the WebView is not visible (background generations). */
    fun applyRendererPolicy(webView: WebView) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching { webView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false) }
        }
    }

    /**
     * Turns the page's accept="" list into valid MIME types.
     * Handles extensions (".pdf"), comma-joined entries and wildcards. An empty result means "any file".
     */
    fun normalizeAcceptTypes(raw: Array<String>?): List<String> {
        if (raw == null) return emptyList()
        val out = LinkedHashSet<String>()
        for (entry in raw) {
            for (piece in entry.split(",")) {
                val t = piece.trim().lowercase()
                if (t.isEmpty()) continue
                if (t == "*/*") return emptyList()
                if (t.startsWith(".")) {
                    MimeTypeMap.getSingleton().getMimeTypeFromExtension(t.removePrefix("."))?.let { out.add(it) }
                } else if (t.contains("/")) {
                    out.add(t)
                }
            }
        }
        return out.toList()
    }

    /** Streaming system picker: content:// URIs are streamed by WebView, so 20 MB – 1 GB+ files do not hit memory limits. */
    fun buildOpenDocumentIntent(params: WebChromeClient.FileChooserParams?): Intent {
        val allowMultiple = params?.mode == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE
        val mimes = normalizeAcceptTypes(params?.acceptTypes)
        return Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = if (mimes.size == 1) mimes[0] else "*/*"
            if (mimes.size > 1) putExtra(Intent.EXTRA_MIME_TYPES, mimes.toTypedArray())
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, allowMultiple)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    fun extractUris(data: Intent): List<Uri> {
        val out = ArrayList<Uri>()
        val clip = data.clipData
        if (clip != null) {
            for (i in 0 until clip.itemCount) {
                clip.getItemAt(i)?.uri?.let { out.add(it) }
            }
        } else {
            data.data?.let { out.add(it) }
        }
        return out
    }

    /** Parses Content-Disposition (including RFC 5987 filename*=UTF-8''... so Bangla / Unicode names survive). */
    fun fileNameFromDisposition(disposition: String?): String? {
        if (disposition.isNullOrBlank()) return null
        val star = Regex("filename\\*\\s*=\\s*([^';]*)'[^']*'([^;]+)", RegexOption.IGNORE_CASE).find(disposition)
        if (star != null) {
            val charset = star.groupValues[1].trim().ifBlank { "UTF-8" }
            val encoded = star.groupValues[2].trim().trim('"').replace("+", "%2B")
            val decoded = runCatching { URLDecoder.decode(encoded, charset) }.getOrNull()
            if (!decoded.isNullOrBlank()) return decoded
        }
        val plain = Regex("filename\\s*=\\s*\"?([^\";]+)\"?", RegexOption.IGNORE_CASE).find(disposition)
        val value = plain?.groupValues?.get(1)?.trim()
        return if (value.isNullOrBlank()) null else value
    }

    fun resolveFileName(url: String, disposition: String?, mime: String?): String {
        val fromHeader = fileNameFromDisposition(disposition)
        val raw = fromHeader ?: runCatching { URLUtil.guessFileName(url, null, mime) }.getOrNull().orEmpty()
        return sanitizeFileName(raw, mime)
    }

    /** Removes path separators / control chars, trims length, and adds an extension from the MIME type when missing. */
    fun sanitizeFileName(name: String?, mime: String?): String {
        var clean = (name ?: "")
            .replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001F]"), "_")
            .trim()
            .trim('.')
        if (clean.isEmpty()) clean = "Muse_Export_" + System.currentTimeMillis()

        val safeMime = mime?.substringBefore(';')?.trim().orEmpty()
        if (!clean.substringAfterLast('.', "").let { it.isNotEmpty() && it.length <= 8 } && safeMime.isNotEmpty()) {
            val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(safeMime)
            if (!ext.isNullOrBlank()) clean += ".$ext"
        }

        if (clean.length > 120) {
            val ext = clean.substringAfterLast('.', "")
            val keep = if (ext.isNotEmpty() && ext.length <= 8) ext else ""
            val stem = clean.removeSuffix(if (keep.isNotEmpty()) ".$keep" else "").take(110)
            clean = if (keep.isNotEmpty()) "$stem.$keep" else stem
        }
        return clean
    }

    fun mimeFromName(name: String, fallback: String): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        if (ext.isEmpty()) return fallback
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: fallback
    }
}
