package com.custom.multimuse.webview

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
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.custom.multimuse.bridge.MuseHardcoreBridge
import org.json.JSONObject

object HardcoreWebViewFactory {

    // Full modern Chrome User-Agent WITHOUT "; wv)" token so muse.ai allows >20MB-500MB+ file uploads
    private const val CHROME_FULL_UA =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8 Pro) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.6998.39 Mobile Safari/537.36"

    @SuppressLint("SetJavaScriptEnabled")
    fun createAccountWebView(
        context: Context,
        accountIndex: Int,
        accountLabel: String,
        profileName: String? = null,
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

        val multiProfileSupported = runCatching {
            WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)
        }.getOrDefault(false)

        if (multiProfileSupported && !profileName.isNullOrBlank()) {
            runCatching { WebViewCompat.setProfile(webView, profileName) }
        }

        val cookieManager = runCatching {
            if (multiProfileSupported && !profileName.isNullOrBlank()) {
                ProfileStore.getInstance().getProfile(profileName)?.cookieManager ?: CookieManager.getInstance()
            } else {
                CookieManager.getInstance()
            }
        }.getOrElse { CookieManager.getInstance() }

        val bridge = MuseHardcoreBridge(
            context = context,
            accountIndex = accountIndex,
            accountLabelProvider = { accountLabel },
            cookieProvider = { url -> cookieManager.getCookie(url) }
        )
        webView.addJavascriptInterface(bridge, "MuseBridge")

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

        // Inject BEFORE any page JS executes (prevents early visibility/Enter/URL hooks)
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
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                view?.evaluateJavascript(hardcoreJs, null)
                cookieManager.flush()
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
            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>,
                fileChooserParams: FileChooserParams
            ): Boolean {
                onLaunchFileChooser(filePathCallback, fileChooserParams)
                return true
            }
        }

        // Native DownloadListener: handles blob:, data:, and signed HTTPS URLs directly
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
