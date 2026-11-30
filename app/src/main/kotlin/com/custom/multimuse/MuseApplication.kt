package com.custom.multimuse

import android.app.Application
import android.content.pm.ApplicationInfo
import android.os.Build
import android.webkit.WebView
import com.custom.multimuse.bridge.MuseHardcoreBridge
import com.custom.multimuse.service.MuseKeepAliveService

/**
 * Process-level setup:
 *  - creates every notification channel once (alerts, downloads, progress, background engine)
 *  - isolates the WebView data directory if the app is ever run in a secondary process
 *  - enables WebView remote debugging ONLY for debuggable builds (the old bundle left it on in every build)
 */
class MuseApplication : Application() {
    override fun onCreate() {
        super.onCreate()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching {
                val processName = Application.getProcessName()
                if (processName != null && processName != packageName) {
                    WebView.setDataDirectorySuffix(processName.replace(":", "_"))
                }
            }
        }

        runCatching { MuseHardcoreBridge.ensureChannels(this) }
        runCatching { MuseKeepAliveService.ensureChannel(this) }

        val debuggable = (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        runCatching { WebView.setWebContentsDebuggingEnabled(debuggable) }
    }
}
