package com.muse.multi

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewFeature
import com.muse.multi.bridge.MuseHardcoreBridge
import com.muse.multi.service.MuseKeepAliveService
import com.muse.multi.webview.HardcoreWebViewFactory
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    private data class AccountTab(
        val id: Int,
        var name: String
    )

    private val tabs = mutableListOf<AccountTab>()
    private val accountWebViews = mutableMapOf<Int, WebView>()
    private var activeTabId: Int = 1

    private lateinit var tvAccountTitle: TextView
    private lateinit var tvAccountSub: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var webContainer: FrameLayout
    private lateinit var tabRow: LinearLayout
    private lateinit var tabScrollView: HorizontalScrollView

    private var pendingFileCallback: ValueCallback<Array<Uri>>? = null

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val callback = pendingFileCallback
        pendingFileCallback = null
        if (callback == null) return@registerForActivityResult

        if (result.resultCode != Activity.RESULT_OK || result.data == null) {
            callback.onReceiveValue(null)
            return@registerForActivityResult
        }

        val data = result.data!!
        val uris = mutableListOf<Uri>()
        val clipData = data.clipData
        if (clipData != null) {
            for (i in 0 until clipData.itemCount) {
                clipData.getItemAt(i)?.uri?.let { uri ->
                    grantUriReadAccess(uri)
                    uris.add(uri)
                }
            }
        } else {
            data.data?.let { uri ->
                grantUriReadAccess(uri)
                uris.add(uri)
            }
        }
        callback.onReceiveValue(if (uris.isEmpty()) null else uris.toTypedArray())
    }

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.parseColor("#121616")
        window.navigationBarColor = Color.parseColor("#121616")

        loadSavedTabs()
        buildFullScreenUi()

        MuseKeepAliveService.start(this)
        requestRuntimePermissionsAndBatteryExemption()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val currentWeb = accountWebViews[activeTabId]
                if (currentWeb != null && currentWeb.canGoBack()) {
                    currentWeb.goBack()
                } else {
                    moveTaskToBack(true)
                }
            }
        })

        val targetId = intent?.getIntExtra(MuseHardcoreBridge.EXTRA_TARGET_ACCOUNT, -1) ?: -1
        val initialId = if (tabs.any { it.id == targetId }) targetId else tabs.first().id
        switchToTab(initialId)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val targetId = intent.getIntExtra(MuseHardcoreBridge.EXTRA_TARGET_ACCOUNT, -1)
        if (tabs.any { it.id == targetId }) {
            switchToTab(targetId)
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun buildFullScreenUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0E1111"))
            fitsSystemWindows = true
        }

        // ==================== TOP BAR ====================
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#141919"))
            setPadding(dp(12), dp(8), dp(10), dp(8))
        }

        val statusBadge = TextView(this).apply {
            text = "● DIRECT"
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#E2E8F0"))
            setPadding(dp(10), dp(5), dp(10), dp(5))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1E2525"))
                cornerRadius = dp(20).toFloat()
                setStroke(dp(1), Color.parseColor("#2E3838"))
            }
        }
        topBar.addView(statusBadge)

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), 0, dp(8), 0)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        tvAccountTitle = TextView(this).apply {
            text = "Account 1"
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }

        tvAccountSub = TextView(this).apply {
            text = "🔒 muse.ai • Muse 1"
            textSize = 11f
            setTextColor(Color.parseColor("#94A3B8"))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }

        titleCol.addView(tvAccountTitle)
        titleCol.addView(tvAccountSub)
        topBar.addView(titleCol)

        fun makeTopBtn(label: String, onClick: (View) -> Unit): TextView {
            return TextView(this).apply {
                text = label
                textSize = 16f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#E2E8F0"))
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(dp(34), dp(34)).apply {
                    marginStart = dp(4)
                }
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#1E2525"))
                    cornerRadius = dp(17).toFloat()
                }
                setOnClickListener(onClick)
            }
        }

        topBar.addView(makeTopBtn("‹") { accountWebViews[activeTabId]?.goBack() })
        topBar.addView(makeTopBtn("›") { accountWebViews[activeTabId]?.goForward() })
        topBar.addView(makeTopBtn("↻") { accountWebViews[activeTabId]?.reload() })
        topBar.addView(makeTopBtn("⋮") { anchor -> showTopMenu(anchor) })

        root.addView(topBar)

        // ==================== PROGRESS BAR ====================
        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(2))
            max = 100
            progress = 100
            val bg = GradientDrawable().apply { setColor(Color.parseColor("#1E2525")) }
            val fg = ClipDrawable(
                GradientDrawable().apply { setColor(Color.parseColor("#10B981")) },
                Gravity.START,
                ClipDrawable.HORIZONTAL
            )
            progressDrawable = LayerDrawable(arrayOf(bg, fg))
        }
        root.addView(progressBar)

        // ==================== WEBVIEW CONTAINER ====================
        webContainer = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            setBackgroundColor(Color.parseColor("#0E1111"))
        }
        root.addView(webContainer)

        // ==================== BOTTOM MULTI-ACCOUNT BAR ====================
        val bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#141919"))
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }

        tabScrollView = HorizontalScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            isHorizontalScrollBarEnabled = false
        }

        tabRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        tabScrollView.addView(tabRow)
        bottomBar.addView(tabScrollView)

        val btnAdd = TextView(this).apply {
            text = "+"
            textSize = 20f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(38), dp(38)).apply {
                marginStart = dp(8)
            }
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#6D28D9"))
                cornerRadius = dp(19).toFloat()
            }
            setOnClickListener { addNewAccountTab() }
        }
        bottomBar.addView(btnAdd)

        root.addView(bottomBar)
        setContentView(root)
    }

    private fun renderTabPills() {
        tabRow.removeAllViews()
        for (tab in tabs) {
            val isActive = tab.id == activeTabId
            val pill = TextView(this).apply {
                text = "● ${tab.name}"
                textSize = 13f
                setTypeface(null, if (isActive) Typeface.BOLD else Typeface.NORMAL)
                setTextColor(if (isActive) Color.WHITE else Color.parseColor("#CBD5E1"))
                setPadding(dp(14), dp(8), dp(14), dp(8))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginEnd = dp(6)
                }
                background = GradientDrawable().apply {
                    setColor(if (isActive) Color.parseColor("#10B981") else Color.parseColor("#1E2525"))
                    cornerRadius = dp(20).toFloat()
                    if (!isActive) {
                        setStroke(dp(1), Color.parseColor("#2B3535"))
                    }
                }
                setOnClickListener { switchToTab(tab.id) }
                setOnLongClickListener {
                    showTabOptionsDialog(tab)
                    true
                }
            }
            tabRow.addView(pill)
        }
    }

    private fun switchToTab(tabId: Int) {
        val tab = tabs.find { it.id == tabId } ?: return
        activeTabId = tab.id

        tvAccountTitle.text = tab.name
        tvAccountSub.text = "🔒 muse.ai • Muse ${tab.id}"
        renderTabPills()

        val webView = accountWebViews.getOrPut(tab.id) {
            HardcoreWebViewFactory.createAccountWebView(
                context = this,
                accountIndex = tab.id,
                accountLabel = tab.name,
                onProgressChanged = { progress ->
                    if (activeTabId == tab.id) {
                        progressBar.progress = progress
                        progressBar.visibility = if (progress in 1..99) View.VISIBLE else View.INVISIBLE
                    }
                },
                onUrlChanged = { url ->
                    if (activeTabId == tab.id) {
                        val host = Uri.parse(url).host ?: "muse.ai"
                        tvAccountSub.text = "🔒 $host • Muse ${tab.id}"
                    }
                },
                onLaunchFileChooser = { callback, params ->
                    launchLargeFileChooser(callback, params)
                }
            ).apply {
                loadUrl("https://muse.ai")
            }
        }

        webContainer.removeAllViews()
        webContainer.addView(webView)
        webView.onResume()
        webView.resumeTimers()
    }

    private fun addNewAccountTab() {
        val nextId = (tabs.maxOfOrNull { it.id } ?: 0) + 1
        val newTab = AccountTab(nextId, "Account $nextId")
        tabs.add(newTab)
        saveTabs()
        switchToTab(nextId)
        tabScrollView.post { tabScrollView.fullScroll(HorizontalScrollView.FOCUS_RIGHT) }
    }

    private fun showTabOptionsDialog(tab: AccountTab) {
        val options = if (tabs.size > 1) {
            arrayOf("Rename Account", "Reload Tab", "Close Account Tab")
        } else {
            arrayOf("Rename Account", "Reload Tab")
        }

        AlertDialog.Builder(this)
            .setTitle(tab.name)
            .setItems(options) { _, which ->
                when (options[which]) {
                    "Rename Account" -> promptRenameTab(tab)
                    "Reload Tab" -> accountWebViews[tab.id]?.reload()
                    "Close Account Tab" -> closeTab(tab)
                }
            }
            .show()
    }

    private fun promptRenameTab(tab: AccountTab) {
        val input = EditText(this).apply {
            setText(tab.name)
            setSelection(tab.name.length)
        }
        AlertDialog.Builder(this)
            .setTitle("Rename Tab")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                val newName = input.text.toString().trim()
                if (newName.isNotEmpty()) {
                    tab.name = newName
                    saveTabs()
                    if (activeTabId == tab.id) {
                        tvAccountTitle.text = newName
                    }
                    renderTabPills()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun closeTab(tab: AccountTab) {
        if (tabs.size <= 1) return
        val index = tabs.indexOfFirst { it.id == tab.id }
        tabs.removeAll { it.id == tab.id }
        accountWebViews.remove(tab.id)?.destroy()

        if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            try {
                ProfileStore.getInstance().deleteProfile("muse_account_${tab.id}")
            } catch (_: Exception) {}
        }

        saveTabs()
        val fallbackTab = tabs[maxOf(0, index - 1)]
        switchToTab(fallbackTab.id)
    }

    private fun showTopMenu(anchor: View) {
        val popup = PopupMenu(this, anchor)
        popup.menu.add(0, 1, 0, "Add New Account (+)")
        popup.menu.add(0, 2, 1, "Reload Current Tab")
        popup.menu.add(0, 3, 2, "Open muse.ai Home")
        popup.menu.add(0, 4, 3, "Battery Keep-Alive Settings")

        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> addNewAccountTab()
                2 -> accountWebViews[activeTabId]?.reload()
                3 -> accountWebViews[activeTabId]?.loadUrl("https://muse.ai")
                4 -> {
                    try {
                        startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                    } catch (_: Exception) {}
                }
            }
            true
        }
        popup.show()
    }

    private fun launchLargeFileChooser(
        filePathCallback: ValueCallback<Array<Uri>>,
        params: WebChromeClient.FileChooserParams
    ) {
        pendingFileCallback?.onReceiveValue(null)
        pendingFileCallback = filePathCallback

        val allowMultiple = params.mode == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE
        val acceptTypes = params.acceptTypes
            ?.filter { it.isNotBlank() }
            ?.toTypedArray()
            ?: arrayOf("*/*")

        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            if (acceptTypes.isNotEmpty() && acceptTypes[0] != "*/*") {
                putExtra(Intent.EXTRA_MIME_TYPES, acceptTypes)
            }
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, allowMultiple)
            putExtra(Intent.EXTRA_LOCAL_ONLY, false)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }

        try {
            fileChooserLauncher.launch(Intent.createChooser(intent, "Select File or PDF"))
        } catch (_: Exception) {
            pendingFileCallback?.onReceiveValue(null)
            pendingFileCallback = null
            Toast.makeText(this, "Unable to open file picker", Toast.LENGTH_SHORT).show()
        }
    }

    private fun grantUriReadAccess(uri: Uri) {
        try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: Exception) {}
    }

    private fun saveTabs() {
        val arr = JSONArray()
        for (t in tabs) {
            arr.put(JSONObject().apply {
                put("id", t.id)
                put("name", t.name)
            })
        }
        getSharedPreferences("muse_tabs_prefs", Context.MODE_PRIVATE)
            .edit()
            .putString("saved_tabs", arr.toString())
            .apply()
    }

    private fun loadSavedTabs() {
        tabs.clear()
        val raw = getSharedPreferences("muse_tabs_prefs", Context.MODE_PRIVATE)
            .getString("saved_tabs", null)
        if (!raw.isNullOrBlank()) {
            try {
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    tabs.add(AccountTab(obj.getInt("id"), obj.getString("name")))
                }
            } catch (_: Exception) {}
        }
        if (tabs.isEmpty()) {
            tabs.add(AccountTab(1, "Account 1"))
            tabs.add(AccountTab(2, "Account 2"))
            tabs.add(AccountTab(3, "Account 3"))
        }
    }

    @SuppressLint("BatteryLife")
    private fun requestRuntimePermissionsAndBatteryExemption() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(
                    this, Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        val pm = getSystemService(POWER_SERVICE) as PowerManager
        if (!pm.isIgnoringBatteryOptimizations(packageName)) {
            try {
                val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(intent)
            } catch (_: Exception) {}
        }
    }

    override fun onPause() {
        super.onPause()
        // Intentionally NOT pausing WebView or timers so Muse runs in background
    }

    override fun onDestroy() {
        accountWebViews.values.forEach { it.destroy() }
        accountWebViews.clear()
        super.onDestroy()
    }
}
