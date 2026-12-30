package com.obs.yl

import android.content.Context
import android.util.Log
import com.google.gson.Gson
import com.google.gson.JsonArray
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

class RemoteConfigRepository(
    context: Context,
    client: OkHttpClient = defaultHttpClient(),
    private val gson: Gson = Gson()
) {

    private val appContext = context.applicationContext

    private val fetchClient: OkHttpClient = client.newBuilder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(3, TimeUnit.SECONDS)
        .writeTimeout(3, TimeUnit.SECONDS)
        // 配置列表必须每次向服务端确认最新内容，不能由 OkHttp 的响应缓存返回旧值。
        .cache(null)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .build()

    private val probeClient: OkHttpClient = client.newBuilder()
        .connectTimeout(1, TimeUnit.SECONDS)
        .readTimeout(2, TimeUnit.SECONDS)
        .writeTimeout(2, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .retryOnConnectionFailure(false)
        .build()

    companion object {
        private const val TAG = "DNS_FLOW"

        private const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/123.0 Mobile Safari/537.36"

        /** 本地缓存只在短时间内作为所有在线配置源失败后的应急回退。 */
        private const val CACHE_MAX_AGE_SECONDS = 900L

        private val DNS_TXT_DOMAINS = listOf(
            "cfg.18812.shop",
        )

        /** 备用 DNS 域名（主 OSS + 主 DNS 全部失败时使用，硬编码本地） */
        private val FALLBACK_DNS_DOMAINS = listOf(
            "cfg.8211x.shop",
            "cfg.891991.top",
        )

        /** 备用 OSS 明文 txt（主 OSS + 主 DNS 全部失败时使用，硬编码本地） */
        private val FALLBACK_OSS_URLS = listOf(
            "https://d3a7lygnh9yxfj.cloudfront.net/hot/duo.txt",
        )

        /**
         * OSS TXT 域名列表（补充/兜底域名源）。
         * 文件内容为纯文本域名列表，每行一条：
         *   线路1
         *   线路2
         * 要求每行以 http:// 或 https:// 开头，否则会被 parsePlainDomainsFromTxt 过滤。
         */
        private val OSS_TXT_URLS = listOf (
            "https://hot.wlieiv.com/hot/hot.txt",
            "https://d2pvzx7xdvbqsq.cloudfront.net/hot/duo.txt",
            "https://dann54zb7yar1.cloudfront.net/hot/duo.txt",
        )

        /**
         * 兜底域名。
         * DNS TXT 解析失败 / 远程配置不可用 / 备用探测全部失败时使用。
         * 要求：
         *  - HTTPS、长期可用、与现网业务兼容（页面加载后能正常使用）
         *  - 不依赖 Cookie/登录态
         *  - 返回 HTML（非空文档）
         * 建议替换为真实兜底域名。
         */
        private const val FALLBACK_DOMAIN = "https://147.92.47.176/"

        /** 公开暴露的兜底域名 host，便于外部模块做循环探测防护 */
        val FALLBACK_DOMAIN_HOST: String =
            runCatching { java.net.URI(FALLBACK_DOMAIN).host }.getOrDefault("")

        /** 判断给定 url 是否是兜底域名（按 host 比较，忽略协议/路径/大小写） */
        fun isFallbackDomain(url: String): Boolean {
            if (url.isBlank() || FALLBACK_DOMAIN_HOST.isBlank()) return false
            val host = runCatching { java.net.URI(url).host }.getOrNull() ?: return false
            return host.equals(FALLBACK_DOMAIN_HOST, ignoreCase = true)
        }

        private fun defaultHttpClient(): OkHttpClient {
            return OkHttpClient.Builder()
                .connectTimeout(4, TimeUnit.SECONDS)
                .readTimeout(4, TimeUnit.SECONDS)
                .writeTimeout(4, TimeUnit.SECONDS)
                .followRedirects(false)
                .followSslRedirects(false)
                .retryOnConnectionFailure(false)
                .build()
        }

        /**
         * 生成兜底 LaunchPlan：当 DNS / 远程配置 / 全部域名探测都失败时使用。
         * 这样下游永远能拿到一个可访问的 url，避免在错误页面上反复重试。
         */
        internal fun fallbackLaunchPlan(reason: String): LaunchPlan {
            Log.e(TAG, "fallbackLaunchPlan reason=$reason domain=$FALLBACK_DOMAIN")
            val item = DomainItem(url = FALLBACK_DOMAIN, weight = Int.MAX_VALUE)
            return LaunchPlan(
                domains = listOf(item),
                selectedIndex = 0,
                selectedUrl = FALLBACK_DOMAIN
            )
        }

        /**
         * 构造兜底场景下使用的合成 RemoteConfig（用于 Success 包装）。
         */
        internal fun fallbackRemoteConfig(): RemoteConfig {
            return RemoteConfig(
                version = 0,
                timestamp = System.currentTimeMillis() / 1000,
                expireAt = 0L,
                data = RemoteConfigData(
                    domains = listOf(DomainItem(url = FALLBACK_DOMAIN, weight = Int.MAX_VALUE))
                )
            )
        }
    }

    suspend fun fetchAvailableConfig(
        onStatus: (String) -> Unit = {}
    ): RemoteConfigResult = withContext(Dispatchers.IO) {
        // ══════════════════════════════════════════════════════
        // 全链路拉取：一次只采用一个配置源的完整线路列表
        //   1) DNS TXT 优先；
        //   2) DNS 不可用时，按顺序使用第一个可访问的 OSS；
        //   3) 所有源都不可用时，再使用缓存、备用索引或兜底地址。
        // 不能把 OSS 和 DNS 的域名求并集，否则两套列表不一致时会多出线路。
        // ══════════════════════════════════════════════════════
        val sources = mutableListOf<SourceConfig>()
        var ossResolved = false

        // 并行拉取所有 OSS，按列表顺序记录成功结果，供 DNS 不可用时回退。
        onStatus("正在获取 OSS 线路配置")
        val ossResults: List<Pair<String, RemoteConfig?>> = coroutineScope {
            OSS_TXT_URLS.map { url ->
                async {
                    val config = runCatching { fetchConfigFromOssTxt(url) }.getOrNull()
                    url to config
                }
            }.awaitAll()
        }
        // 取第一个可访问的 OSS，先保留为备用。
        for ((url, config) in ossResults) {
            if (config != null) {
                log("add source OSS_TXT url=$url domains=${config.data.domains.size}")
                sources += SourceConfig("OSS_TXT", config)
                ossResolved = true
                break
            } else {
                log("OSS unreachable url=$url, try next OSS")
            }
        }

        // DNS 是主配置源，列表完整且不会与 OSS 镜像求并集。
        onStatus("正在解析 DNS 线路配置")
        if (!ossResolved) {
            log("OSS all unreachable, use DNS TXT")
        }
        if (ossResolved) {
            sources.clear()
        }
        for (domain in DNS_TXT_DOMAINS) {
            val config = runCatching { fetchConfigFromDns(domain) }.getOrNull()
            if (config != null) {
                log("use primary DNS_TXT domain=$domain domains=${config.data.domains.size}")
                sources.clear()
                sources += SourceConfig("DNS_TXT", config)
                break
            } else {
                log("DNS_TXT unavailable domain=$domain")
            }
        }
        if (sources.isEmpty() && ossResolved) {
            for ((url, config) in ossResults) {
                if (config != null) {
                    log("DNS unavailable, use OSS_TXT url=$url domains=${config.data.domains.size}")
                    sources += SourceConfig("OSS_TXT", config)
                    break
                }
            }
        }

        // 兜底：DNS + OSS 全部解析失败 → 先尝试备用索引，再走最终兜底
        if (sources.isEmpty()) {
            onStatus("正在尝试备用线路配置")
            log("fetchAvailableConfig: 主 OSS + 主 DNS 全部失败，尝试备用索引")

            // 最近一次在线配置获取成功并保存的完整线路，优先于较旧的备用索引，
            // 避免刚更换的域名的场景下又退回旧域名。
            val cachedConfig = ConfigCache.read(appContext)
            if (isCacheUsable(cachedConfig)) {
                val usableCache = cachedConfig!!
                val cachedDomains = normalizeDomains(usableCache.data.domains)
                    .filterNot { isFallbackDomain(it.url) }
                if (cachedDomains.isNotEmpty()) {
                    log("fetchAvailableConfig: 使用近期成功的缓存线路 count=${cachedDomains.size}")
                    return@withContext RemoteConfigResult.Success(
                        config = usableCache,
                        source = "CACHE",
                        launchPlan = LaunchPlan(
                            domains = cachedDomains,
                            selectedIndex = 0,
                            selectedUrl = cachedDomains[0].url
                        )
                    )
                }
            }
            ConfigCache.clearConfig(appContext)

            val fallbackResult = tryFallbackIndex()
            if (fallbackResult != null) {
                log("fetchAvailableConfig: 备用索引成功 source=${fallbackResult.source}")
                return@withContext fallbackResult
            }
            ConfigCache.clearConfig(appContext)

            log("fetchAvailableConfig: 备用索引也失败，使用兜底域名")
            return@withContext RemoteConfigResult.Success(
                config = fallbackRemoteConfig(),
                source = "FALLBACK",
                launchPlan = fallbackLaunchPlan("dns_all_failed")
            )
        }

        val triedDomainUrls = linkedSetOf<String>()

        for ((index, source) in sources.withIndex()) {
            onStatus("已获取线路列表，正在检测线路可用性")
            log("try source=${source.source}, index=$index")

            val primaryPlan = buildLaunchPlan(
                domains = source.config.data.domains,
                preferredUrl = "",
                excludedUrls = triedDomainUrls,
                allowUnavailableSelection = true
            )

            if (primaryPlan != null) {
                val selectedDomains = normalizeDomains(primaryPlan.domains)

                val finalSelectedIndex =
                    selectedDomains.indexOfFirst {
                        canonicalDomainKey(it.url) == canonicalDomainKey(primaryPlan.selectedUrl)
                    }
                val finalSelectedUrl =
                    selectedDomains.getOrNull(finalSelectedIndex)?.url ?: primaryPlan.selectedUrl
                val cachedConfig = source.config.copy(
                    timestamp = System.currentTimeMillis() / 1000,
                    data = source.config.data.copy(domains = selectedDomains)
                )
                // 使用本次选定的单一配置源覆盖缓存，避免下次弱网时又读回旧线路。
                ConfigCache.save(appContext, cachedConfig, gson.toJson(cachedConfig))

                return@withContext RemoteConfigResult.Success(
                    config = source.config,
                    source = source.source,
                    launchPlan = LaunchPlan(
                        domains = selectedDomains,
                        selectedIndex = finalSelectedIndex.coerceAtLeast(0),
                        selectedUrl = finalSelectedUrl
                    )
                )
            }

            // ✅ OSS 拿到了但业务域名全失败 → 不再尝试 DNS，直接走兜底
            if (source.source == "OSS_TXT") {
                log("OSS got config but all business domains probe failed, use fallback")
                ConfigCache.clearConfig(appContext)
                return@withContext RemoteConfigResult.Success(
                    config = fallbackRemoteConfig(),
                    source = "FALLBACK",
                    launchPlan = fallbackLaunchPlan("oss_probe_all_failed")
                )
            }

            triedDomainUrls += normalizeDomains(source.config.data.domains).map { it.url }
        }

        // ✅ 兜底：所有 source 的域名探测都失败 → 走兜底域名
        log("fetchAvailableConfig: 所有域名探测失败，使用兜底域名")
        ConfigCache.clearConfig(appContext)
        RemoteConfigResult.Success(
            config = fallbackRemoteConfig(),
            source = "FALLBACK",
            launchPlan = fallbackLaunchPlan("all_probes_failed")
        )
    }


    suspend fun fetchRuntimeFallbackPlan(excludedUrls: Set<String>): LaunchPlan? =
        withContext(Dispatchers.IO) {
            val fallbackSources = mutableListOf<SourceConfig>()
            var ossResolved = false

            // 先读取 OSS 备用列表。
            val ossResults: List<Pair<String, RemoteConfig?>> = coroutineScope {
                OSS_TXT_URLS.map { url ->
                    async {
                        val config = runCatching { fetchConfigFromOssTxt(url) }.getOrNull()
                        url to config
                    }
                }.awaitAll()
            }
            for ((url, config) in ossResults) {
                if (config != null) {
                    fallbackSources += SourceConfig("OSS_TXT", config)
                    ossResolved = true
                    break
                } else {
                    log("OSS unreachable url=$url, try next OSS")
                }
            }

            // DNS 为主配置源；只有 DNS 不可用时才保留 OSS 备用。
            var dnsResolved = false
            for (domain in DNS_TXT_DOMAINS) {
                val config = runCatching { fetchConfigFromDns(domain) }.getOrNull()
                if (config != null) {
                    fallbackSources.clear()
                    fallbackSources += SourceConfig("DNS_TXT", config)
                    dnsResolved = true
                    break
                }
            }
            if (!dnsResolved && !ossResolved) {
                fallbackSources.clear()
            }

            // 运行时刷新同样只使用一个来源，不能把 OSS 和 DNS 求并集。
            val allDomains = fallbackSources.firstOrNull()?.config?.data?.domains.orEmpty()

            val plan = buildLaunchPlan(
                domains = allDomains,
                preferredUrl = "",
                excludedUrls = excludedUrls,
                allowUnavailableSelection = true
            )

            // ✅ 兜底：远程备用计划仍失败 → 返回兜底域名 LaunchPlan
            if (plan == null) {
                log("fetchRuntimeFallbackPlan: 备用探测全部失败，使用兜底域名")
                return@withContext fallbackLaunchPlan("runtime_fallback_failed")
            }
            plan
        }

    suspend fun probeLandingUrl(url: String): Boolean = withContext(Dispatchers.IO) {
        checkLandingUrl(url)
    }

    /**
     * 进入页面前做一次轻量预热：校验落地页并请求首屏图标，
     * 提前建立到目标主机的连接。图标失败不阻断正式进入。
     * 预热只访问用户选中的线路，不会同时预热其他候选项。
     */
    suspend fun warmLandingUrl(
        url: String,
        onStatus: (String) -> Unit = {}
    ): Boolean = withContext(Dispatchers.IO) {
        onStatus("正在校验所选线路")
        val landingAvailable = checkLandingUrl(url)
        if (!landingAvailable) return@withContext false

        onStatus("正在预热页面资源")
        val warmUrl = url.trimEnd('/') + "/static/icons/icon_star.png"
        val warmed = runCatching {
            val request = Request.Builder()
                .url(warmUrl)
                .get()
                .header("User-Agent", USER_AGENT)
                .header("Cache-Control", "no-cache")
                .build()
            probeClient.newCall(request).execute().use { response ->
                if (response.isSuccessful) {
                    response.body?.bytes()
                    true
                } else {
                    false
                }
            }
        }.getOrDefault(false)
        log("warmLandingUrl: url=$url warmed=$warmed")
        true
    }

    private fun fetchConfigFromUrl(url: String): RemoteConfig? {
        return runCatching {
            val request = Request.Builder()
                .url(url)
                .get()
                .header("User-Agent", USER_AGENT)
                .build()

            fetchClient.newCall(request).execute().use { response ->
                if (response.code != 200) return null
                val body = response.body?.string().orEmpty().trim()
                if (body.isBlank()) return null
                parseEncryptedEnvelope(body)
            }
        }.getOrNull()
    }

    /**
     * 从 OSS TXT URL 拉取纯文本域名列表（如 https://xxx/pkgs/oss.txt）。
     * 文件格式为每行一个域名（或以 , \n | ; 等分隔），复用 parsePlainDomainsFromTxt 解析。
     * 仅返回每行以 http(s):// 开头的条目，自动去重并按出现顺序赋递减权重。
     * 解析到至少 1 个域名时返回 RemoteConfig，否则返回 null。
     */
    private fun fetchConfigFromOssTxt(url: String): RemoteConfig? {
        return runCatching {
            val requestUrl = if (url.contains("?")) {
                "$url&ts=${System.currentTimeMillis()}"
            } else {
                "$url?ts=${System.currentTimeMillis()}"
            }
            val request = Request.Builder()
                .url(requestUrl)
                .get()
                .header("User-Agent", USER_AGENT)
                .header("Cache-Control", "no-cache, no-store, max-age=0")
                .header("Pragma", "no-cache")
                .build()

            fetchClient.newCall(request).execute().use { response ->
                if (response.code != 200) {
                    log("fetchConfigFromOssTxt: url=$url code=${response.code}")
                    return null
                }
                val body = response.body?.string().orEmpty().trim()
                if (body.isBlank()) {
                    log("fetchConfigFromOssTxt: url=$url body为空")
                    return null
                }
                val plainDomains = parsePlainDomainsFromTxt(body)
                if (plainDomains.isEmpty()) {
                    log("fetchConfigFromOssTxt: url=$url 解析后无可用域名 body=${body.take(200)}")
                    return null
                }
                RemoteConfig(
                    version = 1,
                    timestamp = System.currentTimeMillis() / 1000,
                    expireAt = 0L,
                    data = RemoteConfigData(
                        domains = normalizeDomains(plainDomains)
                    )
                )
            }
        }.getOrNull()
    }

    private suspend fun fetchConfigFromDns(domain: String): RemoteConfig? {
        val txtList = DnsTxtResolver.resolve(domain)
        if (txtList.isEmpty()) return null

        for (rawTxt in txtList) {
            if (rawTxt.isBlank()) continue

            // ✅ 修复：先尝试解包 JSON 数组格式 [{...}]，再按原逻辑处理
            val unwrappedList = tryUnwrapJsonArray(rawTxt)
            val targets = if (unwrappedList.isNotEmpty()) unwrappedList else listOf(rawTxt)

            for (target in targets) {
                val candidates = expandDnsTxtCandidates(target)
                for (txt in candidates) {
                    if (txt.isBlank()) continue

                    parseEncryptedEnvelope(txt)?.let { return it }

                    parseDnsPayload(txt)?.let { payload ->
                        if (payload.backupConfigUrl.isNotBlank()) {
                            fetchConfigFromUrl(payload.backupConfigUrl)?.let { return it }
                        }

                        if (payload.domains.isNotEmpty()) {
                            val config = RemoteConfig(
                                version = 1,
                                timestamp = System.currentTimeMillis() / 1000,
                                expireAt = payload.expireAt,
                                data = RemoteConfigData(
                                    domains = normalizeDomains(payload.domains)
                                )
                            )
                            if (!isExpired(config)) return config
                        }
                    }

                    val plainDomains = parsePlainDomainsFromTxt(txt)
                    if (plainDomains.isNotEmpty()) {
                        return RemoteConfig(
                            version = 1,
                            timestamp = System.currentTimeMillis() / 1000,
                            expireAt = 0L,
                            data = RemoteConfigData(
                                domains = normalizeDomains(plainDomains)
                            )
                        )
                    }
                }
            }
        }
        return null
    }

    // ✅ 新增：解包 JSON 数组，支持 [{...}] 和 ["..."] 两种格式
    private fun tryUnwrapJsonArray(raw: String): List<String> {
        val trimmed = raw.trim()
        if (!trimmed.startsWith("[")) return emptyList()

        // 情况一：字符串数组 ["item1", "item2"]
        runCatching {
            val arr = gson.fromJson(trimmed, Array<String>::class.java)
            if (!arr.isNullOrEmpty()) return arr.filter { it.isNotBlank() }
        }

        // 情况二：对象数组 [{...}, {...}]
        runCatching {
            val arr = gson.fromJson(trimmed, JsonArray::class.java)
            if (arr != null && arr.size() > 0) {
                return arr.map { it.toString() }.filter { it.isNotBlank() }
            }
        }

        return emptyList()
    }

    private fun expandDnsTxtCandidates(raw: String): List<String> {
        val result = linkedSetOf<String>()

        fun addCandidate(value: String?) {
            val v = value.orEmpty().trim()
            if (v.isNotBlank()) result += v
        }

        val rawTrim = raw.trim()
        addCandidate(rawTrim)

        val stripOuterQuotes = stripOuterQuotes(rawTrim)
        addCandidate(stripOuterQuotes)

        val unescaped1 = unescapeDnsText(stripOuterQuotes)
        addCandidate(unescaped1)

        val unescaped2 = unescapeDnsText(unescaped1)
        addCandidate(unescaped2)

        val jsonDecoded = runCatching {
            gson.fromJson(rawTrim, String::class.java)
        }.getOrNull()
        addCandidate(jsonDecoded)

        val jsonDecoded2 = runCatching {
            gson.fromJson(stripOuterQuotes, String::class.java)
        }.getOrNull()
        addCandidate(jsonDecoded2)

        return result.toList()
    }

    private fun stripOuterQuotes(input: String): String {
        var text = input.trim()
        if (text.length >= 2) {
            if ((text.startsWith("\"") && text.endsWith("\"")) ||
                (text.startsWith("'") && text.endsWith("'"))
            ) {
                text = text.substring(1, text.length - 1).trim()
            }
        }
        return text
    }

    private fun unescapeDnsText(input: String): String {
        return input
            .replace("\\\"", "\"")
            .replace("\\\\", "\\")
            .replace("\\n", "\n")
            .replace("\\r", "")
            .trim()
    }

    private fun parseEncryptedEnvelope(raw: String): RemoteConfig? {
        val envelope = runCatching {
            gson.fromJson(raw, EncryptedEnvelope::class.java)
        }.getOrNull() ?: run {
            log("parseEncryptedEnvelope: JSON解析失败")
            return null
        }

        if (envelope.iv.isBlank() || envelope.data.isBlank() || envelope.sign.isBlank()) {
            log("parseEncryptedEnvelope: envelope字段为空 iv=${envelope.iv.length} data=${envelope.data.length} sign=${envelope.sign.length}")
            return null
        }

        val verified = runCatching {
            CryptoManager.verifyHmac(envelope.data, envelope.ts, envelope.sign)
        }.getOrDefault(false)
        if (!verified) {
            log("parseEncryptedEnvelope: HMAC验证失败")
            return null
        }

        val plainText = runCatching {
            CryptoManager.decryptAesCbc(envelope.iv, envelope.data)
        }.getOrNull() ?: run {
            log("parseEncryptedEnvelope: AES解密失败")
            return null
        }
        log("parseEncryptedEnvelope: 解密明文=${plainText.take(200)}")

        val config = runCatching {
            gson.fromJson(plainText, RemoteConfig::class.java)
        }.getOrNull() ?: run {
            log("parseEncryptedEnvelope: config JSON解析失败")
            return null
        }

        val normalized = config.copy(
            data = config.data.copy(domains = normalizeDomains(config.data.domains))
        )

        if (normalized.data.domains.isEmpty()) {
            log("parseEncryptedEnvelope: domains为空")
            return null
        }
        if (isExpired(normalized)) {
            log("parseEncryptedEnvelope: 配置已过期 expireAt=${normalized.expireAt}")
            return null
        }

        // ✅ 版本号校验已移除
        // val local = ConfigCache.read(appContext)
        // if (local != null && local.version > normalized.version) return null

        return normalized
    }

    private fun parseDnsPayload(raw: String): DnsTxtPayload? {
        val envelope = runCatching {
            gson.fromJson(raw, EncryptedEnvelope::class.java)
        }.getOrNull() ?: return null

        if (envelope.iv.isBlank() || envelope.data.isBlank() || envelope.sign.isBlank()) {
            return null
        }

        val verified = runCatching {
            CryptoManager.verifyHmac(envelope.data, envelope.ts, envelope.sign)
        }.getOrDefault(false)
        if (!verified) return null

        val plainText = runCatching {
            CryptoManager.decryptAesCbc(envelope.iv, envelope.data)
        }.getOrNull() ?: return null

        return runCatching {
            val payload = gson.fromJson(plainText, DnsTxtPayload::class.java)
            payload.copy(domains = normalizeDomains(payload.domains))
        }.getOrNull()
    }

    private fun parsePlainDomainsFromTxt(raw: String): List<DomainItem> {
        return raw
            .split(",", "\n", "|", ";")
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .filter { it.startsWith("http://") || it.startsWith("https://") }
            .distinct()
            .mapIndexed { index, url ->
                DomainItem(url = url, weight = 100 - index)
            }
    }

    private suspend fun buildLaunchPlan(
        domains: List<DomainItem>,
        preferredUrl: String,
        excludedUrls: Set<String> = emptySet(),
        allowUnavailableSelection: Boolean = false
    ): LaunchPlan? = coroutineScope {
        val ordered = prioritizeDomains(
            domains = normalizeDomains(domains),
            preferredUrl = preferredUrl,
            excludedUrls = excludedUrls
        )
        if (ordered.isEmpty()) return@coroutineScope null

        val probeResults = ordered.map { item ->
            async {
                val result = checkLandingUrl(item.url)
                log("probe url=${item.url} result=$result")  // ✅ 新增探测日志
                item.url to result
            }
        }.awaitAll().toMap()

        val selectedIndex = ordered.indexOfFirst { probeResults[it.url] == true }
        if (selectedIndex < 0) {
            log("buildLaunchPlan: 所有域名探测失败 domains=${ordered.map { it.url }}")
            if (!allowUnavailableSelection) return@coroutineScope null

            // 配置已经成功下发时，不能因为当前网络探测全部失败就把线路列表丢掉。
            // 保留完整列表，让用户仍能在启动选线页手动选择并尝试。
            return@coroutineScope LaunchPlan(
                domains = ordered,
                selectedIndex = 0,
                selectedUrl = ordered[0].url
            )
        }

        LaunchPlan(
            domains = ordered,
            selectedIndex = selectedIndex,
            selectedUrl = ordered[selectedIndex].url
        )
    }

    private fun checkLandingUrl(url: String): Boolean {
        return runCatching {
            val request = Request.Builder()
                .url(url)
                .get()
                .header("User-Agent", USER_AGENT)
                .header("Cache-Control", "no-cache")
                .build()

            probeClient.newCall(request).execute().use { response ->
                val code = response.code
                if (code != 200) {
                    log("checkLandingUrl: url=$url code=$code")
                    return false
                }

                val body = response.body?.string().orEmpty()
                if (body.isBlank()) {
                    log("checkLandingUrl: url=$url body为空")
                    return false
                }

                val text = body.lowercase()

                val hitErrorKeyword =
                    text.contains("404 not found") ||
                            text.contains(">404<") ||
                            text.contains("not found") ||
                            text.contains("403 forbidden") ||
                            text.contains("forbidden") ||
                            text.contains("502 bad gateway") ||
                            text.contains("503 service unavailable") ||
                            text.contains("系统维护") ||
                            text.contains("页面不存在") ||
                            text.contains("访问被拒绝") ||
                            text.contains("网站暂时无法访问")

                if (hitErrorKeyword) {
                    log("checkLandingUrl: url=$url 命中错误关键词")
                    return false
                }

                val passed = body.length > 200
                if (!passed) log("checkLandingUrl: url=$url body长度不足 length=${body.length}")
                passed
            }
        }.getOrDefault(false)
    }

    private fun normalizeDomains(domains: List<DomainItem>): List<DomainItem> {
        return domains.asSequence()
            .mapNotNull { item ->
                item.url.trim()
                    .takeIf { it.startsWith("http://") || it.startsWith("https://") }
                    ?.let { canonicalUrl(it) }
                    ?.let { canonical -> item.copy(url = canonical) }
            }
            .distinctBy { canonicalDomainKey(it.url) }
            .sortedByDescending { it.weight }
            .toList()
    }

    private fun prioritizeDomains(
        domains: List<DomainItem>,
        preferredUrl: String,
        excludedUrls: Set<String>
    ): List<DomainItem> {
        val filtered = domains.filter { it.url !in excludedUrls }
        if (filtered.isEmpty()) return emptyList()
        if (preferredUrl.isBlank()) return filtered

        val preferred = filtered.firstOrNull { it.url == preferredUrl } ?: return filtered

        return buildList {
            add(preferred)
            addAll(filtered.filterNot { it.url == preferredUrl })
        }
    }

    private fun mergeDomains(
        primary: List<DomainItem>,
        backup: List<DomainItem>,
        preferredUrl: String
    ): List<DomainItem> {
        val merged = (primary + backup)
            .asSequence()
            .mapNotNull { item ->
                item.url.trim()
                    .takeIf { it.startsWith("http://") || it.startsWith("https://") }
                    ?.let { canonicalUrl(it) }
                    ?.let { canonical -> item.copy(url = canonical) }
            }
            .distinctBy { canonicalDomainKey(it.url) }
            .toList()

        return prioritizeDomains(merged, preferredUrl, emptySet())
    }

    private fun canonicalUrl(url: String): String = url.trimEnd('/')

    private fun canonicalDomainKey(url: String): String {
        return runCatching {
            val parsed = java.net.URI(canonicalUrl(url))
            val scheme = parsed.scheme?.lowercase().orEmpty()
            val host = parsed.host?.lowercase().orEmpty()
            val port = if (parsed.port == -1) "" else ":${parsed.port}"
            val path = parsed.rawPath?.trimEnd('/').orEmpty()
            val query = parsed.rawQuery?.let { "?$it" }.orEmpty()
            "$scheme://$host$port$path$query"
        }.getOrDefault(canonicalUrl(url).lowercase())
    }

    private fun isExpired(config: RemoteConfig): Boolean {
        if (config.expireAt <= 0) return false
        val nowSeconds = System.currentTimeMillis() / 1000
        return nowSeconds > config.expireAt
    }

    private fun isCacheUsable(config: RemoteConfig?): Boolean {
        return config != null &&
            config.data.domains.isNotEmpty() &&
            ConfigCache.isFresh(config, CACHE_MAX_AGE_SECONDS)
    }

    private fun log(msg: String) {
        Log.e(TAG, msg)
    }

    private data class SourceConfig(
        val source: String,
        val config: RemoteConfig
    )
    /**
     * 备用兜底：主 OSS + 主 DNS 全部失败时，尝试 FALLBACK_OSS_URLS 和 FALLBACK_DNS_DOMAINS
     */
    private suspend fun tryFallbackIndex(): RemoteConfigResult.Success? {
        // 1. 先尝试备用 OSS
        for (url in FALLBACK_OSS_URLS) {
            val config = runCatching { fetchConfigFromOssTxt(url) }.getOrNull()
            if (config != null) {
                log("tryFallbackIndex: 备用OSS成功 url=$url")
                val plan = buildLaunchPlan(
                    domains = config.data.domains,
                    preferredUrl = "",
                    excludedUrls = emptySet(),
                    allowUnavailableSelection = true
                )
                if (plan != null) {
                    return RemoteConfigResult.Success(
                        config = config,
                        source = "FALLBACK_OSS",
                        launchPlan = plan
                    )
                }
                log("tryFallbackIndex: 备用OSS拿到配置但域名探测全失败 url=$url")
            } else {
                log("tryFallbackIndex: 备用OSS失败 url=$url")
            }
        }

        // 2. 再尝试备用 DNS
        val fallbackSources = mutableListOf<RemoteConfig>()
        for (domain in FALLBACK_DNS_DOMAINS) {
            val config = runCatching { fetchConfigFromDns(domain) }.getOrNull()
            if (config != null) {
                log("tryFallbackIndex: 备用DNS成功 domain=$domain")
                fallbackSources += config
            } else {
                log("tryFallbackIndex: 备用DNS失败 domain=$domain")
            }
        }

        if (fallbackSources.isNotEmpty()) {
            val allDomains = fallbackSources.first().data.domains
            val plan = buildLaunchPlan(
                domains = allDomains,
                preferredUrl = "",
                excludedUrls = emptySet(),
                allowUnavailableSelection = true
            )
            if (plan != null) {
                return RemoteConfigResult.Success(
                    config = fallbackSources.first(),
                    source = "FALLBACK_DNS",
                    launchPlan = plan
                )
            }
            log("tryFallbackIndex: 备用DNS有配置但域名探测全失败")
        }

        return null
    }


}
sealed class RemoteConfigResult {
    data class Success(
        val config: RemoteConfig,
        val source: String,
        val launchPlan: LaunchPlan
    ) : RemoteConfigResult()

    data class Error(val message: String) : RemoteConfigResult()
}
