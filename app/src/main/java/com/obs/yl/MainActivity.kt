package com.obs.yl

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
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
import org.json.JSONTokener

class MainActivity : AppCompatActivity() {

    private var lastExitTime: Long = 0

    private lateinit var wb: WebView
    private lateinit var tvReload: TextView
    private lateinit var tvErrorMessage: TextView
    private lateinit var tvLoadingStatus: TextView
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
    private var prewarmed: Boolean = false

    private var bootResolved = false
    private var mainFrameFailed = false
    private var currentLoadToken = 0L
    private val failedDomainUrls = mutableSetOf<String>()

    private var probeJob: Job? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private var pageTimeoutToken: Any? = null
    private var pageLoadGeneration: Long = 0L
    private var activePageUrl: String = ""
    private var pageContentReady: Boolean = false
    private var healthCheckPending: Boolean = false
    private var consecutiveBlankPageChecks: Int = 0

    private companion object {
        const val PAGE_LOAD_TIMEOUT_MS = 15_000L
        const val PAGE_INSPECT_INTERVAL_MS = 500L
        const val PAGE_INSPECT_MAX_ATTEMPTS = 20
        const val PAGE_HEALTH_CHECK_INTERVAL_MS = 3_000L
        const val PAGE_BLANK_CONFIRM_DELAY_MS = 1_000L
        const val MAX_CONSECUTIVE_BLANK_CHECKS = 3
        const val TIMEOUT_FINAL_CHECK_GRACE_MS = 1_500L
    }

    /**
     * 每个顶层页面加载都创建独立的加载周期。页面内跳转、重定向或重试都会让
     * 旧周期的异步回调失效，避免旧页面的检查结果影响新页面。
     */
    private fun beginPageLoad(url: String, showLoading: Boolean) {
        pageLoadGeneration += 1L
        activePageUrl = url
        pageContentReady = false
        healthCheckPending = false
        consecutiveBlankPageChecks = 0
        mainFrameFailed = false
        llError.visibility = View.GONE
        llLoading.visibility = if (showLoading) View.VISIBLE else View.GONE
        armPageTimeout(pageLoadGeneration)
    }

    private fun armPageTimeout(generation: Long) {
        cancelPageTimeout()
        val token = Any()
        pageTimeoutToken = token
        mainHandler.postDelayed({
            if (token !== pageTimeoutToken ||
                generation != pageLoadGeneration ||
                pageContentReady ||
                mainFrameFailed ||
                isFinishing ||
                isDestroyed
            ) {
                return@postDelayed
            }

            LogUtil.w(
                "MainActivity",
                "page-timeout fired generation=$generation url=$activePageUrl"
            )
            // 超时后不要只依赖 onPageFinished。有些页面已经开始渲染，但因为
            // 某个资源一直不结束，onPageFinished 可能到不了。
            inspectPageContent(
                view = wb,
                pageUrl = wb.url ?: activePageUrl,
                generation = generation,
                attempt = PAGE_INSPECT_MAX_ATTEMPTS,
                finalCheck = true
            )

            // evaluateJavascript 本身异常或渲染进程已卡死时的最后保护。
            val failToken = Any()
            pageTimeoutToken = failToken
            mainHandler.postDelayed({
                if (failToken === pageTimeoutToken &&
                    generation == pageLoadGeneration &&
                    !pageContentReady &&
                    !mainFrameFailed
                ) {
                    handleMainFrameFailure("页面加载超时，未显示有效内容")
                }
            }, TIMEOUT_FINAL_CHECK_GRACE_MS)
        }, PAGE_LOAD_TIMEOUT_MS)
    }

    private fun cancelPageTimeout() {
        pageTimeoutToken = null
    }

    private fun schedulePageHealthCheck(generation: Long, delayMs: Long) {
        if (healthCheckPending || generation != pageLoadGeneration) return
        healthCheckPending = true
        mainHandler.postDelayed({
            if (generation != pageLoadGeneration) return@postDelayed
            healthCheckPending = false
            if (mainFrameFailed || isFinishing || isDestroyed) return@postDelayed
            val pageUrl = wb.url.orEmpty()
            if (pageUrl.isBlank() || pageUrl.startsWith("about:")) return@postDelayed
            inspectPageContent(
                view = wb,
                pageUrl = pageUrl,
                generation = generation,
                fromHealthCheck = true
            )
        }, delayMs)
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
        // 页面加载期间 WebView 上方有固定的浅色加载层，同步窗口首帧底色，
        // 避免旧系统在布局完成前出现一帧纯白。
        window.decorView.setBackgroundColor(Color.rgb(247, 245, 245))

        mSwipeBackHelper = SwipeBackHelper(this)

        wb = findViewById(R.id.web)
        tvReload = findViewById(R.id.tv_reload)
        tvErrorMessage = findViewById(R.id.tv_error_message)
        tvLoadingStatus = findViewById(R.id.tv_loading_status)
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
            cancelPageTimeout()
            failedDomainUrls.clear()
            probeJob?.cancel()
            probeJob = null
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
        prewarmed = intent.getBooleanExtra("prewarmed", false)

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

            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                super.onProgressChanged(view, newProgress)
                if (!pageContentReady && llLoading.visibility == View.VISIBLE && newProgress in 1..99) {
                    tvLoadingStatus.text = "正在加载页面资源 $newProgress%"
                }
            }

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
                val pageUrl = url.orEmpty()
                if (pageUrl.isBlank() || pageUrl.startsWith("about:")) return
                // 首次加载由 WebView 上方的加载层接管。站内换页不铺整屏遮罩，
                // 仍然会重新计时并在页面完成后检查是否真的有可见内容。
                beginPageLoad(
                    url = pageUrl,
                    showLoading = !bootResolved || llLoading.visibility == View.VISIBLE
                )
                if (llLoading.visibility == View.VISIBLE) {
                    tvLoadingStatus.text = "正在加载页面资源"
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                val finishedUrl = url.orEmpty()
                val generation = pageLoadGeneration
                LogUtil.d(
                    "MainActivity",
                    "onPageFinished url=$finishedUrl generation=$generation " +
                        "mainFrameFailed=$mainFrameFailed pageContentReady=$pageContentReady"
                )

                if (finishedUrl.isBlank() || finishedUrl.startsWith("about:")) return
                view?.let {
                    inspectPageContent(
                        view = it,
                        pageUrl = finishedUrl,
                        generation = generation
                    )
                }
            }

            override fun onReceivedHttpError(
                view: WebView?,
                request: WebResourceRequest?,
                errorResponse: WebResourceResponse?
            ) {
                super.onReceivedHttpError(view, request, errorResponse)

                if (request?.isForMainFrame == true) {
                    val code = errorResponse?.statusCode ?: -1
                    LogUtil.w("MainActivity", "onReceivedHttpError code=$code url=${request.url}")
                    if (code != 200) {
                        handleMainFrameFailure("页面请求失败（HTTP $code）")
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
                    LogUtil.w(
                        "MainActivity",
                        "onReceivedError url=${request.url} code=${error?.errorCode} desc=${error?.description}"
                    )
                    handleMainFrameFailure(
                        error?.description
                            ?.takeIf { it.isNotBlank() }
                            ?.let { "页面加载失败：$it" }
                            ?: "页面加载失败，请点击重新加载"
                    )
                }
            }

            override fun onReceivedSslError(
                view: WebView?,
                handler: SslErrorHandler?,
                error: SslError?
            ) {
                handler?.cancel()
                LogUtil.w("MainActivity", "onReceivedSslError err=$error")
                handleMainFrameFailure("页面证书校验失败，请切换线路后重试")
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
        // 保留这个入口签名，旧调用点不需要感知 generation 的内部实现。
        inspectPageContent(
            view = view,
            pageUrl = pageUrl,
            generation = pageLoadGeneration,
            attempt = attempt
        )
    }

    private fun inspectPageContent(
        view: WebView,
        pageUrl: String,
        generation: Long,
        attempt: Int = 0,
        finalCheck: Boolean = false,
        fromHealthCheck: Boolean = false
    ) {
        if (isFinishing ||
            isDestroyed ||
            generation != pageLoadGeneration ||
            mainFrameFailed ||
            view !== wb ||
            pageUrl.startsWith("about:")
        ) {
            return
        }

        view.evaluateJavascript(
            """
            (function() {
                try {
                    var bodyText = (document.body && document.body.innerText) ? document.body.innerText : '';
                    bodyText = bodyText.substring(0, 2000).trim();
                    var contentElements = document.querySelectorAll(
                        'img,canvas,video,iframe,svg,button,input,select,textarea,a,' +
                        '[role="img"],[role="button"],[class*="loading"],[class*="empty"]'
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
                    var rootStyle = document.body ? window.getComputedStyle(document.body) : null;
                    var rootRect = document.body ? document.body.getBoundingClientRect() : null;
                    var hasLayout = !!document.body && !!rootRect &&
                        rootRect.width > 2 && rootRect.height > 2 &&
                        (!rootStyle || (rootStyle.display !== 'none' && rootStyle.visibility !== 'hidden'));
                    var hasContent = hasLayout &&
                        (bodyText.length > 0 ||
                         loadedImageCount > 0 ||
                         loadedMediaCount > 0);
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
            if (isFinishing ||
                isDestroyed ||
                generation != pageLoadGeneration ||
                mainFrameFailed ||
                view !== wb
            ) {
                return@evaluateJavascript
            }

            val raw = value.orEmpty()
            val parsed = runCatching { JSONObject(raw) }.getOrNull()
                ?: runCatching {
                    val decoded = JSONTokener(raw).nextValue()
                    if (decoded is JSONObject) {
                        decoded
                    } else {
                        JSONTokener(decoded.toString()).nextValue() as? JSONObject
                    }
                }.getOrNull()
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

            if (!hasContent &&
                !hitErrorKeyword &&
                !finalCheck &&
                !fromHealthCheck &&
                attempt < PAGE_INSPECT_MAX_ATTEMPTS
            ) {
                mainHandler.postDelayed(
                    {
                        inspectPageContent(
                            view = view,
                            pageUrl = pageUrl,
                            generation = generation,
                            attempt = attempt + 1
                        )
                    },
                    PAGE_INSPECT_INTERVAL_MS
                )
                return@evaluateJavascript
            }

            if (hitErrorKeyword || !hasContent) {
                if (fromHealthCheck && !hitErrorKeyword) {
                    consecutiveBlankPageChecks += 1
                    if (consecutiveBlankPageChecks < MAX_CONSECUTIVE_BLANK_CHECKS) {
                        schedulePageHealthCheck(
                            generation = generation,
                            delayMs = PAGE_BLANK_CONFIRM_DELAY_MS
                        )
                        return@evaluateJavascript
                    }
                }
                LogUtil.w(
                    "MainActivity",
                    "page considered failed: hitKeyword=$hitErrorKeyword hasContent=$hasContent " +
                        "reason=$blankReason url=$pageUrl finalCheck=$finalCheck " +
                        "fromHealthCheck=$fromHealthCheck"
                )
                handleMainFrameFailure(
                    if (hitErrorKeyword) {
                        "页面返回了错误内容，请切换线路后重试"
                    } else {
                        "页面长时间没有显示有效内容，请点击重新加载"
                    }
                )
                return@evaluateJavascript
            }

            bootResolved = true
            pageContentReady = true
            consecutiveBlankPageChecks = 0
            failedDomainUrls.remove(currentUrl)
            cancelPageTimeout()
            llLoading.visibility = View.GONE
            llError.visibility = View.GONE
            if (currentUrl.isNotBlank()) {
                ConfigCache.saveLastGoodUrl(this@MainActivity, currentUrl)
            }
            schedulePageHealthCheck(
                generation = generation,
                delayMs = PAGE_HEALTH_CHECK_INTERVAL_MS
            )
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
        cancelPageTimeout()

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
        setLoadingStatus("正在校验所选线路")

        if (prewarmed) {
            // 启动页已经完成校验和预连接，直接进入 WebView，避免重复等待。
            prewarmed = false
            currentIndex = index
            currentUrl = url
            loadUrlDirect(url)
            return
        }

        probeJob = uiScope.launch {
            try {
                val ok = repository.warmLandingUrl(url) { status ->
                    runOnUiThread {
                        if (loadToken == currentLoadToken && !isFinishing && !isDestroyed) {
                            setLoadingStatus(status)
                        }
                    }
                }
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
        llError.visibility = View.GONE
        setLoadingStatus("正在连接线路并加载页面")
        wb.stopLoading()
        // 不依赖 onPageStarted 才能启动保护。部分 WebView 渲染进程异常时
        // loadUrl 可能不再回调，这里先建立本页面的超时周期。
        beginPageLoad(url, showLoading = true)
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

    private fun handleMainFrameFailure(reason: String) {
        if (mainFrameFailed) return
        mainFrameFailed = true
        cancelPageTimeout()
        val wasBootResolved = bootResolved
        bootResolved = false
        if (currentUrl.isNotBlank()) {
            failedDomainUrls += currentUrl
        }
        if (!wasBootResolved) {
            switchToNextDomainOrFallback()
        } else {
            showErrorState(reason)
        }
    }

    private fun showErrorState(message: String = "加载失败，请检查网络链接") {
        cancelPageTimeout()
        llLoading.visibility = View.GONE
        llError.visibility = View.VISIBLE
        tvErrorMessage.text = message
    }

    private fun setLoadingStatus(status: String) {
        if (::tvLoadingStatus.isInitialized && status.isNotBlank()) {
            tvLoadingStatus.text = status
        }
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

        cancelPageTimeout()
        mainHandler.removeCallbacksAndMessages(null)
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
