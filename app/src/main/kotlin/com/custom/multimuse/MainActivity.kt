package com.custom.multimuse

import android.Manifest
import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.Dialog
import android.app.DownloadManager
import android.app.KeyguardManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Icon
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.PersistableBundle
import android.os.PowerManager
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.Settings
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.util.Base64
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.EditorInfo
import android.webkit.GeolocationPermissions
import android.webkit.JavascriptInterface
import android.webkit.MimeTypeMap
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.app.NotificationManagerCompat
import androidx.webkit.ProfileStore
import androidx.webkit.ScriptHandler
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.UserAgentMetadata
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File
import java.io.FileOutputStream
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.security.KeyStore
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import com.custom.multimuse.bridge.MuseHardcoreBridge
import com.custom.multimuse.service.MuseKeepAliveService
import com.custom.multimuse.web.MuseJsPayloads
import com.custom.multimuse.web.MuseWebHardening
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** AES-256-GCM helpers. Vault fields use Android Keystore; backups use PBKDF2 + AES-GCM. */
private object VaultCrypto {
    private const val ALIAS = "mm_vault_key_v1"
    private const val PREFIX = "enc:"

    private fun keystoreKey(forceRecreate: Boolean = false): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (forceRecreate) {
            runCatching { ks.deleteEntry(ALIAS) }
        } else {
            runCatching { ks.getKey(ALIAS, null) as? SecretKey }.getOrNull()?.let { return it }
        }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(
                ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    private fun b64(bytes: ByteArray): String = Base64.encodeToString(bytes, Base64.NO_WRAP)
    private fun unb64(text: String): ByteArray = Base64.decode(text, Base64.NO_WRAP)

    fun isEncrypted(value: String): Boolean = value.startsWith(PREFIX)

    fun encrypt(plain: String): String {
        if (plain.isEmpty()) return ""
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, keystoreKey())
            val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
            PREFIX + b64(cipher.iv) + ":" + b64(ct)
        } catch (_: Exception) {
            try {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.ENCRYPT_MODE, keystoreKey(forceRecreate = true))
                val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
                PREFIX + b64(cipher.iv) + ":" + b64(ct)
            } catch (_: Exception) {
                plain
            }
        }
    }

    fun decrypt(stored: String): String {
        if (!stored.startsWith(PREFIX)) return stored
        return try {
            val parts = stored.removePrefix(PREFIX).split(":")
            if (parts.size != 2) return ""
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, keystoreKey(), GCMParameterSpec(128, unb64(parts[0])))
            String(cipher.doFinal(unb64(parts[1])), Charsets.UTF_8)
        } catch (_: Exception) {
            ""
        }
    }

    private const val KDF_SHA1 = "PBKDF2-SHA1-120000"
    private const val KDF_SHA256 = "PBKDF2-SHA256-310000"

    /** PBKDF2-SHA256 where the platform has it (API 26+), otherwise the legacy SHA-1 profile. */
    private fun preferredKdf(): String = try {
        SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        KDF_SHA256
    } catch (_: Exception) {
        KDF_SHA1
    }

    private fun passKey(pass: String, salt: ByteArray, kdf: String): SecretKeySpec {
        val algorithm = if (kdf == KDF_SHA256) "PBKDF2WithHmacSHA256" else "PBKDF2WithHmacSHA1"
        val iterations = if (kdf == KDF_SHA256) 310_000 else 120_000
        val spec = PBEKeySpec(pass.toCharArray(), salt, iterations, 256)
        try {
            val f = SecretKeyFactory.getInstance(algorithm)
            return SecretKeySpec(f.generateSecret(spec).encoded, "AES")
        } finally {
            spec.clearPassword()
        }
    }

    fun encryptWithPassphrase(plain: String, pass: String): String {
        val rnd = SecureRandom()
        val salt = ByteArray(16).also { rnd.nextBytes(it) }
        val iv = ByteArray(12).also { rnd.nextBytes(it) }
        val kdf = preferredKdf()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, passKey(pass, salt, kdf), GCMParameterSpec(128, iv))
        val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return JSONObject()
            .put("app", "multi-muse")
            .put("v", if (kdf == KDF_SHA256) 4 else 3)
            .put("kdf", kdf)
            .put("salt", b64(salt))
            .put("iv", b64(iv))
            .put("data", b64(ct))
            .toString(2)
    }

    /** Reads both the new SHA-256 envelopes and every older SHA-1 backup (kdf field decides). */
    fun decryptWithPassphrase(envelope: JSONObject, pass: String): String {
        val kdf = envelope.optString("kdf", KDF_SHA1)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            passKey(pass, unb64(envelope.getString("salt")), kdf),
            GCMParameterSpec(128, unb64(envelope.getString("iv")))
        )
        return String(cipher.doFinal(unb64(envelope.getString("data"))), Charsets.UTF_8)
    }
}

/**
 * Pure-Kotlin RFC 6238 TOTP generator for built-in per-account 2FA.
 * Accepts a raw Base32 secret OR a full otpauth:// URI (digits, period and SHA1/SHA256/SHA512 are honoured).
 */
private object TotpAuth {
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"

    private class Params(val key: ByteArray, val digits: Int, val period: Int, val algo: String)

    private fun decodeBase32(raw: String): ByteArray? {
        val clean = raw.uppercase(Locale.US).replace(Regex("[^A-Z2-7]"), "")
        if (clean.length < 8) return null
        val out = ArrayList<Byte>((clean.length * 5) / 8)
        var buffer = 0
        var bitsLeft = 0
        for (ch in clean) {
            val idx = ALPHABET.indexOf(ch)
            if (idx < 0) return null
            buffer = (buffer shl 5) or idx
            bitsLeft += 5
            if (bitsLeft >= 8) {
                out.add(((buffer shr (bitsLeft - 8)) and 0xFF).toByte())
                bitsLeft -= 8
            }
        }
        return if (out.isEmpty()) null else out.toByteArray()
    }

    private fun parse(raw: String): Params? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        var secret = text
        var digits = 6
        var period = 30
        var algo = "HmacSHA1"
        if (text.startsWith("otpauth://", ignoreCase = true)) {
            val uri = runCatching { Uri.parse(text) }.getOrNull() ?: return null
            secret = uri.getQueryParameter("secret") ?: return null
            digits = uri.getQueryParameter("digits")?.toIntOrNull()?.takeIf { it in 6..8 } ?: 6
            period = uri.getQueryParameter("period")?.toIntOrNull()?.takeIf { it in 10..120 } ?: 30
            algo = when (uri.getQueryParameter("algorithm")?.uppercase(Locale.US)) {
                "SHA256" -> "HmacSHA256"
                "SHA512" -> "HmacSHA512"
                else -> "HmacSHA1"
            }
        }
        val key = decodeBase32(secret) ?: return null
        return Params(key, digits, period, algo)
    }

    fun generate(secret: String, nowMs: Long = System.currentTimeMillis()): Pair<String, Int>? {
        val p = parse(secret) ?: return null
        return try {
            val seconds = nowMs / 1000L
            val step = seconds / p.period
            val remaining = (p.period - (seconds % p.period)).toInt()
            val msg = ByteBuffer.allocate(8).putLong(step).array()
            val mac = Mac.getInstance(p.algo)
            mac.init(SecretKeySpec(p.key, p.algo))
            val hash = mac.doFinal(msg)
            val offset = hash[hash.size - 1].toInt() and 0x0F
            val binary = ((hash[offset].toInt() and 0x7F) shl 24) or
                ((hash[offset + 1].toInt() and 0xFF) shl 16) or
                ((hash[offset + 2].toInt() and 0xFF) shl 8) or
                (hash[offset + 3].toInt() and 0xFF)
            var mod = 1
            repeat(p.digits) { mod *= 10 }
            val otp = binary % mod
            String.format(Locale.US, "%0${p.digits}d", otp) to remaining
        } catch (_: Exception) {
            null
        }
    }
}

/** Three-layer crash shield. */
private object CrashGuard {
    private var installed = false
    private var shieldInstalled = false

    fun install(app: Context, prefsName: String) {
        if (installed) return
        installed = true
        val sp = app.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            val isMain = thread == Looper.getMainLooper().thread
            val shieldOn = runCatching { sp.getBoolean("crash_shield", true) }.getOrDefault(true)
            val fatal = isMain || !shieldOn || error is OutOfMemoryError
            runCatching { record(sp, thread.name, error, fatal) }
            if (fatal) previous?.uncaughtException(thread, error)
        }
    }

    fun installShield(app: Context, prefsName: String) {
        if (shieldInstalled) return
        shieldInstalled = true
        val sp = app.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        Handler(Looper.getMainLooper()).post {
            val recent = ArrayDeque<Long>()
            while (true) {
                try {
                    Looper.loop()
                    return@post
                } catch (t: Throwable) {
                    val now = SystemClock.elapsedRealtime()
                    recent.addLast(now)
                    while (recent.isNotEmpty() && now - recent.first() > 5_000L) recent.removeFirst()
                    val shieldOn = runCatching { sp.getBoolean("crash_shield", true) }.getOrDefault(true)
                    if (!shieldOn || recent.size > 6 || t is OutOfMemoryError) throw t
                    softLog(sp, "main-loop", t)
                }
            }
        }
    }

    private fun record(sp: android.content.SharedPreferences, threadName: String, error: Throwable, fatal: Boolean) {
        if (!fatal) {
            softLog(sp, "thread:$threadName", error)
            return
        }
        val now = System.currentTimeMillis()
        val stack = android.util.Log.getStackTraceString(error).lines().take(14).joinToString("\n")
        val entry = JSONObject()
            .put("t", now)
            .put("thread", threadName)
            .put("msg", "${error.javaClass.simpleName}: ${error.message}")
            .put("stack", stack)
        val old = JSONArray(sp.getString("crash_log", "[]") ?: "[]")
        val out = JSONArray()
        for (i in maxOf(0, old.length() - 4) until old.length()) out.put(old.get(i))
        out.put(entry)
        val times = (sp.getString("crash_times", "") ?: "")
            .split(",").mapNotNull { it.toLongOrNull() }.filter { now - it < 120_000L } + now
        sp.edit()
            .putString("crash_log", out.toString())
            .putString("crash_times", times.joinToString(","))
            .putBoolean("crash_unseen", true)
            .commit()
    }

    fun softLog(sp: android.content.SharedPreferences, tag: String, error: Throwable) {
        try {
            val old = JSONArray(sp.getString("soft_log", "[]") ?: "[]")
            val out = JSONArray()
            for (i in maxOf(0, old.length() - 24) until old.length()) out.put(old.get(i))
            out.put(
                JSONObject()
                    .put("t", System.currentTimeMillis())
                    .put("tag", tag)
                    .put("msg", "${error.javaClass.simpleName}: ${error.message}")
            )
            sp.edit().putString("soft_log", out.toString()).apply()
        } catch (_: Throwable) {
        }
    }

    fun recentCrashCount(sp: android.content.SharedPreferences): Int {
        val now = System.currentTimeMillis()
        return (sp.getString("crash_times", "") ?: "")
            .split(",").mapNotNull { it.toLongOrNull() }.count { now - it < 120_000L }
    }

    fun crashes(sp: android.content.SharedPreferences): List<JSONObject> = readObjects(sp, "crash_log")
    fun softs(sp: android.content.SharedPreferences): List<JSONObject> = readObjects(sp, "soft_log")

    private fun readObjects(sp: android.content.SharedPreferences, key: String): List<JSONObject> {
        return try {
            val arr = JSONArray(sp.getString(key, "[]") ?: "[]")
            (arr.length() - 1 downTo 0).mapNotNull { arr.optJSONObject(it) }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    fun clear(sp: android.content.SharedPreferences) {
        sp.edit().remove("crash_log").remove("soft_log").remove("crash_times").remove("crash_unseen").apply()
    }
}

class MainActivity : AppCompatActivity() {

    private val defaultUrl = "https://muse.ai"
    private val maxHotWebViews = 6
    private val maxTabs = 40
    private val lockTimeoutMs = 30_000L
    private val ipCheckUrl = "https://ipwho.is/"
    private val textZoomSteps = listOf(85, 90, 100, 115, 130)

    private val palette = listOf(
        "#6366F1", // Indigo
        "#10B981", // Emerald
        "#F59E0B", // Amber
        "#EC4899", // Pink
        "#06B6D4", // Cyan
        "#8B5CF6", // Violet
        "#EF4444", // Coral Red
        "#84CC16"  // Lime
    )

    private val mobileUserAgents = listOf(
        "Mozilla/5.0 (Linux; Android 14; Pixel 8 Build/AD1A.240418.003) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/133.0.6943.98 Mobile Safari/537.36",
        "Mozilla/5.0 (Linux; Android 15; SM-S928B Build/AP3A.240905.015.A2) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/133.0.6943.98 Mobile Safari/537.36",
        "Mozilla/5.0 (Linux; Android 15; Pixel 9 Pro Build/AP4A.250105.002) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.6998.39 Mobile Safari/537.36",
        "Mozilla/5.0 (Linux; Android 14; OnePlus CPH2581 Build/UKQ1.230924.001) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/132.0.6834.163 Mobile Safari/537.36",
        "Mozilla/5.0 (Linux; Android 15; SM-A556B Build/AP3A.240905.015.A2) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/133.0.6943.98 Mobile Safari/537.36",
        "Mozilla/5.0 (Linux; Android 14; Xiaomi 2311DRK48G Build/UKQ1.230804.001) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/133.0.6943.98 Mobile Safari/537.36"
    )

    private val desktopUserAgent =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36"

    private val mainHandler = Handler(Looper.getMainLooper())
    private val instanceTag by lazy { packageName.replace(".", "_") }

    private val instanceDisplayName by lazy {
        val label = runCatching {
            applicationInfo.loadLabel(packageManager).toString()
        }.getOrDefault("")
        label.ifBlank { "Muse" }
    }

    private val prefs by lazy {
        getSharedPreferences("mm_enterprise_prefs_$instanceTag", Context.MODE_PRIVATE)
    }

    private val uiExecutor = Executor { command -> mainHandler.post(command) }

    // ----- network state -----
    @Volatile
    private var isSystemVpnConnected = false
    private val vpnNetworks: MutableSet<Network> = ConcurrentHashMap.newKeySet()
    private var connectivityManager: ConnectivityManager? = null
    private var vpnNetworkCallback: ConnectivityManager.NetworkCallback? = null

    // ----- tab state -----
    private var activeSlot = 1
    private val slotOrder = mutableListOf<Int>()
    private val recentUsageOrder = mutableListOf<Int>()
    private val webViews = mutableMapOf<Int, WebView>()
    private val slotLoading = mutableMapOf<Int, Boolean>()
    private val slotTabViews = mutableMapOf<Int, TabHolder>()
    private var lastClosedTab: ClosedTabSnapshot? = null

    private data class ClosedTabSnapshot(
        val name: String,
        val email: String,
        val note: String,
        val totp: String,
        val homeUrl: String,
        val lastUrl: String?,
        val colorHex: String?,
        val desktop: Boolean,
        val zoom: Int
    )

    private data class TabHolder(
        val root: LinearLayout,
        val dot: View,
        val label: TextView,
        val badge: TextView
    )

    private class Act(
        val icon: String,
        val label: String,
        val active: Boolean = false,
        val danger: Boolean = false,
        val onClick: () -> Unit
    )

    private class DlgBtn(
        val text: String,
        val color: String = "#A5B4FC",
        val dismiss: Boolean = true,
        val onClick: () -> Unit = {}
    )

    // ----- views -----
    private lateinit var rootLayout: LinearLayout
    private lateinit var topBar: LinearLayout
    private lateinit var container: FrameLayout
    private lateinit var accountBar: LinearLayout
    private lateinit var accountScroll: HorizontalScrollView
    private lateinit var tabCounterBadge: TextView
    private lateinit var addChip: TextView
    private lateinit var accentLine: View
    private lateinit var activeTitleView: TextView
    private lateinit var activeSubtitleView: TextView
    private lateinit var netPillRoot: LinearLayout
    private lateinit var netStatusDot: View
    private lateinit var netStatusText: TextView
    private lateinit var btnQuickCopy: TextView
    private lateinit var btnBack: TextView
    private lateinit var btnForward: TextView
    private lateinit var btnReloadStop: TextView
    private lateinit var pageProgress: ProgressBar
    private lateinit var findBar: LinearLayout
    private lateinit var findInput: EditText
    private lateinit var findCount: TextView
    private lateinit var fullscreenHost: FrameLayout
    private lateinit var lockOverlay: FrameLayout

    // ----- misc state -----
    private val openDialogs = Collections.newSetFromMap(WeakHashMap<Dialog, Boolean>())
    private var activeIpProbe: WebView? = null
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var pendingPermRequest: PermissionRequest? = null
    private var pendingDownload: (() -> Unit)? = null
    private var pendingExportText: String? = null
    private var fsView: View? = null
    private var fsCallback: WebChromeClient.CustomViewCallback? = null
    private var needsUnlock = false
    private var unlockInFlight = false
    private var backgroundAt = 0L

    // ----- v8.1 resilience & anti-block state -----
    private lateinit var statusStrip: TextView
    private var safeMode = false
    @Volatile
    private var isOnline = true
    private val slotFailedUrl = mutableMapOf<Int, String>()
    private var defaultNetCallback: ConnectivityManager.NetworkCallback? = null
    private var loginOfferSlot = -1
    private var signupBlockedSlot = -1
    private var awaitingExternalSignupSlot = -1

    // ----- v9/v11: background engine, bridge, transport telemetry & healing state -----
    private val slotBridges = mutableMapOf<Int, MuseHardcoreBridge>()
    private val slotNonces = mutableMapOf<Int, String>()
    private val slotCoreScripts = mutableMapOf<Int, String>()
    private val slotScriptHandlers = mutableMapOf<Int, MutableList<ScriptHandler>>()
    @Volatile private var activityVisible = false

    private data class SlotHealth(
        val state: String = "OK",
        val openWs: Int = 0,
        val activeTasks: Int = 0,
        val stuckSendSec: Int = 0,
        val fetchErrors: Int = 0,
        val detail: String = "",
        val updatedAt: Long = SystemClock.elapsedRealtime()
    )
    private val slotHealthMap = mutableMapOf<Int, SlotHealth>()
    private var lastNetworkHandle: Long? = null
    private var lastHealAtMs: Long = 0L
    private var lastHealReason: String = "none"
    private var totalHeals: Int = 0
    private var lastStatusStripHealTapMs: Long = 0L

    // ----- activity result launchers -----
    private val fileChooserLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val callback = filePathCallback
            filePathCallback = null
            if (callback == null) return@registerForActivityResult
            val data = result.data
            val uris = if (result.resultCode == RESULT_OK && data != null) MuseWebHardening.extractUris(data) else emptyList()
            callback.onReceiveValue(if (uris.isEmpty()) null else uris.toTypedArray())
        }

    private val notifPermLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (!granted) toast("Notifications are off — background alerts will not appear", true)
            promptBatteryExemptionOnce()
        }

    private val webPermLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            val req = pendingPermRequest
            pendingPermRequest = null
            if (req != null) grantWebPermission(req)
        }

    private val storagePermLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            val action = pendingDownload
            pendingDownload = null
            if (granted) action?.invoke() else toast("Storage permission denied")
        }

    private val credentialLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            unlockInFlight = false
            if (result.resultCode == RESULT_OK) unlockUi()
        }

    private val exportLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
            val text = pendingExportText
            pendingExportText = null
            if (uri != null && text != null) {
                try {
                    contentResolver.openOutputStream(uri)?.use { it.write(text.toByteArray(Charsets.UTF_8)) }
                    toast("Backup saved")
                } catch (_: Exception) {
                    toast("Could not write backup file")
                }
            }
        }

    private val importLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                try {
                    val text = contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                    if (text.isNullOrBlank()) toast("Backup file is empty") else handleImportText(text)
                } catch (_: Exception) {
                    toast("Could not read backup file")
                }
            }
        }

    // ==================== LIFECYCLE ====================

    override fun onCreate(savedInstanceState: Bundle?) {
        val guardPrefsName = "mm_enterprise_prefs_" + packageName.replace(".", "_")
        CrashGuard.install(applicationContext, guardPrefsName)
        CrashGuard.installShield(applicationContext, guardPrefsName)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
        )
        super.onCreate(savedInstanceState)

        applyTaskBranding()
        applySecureFlag()
        flushProfileDeletes()
        migrateVault()

        safeMode = CrashGuard.recentCrashCount(prefs) >= 3
        if (prefs.getBoolean("crash_unseen", false)) {
            prefs.edit().putBoolean("crash_unseen", false).apply()
            mainHandler.postDelayed({ toast("Recovered from a crash — see Health Center", true) }, 900)
        }
        mainHandler.postDelayed({ prefs.edit().remove("crash_times").apply() }, 25_000)

        rootLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#09090B"))
        }

        // ---------- Top bar ----------
        topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#0F0F14"))
            setPadding(dp(8), dp(4), dp(8), dp(4))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(56))
        }

        netPillRoot = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(7), dp(4), dp(8), dp(4))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(29))
                .apply { marginEnd = dp(6) }
        }
        netStatusDot = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(7), dp(7)).apply { marginEnd = dp(4) }
        }
        netStatusText = TextView(this).apply {
            text = "DIRECT"
            textSize = 9f
            setTypeface(null, Typeface.BOLD)
            maxLines = 1
        }
        netPillRoot.addView(netStatusDot)
        netPillRoot.addView(netStatusText)
        applyTouchInteractions(netPillRoot)

        val titleStack = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(3), dp(2), dp(3), dp(2))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginEnd = dp(4) }
        }
        activeTitleView = TextView(this).apply {
            text = "Account 1"
            textSize = 13.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#F4F4F5"))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        activeSubtitleView = TextView(this).apply {
            text = "$instanceDisplayName • Tap for URL"
            textSize = 10f
            setTextColor(Color.parseColor("#8B8B98"))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        titleStack.addView(activeTitleView)
        titleStack.addView(activeSubtitleView)
        applyTouchInteractions(titleStack)

        btnQuickCopy = TextView(this).apply {
            text = "Fill"
            textSize = 10f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#34D399"))
            gravity = Gravity.CENTER
            setPadding(dp(8), 0, dp(8), 0)
            background = strokedPill("#022C22", "#065F46", 9, 1)
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(29))
                .apply { marginEnd = dp(4) }
        }
        applyTouchInteractions(btnQuickCopy)

        val btnPalette = createIconChip("⌘", 13f, 0, sizeDp = 29)
        btnBack = createIconChip("‹", 17f, 4, sizeDp = 29)
        btnForward = createIconChip("›", 17f, 4, sizeDp = 29)
        btnReloadStop = createIconChip("↻", 14f, 4, sizeDp = 29)
        val btnMore = createIconChip("⋮", 15f, 4, sizeDp = 29)

        topBar.addView(netPillRoot)
        topBar.addView(titleStack)
        topBar.addView(btnQuickCopy)
        topBar.addView(btnPalette)
        topBar.addView(btnBack)
        topBar.addView(btnForward)
        topBar.addView(btnReloadStop)
        topBar.addView(btnMore)

        accentLine = View(this).apply {
            setBackgroundColor(Color.parseColor(palette[0]))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(2))
        }

        // ---------- Find bar ----------
        findBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#14141A"))
            setPadding(dp(10), dp(4), dp(10), dp(4))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(44))
        }
        findInput = EditText(this).apply {
            hint = "Find text in page..."
            textSize = 12.5f
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#71717A"))
            setSingleLine(true)
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            background = strokedPill("#09090B", "#272730", 9, 1)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            layoutParams = LinearLayout.LayoutParams(0, dp(34), 1f).apply { marginEnd = dp(6) }
        }
        findCount = TextView(this).apply {
            text = ""
            textSize = 11f
            setTextColor(Color.parseColor("#A1A1AA"))
            minWidth = dp(38)
            gravity = Gravity.CENTER
        }
        val btnFindPrev = createIconChip("↑", 13f, 0, sizeDp = 30)
        val btnFindNext = createIconChip("↓", 13f, 4, sizeDp = 30)
        val btnFindClose = createIconChip("✕", 12f, 4, sizeDp = 30)
        findBar.addView(findInput)
        findBar.addView(findCount)
        findBar.addView(btnFindPrev)
        findBar.addView(btnFindNext)
        findBar.addView(btnFindClose)

        pageProgress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progressTintList = ColorStateList.valueOf(Color.parseColor("#818CF8"))
            progressBackgroundTintList = ColorStateList.valueOf(Color.parseColor("#0F0F13"))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(2))
        }

        container = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#09090B"))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }

        val bottomDivider = View(this).apply {
            setBackgroundColor(Color.parseColor("#1C1C24"))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1))
        }

        // ---------- Bottom Tab Dock ----------
        val bottomDock = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#0D0D12"))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(56))
        }

        accountScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
        }
        accountBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), 0, dp(6), 0)
        }
        accountScroll.addView(
            accountBar,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        val dockControls = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), 0, dp(10), 0)
        }

        tabCounterBadge = TextView(this).apply {
            text = "3"
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#A1A1AA"))
            gravity = Gravity.CENTER
            setPadding(dp(8), 0, dp(8), 0)
            background = strokedPill("#15151C", "#2A2A35", 10, 1)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(32))
                .apply { marginEnd = dp(6) }
        }
        applyTouchInteractions(tabCounterBadge)

        addChip = TextView(this).apply {
            text = "＋"
            textSize = 16f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#E0E7FF"))
            gravity = Gravity.CENTER
            background = gradientPill("#312E81", "#4C1D95", "#6366F1", 16, 1)
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(32))
        }
        applyTouchInteractions(addChip)

        dockControls.addView(tabCounterBadge)
        dockControls.addView(addChip)
        bottomDock.addView(accountScroll)
        bottomDock.addView(dockControls)

        rootLayout.addView(topBar)
        rootLayout.addView(accentLine)
        statusStrip = TextView(this).apply {
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(7), dp(10), dp(7))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        statusStrip.setOnClickListener { onStatusStripTap() }
        rootLayout.addView(statusStrip)
        rootLayout.addView(findBar)
        rootLayout.addView(pageProgress)
        rootLayout.addView(container)
        rootLayout.addView(bottomDivider)
        rootLayout.addView(bottomDock)

        fullscreenHost = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            visibility = View.GONE
            isClickable = true
        }
        lockOverlay = buildLockOverlay()

        val rootFrame = FrameLayout(this)
        rootFrame.addView(
            rootLayout,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        )
        rootFrame.addView(
            fullscreenHost,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        )
        rootFrame.addView(
            lockOverlay,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        )
        setContentView(rootFrame)

        ViewCompat.setOnApplyWindowInsetsListener(rootLayout) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime()
            )
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        needsUnlock = lockEnabled()
        lockOverlay.visibility = if (needsUnlock) View.VISIBLE else View.GONE

        startSystemVpnMonitor()
        syncNetworkRouting(silent = true)
        startConnectivityWatch()
        refreshStatusStrip()

        loadSavedSlots()
        for (slot in slotOrder) {
            ensureSlotProfile(slot)
            addAccountTab(slot)
        }
        updateTabCounter()

        val shortcutSlot = intent?.getIntExtra("open_slot", -1) ?: -1
        if (shortcutSlot > 0 && slotOrder.contains(shortcutSlot)) activeSlot = shortcutSlot
        switchAccount(activeSlot, forceNewLoad = false)
        if (savedInstanceState == null) handleIncomingIntent(intent)
        showWelcomeIfNeeded()
        MuseKeepAliveService.onReconnectRequested = {
            mainHandler.post {
                if (!isFinishing && !isDestroyed) {
                    softHealAllWebViews("notif-reconnect", forceWsReset = true)
                }
            }
        }
        MuseKeepAliveService.onStoppedByUser = {
            mainHandler.post {
                if (!isFinishing && !isDestroyed) {
                    applyCoreConfigLive()
                    toast("Background engine stopped")
                }
            }
        }
        startBackgroundEngineIfEnabled()
        updateServiceTelemetryNotification(force = true)
        mainHandler.postDelayed({ requestRuntimePermissionsOnce() }, 2500)

        // ---------- Listeners ----------
        netPillRoot.setOnClickListener { showNetworkControlDialog() }
        netPillRoot.setOnLongClickListener {
            if (isSystemVpnConnected) {
                toast("System VPN is active — in-app proxy auto-disabled")
            } else if (getCustomProxyRule().isEmpty()) {
                showNetworkControlDialog()
            } else {
                prefs.edit().putBoolean("internal_proxy_enabled", !isInternalProxyEnabled()).apply()
                syncNetworkRouting(silent = false)
            }
            true
        }

        titleStack.setOnClickListener { showUrlBarDialog() }
        titleStack.setOnLongClickListener {
            showCommandPalette()
            true
        }

        btnPalette.setOnClickListener { showCommandPalette() }
        btnQuickCopy.setOnClickListener { autofillLogin(activeSlot) }
        btnQuickCopy.setOnLongClickListener {
            showQuickCredentialPicker(activeSlot)
            true
        }

        btnBack.setOnClickListener {
            val wv = webViews[activeSlot]
            if (wv != null && wv.canGoBack()) {
                wv.goBack()
                updateNavState()
            }
        }
        btnForward.setOnClickListener {
            val wv = webViews[activeSlot]
            if (wv != null && wv.canGoForward()) {
                wv.goForward()
                updateNavState()
            }
        }
        btnReloadStop.setOnClickListener {
            val wv = webViews[activeSlot] ?: return@setOnClickListener
            if (slotLoading[activeSlot] == true) {
                wv.stopLoading()
                slotLoading[activeSlot] = false
                pageProgress.visibility = View.GONE
                updateNavState()
                updateHeaderInfo(activeSlot)
            } else {
                wv.reload()
            }
        }
        btnMore.setOnClickListener { showQuickToolsMenu() }
        tabCounterBadge.setOnClickListener { showTabOverviewDialog() }
        addChip.setOnClickListener { createNewSlots(1, switchToLast = true) }
        addChip.setOnLongClickListener {
            showBatchAddDialog()
            true
        }

        findInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val query = s?.toString() ?: ""
                if (query.isEmpty()) {
                    webViews[activeSlot]?.clearMatches()
                    findCount.text = ""
                } else {
                    webViews[activeSlot]?.findAllAsync(query)
                }
            }
            override fun afterTextChanged(s: Editable?) {}
        })
        findInput.setOnEditorActionListener { _, actionId, event ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH ||
                (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
            ) {
                webViews[activeSlot]?.findNext(true)
                true
            } else {
                false
            }
        }
        btnFindPrev.setOnClickListener { webViews[activeSlot]?.findNext(false) }
        btnFindNext.setOnClickListener { webViews[activeSlot]?.findNext(true) }
        btnFindClose.setOnClickListener { closeFindBar() }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (lockOverlay.visibility == View.VISIBLE) {
                    finish()
                    return
                }
                if (fsView != null) {
                    exitFullscreen()
                    return
                }
                if (findBar.visibility == View.VISIBLE) {
                    closeFindBar()
                    return
                }
                val current = webViews[activeSlot]
                if (current != null && current.canGoBack()) {
                    current.goBack()
                    updateNavState()
                } else {
                    if (keepAliveEnabled()) moveTaskToBack(true) else finish()
                }
            }
        })
    }

    private fun resetAccountBar() {
        accountBar.removeAllViews()
    }

    private fun updateTabCounter() {
        tabCounterBadge.text = "${slotOrder.size}"
    }

    private fun openFindBar() {
        findBar.visibility = View.VISIBLE
        findInput.requestFocus()
    }

    private fun closeFindBar() {
        findBar.visibility = View.GONE
        findInput.setText("")
        findCount.text = ""
        webViews[activeSlot]?.clearMatches()
    }

    // ==================== APP LOCK / PRIVACY ====================

    private fun lockEnabled(): Boolean = prefs.getBoolean("app_lock", false)
    private fun secureEnabled(): Boolean = prefs.getBoolean("secure_window", false)

    private fun applySecureFlag() {
        if (secureEnabled()) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    private fun deviceIsSecure(): Boolean {
        val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        return km?.isDeviceSecure == true
    }

    private fun toggleAppLock() {
        if (lockEnabled()) {
            prefs.edit().putBoolean("app_lock", false).apply()
            toast("App lock off")
        } else if (!deviceIsSecure()) {
            toast("Set a screen lock (PIN / pattern / biometric) in Android settings first", true)
        } else {
            prefs.edit().putBoolean("app_lock", true).apply()
            toast("App lock on — asks after 30s in background")
        }
    }

    private fun toggleSecureWindow() {
        prefs.edit().putBoolean("secure_window", !secureEnabled()).apply()
        applySecureFlag()
        toast(if (secureEnabled()) "Screenshots & recents preview blocked" else "Screenshots allowed")
    }

    private fun buildLockOverlay(): FrameLayout {
        val overlay = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#09090B"))
            isClickable = true
            isFocusable = true
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        col.addView(TextView(this).apply {
            text = "🔒"
            textSize = 46f
            gravity = Gravity.CENTER
        })
        col.addView(TextView(this).apply {
            text = "$instanceDisplayName is locked"
            textSize = 16f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#F4F4F5"))
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, 0)
        })
        col.addView(TextView(this).apply {
            text = "Authenticate with device PIN, pattern or biometric"
            textSize = 12f
            setTextColor(Color.parseColor("#71717A"))
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, 0)
        })
        val unlockBtn = TextView(this).apply {
            text = "Unlock"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(dp(32), dp(11), dp(32), dp(11))
            background = gradientPill("#4F46E5", "#7C3AED", "#6366F1", 12, 1)
        }
        applyTouchInteractions(unlockBtn)
        unlockBtn.setOnClickListener { requestUnlock() }
        col.addView(
            unlockBtn,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(20) }
        )
        overlay.addView(
            col,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        )
        return overlay
    }

    private fun requestUnlock() {
        if (unlockInFlight) return
        val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        if (km == null || !km.isDeviceSecure) {
            unlockUi()
            return
        }
        @Suppress("DEPRECATION")
        val credentialIntent = km.createConfirmDeviceCredentialIntent(
            "$instanceDisplayName is locked",
            "Confirm it's you to continue"
        )
        if (credentialIntent == null) {
            unlockUi()
            return
        }
        try {
            unlockInFlight = true
            credentialLauncher.launch(credentialIntent)
        } catch (_: Exception) {
            unlockInFlight = false
            unlockUi()
        }
    }

    private fun unlockUi() {
        needsUnlock = false
        lockOverlay.visibility = View.GONE
        webViews[activeSlot]?.onResume()
    }

    // ==================== ENCRYPTED TAB VAULT ====================

    private fun migrateVault() {
        val slots = prefs.getString("slot_order", null)
            ?.split(",")?.mapNotNull { it.trim().toIntOrNull() } ?: return
        val editor = prefs.edit()
        for (slot in slots) {
            for (key in listOf("slot_email_$slot", "slot_note_$slot", "slot_totp_$slot")) {
                val raw = prefs.getString(key, "") ?: ""
                if (raw.isNotEmpty() && !VaultCrypto.isEncrypted(raw)) {
                    editor.putString(key, VaultCrypto.encrypt(raw))
                }
            }
        }
        editor.apply()
    }

    private fun getSlotName(slot: Int): String =
        prefs.getString("slot_name_$slot", "Account $slot")?.ifBlank { "Account $slot" } ?: "Account $slot"

    private fun getSlotEmail(slot: Int): String =
        VaultCrypto.decrypt(prefs.getString("slot_email_$slot", "") ?: "")

    private fun getSlotNote(slot: Int): String =
        VaultCrypto.decrypt(prefs.getString("slot_note_$slot", "") ?: "")

    private fun getSlotTotp(slot: Int): String =
        VaultCrypto.decrypt(prefs.getString("slot_totp_$slot", "") ?: "")

    private fun getSlotHomeUrl(slot: Int): String =
        prefs.getString("slot_home_$slot", "")?.trim()?.ifBlank { defaultUrl } ?: defaultUrl

    private fun saveSlotData(
        slot: Int,
        name: String,
        email: String,
        note: String,
        homeUrl: String? = null,
        totp: String? = null
    ) {
        val ed = prefs.edit()
            .putString("slot_name_$slot", name.ifBlank { "Account $slot" })
            .putString("slot_email_$slot", VaultCrypto.encrypt(email))
            .putString("slot_note_$slot", VaultCrypto.encrypt(note))
        if (totp != null) {
            val cleanTotp = totp.trim().replace(" ", "")
            if (cleanTotp.isEmpty()) ed.remove("slot_totp_$slot")
            else ed.putString("slot_totp_$slot", VaultCrypto.encrypt(cleanTotp))
        }
        if (homeUrl != null) {
            val cleaned = homeUrl.trim()
            if (cleaned.isEmpty() || cleaned == defaultUrl) {
                ed.remove("slot_home_$slot")
            } else {
                ed.putString("slot_home_$slot", resolveInput(cleaned))
            }
        }
        ed.apply()
    }

    private fun removeSlotPrefs(slot: Int) {
        prefs.edit()
            .remove("slot_name_$slot")
            .remove("slot_email_$slot")
            .remove("slot_note_$slot")
            .remove("slot_totp_$slot")
            .remove("slot_home_$slot")
            .remove("slot_color_$slot")
            .remove("slot_profile_$slot")
            .remove("slot_desktop_$slot")
            .remove("slot_ua_$slot")
            .remove("slot_zoom_$slot")
            .remove("slot_url_$slot")
            .remove("slot_hist_$slot")
            .remove("slot_last_ip_$slot")
            .apply()
    }

    // ==================== PROFILES (ISOLATION) ====================

    private fun multiProfile(): Boolean =
        runCatching { WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE) }.getOrDefault(false)

    private fun cookieManagerFor(slot: Int): android.webkit.CookieManager {
        return try {
            if (multiProfile()) {
                ProfileStore.getInstance().getProfile(getSlotProfileName(slot))?.cookieManager
                    ?: android.webkit.CookieManager.getInstance()
            } else {
                android.webkit.CookieManager.getInstance()
            }
        } catch (_: Exception) {
            android.webkit.CookieManager.getInstance()
        }
    }

    private fun clearStorageFor(slot: Int) {
        try {
            if (multiProfile()) {
                ProfileStore.getInstance().getProfile(getSlotProfileName(slot))?.webStorage?.deleteAllData()
            } else {
                android.webkit.WebStorage.getInstance().deleteAllData()
            }
        } catch (_: Exception) {
        }
    }

    private fun queueProfileDelete(name: String) {
        val set = (prefs.getStringSet("pending_profile_delete", emptySet()) ?: emptySet()).toMutableSet()
        set.add(name)
        prefs.edit().putStringSet("pending_profile_delete", set).apply()
    }

    private fun flushProfileDeletes() {
        if (!multiProfile()) return
        val pending = prefs.getStringSet("pending_profile_delete", emptySet()) ?: emptySet()
        if (pending.isEmpty()) return
        val remaining = mutableSetOf<String>()
        for (name in pending) {
            try {
                ProfileStore.getInstance().deleteProfile(name)
            } catch (_: Exception) {
                remaining.add(name)
            }
        }
        prefs.edit().putStringSet("pending_profile_delete", remaining).apply()
    }

    private fun generateFreshProfile(slot: Int) {
        val token = UUID.randomUUID().toString().replace("-", "").take(14)
        prefs.edit()
            .putString("slot_profile_$slot", "mm_${instanceTag}_s${slot}_$token")
            .putInt("slot_ua_$slot", SecureRandom().nextInt(mobileUserAgents.size))
            .apply()
    }

    private fun ensureSlotProfile(slot: Int) {
        if (!prefs.contains("slot_profile_$slot")) generateFreshProfile(slot)
    }

    private fun getSlotProfileName(slot: Int): String {
        ensureSlotProfile(slot)
        return prefs.getString("slot_profile_$slot", null) ?: "mm_${instanceTag}_s$slot"
    }

    private fun isSlotDesktop(slot: Int): Boolean = prefs.getBoolean("slot_desktop_$slot", false)

    private fun getSlotTextZoom(slot: Int): Int =
        prefs.getInt("slot_zoom_$slot", if (isSlotDesktop(slot)) 90 else 100)

    /** Real device Chromium UA with the "; wv" WebView marker stripped so Meta treats it as standard Chrome. */
    private val cleanChromeUa: String by lazy {
        val raw = runCatching { WebSettings.getDefaultUserAgent(this) }.getOrNull().orEmpty()
        if (raw.isBlank()) {
            mobileUserAgents[2]
        } else {
            raw.replace("; wv)", ")")
                .replace("; wv;", ";")
                .replace(Regex("\\sVersion/\\d+\\.\\d+"), "")
                .trim()
        }
    }

    private fun getSlotUserAgent(slot: Int): String {
        if (isSlotDesktop(slot)) return desktopUserAgent
        if (genuineIdentity()) return cleanChromeUa
        ensureSlotProfile(slot)
        return mobileUserAgents[prefs.getInt("slot_ua_$slot", 0).mod(mobileUserAgents.size)]
    }

    private fun slotColor(slot: Int): String {
        val saved = prefs.getString("slot_color_$slot", null)
        if (!saved.isNullOrBlank() && runCatching { Color.parseColor(saved) }.isSuccess) return saved
        return palette[(slot - 1).mod(palette.size)]
    }

    private fun setSlotColor(slot: Int, hex: String) {
        prefs.edit().putString("slot_color_$slot", hex).apply()
    }

    // ==================== SYSTEM VPN AUTO-DETECTION & ROUTING ====================

    private fun checkSystemVpnNow(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        return try {
            @Suppress("DEPRECATION")
            cm.allNetworks.any { network ->
                val caps = cm.getNetworkCapabilities(network)
                caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun startSystemVpnMonitor() {
        connectivityManager = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        isSystemVpnConnected = checkSystemVpnNow()

        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                vpnNetworks.add(network)
                isSystemVpnConnected = true
                mainHandler.post { syncNetworkRouting(silent = false) }
            }

            override fun onLost(network: Network) {
                vpnNetworks.remove(network)
                isSystemVpnConnected = vpnNetworks.isNotEmpty() || checkSystemVpnNow()
                mainHandler.post { syncNetworkRouting(silent = false) }
            }
        }
        vpnNetworkCallback = callback
        try {
            connectivityManager?.registerNetworkCallback(request, callback)
        } catch (_: Exception) {
        }
    }

    private fun isInternalProxyEnabled(): Boolean = !safeMode && prefs.getBoolean("internal_proxy_enabled", false)

    private fun getCustomProxyRule(): String = prefs.getString("custom_proxy_rule", "")?.trim() ?: ""

    private fun proxySupported(): Boolean =
        runCatching { WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE) }.getOrDefault(false)

    private fun normalizeProxy(raw: String): String? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        val withScheme = if (text.contains("://")) text else "http://$text"
        return try {
            val uri = Uri.parse(withScheme)
            val scheme = uri.scheme?.lowercase()
            if (scheme !in listOf("http", "https", "socks5")) return null
            if (uri.host.isNullOrBlank() || uri.port !in 1..65535) null else withScheme
        } catch (_: Exception) {
            null
        }
    }

    private fun syncNetworkRouting(silent: Boolean) {
        val sysVpn = isSystemVpnConnected
        val normalized = normalizeProxy(getCustomProxyRule())
        val wantProxy = isInternalProxyEnabled() && normalized != null

        updateNetworkPillUi()
        if (!proxySupported()) return

        try {
            if (!sysVpn && wantProxy && normalized != null) {
                val config = ProxyConfig.Builder().addProxyRule(normalized).build()
                ProxyController.getInstance().setProxyOverride(config, uiExecutor) {
                    if (!silent) toast("In-app proxy active")
                }
            } else {
                ProxyController.getInstance().clearProxyOverride(uiExecutor) {
                    if (!silent) {
                        toast(if (sysVpn) "System VPN detected — in-app proxy auto-OFF" else "Direct connection active")
                    }
                }
            }
        } catch (_: Exception) {
            if (!silent) toast("Proxy could not be applied")
        }
    }

    private fun updateNetworkPillUi() {
        val sysVpn = isSystemVpnConnected
        val proxyActive = !sysVpn && proxySupported() && isInternalProxyEnabled() &&
            normalizeProxy(getCustomProxyRule()) != null
        when {
            sysVpn -> {
                netPillRoot.background = gradientPill("#062E22", "#0D3B2E", "#10B981", 9, 1)
                netStatusDot.background = circleDrawable("#34D399")
                netStatusText.setTextColor(Color.parseColor("#6EE7B7"))
                netStatusText.text = "SYS VPN"
            }
            proxyActive -> {
                netPillRoot.background = gradientPill("#1E1B4B", "#312E81", "#6366F1", 9, 1)
                netStatusDot.background = circleDrawable("#818CF8")
                netStatusText.setTextColor(Color.parseColor("#C7D2FE"))
                netStatusText.text = "PROXY ON"
            }
            else -> {
                netPillRoot.background = strokedPill("#181820", "#32323D", 9, 1)
                netStatusDot.background = circleDrawable("#71717A")
                netStatusText.setTextColor(Color.parseColor("#A1A1AA"))
                netStatusText.text = "DIRECT"
            }
        }
    }

    private fun showNetworkControlDialog() {
        val sysVpn = isSystemVpnConnected
        val proxyRule = getCustomProxyRule()
        val proxyOn = isInternalProxyEnabled() && normalizeProxy(proxyRule) != null

        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val statusCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = if (sysVpn) gradientPill("#062E22", "#0F292E", "#10B981", 12, 1)
            else strokedPill("#18181D", "#2E2E38", 12, 1)
        }
        statusCard.addView(TextView(this).apply {
            text = when {
                sysVpn -> "System VPN connected (auto priority)"
                proxyOn -> "In-app proxy active"
                else -> "Direct network (Same IP warning)"
            }
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
        })
        statusCard.addView(TextView(this).apply {
            val lastIp = prefs.getString("slot_last_ip_$activeSlot", null)
            val ipHint = if (!lastIp.isNullOrBlank()) "\nLast checked IP on this slot: $lastIp" else ""
            text = when {
                sysVpn -> "System VPN carries all traffic. In-app proxy is off to avoid double-routing.$ipHint"
                proxyOn -> "Traffic goes through $proxyRule. Auto-disables when a system VPN turns on.$ipHint"
                else -> "Meta limits new sign-ups to 1–2 per IP. Switch VPN server or toggle Mobile Data Airplane Mode ON 5s -> OFF before creating a new account.$ipHint"
            }
            textSize = 11f
            setTextColor(Color.parseColor("#A1A1AA"))
            setPadding(0, dp(4), 0, 0)
        })
        body.addView(statusCard)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, dp(6))
        }
        val btnVpn = actionChip("VPN settings", "#A5B4FC", "#1E1B4B", "#4338CA")
        val btnIp = actionChip("Check live IP", "#34D399", "#022C22", "#065F46")
        (btnVpn.layoutParams as LinearLayout.LayoutParams).marginEnd = dp(5)
        (btnIp.layoutParams as LinearLayout.LayoutParams).marginStart = dp(5)
        btnRow.addView(btnVpn)
        btnRow.addView(btnIp)
        body.addView(btnRow)

        body.addView(TextView(this).apply {
            text = "Fallback proxy (host:port, socks5://host:port)"
            textSize = 11f
            setTextColor(Color.parseColor("#A1A1AA"))
            setPadding(0, dp(4), 0, dp(4))
        })
        val proxyInput = styledInput("127.0.0.1:8080", proxyRule)
        proxyInput.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        body.addView(proxyInput)

        var dialogRef: Dialog? = null
        dialogRef = showCard(
            title = "Network & VPN",
            content = body,
            buttons = listOf(
                DlgBtn("Close", "#A1A1AA"),
                DlgBtn("Disable", "#FCA5A5") {
                    prefs.edit().putBoolean("internal_proxy_enabled", false).apply()
                    syncNetworkRouting(silent = false)
                    webViews[activeSlot]?.reload()
                },
                DlgBtn("Enable", "#34D399", dismiss = false) {
                    val entered = proxyInput.text.toString().trim()
                    if (normalizeProxy(entered) == null) {
                        toast("Invalid proxy. Use host:port or socks5://host:port")
                    } else {
                        prefs.edit()
                            .putString("custom_proxy_rule", entered)
                            .putBoolean("internal_proxy_enabled", true)
                            .apply()
                        syncNetworkRouting(silent = false)
                        webViews[activeSlot]?.reload()
                        dialogRef?.dismiss()
                    }
                }
            )
        )

        btnVpn.setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_VPN_SETTINGS))
            } catch (_: Exception) {
                toast("Open VPN from Quick Settings")
            }
        }
        btnIp.setOnClickListener { checkLiveIpInfo() }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun checkLiveIpInfo() {
        toast("Checking live connection...")
        destroyActiveIpProbe()
        val probe = try {
            WebView(this)
        } catch (_: Exception) {
            toast("WebView unavailable")
            return
        }
        activeIpProbe = probe
        probe.settings.javaScriptEnabled = true
        val finished = AtomicBoolean(false)
        val targetSlot = activeSlot

        fun complete(message: String?) {
            if (!finished.compareAndSet(false, true)) return
            mainHandler.post {
                if (activeIpProbe === probe) activeIpProbe = null
                runCatching {
                    probe.stopLoading()
                    probe.destroy()
                }
                if (isFinishing || isDestroyed) return@post
                if (message == null) toast("Unable to fetch IP info") else {
                    showCard("Connection & IP check", message = message)
                }
            }
        }

        probe.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                view?.evaluateJavascript("document.body.innerText") { raw ->
                    try {
                        val text = JSONTokener(raw ?: "null").nextValue() as? String
                        val json = JSONObject(text ?: "{}")
                        if (!json.optBoolean("success", true)) {
                            complete(null)
                            return@evaluateJavascript
                        }
                        val ip = json.optString("ip", "?")
                        val collidingSlots = slotOrder.filter { s ->
                            s != targetSlot && prefs.getString("slot_last_ip_$s", "") == ip
                        }.map { getSlotName(it) }

                        if (ip.isNotBlank() && ip != "?") {
                            prefs.edit().putString("slot_last_ip_$targetSlot", ip).apply()
                        }

                        val mode = when {
                            isSystemVpnConnected -> "System VPN"
                            isInternalProxyEnabled() && normalizeProxy(getCustomProxyRule()) != null -> "In-app proxy"
                            else -> "Direct"
                        }
                        val isp = json.optJSONObject("connection")?.optString("isp", "") ?: ""
                        val warning = if (collidingSlots.isNotEmpty()) {
                            "\n\n⚠️ IP Collision Warning: This exact IP ($ip) was also used by ${collidingSlots.joinToString(", ")}. Rotate IP/VPN before creating a new account."
                        } else {
                            "\n\n✅ Unique IP: Not recorded on any other account slot."
                        }
                        complete(
                            listOf(
                                "Account: ${getSlotName(targetSlot)}",
                                "Mode: $mode",
                                "IP: $ip",
                                "Country: ${json.optString("country", "?")} (${json.optString("country_code", "??")})",
                                "City: ${json.optString("city", "?")}",
                                "ISP: $isp"
                            ).joinToString("\n") + warning
                        )
                    } catch (_: Exception) {
                        complete(null)
                    }
                }
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                if (request?.isForMainFrame == true) complete(null)
            }
        }
        mainHandler.postDelayed({ complete(null) }, 12_000)
        probe.loadUrl(ipCheckUrl)
    }

    private fun destroyActiveIpProbe() {
        activeIpProbe?.let { probe ->
            activeIpProbe = null
            runCatching {
                probe.stopLoading()
                probe.destroy()
            }
        }
    }

    // ==================== UI KIT ====================

    private fun toast(message: String, long: Boolean = false) {
        if (isFinishing || isDestroyed) return
        Toast.makeText(this, message, if (long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()
    }

    private fun dp(value: Float): Int = (value * resources.displayMetrics.density).toInt()
    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun strokedPill(fillHex: String, strokeHex: String, radiusDp: Int, strokeDp: Int): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(Color.parseColor(fillHex))
            setStroke(dp(strokeDp), Color.parseColor(strokeHex))
        }
    }

    private fun gradientPill(startHex: String, endHex: String, strokeHex: String, radiusDp: Int, strokeDp: Int): GradientDrawable {
        return GradientDrawable(
            GradientDrawable.Orientation.LEFT_RIGHT,
            intArrayOf(Color.parseColor(startHex), Color.parseColor(endHex))
        ).apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setStroke(dp(strokeDp), Color.parseColor(strokeHex))
        }
    }

    private fun circleDrawable(colorHex: String): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor(colorHex))
        }
    }

    private fun blendColors(baseHex: String, tintHex: String, ratio: Float): Int {
        val base = Color.parseColor(baseHex)
        val tint = Color.parseColor(tintHex)
        val inv = 1f - ratio
        val r = (Color.red(base) * inv + Color.red(tint) * ratio).toInt()
        val g = (Color.green(base) * inv + Color.green(tint) * ratio).toInt()
        val b = (Color.blue(base) * inv + Color.blue(tint) * ratio).toInt()
        return Color.rgb(r, g, b)
    }

    private fun darker(hex: String, factor: Float): String {
        val c = Color.parseColor(hex)
        val r = (Color.red(c) * factor).toInt()
        val g = (Color.green(c) * factor).toInt()
        val b = (Color.blue(c) * factor).toInt()
        return String.format("#%02X%02X%02X", r, g, b)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun applyTouchInteractions(v: View) {
        v.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN ->
                    v.animate().scaleX(0.95f).scaleY(0.95f).alpha(0.85f).setDuration(60).start()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                    v.animate().scaleX(1.0f).scaleY(1.0f).alpha(1.0f).setDuration(120).start()
            }
            false
        }
    }

    private fun createIconChip(symbol: String, textSp: Float, marginStartDp: Int, sizeDp: Int = 32): TextView {
        val view = TextView(this).apply {
            text = symbol
            textSize = textSp
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#D4D4D8"))
            gravity = Gravity.CENTER
            background = strokedPill("#16161E", "#2A2A35", 9, 1)
            layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp)).apply {
                if (marginStartDp > 0) marginStart = dp(marginStartDp)
            }
        }
        applyTouchInteractions(view)
        return view
    }

    private fun actionChip(label: String, textHex: String, fillHex: String, strokeHex: String): TextView {
        val chip = TextView(this).apply {
            text = label
            textSize = 11.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor(textHex))
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(9), dp(10), dp(9))
            background = strokedPill(fillHex, strokeHex, 10, 1)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        applyTouchInteractions(chip)
        return chip
    }

    private fun styledInput(hintText: String, value: String): EditText {
        return EditText(this).apply {
            hint = hintText
            setText(value)
            textSize = 13f
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#52525B"))
            setSingleLine(true)
            background = strokedPill("#0B0B0F", "#2E2E38", 10, 1)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setSelection(text.length)
        }
    }

    private fun fieldLabel(text: String): TextView {
        return TextView(this).apply {
            this.text = text
            textSize = 11.5f
            setTextColor(Color.parseColor("#8B8B96"))
            setPadding(dp(2), dp(10), 0, dp(4))
        }
    }

    private fun showCard(
        title: String,
        message: String? = null,
        content: View? = null,
        buttons: List<DlgBtn> = listOf(DlgBtn("Close", "#A1A1AA")),
        bottom: Boolean = false
    ): Dialog {
        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), if (bottom) dp(10) else dp(16), dp(18), if (bottom) dp(22) else dp(8))
            background = if (bottom) {
                GradientDrawable().apply {
                    setColor(Color.parseColor("#13131A"))
                    val r = dp(22).toFloat()
                    cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
                    setStroke(dp(1), Color.parseColor("#2A2A35"))
                }
            } else {
                strokedPill("#13131A", "#2A2A35", 20, 1)
            }
        }
        if (bottom) {
            val handle = View(this).apply {
                background = strokedPill("#3F3F46", "#3F3F46", 4, 0)
                layoutParams = LinearLayout.LayoutParams(dp(36), dp(4)).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    bottomMargin = dp(10)
                }
            }
            card.addView(handle)
        }
        card.addView(TextView(this).apply {
            text = title
            textSize = 15.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#F4F4F5"))
        })
        if (!message.isNullOrBlank()) {
            card.addView(TextView(this).apply {
                text = message
                textSize = 12.5f
                setTextColor(Color.parseColor("#A1A1AA"))
                setLineSpacing(0f, 1.15f)
                setPadding(0, dp(8), 0, 0)
                setTextIsSelectable(true)
            })
        }
        if (content != null) {
            card.addView(
                content,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(10) }
            )
        }
        if (buttons.isNotEmpty()) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
                setPadding(0, dp(10), 0, 0)
            }
            for (b in buttons) {
                val btn = TextView(this).apply {
                    text = b.text
                    textSize = 12.5f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.parseColor(b.color))
                    setPadding(dp(14), dp(10), dp(14), dp(10))
                }
                applyTouchInteractions(btn)
                btn.setOnClickListener {
                    if (b.dismiss) dialog.dismiss()
                    b.onClick()
                }
                row.addView(btn)
            }
            card.addView(row)
        }

        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(card)
        }
        dialog.setContentView(scroll)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            if (bottom) {
                setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                setGravity(Gravity.BOTTOM)
                setWindowAnimations(android.R.style.Animation_InputMethod)
            } else {
                setLayout((resources.displayMetrics.widthPixels * 0.92f).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
                setGravity(Gravity.CENTER)
            }
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        if (isFinishing || isDestroyed) return dialog
        openDialogs.add(dialog)
        dialog.setOnDismissListener { openDialogs.remove(dialog) }
        try {
            dialog.show()
        } catch (t: Throwable) {
            openDialogs.remove(dialog)
            CrashGuard.softLog(prefs, "dialog-show", t)
        }
        return dialog
    }

    private fun confirmCard(title: String, message: String, yes: String, danger: Boolean = false, onYes: () -> Unit) {
        showCard(
            title = title,
            message = message,
            buttons = listOf(
                DlgBtn("Cancel", "#A1A1AA"),
                DlgBtn(yes, if (danger) "#FCA5A5" else "#A5B4FC") { onYes() }
            )
        )
    }

    private fun buildTile(act: Act, onTap: () -> Unit): View {
        val tile = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(4), dp(7), dp(4), dp(7))
            background = when {
                act.danger -> strokedPill("#2A1417", "#7F1D1D", 14, 1)
                act.active -> gradientPill("#312E81", "#4C1D95", "#6366F1", 14, 1)
                else -> strokedPill("#1A1A22", "#2B2B36", 14, 1)
            }
            layoutParams = LinearLayout.LayoutParams(0, dp(72), 1f).apply {
                setMargins(dp(4), dp(4), dp(4), dp(4))
            }
        }
        tile.addView(TextView(this).apply {
            text = act.icon
            textSize = 20f
            gravity = Gravity.CENTER
        })
        tile.addView(TextView(this).apply {
            text = act.label
            textSize = 10.5f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(Color.parseColor(if (act.danger) "#FCA5A5" else "#E4E4E7"))
            setPadding(0, dp(3), 0, 0)
        })
        applyTouchInteractions(tile)
        tile.setOnClickListener { onTap() }
        return tile
    }

    private fun showSheet(title: String, acts: List<Act>) {
        val grid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        var dialog: Dialog? = null
        for (rowActs in acts.chunked(3)) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for (a in rowActs) {
                row.addView(buildTile(a) {
                    dialog?.dismiss()
                    a.onClick()
                })
            }
            repeat(3 - rowActs.size) {
                row.addView(View(this).apply {
                    layoutParams = LinearLayout.LayoutParams(0, dp(72), 1f).apply {
                        setMargins(dp(4), dp(4), dp(4), dp(4))
                    }
                })
            }
            grid.addView(row)
        }
        dialog = showCard(title = title, content = grid, buttons = emptyList(), bottom = true)
    }

    // ==================== TABS & HEADER ====================

    private fun loadSavedSlots() {
        val raw = prefs.getString("slot_order", null)
        slotOrder.clear()
        if (!raw.isNullOrBlank()) {
            raw.split(",").mapNotNull { it.trim().toIntOrNull() }.filter { it > 0 }.distinct()
                .forEach { slotOrder.add(it) }
        }
        if (slotOrder.isEmpty()) {
            slotOrder.addAll(listOf(1, 2, 3))
            saveSlotOrder()
        }
        val savedActive = prefs.getInt("active_slot", slotOrder.first())
        activeSlot = if (slotOrder.contains(savedActive)) savedActive else slotOrder.first()
    }

    private fun saveSlotOrder() {
        prefs.edit().putString("slot_order", slotOrder.joinToString(",")).apply()
    }

    private fun updateNavState() {
        val wv = webViews[activeSlot]
        val canBack = wv?.canGoBack() == true
        val canFwd = wv?.canGoForward() == true
        val loading = slotLoading[activeSlot] == true

        btnBack.alpha = if (canBack) 1.0f else 0.35f
        btnBack.isEnabled = canBack

        btnForward.alpha = if (canFwd) 1.0f else 0.35f
        btnForward.isEnabled = canFwd

        btnReloadStop.text = if (loading) "✕" else "↻"
        btnReloadStop.setTextColor(Color.parseColor(if (loading) "#FCA5A5" else "#D4D4D8"))
    }

    private fun hostOf(url: String?): String? {
        if (url.isNullOrBlank()) return null
        return try {
            Uri.parse(url).host?.removePrefix("www.")
        } catch (_: Exception) {
            null
        }
    }

    private fun updateHeaderInfo(slot: Int, statusOverride: String? = null) {
        activeTitleView.text = getSlotName(slot)
        val savedMail = getSlotEmail(slot)
        val hasCreds = savedMail.isNotBlank() || getSlotNote(slot).isNotBlank() || getSlotTotp(slot).isNotBlank()
        val modeTag = if (isSlotDesktop(slot)) "Desktop" else instanceDisplayName
        val currentUrl = webViews[slot]?.url
        val host = hostOf(currentUrl)
        val lockIcon = when {
            currentUrl == null -> ""
            currentUrl.startsWith("https://") -> "🔒 "
            currentUrl.startsWith("http://") -> "⚠️ "
            else -> ""
        }

        btnQuickCopy.visibility = if (hasCreds) View.VISIBLE else View.GONE
        activeSubtitleView.text = when {
            !statusOverride.isNullOrBlank() -> statusOverride
            savedMail.isNotBlank() && host != null -> "$savedMail • $lockIcon$host"
            savedMail.isNotBlank() -> "$savedMail • $modeTag"
            host != null -> "$lockIcon$host • $modeTag"
            else -> "$modeTag • Tap for URL"
        }
    }

    private fun addAccountTab(slot: Int) {
        val tabRoot = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(11), 0, dp(12), 0)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(34))
                .apply { marginEnd = dp(7) }
        }
        val statusDot = View(this).apply {
            background = circleDrawable("#4A4A58")
            layoutParams = LinearLayout.LayoutParams(dp(7), dp(7)).apply { marginEnd = dp(6) }
        }
        val labelView = TextView(this).apply {
            text = getSlotName(slot)
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#71717A"))
            maxLines = 1
        }
        val badgeView = TextView(this).apply {
            text = "PC"
            textSize = 8.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#E4E4E7"))
            setPadding(dp(4), dp(1), dp(4), dp(1))
            background = strokedPill("#272730", "#3F3F46", 5, 1)
            visibility = if (isSlotDesktop(slot)) View.VISIBLE else View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(5) }
        }
        tabRoot.addView(statusDot)
        tabRoot.addView(labelView)
        tabRoot.addView(badgeView)
        applyTouchInteractions(tabRoot)

        tabRoot.setOnClickListener { switchAccount(slot, forceNewLoad = false) }
        tabRoot.setOnLongClickListener {
            showTabPowerMenu(slot)
            true
        }

        slotTabViews[slot] = TabHolder(tabRoot, statusDot, labelView, badgeView)
        accountBar.addView(tabRoot)
    }

    private fun highlightActiveTab(slot: Int) {
        updateHeaderInfo(slot)
        val activeHex = slotColor(slot)
        val activeColor = Color.parseColor(activeHex)
        accentLine.setBackgroundColor(activeColor)
        pageProgress.progressTintList = ColorStateList.valueOf(activeColor)
        topBar.setBackgroundColor(blendColors("#0F0F14", activeHex, 0.08f))

        slotTabViews.forEach { (id, holder) ->
            val accent = slotColor(id)
            val loggedIn = hasSession(id)
            holder.badge.visibility = if (isSlotDesktop(id)) View.VISIBLE else View.GONE
            val h = slotHealthMap[id]
            val degraded = h != null && h.state in setOf("STUCK_SEND", "TASKS_FAILED", "STALE", "RESPONSE_ERROR")
            val working = h != null && h.activeTasks > 0
            if (id == slot) {
                holder.root.background = gradientPill(darker(accent, 0.50f), darker(accent, 0.78f), accent, 17, 1)
                holder.label.setTextColor(Color.WHITE)
                holder.dot.background = circleDrawable(
                    when {
                        degraded -> "#F59E0B"
                        working -> "#22D3EE"
                        loggedIn -> "#34D399"
                        else -> "#FFFFFF"
                    }
                )
            } else {
                holder.root.background = strokedPill("#13131A", "#272732", 17, 1)
                holder.label.setTextColor(Color.parseColor("#8B8B98"))
                holder.dot.background = circleDrawable(
                    when {
                        degraded -> "#F59E0B"
                        working -> "#22D3EE"
                        loggedIn -> "#34D399"
                        webViews.containsKey(id) -> accent
                        else -> "#4A4A58"
                    }
                )
            }
        }
        slotTabViews[slot]?.let { holder ->
            accountScroll.post { accountScroll.smoothScrollTo((holder.root.left - dp(48)).coerceAtLeast(0), 0) }
        }
    }

    private fun createNewSlots(count: Int, switchToLast: Boolean) {
        if (slotOrder.size + count > maxTabs) {
            toast("Account limit is $maxTabs")
            return
        }
        var lastSlot = activeSlot
        repeat(count) {
            val nextSlot = (slotOrder.maxOrNull() ?: 0) + 1
            slotOrder.add(nextSlot)
            generateFreshProfile(nextSlot)
            addAccountTab(nextSlot)
            lastSlot = nextSlot
        }
        saveSlotOrder()
        updateTabCounter()
        highlightActiveTab(activeSlot)
        if (switchToLast) {
            switchAccount(lastSlot, forceNewLoad = true, recreateSlot = true)
            accountScroll.post { accountScroll.fullScroll(View.FOCUS_RIGHT) }
        }
    }

    private fun duplicateSlot(sourceSlot: Int) {
        if (slotOrder.size >= maxTabs) {
            toast("Account limit is $maxTabs")
            return
        }
        val nextSlot = (slotOrder.maxOrNull() ?: 0) + 1
        slotOrder.add(nextSlot)
        generateFreshProfile(nextSlot)
        saveSlotData(
            nextSlot,
            "${getSlotName(sourceSlot)} Copy",
            getSlotEmail(sourceSlot),
            getSlotNote(sourceSlot),
            getSlotHomeUrl(sourceSlot),
            getSlotTotp(sourceSlot)
        )
        setSlotColor(nextSlot, slotColor(sourceSlot))
        prefs.edit()
            .putBoolean("slot_desktop_$nextSlot", isSlotDesktop(sourceSlot))
            .putInt("slot_zoom_$nextSlot", getSlotTextZoom(sourceSlot))
            .apply()
        val currentUrl = webViews[sourceSlot]?.url
        if (!currentUrl.isNullOrBlank() && currentUrl.startsWith("http")) {
            prefs.edit().putString("slot_url_$nextSlot", currentUrl).apply()
        }
        addAccountTab(nextSlot)
        saveSlotOrder()
        updateTabCounter()
        switchAccount(nextSlot, forceNewLoad = false)
        toast("Duplicated with fresh isolated session")
    }

    private fun restoreLastClosedTab() {
        val snap = lastClosedTab ?: return
        if (slotOrder.size >= maxTabs) {
            toast("Account limit is $maxTabs")
            return
        }
        lastClosedTab = null
        val nextSlot = (slotOrder.maxOrNull() ?: 0) + 1
        slotOrder.add(nextSlot)
        generateFreshProfile(nextSlot)
        saveSlotData(nextSlot, snap.name, snap.email, snap.note, snap.homeUrl, snap.totp)
        if (!snap.colorHex.isNullOrBlank()) setSlotColor(nextSlot, snap.colorHex)
        prefs.edit()
            .putBoolean("slot_desktop_$nextSlot", snap.desktop)
            .putInt("slot_zoom_$nextSlot", snap.zoom)
            .apply()
        if (!snap.lastUrl.isNullOrBlank() && snap.lastUrl.startsWith("http")) {
            prefs.edit().putString("slot_url_$nextSlot", snap.lastUrl).apply()
        }
        addAccountTab(nextSlot)
        saveSlotOrder()
        updateTabCounter()
        switchAccount(nextSlot, forceNewLoad = false)
        toast("Restored ${snap.name}")
    }

    private fun showBatchAddDialog() {
        fun batch(n: Int) = DlgBtn("+$n", "#A5B4FC") {
            createNewSlots(n, switchToLast = true)
            toast("Added $n isolated accounts")
        }
        showCard(
            title = "Batch create accounts",
            message = "Each account gets its own isolated cookies, storage and login session (${slotOrder.size}/$maxTabs used).",
            buttons = listOf(DlgBtn("Cancel", "#A1A1AA"), batch(3), batch(5), batch(10))
        )
    }

    private fun showTabOverviewDialog() {
        val listCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        var dlg: Dialog? = null
        listCol.addView(TextView(this).apply {
            text = "🟢 session stored   •   ⚪ signed out   •   long-press to edit"
            textSize = 10.5f
            setTextColor(Color.parseColor("#71717A"))
            setPadding(dp(2), 0, 0, dp(8))
        })
        for (slot in slotOrder) {
            val isCurrent = slot == activeSlot
            val isHot = webViews.containsKey(slot)
            val accent = slotColor(slot)
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = if (isCurrent) {
                    gradientPill(darker(accent, 0.45f), darker(accent, 0.7f), accent, 12, 1)
                } else {
                    strokedPill("#181820", "#2A2A35", 12, 1)
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(6) }
            }
            val dot = View(this).apply {
                background = circleDrawable(if (hasSession(slot)) "#34D399" else if (isHot) accent else "#52525B")
                layoutParams = LinearLayout.LayoutParams(dp(9), dp(9)).apply { marginEnd = dp(10) }
            }
            val info = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            info.addView(TextView(this).apply {
                text = getSlotName(slot) + if (isSlotDesktop(slot)) "  [PC]" else ""
                textSize = 13f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.WHITE)
                maxLines = 1
            })
            val sub = hostOf(webViews[slot]?.url ?: prefs.getString("slot_url_$slot", null))
                ?: hostOf(getSlotHomeUrl(slot))
                ?: "Ready"
            val mail = getSlotEmail(slot)
            info.addView(TextView(this).apply {
                text = if (mail.isNotBlank()) "$mail • $sub" else sub
                textSize = 11f
                setTextColor(Color.parseColor("#A1A1AA"))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            val stateLabel = TextView(this).apply {
                text = when {
                    isCurrent -> "ACTIVE"
                    isHot -> "WARM"
                    else -> "SLEEP"
                }
                textSize = 9.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor(if (isCurrent) "#FFFFFF" else "#71717A"))
            }
            row.addView(dot)
            row.addView(info)
            row.addView(stateLabel)
            applyTouchInteractions(row)
            row.setOnClickListener {
                dlg?.dismiss()
                switchAccount(slot, forceNewLoad = false)
            }
            row.setOnLongClickListener {
                dlg?.dismiss()
                showTabPowerMenu(slot)
                true
            }
            listCol.addView(row)
        }
        dlg = showCard(
            title = "All accounts (${slotOrder.size}/$maxTabs)",
            content = listCol,
            buttons = listOf(
                DlgBtn("Close", "#A1A1AA"),
                DlgBtn("+ New account", "#34D399") { createNewSlots(1, switchToLast = true) }
            )
        )
    }

    private fun showUrlBarDialog() {
        val slot = activeSlot
        val homeUrl = getSlotHomeUrl(slot)
        val currentUrl = webViews[slot]?.url ?: homeUrl

        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val input = styledInput("Search or type a URL", currentUrl)
        input.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        input.imeOptions = EditorInfo.IME_ACTION_GO
        input.setSelectAllOnFocus(true)
        body.addView(input)

        val quickRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, 0)
        }
        val btnClear = actionChip("Clear", "#E4E4E7", "#1A1A22", "#2E2E38")
        val btnCopy = actionChip("Copy URL", "#A5B4FC", "#1E1B4B", "#4338CA")
        val btnHome = actionChip("Account Home", "#34D399", "#022C22", "#065F46")
        (btnClear.layoutParams as LinearLayout.LayoutParams).marginEnd = dp(4)
        (btnCopy.layoutParams as LinearLayout.LayoutParams).apply { marginStart = dp(4); marginEnd = dp(4) }
        (btnHome.layoutParams as LinearLayout.LayoutParams).marginStart = dp(4)
        quickRow.addView(btnClear)
        quickRow.addView(btnCopy)
        quickRow.addView(btnHome)
        body.addView(quickRow)

        var dialogRef: Dialog? = null
        fun submitUrl() {
            val target = input.text.toString().trim()
            if (target.isNotEmpty()) {
                dialogRef?.dismiss()
                loadGuarded(slot, resolveInput(target))
            }
        }

        input.setOnEditorActionListener { _, actionId, event ->
            if (actionId == EditorInfo.IME_ACTION_GO ||
                (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
            ) {
                submitUrl()
                true
            } else {
                false
            }
        }

        dialogRef = showCard(
            title = "Go to (${getSlotName(slot)})",
            content = body,
            buttons = listOf(
                DlgBtn("Cancel", "#A1A1AA"),
                DlgBtn("Go", "#34D399", dismiss = false) { submitUrl() }
            )
        )

        btnClear.setOnClickListener {
            input.setText("")
            input.requestFocus()
        }
        btnCopy.setOnClickListener {
            val text = input.text.toString().trim()
            if (text.isNotEmpty()) copyToClipboard("Page URL", text)
        }
        btnHome.setOnClickListener {
            dialogRef?.dismiss()
            webViews[slot]?.loadUrl(homeUrl)
        }
    }

    private fun resolveInput(text: String): String {
        val t = text.trim()
        return when {
            t.startsWith("http://") || t.startsWith("https://") -> t
            t.contains(" ") || !t.contains(".") -> "https://duckduckgo.com/?q=" + Uri.encode(t)
            else -> "https://$t"
        }
    }

    // ==================== TOOLS MENU ====================

    private fun showAllToolsMenu() {
        val slot = activeSlot
        val desktop = isSlotDesktop(slot)
        val savedMail = getSlotEmail(slot)
        val savedNote = getSlotNote(slot)
        val totpPair = TotpAuth.generate(getSlotTotp(slot))
        val zoom = getSlotTextZoom(slot)

        val acts = mutableListOf<Act>()
        acts += Act("🌐", "Network & VPN") { showNetworkControlDialog() }
        acts += Act("🧭", "Sign-Up Helper") { showMetaSignupAssistant() }
        acts += Act("🔎", "Find in page") { openFindBar() }
        acts += Act("⌘", "Palette") { showCommandPalette() }
        val pageUrlNow = webViews[slot]?.url
        val savedNow = isBookmarked(pageUrlNow)
        acts += Act(if (savedNow) "★" else "☆", if (savedNow) "Saved" else "Save page", active = savedNow) { toggleBookmark() }
        acts += Act("🕘", "History") { showHistoryList() }
        acts += Act("⭐", "Saved pages") { showBookmarkList() }
        acts += Act("🩺", "Health") { showHealthCenter() }
        acts += Act("🎬", "Video tools") { showVideoTools() }
        acts += Act("🔑", "Fill login / 2FA") { autofillLogin(slot) }
        if (totpPair != null) {
            acts += Act("🔢", "2FA: ${totpPair.first}") {
                copyToClipboard("2FA Code", totpPair.first, sensitive = true)
            }
        }
        acts += Act("⇄", "Last account") { switchToLastAccount() }
        acts += Act("◀", "Move left") { moveAccount(slot, -1) }
        acts += Act("▶", "Move right") { moveAccount(slot, 1) }
        acts += Act("🛡", "Muse-only lock", active = museOnly()) { toggleMuseOnly() }
        acts += Act("🪪", "Chrome Clean UA", active = genuineIdentity()) { toggleGenuineIdentity() }
        acts += Act("⚡", "Heal / Reconnect") { softHealSlot(slot, "tools-menu", forceWsReset = true, notifyUser = true) }
        acts += Act("🔄", "Clean reload") { cleanReloadSlotKeepingDraft(slot) }
        acts += Act("📐", "Mobile layout fix", active = mobileLayoutFixEnabled()) { toggleMobileLayoutFix() }
        acts += Act("🤖", "Auto-heal stuck", active = autoHealEnabled()) { toggleAutoHeal() }
        acts += Act("🔋", "Background engine", active = keepAliveEnabled()) { toggleKeepAlive() }
        acts += Act("🔔", "Muse alerts", active = nativeNotificationsEnabled()) { toggleNativeNotifications() }
        acts += Act("↵", "Enter = newline", active = enterNewlineEnabled()) { toggleEnterNewline() }
        acts += Act("⚡", "Battery unrestricted", active = isIgnoringBatteryOptimizations()) { requestBatteryExemption() }
        acts += Act("🛠", "Setup check") { showEngineSetupCard() }
        acts += Act("📥", "Downloads") { showDownloadsManager() }
        acts += Act("🔄", "Reload all") {
            webViews.values.toList().forEach { runCatching { it.reload() } }
            toast("Reloading ${webViews.size} accounts")
        }
        acts += Act("🚪", "Sign out all", danger = true) {
            confirmCard("Sign out of every account?", "Clears cookies and site data for all accounts. Saved credentials stay.", "Sign out all", danger = true) {
                signOutAllAccounts()
            }
        }
        acts += Act("👋", "Welcome tour") { showWelcomeStep(0) }
        acts += Act("🏠", "Account home") { webViews[slot]?.loadUrl(getSlotHomeUrl(slot)) }
        acts += Act("🔗", "Open URL") { showUrlBarDialog() }
        acts += Act(if (desktop) "📱" else "🖥", if (desktop) "Mobile view" else "Desktop view") {
            prefs.edit().putBoolean("slot_desktop_$slot", !desktop).remove("slot_zoom_$slot").apply()
            switchAccount(slot, forceNewLoad = false, recreateSlot = true)
        }
        acts += Act("🔠", "Text size $zoom%") { cycleTextZoom(slot) }
        acts += Act("📤", "Share link") { shareCurrentUrl() }
        acts += Act("🦁", "Open in Brave / Via") { openInExternalBrowser() }
        acts += Act("📋", "Copy link") {
            webViews[slot]?.url?.let { copyToClipboard("Page URL", it) }
        }
        acts += Act("🗂", "Edit account") { showTabPowerMenu(slot) }
        acts += Act("📑", "Duplicate account") { duplicateSlot(slot) }
        acts += Act("📚", "All accounts (${slotOrder.size})") { showTabOverviewDialog() }
        acts += Act("📌", "Pin shortcut") { pinHomeShortcut(slot) }
        acts += Act("➕", "Batch add") { showBatchAddDialog() }
        if (lastClosedTab != null) {
            acts += Act("↩️", "Undo close") { restoreLastClosedTab() }
        }
        if (savedMail.isNotBlank()) {
            acts += Act("✉️", "Copy email") { copyToClipboard("Account Email", savedMail) }
        }
        if (savedNote.isNotBlank()) {
            acts += Act("🔐", "Copy password") { copyToClipboard("Account Password", savedNote, sensitive = true) }
        }
        acts += Act("💾", "Backup / restore") { showBackupDialog() }
        acts += Act("🔒", "App lock", active = lockEnabled()) { toggleAppLock() }
        acts += Act("🙈", "Block screen", active = secureEnabled()) { toggleSecureWindow() }
        acts += Act("🍪", "Clear cookies") {
            confirmCard("Clear cookies & site data?", "Signs you out of sites in ${getSlotName(slot)} only.", "Clear") {
                cookieManagerFor(slot).removeAllCookies(null)
                cookieManagerFor(slot).flush()
                clearStorageFor(slot)
                webViews[slot]?.reload()
                highlightActiveTab(activeSlot)
                toast("Cookies & site data cleared")
            }
        }
        acts += Act("♻️", "Reset account", danger = true) {
            confirmCard("Reset ${getSlotName(slot)}?", "Creates a brand-new isolated profile. Logins in this account are lost.", "Reset", danger = true) {
                resetSlot(slot)
            }
        }
        showSheet("${getSlotName(slot)} • $instanceDisplayName", acts)
    }

    private fun cycleTextZoom(slot: Int) {
        val current = getSlotTextZoom(slot)
        val next = textZoomSteps[(textZoomSteps.indexOf(current) + 1).mod(textZoomSteps.size)]
        prefs.edit().putInt("slot_zoom_$slot", next).apply()
        webViews[slot]?.settings?.textZoom = next
        toast("Text size $next%")
    }

    private fun shareCurrentUrl() {
        val url = webViews[activeSlot]?.url ?: return
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, url)
        }
        try {
            startActivity(Intent.createChooser(send, "Share link"))
        } catch (_: Exception) {
            toast("Nothing can share this link")
        }
    }

    private fun openInBraveOrVia(url: String) {
        val candidates = listOf(
            "Brave" to "com.brave.browser",
            "Via" to "mark.via.gp",
            "Via" to "mark.via"
        )
        val installed = candidates.filter { (_, pkg) ->
            Intent(Intent.ACTION_VIEW, Uri.parse(url)).setPackage(pkg)
                .resolveActivity(packageManager) != null
        }.distinctBy { it.first }

        fun launchPkg(pkg: String) {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                setPackage(pkg)
            }
            startActivity(intent)
        }

        when {
            installed.size == 1 -> {
                runCatching { launchPkg(installed.first().second) }
                    .onFailure { openBrowserChooser(url) }
            }
            installed.size > 1 -> {
                showCard(
                    title = "Open in Browser",
                    message = "Select Brave or Via browser:",
                    buttons = listOf(
                        DlgBtn("Cancel", "#A1A1AA"),
                        DlgBtn(installed[0].first, "#F59E0B") { launchPkg(installed[0].second) },
                        DlgBtn(installed[1].first, "#34D399") { launchPkg(installed[1].second) }
                    )
                )
            }
            else -> openBrowserChooser(url)
        }
    }

    private fun openBrowserChooser(url: String) {
        try {
            val viewIntent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
            startActivity(Intent.createChooser(viewIntent, "Open with Brave or Via"))
        } catch (_: Exception) {
            toast("No browser found")
        }
    }

    private fun openInExternalBrowser() {
        val url = webViews[activeSlot]?.url ?: defaultUrl
        openInBraveOrVia(url)
    }

    private fun copyToClipboard(label: String, text: String, sensitive: Boolean = false) {
        val cb = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        val clip = ClipData.newPlainText(label, text)
        if (sensitive && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            clip.description.extras = PersistableBundle().apply {
                putBoolean("android.content.extra.IS_SENSITIVE", true)
            }
        }
        cb.setPrimaryClip(clip)
        if (sensitive) {
            toast("Copied — clipboard clears in 45s")
            mainHandler.postDelayed({
                try {
                    if (cb.primaryClipDescription?.label == label) {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                            cb.clearPrimaryClip()
                        } else {
                            cb.setPrimaryClip(ClipData.newPlainText("", ""))
                        }
                    }
                } catch (_: Exception) {
                }
            }, 45_000)
        } else {
            toast("Copied to clipboard")
        }
    }

    private fun pinHomeShortcut(slot: Int) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N_MR1) {
                val sm = getSystemService(ShortcutManager::class.java)
                if (sm != null && sm.isRequestPinShortcutSupported) {
                    val launchIntent = Intent(this, MainActivity::class.java).apply {
                        action = Intent.ACTION_VIEW
                        putExtra("open_slot", slot)
                    }
                    val shortcut = ShortcutInfo.Builder(this, "shortcut_${instanceTag}_$slot")
                        .setShortLabel(getSlotName(slot))
                        .setLongLabel("$instanceDisplayName - ${getSlotName(slot)}")
                        .setIcon(Icon.createWithResource(this, applicationInfo.icon))
                        .setIntent(launchIntent)
                        .build()
                    sm.requestPinShortcut(shortcut, null)
                    return
                }
            }
            toast("Home shortcut not supported on this launcher")
        } catch (_: Exception) {
            toast("Enable Home Screen Shortcut permission in App Info", true)
        }
    }

    // ==================== TAB EDITOR (WITH ENCRYPTED 2FA) ====================

    private fun showTabPowerMenu(slot: Int) {
        val form = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val nameInput = styledInput("e.g. Work account", getSlotName(slot))
        val emailInput = styledInput("e.g. account1@gmail.com", getSlotEmail(slot))
        emailInput.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS

        val homeInput = styledInput(defaultUrl, getSlotHomeUrl(slot))
        homeInput.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI

        val noteInput = styledInput("Password or note", getSlotNote(slot))
        noteInput.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        noteInput.setSelection(noteInput.text.length)

        val currentTotpSecret = getSlotTotp(slot)
        val totpInput = styledInput("Optional Base32 2FA secret key", currentTotpSecret)
        totpInput.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD

        var selectedColor = slotColor(slot)
        val swatchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, dp(4))
        }
        val swatchViews = mutableListOf<Pair<String, View>>()
        for (hex in palette) {
            val dot = View(this).apply {
                layoutParams = LinearLayout.LayoutParams(dp(26), dp(26)).apply { marginEnd = dp(8) }
            }
            swatchViews.add(hex to dot)
            swatchRow.addView(dot)
        }
        fun refreshSwatches() {
            for ((hex, v) in swatchViews) {
                v.background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.parseColor(hex))
                    if (hex.equals(selectedColor, ignoreCase = true)) {
                        setStroke(dp(2.5f), Color.WHITE)
                    }
                }
            }
        }
        refreshSwatches()
        for ((hex, v) in swatchViews) {
            applyTouchInteractions(v)
            v.setOnClickListener {
                selectedColor = hex
                refreshSwatches()
            }
        }

        val noteHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val noteLabel = fieldLabel("Password / note (AES-256 encrypted)")
        noteLabel.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        val showToggle = TextView(this).apply {
            text = "Show"
            textSize = 11.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#A5B4FC"))
            setPadding(dp(8), dp(10), dp(4), dp(4))
        }
        var passwordShown = false
        showToggle.setOnClickListener {
            passwordShown = !passwordShown
            noteInput.inputType = InputType.TYPE_CLASS_TEXT or
                if (passwordShown) InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                else InputType.TYPE_TEXT_VARIATION_PASSWORD
            noteInput.setSelection(noteInput.text.length)
            showToggle.text = if (passwordShown) "Hide" else "Show"
        }
        noteHeader.addView(noteLabel)
        noteHeader.addView(showToggle)

        val liveOtpBanner = TextView(this).apply {
            textSize = 11.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#34D399"))
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = strokedPill("#022C22", "#065F46", 9, 1)
            val initialOtp = TotpAuth.generate(currentTotpSecret)
            if (initialOtp != null) {
                text = "🔢 Live 2FA Code: ${initialOtp.first}  (${initialOtp.second}s left — tap to copy)"
                visibility = View.VISIBLE
            } else {
                visibility = View.GONE
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        liveOtpBanner.setOnClickListener {
            val otp = TotpAuth.generate(totpInput.text.toString())
            if (otp != null) copyToClipboard("2FA Code", otp.first, sensitive = true)
        }
        totpInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val otp = TotpAuth.generate(s?.toString().orEmpty())
                if (otp != null) {
                    liveOtpBanner.text = "🔢 Live 2FA Code: ${otp.first}  (${otp.second}s left — tap to copy)"
                    liveOtpBanner.visibility = View.VISIBLE
                } else {
                    liveOtpBanner.visibility = View.GONE
                }
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(12), 0, dp(2))
        }
        val btnCopyMail = actionChip("Copy email", "#E4E4E7", "#1A1A22", "#2E2E38")
        val btnCopyNote = actionChip("Copy pass", "#E4E4E7", "#1A1A22", "#2E2E38")
        val btnReset = actionChip("Reset", "#FCA5A5", "#2D1619", "#991B1B")
        (btnCopyMail.layoutParams as LinearLayout.LayoutParams).marginEnd = dp(4)
        (btnCopyNote.layoutParams as LinearLayout.LayoutParams).apply { marginStart = dp(4); marginEnd = dp(4) }
        (btnReset.layoutParams as LinearLayout.LayoutParams).marginStart = dp(4)
        actionRow.addView(btnCopyMail)
        actionRow.addView(btnCopyNote)
        actionRow.addView(btnReset)

        form.addView(fieldLabel("Account color"))
        form.addView(swatchRow)
        form.addView(fieldLabel("Account label"))
        form.addView(nameInput)
        form.addView(fieldLabel("Email (1-tap fill & copy)"))
        form.addView(emailInput)
        form.addView(noteHeader)
        form.addView(noteInput)
        form.addView(fieldLabel("2FA Authenticator secret (optional)"))
        form.addView(totpInput)
        form.addView(liveOtpBanner)
        form.addView(fieldLabel("Account home URL"))
        form.addView(homeInput)
        form.addView(actionRow)

        val dialog = showCard(
            title = "${getSlotName(slot)} • $instanceDisplayName",
            content = form,
            buttons = listOf(
                DlgBtn("Cancel", "#A1A1AA"),
                DlgBtn("Delete", "#FCA5A5") {
                    confirmCard("Delete ${getSlotName(slot)}?", "Removes the account and wipes its isolated profile.", "Delete", danger = true) {
                        deleteSlot(slot)
                    }
                },
                DlgBtn("Save", "#34D399") {
                    val newName = nameInput.text.toString().trim().ifEmpty { "Account $slot" }
                    saveSlotData(
                        slot,
                        newName,
                        emailInput.text.toString().trim(),
                        noteInput.text.toString().trim(),
                        homeInput.text.toString().trim(),
                        totpInput.text.toString().trim()
                    )
                    setSlotColor(slot, selectedColor)
                    slotTabViews[slot]?.label?.text = newName
                    highlightActiveTab(activeSlot)
                }
            )
        )

        btnCopyMail.setOnClickListener {
            val mail = emailInput.text.toString().trim()
            if (mail.isNotEmpty()) copyToClipboard("Account Email", mail) else toast("No email entered yet")
        }
        btnCopyNote.setOnClickListener {
            val note = noteInput.text.toString().trim()
            if (note.isNotEmpty()) copyToClipboard("Account Password", note, sensitive = true) else toast("No password entered yet")
        }
        btnReset.setOnClickListener {
            dialog.dismiss()
            confirmCard("Reset ${getSlotName(slot)}?", "Creates a brand-new isolated profile. Logins in this account are lost.", "Reset", danger = true) {
                resetSlot(slot)
            }
        }
    }

    private fun resetSlot(slot: Int) {
        runCatching {
            cookieManagerFor(slot).removeAllCookies(null)
            cookieManagerFor(slot).flush()
            clearStorageFor(slot)
        }
        queueProfileDelete(getSlotProfileName(slot))
        discardWebView(slot)
        generateFreshProfile(slot)
        prefs.edit().remove("slot_url_$slot").remove("slot_last_ip_$slot").apply()
        flushProfileDeletes()
        mainHandler.postDelayed({ flushProfileDeletes() }, 1500)
        switchAccount(slot, forceNewLoad = true, recreateSlot = true)
        toast("Account profile & storage reset")
    }

    private fun deleteSlot(slot: Int) {
        if (slotOrder.size <= 1) {
            toast("At least 1 account required")
            return
        }
        lastClosedTab = ClosedTabSnapshot(
            name = getSlotName(slot),
            email = getSlotEmail(slot),
            note = getSlotNote(slot),
            totp = getSlotTotp(slot),
            homeUrl = getSlotHomeUrl(slot),
            lastUrl = webViews[slot]?.url ?: prefs.getString("slot_url_$slot", null),
            colorHex = prefs.getString("slot_color_$slot", null),
            desktop = isSlotDesktop(slot),
            zoom = getSlotTextZoom(slot)
        )
        runCatching {
            cookieManagerFor(slot).removeAllCookies(null)
            cookieManagerFor(slot).flush()
            clearStorageFor(slot)
        }
        queueProfileDelete(getSlotProfileName(slot))
        slotOrder.remove(slot)
        recentUsageOrder.remove(slot)
        slotLoading.remove(slot)
        saveSlotOrder()
        discardWebView(slot)
        slotTabViews.remove(slot)?.let { accountBar.removeView(it.root) }
        removeSlotPrefs(slot)
        updateTabCounter()
        flushProfileDeletes()
        mainHandler.postDelayed({ flushProfileDeletes() }, 1500)

        if (activeSlot == slot) {
            switchAccount(slotOrder.last(), forceNewLoad = false)
        } else {
            highlightActiveTab(activeSlot)
        }
        toast("Account closed (Undo in menu)")
    }

    // ==================== BACKUP / RESTORE ====================

    private fun buildBackupJson(): String {
        val arr = JSONArray()
        for (slot in slotOrder) {
            val item = JSONObject()
                .put("slot", slot)
                .put("name", getSlotName(slot))
                .put("email", getSlotEmail(slot))
                .put("note", getSlotNote(slot))
                .put("totp", getSlotTotp(slot))
                .put("homeUrl", getSlotHomeUrl(slot))
                .put("color", slotColor(slot))
                .put("desktop", isSlotDesktop(slot))
            arr.put(item)
        }
        return JSONObject()
            .put("app", "multi-muse")
            .put("v", 3)
            .put("instance", instanceDisplayName)
            .put("exportedAt", System.currentTimeMillis())
            .put("tabs", arr)
            .toString(2)
    }

    private fun showBackupDialog() {
        showSheet(
            "Account vault backup",
            listOf(
                Act("📤", "Export file") { askExportPassphrase() },
                Act("📥", "Import file") {
                    try {
                        importLauncher.launch(arrayOf("*/*"))
                    } catch (_: Exception) {
                        toast("No file picker available")
                    }
                },
                Act("📋", "Copy JSON") { copyToClipboard("Vault Backup", buildBackupJson(), sensitive = true) },
                Act("📝", "Paste JSON") { showPasteRestoreDialog() }
            )
        )
    }

    private fun askExportPassphrase() {
        val pass = styledInput("Passphrase (recommended)", "")
        pass.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        pass.setText("")
        showCard(
            title = "Export backup",
            message = "Backups contain emails, passwords and 2FA keys. Set a passphrase to encrypt the file.",
            content = pass,
            buttons = listOf(
                DlgBtn("Cancel", "#A1A1AA"),
                DlgBtn("Export", "#34D399") {
                    val p = pass.text.toString()
                    try {
                        val plain = buildBackupJson()
                        pendingExportText = if (p.isEmpty()) plain else VaultCrypto.encryptWithPassphrase(plain, p)
                        exportLauncher.launch("muse_backup_$instanceTag.json")
                    } catch (_: Exception) {
                        pendingExportText = null
                        toast("Could not prepare backup")
                    }
                }
            )
        )
    }

    private fun showPasteRestoreDialog() {
        val input = EditText(this).apply {
            hint = "Paste backup JSON here"
            textSize = 11f
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#52525B"))
            minLines = 5
            maxLines = 10
            gravity = Gravity.TOP
            background = strokedPill("#0B0B0F", "#2E2E38", 10, 1)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        showCard(
            title = "Restore from JSON",
            content = input,
            buttons = listOf(
                DlgBtn("Cancel", "#A1A1AA"),
                DlgBtn("Restore", "#34D399") { handleImportText(input.text.toString()) }
            )
        )
    }

    private fun handleImportText(rawText: String) {
        try {
            val obj = JSONObject(rawText.trim())
            if (obj.has("data") && obj.has("salt") && obj.has("iv")) {
                val pass = styledInput("Passphrase", "")
                pass.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                showCard(
                    title = "Encrypted backup",
                    message = "Enter the passphrase used when exporting.",
                    content = pass,
                    buttons = listOf(
                        DlgBtn("Cancel", "#A1A1AA"),
                        DlgBtn("Decrypt", "#34D399") {
                            try {
                                val plain = VaultCrypto.decryptWithPassphrase(obj, pass.text.toString())
                                confirmRestore(JSONObject(plain))
                            } catch (_: Exception) {
                                toast("Wrong passphrase or damaged file")
                            }
                        }
                    )
                )
            } else {
                confirmRestore(obj)
            }
        } catch (_: Exception) {
            toast("Invalid backup JSON format")
        }
    }

    private fun confirmRestore(obj: JSONObject) {
        val count = obj.optJSONArray("tabs")?.length() ?: 0
        if (count == 0) {
            toast("Backup has no accounts")
            return
        }
        confirmCard(
            "Restore $count accounts?",
            "This replaces the current account list. Accounts that already exist keep their login sessions.",
            "Restore"
        ) {
            try {
                applyBackup(obj)
            } catch (_: Exception) {
                toast("Restore failed — backup unchanged")
            }
        }
    }

    private data class RestoredSlotEntry(
        val name: String,
        val email: String,
        val note: String,
        val totp: String,
        val homeUrl: String,
        val color: String?,
        val desktop: Boolean
    )

    private fun applyBackup(root: JSONObject) {
        val arr = root.optJSONArray("tabs") ?: throw IllegalArgumentException("no accounts")
        val parsed = LinkedHashMap<Int, RestoredSlotEntry>()
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val slot = item.optInt("slot", i + 1)
            if (slot <= 0 || parsed.containsKey(slot) || parsed.size >= maxTabs) continue
            parsed[slot] = RestoredSlotEntry(
                name = item.optString("name", "Account $slot").ifBlank { "Account $slot" },
                email = item.optString("email", ""),
                note = item.optString("note", ""),
                totp = item.optString("totp", ""),
                homeUrl = item.optString("homeUrl", defaultUrl).ifBlank { defaultUrl },
                color = item.optString("color", "").ifBlank { null },
                desktop = item.optBoolean("desktop", false)
            )
        }
        if (parsed.isEmpty()) throw IllegalArgumentException("no valid accounts")

        val oldSlots = slotOrder.toList()
        webViews.keys.toList().forEach { discardWebView(it) }
        container.removeAllViews()
        resetAccountBar()
        slotTabViews.clear()
        slotOrder.clear()
        recentUsageOrder.clear()
        slotLoading.clear()

        for (old in oldSlots) {
            if (!parsed.containsKey(old)) {
                queueProfileDelete(getSlotProfileName(old))
                removeSlotPrefs(old)
            }
        }
        for ((slot, data) in parsed) {
            slotOrder.add(slot)
            saveSlotData(slot, data.name, data.email, data.note, data.homeUrl, data.totp)
            if (data.color != null) setSlotColor(slot, data.color)
            prefs.edit().putBoolean("slot_desktop_$slot", data.desktop).apply()
            ensureSlotProfile(slot)
            addAccountTab(slot)
        }
        saveSlotOrder()
        updateTabCounter()
        flushProfileDeletes()
        mainHandler.postDelayed({ flushProfileDeletes() }, 1500)
        switchAccount(slotOrder.first(), forceNewLoad = false)
        toast("Restored ${slotOrder.size} accounts")
    }

    // ==================== WEBVIEW ENGINE ====================

    private fun discardWebView(slot: Int) {
        slotLoading.remove(slot)
        slotHealthMap.remove(slot)
        slotBridges.remove(slot)?.shutdown()
        slotScriptHandlers.remove(slot)?.forEach { runCatching { it.remove() } }
        slotCoreScripts.remove(slot)
        webViews.remove(slot)?.let { wv ->
            container.removeView(wv)
            runCatching {
                wv.stopLoading()
                wv.onPause()
                wv.removeAllViews()
                wv.destroy()
            }
        }
    }

    private fun trimBackgroundWebViews(keepSlot: Int, limit: Int = maxHotWebViews) {
        while (webViews.size > limit && recentUsageOrder.isNotEmpty()) {
            val oldest = recentUsageOrder.firstOrNull { it != keepSlot } ?: break
            recentUsageOrder.remove(oldest)
            discardWebView(oldest)
        }
    }

    private fun hasPerm(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun grantWebPermission(req: PermissionRequest) {
        val allowed = req.resources.filter { res ->
            when (res) {
                PermissionRequest.RESOURCE_AUDIO_CAPTURE -> hasPerm(Manifest.permission.RECORD_AUDIO)
                PermissionRequest.RESOURCE_VIDEO_CAPTURE -> hasPerm(Manifest.permission.CAMERA)
                else -> false
            }
        }
        runCatching {
            if (allowed.isEmpty()) req.deny() else req.grant(allowed.toTypedArray())
        }
    }

    private fun handleWebPermissionRequest(req: PermissionRequest) {
        val missing = mutableListOf<String>()
        if (req.resources.contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE) &&
            !hasPerm(Manifest.permission.RECORD_AUDIO)
        ) missing.add(Manifest.permission.RECORD_AUDIO)
        if (req.resources.contains(PermissionRequest.RESOURCE_VIDEO_CAPTURE) &&
            !hasPerm(Manifest.permission.CAMERA)
        ) missing.add(Manifest.permission.CAMERA)

        if (missing.isEmpty()) {
            grantWebPermission(req)
        } else {
            runCatching { pendingPermRequest?.deny() }
            pendingPermRequest = req
            try {
                webPermLauncher.launch(missing.toTypedArray())
            } catch (_: Exception) {
                pendingPermRequest = null
                runCatching { req.deny() }
            }
        }
    }

    private fun saveDataBytesToDownloads(base64Payload: String, mimeType: String, rawFileName: String) {
        try {
            val pureB64 = base64Payload.substringAfter(",")
            val bytes = Base64.decode(pureB64, Base64.DEFAULT)
            val safeMime = mimeType.ifBlank { "application/octet-stream" }
            val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(safeMime) ?: "bin"
            val cleanName = rawFileName
                .replace(Regex("[^a-zA-Z0-9._-]"), "_")
                .trim('.')
                .ifBlank { "muse_export_${System.currentTimeMillis()}.$ext" }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, cleanName)
                    put(MediaStore.Downloads.MIME_TYPE, safeMime)
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                }
                val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: throw IllegalStateException("MediaStore insert failed")
                contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
            } else {
                if (!hasPerm(Manifest.permission.WRITE_EXTERNAL_STORAGE)) {
                    pendingDownload = { saveDataBytesToDownloads(base64Payload, mimeType, rawFileName) }
                    storagePermLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                    return
                }
                @Suppress("DEPRECATION")
                val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                dir.mkdirs()
                FileOutputStream(File(dir, cleanName)).use { it.write(bytes) }
            }
            toast("Saved $cleanName to Downloads")
        } catch (_: Exception) {
            toast("Could not save file")
        }
    }

    private fun startDownload(slot: Int, url: String, userAgent: String?, disposition: String?, mime: String?) {
        if (url.startsWith("data:")) {
            try {
                val header = url.substringAfter("data:").substringBefore(",")
                val detectedMime = header.substringBefore(";").ifBlank { mime ?: "application/octet-stream" }
                val payload = url.substringAfter(",")
                val bytesStr = if (header.contains(";base64")) {
                    payload
                } else {
                    Base64.encodeToString(
                        URLDecoder.decode(payload, "UTF-8").toByteArray(Charsets.UTF_8),
                        Base64.NO_WRAP
                    )
                }
                saveDataBytesToDownloads(bytesStr, detectedMime, URLUtil.guessFileName(url, disposition, detectedMime))
            } catch (_: Throwable) {
                toast("Could not decode this download")
            }
            return
        }
        if (url.startsWith("blob:")) {
            val wv = webViews[slot]
            if (wv == null) {
                toast("Blob download unavailable")
                return
            }
            val safeUrl = JSONObject.quote(url)
            val safeName = JSONObject.quote(MuseWebHardening.resolveFileName(url, disposition, mime))
            val js = "(function(){ if (typeof window.__museHandleDownloadHref === 'function') { window.__museHandleDownloadHref($safeUrl, $safeName); return 'ok'; } return 'missing'; })();"
            wv.evaluateJavascript(js) { result ->
                if (result != null && result.contains("missing")) {
                    toast("Blob downloads only work on muse.ai pages", true)
                } else {
                    toast("Preparing download...")
                }
            }
            return
        }
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            toast("This download type is not supported")
            return
        }
        val bridge = slotBridges[slot]
        if (bridge != null) {
            bridge.downloadUrl(url, userAgent.orEmpty(), disposition.orEmpty(), mime.orEmpty()) {
                startDownloadManager(slot, url, userAgent, disposition, mime)
            }
            return
        }
        startDownloadManager(slot, url, userAgent, disposition, mime)
    }

    /** Fallback path (and legacy path): Android DownloadManager with the account's own cookies. */
    private fun startDownloadManager(slot: Int, url: String, userAgent: String?, disposition: String?, mime: String?) {
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P &&
            !hasPerm(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        ) {
            pendingDownload = { startDownloadManager(slot, url, userAgent, disposition, mime) }
            storagePermLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            return
        }
        try {
            val guessed = MuseWebHardening.resolveFileName(url, disposition, mime)
            val request = DownloadManager.Request(Uri.parse(url)).apply {
                if (!mime.isNullOrBlank()) setMimeType(mime)
                if (!userAgent.isNullOrBlank()) addRequestHeader("User-Agent", userAgent)
                val cookies = cookieManagerFor(slot).getCookie(url)
                if (!cookies.isNullOrEmpty()) addRequestHeader("Cookie", cookies)
                setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, guessed)
            }
            val dm = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            dm.enqueue(request)
            toast("Downloading $guessed...")
        } catch (_: Exception) {
            toast("Download failed")
        }
    }

    private fun errorPageHtml(url: String, reason: String): String {
        fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("'", "&#39;")
        return "<html><head><meta name='viewport' content='width=device-width,initial-scale=1'><title>Page unavailable</title></head>" +
            "<body style='margin:0;background:#09090B;color:#E4E4E7;font-family:sans-serif;display:flex;" +
            "min-height:100vh;align-items:center;justify-content:center;text-align:center'>" +
            "<div style='padding:28px;max-width:420px'><div style='font-size:48px'>📡</div>" +
            "<h2 style='margin:10px 0 6px;font-size:18px'>Can't load this page</h2>" +
            "<p style='color:#A1A1AA;font-size:12px;word-break:break-all'>${esc(url)}</p>" +
            "<p style='color:#71717A;font-size:12px'>${esc(reason)}</p>" +
            "<a href='${esc(url)}' style='display:inline-block;margin-top:14px;padding:11px 28px;border-radius:12px;" +
            "background:#4F46E5;color:#fff;text-decoration:none;font-weight:bold'>Try again</a></div>" +
            "<script>window.addEventListener('online',function(){location.href=" + JSONObject.quote(url) + ";});</script>" +
            "</body></html>"
    }

    private fun showWebViewUnavailablePlaceholder() {
        container.removeAllViews()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(24), dp(24), dp(24))
        }
        box.addView(TextView(this).apply {
            text = "⚠️ WebView Engine Busy"
            textSize = 16f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        })
        box.addView(TextView(this).apply {
            text = "Android System WebView is updating or temporarily unavailable. Tap below to retry."
            textSize = 12.5f
            setTextColor(Color.parseColor("#A1A1AA"))
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(16))
        })
        val retry = TextView(this).apply {
            text = "Retry"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            setPadding(dp(26), dp(10), dp(26), dp(10))
            background = gradientPill("#4F46E5", "#7C3AED", "#6366F1", 12, 1)
        }
        applyTouchInteractions(retry)
        retry.setOnClickListener { switchAccount(activeSlot, forceNewLoad = false, recreateSlot = true) }
        box.addView(retry)
        container.addView(box)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun buildWebView(slot: Int): WebView? {
        val slotUa = getSlotUserAgent(slot)
        val nonce = UUID.randomUUID().toString()
        slotNonces[slot] = nonce
        val wv = try {
            WebView(this)
        } catch (_: Exception) {
            showWebViewUnavailablePlaceholder()
            return null
        }

        try {
            if (multiProfile()) {
                WebViewCompat.setProfile(wv, getSlotProfileName(slot))
            } else {
                toast("Update Android System WebView for isolated accounts", true)
            }
        } catch (_: Exception) {
            toast("Multi-profile fallback active")
        }

        runCatching {
            wv.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                allowFileAccess = false
                allowContentAccess = true
                javaScriptCanOpenWindowsAutomatically = true
                setSupportMultipleWindows(true)
                mediaPlaybackRequiresUserGesture = false
                cacheMode = WebSettings.LOAD_DEFAULT
                mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                useWideViewPort = true
                loadWithOverviewMode = true
                setSupportZoom(true)
                builtInZoomControls = true
                displayZoomControls = false
                userAgentString = slotUa
                textZoom = getSlotTextZoom(slot)
            }
        }

        // 1. Strip X-Requested-With: <packageName> header
        runCatching {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.REQUESTED_WITH_HEADER_ALLOW_LIST)) {
                @Suppress("DEPRECATION")
                WebSettingsCompat.setRequestedWithHeaderOriginAllowList(wv.settings, emptySet())
            }
        }

        // 2. Replace "Android WebView" in Sec-CH-UA HTTP Client Hints with "Google Chrome"
        val chromeMatch = Regex("Chrome/(\\d+)\\.([\\d.]+)").find(slotUa)
        val chromeMajor = chromeMatch?.groupValues?.getOrNull(1) ?: "134"
        val chromeFull = if (chromeMatch != null) "$chromeMajor.${chromeMatch.groupValues[2]}" else "134.0.0.0"

        runCatching {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.USER_AGENT_METADATA)) {
                val brands = listOf(
                    UserAgentMetadata.BrandVersion.Builder()
                        .setBrand("Chromium")
                        .setMajorVersion(chromeMajor)
                        .setFullVersion(chromeFull)
                        .build(),
                    UserAgentMetadata.BrandVersion.Builder()
                        .setBrand("Google Chrome")
                        .setMajorVersion(chromeMajor)
                        .setFullVersion(chromeFull)
                        .build(),
                    UserAgentMetadata.BrandVersion.Builder()
                        .setBrand("Not-A.Brand")
                        .setMajorVersion("99")
                        .setFullVersion("99.0.0.0")
                        .build()
                )
                val meta = UserAgentMetadata.Builder()
                    .setBrandVersionList(brands)
                    .setFullVersion(chromeFull)
                    .setPlatform(if (isSlotDesktop(slot)) "Windows" else "Android")
                    .setPlatformVersion(if (isSlotDesktop(slot)) "10.0.0" else Build.VERSION.RELEASE)
                    .setModel(if (isSlotDesktop(slot)) "" else Build.MODEL)
                    .setMobile(!isSlotDesktop(slot))
                    .build()
                WebSettingsCompat.setUserAgentMetadata(wv.settings, meta)
            }
        }

        // 3. Spoof navigator.userAgentData, per-account Canvas hash, and watch for Meta sign-up block modal
        runCatching {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                val slotSeed = (getSlotProfileName(slot).hashCode() and 0x7FFFFFFF) % 251 + 1
                val isMobileJs = if (isSlotDesktop(slot)) "false" else "true"
                val platformJs = JSONObject.quote(if (isSlotDesktop(slot)) "Windows" else "Android")
                val modelJs = JSONObject.quote(if (isSlotDesktop(slot)) "" else Build.MODEL)
                val platformVerJs = JSONObject.quote(if (isSlotDesktop(slot)) "10.0.0" else Build.VERSION.RELEASE)
                val qMajor = JSONObject.quote(chromeMajor)
                val qFull = JSONObject.quote(chromeFull)
                val qNonce = JSONObject.quote(nonce)

                val initJs = """
                    (function() {
                        try {
                            Object.defineProperty(navigator, 'webdriver', { get: function() { return false; } });
                            if (!window.chrome) { window.chrome = { runtime: {} }; }

                            var cleanBrands = [
                                { brand: 'Chromium', version: $qMajor },
                                { brand: 'Google Chrome', version: $qMajor },
                                { brand: 'Not-A.Brand', version: '99' }
                            ];
                            var fullBrands = [
                                { brand: 'Chromium', version: $qFull },
                                { brand: 'Google Chrome', version: $qFull },
                                { brand: 'Not-A.Brand', version: '99.0.0.0' }
                            ];
                            var fakeUaData = {
                                brands: cleanBrands,
                                mobile: $isMobileJs,
                                platform: $platformJs,
                                getHighEntropyValues: function(hints) {
                                    return Promise.resolve({
                                        brands: cleanBrands,
                                        fullVersionList: fullBrands,
                                        mobile: $isMobileJs,
                                        model: $modelJs,
                                        platform: $platformJs,
                                        platformVersion: $platformVerJs,
                                        uaFullVersion: $qFull
                                    });
                                },
                                toJSON: function() {
                                    return { brands: cleanBrands, mobile: $isMobileJs, platform: $platformJs };
                                }
                            };
                            Object.defineProperty(navigator, 'userAgentData', { get: function() { return fakeUaData; } });

                            var seed = $slotSeed;
                            var origToDataURL = HTMLCanvasElement.prototype.toDataURL;
                            HTMLCanvasElement.prototype.toDataURL = function() {
                                try {
                                    var ctx = this.getContext('2d');
                                    if (ctx && this.width > 0 && this.height > 0) {
                                        var img = ctx.getImageData(0, 0, 1, 1);
                                        img.data[0] = (img.data[0] ^ (seed & 3));
                                        ctx.putImageData(img, 0, 0);
                                    }
                                } catch (e) {}
                                return origToDataURL.apply(this, arguments);
                            };

                            // v11 perf fix: only scan auth/signup pages, debounced, using zero-reflow textContent
                            var notified = false;
                            var scanTimer = null;
                            function isAuthRoute() {
                                var h = (location.hostname || '').toLowerCase();
                                var p = (location.pathname || '').toLowerCase();
                                return h.indexOf('auth.') === 0 || h.indexOf('meta.com') !== -1 ||
                                       p.indexOf('signup') !== -1 || p.indexOf('register') !== -1 || p.indexOf('auth') !== -1;
                            }
                            function scanForBlock() {
                                if (notified || !isAuthRoute()) return;
                                var body = document.body;
                                if (!body) return;
                                var t = (body.textContent || '').toLowerCase();
                                if (t.indexOf("can't create a new account at the moment") !== -1 ||
                                    t.indexOf("cannot create a new account at the moment") !== -1) {
                                    notified = true;
                                    if (window.MuseBridge && window.MuseBridge.onSignupBlocked) {
                                        window.MuseBridge.onSignupBlocked($qNonce);
                                    }
                                }
                            }
                            function scheduleScan() {
                                if (notified || scanTimer || !isAuthRoute()) return;
                                scanTimer = setTimeout(function() {
                                    scanTimer = null;
                                    scanForBlock();
                                }, 1200);
                            }
                            var obs = new MutationObserver(scheduleScan);
                            obs.observe(document.documentElement, { childList: true, subtree: true });
                            setInterval(scanForBlock, 4000);
                        } catch (e) {}
                    })();
                """.trimIndent()
                WebViewCompat.addDocumentStartJavaScript(wv, initJs, setOf("*"))
            }
        }

        runCatching {
            val cookies = cookieManagerFor(slot)
            cookies.setAcceptCookie(true)
            cookies.setAcceptThirdPartyCookies(wv, true)
        }

        MuseWebHardening.applyRendererPolicy(wv)

        runCatching {
            val bridge = MuseHardcoreBridge(
                context = applicationContext,
                slot = slot,
                accountLabel = getSlotName(slot),
                nonce = nonce,
                callbacks = buildBridgeCallbacks(slot)
            )
            slotBridges.remove(slot)?.shutdown()
            slotBridges[slot] = bridge
            wv.addJavascriptInterface(bridge, "MuseBridge")
        }
        installCoreScripts(wv, slot)

        wv.setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
            startDownload(slot, url, userAgent, contentDisposition, mimeType)
        }

        wv.setFindListener { activeMatchOrdinal, numberOfMatches, isDoneCounting ->
            if (slot == activeSlot && isDoneCounting) {
                findCount.text = if (numberOfMatches == 0) "0/0" else "${activeMatchOrdinal + 1}/$numberOfMatches"
            }
        }

        wv.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val uri = request?.url ?: return false
                val scheme = uri.scheme?.lowercase() ?: return false
                if (scheme == "http" || scheme == "https") {
                    if (request?.isForMainFrame == true && !isAllowedNavigation(uri)) {
                        openExternallyGuard(uri)
                        return true
                    }
                    return false
                }
                if (scheme == "about" || scheme == "data" || scheme == "blob") return false
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, uri))
                } catch (_: Exception) {
                }
                return true
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                slotLoading[slot] = true
                slotBridges[slot]?.onMainFrameUrl(url)
                injectCoreScriptFallback(slot, view, url)
                if (slot == activeSlot) {
                    signupBlockedSlot = -1
                    updateHeaderInfo(slot, "Loading...")
                    updateNavState()
                    refreshStatusStrip()
                }
            }

            override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                slotBridges[slot]?.onMainFrameUrl(url)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                slotLoading[slot] = false
                slotBridges[slot]?.onMainFrameUrl(url)
                injectCoreScriptFallback(slot, view, url)
                runCatching { cookieManagerFor(slot).flush() }
                runCatching { recordHistory(slot, url, view?.title) }
                runCatching { maybeOfferLoginFill(slot, url) }
                runCatching { checkForMetaSignupBlock(slot, view, url) }
                if (!url.isNullOrBlank() && (url.startsWith("http://") || url.startsWith("https://"))) {
                    prefs.edit().putString("slot_url_$slot", url).apply()
                }
                if (slot == activeSlot) {
                    pageProgress.visibility = View.GONE
                    highlightActiveTab(slot)
                    updateNavState()
                }
            }

            override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                if (request == null || !request.isForMainFrame) return
                val target = request.url.toString()
                if (!target.startsWith("http://") && !target.startsWith("https://")) return
                slotLoading[slot] = false
                slotFailedUrl[slot] = target
                val reason = runCatching { error?.description?.toString() }.getOrNull() ?: "Network error"
                view?.loadDataWithBaseURL(target, errorPageHtml(target, reason), "text/html", "UTF-8", target)
            }

            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                mainHandler.post { recoverTab(slot) }
                return true
            }
        }

        wv.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                if (slot == activeSlot) {
                    pageProgress.progress = newProgress
                    pageProgress.visibility = if (newProgress in 1..99) View.VISIBLE else View.GONE
                }
            }

            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message?
            ): Boolean {
                val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                val popup = runCatching { WebView(this@MainActivity) }.getOrNull() ?: return false
                runCatching {
                    if (multiProfile()) WebViewCompat.setProfile(popup, getSlotProfileName(slot))
                }
                popup.settings.javaScriptEnabled = true
                popup.settings.domStorageEnabled = true
                popup.settings.userAgentString = slotUa

                val handled = AtomicBoolean(false)
                fun forwardAndCleanup(targetUrl: String?) {
                    if (targetUrl.isNullOrBlank() || targetUrl == "about:blank") return
                    if (!handled.compareAndSet(false, true)) return
                    mainHandler.post {
                        routePopupTarget(view, targetUrl)
                        runCatching {
                            popup.stopLoading()
                            popup.destroy()
                        }
                    }
                }

                popup.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(v: WebView?, req: WebResourceRequest?): Boolean {
                        forwardAndCleanup(req?.url?.toString())
                        return true
                    }

                    override fun onPageStarted(v: WebView?, url: String?, favicon: Bitmap?) {
                        forwardAndCleanup(url)
                    }
                }

                mainHandler.postDelayed({
                    if (handled.compareAndSet(false, true)) {
                        runCatching {
                            popup.stopLoading()
                            popup.destroy()
                        }
                    }
                }, 10_000)

                transport.webView = popup
                resultMsg?.sendToTarget()
                return true
            }

            override fun onPermissionRequest(request: PermissionRequest) {
                mainHandler.post { handleWebPermissionRequest(request) }
            }

            override fun onGeolocationPermissionsShowPrompt(
                origin: String?,
                callback: GeolocationPermissions.Callback?
            ) {
                callback?.invoke(origin, false, false)
            }

            override fun onShowFileChooser(
                webView: WebView?,
                callback: ValueCallback<Array<Uri>>?,
                fileChooserParams: WebChromeClient.FileChooserParams?
            ): Boolean {
                if (callback == null) return false
                return launchLargeFileChooser(callback, fileChooserParams)
            }

            override fun onShowCustomView(view: View?, callback: WebChromeClient.CustomViewCallback?) {
                if (view == null || fsView != null) {
                    callback?.onCustomViewHidden()
                    return
                }
                enterFullscreen(view, callback)
            }

            override fun onHideCustomView() {
                exitFullscreen()
            }
        }
        return wv
    }

    private fun enterFullscreen(view: View, callback: WebChromeClient.CustomViewCallback?) {
        fsView = view
        fsCallback = callback
        fullscreenHost.addView(
            view,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        )
        fullscreenHost.visibility = View.VISIBLE
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (prefs.getBoolean("auto_landscape", true)) {
            runCatching { requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE }
        }
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    private fun exitFullscreen() {
        val view = fsView ?: return
        fsView = null
        fullscreenHost.removeView(view)
        fullscreenHost.visibility = View.GONE
        runCatching { fsCallback?.onCustomViewHidden() }
        fsCallback = null
        WindowCompat.getInsetsController(window, window.decorView).show(WindowInsetsCompat.Type.systemBars())
        ViewCompat.requestApplyInsets(rootLayout)
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        runCatching { requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED }
    }

    private fun switchAccount(slot: Int, forceNewLoad: Boolean, recreateSlot: Boolean = false) {
        if (!slotOrder.contains(slot)) return
        activeSlot = slot
        prefs.edit().putInt("active_slot", slot).apply()

        recentUsageOrder.remove(slot)
        recentUsageOrder.add(slot)

        webViews.forEach { (id, wv) ->
            if (id != slot) {
                wv.visibility = View.GONE
                if (!keepAliveEnabled()) wv.onPause()
            }
        }

        if (recreateSlot) discardWebView(slot)

        val homeUrl = getSlotHomeUrl(slot)
        val existing = webViews[slot]
        val target: WebView = existing ?: buildWebView(slot)?.also { fresh ->
            webViews[slot] = fresh
            container.addView(
                fresh,
                FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
            )
            val saved = if (safeMode) null else prefs.getString("slot_url_$slot", null)?.takeIf { it.startsWith("http") }
            fresh.loadUrl(if (forceNewLoad || saved == null) homeUrl else saved)
        } ?: return

        if (existing != null && forceNewLoad) target.loadUrl(homeUrl)

        trimBackgroundWebViews(slot)
        if (existing != null) runCatching { topBar.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP) }

        target.alpha = 0f
        target.translationY = dp(10).toFloat()
        target.visibility = View.VISIBLE
        target.animate()
            .alpha(1.0f)
            .translationY(0f)
            .setDuration(220)
            .setInterpolator(DecelerateInterpolator(1.2f))
            .start()

        if (!needsUnlock) target.onResume()
        pageProgress.visibility = View.GONE
        findCount.text = ""
        loginOfferSlot = -1
        signupBlockedSlot = -1
        refreshStatusStrip()
        highlightActiveTab(slot)
        updateNavState()
    }

    // ==================== V8.1: RESILIENCE, META SIGN-UP ASSISTANT & PRODUCTIVITY ====================

    private class PaletteItem(val icon: String, val title: String, val sub: String, val run: () -> Unit)

    private fun safe(tag: String, block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            CrashGuard.softLog(prefs, tag, t)
        }
    }

    private fun activeSlotNeedsHeal(): SlotHealth? {
        val h = slotHealthMap[activeSlot] ?: return null
        return if (h.state in setOf("STUCK_SEND", "TASKS_FAILED", "STALE", "RESPONSE_ERROR")) h else null
    }

    private fun refreshStatusStrip() {
        if (!::statusStrip.isInitialized) return
        val badHealth = activeSlotNeedsHeal()
        when {
            !isOnline -> {
                statusStrip.text = "📡  No internet — pages & sockets heal automatically when back"
                statusStrip.setTextColor(Color.parseColor("#FECACA"))
                statusStrip.setBackgroundColor(Color.parseColor("#3B1216"))
                statusStrip.visibility = View.VISIBLE
            }
            badHealth != null -> {
                val msg = when (badHealth.state) {
                    "STUCK_SEND" -> "⚡  Message stuck sending (${badHealth.stuckSendSec}s) — tap to Heal & Reconnect"
                    "TASKS_FAILED" -> "⚡  Scheduled tasks stalled — tap to Reconnect & Refresh"
                    "RESPONSE_ERROR" -> "⚡  Muse hit a response error — tap to Soft-Heal session"
                    else -> "⚡  Connection stalled (${badHealth.detail.ifBlank { "stale socket" }}) — tap to Reconnect"
                }
                statusStrip.text = msg
                statusStrip.setTextColor(Color.parseColor("#FDE68A"))
                statusStrip.setBackgroundColor(Color.parseColor("#33260A"))
                statusStrip.visibility = View.VISIBLE
            }
            signupBlockedSlot == activeSlot -> {
                statusStrip.text = "🧭  Meta IP/Sign-up limit — tap here to create in Brave / Via or rotate IP"
                statusStrip.setTextColor(Color.parseColor("#FDE68A"))
                statusStrip.setBackgroundColor(Color.parseColor("#33260A"))
                statusStrip.visibility = View.VISIBLE
            }
            loginOfferSlot == activeSlot -> {
                statusStrip.text = "🔑  Sign in as ${getSlotName(activeSlot)} — tap to auto-fill"
                statusStrip.setTextColor(Color.parseColor("#C7D2FE"))
                statusStrip.setBackgroundColor(Color.parseColor("#1E1B4B"))
                statusStrip.visibility = View.VISIBLE
            }
            safeMode -> {
                statusStrip.text = "🛡  Safe mode — recovered after repeated crashes. Tap for details"
                statusStrip.setTextColor(Color.parseColor("#FDE68A"))
                statusStrip.setBackgroundColor(Color.parseColor("#33260A"))
                statusStrip.visibility = View.VISIBLE
            }
            else -> statusStrip.visibility = View.GONE
        }
    }

    private fun checkForMetaSignupBlock(slot: Int, view: WebView?, url: String?) {
        if (view == null || !isMuseHost(hostOf(url))) return
        val probeJs = """
            (function() {
                var txt = (document.body && document.body.innerText) ? document.body.innerText.toLowerCase() : '';
                return (txt.indexOf("can't create a new account at the moment") !== -1 ||
                        txt.indexOf("cannot create a new account at the moment") !== -1) ? 'BLOCKED' : 'OK';
            })();
        """.trimIndent()
        mainHandler.postDelayed({
            if (isFinishing || isDestroyed) return@postDelayed
            view.evaluateJavascript(probeJs) { raw ->
                if (raw?.contains("BLOCKED") == true) {
                    signupBlockedSlot = slot
                    if (slot == activeSlot) refreshStatusStrip()
                }
            }
        }, 900)
    }

    private fun showMetaSignupAssistant() {
        val slot = activeSlot
        val currentUrl = webViews[slot]?.url ?: "https://auth.meta.com"
        val ipMode = if (isSystemVpnConnected) "System VPN ON" else "DIRECT (Same IP across apps!)"

        val msg = listOf(
            "Why Meta blocked 'Confirm':",
            "• Your connection is $ipMode — Meta blocks new sign-ups after 1–2 accounts on the same IP.",
            "• Meta's registration server also checks full browser integrity on flagged IPs.",
            "",
            "2 Ways to Create Immediately:",
            "1. Rotate IP first: Switch VPN server (or toggle Mobile Data Airplane Mode ON 5s -> OFF), then tap Retry.",
            "2. Or tap 'Create in Brave / Via' below -> finish sign-up in Brave or Via -> come back here and sign in (login is never blocked!)."
        ).joinToString("\n")

        showCard(
            title = "🧭 Meta Sign-Up Bypass",
            message = msg,
            buttons = listOf(
                DlgBtn("Close", "#A1A1AA"),
                DlgBtn("VPN / IP", "#A5B4FC") { showNetworkControlDialog() },
                DlgBtn("Create in Brave / Via", "#34D399") {
                    awaitingExternalSignupSlot = slot
                    openInBraveOrVia(currentUrl)
                }
            )
        )
    }

    private fun startConnectivityWatch() {
        val cm = connectivityManager ?: (getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager) ?: return
        connectivityManager = cm
        isOnline = runCatching {
            val net = cm.activeNetwork
            if (net == null) false
            else cm.getNetworkCapabilities(net)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) != false
        }.getOrDefault(true)

        lastNetworkHandle = runCatching { cm.activeNetwork?.networkHandle }.getOrNull()
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                mainHandler.post {
                    val wasOffline = !isOnline
                    val newHandle = runCatching { network.networkHandle }.getOrNull()
                    val switched = lastNetworkHandle != null && newHandle != null && lastNetworkHandle != newHandle
                    lastNetworkHandle = newHandle
                    isOnline = true
                    refreshStatusStrip()
                    if (wasOffline) {
                        retryFailedPages()
                        mainHandler.postDelayed({ softHealAllWebViews("back-online", forceWsReset = true) }, 1200)
                    } else if (switched) {
                        mainHandler.postDelayed({ softHealAllWebViews("network-switch", forceWsReset = true) }, 1200)
                    }
                    updateServiceTelemetryNotification(force = true)
                }
            }

            override fun onLost(network: Network) {
                mainHandler.post {
                    val stillOnline = runCatching {
                        val active = cm.activeNetwork
                        active != null && active != network &&
                            cm.getNetworkCapabilities(active)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
                    }.getOrDefault(false)
                    isOnline = stillOnline
                    refreshStatusStrip()
                    updateServiceTelemetryNotification(force = true)
                }
            }
        }
        defaultNetCallback = callback
        try {
            cm.registerDefaultNetworkCallback(callback)
        } catch (t: Throwable) {
            CrashGuard.softLog(prefs, "net-watch", t)
        }
    }

    private fun retryFailedPages() {
        var retried = false
        for (slot in slotFailedUrl.keys.toList()) {
            val url = slotFailedUrl.remove(slot)
            val wv = webViews[slot]
            if (url != null && wv != null) {
                safe("retry") { wv.loadUrl(url) }
                retried = true
            }
        }
        if (retried) toast("Back online — retrying failed pages")
    }

    // ----- history & saved pages -----

    private fun recordHistory(slot: Int, url: String?, title: String?) {
        if (url.isNullOrBlank() || !(url.startsWith("http://") || url.startsWith("https://"))) return
        val clean = title?.trim().orEmpty()
        if (clean.isEmpty() || clean == url || clean == "Page unavailable") return
        val arr = JSONArray(prefs.getString("slot_hist_$slot", "[]") ?: "[]")
        if (arr.length() > 0 && arr.getJSONObject(arr.length() - 1).optString("u") == url) return
        arr.put(JSONObject().put("t", clean.take(80)).put("u", url))
        val trimmed = JSONArray()
        for (i in maxOf(0, arr.length() - 40) until arr.length()) trimmed.put(arr.get(i))
        prefs.edit().putString("slot_hist_$slot", trimmed.toString()).apply()
    }

    private fun readList(key: String): List<Pair<String, String>> {
        return try {
            val arr = JSONArray(prefs.getString(key, "[]") ?: "[]")
            (arr.length() - 1 downTo 0).mapNotNull { i ->
                arr.optJSONObject(i)?.let { o -> o.optString("t") to o.optString("u") }
            }.filter { it.second.isNotBlank() }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun isBookmarked(url: String?): Boolean =
        !url.isNullOrBlank() && readList("bookmarks").any { it.second == url }

    private fun toggleBookmark() {
        val wv = webViews[activeSlot] ?: return
        val url = wv.url
        if (url.isNullOrBlank() || !url.startsWith("http")) {
            toast("Open a web page first")
            return
        }
        val oldestFirst = readList("bookmarks").reversed()
        val out = JSONArray()
        if (oldestFirst.any { it.second == url }) {
            oldestFirst.filter { it.second != url }.forEach { out.put(JSONObject().put("t", it.first).put("u", it.second)) }
            toast("Removed from saved pages")
        } else {
            oldestFirst.takeLast(99).forEach { out.put(JSONObject().put("t", it.first).put("u", it.second)) }
            val title = (wv.title ?: hostOf(url) ?: url).take(80)
            out.put(JSONObject().put("t", title).put("u", url))
            toast("Saved ★")
        }
        prefs.edit().putString("bookmarks", out.toString()).apply()
    }

    private fun buildPaletteRow(item: PaletteItem, onPick: () -> Unit): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(9), dp(10), dp(9))
            background = strokedPill("#17171E", "#23232C", 12, 1)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) }
        }
        row.addView(TextView(this).apply {
            text = item.icon
            textSize = 17f
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(30), LinearLayout.LayoutParams.WRAP_CONTENT)
        })
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginStart = dp(8) }
        }
        col.addView(TextView(this).apply {
            text = item.title
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#F4F4F5"))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        if (item.sub.isNotBlank()) {
            col.addView(TextView(this).apply {
                text = item.sub
                textSize = 10.5f
                setTextColor(Color.parseColor("#71717A"))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
        }
        row.addView(col)
        applyTouchInteractions(row)
        row.setOnClickListener {
            onPick()
            safe("palette-run") { item.run() }
        }
        return row
    }

    private fun showPickList(title: String, items: List<PaletteItem>, emptyText: String, onClear: (() -> Unit)? = null) {
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        var dialog: Dialog? = null
        if (items.isEmpty()) {
            list.addView(TextView(this).apply {
                text = emptyText
                textSize = 12.5f
                setTextColor(Color.parseColor("#71717A"))
                setPadding(dp(4), dp(12), dp(4), dp(12))
            })
        } else {
            items.forEach { list.addView(buildPaletteRow(it) { dialog?.dismiss() }) }
        }
        val heightDp = (items.size.coerceIn(1, 6) * 56) + 8
        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(heightDp))
            addView(list)
        }
        val buttons = mutableListOf(DlgBtn("Close", "#A1A1AA"))
        if (onClear != null && items.isNotEmpty()) buttons.add(DlgBtn("Clear", "#FCA5A5") { onClear() })
        dialog = showCard(title = title, content = scroll, buttons = buttons)
    }

    private fun showHistoryList() {
        val slot = activeSlot
        val items = readList("slot_hist_$slot").map { (t, u) ->
            PaletteItem("🕘", t.ifBlank { hostOf(u) ?: u }, hostOf(u) ?: u) { webViews[slot]?.loadUrl(u) }
        }
        showPickList("History • ${getSlotName(slot)}", items, "Nothing visited yet in this account.") {
            prefs.edit().remove("slot_hist_$slot").apply()
            toast("History cleared")
        }
    }

    private fun showBookmarkList() {
        val slot = activeSlot
        val items = readList("bookmarks").map { (t, u) ->
            PaletteItem("⭐", t.ifBlank { hostOf(u) ?: u }, u) { webViews[slot]?.loadUrl(u) }
        }
        showPickList("Saved pages", items, "No saved pages yet. Use ☆ Save page in the tools menu.") {
            prefs.edit().remove("bookmarks").apply()
            toast("Saved pages cleared")
        }
    }

    // ----- command palette -----

    private fun showCommandPalette() {
        val slot = activeSlot
        val items = mutableListOf<PaletteItem>()
        TotpAuth.generate(getSlotTotp(slot))?.let { (code, rem) ->
            items += PaletteItem("🔢", "Copy 2FA Code: $code", "${getSlotName(slot)} • ${rem}s remaining") {
                copyToClipboard("2FA Code", code, sensitive = true)
            }
        }
        for (s in slotOrder) {
            val mail = getSlotEmail(s)
            val status = if (hasSession(s)) "🟢 logged in" else "⚪ signed out"
            val sub = (if (s == slot) "Current • $status" else status) + (if (mail.isNotBlank()) " • $mail" else "")
            items += PaletteItem("🗂", getSlotName(s), sub) { switchAccount(s, forceNewLoad = false) }
        }
        readList("bookmarks").forEach { (t, u) ->
            items += PaletteItem("⭐", t.ifBlank { hostOf(u) ?: u }, u) { webViews[slot]?.loadUrl(u) }
        }
        readList("slot_hist_$slot").forEach { (t, u) ->
            items += PaletteItem("🕘", t.ifBlank { hostOf(u) ?: u }, u) { webViews[slot]?.loadUrl(u) }
        }
        items += PaletteItem("🧭", "Meta Sign-Up Assistant", "Fix account creation blocks & Brave/Via handoff") { showMetaSignupAssistant() }
        items += PaletteItem("🩺", "Health Center", "Diagnostics, crash log, repair") { showHealthCenter() }
        items += PaletteItem("⚡", "Heal / Reconnect Muse", "Reset zombie WebSockets & retry scheduled tasks (keeps draft)") { softHealSlot(slot, "palette", forceWsReset = true, notifyUser = true) }
        items += PaletteItem("🔄", "Clean reload (keep draft)", "Back up typed prompt and cleanly reload current account") { cleanReloadSlotKeepingDraft(slot) }
        items += PaletteItem("📐", "Mobile split-pane fix", if (mobileLayoutFixEnabled()) "Currently ON — fixes crushed task detail panes" else "Currently OFF") { toggleMobileLayoutFix() }
        items += PaletteItem("🤖", "Auto-heal stuck messages", if (autoHealEnabled()) "Currently ON — recovers Still sending & failed tasks" else "Currently OFF") { toggleAutoHeal() }
        items += PaletteItem("🔋", "Background engine", if (keepAliveEnabled()) "Currently ON — keeps Muse alive" else "Currently OFF") { toggleKeepAlive() }
        items += PaletteItem("🔔", "Muse alerts", if (nativeNotificationsEnabled()) "Currently ON" else "Currently OFF") { toggleNativeNotifications() }
        items += PaletteItem("↵", "Enter = newline", if (enterNewlineEnabled()) "Currently ON — Send button submits" else "Currently OFF") { toggleEnterNewline() }
        items += PaletteItem("⚡", "Battery unrestricted", "Stop Android from freezing Muse in background") { requestBatteryExemption() }
        items += PaletteItem("🛠", "Setup check", "Engine, notifications, battery & autostart in one screen") { showEngineSetupCard() }
        items += PaletteItem("📥", "Downloads", "Open, share or delete files saved from Muse") { showDownloadsManager() }
        items += PaletteItem("🌐", "Network & VPN", "Proxy, system VPN, live IP collision check") { showNetworkControlDialog() }
        items += PaletteItem("🔎", "Find in page", "Search text on this page") { openFindBar() }
        items += PaletteItem("↻", "Reload", "Reload current account") { webViews[slot]?.reload() }
        items += PaletteItem("📚", "All accounts", "${slotOrder.size} accounts") { showTabOverviewDialog() }
        items += PaletteItem("➕", "New account", "Fresh isolated profile") { createNewSlots(1, switchToLast = true) }
        items += PaletteItem("📑", "Duplicate account", "Clone this account's settings") { duplicateSlot(slot) }
        items += PaletteItem("🕘", "History", "Pages visited in this account") { showHistoryList() }
        items += PaletteItem("⭐", "Saved pages", "Your starred pages") { showBookmarkList() }
        items += PaletteItem("💾", "Backup / restore", "Encrypted export & import") { showBackupDialog() }
        items += PaletteItem("🔒", "Toggle app lock", if (lockEnabled()) "Currently ON" else "Currently OFF") { toggleAppLock() }
        items += PaletteItem("🙈", "Toggle screenshot block", if (secureEnabled()) "Currently ON" else "Currently OFF") { toggleSecureWindow() }

        val input = styledInput("Search accounts, pages, 2FA, commands — or type a URL", "")
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        var dialog: Dialog? = null

        fun render(raw: String) {
            list.removeAllViews()
            val q = raw.trim()
            val needle = q.lowercase()
            if (q.isNotEmpty()) {
                val target = resolveInput(q)
                list.addView(buildPaletteRow(PaletteItem("🔍", "Go: $q", target) { loadGuarded(slot, target) }) {
                    dialog?.dismiss()
                })
            }
            val pool = if (needle.isEmpty()) items else items.filter {
                it.title.lowercase().contains(needle) || it.sub.lowercase().contains(needle)
            }
            pool.take(25).forEach { list.addView(buildPaletteRow(it) { dialog?.dismiss() }) }
        }

        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                render(s?.toString() ?: "")
            }
            override fun afterTextChanged(s: Editable?) {}
        })
        render("")

        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(300))
                .apply { topMargin = dp(10) }
            addView(list)
        }
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        body.addView(input)
        body.addView(scroll)

        val shown = showCard(title = "⌘ Command palette", content = body, buttons = listOf(DlgBtn("Close", "#A1A1AA")))
        dialog = shown
        input.requestFocus()
        shown.window?.setSoftInputMode(
            WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        )
    }

    // ----- health center -----

    private fun buildHealthReport(): String {
        val fmt = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US)
        val sb = StringBuilder()
        val versionName = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull() ?: "?"
        sb.append("App: $instanceDisplayName v$versionName (pkg: $packageName)\n")
        sb.append("Device: ${Build.MANUFACTURER} ${Build.MODEL} • API ${Build.VERSION.SDK_INT}\n")
        val wvPkg = runCatching { WebViewCompat.getCurrentWebViewPackage(this) }.getOrNull()
        sb.append("WebView: ${if (wvPkg != null) "${wvPkg.packageName} ${wvPkg.versionName}" else "UNAVAILABLE"}\n")
        sb.append("Isolated profiles: ${if (multiProfile()) "OK" else "NOT SUPPORTED"}\n")
        sb.append("Client Hints (Sec-CH-UA): ${if (runCatching { WebViewFeature.isFeatureSupported(WebViewFeature.USER_AGENT_METADATA) }.getOrDefault(false)) "Chrome Spoofed" else "Default"}\n")
        val reqWithOk = runCatching { WebViewFeature.isFeatureSupported(WebViewFeature.REQUESTED_WITH_HEADER_ALLOW_LIST) }.getOrDefault(false)
        sb.append("X-Requested-With stripped: ${if (reqWithOk) "OK" else "NOT SUPPORTED"}\n")
        val keyOk = runCatching {
            val enc = VaultCrypto.encrypt("health-check")
            VaultCrypto.isEncrypted(enc) && VaultCrypto.decrypt(enc) == "health-check"
        }.getOrDefault(false)
        sb.append("Vault encryption: ${if (keyOk) "OK" else "FAILED"}\n")
        sb.append("Internet: ${if (isOnline) "online" else "OFFLINE"} • System VPN: ${if (isSystemVpnConnected) "ON" else "off"}\n")
        sb.append("Accounts: ${slotOrder.size} total • ${webViews.size} warm • Sessions: ${slotOrder.count { hasSession(it) }}/${slotOrder.size}\n")
        sb.append("UA: ${getSlotUserAgent(activeSlot).take(120)}\n")
        sb.append("Background engine: ${if (!keepAliveEnabled()) "off" else if (MuseKeepAliveService.isRunning) "ON (service running)" else "ON (service NOT running)"} • Battery: ${if (isIgnoringBatteryOptimizations()) "unrestricted" else "optimized (may freeze)"}\n")
        sb.append("Storage free: ${runCatching { android.text.format.Formatter.formatShortFileSize(this, android.os.StatFs(Environment.getExternalStorageDirectory().path).availableBytes) }.getOrDefault("?")} • Downloads saved: ${readDownloads().size} • Script injection: ${if (docStartSupported) "document-start" else "fallback"}\n")
        sb.append("Notifications: ${if (NotificationManagerCompat.from(this).areNotificationsEnabled()) "allowed" else "BLOCKED"} • Muse alerts: ${if (nativeNotificationsEnabled()) "on" else "off"} • Enter=newline: ${if (enterNewlineEnabled()) "on" else "off"}\n")
        val hNow = slotHealthMap[activeSlot]
        val totalWs = slotHealthMap.values.sumOf { it.openWs }
        val totalTasks = slotHealthMap.values.sumOf { it.activeTasks }
        val totalErrs = slotHealthMap.values.sumOf { it.fetchErrors }
        sb.append("Transport (v11): state=${hNow?.state ?: "OK"} • WS open=$totalWs • active tasks=$totalTasks • fetch errs=$totalErrs\n")
        sb.append("Self-heal: auto=${if (autoHealEnabled()) "ON" else "off"} • heals=$totalHeals (last: $lastHealReason) • Mobile layout fix=${if (mobileLayoutFixEnabled()) "ON" else "off"}\n")

        val crashes = CrashGuard.crashes(prefs)
        sb.append("\nFatal crashes logged: ${crashes.size}\n")
        crashes.take(3).forEach { c ->
            sb.append("• ${fmt.format(Date(c.optLong("t")))} ${c.optString("msg")}\n")
        }
        val softs = CrashGuard.softs(prefs)
        sb.append("\nBlocked errors (app kept running): ${softs.size}\n")
        softs.take(6).forEach { sb.append("• ${fmt.format(Date(it.optLong("t")))} [${it.optString("tag")}] ${it.optString("msg")}\n") }
        return sb.toString().trimEnd()
    }

    private fun showHealthCenter() {
        val report = buildHealthReport()
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val reportScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(300))
            setBackgroundColor(Color.TRANSPARENT)
        }
        reportScroll.addView(TextView(this).apply {
            text = report
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#D4D4D8"))
            setLineSpacing(0f, 1.12f)
            setTextIsSelectable(true)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = strokedPill("#0B0B0F", "#2A2A35", 12, 1)
        })
        body.addView(reportScroll)

        val row1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, 0)
        }
        val row2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, dp(2))
        }
        val btnCopy = actionChip("Copy report", "#C7D2FE", "#1E1B4B", "#4338CA")
        val btnRepair = actionChip("Repair", "#34D399", "#022C22", "#065F46")
        val shieldOn = prefs.getBoolean("crash_shield", true)
        val btnShield = actionChip(if (shieldOn) "Shield: ON" else "Shield: OFF", "#FDE68A", "#33260A", "#92400E")
        val btnClear = actionChip("Clear logs", "#FCA5A5", "#2D1619", "#991B1B")
        (btnCopy.layoutParams as LinearLayout.LayoutParams).marginEnd = dp(4)
        (btnRepair.layoutParams as LinearLayout.LayoutParams).marginStart = dp(4)
        (btnShield.layoutParams as LinearLayout.LayoutParams).marginEnd = dp(4)
        (btnClear.layoutParams as LinearLayout.LayoutParams).marginStart = dp(4)
        row1.addView(btnCopy)
        row1.addView(btnRepair)
        row2.addView(btnShield)
        row2.addView(btnClear)
        body.addView(row1)
        body.addView(row2)

        val dialog = showCard(title = "🩺 Health Center", content = body, buttons = listOf(DlgBtn("Close", "#A1A1AA")))

        btnCopy.setOnClickListener { copyToClipboard("Health Report", report) }
        btnRepair.setOnClickListener {
            dialog.dismiss()
            safe("repair") {
                flushProfileDeletes()
                isSystemVpnConnected = checkSystemVpnNow()
                syncNetworkRouting(silent = true)
                switchAccount(activeSlot, forceNewLoad = false, recreateSlot = true)
            }
            toast("Repair complete — active account rebuilt")
        }
        btnShield.setOnClickListener {
            val next = !prefs.getBoolean("crash_shield", true)
            prefs.edit().putBoolean("crash_shield", next).apply()
            btnShield.text = if (next) "Shield: ON" else "Shield: OFF"
            toast(if (next) "Crash shield ON" else "Crash shield OFF")
        }
        btnClear.setOnClickListener {
            CrashGuard.clear(prefs)
            dialog.dismiss()
            toast("Crash & error logs cleared")
        }
    }

    // ==================== V8: MUSE MULTI-ACCOUNT EDITION ====================

    private val museHosts = listOf(
        "muse.ai", "meta.com", "meta.ai", "facebook.com", "fb.com",
        "fbcdn.net", "facebook.net", "instagram.com", "messenger.com", "whatsapp.com"
    )
    private val authHosts = listOf(
        "google.com", "gstatic.com", "googleusercontent.com", "apple.com",
        "stripe.com", "paypal.com", "recaptcha.net"
    )

    private fun hostMatches(host: String, root: String): Boolean = host == root || host.endsWith(".$root")

    private fun isMuseHost(host: String?): Boolean =
        !host.isNullOrBlank() && museHosts.any { hostMatches(host.lowercase(), it) }

    private fun isAllowedHost(host: String?): Boolean =
        isMuseHost(host) || (!host.isNullOrBlank() && authHosts.any { hostMatches(host.lowercase(), it) })

    private fun museOnly(): Boolean = prefs.getBoolean("muse_only", true)

    private fun toggleMuseOnly() {
        prefs.edit().putBoolean("muse_only", !museOnly()).apply()
        toast(if (museOnly()) "Muse-only lock ON — other sites open in your browser" else "Muse-only lock OFF — any site opens inside accounts")
    }

    private fun isAllowedNavigation(uri: Uri): Boolean = !museOnly() || isAllowedHost(uri.host)

    private fun openExternallyGuard(uri: Uri) {
        toast("Muse-only lock: opened in your browser")
        try {
            startActivity(Intent(Intent.ACTION_VIEW, uri))
        } catch (_: Exception) {
            toast("No browser found")
        }
    }

    private fun routePopupTarget(view: WebView?, url: String) {
        val uri = Uri.parse(url)
        if (isAllowedNavigation(uri)) view?.loadUrl(url) else openExternallyGuard(uri)
    }

    private fun loadGuarded(slot: Int, url: String) {
        val uri = Uri.parse(url)
        if (isAllowedNavigation(uri)) {
            webViews[slot]?.loadUrl(url)
        } else {
            confirmCard(
                "Leave muse.ai?",
                "Muse-only lock is ON. Open ${hostOf(url) ?: url} in your browser instead?",
                "Open"
            ) { openExternallyGuard(uri) }
        }
    }

    private fun hasSession(slot: Int): Boolean = runCatching {
        !cookieManagerFor(slot).getCookie("https://muse.ai").isNullOrBlank()
    }.getOrDefault(false)

    private fun accountSubtitle(slot: Int): String {
        val mail = getSlotEmail(slot)
        val state = if (hasSession(slot)) "session stored" else "signed out"
        return (if (mail.isNotBlank()) mail else "no email saved") + " • " + state
    }

    private fun showQuickCredentialPicker(slot: Int) {
        val mail = getSlotEmail(slot)
        val pass = getSlotNote(slot)
        val otp = TotpAuth.generate(getSlotTotp(slot))
        val items = mutableListOf<PaletteItem>()
        if (mail.isNotBlank()) {
            items += PaletteItem("✉️", "Copy Email", mail) { copyToClipboard("Account Email", mail) }
        }
        if (pass.isNotBlank()) {
            items += PaletteItem("🔐", "Copy Password", "••••••••••••") { copyToClipboard("Account Password", pass, sensitive = true) }
        }
        if (otp != null) {
            items += PaletteItem("🔢", "Copy 2FA Code: ${otp.first}", "${otp.second}s remaining") {
                copyToClipboard("2FA Code", otp.first, sensitive = true)
            }
        }
        if (items.isEmpty()) {
            showTabPowerMenu(slot)
        } else {
            showPickList("Quick Copy • ${getSlotName(slot)}", items, "No credentials saved.")
        }
    }

    private fun autofillLogin(slot: Int) {
        val wv = webViews[slot]
        if (wv == null) {
            toast("Account is still loading")
            return
        }
        val email = getSlotEmail(slot)
        val pass = getSlotNote(slot)
        val otpCode = TotpAuth.generate(getSlotTotp(slot))?.first.orEmpty()
        if (email.isBlank() && pass.isBlank() && otpCode.isBlank()) {
            toast("Save an email, password, or 2FA key first")
            showTabPowerMenu(slot)
            return
        }
        if (!isMuseHost(hostOf(wv.url))) {
            toast("Open the muse.ai / Meta sign-in page first")
            return
        }
        val qe = JSONObject.quote(email)
        val qp = JSONObject.quote(pass)
        val qo = JSONObject.quote(otpCode)
        val js = """
            (function() {
                var email = $qe, pass = $qp, otp = $qo;
                function setVal(el, v) {
                    if (!el || v === '') return false;
                    var d = Object.getOwnPropertyDescriptor(Object.getPrototypeOf(el), 'value');
                    if (d && d.set) { d.set.call(el, v); } else { el.value = v; }
                    el.dispatchEvent(new Event('input', {bubbles: true}));
                    el.dispatchEvent(new Event('change', {bubbles: true}));
                    return true;
                }
                var e = document.querySelector('input[type=email],input[autocomplete=username],input[name*=mail i],input[id*=mail i],input[name*=user i]');
                var p = document.querySelector('input[type=password]');
                var o = document.querySelector('input[autocomplete=one-time-code],input[name*=code i],input[name*=otp i],input[id*=code i],input[inputmode=numeric]');
                var a = setVal(e, email), b = setVal(p, pass), c = (!a && !b) ? setVal(o, otp) : false;
                return (a ? 'E' : '') + (b ? 'P' : '') + (c ? 'O' : '');
            })();
        """.trimIndent()
        wv.evaluateJavascript(js) { raw ->
            val r = raw?.trim('"').orEmpty()
            toast(
                when {
                    r.contains("E") && r.contains("P") -> "Email & password filled"
                    r.contains("E") -> "Email filled"
                    r.contains("P") -> "Password filled"
                    r.contains("O") -> "2FA code ($otpCode) filled"
                    else -> "No sign-in or 2FA form found on this page"
                }
            )
            loginOfferSlot = -1
            refreshStatusStrip()
        }
    }

    private fun maybeOfferLoginFill(slot: Int, url: String?) {
        if (slot != activeSlot) return
        val u = url?.lowercase().orEmpty()
        val looksLikeLogin = u.contains("login") || u.contains("signin") || u.contains("sign-in") || u.contains("/auth")
        val hasCreds = getSlotEmail(slot).isNotBlank() || getSlotTotp(slot).isNotBlank()
        loginOfferSlot = if (looksLikeLogin && hasCreds && isMuseHost(hostOf(url))) slot else -1
        refreshStatusStrip()
    }

    private fun onStatusStripTap() {
        when {
            !isOnline -> showHealthCenter()
            activeSlotNeedsHeal() != null -> {
                val now = SystemClock.elapsedRealtime()
                if (now - lastStatusStripHealTapMs < 15_000L) {
                    lastStatusStripHealTapMs = 0L
                    cleanReloadSlotKeepingDraft(activeSlot)
                } else {
                    lastStatusStripHealTapMs = now
                    softHealSlot(activeSlot, "status-strip", forceWsReset = true, notifyUser = true)
                }
            }
            signupBlockedSlot == activeSlot -> showMetaSignupAssistant()
            loginOfferSlot == activeSlot -> autofillLogin(activeSlot)
            else -> showHealthCenter()
        }
    }

    private fun runVideoJs(body: String) {
        val wv = webViews[activeSlot] ?: return
        val js = "(function(){function all(d){var a=Array.prototype.slice.call(d.querySelectorAll('video'));" +
            "Array.prototype.slice.call(d.querySelectorAll('iframe')).forEach(function(f){try{a=a.concat(all(f.contentDocument));}catch(e){}});return a;}" +
            "var v=all(document)[0];if(!v)return 'none';" + body + "})();"
        wv.evaluateJavascript(js) { raw ->
            val r = raw?.trim('"').orEmpty()
            toast(if (r == "none" || r.isBlank() || r == "null") "No video found on this page" else r)
        }
    }

    private fun showVideoTools() {
        val acts = mutableListOf<Act>()
        acts += Act("⏯", "Play / pause") { runVideoJs("if(v.paused){v.play();return 'Playing';}v.pause();return 'Paused';") }
        acts += Act("⏪", "Back 10s") { runVideoJs("v.currentTime=Math.max(0,v.currentTime-10);return 'Back 10 s';") }
        acts += Act("⏩", "Forward 10s") { runVideoJs("v.currentTime=v.currentTime+10;return 'Forward 10 s';") }
        for (rate in listOf("0.75", "1", "1.25", "1.5", "2")) {
            val icon = when (rate) {
                "0.75" -> "🐢"
                "1" -> "▶"
                "1.25" -> "🐇"
                "1.5" -> "🚀"
                else -> "⚡"
            }
            acts += Act(icon, "Speed ${rate}x") { runVideoJs("v.playbackRate=$rate;return 'Speed '+v.playbackRate+'x';") }
        }
        acts += Act("🔁", "Loop") { runVideoJs("v.loop=!v.loop;return v.loop?'Loop on':'Loop off';") }
        acts += Act("🔇", "Mute") { runVideoJs("v.muted=!v.muted;return v.muted?'Muted':'Sound on';") }
        acts += Act("🔄", "Auto-landscape", active = prefs.getBoolean("auto_landscape", true)) {
            val next = !prefs.getBoolean("auto_landscape", true)
            prefs.edit().putBoolean("auto_landscape", next).apply()
            toast(if (next) "Fullscreen video rotates to landscape" else "Fullscreen keeps your orientation")
        }
        showSheet("🎬 Video tools • ${getSlotName(activeSlot)}", acts)
    }

    private fun showQuickToolsMenu() {
        val slot = activeSlot
        val savedNow = isBookmarked(webViews[slot]?.url)
        val acts = mutableListOf<Act>()
        acts += Act("⚡", "Heal / Reconnect") { softHealSlot(slot, "quick-menu", forceWsReset = true, notifyUser = true) }
        acts += Act("🔑", "Fill login / 2FA") { autofillLogin(slot) }
        acts += Act("🧭", "Sign-Up Helper") { showMetaSignupAssistant() }
        acts += Act("🎬", "Video tools") { showVideoTools() }
        acts += Act("👥", "Accounts (${slotOrder.size})") { showTabOverviewDialog() }
        acts += Act("⇄", "Last account") { switchToLastAccount() }
        acts += Act("🔎", "Find in page") { openFindBar() }
        acts += Act("🌐", "Network & VPN") { showNetworkControlDialog() }
        acts += Act(if (savedNow) "★" else "☆", if (savedNow) "Saved" else "Save page", active = savedNow) { toggleBookmark() }
        acts += Act("➕", "New account") { createNewSlots(1, switchToLast = true) }
        acts += Act("⚙️", "More…") { showAllToolsMenu() }
        showSheet("${getSlotName(slot)} • $instanceDisplayName", acts)
    }

    private fun switchToLastAccount() {
        val prev = recentUsageOrder.lastOrNull { it != activeSlot && slotOrder.contains(it) }
        if (prev == null) toast("No previous account yet") else switchAccount(prev, forceNewLoad = false)
    }

    private fun rebuildAccountBar() {
        resetAccountBar()
        slotTabViews.clear()
        for (s in slotOrder) addAccountTab(s)
        updateTabCounter()
        highlightActiveTab(activeSlot)
    }

    private fun moveAccount(slot: Int, delta: Int) {
        val from = slotOrder.indexOf(slot)
        val to = from + delta
        if (from < 0 || to !in slotOrder.indices) {
            toast("Already at the end")
            return
        }
        slotOrder.removeAt(from)
        slotOrder.add(to, slot)
        saveSlotOrder()
        rebuildAccountBar()
        toast("Moved ${getSlotName(slot)}")
    }

    private fun signOutAllAccounts() {
        for (s in slotOrder.toList()) {
            runCatching {
                cookieManagerFor(s).removeAllCookies(null)
                cookieManagerFor(s).flush()
            }
            clearStorageFor(s)
        }
        webViews.values.toList().forEach { runCatching { it.reload() } }
        highlightActiveTab(activeSlot)
        toast("Signed out of all accounts")
    }

    private fun extractMuseUrl(text: String?): String? {
        if (text.isNullOrBlank()) return null
        val found = Regex("https?://[^\\s]+").find(text) ?: return null
        val candidate = found.value.trimEnd('.', ',', ')', ']', '"')
        return if (isMuseHost(Uri.parse(candidate).host)) candidate else null
    }

    private fun handleIncomingIntent(incoming: Intent?) {
        if (incoming == null) return
        val url = when (incoming.action) {
            Intent.ACTION_VIEW -> incoming.data?.toString()?.takeIf { isMuseHost(Uri.parse(it).host) }
            Intent.ACTION_SEND -> extractMuseUrl(incoming.getStringExtra(Intent.EXTRA_TEXT))
            else -> null
        } ?: return
        mainHandler.postDelayed({ if (!isFinishing && !needsUnlock) showAccountPicker(url) }, 350)
    }

    private fun showAccountPicker(url: String) {
        val items = slotOrder.map { s ->
            PaletteItem(if (hasSession(s)) "🟢" else "⚪", getSlotName(s), accountSubtitle(s)) {
                switchAccount(s, forceNewLoad = false)
                webViews[s]?.loadUrl(url)
            }
        }
        showPickList("Open in which account?", items, "No accounts yet.")
    }

    private fun showWelcomeIfNeeded() {
        if (prefs.getBoolean("welcome_v11", false)) return
        prefs.edit().putBoolean("welcome_v11", true).apply()
        mainHandler.postDelayed({ if (!isFinishing && !needsUnlock) showWelcomeStep(0) }, 700)
    }

    private fun showWelcomeStep(step: Int) {
        val pages = listOf(
            "👥  Many muse.ai accounts, one app" to
                "Every account has its own isolated cookies, storage and login session. Green dots on bottom tabs show which accounts are signed in. Long-press any account to edit name, email, password, 2FA key and colour.",
            "🔑  One-tap login & 2FA Authenticator" to
                "Save your email, password and optional 2FA secret key (AES-256 encrypted). Tap the green Fill chip to auto-fill login forms or live 6-digit 2FA codes.",
            "🧭  Chrome Client-Hints & Brave / Via Bypass" to
                "v8.1 spoofs Chrome Client Hints (Sec-CH-UA) and watches for Meta's sign-up block modal. If Meta rate-limits your IP, rotate VPN/Airplane mode or create in Brave / Via and sign in here.",
            "🎬  Built for video & safety" to
                "Fullscreen rotates to landscape and keeps the screen awake. Use ⌘ in the top bar for instant search across accounts, 2FA codes, history and saved pages.",
            "⚡  Self-healing sockets, mobile split-pane fix & live engine (v11)" to
                "v11 automatically detects zombie WebSockets, 'Still sending' stalls, and failed scheduled-tasks refreshes—healing them on resume, WiFi/4G handoff, or via 1-tap ⚡ Heal / Reconnect (also in your notification shade!). Crushed task drawers now swipe smoothly with a ⇄ Detail / Steps toggle."
        )
        val (title, message) = pages[step]
        val last = step == pages.lastIndex
        showCard(
            title = title,
            message = message,
            buttons = listOf(
                DlgBtn(if (last) "Close" else "Skip", "#A1A1AA"),
                DlgBtn(if (last) "Start" else "Next ›", "#34D399") { if (!last) showWelcomeStep(step + 1) }
            )
        )
    }

    private fun genuineIdentity(): Boolean = prefs.getBoolean("genuine_identity", true)

    private fun toggleGenuineIdentity() {
        prefs.edit().putBoolean("genuine_identity", !genuineIdentity()).apply()
        webViews.keys.toList().forEach { discardWebView(it) }
        switchAccount(activeSlot, forceNewLoad = false)
        toast(
            if (genuineIdentity()) "Chrome-Clean UA & Sec-CH-UA ON"
            else "Per-account identity variety ON"
        )
    }

    // ==================== V9: BACKGROUND ENGINE, ALERTS, LARGE UPLOADS & ZERO-FAIL DOWNLOADS ====================

    private fun keepAliveEnabled(): Boolean = prefs.getBoolean("keep_alive", true)
    private fun enterNewlineEnabled(): Boolean = prefs.getBoolean("enter_newline", true)
    private fun nativeNotificationsEnabled(): Boolean = prefs.getBoolean("native_notifications", true)
    private fun mobileLayoutFixEnabled(): Boolean = prefs.getBoolean("mobile_layout_fix", true)
    private fun autoHealEnabled(): Boolean = prefs.getBoolean("auto_heal_enabled", true)

    private fun toggleMobileLayoutFix() {
        val next = !mobileLayoutFixEnabled()
        prefs.edit().putBoolean("mobile_layout_fix", next).apply()
        applyCoreConfigLive()
        toast(if (next) "Mobile split-pane & drawer fix ON" else "Mobile layout fix OFF")
    }

    private fun toggleAutoHeal() {
        val next = !autoHealEnabled()
        prefs.edit().putBoolean("auto_heal_enabled", next).apply()
        applyCoreConfigLive()
        toast(if (next) "Auto-heal for stuck sends & tasks ON" else "Auto-heal OFF (manual Heal still available)")
    }

    private val docStartSupported: Boolean by lazy {
        runCatching { WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT) }.getOrDefault(false)
    }

    /** Starts the foreground keep-alive service (only legal while the app is visible, which is where we call it). */
    private fun startBackgroundEngineIfEnabled() {
        if (!keepAliveEnabled() || safeMode) return
        if (MuseKeepAliveService.isRunning) return
        if (!MuseKeepAliveService.start(this)) {
            CrashGuard.softLog(prefs, "keepalive-start", IllegalStateException("foreground service start refused"))
        }
    }

    private fun toggleKeepAlive() {
        val next = !keepAliveEnabled()
        prefs.edit().putBoolean("keep_alive", next).apply()
        if (next) {
            startBackgroundEngineIfEnabled()
            toast("Background engine ON — Muse keeps running when you leave the app")
            promptBatteryExemptionOnce()
        } else {
            MuseKeepAliveService.stop(this)
            toast("Background engine OFF")
            // Re-apply the normal pause behaviour to the hidden WebViews.
            webViews.forEach { (id, wv) -> if (id != activeSlot) runCatching { wv.onPause() } }
        }
        applyCoreConfigLive()
    }

    private fun toggleEnterNewline() {
        val next = !enterNewlineEnabled()
        prefs.edit().putBoolean("enter_newline", next).apply()
        applyCoreConfigLive()
        toast(if (next) "Keyboard Enter = new line (use the Send button to submit)" else "Keyboard Enter sends again")
    }

    private fun toggleNativeNotifications() {
        val next = !nativeNotificationsEnabled()
        prefs.edit().putBoolean("native_notifications", next).apply()
        applyCoreConfigLive()
        toast(if (next) "Muse alerts ON — notifies when a task finishes in background" else "Muse alerts OFF")
    }

    private fun requestRuntimePermissionsOnce() {
        if (isFinishing || isDestroyed || needsUnlock) return
        val needsNotif = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !hasPerm(Manifest.permission.POST_NOTIFICATIONS)
        if (needsNotif && !prefs.getBoolean("notif_perm_asked", false)) {
            prefs.edit().putBoolean("notif_perm_asked", true).apply()
            try {
                notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            } catch (_: Exception) {
            }
        }
        promptBatteryExemptionOnce()
    }

    private fun isIgnoringBatteryOptimizations(): Boolean = runCatching {
        (getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(packageName)
    }.getOrDefault(false)

    /** Asked once (the old bundle re-asked on every launch). Always reachable later from the tools menu. */
    private fun promptBatteryExemptionOnce() {
        if (!keepAliveEnabled() || isIgnoringBatteryOptimizations()) return
        if (prefs.getBoolean("battery_prompted", false)) return
        if (isFinishing || isDestroyed || needsUnlock) return
        prefs.edit().putBoolean("battery_prompted", true).apply()
        confirmCard(
            "Keep $instanceDisplayName running in background?",
            "Set battery to \"Unrestricted\" so Android (and MIUI / HyperOS / One UI) does not freeze Muse when you leave the app. You can change this later from ⚙️ More… → Battery.",
            "Allow"
        ) { requestBatteryExemption() }
    }

    @SuppressLint("BatteryLife")
    private fun requestBatteryExemption() {
        if (isIgnoringBatteryOptimizations()) {
            toast("Battery is already unrestricted")
            return
        }
        try {
            startActivity(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:$packageName")
                }
            )
        } catch (_: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (_: Exception) {
                toast("Open Settings → Apps → $instanceDisplayName → Battery → Unrestricted", true)
            }
        }
    }

    /** Streaming picker: works for 20 MB – 1 GB+ files and for accept=".pdf"-style extension lists. */
    private fun launchLargeFileChooser(
        callback: ValueCallback<Array<Uri>>,
        params: WebChromeClient.FileChooserParams?
    ): Boolean {
        filePathCallback?.onReceiveValue(null)
        filePathCallback = callback
        try {
            fileChooserLauncher.launch(MuseWebHardening.buildOpenDocumentIntent(params))
        } catch (_: Exception) {
            filePathCallback?.onReceiveValue(null)
            filePathCallback = null
        }
        return true
    }

    private fun coreConfig(slot: Int = activeSlot): MuseJsPayloads.Config = MuseJsPayloads.Config(
        keepAliveSpoof = keepAliveEnabled(),
        enterNewline = enterNewlineEnabled(),
        notifications = nativeNotificationsEnabled(),
        layoutFix = mobileLayoutFixEnabled(),
        autoHeal = autoHealEnabled(),
        isDesktop = isSlotDesktop(slot)
    )

    /** (Re)registers the document-start core script for a slot so future navigations use the current settings. */
    private fun installCoreScripts(wv: WebView, slot: Int) {
        slotScriptHandlers.remove(slot)?.forEach { runCatching { it.remove() } }
        val nonce = slotNonces[slot] ?: return
        val script = MuseJsPayloads.buildCoreScript(slot, getSlotName(slot), nonce, coreConfig(slot))
        slotCoreScripts[slot] = script
        if (!docStartSupported) return
        try {
            val handler = WebViewCompat.addDocumentStartJavaScript(
                wv,
                script,
                MuseWebHardening.coreScriptOrigins(museHosts)
            )
            slotScriptHandlers.getOrPut(slot) { mutableListOf() }.add(handler)
        } catch (t: Throwable) {
            CrashGuard.softLog(prefs, "core-script", t)
        }
    }

    /** Flips the live flags in already-loaded pages and refreshes the document-start script for new pages. */
    private fun applyCoreConfigLive() {
        val keep = keepAliveEnabled()
        val enter = enterNewlineEnabled()
        val alerts = nativeNotificationsEnabled()
        val layoutFix = mobileLayoutFixEnabled()
        val autoHeal = autoHealEnabled()
        for ((slot, wv) in webViews.toMap()) {
            val desk = isSlotDesktop(slot)
            runCatching {
                wv.evaluateJavascript(
                    "(function(){var c=window.__MUSE_CFG;if(c){c.spoof=$keep;c.enterNewline=$enter;c.notifications=$alerts;c.layoutFix=$layoutFix;c.autoHeal=$autoHeal;c.isDesktop=$desk;}if(typeof window.__museRefreshLayoutFix==='function'){window.__museRefreshLayoutFix();}})();",
                    null
                )
                installCoreScripts(wv, slot)
            }
        }
    }

    /** Soft-heals a single slot: flushes cookies, closes zombie sockets, pulses controlled wake & retries scheduled tasks. */
    private fun softHealSlot(slot: Int, reason: String, forceWsReset: Boolean = false, notifyUser: Boolean = false) {
        val wv = webViews[slot] ?: return
        runCatching { cookieManagerFor(slot).flush() }
        val qReason = JSONObject.quote(reason)
        val js = "(function(){if(typeof window.__museSoftWake==='function'){return window.__museSoftWake($qReason,$forceWsReset);}return 'no-hook';})();"
        wv.evaluateJavascript(js) { res ->
            lastHealAtMs = SystemClock.elapsedRealtime()
            lastHealReason = "$reason (slot $slot)"
            totalHeals++
            if (res != null && res.contains("no-hook") && notifyUser) {
                cleanReloadSlotKeepingDraft(slot)
            } else if (notifyUser) {
                toast("Healing sockets & refreshing tasks… (tap banner again for clean reload)")
            }
            slotHealthMap[slot] = (slotHealthMap[slot] ?: SlotHealth()).copy(
                state = "OK",
                stuckSendSec = 0,
                updatedAt = SystemClock.elapsedRealtime()
            )
            refreshStatusStrip()
            highlightActiveTab(activeSlot)
            updateServiceTelemetryNotification(force = true)
        }
    }

    private fun softHealAllWebViews(reason: String, forceWsReset: Boolean = false) {
        if (!isOnline) return
        val targets = webViews.keys.toList()
        if (targets.isEmpty()) return
        for (s in targets) {
            softHealSlot(s, reason, forceWsReset = forceWsReset, notifyUser = false)
        }
    }

    /** Backs up any unsent prompt into sessionStorage, flushes cookies, and cleanly reloads the active tab. */
    private fun cleanReloadSlotKeepingDraft(slot: Int) {
        val wv = webViews[slot] ?: return
        runCatching { cookieManagerFor(slot).flush() }
        wv.evaluateJavascript("(function(){if(typeof window.__museBackupDraft==='function'){window.__museBackupDraft();}return 'ok';})();") {
            slotHealthMap.remove(slot)
            refreshStatusStrip()
            toast("Reloading cleanly (draft preserved)…")
            wv.reload()
        }
    }

    private fun updateServiceTelemetryNotification(force: Boolean = false) {
        if (!MuseKeepAliveService.isRunning) return
        val warm = webViews.size
        val ws = slotHealthMap.values.sumOf { it.openWs }
        val tasks = slotHealthMap.values.sumOf { it.activeTasks }
        val degradedSlot = slotHealthMap.entries.firstOrNull {
            it.value.state in setOf("STUCK_SEND", "TASKS_FAILED", "STALE", "RESPONSE_ERROR")
        }
        val (text, degraded) = when {
            !isOnline -> "Offline — waiting for network • $warm warm" to true
            degradedSlot != null -> "${getSlotName(degradedSlot.key)}: ${degradedSlot.value.detail.ifBlank { "stalled" }} — tap Reconnect" to true
            tasks > 0 -> "Live • $tasks active task • $ws WS • $warm warm" to false
            ws > 0 -> "Live • $ws WS open • $warm warm • Tap to return" to false
            else -> "Monitoring $warm warm account(s) • Tap to return" to false
        }
        MuseKeepAliveService.updateStatus(this, text, degraded = degraded, force = force)
    }

    /** Runs the core script directly when the WebView has no DOCUMENT_START_SCRIPT support (guarded against double-run in JS). */
    private fun injectCoreScriptFallback(slot: Int, view: WebView?, url: String?) {
        if (docStartSupported || view == null) return
        if (!isMuseHost(hostOf(url))) return
        val script = slotCoreScripts[slot] ?: return
        runCatching { view.evaluateJavascript(script, null) }
    }

    private fun buildBridgeCallbacks(slot: Int): MuseHardcoreBridge.Callbacks = object : MuseHardcoreBridge.Callbacks {
        override fun isTrustedHost(host: String?): Boolean = isMuseHost(host)

        override fun cookiesFor(url: String): String {
            fun read(): String = runCatching { cookieManagerFor(slot).getCookie(url).orEmpty() }.getOrDefault("")
            if (Looper.myLooper() == Looper.getMainLooper()) return read()
            val box = arrayOfNulls<String>(1)
            val latch = java.util.concurrent.CountDownLatch(1)
            mainHandler.post {
                box[0] = read()
                latch.countDown()
            }
            runCatching { latch.await(2, java.util.concurrent.TimeUnit.SECONDS) }
            return box[0].orEmpty()
        }

        override fun isUserLookingAtSlot(slot: Int): Boolean = activityVisible && slot == activeSlot && !needsUnlock

        override fun notificationsEnabled(): Boolean = nativeNotificationsEnabled()

        override fun hasLegacyStoragePermission(): Boolean =
            Build.VERSION.SDK_INT > Build.VERSION_CODES.P || hasPerm(Manifest.permission.WRITE_EXTERNAL_STORAGE)

        override fun requestLegacyStoragePermission() {
            mainHandler.post {
                if (isFinishing || isDestroyed) return@post
                runCatching { storagePermLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE) }
            }
        }

        override fun onDownloadSaved(name: String, mime: String, uri: String, size: Long) {
            mainHandler.post { recordDownload(name, mime, uri, size) }
        }

        override fun onHealthTelemetry(
            slot: Int,
            state: String,
            openWs: Int,
            activeTasks: Int,
            stuckSendSec: Int,
            fetchErrors: Int,
            detail: String
        ) {
            mainHandler.post {
                if (isFinishing || isDestroyed) return@post
                slotHealthMap[slot] = SlotHealth(
                    state = state,
                    openWs = openWs,
                    activeTasks = activeTasks,
                    stuckSendSec = stuckSendSec,
                    fetchErrors = fetchErrors,
                    detail = detail,
                    updatedAt = SystemClock.elapsedRealtime()
                )
                if (slot == activeSlot) refreshStatusStrip()
                highlightActiveTab(activeSlot)
                updateServiceTelemetryNotification(force = state != "OK")
            }
        }

        override fun onSignupBlocked(slot: Int) {
            mainHandler.post {
                if (isFinishing || isDestroyed) return@post
                if (signupBlockedSlot == slot) return@post
                signupBlockedSlot = slot
                if (slot == activeSlot) {
                    refreshStatusStrip()
                    showMetaSignupAssistant()
                }
            }
        }
    }

    // ==================== V10: DOWNLOAD MANAGER, SETUP CHECK, OEM SURVIVAL, CRASH-LOOP GUARD ====================

    private fun readDownloads(): MutableList<JSONObject> {
        val out = mutableListOf<JSONObject>()
        val raw = prefs.getString("dl_history", null) ?: return out
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let { out.add(it) }
            }
        } catch (_: Exception) {
        }
        return out
    }

    private fun writeDownloads(list: List<JSONObject>) {
        val arr = JSONArray()
        list.take(40).forEach { arr.put(it) }
        prefs.edit().putString("dl_history", arr.toString()).apply()
    }

    private fun recordDownload(name: String, mime: String, uri: String, size: Long) {
        safe("record-download") {
            val list = readDownloads()
            list.add(
                0,
                JSONObject()
                    .put("name", name)
                    .put("mime", mime)
                    .put("uri", uri)
                    .put("size", size)
                    .put("at", System.currentTimeMillis())
            )
            writeDownloads(list)
        }
    }

    private fun iconForMime(mime: String): String = when {
        mime.startsWith("image/") -> "🖼"
        mime.startsWith("video/") -> "🎬"
        mime.startsWith("audio/") -> "🎵"
        mime.contains("pdf") -> "📕"
        mime.contains("zip") || mime.contains("compressed") -> "🗜"
        mime.contains("epub") || mime.startsWith("text/") -> "📄"
        else -> "📦"
    }

    private fun openDownload(entry: JSONObject) {
        val uri = entry.optString("uri")
        if (uri.isBlank()) {
            toast("File location unknown — look in Downloads/Muse", true)
            return
        }
        try {
            startActivity(
                Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(Uri.parse(uri), entry.optString("mime").ifBlank { "*/*" })
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            )
        } catch (_: Exception) {
            toast("No app can open this file — find it in Downloads/Muse", true)
        }
    }

    private fun shareDownload(entry: JSONObject) {
        val uri = entry.optString("uri")
        if (uri.isBlank()) {
            toast("File location unknown — look in Downloads/Muse", true)
            return
        }
        try {
            val send = Intent(Intent.ACTION_SEND).apply {
                type = entry.optString("mime").ifBlank { "*/*" }
                putExtra(Intent.EXTRA_STREAM, Uri.parse(uri))
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(send, "Share ${entry.optString("name")}"))
        } catch (_: Exception) {
            toast("Could not share this file", true)
        }
    }

    private fun removeDownloadEntry(entry: JSONObject, deleteFile: Boolean) {
        val uriStr = entry.optString("uri")
        val at = entry.optLong("at")
        if (deleteFile) {
            if (uriStr.startsWith("content://media")) {
                runCatching { contentResolver.delete(Uri.parse(uriStr), null, null) }
            } else if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
                val name = entry.optString("name")
                if (name.isNotBlank()) {
                    @Suppress("DEPRECATION")
                    val legacy = File(File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Muse"), name)
                    runCatching { if (legacy.exists()) legacy.delete() }
                }
            }
        }
        writeDownloads(readDownloads().filter { it.optLong("at") != at || it.optString("uri") != uriStr })
    }

    /** In-app list of everything saved from Muse (exports, blobs, signed links) with Open / Share / Delete. */
    private fun showDownloadsManager() {
        val entries = readDownloads()
        val fmt = SimpleDateFormat("MMM d, HH:mm", Locale.getDefault())
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        var dialog: Dialog? = null

        fun mini(label: String, hex: String, onTap: () -> Unit): TextView = TextView(this).apply {
            text = label
            textSize = 11.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor(hex))
            background = strokedPill("#1E1E27", "#34343F", 10, 1)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(8) }
            applyTouchInteractions(this)
            setOnClickListener { onTap() }
        }

        if (entries.isEmpty()) {
            list.addView(TextView(this).apply {
                text = "No downloads yet.\nExports, blobs and files you save from Muse will appear here."
                textSize = 12.5f
                setTextColor(Color.parseColor("#A1A1AA"))
                setLineSpacing(0f, 1.15f)
                setPadding(0, dp(6), 0, dp(6))
            })
        }

        for (entry in entries) {
            val name = entry.optString("name", "file")
            val mime = entry.optString("mime", "")
            val size = entry.optLong("size", 0L)
            val at = entry.optLong("at", 0L)

            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = strokedPill("#18181F", "#2A2A35", 12, 1)
                setPadding(dp(12), dp(10), dp(12), dp(10))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
            }
            row.addView(TextView(this).apply {
                text = "${iconForMime(mime)}  $name"
                textSize = 13f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#F4F4F5"))
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.MIDDLE
            })
            row.addView(TextView(this).apply {
                text = android.text.format.Formatter.formatShortFileSize(this@MainActivity, size) +
                    " • " + fmt.format(Date(at))
                textSize = 11f
                setTextColor(Color.parseColor("#8B8B98"))
                setPadding(0, dp(3), 0, 0)
            })
            val actions = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(8), 0, 0)
            }
            actions.addView(mini("Open", "#34D399") { dialog?.dismiss(); openDownload(entry) })
            actions.addView(mini("Share", "#A5B4FC") { dialog?.dismiss(); shareDownload(entry) })
            actions.addView(mini("Delete", "#FCA5A5") {
                dialog?.dismiss()
                confirmCard("Delete ${name.take(40)}?", "The file is removed from your phone's Downloads/Muse folder.", "Delete", danger = true) {
                    removeDownloadEntry(entry, deleteFile = true)
                    showDownloadsManager()
                }
            })
            row.addView(actions)
            list.addView(row)
        }

        dialog = showCard(
            title = "📥 Downloads (${entries.size})",
            content = list,
            buttons = if (entries.isEmpty()) {
                listOf(DlgBtn("Close", "#A1A1AA"))
            } else {
                listOf(
                    DlgBtn("Clear list", "#FCA5A5") {
                        writeDownloads(emptyList())
                        toast("Download list cleared (files kept)")
                    },
                    DlgBtn("Close", "#A1A1AA")
                )
            },
            bottom = true
        )
    }

    // ----- setup check & OEM survival -----

    private fun openAppDetails() {
        try {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.parse("package:$packageName")
                }
            )
        } catch (_: Exception) {
            toast("Open Settings → Apps → $instanceDisplayName", true)
        }
    }

    private fun openNotificationSettings() {
        try {
            startActivity(
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                    putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                }
            )
        } catch (_: Exception) {
            openAppDetails()
        }
    }

    private fun isAggressiveOem(): Boolean = Build.MANUFACTURER.lowercase(Locale.US) in setOf(
        "xiaomi", "redmi", "poco", "huawei", "honor", "oppo", "realme", "vivo", "iqoo",
        "oneplus", "samsung", "asus", "tecno", "infinix", "itel", "meizu", "lenovo"
    )

    /** Many phone makers add a second "autostart / protected apps" switch on top of Android's battery setting. */
    private fun openOemAutostartSettings() {
        val candidates = listOf(
            "com.miui.securitycenter" to "com.miui.permcenter.autostart.AutoStartManagementActivity",
            "com.huawei.systemmanager" to "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
            "com.huawei.systemmanager" to "com.huawei.systemmanager.optimize.process.ProtectActivity",
            "com.coloros.safecenter" to "com.coloros.safecenter.permission.startup.StartupAppListActivity",
            "com.oppo.safe" to "com.oppo.safe.permission.startup.StartupAppListActivity",
            "com.vivo.permissionmanager" to "com.vivo.permissionmanager.activity.BgStartUpManagerActivity",
            "com.iqoo.secure" to "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity",
            "com.samsung.android.lool" to "com.samsung.android.sm.ui.battery.BatteryActivity",
            "com.oneplus.security" to "com.oneplus.security.chainlaunch.view.ChainLaunchAppListActivity",
            "com.asus.mobilemanager" to "com.asus.mobilemanager.powersaver.PowerSaverSettings"
        )
        for ((pkg, cls) in candidates) {
            try {
                startActivity(
                    Intent().apply {
                        component = android.content.ComponentName(pkg, cls)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                )
                return
            } catch (_: Exception) {
            }
        }
        openAppDetails()
        toast("Set Battery → Unrestricted and allow Autostart for this app", true)
    }

    /** One screen that shows what keeps Muse alive in the background and fixes each item with one tap. */
    private fun showEngineSetupCard() {
        val engineOn = keepAliveEnabled()
        val engineRunning = MuseKeepAliveService.isRunning
        val notifOk = NotificationManagerCompat.from(this).areNotificationsEnabled()
        val batteryOk = isIgnoringBatteryOptimizations()

        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        var dialog: Dialog? = null

        fun row(ok: Boolean?, title: String, sub: String, fixLabel: String?, fix: () -> Unit) {
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = strokedPill("#18181F", "#2A2A35", 12, 1)
                setPadding(dp(12), dp(10), dp(10), dp(10))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
            }
            box.addView(TextView(this).apply {
                text = when (ok) {
                    true -> "✅"
                    false -> "⚠️"
                    null -> "ℹ️"
                }
                textSize = 16f
                setPadding(0, 0, dp(10), 0)
            })
            val texts = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            texts.addView(TextView(this).apply {
                text = title
                textSize = 13f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#F4F4F5"))
            })
            texts.addView(TextView(this).apply {
                text = sub
                textSize = 11.5f
                setTextColor(Color.parseColor("#A1A1AA"))
                setPadding(0, dp(2), 0, 0)
            })
            box.addView(texts)
            if (fixLabel != null) {
                box.addView(TextView(this).apply {
                    text = fixLabel
                    textSize = 12f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.parseColor("#A5B4FC"))
                    setPadding(dp(12), dp(8), dp(12), dp(8))
                    applyTouchInteractions(this)
                    setOnClickListener {
                        dialog?.dismiss()
                        fix()
                    }
                })
            }
            body.addView(box)
        }

        row(
            engineOn && engineRunning,
            "Background engine",
            if (!engineOn) "Turned off — Muse pauses when you leave the app"
            else if (engineRunning) "Running — generations continue in the background"
            else "Not running yet",
            if (engineOn && engineRunning) null else "Enable"
        ) {
            if (!keepAliveEnabled()) toggleKeepAlive() else startBackgroundEngineIfEnabled()
        }
        row(
            notifOk,
            "Notifications",
            if (notifOk) "Allowed — you get alerts when a task finishes" else "Blocked — no finish alerts and no engine notice",
            if (notifOk) null else "Allow"
        ) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !hasPerm(Manifest.permission.POST_NOTIFICATIONS)) {
                try {
                    notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                } catch (_: Exception) {
                    openNotificationSettings()
                }
            } else {
                openNotificationSettings()
            }
        }
        row(
            batteryOk,
            "Battery: unrestricted",
            if (batteryOk) "Android will not freeze Muse" else "Optimized — Android may freeze Muse in the background",
            if (batteryOk) null else "Fix"
        ) { requestBatteryExemption() }
        if (isAggressiveOem()) {
            row(
                null,
                "${Build.MANUFACTURER.replaceFirstChar { it.uppercase() }} autostart / protected apps",
                "Your phone maker adds an extra switch. Allow autostart for this app.",
                "Open"
            ) { openOemAutostartSettings() }
        }
        row(
            null,
            "Downloads",
            "${readDownloads().size} saved • stored in Downloads/Muse",
            "View"
        ) { showDownloadsManager() }

        dialog = showCard(
            title = "🛠 Setup check",
            content = body,
            buttons = listOf(DlgBtn("Close", "#A1A1AA")),
            bottom = true
        )
    }

    // ----- crash-loop guard -----

    private val renderCrashTimes = mutableMapOf<Int, MutableList<Long>>()

    /**
     * Rebuilds an account after its renderer died. Crashes are usually out-of-memory, so repeated crashes free the
     * other warm tabs first, wait with exponential back-off, and stop after 6 strikes instead of looping forever.
     */
    private fun recoverTab(slot: Int) {
        val now = SystemClock.elapsedRealtime()
        val times = renderCrashTimes.getOrPut(slot) { mutableListOf() }
        times.removeAll { now - it > 90_000L }
        times.add(now)
        val strikes = times.size

        discardWebView(slot)
        if (!slotOrder.contains(slot)) return

        if (strikes >= 6) {
            toast("This account keeps crashing — update Android System WebView or use Health Center ▸ Repair", true)
            highlightActiveTab(activeSlot)
            return
        }

        trimBackgroundWebViews(slot, if (strikes >= 2) 1 else 2)

        val rebuild: () -> Unit = {
            if (!isFinishing && !isDestroyed && slotOrder.contains(slot) && !webViews.containsKey(slot)) {
                if (slot == activeSlot) switchAccount(slot, forceNewLoad = false) else highlightActiveTab(activeSlot)
            }
        }
        if (strikes <= 1) {
            rebuild()
            toast("Account recovered after a WebView crash")
        } else {
            val delayMs = minOf(30_000L, 1_500L shl (strikes - 1))
            toast("Account crashed ($strikes×) — retrying in ${delayMs / 1000}s…", true)
            mainHandler.postDelayed({ rebuild() }, delayMs)
        }
    }

    // ==================== ACTIVITY CALLBACKS ====================

    private fun applyTaskBranding() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                setTaskDescription(ActivityManager.TaskDescription.Builder().setLabel(instanceDisplayName).build())
            } else {
                @Suppress("DEPRECATION")
                setTaskDescription(ActivityManager.TaskDescription(instanceDisplayName))
            }
        } catch (_: Exception) {
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.action == MuseKeepAliveService.ACTION_RECONNECT) {
            softHealAllWebViews("notif-reconnect", forceWsReset = true)
            toast("Reconnecting & healing active accounts…")
            return
        }
        val shortcutSlot = intent.getIntExtra("open_slot", -1)
        if (shortcutSlot > 0 && slotOrder.contains(shortcutSlot)) {
            switchAccount(shortcutSlot, forceNewLoad = false)
        }
        handleIncomingIntent(intent)
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        val trimFrom = if (keepAliveEnabled()) {
            android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL
        } else {
            android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW
        }
        if (level >= trimFrom && slotOrder.contains(activeSlot)) {
            trimBackgroundWebViews(activeSlot, 2)
            highlightActiveTab(activeSlot)
        }
    }

    override fun onStart() {
        super.onStart()
        activityVisible = true
        if (lockEnabled() && !needsUnlock && !unlockInFlight && backgroundAt > 0 &&
            SystemClock.elapsedRealtime() - backgroundAt > lockTimeoutMs
        ) {
            needsUnlock = true
            lockOverlay.visibility = View.VISIBLE
        }
    }

    override fun onStop() {
        super.onStop()
        activityVisible = false
        backgroundAt = SystemClock.elapsedRealtime()
    }

    override fun onResume() {
        super.onResume()
        activityVisible = true
        startBackgroundEngineIfEnabled()
        val vpnNow = checkSystemVpnNow()
        if (vpnNow != isSystemVpnConnected) {
            isSystemVpnConnected = vpnNow
            syncNetworkRouting(silent = true)
        }
        if (needsUnlock) {
            lockOverlay.visibility = View.VISIBLE
            requestUnlock()
        } else {
            webViews[activeSlot]?.onResume()
            highlightActiveTab(activeSlot)
            val sleptMs = if (backgroundAt > 0L) SystemClock.elapsedRealtime() - backgroundAt else 0L
            if (sleptMs > 35_000L && isOnline) {
                backgroundAt = 0L
                val forceReset = sleptMs > 120_000L || activeSlotNeedsHeal() != null
                mainHandler.postDelayed({
                    if (!isFinishing && !isDestroyed) {
                        softHealSlot(activeSlot, "foreground-resume", forceWsReset = forceReset)
                    }
                }, 450)
            }
            updateServiceTelemetryNotification(force = true)
            val extSlot = awaitingExternalSignupSlot
            if (extSlot > 0 && extSlot == activeSlot) {
                awaitingExternalSignupSlot = -1
                signupBlockedSlot = -1
                refreshStatusStrip()
                toast("Back from Brave / Via — sign in with your new account", true)
            }
        }
    }

    override fun onPause() {
        if (!keepAliveEnabled()) webViews[activeSlot]?.onPause()
        webViews.keys.forEach { runCatching { cookieManagerFor(it).flush() } }
        super.onPause()
    }

    override fun onDestroy() {
        MuseKeepAliveService.onReconnectRequested = null
        MuseKeepAliveService.onStoppedByUser = null
        if (isFinishing) MuseKeepAliveService.stop(this)
        slotBridges.values.toList().forEach { runCatching { it.shutdown() } }
        slotBridges.clear()
        runCatching {
            vpnNetworkCallback?.let { connectivityManager?.unregisterNetworkCallback(it) }
        }
        runCatching {
            defaultNetCallback?.let { connectivityManager?.unregisterNetworkCallback(it) }
        }
        mainHandler.removeCallbacksAndMessages(null)
        openDialogs.toList().forEach { runCatching { if (it.isShowing) it.dismiss() } }
        openDialogs.clear()
        destroyActiveIpProbe()
        runCatching { fsCallback?.onCustomViewHidden() }
        fsCallback = null
        filePathCallback?.onReceiveValue(null)
        filePathCallback = null
        runCatching { pendingPermRequest?.deny() }
        pendingPermRequest = null
        webViews.values.forEach {
            runCatching {
                it.stopLoading()
                it.removeAllViews()
                it.destroy()
            }
        }
        webViews.clear()
        super.onDestroy()
    }
}
