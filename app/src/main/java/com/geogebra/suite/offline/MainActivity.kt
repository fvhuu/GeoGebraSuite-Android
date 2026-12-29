package com.geogebra.suite.offline

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.res.AssetManager
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.print.PrintManager
import android.provider.OpenableColumns
import android.util.Base64
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.RenderProcessGoneDetail
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException

/**
 * GeoGebra 计算器套件 离线移植版（Android）主界面。
 *
 * 与桌面离线版的关系：
 *  - 内置资源来自官方「GeoGebra 计算器套件」Windows 离线安装包（6.0.940.0）中的 app.asar/html，
 *    包含 web3d 主程序、延迟分片、字体、样式与中/英文语言包，全部打包进 APK assets/suite/。
 *  - 桌面版的 platform.js 依赖 Electron 的 window.ipc / showSaveFilePicker，
 *    这里替换为 Android 版 platform.js（回退到浏览器导出路径），再由注入的增强脚本接管保存/打印/打开。
 *
 * Android 适配与优化：
 *  - 用 https://appassets.androidplatform.net/ 虚拟域名 + shouldInterceptRequest 从 assets 直接提供资源：
 *    离线、支持 localStorage/字体/WASM 等安全上下文特性，且不产生任何真实网络请求（外域请求一律 404）
 *  - 按系统语言自动选择界面语言（简中 / 繁中 / 英文）
 *  - edge-to-edge + 刘海/挖孔/系统栏/输入法安全区适配；横竖屏、分屏、字体缩放不重建页面（保留作图状态）
 *  - 手机竖屏/横屏、平板自适应由套件页面自身完成（手机：底部标签+抽屉；平板：侧栏+停靠键盘）
 *  - 主菜单「打开」→ 系统文件选择器（ACTION_OPEN_DOCUMENT）→ ggbApplet.setBase64() 加载
 *  - 「本地保存」/「导出图片→下载」→ window.ggbExportFile 钩子 → Base64 分块过桥 → 保存到「下载/GeoGebra」
 *  - 隐藏在线专属入口（分发/登录/分享/在线保存/下载），保持离线界面干净
 *  - 返回键：先关闭网页弹层/主菜单 → 网页后退 → 双击退出
 *  - 支持从文件管理器/聊天软件直接打开 .ggb/.ggs/.ggt（ACTION_VIEW / ACTION_SEND）
 *  - 打印 → Android 打印框架；帮助/版权等官方外链 → 系统浏览器
 */
class MainActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "GGBSuite"

        /** 虚拟资源域名（与 google WebViewAssetLoader 默认域名一致，仅在本应用 WebView 内被拦截） */
        private const val ASSET_HOST = "appassets.androidplatform.net"
        private const val ASSET_DIR = "suite"
        private const val START_PAGE = "https://appassets.androidplatform.net/suite.html"

        private const val BRIDGE_NAME = "GeoGebraApp"
        private const val OFFICIAL_HOST = "geogebra.org"
        private const val OFFICIAL_SITE = "https://www.geogebra.org/"
        private const val MAX_OPEN_FILE_BYTES = 40 * 1024 * 1024
        private const val EXIT_CONFIRM_INTERVAL_MS = 2000L

        /**
         * 返回键预处理：如果主菜单或网页弹层（导出图片/设置/打开等 GWT 弹窗）处于打开状态，
         * 先关掉它们并消费掉这次返回键；同一弹层只尝试一次，避免用户被困住。
         */
        private val CLOSE_POPUP_JS = """
            (function () {
              try {
                // 1) 已展开的主菜单：再点一次汉堡按钮收起
                var mb = document.querySelector('button[aria-label="主菜单"][aria-expanded="true"],button[aria-label="Main Menu"][aria-expanded="true"]');
                if (mb) { mb.click(); return true; }
                // 2) 网页对话框（导出图片/打印预览/设置等）：向遮罩派发一次完整的鼠标点击以触发 autoHide
                var dlg = document.querySelector('.dialogComponent');
                if (dlg && window.__ggbSuiteLastBackTarget !== dlg) {
                  window.__ggbSuiteLastBackTarget = dlg;
                  // 2a) 对话框内有「取消/关闭」按钮（如打印预览）：直接点它
                  var btns = dlg.querySelectorAll('button,[role=button]');
                  for (var i = 0; i < btns.length; i++) {
                    var bt = String(btns[i].textContent || '').replace(/\s+/g, '').trim();
                    if (bt === '取消' || bt === 'Cancel' || bt === '关闭' || bt === 'Close') { btns[i].click(); return true; }
                  }
                  // 2b) 否则向遮罩派发一次完整鼠标点击，触发 autoHide（如导出图片对话框）
                  var glass = document.querySelector('.gwt-PopupPanelGlass');
                  if (glass) {
                    try {
                      var x = 6, y = Math.round(window.innerHeight / 2);
                      var init = { bubbles: true, cancelable: true, clientX: x, clientY: y, button: 0 };
                      glass.dispatchEvent(new MouseEvent('mousedown', init));
                      glass.dispatchEvent(new MouseEvent('mouseup', init));
                      glass.dispatchEvent(new MouseEvent('click', init));
                    } catch (e) {}
                  }
                  return true;
                }
                // 3) 侧滑面板（设置等）：派发 Escape 关闭
                var sheet = document.querySelector('.floatingSideSheet');
                if (sheet && window.__ggbSuiteLastBackTarget !== sheet) {
                  window.__ggbSuiteLastBackTarget = sheet;
                  try {
                    var kev = new KeyboardEvent('keydown', { key: 'Escape', code: 'Escape', keyCode: 27, which: 27, bubbles: true, cancelable: true });
                    try { (document.activeElement || document.body).dispatchEvent(kev); } catch (e) {}
                    try { sheet.dispatchEvent(kev); } catch (e) {}
                    try { document.body.dispatchEvent(kev); } catch (e) {}
                  } catch (e) {}
                  return true;
                }
              } catch (e) {}
              return false;
            })()
        """.trimIndent()
    }

    private lateinit var rootView: View
    private lateinit var webContainer: FrameLayout
    private lateinit var progressBar: ProgressBar
    private lateinit var errorView: View
    private lateinit var errorMessage: TextView
    private lateinit var webView: WebView
    private lateinit var webBridge: WebBridge

    private val uiHandler = Handler(Looper.getMainLooper())

    private var fileChooserCallback: ValueCallback<Array<Uri>>? = null

    /** 主文档加载完成且当前是内置套件页面 */
    private var pageReady = false
    private var currentPageUrl: String? = null
    private var lastBackPressTime = 0L

    /** 由系统文件选择器 / ACTION_VIEW 传入、等待页面就绪后加载的 .ggb 内容 */
    private var pendingOpenBase64: String? = null
    private var pendingOpenName: String? = null

    private val enhanceJs: String by lazy(LazyThreadSafetyMode.NONE) {
        assets.open("ggb_suite_enhance.js").bufferedReader().use { it.readText() }
    }

    // 网页 <input type=file>（如个别对话框里的本地文件入口）
    private val fileChooserLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val callback = fileChooserCallback
            fileChooserCallback = null
            if (callback == null) return@registerForActivityResult
            val uris: Array<Uri>? = if (result.resultCode == Activity.RESULT_OK) {
                val data = result.data
                when {
                    data == null -> null
                    data.clipData != null -> {
                        val clip = data.clipData!!
                        Array(clip.itemCount) { clip.getItemAt(it).uri }
                    }
                    data.data != null -> arrayOf(data.data!!)
                    else -> null
                }
            } else {
                null
            }
            callback.onReceiveValue(uris?.takeIf { it.isNotEmpty() })
        }

    // 主菜单「打开」→ 系统文件选择器
    private val openDocumentLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode != Activity.RESULT_OK) return@registerForActivityResult
            val data = result.data ?: return@registerForActivityResult
            val uri: Uri? = when {
                data.clipData != null && data.clipData!!.itemCount > 0 -> data.clipData!!.getItemAt(0).uri
                else -> data.data
            }
            if (uri != null) openLocalFile(uri)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(R.style.Theme_GeoGebraSuite) // 从启动主题切换到正式主题
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContentView(R.layout.activity_main)

        rootView = findViewById(R.id.root)
        webContainer = findViewById(R.id.webContainer)
        progressBar = findViewById(R.id.progressBar)
        errorView = findViewById(R.id.errorView)
        errorMessage = findViewById(R.id.errorMessage)

        findViewById<Button>(R.id.retryButton).setOnClickListener { retryLoad() }
        findViewById<Button>(R.id.openBrowserButton).setOnClickListener {
            openExternally(Uri.parse(OFFICIAL_SITE))
        }

        applyWindowInsets()
        warnIfWebViewOutdated()

        webBridge = WebBridge(
            context = applicationContext,
            onToast = { message -> runOnUiThread { toast(message) } },
            onPrintRequested = { runOnUiThread { printCurrentPage() } },
            onOpenExternal = { url -> runOnUiThread { handleExternalJsUrl(url) } },
            onOpenFilePicker = { runOnUiThread { launchOpenDocument() } },
        )

        createWebView()

        val restored = savedInstanceState != null && webView.restoreState(savedInstanceState) != null
        if (!restored) {
            loadUrl(buildStartUrl())
        }

        handleViewIntent(intent)
        setupBackNavigation()
    }

    // ---------------------------------------------------------------------
    // 语言：跟随系统（简中 / 繁中 / 英文）
    // ---------------------------------------------------------------------

    private fun resolveSuiteLang(): String {
        val locale = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            resources.configuration.locales[0]
        } else {
            @Suppress("DEPRECATION")
            resources.configuration.locale
        }
        val language = locale.language.lowercase()
        val country = locale.country.uppercase()
        return when {
            language == "zh" && (country == "TW" || country == "HK" || country == "MO") -> "zh_TW"
            language == "zh" -> "zh_CN"
            else -> "en"
        }
    }

    private fun buildStartUrl(): String = "$START_PAGE?lang=${resolveSuiteLang()}"

    // ---------------------------------------------------------------------
    // 系统栏 / 刘海屏 / 输入法安全区适配
    // ---------------------------------------------------------------------

    private fun applyWindowInsets() {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.isAppearanceLightStatusBars = true
        controller.isAppearanceLightNavigationBars = true

        ViewCompat.setOnApplyWindowInsetsListener(rootView) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout()
            )
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            view.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, ime.bottom))
            WindowInsetsCompat.CONSUMED
        }
    }

    private fun warnIfWebViewOutdated() {
        try {
            val ua = WebSettings.getDefaultUserAgent(this)
            val major = Regex("Chrome/(\\d+)").find(ua)?.groupValues?.getOrNull(1)?.toIntOrNull()
            if (major != null && major < 100) {
                toast(getString(R.string.webview_outdated))
            }
        } catch (_: Throwable) {
        }
    }

    // ---------------------------------------------------------------------
    // WebView 创建与配置
    // ---------------------------------------------------------------------

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView() {
        val wv = WebView(this)
        wv.layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
        wv.setBackgroundColor(Color.WHITE)
        wv.overScrollMode = View.OVER_SCROLL_NEVER
        wv.isVerticalScrollBarEnabled = false
        wv.isHorizontalScrollBarEnabled = false

        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            useWideViewPort = true
            loadWithOverviewMode = false
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            cacheMode = WebSettings.LOAD_DEFAULT
            // 锁定字体缩放：系统字号变化不影响 GeoGebra 的 Canvas 排版
            textZoom = 100
            // 页面 viewport 已是 maximum-scale=1；关闭 WebView 自带缩放，避免与 GeoGebra 手势冲突
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
            allowFileAccess = false
            allowContentAccess = false
            setGeolocationEnabled(false)
            userAgentString = userAgentString + " GeoGebraSuiteAndroid/" + BuildConfig.VERSION_NAME
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                // 离线应用：关闭安全浏览的联网检查
                safeBrowsingEnabled = false
            }
        }

        if (BuildConfig.DEBUG) {
            WebView.setWebContentsDebuggingEnabled(true)
        }

        wv.webViewClient = SuiteWebViewClient()
        wv.webChromeClient = SuiteChromeClient()
        wv.setDownloadListener { url, userAgent, contentDisposition, mimetype, _ ->
            handleHttpDownload(url, userAgent, contentDisposition, mimetype)
        }
        wv.addJavascriptInterface(webBridge, BRIDGE_NAME)

        webView = wv
        webContainer.removeAllViews()
        webContainer.addView(wv)
    }

    private fun loadUrl(url: String) {
        pageReady = false
        showContent()
        progressBar.isVisible = true
        progressBar.progress = 0
        currentPageUrl = url
        webView.loadUrl(url)
    }

    /** 渲染进程被系统回收或崩溃后，重建 WebView 并恢复当前页面 */
    private fun recreateWebView() {
        val target = currentPageUrl?.takeIf { isSuiteUrl(it) } ?: buildStartUrl()
        try {
            webContainer.removeAllViews()
            webView.stopLoading()
            webView.destroy()
        } catch (_: Throwable) {
        }
        createWebView()
        loadUrl(target)
    }

    // ---------------------------------------------------------------------
    // 离线资源服务：虚拟域名 → APK assets/suite/
    // ---------------------------------------------------------------------

    private fun notFoundResponse(reason: String = "Not Found"): WebResourceResponse {
        return WebResourceResponse(
            "text/plain", "utf-8", 404, reason, emptyMap(),
            ByteArrayInputStream(ByteArray(0))
        )
    }

    private fun mimeTypeFor(path: String): String {
        val ext = path.substringAfterLast('.', "").lowercase()
        return when (ext) {
            "html", "htm" -> "text/html"
            "js", "mjs" -> "application/javascript"
            "css" -> "text/css"
            "json" -> "application/json"
            "xml" -> "application/xml"
            "txt" -> "text/plain"
            "csv" -> "text/csv"
            "svg" -> "image/svg+xml"
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "ico" -> "image/x-icon"
            "woff" -> "font/woff"
            "woff2" -> "font/woff2"
            "ttf" -> "font/ttf"
            "otf" -> "font/otf"
            "eot" -> "application/vnd.ms-fontobject"
            "wasm" -> "application/wasm"
            "mp3" -> "audio/mpeg"
            "mp4" -> "video/mp4"
            "pdf" -> "application/pdf"
            else -> "application/octet-stream"
        }
    }

    private fun isTextMime(mime: String): Boolean {
        return mime.startsWith("text/") ||
            mime.contains("javascript") || mime.contains("json") ||
            mime.contains("xml") || mime.contains("svg")
    }

    // ---------------------------------------------------------------------
    // WebViewClient
    // ---------------------------------------------------------------------

    private inner class SuiteWebViewClient : WebViewClient() {

        override fun shouldInterceptRequest(
            view: WebView?,
            request: WebResourceRequest?
        ): WebResourceResponse? {
            val url = request?.url ?: return null
            val host = url.host?.lowercase().orEmpty()
            if (host != ASSET_HOST) {
                // 离线移植版：不发起任何真实外网请求，一律拦截返回 404
                return notFoundResponse("Blocked offline")
            }
            var path = url.path ?: "/"
            if (path.isEmpty() || path == "/") path = "/suite.html"
            val decoded = try {
                Uri.decode(path)
            } catch (_: Throwable) {
                path
            }
            if (decoded.contains("..")) return notFoundResponse()
            val assetPath = "$ASSET_DIR$decoded"
            return try {
                val stream = assets.open(assetPath, AssetManager.ACCESS_STREAMING)
                val mime = mimeTypeFor(assetPath)
                val encoding = if (isTextMime(mime)) "UTF-8" else null
                WebResourceResponse(
                    mime, encoding, 200, "OK",
                    mapOf("Cache-Control" to "no-cache"), stream
                )
            } catch (e: IOException) {
                Log.w(TAG, "asset not found: $assetPath")
                notFoundResponse()
            }
        }

        override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
            val uri = request?.url ?: return false
            val scheme = uri.scheme?.lowercase()
            if (scheme == "http" || scheme == "https") {
                val host = uri.host?.lowercase().orEmpty()
                if (host == ASSET_HOST) return false // 内置资源：留在 WebView
                handleExternalJsUrl(uri.toString())
                return true
            }
            if (scheme == "about" || scheme == "javascript" || scheme == "blob" || scheme == "data") {
                return false
            }
            openExternally(uri)
            return true
        }

        override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
            super.onPageStarted(view, url, favicon)
            pageReady = false
            if (url != null) {
                currentPageUrl = url
                if (isSuiteUrl(url)) {
                    showContent()
                    progressBar.isVisible = true
                }
            }
        }

        override fun onPageFinished(view: WebView?, url: String?) {
            super.onPageFinished(view, url)
            if (url == null) return
            currentPageUrl = url
            progressBar.isVisible = false
            if (view != null && isSuiteUrl(url)) {
                pageReady = true
                view.evaluateJavascript(enhanceJs, null)
                applyPendingOpenFile()
            }
        }

        override fun onReceivedError(
            view: WebView?,
            request: WebResourceRequest?,
            error: WebResourceError?
        ) {
            super.onReceivedError(view, request, error)
            if (request?.isForMainFrame != true) return
            // ERROR_UNKNOWN 多为主动取消/重定向产生，不当作错误页
            if (error != null && error.errorCode == ERROR_UNKNOWN) return
            val detail = error?.description?.toString() ?: getString(R.string.error_message_default)
            showError(getString(R.string.error_message_detail, detail))
        }

        override fun onReceivedHttpError(
            view: WebView?,
            request: WebResourceRequest?,
            errorResponse: WebResourceResponse?
        ) {
            super.onReceivedHttpError(view, request, errorResponse)
            if (request?.isForMainFrame == true && errorResponse != null && errorResponse.statusCode >= 400) {
                showError(getString(R.string.error_http, errorResponse.statusCode))
            }
        }

        override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
            Log.w(TAG, "WebView render process gone, didCrash=${detail?.didCrash()}")
            toast(getString(R.string.page_crashed))
            recreateWebView()
            return true
        }

        override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
            super.doUpdateVisitedHistory(view, url, isReload)
            if (url != null && !url.startsWith("about:")) currentPageUrl = url
        }
    }

    // ---------------------------------------------------------------------
    // WebChromeClient：进度条 + 文件选择
    // ---------------------------------------------------------------------

    private inner class SuiteChromeClient : WebChromeClient() {

        override fun onProgressChanged(view: WebView?, newProgress: Int) {
            super.onProgressChanged(view, newProgress)
            if (newProgress >= 100) {
                progressBar.isVisible = false
            } else if (webView.isVisible) {
                progressBar.isVisible = true
                progressBar.progress = newProgress
            }
        }

        override fun onShowFileChooser(
            webView: WebView?,
            filePathCallback: ValueCallback<Array<Uri>>?,
            fileChooserParams: FileChooserParams?
        ): Boolean {
            fileChooserCallback?.onReceiveValue(null)
            fileChooserCallback = filePathCallback

            val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
                putExtra(
                    Intent.EXTRA_MIME_TYPES,
                    arrayOf(
                        "application/vnd.geogebra.file",
                        "application/vnd.geogebra.slides",
                        "application/vnd.geogebra.tool",
                        "application/zip",
                        "application/octet-stream",
                        "image/*",
                        "text/plain",
                        "text/csv"
                    )
                )
                if (fileChooserParams?.mode == FileChooserParams.MODE_OPEN_MULTIPLE) {
                    putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                }
            }
            return try {
                fileChooserLauncher.launch(Intent.createChooser(intent, getString(R.string.choose_file)))
                true
            } catch (e: Exception) {
                Log.w(TAG, "file chooser launch failed", e)
                fileChooserCallback = null
                filePathCallback?.onReceiveValue(null)
                false
            }
        }

        override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
            if (BuildConfig.DEBUG) {
                Log.d(TAG, consoleMessage?.message() ?: "")
            }
            return true
        }
    }

    // ---------------------------------------------------------------------
    // 主菜单「打开」→ 系统文件选择器
    // ---------------------------------------------------------------------

    private fun launchOpenDocument() {
        try {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
            }
            openDocumentLauncher.launch(intent)
        } catch (t: Throwable) {
            Log.w(TAG, "open document launch failed", t)
            toast(getString(R.string.open_file_read_failed))
        }
    }

    // ---------------------------------------------------------------------
    // 错误页 / 重试
    // ---------------------------------------------------------------------

    private fun showError(message: String) {
        progressBar.isVisible = false
        errorMessage.text = message
        errorView.isVisible = true
        webView.isVisible = false
        pageReady = false
    }

    private fun showContent() {
        if (errorView.isVisible) {
            errorView.isVisible = false
            webView.isVisible = true
        }
    }

    private fun retryLoad() {
        val target = currentPageUrl?.takeIf { isSuiteUrl(it) } ?: buildStartUrl()
        loadUrl(target)
    }

    // ---------------------------------------------------------------------
    // 外部链接（帮助/版权等官方外链 → 系统浏览器；其它外链一律忽略）
    // ---------------------------------------------------------------------

    private fun handleExternalJsUrl(raw: String) {
        val url = raw.trim()
        if (url.isEmpty()) return
        val uri = try {
            Uri.parse(url)
        } catch (_: Throwable) {
            return
        }
        val scheme = uri.scheme?.lowercase()
        if (scheme == "http" || scheme == "https") {
            val host = uri.host?.lowercase().orEmpty()
            if (host == OFFICIAL_HOST || host.endsWith(".$OFFICIAL_HOST")) {
                openExternally(uri)
            }
            // 其它站点：离线版忽略，不打开
        } else if (scheme == "mailto" || scheme == "tel") {
            openExternally(uri)
        }
    }

    private fun openExternally(uri: Uri) {
        try {
            val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            toast(getString(R.string.reopen_browser_failed))
        } catch (t: Throwable) {
            toast(getString(R.string.reopen_browser_failed))
        }
    }

    private fun isSuiteUrl(url: String): Boolean {
        return try {
            val uri = Uri.parse(url)
            uri.host?.lowercase() == ASSET_HOST
        } catch (t: Throwable) {
            false
        }
    }

    // ---------------------------------------------------------------------
    // http(s) 下载兜底（离线版正常情况下不会触发）
    // ---------------------------------------------------------------------

    private fun handleHttpDownload(
        url: String,
        userAgent: String,
        contentDisposition: String,
        mimetype: String,
    ) {
        if (!url.startsWith("http://") && !url.startsWith("https://")) return
        // 离线版不访问外网：内置域名走资源拦截，其余外链直接忽略
        if (Uri.parse(url).host?.lowercase() != ASSET_HOST) {
            toast(getString(R.string.download_failed))
            return
        }
        try {
            val fileName = URLUtil.guessFileName(url, contentDisposition, mimetype)
            val request = android.app.DownloadManager.Request(Uri.parse(url)).apply {
                setMimeType(mimetype)
                addRequestHeader("User-Agent", userAgent)
                setTitle(fileName)
                setNotificationVisibility(
                    android.app.DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED
                )
                setDestinationInExternalPublicDir(
                    Environment.DIRECTORY_DOWNLOADS,
                    "GeoGebra/$fileName"
                )
            }
            val dm = getSystemService(DOWNLOAD_SERVICE) as android.app.DownloadManager
            dm.enqueue(request)
            toast(getString(R.string.download_started))
        } catch (t: Throwable) {
            Log.w(TAG, "http download failed", t)
            toast(getString(R.string.download_failed))
        }
    }

    // ---------------------------------------------------------------------
    // 打印（由页面里的 window.print() 触发）
    // ---------------------------------------------------------------------

    private fun printCurrentPage() {
        try {
            val printManager = getSystemService(PRINT_SERVICE) as PrintManager
            @Suppress("DEPRECATION")
            val adapter = webView.createPrintDocumentAdapter()
                ?: throw IllegalStateException("no print adapter")
            printManager.print("GeoGebra", adapter, null)
        } catch (t: Throwable) {
            Log.w(TAG, "print failed", t)
            toast(getString(R.string.printing_unavailable))
        }
    }

    // ---------------------------------------------------------------------
    // 打开本地 .ggb/.ggs/.ggt 文件（ACTION_VIEW / ACTION_SEND / 文件选择器）
    // ---------------------------------------------------------------------

    private fun handleViewIntent(intent: Intent?) {
        when (intent?.action) {
            Intent.ACTION_VIEW -> intent.data?.let { openLocalFile(it) }
            Intent.ACTION_SEND -> {
                val uri: Uri? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_STREAM)
                }
                if (uri != null) openLocalFile(uri)
            }
        }
    }

    private fun openLocalFile(uri: Uri) {
        val bytes = readUriBytes(uri, MAX_OPEN_FILE_BYTES)
        if (bytes == null) {
            toast(getString(R.string.open_file_read_failed))
            return
        }
        if (bytes.size > MAX_OPEN_FILE_BYTES) {
            toast(getString(R.string.open_file_too_large))
            return
        }
        // .ggb/.ggs/.ggt 本质是 ZIP 包，校验魔数避免用错误数据调用 setBase64
        if (bytes.size < 4 || bytes[0] != 'P'.code.toByte() || bytes[1] != 'K'.code.toByte()) {
            toast(getString(R.string.open_file_invalid))
            return
        }
        pendingOpenBase64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
        pendingOpenName = queryDisplayName(uri) ?: "GeoGebra.ggb"
        if (pageReady) {
            applyPendingOpenFile()
        }
    }

    private fun readUriBytes(uri: Uri, limit: Int): ByteArray? {
        return try {
            contentResolver.openInputStream(uri)?.use { input ->
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(64 * 1024)
                var total = 0
                while (total <= limit) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    val keep = minOf(n, limit + 1 - total)
                    out.write(buffer, 0, keep)
                    total += keep
                    if (keep < n) break
                }
                out.toByteArray()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "read uri failed", t)
            null
        }
    }

    private fun queryDisplayName(uri: Uri): String? {
        return try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            } ?: uri.lastPathSegment?.substringAfterLast('/')
        } catch (t: Throwable) {
            uri.lastPathSegment?.substringAfterLast('/')
        }
    }

    /**
     * 把待打开的 Base64 交给页面：等待 ggbApplet 就绪后调用 setBase64() 加载构造。
     * （网页端 ggbApplet.openFile(file) 在部分场景不生效，setBase64 经验证可靠。）
     */
    private fun applyPendingOpenFile() {
        val base64 = pendingOpenBase64 ?: return
        val name = pendingOpenName ?: "GeoGebra.ggb"
        pendingOpenBase64 = null
        pendingOpenName = null

        val successMsg = JSONObject.quote(getString(R.string.open_file_success, name))
        val invalidMsg = JSONObject.quote(getString(R.string.open_file_invalid))
        val js = """
            (function () {
              var b64 = "$base64";
              var tries = 0;
              function tick() {
                if (window.ggbApplet && window.ggbApplet.setBase64) {
                  try {
                    window.ggbApplet.setBase64(b64);
                    if (window.GeoGebraApp && window.GeoGebraApp.toast) { window.GeoGebraApp.toast($successMsg); }
                  } catch (e) {
                    if (window.GeoGebraApp && window.GeoGebraApp.toast) { window.GeoGebraApp.toast($invalidMsg); }
                  }
                  return;
                }
                if (tries++ < 240) { setTimeout(tick, 500); }
              }
              tick();
            })();
        """.trimIndent()
        webView.evaluateJavascript(js, null)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleViewIntent(intent)
    }

    // ---------------------------------------------------------------------
    // 返回键：先关闭网页弹层/主菜单 → 网页后退 → 双击退出
    // ---------------------------------------------------------------------

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (errorView.isVisible) {
                    if (webView.canGoBack()) {
                        showContent()
                        webView.goBack()
                    } else {
                        finish()
                    }
                    return
                }
                webView.evaluateJavascript(CLOSE_POPUP_JS) { result ->
                    if (result == "true") {
                        // 已关闭网页弹层/主菜单，消费掉本次返回键
                        return@evaluateJavascript
                    }
                    if (webView.canGoBack()) {
                        webView.goBack()
                        return@evaluateJavascript
                    }
                    val now = System.currentTimeMillis()
                    if (now - lastBackPressTime <= EXIT_CONFIRM_INTERVAL_MS) {
                        finish()
                    } else {
                        lastBackPressTime = now
                        toast(getString(R.string.press_back_again))
                    }
                }
            }
        })
    }

    // ---------------------------------------------------------------------
    // 生命周期
    // ---------------------------------------------------------------------

    override fun onResume() {
        super.onResume()
        webView.onResume()
    }

    override fun onPause() {
        webView.onPause()
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        try {
            webView.saveState(outState)
        } catch (_: Throwable) {
        }
    }

    override fun onDestroy() {
        uiHandler.removeCallbacksAndMessages(null)
        try {
            fileChooserCallback?.onReceiveValue(null)
            fileChooserCallback = null
            webContainer.removeView(webView)
            webView.stopLoading()
            webView.settings.javaScriptEnabled = false
            webView.removeAllViews()
            webView.destroy()
        } catch (_: Throwable) {
        }
        try {
            webBridge.shutdown()
        } catch (_: Throwable) {
        }
        super.onDestroy()
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }
}
