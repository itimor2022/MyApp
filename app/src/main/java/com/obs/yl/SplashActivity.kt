package com.obs.yl

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.ConnectivityManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.RadioButton
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.gson.Gson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext

class SplashActivity : AppCompatActivity() {

    private lateinit var imvBg: ImageView
    private lateinit var tvStatus: TextView
    private lateinit var tvReload: TextView
    private lateinit var llError: LinearLayout

    private val repository by lazy { RemoteConfigRepository(applicationContext, App.httpClient) }
    private val gson by lazy { Gson() }

    private var splashJob: Job? = null
    private val uiScope = CoroutineScope(Dispatchers.Main)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        setContentView(R.layout.activity_splash)
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
            )

        imvBg = findViewById(R.id.imv_bg)
        tvStatus = findViewById(R.id.tv)
        tvReload = findViewById(R.id.tv_reload)
        llError = findViewById(R.id.ll_error)

        imvBg.visibility = View.VISIBLE
        tvStatus.visibility = View.VISIBLE
        llError.visibility = View.GONE
        tvStatus.text = "正在加载线路，请稍等"

        tvReload.setOnClickListener {
            loadData()
        }

        val cachedDomains = ConfigCache.read(this)
            ?.takeIf { ConfigCache.isFresh(it, CACHE_MAX_AGE_SECONDS) }
            ?.data?.domains.orEmpty()
            .filterNot { RemoteConfigRepository.isFallbackDomain(it.url) }
        if (!isNetworkConnected() && cachedDomains.isEmpty()) {
            llError.visibility = View.VISIBLE
            tvStatus.text = "线路加载失败，请检查网络后重试"
            return
        }

        loadData()
    }

    private fun loadData() {
        splashJob?.cancel()
        splashJob = uiScope.launch {
            llError.visibility = View.GONE
            tvReload.isEnabled = false
            tvStatus.text = "正在加载线路，请稍等"

            // 配置源会依次尝试 OSS、DNS、备用索引等地址。增加一个总上限，
            // 避免极端网络环境下个别底层请求不结束，启动页长期停在同一状态。
            val result = withTimeoutOrNull(CONFIG_LOAD_TIMEOUT_MS) {
                withContext(Dispatchers.IO) {
                    repository.fetchAvailableConfig { status ->
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) {
                                tvStatus.text = status
                            }
                        }
                    }
                }
            } ?: RemoteConfigResult.Error("线路解析超时，请检查网络后重试")

            tvReload.isEnabled = true

            when (result) {
                is RemoteConfigResult.Success -> {
                    // 每次启动都展示线路选择。即使当前全部探测超时，也保留已下发
                    // 的线路供用户选择，避免只剩一个兜底地址后直接进入错误页。
                    showRoutePickerDialog(result)
                }

                is RemoteConfigResult.Error -> {
                    llError.visibility = View.VISIBLE
                    tvStatus.text = result.message
                }
            }
        }
    }

    private fun getLatencyColor(latencyMs: Long): Int {
        return when {
            latencyMs == -2L -> Color.parseColor("#FF888888")
            latencyMs < 0L -> Color.parseColor("#FFB54444")
            latencyMs < 100L -> Color.parseColor("#FF2E7D32")
            latencyMs <= 500L -> Color.parseColor("#FF666666")
            else -> Color.parseColor("#FFD32F2F")
        }
    }

    private fun showRoutePickerDialog(result: RemoteConfigResult.Success) {
        val domains = result.launchPlan.domains
        if (domains.isEmpty()) {
            val cachedDomains = ConfigCache.read(this)
                ?.takeIf { ConfigCache.isFresh(it, CACHE_MAX_AGE_SECONDS) }
                ?.data?.domains.orEmpty()
                .filterNot { RemoteConfigRepository.isFallbackDomain(it.url) }
            if (cachedDomains.isNotEmpty()) {
                showRoutePickerDialog(
                    result.copy(
                        source = "CACHE",
                        launchPlan = LaunchPlan(
                            domains = cachedDomains,
                            selectedIndex = 0,
                            selectedUrl = cachedDomains[0].url
                        )
                    )
                )
                return
            }
            gotoMain(
                selectedUrl = result.launchPlan.selectedUrl,
                selectedIndex = result.launchPlan.selectedIndex,
                domainsJson = gson.toJson(domains),
                source = result.source,
                prewarmed = false
            )
            return
        }

        var recommended = result.launchPlan.selectedIndex.coerceIn(0, domains.lastIndex)
        val routeNames = Array(domains.size) { i ->
            when {
                domains.size == 1 && RemoteConfigRepository.isFallbackDomain(domains[i].url) ->
                    "备用线路"
                i == recommended -> "线路${i + 1}  ★"
                else -> "线路${i + 1}"
            }
        }
        val latencyTexts = Array(domains.size) { "检测中..." }
        val latencyValues = LongArray(domains.size) { -2L }
        val probeResults = arrayOfNulls<RouteProbeResult>(domains.size)
        val selected = intArrayOf(recommended.coerceIn(0, domains.lastIndex))

        val inflater = LayoutInflater.from(this)
        val adapter = object : ArrayAdapter<String>(this, 0, routeNames.toList()) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val view = convertView ?: inflater.inflate(R.layout.item_route, parent, false)
                val isChecked = (position == selected[0])

                view.isSelected = isChecked
                view.findViewById<RadioButton>(R.id.rb).isChecked = isChecked

                view.findViewById<TextView>(R.id.tv_route).apply {
                    text = routeNames[position]
                    setTextColor(if (isChecked) Color.parseColor("#FF000000") else Color.parseColor("#FF333333"))
                }

                view.findViewById<TextView>(R.id.tv_latency).apply {
                    text = latencyTexts[position]
                    setTextColor(
                        if (probeResults[position] == null) {
                            getLatencyColor(latencyValues[position])
                        } else {
                            probeColor(probeResults[position]!!)
                        }
                    )
                }
                return view
            }
        }

        val dialogView = inflater.inflate(R.layout.dialog_route_picker, null, false)
        dialogView.findViewById<TextView>(R.id.tv_network_state).text =
            "当前网络：${NetworkProfile.describe(applicationContext)}"
        val listView = dialogView.findViewById<ListView>(R.id.lv_routes).apply {
            this.adapter = adapter
            setOnItemClickListener { _, _, position, _ ->
                selected[0] = position
                adapter.notifyDataSetChanged()
            }
        }
        applyRouteListHeight(listView, domains.size)
        dialogView.findViewById<TextView>(R.id.tv_route_hint).text =
            if (domains.size == 1 && RemoteConfigRepository.isFallbackDomain(domains[0].url)) {
                "当前只获取到备用线路，可直接尝试进入"
            } else {
                "正在检测当前网络到各条线路的连通性"
            }

        val dialog = AlertDialog.Builder(this)
            .setView(dialogView)
            .setCancelable(false)
            .create()

        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.setCanceledOnTouchOutside(false)

        dialogView.findViewById<TextView>(R.id.tv_confirm).setOnClickListener {
            val selectedUrl = domains[selected[0]].url
            val selectedIndex = selected[0]
            val hint = dialogView.findViewById<TextView>(R.id.tv_route_hint)
            val confirmButton = dialogView.findViewById<TextView>(R.id.tv_confirm)
            val recommendedButton = dialogView.findViewById<TextView>(R.id.tv_cancel)
            hint.text = "正在预热线路 ${selectedIndex + 1}，马上为你打开页面"
            confirmButton.isEnabled = false
            recommendedButton.isEnabled = false

            // 在选路弹窗仍然可见时完成一次轻量预热，再创建主页面。
            // 预热失败也继续进入主页面，由主页面的线路校验负责切换。
            uiScope.launch {
                var warmed = false
                try {
                    warmed = withContext(Dispatchers.IO) {
                        repository.warmLandingUrl(selectedUrl) { status ->
                            runOnUiThread {
                                if (!isFinishing && !isDestroyed) hint.text = status
                            }
                        }
                    }
                } catch (_: Throwable) {
                    warmed = false
                }
                if (isFinishing || isDestroyed) return@launch
                dialog.dismiss()
                gotoMain(
                    selectedUrl = selectedUrl,
                    selectedIndex = selectedIndex,
                    domainsJson = gson.toJson(domains),
                    source = result.source,
                    prewarmed = warmed
                )
            }
        }

        dialogView.findViewById<TextView>(R.id.tv_cancel).setOnClickListener {
            gotoMain(
                selectedUrl = domains[recommended].url,
                selectedIndex = recommended,
                domainsJson = gson.toJson(domains),
                source = result.source,
                prewarmed = false
            )
            dialog.dismiss()
        }

        dialog.show()

        // 优先使用配置阶段已经得到的探测结果，避免启动时对同一批线路重复探测。
        // 如果旧调用没有附带结果，则在这里补一次当前网络下的确认真实探测。
        uiScope.launch {
            val hint = dialogView.findViewById<TextView>(R.id.tv_route_hint)
            val existingResults = result.launchPlan.probeResults
            val results = if (domains.all { existingResults.containsKey(it.url) }) {
                domains.map { existingResults.getValue(it.url) }
            } else {
                domains.map { item ->
                    withContext(Dispatchers.IO) { RouteProbe.probe(item.url) }
                }
            }
            recommended = applyProbeResults(
                results = results,
                probeResults = probeResults,
                latencyValues = latencyValues,
                latencyTexts = latencyTexts,
                routeNames = routeNames,
                selected = selected,
                recommended = recommended,
                domains = domains,
                adapter = adapter,
                hint = hint
            )
            Log.w(
                "ROUTE_PROBE",
                "picker network=${NetworkProfile.describe(applicationContext)} " +
                    "results=${results.mapIndexed { index, item -> "${index + 1}:${item.toLogText()}" }}"
            )
        }
    }

    private fun probeColor(result: RouteProbeResult): Int {
        return when {
            result.isSuccess && result.elapsedMs < 100L -> Color.parseColor("#FF2E7D32")
            result.isSuccess && result.elapsedMs <= 500L -> Color.parseColor("#FF666666")
            result.isSuccess -> Color.parseColor("#FFD32F2F")
            else -> Color.parseColor("#FFB54444")
        }
    }

    private fun applyProbeResults(
        results: List<RouteProbeResult>,
        probeResults: Array<RouteProbeResult?>,
        latencyValues: LongArray,
        latencyTexts: Array<String>,
        routeNames: Array<String>,
        selected: IntArray,
        recommended: Int,
        domains: List<DomainItem>,
        adapter: ArrayAdapter<String>,
        hint: TextView
    ): Int {
        results.forEachIndexed { index, probeResult ->
            probeResults[index] = probeResult
            latencyValues[index] = probeResult.elapsedMs
            latencyTexts[index] = probeResult.displayText()
        }

        val fastestIndex = results
            .mapIndexedNotNull { index, item ->
                if (item.isSuccess) index to item.elapsedMs else null
            }
            .minByOrNull { it.second }
            ?.first
        val recommendedIndex = fastestIndex ?: recommended.coerceIn(0, domains.lastIndex)
        selected[0] = recommendedIndex
        if (domains.size == 1 && RemoteConfigRepository.isFallbackDomain(domains[0].url)) {
            routeNames[0] = "备用线路"
        } else {
            routeNames.indices.forEach { index ->
                routeNames[index] = if (fastestIndex != null && index == recommendedIndex) {
                    "线路${index + 1}  ★"
                } else {
                    "线路${index + 1}"
                }
            }
        }
        hint.text = when {
            domains.size == 1 && RemoteConfigRepository.isFallbackDomain(domains[0].url) ->
                "当前只获取到备用线路，可直接尝试进入"

            fastestIndex == null ->
                "当前网络未探测到可用线路，可以手动切换后再试"

            else ->
                "已按当前网络测速推荐线路${recommendedIndex + 1}，你也可以手动切换"
        }
        adapter.notifyDataSetChanged()
        return recommendedIndex
    }

    private fun applyRouteListHeight(listView: ListView, routeCount: Int) {
        val perItemHeight = dpToPx(64f)
        val desiredHeight = (routeCount * perItemHeight) + dpToPx(4f)
        val maxHeight = (resources.displayMetrics.heightPixels * 0.48f).toInt()
        val finalHeight = desiredHeight.coerceAtMost(maxHeight)

        listView.layoutParams = listView.layoutParams.apply {
            height = finalHeight
        }
    }

    private fun dpToPx(dp: Float): Int {
        return (dp * resources.displayMetrics.density).toInt()
    }

    private fun gotoMain(
        selectedUrl: String,
        selectedIndex: Int,
        domainsJson: String,
        source: String,
        prewarmed: Boolean
    ) {
        if (selectedUrl.isBlank()) {
            llError.visibility = View.VISIBLE
            tvStatus.text = "当前线路不可用，请稍后重试"
            return
        }

        startActivity(
            Intent(this, MainActivity::class.java)
                .putExtra("url", selectedUrl)
                .putExtra("selected_index", selectedIndex)
                .putExtra("domains_json", domainsJson)
                .putExtra("config_source", source)
                .putExtra("prewarmed", prewarmed)
        )
        finish()
    }

    private fun isNetworkConnected(): Boolean {
        val connectivityManager = getSystemService(Context.CONNECTIVITY_SERVICE)
        if (connectivityManager is ConnectivityManager) {
            val network = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                connectivityManager.activeNetwork
            } else {
                null
            }
            if (network != null) {
                val capabilities = connectivityManager.getNetworkCapabilities(network)
                return capabilities?.hasCapability(
                    android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET
                ) == true &&
                    capabilities.hasCapability(
                        android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED
                    )
            }
            @Suppress("DEPRECATION")
            val networkInfo = connectivityManager.activeNetworkInfo
            return networkInfo?.isConnected == true
        }
        return false
    }

    override fun onDestroy() {
        splashJob?.cancel()
        uiScope.cancel()
        super.onDestroy()
    }

    private companion object {
        const val CONFIG_LOAD_TIMEOUT_MS = 35_000L
        const val CACHE_MAX_AGE_SECONDS = 900L
    }
}
