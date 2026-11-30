package com.muse.multi.webview

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.muse.multi.bridge.MuseHardcoreBridge
import org.json.JSONObject

object HardcoreWebViewFactory {

    // Full Chrome UA WITHOUT "; wv)" so muse.ai allows >20MB to 500MB+ file uploads
    private const val CHROME_FULL_UA =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8 Pro) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.6778.135 Mobile Safari/537.36"

    @SuppressLint("SetJavaScriptEnabled")
    fun createAccountWebView(
        context: Context,
        accountIndex: Int,
        accountLabel: String,
        onProgressChanged: (Int) -> Unit,
        onUrlChanged: (String) -> Unit,
        onLaunchFileChooser: (
            filePathCallback: ValueCallback<Array<Uri>>,
            fileChooserParams: WebChromeClient.FileChooserParams
        ) -> Unit
    ): WebView {
        val webView = WebView(context).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            isFocusable = true
            isFocusableInTouchMode = true
        }

        // Isolate cookies, localStorage & IndexedDB per account tab
        if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            WebViewCompat.setProfile(webView, "muse_account_$accountIndex")
        }

        val bridge = MuseHardcoreBridge(context, accountIndex, accountLabel)
        webView.addJavascriptInterface(bridge, "MuseBridge")

        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(webView, true)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            allowFileAccess = true
            allowContentAccess = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            cacheMode = WebSettings.LOAD_DEFAULT
            useWideViewPort = true
            loadWithOverviewMode = true
            setSupportMultipleWindows(false)
            userAgentString = CHROME_FULL_UA
        }

        val hardcoreJs = MuseJsPayloads.buildCoreHardcoreScript(accountIndex, accountLabel)

        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            WebViewCompat.addDocumentStartJavaScript(
                webView,
                hardcoreJs,
                setOf("https://muse.ai", "https://*.muse.ai", "*")
            )
        }

        webView.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                view?.evaluateJavascript(hardcoreJs, null)
                if (url != null) onUrlChanged(url)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                view?.evaluateJavascript(hardcoreJs, null)
                cookieManager.flush()
                if (url != null) onUrlChanged(url)
            }

            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val uri = request?.url ?: return false
                val scheme = uri.scheme?.lowercase() ?: return false
                if (scheme == "http" || scheme == "https") {
                    return false
                }
                return try {
                    context.startActivity(Intent(Intent.ACTION_VIEW, uri))
                    true
                } catch (_: Exception) {
                    true
                }
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                super.onProgressChanged(view, newProgress)
                onProgressChanged(newProgress)
            }

            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>,
                fileChooserParams: FileChooserParams
            ): Boolean {
                onLaunchFileChooser(filePathCallback, fileChooserParams)
                return true
            }
        }

        webView.setDownloadListener { url, userAgent, contentDisposition, mimetype, _ ->
            if (url.startsWith("blob:") || url.startsWith("data:")) {
                val escapedUrl = JSONObject.quote(url)
                val escapedDisp = JSONObject.quote(contentDisposition ?: "")
                webView.evaluateJavascript(
                    "window.__museHandleDownloadHref && window.__museHandleDownloadHref($escapedUrl, $escapedDisp);",
                    null
                )
            } else {
                val cookies = cookieManager.getCookie(url) ?: ""
                bridge.downloadUrlNatively(
                    url = url,
                    userAgent = userAgent,
                    contentDisposition = contentDisposition ?: "",
                    mimeType = mimetype ?: "",
                    cookies = cookies
                )
            }
        }

        return webView
    }
}
