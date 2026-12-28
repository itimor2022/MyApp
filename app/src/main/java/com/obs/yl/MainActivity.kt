package com.obs.yl

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.net.http.SslError
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.webkit.SslErrorHandler
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.addCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.drake.net.utils.TipUtils
import com.google.gson.Gson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    private var lastExitTime: Long = 0

    private lateinit var wb: WebView
    private lateinit var tvReload: TextView
    private lateinit var llLoading: LinearLayout
    private lateinit var llError: LinearLayout

    protected var mSwipeBackHelper: SwipeBackHelper? = null

    // 文件上传相关
    private var uploadMessage: ValueCallback<Uri>? = null
    private var uploadMessageAboveL: ValueCallback<Array<Uri>>? = null
    private val FILECHOOSER_RESULTCODE = 1
    private val REQUEST_SELECT_FILES = 2

    private val gson by lazy { Gson() }
    private val repository by lazy { RemoteConfigRepository(applicationContext, App.httpClient) }
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private var domains: MutableList<DomainItem> = mutableListOf()
    private var currentIndex: Int = -1
    private var currentUrl: String = ""

    private var bootResolved = false
    private var mainFrameFailed = false
    private var currentLoadToken = 0L
    private val failedDomainUrls = mutableSetOf<String>()

    private var probeJob: Job? = null

    // 白屏熔断器：主流程超时仍未标记成功时，先切线路，全部失败再显示错误页
    private val mainHandler = Handler(Looper.getMainLooper())
    private var blankTimeoutToken: Any? = null
    private val blankTimeoutMs: Long = 15_000L
    private val blankProbeRunnable = Runnable {
        if (!bootResolved && !isFinishing && !isDestroyed) {
            LogUtil.w("MainActivity", "blank-timeout fired, force show error")
            mainFrameFailed = true
            probeJob?.cancel()
            if (failedDomainUrls.isEmpty()) {
                if (currentUrl.isNotBlank()) failedDomainUrls += currentUrl
                switchToNextDomainOrFallback()
            } else {
                showErrorState()
            }
        }
    }

    private fun armBlankTimeout() {
        cancelBlankTimeout()
        blankTimeoutToken = Any().also { mainHandler.postDelayed(blankProbeRunnable, blankTimeoutMs) }
    }

    private fun cancelBlankTimeout() {
        blankTimeoutToken?.let { mainHandler.removeCallbacks(blankProbeRunnable) }
        blankTimeoutToken = null
    }

    // 文件选择结果处理
    private val filePickerLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (uploadMessageAboveL != null) {
            handleFileUploadResult(result.resultCode, result.data, uploadMessageAboveL)
            uploadMessageAboveL = null
        } else if (uploadMessage != null) {
            handleFileUploadResultLegacy(result.resultCode, result.data, uploadMessage)
            uploadMessage = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContentView(R.layout.activity_main)

        mSwipeBackHelper = SwipeBackHelper(this)

        wb = findViewById(R.id.web)
        tvReload = findViewById(R.id.tv_reload)
        llLoading = findViewById(R.id.ll_loading)
        llError = findViewById(R.id.ll_error)

        parseIntentData()
        initWebView()

        if (domains.isNotEmpty() && currentIndex in domains.indices) {
            loadDomainAt(currentIndex)
        } else if (currentUrl.isNotBlank()) {
            loadUrlDirect(currentUrl)
        } else {
            showErrorState()
        }

        onBackPressedDispatcher.addCallback {
            if (wb.canGoBack()) {
                wb.goBack()
                return@addCallback
            }

            if (System.currentTimeMillis() - lastExitTime > 2000) {
                TipUtils.toast("再按一次返回键退出")
                lastExitTime = System.currentTimeMillis()
            } else {
                finish()
            }
        }

        tvReload.setOnClickListener {
            LogUtil.d("MainActivity", "tv_reload clicked url=$currentUrl domains=${domains.size} idx=$currentIndex bootResolved=$bootResolved")
            llError.visibility = View.GONE
            llLoading.visibility = View.VISIBLE
            bootResolved = false
            mainFrameFailed = false
            failedDomainUrls.clear()
            probeJob?.cancel()
            probeJob = null
            cancelBlankTimeout()
            // 数据全空时回退到上次成功的 url（不再陷入 else showErrorState 死循环）
            if (currentUrl.isBlank() && domains.isEmpty()) {
                val cached = runCatching { ConfigCache.readLastGoodUrl(this) }.getOrDefault("")
                if (cached.isNotBlank()) {
                    currentUrl = cached
                    currentIndex = -1
                    LogUtil.d("MainActivity", "retry fallback to lastGoodUrl=$currentUrl")
                }
            }

            if (domains.size > 1) {
                val nextIndex = (currentIndex.coerceAtLeast(0) + 1) % domains.size
                LogUtil.d("MainActivity", "manual reload switches domain idx=$nextIndex url=${domains[nextIndex].url}")
                loadDomainAt(nextIndex)
            } else {
                retryBootFlow()
            }
        }
    }

    private fun parseIntentData() {
        currentUrl = intent.getStringExtra("url").orEmpty().trim()
        currentIndex = intent.getIntExtra("selected_index", -1)

        val domainsJson = intent.getStringExtra("domains_json").orEmpty()
        if (domainsJson.isNotBlank()) {
            val parsed = runCatching {
                gson.fromJson(domainsJson, Array<DomainItem>::class.java)
                    ?.toList()
                    .orEmpty()
            }.getOrDefault(emptyList())

            domains.clear()
            domains.addAll(parsed)
        }

        if (currentIndex !in domains.indices && domains.isNotEmpty()) {
            currentIndex = 0
            currentUrl = domains[0].url
        }
    }

    private fun initWebView() {
        val setting = wb.settings
        setting.javaScriptEnabled = true
        setting.domStorageEnabled = true
        setting.loadsImagesAutomatically = true
        setting.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
        setting.cacheMode = WebSettings.LOAD_DEFAULT
        setting.useWideViewPort = true
        setting.loadWithOverviewMode = true
        setting.allowFileAccess = true  // 允许文件访问
        setting.allowContentAccess = true  // 允许内容访问
        // 设置文件上传相关
        setting.setSupportZoom(false)
        setting.builtInZoomControls = false
        setting.displayZoomControls = false
        // 启用文本选择/复制
        setting.javaScriptCanOpenWindowsAutomatically = true
        wb.isLongClickable = true
        wb.isHorizontalScrollBarEnabled = false
        wb.isVerticalScrollBarEnabled = false
        wb.isLongClickable = true
        wb.isHapticFeedbackEnabled = true
        wb.isFocusable = true
        wb.isFocusableInTouchMode = true
        wb.webChromeClient = object : WebChromeClient() {

            // Android 3.0+
            fun openFileChooser(uploadMsg: ValueCallback<Uri>) {
                uploadMessage = uploadMsg
                openFileChooser()
            }

            // Android 3.0+
            fun openFileChooser(uploadMsg: ValueCallback<Uri>, acceptType: String) {
                uploadMessage = uploadMsg
                openFileChooser()
            }

            // Android 4.1+
            fun openFileChooser(uploadMsg: ValueCallback<Uri>, acceptType: String, capture: String) {
                uploadMessage = uploadMsg
                openFileChooser()
            }

            // Android 5.0+
            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>,
                fileChooserParams: FileChooserParams
            ): Boolean {
                uploadMessageAboveL = filePathCallback
                openFileChooser()
                return true
            }
        }

        wb.webViewClient = object : WebViewClient() {

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                LogUtil.d("MainActivity", "onPageStarted url=$url currentUrl=$currentUrl")
                if (url == currentUrl) {
                    mainFrameFailed = false
                    llError.visibility = View.GONE
                    llLoading.visibility = View.VISIBLE
                }
                // 每一次主 frame 开始加载都重新计时，避免上次残留超时提前引爆
                armBlankTimeout()
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                LogUtil.d("MainActivity", "onPageFinished url=$url mainFrameFailed=$mainFrameFailed bootResolved=$bootResolved")

                if (mainFrameFailed) return

                val finishedUrl = url.orEmpty()
                if (finishedUrl.isBlank()) return

                view?.let { inspectPageContent(it, finishedUrl) }
            }

            override fun onReceivedHttpError(
                view: WebView?,
                request: WebResourceRequest?,
                errorResponse: WebResourceResponse?
            ) {
                super.onReceivedHttpError(view, request, errorResponse)

                if (request?.isForMainFrame == true) {
                    cancelBlankTimeout()
                    val code = errorResponse?.statusCode ?: -1
                    LogUtil.w("MainActivity", "onReceivedHttpError code=$code url=${request.url}")
                    if (code != 200) {
                        handleMainFrameFailure()
                    }
                }
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest,
                error: WebResourceError?
            ) {
                super.onReceivedError(view, request, error)

                if (request.isForMainFrame) {
                    cancelBlankTimeout()
                    LogUtil.w(
                        "MainActivity",
                        "onReceivedError url=${request.url} code=${error?.errorCode} desc=${error?.description}"
                    )
                    handleMainFrameFailure()
                }
            }

            override fun onReceivedSslError(
                view: WebView?,
                handler: SslErrorHandler?,
                error: SslError?
            ) {
                handler?.cancel()
                cancelBlankTimeout()
                LogUtil.w("MainActivity", "onReceivedSslError err=$error")
                handleMainFrameFailure()
            }

            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest
            ): Boolean {
                val targetUrl = request.url.toString()
                return if (targetUrl.startsWith("http://") || targetUrl.startsWith("https://")) {
                    false
                } else {
                    try {
                        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(targetUrl)))
                        true
                    } catch (_: Exception) {
                        false
                    }
                }
            }
        }
    }

    private fun inspectPageContent(view: WebView, pageUrl: String, attempt: Int = 0) {
        if (isFinishing || isDestroyed || mainFrameFailed || bootResolved || view.url != pageUrl) return

        view.evaluateJavascript(
            """
            (function() {
                try {
                    var bodyText = (document.body && document.body.innerText) ? document.body.innerText : '';
                    bodyText = bodyText.substring(0, 2000).trim();
                    var contentElements = document.querySelectorAll(
                        'img,canvas,video,iframe,svg,button,input,select,textarea,[role="img"]'
                    );
                    var visibleContentCount = 0;
                    for (var i = 0; i < contentElements.length; i++) {
                        var element = contentElements[i];
                        var style = window.getComputedStyle(element);
                        var rect = element.getBoundingClientRect();
                        if (style.display !== 'none' &&
                            style.visibility !== 'hidden' &&
                            Number(style.opacity) > 0 &&
                            rect.width > 2 &&
                            rect.height > 2) {
                            visibleContentCount++;
                        }
                    }
                    var loadedImageCount = 0;
                    var loadedMediaCount = 0;
                    for (var j = 0; j < contentElements.length; j++) {
                        var media = contentElements[j];
                        var tag = media.tagName ? media.tagName.toLowerCase() : '';
                        var mediaStyle = window.getComputedStyle(media);
                        var mediaRect = media.getBoundingClientRect();
                        var isVisible = mediaStyle.display !== 'none' &&
                            mediaStyle.visibility !== 'hidden' &&
                            Number(mediaStyle.opacity) > 0 &&
                            mediaRect.width > 2 &&
                            mediaRect.height > 2;
                        if (!isVisible) continue;
                        if (tag === 'img') {
                            if (media.complete && media.naturalWidth > 0 && media.naturalHeight > 0) {
                                loadedImageCount++;
                            }
                        } else if (tag === 'video') {
                            if (media.readyState >= 2 || media.videoWidth > 0) {
                                loadedMediaCount++;
                            }
                        } else if (tag === 'canvas') {
                            if (media.width > 2 && media.height > 2) {
                                try {
                                    var canvasContext = media.getContext('2d');
                                    if (canvasContext) {
                                        var pixels = canvasContext.getImageData(
                                            0,
                                            0,
                                            Math.min(media.width, 64),
                                            Math.min(media.height, 64)
                                        ).data;
                                        for (var pixel = 3; pixel < pixels.length; pixel += 4) {
                                            if (pixels[pixel] > 0) {
                                                loadedMediaCount++;
                                                break;
                                            }
                                        }
                                    }
                                } catch (e) {}
                            }
                        }
                    }
                    var hasContent = bodyText.length > 0 || loadedImageCount > 0 || loadedMediaCount > 0;
                    return {
                        body: bodyText,
                        visibleContentCount: visibleContentCount,
                        loadedImageCount: loadedImageCount,
                        loadedMediaCount: loadedMediaCount,
                        hasContent: hasContent,
                        blankReason: hasContent ? '' : 'no_visible_content'
                    };
                } catch (e) {
                    return {error: String(e), hasContent: false};
                }
            })();
            """.trimIndent()
        ) { value ->
            if (isFinishing || isDestroyed || mainFrameFailed || bootResolved || view.url != pageUrl) {
                return@evaluateJavascript
            }

            val raw = value.orEmpty()
            val parsed = runCatching { JSONObject(raw) }.getOrNull()
            val hasContent = parsed?.optBoolean("hasContent", false) ?: false
            val blankReason = parsed?.optString("blankReason", "invalid_result").orEmpty()
            val body = parsed?.optString("body").orEmpty().lowercase()
            val hitErrorKeyword =
                body.contains("404 not found") ||
                        body.contains("not found") ||
                        body.contains("403 forbidden") ||
                        body.contains("forbidden") ||
                        body.contains("502 bad gateway") ||
                        body.contains("503 service unavailable") ||
                        body.contains("系统维护") ||
                        body.contains("页面不存在") ||
                        body.contains("访问被拒绝") ||
                        body.contains("网站暂时无法访问")

            if (!hasContent && !hitErrorKeyword && attempt < 12) {
                mainHandler.postDelayed(
                    { inspectPageContent(view, pageUrl, attempt + 1) },
                    500L
                )
                return@evaluateJavascript
            }

            if (hitErrorKeyword || !hasContent) {
                LogUtil.w(
                    "MainActivity",
                    "page considered failed: hitKeyword=$hitErrorKeyword hasContent=$hasContent reason=$blankReason url=$pageUrl"
                )
                cancelBlankTimeout()
                handleMainFrameFailure()
                return@evaluateJavascript
            }

            bootResolved = true
            failedDomainUrls.remove(currentUrl)
            cancelBlankTimeout()
            llLoading.visibility = View.GONE
            llError.visibility = View.GONE
            if (currentUrl.isNotBlank()) {
                ConfigCache.saveLastGoodUrl(this@MainActivity, currentUrl)
            }
        }
    }

    // 打开文件选择器
    private fun openFileChooser() {
        val i = Intent(Intent.ACTION_GET_CONTENT)
        i.addCategory(Intent.CATEGORY_OPENABLE)
        i.type = "image/*"  // 可以修改为 "*/*" 允许所有类型，或 "image/*,video/*" 等
        filePickerLauncher.launch(i)
    }

    // Android 5.0+ 处理文件上传结果
    private fun handleFileUploadResult(resultCode: Int, data: Intent?, uploadMessage: ValueCallback<Array<Uri>>?) {
        if (uploadMessage == null) return

        var results: Array<Uri>? = null

        if (resultCode == Activity.RESULT_OK && data != null) {
            val dataString = data.dataString
            val clipData = data.clipData

            if (clipData != null) {
                results = Array(clipData.itemCount) { i ->
                    clipData.getItemAt(i).uri
                }
            } else if (dataString != null) {
                results = arrayOf(Uri.parse(dataString))
            }
        }

        uploadMessage.onReceiveValue(results)
    }

    // 低版本处理文件上传结果
    private fun handleFileUploadResultLegacy(resultCode: Int, data: Intent?, uploadMessage: ValueCallback<Uri>?) {
        if (uploadMessage == null) return

        var result: Uri? = null

        if (resultCode == Activity.RESULT_OK && data != null) {
            val dataString = data.dataString
            if (dataString != null) {
                result = Uri.parse(dataString)
            }
        }

        uploadMessage.onReceiveValue(result)
    }

    private fun retryBootFlow() {
        bootResolved = false
        mainFrameFailed = false
        probeJob?.cancel()
        cancelBlankTimeout()

        if (domains.isNotEmpty()) {
            loadDomainAt(currentIndex.coerceAtLeast(0))
        } else if (currentUrl.isNotBlank()) {
            loadUrlDirect(currentUrl)
        } else {
            showErrorState()
        }
    }

    private fun loadDomainAt(index: Int) {
        if (index !in domains.indices) {
            showErrorState()
            return
        }

        currentIndex = index
        currentUrl = domains[index].url
        verifyThenLoad(index, currentUrl)
    }

    private fun verifyThenLoad(index: Int, url: String) {
        probeJob?.cancel()

        val loadToken = System.nanoTime()
        currentLoadToken = loadToken
        wb.stopLoading()
        llLoading.visibility = View.VISIBLE
        llError.visibility = View.GONE
        armBlankTimeout()

        probeJob = uiScope.launch {
            try {
                val ok = repository.probeLandingUrl(url)
                if (loadToken != currentLoadToken) return@launch

                if (ok) {
                    currentIndex = index
                    currentUrl = url
                    loadUrlDirect(url)
                } else {
                    failedDomainUrls += url
                    switchToNextDomainOrFallback()
                }
            } catch (t: Throwable) {
                LogUtil.e("MainActivity", "verifyThenLoad error url=$url", t)
                if (loadToken == currentLoadToken) {
                    failedDomainUrls += url
                    if (!bootResolved) {
                        switchToNextDomainOrFallback()
                    } else {
                        showErrorState()
                    }
                }
            }
        }
    }

    private fun loadUrlDirect(url: String) {
        currentUrl = url
        mainFrameFailed = false
        llLoading.visibility = View.VISIBLE
        llError.visibility = View.GONE
        // 每次正式加载都重新启动白屏熔断器
        armBlankTimeout()
        wb.stopLoading()
        wb.loadUrl(url)
    }

    private fun switchToNextDomainOrFallback() {
        try {
            if (domains.isEmpty()) {
                showErrorState()
                return
            }

            // 当前首页已经失败时，不再停留在原线路或同一个兜底地址。
            // 按列表顺序尝试下一条，全部尝试后再用远程配置刷新一次列表。
            if (domains.size == 1) {
                refreshDomainsAndRetry()
                return
            }

            val current = currentIndex.coerceIn(0, domains.lastIndex)
            val orderedCandidates = (1 until domains.size).map {
                (current + it) % domains.size
            }
            val nextIndex = orderedCandidates.firstOrNull { candidateIndex ->
                domains[candidateIndex].url !in failedDomainUrls
            }
            if (nextIndex != null) {
                loadDomainAt(nextIndex)
                return
            }

            refreshDomainsAndRetry()
        } catch (t: Throwable) {
            LogUtil.e("MainActivity", "switchToNextDomainOrFallback sync error", t)
            showErrorState()
        }
    }

    private fun refreshDomainsAndRetry() {
        probeJob?.cancel()
        val loadToken = System.nanoTime()
        currentLoadToken = loadToken
        probeJob = uiScope.launch {
            try {
                val fallbackPlan = repository.fetchRuntimeFallbackPlan(emptySet())
                if (loadToken != currentLoadToken) return@launch

                if (fallbackPlan == null || fallbackPlan.domains.isEmpty()) {
                    showErrorState()
                    return@launch
                }

                val nextIndex = if (fallbackPlan.selectedUrl !in failedDomainUrls) {
                    fallbackPlan.selectedIndex.coerceIn(0, fallbackPlan.domains.lastIndex)
                } else {
                    fallbackPlan.domains.indexOfFirst { it.url !in failedDomainUrls }
                }
                if (nextIndex < 0) {
                    showErrorState()
                    return@launch
                }

                domains.clear()
                domains.addAll(fallbackPlan.domains)
                currentIndex = nextIndex
                currentUrl = domains[currentIndex].url
                loadDomainAt(currentIndex)
            } catch (t: Throwable) {
                LogUtil.e("MainActivity", "fetchRuntimeFallbackPlan error", t)
                if (loadToken == currentLoadToken) showErrorState()
            }
        }
    }

    private fun handleMainFrameFailure() {
        if (mainFrameFailed) return
        mainFrameFailed = true
        if (currentUrl.isNotBlank()) {
            failedDomainUrls += currentUrl
        }
        if (!bootResolved) {
            switchToNextDomainOrFallback()
        } else {
            showErrorState()
        }
    }

    private fun showErrorState() {
        llLoading.visibility = View.GONE
        llError.visibility = View.VISIBLE
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean =
        mSwipeBackHelper?.dispatchTouchEvent(ev) {
            super.dispatchTouchEvent(ev)
        } ?: super.dispatchTouchEvent(ev)

    override fun onDestroy() {
        // 清理文件上传回调
        uploadMessage?.onReceiveValue(null)
        uploadMessageAboveL?.onReceiveValue(null)
        uploadMessage = null
        uploadMessageAboveL = null

        cancelBlankTimeout()
        probeJob?.cancel()
        uiScope.cancel()
        runCatching {
            wb.stopLoading()
            wb.loadUrl("about:blank")
            wb.clearHistory()
            wb.removeAllViews()
            wb.destroy()
        }
        super.onDestroy()
    }
}

fun String.showToast() {
    if (this.isEmpty()) return
    Toast.makeText(App.application, this, Toast.LENGTH_SHORT).show()
}
