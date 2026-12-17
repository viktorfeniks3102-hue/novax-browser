package dev.novax.browser

import android.Manifest
import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.DownloadManager
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.Process
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.PermissionRequest
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.util.concurrent.atomic.AtomicInteger

private const val NEWTAB = "file:///android_asset/newtab.html"
private const val DESKTOP_UA =
    "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
private const val REQ_MEDIA = 100
private const val REQ_GEO = 101
private const val REQ_FILE = 102

private val AD_HOSTS = listOf(
    "doubleclick.net", "googlesyndication.com", "googleadservices.com", "adservice.google.com",
    "adnxs.com", "taboola.com", "outbrain.com", "criteo.com", "criteo.net", "pubmatic.com",
    "rubiconproject.com", "scorecardresearch.com", "amazon-adsystem.com", "moatads.com",
    "adsrvr.org", "openx.net", "2mdn.net", "popads.net", "propellerads.com",
)

private fun isAdHost(host: String?): Boolean =
    host != null && AD_HOSTS.any { host == it || host.endsWith(".$it") }

class Tab(var url: String, var load: Boolean = true) {
    var title: String = ""
    var web: WebView? = null
    var lastActive: Long = System.currentTimeMillis()
}

class MainActivity : AppCompatActivity() {

    private val tabs = mutableListOf<Tab>()
    private var current = 0
    private val blocked = AtomicInteger(0)
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var prefs: SharedPreferences
    private var defaultUa = ""
    private var loadingCurrent = false

    private lateinit var mainLayout: View
    private lateinit var container: FrameLayout
    private lateinit var fullscreen: FrameLayout
    private lateinit var urlBox: EditText
    private lateinit var progress: ProgressBar
    private lateinit var shield: TextView
    private lateinit var btnBack: TextView
    private lateinit var btnForward: TextView
    private lateinit var btnReload: TextView
    private lateinit var btnTabs: TextView
    private lateinit var btnGx: TextView
    private lateinit var siteInfo: ImageView
    private lateinit var perms: SitePermissions

    private var customView: View? = null
    private var customCb: WebChromeClient.CustomViewCallback? = null
    private var pendingMedia: PermissionRequest? = null
    private var pendingVideo = false
    private var pendingAudio = false
    private var pendingGeo: Pair<String, GeolocationPermissions.Callback>? = null
    private var fileCb: ValueCallback<Array<Uri>>? = null

    // ------------------------------------------------------------------ жизненный цикл
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        prefs = getSharedPreferences("novax", MODE_PRIVATE)
        defaultUa = WebSettings.getDefaultUserAgent(this)
        perms = SitePermissions(prefs)

        mainLayout = findViewById(R.id.mainLayout)
        container = findViewById(R.id.container)
        fullscreen = findViewById(R.id.fullscreen)
        urlBox = findViewById(R.id.urlBox)
        progress = findViewById(R.id.progress)
        shield = findViewById(R.id.shield)
        btnBack = findViewById(R.id.btnBack)
        btnForward = findViewById(R.id.btnForward)
        btnReload = findViewById(R.id.btnReload)
        btnTabs = findViewById(R.id.btnTabs)
        btnGx = findViewById(R.id.btnGx)
        siteInfo = findViewById(R.id.siteInfo)
        siteInfo.setOnClickListener { showSiteInfo() }

        urlBox.setOnEditorActionListener { v, actionId, event ->
            val go = actionId == EditorInfo.IME_ACTION_GO ||
                (event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
            if (go) loadInput(v.text.toString())
            go
        }
        urlBox.setOnFocusChangeListener { _, has -> if (has) urlBox.post { urlBox.selectAll() } }

        btnBack.setOnClickListener { currentWeb()?.let { if (it.canGoBack()) it.goBack() } }
        btnForward.setOnClickListener { currentWeb()?.let { if (it.canGoForward()) it.goForward() } }
        btnReload.setOnClickListener {
            currentWeb()?.let { if (loadingCurrent) it.stopLoading() else it.reload() }
        }
        btnTabs.setOnClickListener { showTabs() }
        btnTabs.setOnLongClickListener { newTab(NEWTAB); true }
        btnGx.setOnClickListener { showGx() }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = handleBack()
        })

        restoreTabs()
        handler.postDelayed(sleeper, 30_000)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.dataString?.let { newTab(it) }
    }

    override fun onResume() {
        super.onResume()
        currentWeb()?.onResume()
    }

    override fun onPause() {
        currentWeb()?.onPause()
        saveTabs()
        super.onPause()
    }

    override fun onStop() {
        saveTabs()
        super.onStop()
    }

    override fun onDestroy() {
        handler.removeCallbacks(sleeper)
        tabs.forEach { t -> t.web?.let { container.removeView(it); it.destroy() }; t.web = null }
        super.onDestroy()
    }

    // ------------------------------------------------------------------ вкладки
    private fun currentWeb(): WebView? = tabs.getOrNull(current)?.web
    private fun isCurrent(t: Tab) = tabs.getOrNull(current) === t

    private fun newTab(url: String) {
        tabs.add(Tab(url))
        switchTo(tabs.size - 1)
    }

    private fun switchTo(i: Int) {
        if (i !in tabs.indices) return
        exitFullscreen()
        tabs.forEachIndexed { j, o -> if (j != i) o.web?.onPause() }
        current = i
        val t = tabs[i]
        t.lastActive = System.currentTimeMillis()
        val fresh = t.web == null
        val w = t.web ?: createWebView(t)
        container.removeAllViews()
        container.addView(w, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        w.onResume()
        if (fresh && t.load) w.loadUrl(t.url)
        loadingCurrent = false
        progress.visibility = View.GONE
        updateUi()
    }

    private fun closeTab(i: Int) {
        if (i !in tabs.indices) return
        val t = tabs.removeAt(i)
        t.web?.let { container.removeView(it); it.destroy() }
        t.web = null
        when {
            tabs.isEmpty() -> { current = 0; newTab(NEWTAB) }
            i == current -> switchTo(minOf(i, tabs.size - 1))
            else -> { if (i < current) current--; updateUi() }
        }
    }

    private fun sleepTab(t: Tab) {
        val w = t.web ?: return
        if (isCurrent(t)) return
        t.url = w.url ?: t.url
        if (t.title.isBlank()) t.title = w.title ?: ""
        container.removeView(w)
        w.destroy()
        t.web = null
        t.load = true
    }

    private val sleeper = object : Runnable {
        override fun run() {
            val min = prefs.getInt("sleepMin", 10)
            if (min > 0) {
                val limit = min * 60_000L
                val now = System.currentTimeMillis()
                tabs.forEachIndexed { i, t -> if (i != current && t.web != null && now - t.lastActive > limit) sleepTab(t) }
            }
            handler.postDelayed(this, 30_000)
        }
    }

    private fun saveTabs() {
        if (tabs.isEmpty()) return
        val arr = JSONArray()
        tabs.forEach { t -> arr.put(JSONObject().put("u", t.web?.url ?: t.url).put("t", t.title)) }
        prefs.edit().putString("tabs", arr.toString()).putInt("current", current).apply()
    }

    private fun restoreTabs() {
        try {
            val saved = prefs.getString("tabs", null)
            if (saved != null) {
                val arr = JSONArray(saved)
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    tabs.add(Tab(o.getString("u")).also { it.title = o.optString("t") })
                }
                current = prefs.getInt("current", 0).coerceIn(0, maxOf(0, tabs.size - 1))
            }
        } catch (_: Exception) {
            tabs.clear()
        }
        val data = intent?.dataString
        when {
            data != null -> newTab(data)
            tabs.isEmpty() -> newTab(NEWTAB)
            else -> switchTo(current)
        }
    }

    // ------------------------------------------------------------------ интерфейс
    private fun updateUi() {
        val t = tabs.getOrNull(current) ?: return
        val w = t.web
        if (!urlBox.hasFocus()) urlBox.setText(displayUrl(w?.url ?: t.url))
        btnBack.alpha = if (w?.canGoBack() == true) 1f else .35f
        btnForward.alpha = if (w?.canGoForward() == true) 1f else .35f
        btnReload.text = if (loadingCurrent) "✕" else "⟳"
        btnTabs.text = tabs.size.toString()
        shield.text = "🛡 ${blocked.get()}"
    }

    private fun displayUrl(u: String) = if (u.startsWith(NEWTAB) || u == "about:blank") "" else u

    private fun normalize(input: String): String {
        val s = input.trim()
        if (s.isEmpty()) return NEWTAB
        if (Regex("^(https?|about):", RegexOption.IGNORE_CASE).containsMatchIn(s)) return s
        if (Regex("^localhost(:\\d+)?(/.*)?$", RegexOption.IGNORE_CASE).matches(s)) return "http://$s"
        if (!s.contains(' ') && Regex("^[^\\s/]+\\.[^\\s/]{2,}(/.*)?$").matches(s)) return "https://$s"
        return "https://duckduckgo.com/?q=" + Uri.encode(s)
    }

    private fun loadInput(text: String) {
        val u = normalize(text)
        val w = currentWeb()
        if (w != null) w.loadUrl(u) else newTab(u)
        urlBox.clearFocus()
        hideKeyboard()
        currentWeb()?.requestFocus()
    }

    private fun hideKeyboard() {
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(urlBox.windowToken, 0)
    }

    private fun handleBack() {
        if (customView != null) { exitFullscreen(); return }
        if (urlBox.hasFocus()) { urlBox.clearFocus(); hideKeyboard(); return }
        val w = currentWeb()
        if (w != null && w.canGoBack()) { w.goBack(); return }
        if (tabs.size > 1) { closeTab(current); return }
        finish()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun c(id: Int) = ContextCompat.getColor(this, id)
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    // ------------------------------------------------------------------ переключатель вкладок
    private fun showTabs() {
        val ctx = this
        val list = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        val scroll = ScrollView(ctx).apply { addView(list) }
        var dialog: AlertDialog? = null

        fun rebuild() {
            list.removeAllViews()
            tabs.forEachIndexed { i, t ->
                val row = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(12), dp(10), dp(4), dp(10))
                    if (i == current) setBackgroundResource(R.drawable.bg_tab_active)
                }
                val name = t.title.ifBlank { displayUrl(t.url).ifBlank { "Новая вкладка" } }
                val title = TextView(ctx).apply {
                    text = name + (if (t.web == null) " (спит)" else "")
                    setTextColor(c(R.color.text))
                    textSize = 15f
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                val close = TextView(ctx).apply {
                    text = "✕"
                    textSize = 18f
                    setTextColor(c(R.color.dim))
                    setPadding(dp(14), dp(6), dp(14), dp(6))
                }
                row.setOnClickListener { switchTo(i); dialog?.dismiss() }
                close.setOnClickListener { closeTab(i); rebuild() }
                row.addView(title)
                row.addView(close)
                list.addView(row)
            }
        }
        rebuild()

        dialog = AlertDialog.Builder(ctx, R.style.NovaDialog)
            .setTitle("Вкладки (${tabs.size})")
            .setView(scroll)
            .setPositiveButton("＋ Новая") { _, _ -> newTab(NEWTAB) }
            .setNegativeButton("Закрыть", null)
            .show()
    }

    // ------------------------------------------------------------------ GX Control
    private fun showGx() {
        val ctx = this
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
        }

        fun text(s: String, size: Float = 14f, col: Int = c(R.color.text)) = TextView(ctx).apply {
            this.text = s
            textSize = size
            setTextColor(col)
            setPadding(0, dp(6), 0, dp(6))
        }

        fun button(label: String, onClick: () -> Unit) = TextView(ctx).apply {
            this.text = label
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(c(R.color.text))
            setBackgroundResource(R.drawable.bg_btn)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
            ).also { it.topMargin = dp(10) }
            setOnClickListener { onClick() }
        }

        val memMb = try {
            val am = getSystemService(ActivityManager::class.java)
            am.getProcessMemoryInfo(intArrayOf(Process.myPid()))[0].totalPss / 1024
        } catch (_: Exception) { 0 }
        val sleeping = tabs.count { it.web == null }

        box.addView(text("Вкладок: ${tabs.size} (спит: $sleeping)\nЗаблокировано рекламы: ${blocked.get()}\nПамять приложения: $memMb МБ", 13f, c(R.color.dim)))

        box.addView(SwitchCompat(ctx).apply {
            text = "Блокировка рекламы"
            setTextColor(c(R.color.text))
            isChecked = prefs.getBoolean("adblock", true)
            setOnCheckedChangeListener { _, on -> prefs.edit().putBoolean("adblock", on).apply() }
        })

        box.addView(SwitchCompat(ctx).apply {
            text = "Версия сайта для компьютера"
            setTextColor(c(R.color.text))
            setPadding(0, dp(12), 0, dp(4))
            isChecked = prefs.getBoolean("desktop", false)
            setOnCheckedChangeListener { _, on ->
                prefs.edit().putBoolean("desktop", on).apply()
                tabs.forEach { t -> t.web?.let { configure(it.settings) } }
                currentWeb()?.reload()
            }
        })

        val sleepValues = intArrayOf(0, 5, 10, 30)
        val sleepLabels = arrayOf("Никогда", "5 минут", "10 минут", "30 минут")
        fun sleepLabel() = sleepLabels[sleepValues.indexOf(prefs.getInt("sleepMin", 10)).coerceAtLeast(0)]
        val sleepRow = text("Усыплять вкладки через: ${sleepLabel()}")
        sleepRow.setPadding(0, dp(12), 0, dp(6))
        sleepRow.setOnClickListener {
            AlertDialog.Builder(ctx, R.style.NovaDialog)
                .setTitle("Режим сна вкладок")
                .setSingleChoiceItems(sleepLabels, sleepValues.indexOf(prefs.getInt("sleepMin", 10))) { d, which ->
                    prefs.edit().putInt("sleepMin", sleepValues[which]).apply()
                    sleepRow.text = "Усыплять вкладки через: ${sleepLabel()}"
                    d.dismiss()
                }
                .show()
        }
        box.addView(sleepRow)

        box.addView(button("Разрешения сайтов") { showAllSites() })
        box.addView(button("Усыпить фоновые вкладки сейчас") {
            tabs.forEach { sleepTab(it) }
            toast("Фоновые вкладки усыплены")
        })
        box.addView(button("Очистить куки и кэш") {
            CookieManager.getInstance().removeAllCookies(null)
            WebStorage.getInstance().deleteAllData()
            tabs.forEach { it.web?.clearCache(true) }
            toast("Куки и кэш очищены")
        })

        AlertDialog.Builder(ctx, R.style.NovaDialog)
            .setTitle("⚡ GX Control")
            .setView(ScrollView(ctx).apply { addView(box) })
            .setPositiveButton("Готово", null)
            .show()
    }

    // ------------------------------------------------------------------ WebView
    private fun configure(s: WebSettings) {
        @SuppressLint("SetJavaScriptEnabled")
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.mediaPlaybackRequiresUserGesture = true
        s.setSupportMultipleWindows(true)
        s.javaScriptCanOpenWindowsAutomatically = true
        s.setSupportZoom(true)
        s.builtInZoomControls = true
        s.displayZoomControls = false
        s.useWideViewPort = true
        s.loadWithOverviewMode = true
        s.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        s.allowFileAccess = false
        s.allowContentAccess = false
        s.setGeolocationEnabled(true)
        s.safeBrowsingEnabled = true
        s.userAgentString = if (prefs.getBoolean("desktop", false)) DESKTOP_UA else defaultUa
    }

    private fun createWebView(t: Tab): WebView {
        val w = WebView(this)
        w.setBackgroundColor(0xFF0B0B10.toInt())
        configure(w.settings)

        w.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                if (prefs.getBoolean("adblock", true) && !request.isForMainFrame && isAdHost(request.url.host)) {
                    blocked.incrementAndGet()
                    return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                }
                return null
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val u = request.url
                return when (u.scheme) {
                    "http", "https", "about", "file", "data", "blob" -> false
                    "intent", "javascript" -> true
                    else -> {
                        try { startActivity(Intent(Intent.ACTION_VIEW, u)) } catch (_: Exception) { }
                        true
                    }
                }
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                t.url = url ?: t.url
                view.settings.mediaPlaybackRequiresUserGesture =
                    perms.get(hostOf(url), SitePermissions.AUTOPLAY) != SitePermissions.ALLOW
                if (isCurrent(t)) {
                    loadingCurrent = true
                    progress.progress = 0
                    progress.visibility = View.VISIBLE
                    updateUi()
                }
            }

            override fun onPageFinished(view: WebView, url: String?) {
                t.url = url ?: t.url
                t.title = if (t.url.startsWith(NEWTAB)) "Новая вкладка" else (view.title ?: "")
                if (isCurrent(t)) {
                    loadingCurrent = false
                    progress.visibility = View.GONE
                    updateUi()
                }
            }
        }

        w.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) {
                if (isCurrent(t)) progress.progress = newProgress
            }

            override fun onReceivedTitle(view: WebView, title: String?) {
                t.title = title ?: ""
            }

            override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message): Boolean {
                val popupOk = perms.get(hostOf(view.url), SitePermissions.POPUP) == SitePermissions.ALLOW
                if (!isUserGesture && !popupOk) {
                    runOnUiThread { toast("Всплывающее окно заблокировано") }
                    return false
                }
                val nt = Tab("about:blank", load = false)
                tabs.add(nt)
                switchTo(tabs.size - 1)
                val transport = resultMsg.obj as WebView.WebViewTransport
                transport.webView = nt.web
                resultMsg.sendToTarget()
                return true
            }

            override fun onShowCustomView(view: View, callback: CustomViewCallback) {
                if (customView != null) { callback.onCustomViewHidden(); return }
                customView = view
                customCb = callback
                fullscreen.addView(view, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
                fullscreen.visibility = View.VISIBLE
                mainLayout.visibility = View.GONE
                setFullscreenMode(true)
                requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            }

            override fun onHideCustomView() = exitFullscreen()

            override fun onPermissionRequest(request: PermissionRequest) {
                runOnUiThread { askMedia(request) }
            }

            override fun onGeolocationPermissionsShowPrompt(origin: String, callback: GeolocationPermissions.Callback) {
                runOnUiThread { askGeo(origin, callback) }
            }

            override fun onShowFileChooser(view: WebView, callback: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
                fileCb?.onReceiveValue(null)
                fileCb = callback
                return try {
                    @Suppress("DEPRECATION")
                    startActivityForResult(params.createIntent(), REQ_FILE)
                    true
                } catch (_: Exception) {
                    fileCb = null
                    false
                }
            }
        }

        w.setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
            try {
                val name = URLUtil.guessFileName(url, contentDisposition, mimeType)
                val req = DownloadManager.Request(Uri.parse(url))
                    .setMimeType(mimeType)
                    .addRequestHeader("User-Agent", userAgent)
                    .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                    .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name)
                CookieManager.getInstance().getCookie(url)?.let { req.addRequestHeader("Cookie", it) }
                getSystemService(DownloadManager::class.java).enqueue(req)
                toast("Загрузка: $name")
            } catch (_: Exception) {
                toast("Не удалось начать загрузку")
            }
        }

        t.web = w
        return w
    }

    // ------------------------------------------------------------------ полноэкранное видео
    private fun setFullscreenMode(on: Boolean) {
        val ctl = WindowCompat.getInsetsController(window, window.decorView)
        if (on) {
            ctl.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            ctl.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            ctl.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    private fun exitFullscreen() {
        val v = customView ?: return
        fullscreen.removeView(v)
        fullscreen.visibility = View.GONE
        mainLayout.visibility = View.VISIBLE
        customCb?.onCustomViewHidden()
        customView = null
        customCb = null
        setFullscreenMode(false)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    }

    // ------------------------------------------------------------------ разрешения сайтов
    private fun has(perm: String) = ContextCompat.checkSelfPermission(this, perm) == PackageManager.PERMISSION_GRANTED

    private fun hostOf(url: String?): String? =
        try { Uri.parse(url).host?.removePrefix("www.") } catch (_: Exception) { null }

    private fun askMedia(req: PermissionRequest) {
        val video = req.resources.contains(PermissionRequest.RESOURCE_VIDEO_CAPTURE)
        val audio = req.resources.contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE)
        if (!video && !audio) { req.deny(); return }
        val host = hostOf(req.origin.toString())
        val kinds = listOfNotNull(
            if (video) SitePermissions.CAMERA else null,
            if (audio) SitePermissions.MIC else null,
        )
        val states = kinds.map { perms.get(host, it) }
        if (states.any { it == SitePermissions.BLOCK }) { req.deny(); return }
        if (states.all { it == SitePermissions.ALLOW }) { grantMedia(req, video, audio); return }

        val what = kinds.joinToString(" и ") { SitePermissions.label(it).lowercase() }
        val remember = CheckBox(this).apply {
            text = "Запомнить для этого сайта"
            setTextColor(c(R.color.dim))
            isChecked = true
            setPadding(dp(8), dp(8), 0, 0)
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(TextView(context).apply {
                text = "${host ?: req.origin} хочет получить доступ: $what."
                setTextColor(c(R.color.text))
            })
            addView(remember)
        }
        fun decide(state: Int) {
            if (remember.isChecked) kinds.forEach { perms.set(host, it, state) }
        }
        AlertDialog.Builder(this, R.style.NovaDialog)
            .setTitle("Запрос разрешения")
            .setView(box)
            .setPositiveButton("Разрешить") { _, _ -> decide(SitePermissions.ALLOW); grantMedia(req, video, audio) }
            .setNegativeButton("Запретить") { _, _ -> decide(SitePermissions.BLOCK); req.deny() }
            .setOnCancelListener { req.deny() }
            .show()
    }

    private fun grantMedia(req: PermissionRequest, video: Boolean, audio: Boolean) {
        val needed = mutableListOf<String>()
        if (video && !has(Manifest.permission.CAMERA)) needed += Manifest.permission.CAMERA
        if (audio && !has(Manifest.permission.RECORD_AUDIO)) needed += Manifest.permission.RECORD_AUDIO
        if (needed.isEmpty()) {
            finishMedia(req, video, audio)
        } else {
            pendingMedia = req
            pendingVideo = video
            pendingAudio = audio
            requestPermissions(needed.toTypedArray(), REQ_MEDIA)
        }
    }

    private fun finishMedia(req: PermissionRequest, video: Boolean, audio: Boolean) {
        val res = mutableListOf<String>()
        if (video) res += PermissionRequest.RESOURCE_VIDEO_CAPTURE
        if (audio) res += PermissionRequest.RESOURCE_AUDIO_CAPTURE
        req.grant(res.toTypedArray())
    }

    private fun grantGeo(origin: String, cb: GeolocationPermissions.Callback) {
        if (has(Manifest.permission.ACCESS_FINE_LOCATION) || has(Manifest.permission.ACCESS_COARSE_LOCATION)) {
            cb.invoke(origin, true, false)
        } else {
            pendingGeo = origin to cb
            requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), REQ_GEO)
        }
    }

    private fun askGeo(origin: String, cb: GeolocationPermissions.Callback) {
        val host = hostOf(origin)
        when (perms.get(host, SitePermissions.GEO)) {
            SitePermissions.BLOCK -> { cb.invoke(origin, false, false); return }
            SitePermissions.ALLOW -> { grantGeo(origin, cb); return }
        }
        val remember = CheckBox(this).apply {
            text = "Запомнить для этого сайта"
            setTextColor(c(R.color.dim))
            isChecked = true
            setPadding(dp(8), dp(8), 0, 0)
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(TextView(context).apply {
                text = "${host ?: origin} хочет узнать ваше местоположение."
                setTextColor(c(R.color.text))
            })
            addView(remember)
        }
        AlertDialog.Builder(this, R.style.NovaDialog)
            .setTitle("Запрос разрешения")
            .setView(box)
            .setPositiveButton("Разрешить") { _, _ ->
                if (remember.isChecked) perms.set(host, SitePermissions.GEO, SitePermissions.ALLOW)
                grantGeo(origin, cb)
            }
            .setNegativeButton("Запретить") { _, _ ->
                if (remember.isChecked) perms.set(host, SitePermissions.GEO, SitePermissions.BLOCK)
                cb.invoke(origin, false, false)
            }
            .setOnCancelListener { cb.invoke(origin, false, false) }
            .show()
    }

    // ------------------------------------------------------------------ управление разрешениями (как в Firefox)
    private fun showSiteInfo() {
        val t = tabs.getOrNull(current) ?: return
        val host = hostOf(currentWeb()?.url ?: t.url)
        if (host.isNullOrEmpty()) { toast("Для этой страницы разрешений нет"); return }
        showSitePerms(host, backToList = false)
    }

    private fun showSitePerms(host: String, backToList: Boolean) {
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(4), dp(16), dp(4))
        }
        var dialog: AlertDialog? = null

        fun rebuild() {
            list.removeAllViews()
            for (perm in SitePermissions.ALL) {
                val state = perms.get(host, perm)
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(4), dp(12), dp(4), dp(12))
                }
                row.addView(TextView(this).apply {
                    text = SitePermissions.label(perm)
                    setTextColor(c(R.color.text))
                    textSize = 15f
                })
                row.addView(TextView(this).apply {
                    text = SitePermissions.stateLabel(perm, state)
                    setTextColor(when (state) {
                        SitePermissions.ALLOW -> c(R.color.red)
                        SitePermissions.BLOCK -> c(R.color.dim)
                        else -> c(R.color.dim)
                    })
                    textSize = 13f
                })
                row.setOnClickListener {
                    val ch = SitePermissions.choices(perm)
                    AlertDialog.Builder(this, R.style.NovaDialog)
                        .setTitle(SitePermissions.label(perm))
                        .setSingleChoiceItems(
                            ch.map { it.second }.toTypedArray(),
                            ch.indexOfFirst { it.first == state }.coerceAtLeast(0),
                        ) { d, which ->
                            perms.set(host, perm, ch[which].first)
                            d.dismiss()
                            rebuild()
                            if (perm == SitePermissions.AUTOPLAY) toast("Применится после обновления страницы")
                        }
                        .show()
                }
                list.addView(row)
            }
        }
        rebuild()

        dialog = AlertDialog.Builder(this, R.style.NovaDialog)
            .setTitle(host)
            .setView(ScrollView(this).apply { addView(list) })
            .setPositiveButton("Готово") { _, _ -> if (backToList) showAllSites() }
            .setNegativeButton("Сбросить") { _, _ ->
                perms.clear(host)
                toast("Разрешения сайта сброшены")
                if (backToList) showAllSites()
            }
            .setNeutralButton(if (backToList) "Назад" else "Все сайты") { _, _ -> showAllSites() }
            .show()
    }

    private fun showAllSites() {
        val sites = perms.sites()
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(4), dp(16), dp(4))
        }
        if (sites.isEmpty()) {
            list.addView(TextView(this).apply {
                text = "Пока нет сохранённых разрешений. Они появятся, когда ты разрешишь или запретишь что-то сайту."
                setTextColor(c(R.color.dim))
                setPadding(dp(4), dp(12), dp(4), dp(12))
            })
        }
        var dialog: AlertDialog? = null
        for ((host, summary) in sites) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(4), dp(12), dp(4), dp(12))
            }
            row.addView(TextView(this).apply { text = host; setTextColor(c(R.color.text)); textSize = 15f })
            row.addView(TextView(this).apply { text = summary; setTextColor(c(R.color.dim)); textSize = 12f })
            row.setOnClickListener { dialog?.dismiss(); showSitePerms(host, backToList = true) }
            list.addView(row)
        }
        val b = AlertDialog.Builder(this, R.style.NovaDialog)
            .setTitle("Разрешения сайтов")
            .setView(ScrollView(this).apply { addView(list) })
            .setPositiveButton("Закрыть", null)
        if (sites.isNotEmpty()) {
            b.setNegativeButton("Сбросить все") { _, _ -> perms.clearAll(); toast("Все разрешения сброшены") }
        }
        dialog = b.show()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        when (requestCode) {
            REQ_MEDIA -> {
                val r = pendingMedia ?: return
                pendingMedia = null
                val ok = grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }
                if (ok) finishMedia(r, pendingVideo, pendingAudio) else r.deny()
            }
            REQ_GEO -> {
                val g = pendingGeo ?: return
                pendingGeo = null
                g.second.invoke(g.first, grantResults.any { it == PackageManager.PERMISSION_GRANTED }, false)
            }
        }
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_FILE) {
            fileCb?.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(resultCode, data))
            fileCb = null
        }
    }
}
