package com.obs.yl

import android.util.Log
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.Proxy
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.cert.CertificateException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

enum class ProbeStatus(val label: String) {
    OK("正常"),
    DNS_FAILED("DNS失败"),
    CONNECT_TIMEOUT("连接超时"),
    CONNECT_FAILED("连接失败"),
    TLS_FAILED("TLS失败"),
    READ_TIMEOUT("读取超时"),
    HTTP_ERROR("页面异常"),
    PAGE_ERROR("页面异常"),
    NETWORK_ERROR("网络错误")
}

enum class ProbePhase {
    DNS,
    CONNECT,
    TLS,
    RESPONSE,
    UNKNOWN
}

data class RouteProbeResult(
    val url: String,
    val status: ProbeStatus,
    val elapsedMs: Long,
    val phase: ProbePhase = ProbePhase.UNKNOWN,
    val httpCode: Int = 0,
    val detail: String = "",
    val attempt: Int = 1,
    val retried: Boolean = false
) {
    val isSuccess: Boolean
        get() = status == ProbeStatus.OK

    fun displayText(): String {
        return if (isSuccess) "${elapsedMs.coerceAtLeast(0L)}ms" else status.label
    }

    fun toLogText(): String {
        return "status=${status.name} elapsed=${elapsedMs}ms phase=${phase.name} " +
            "code=$httpCode attempt=$attempt retried=$retried detail=${detail.take(160)}"
    }
}

/**
 * 落地域名探测统一入口。
 *
 * 首轮使用较短超时快速排序；失败线路自动再用较长超时确认一次。
 * 最终探测页面首页，而不是静态图标，避免图标可访问但正式页被拦截。
 */
object RouteProbe {

    private const val LOG_TAG = "ROUTE_PROBE"
    private const val QUICK_TIMEOUT_SECONDS = 3L
    private const val CONFIRM_TIMEOUT_SECONDS = 8L
    private const val MAX_BODY_BYTES = 16L * 1024L
    private const val MIN_HTML_BODY_LENGTH = 200
    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/123.0 Mobile Safari/537.36"

    private val quickClient: OkHttpClient by lazy { createClient(QUICK_TIMEOUT_SECONDS) }
    private val confirmClient: OkHttpClient by lazy { createClient(CONFIRM_TIMEOUT_SECONDS) }

    fun probeQuick(baseUrl: String): RouteProbeResult {
        return probeOnce(baseUrl, quickClient, attempt = 1)
    }

    fun probe(baseUrl: String): RouteProbeResult {
        val quick = probeQuick(baseUrl)
        if (quick.isSuccess) {
            Log.w(LOG_TAG, "url=${quick.url} ${quick.toLogText()}")
            return quick
        }

        val confirmed = probeOnce(baseUrl, confirmClient, attempt = 2).copy(retried = true)
        Log.w(LOG_TAG, "url=${confirmed.url} ${confirmed.toLogText()}")
        return confirmed
    }

    private fun createClient(timeoutSeconds: Long): OkHttpClient {
        return OkHttpClient.Builder()
            .connectTimeout(timeoutSeconds, TimeUnit.SECONDS)
            .readTimeout(timeoutSeconds, TimeUnit.SECONDS)
            .writeTimeout(timeoutSeconds, TimeUnit.SECONDS)
            .callTimeout(timeoutSeconds, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(false)
            .build()
    }

    private fun probeOnce(
        baseUrl: String,
        client: OkHttpClient,
        attempt: Int
    ): RouteProbeResult {
        val listener = PhaseListener()
        val startedAt = System.currentTimeMillis()

        return try {
            val request = Request.Builder()
                .url(baseUrl)
                .get()
                .header("User-Agent", USER_AGENT)
                .header("Cache-Control", "no-cache")
                .header("Pragma", "no-cache")
                .tag(PhaseListener::class.java, listener)
                .build()

            client.newBuilder()
                .eventListener(listener)
                .build()
                .newCall(request)
                .execute()
                .use { response ->
                    val elapsed = System.currentTimeMillis() - startedAt
                    val code = response.code
                    if (code != 200) {
                        return RouteProbeResult(
                            url = baseUrl,
                            status = ProbeStatus.HTTP_ERROR,
                            elapsedMs = elapsed,
                            phase = ProbePhase.RESPONSE,
                            httpCode = code,
                            detail = response.message.take(120),
                            attempt = attempt
                        )
                    }

                    val body = response.peekBody(MAX_BODY_BYTES).string()
                    if (body.isBlank()) {
                        return RouteProbeResult(
                            url = baseUrl,
                            status = ProbeStatus.PAGE_ERROR,
                            elapsedMs = elapsed,
                            phase = ProbePhase.RESPONSE,
                            httpCode = code,
                            detail = "empty body",
                            attempt = attempt
                        )
                    }

                    val lower = body.lowercase()
                    val errorPage = lower.contains("404 not found") ||
                        lower.contains(">404<") ||
                        lower.contains("403 forbidden") ||
                        lower.contains("502 bad gateway") ||
                        lower.contains("503 service unavailable") ||
                        lower.contains("系统维护") ||
                        lower.contains("页面不存在") ||
                        lower.contains("访问被拒绝") ||
                        lower.contains("网站暂时无法访问")
                    if (errorPage) {
                        return RouteProbeResult(
                            url = baseUrl,
                            status = ProbeStatus.PAGE_ERROR,
                            elapsedMs = elapsed,
                            phase = ProbePhase.RESPONSE,
                            httpCode = code,
                            detail = "error page",
                            attempt = attempt
                        )
                    }

                    if (body.length <= MIN_HTML_BODY_LENGTH) {
                        return RouteProbeResult(
                            url = baseUrl,
                            status = ProbeStatus.PAGE_ERROR,
                            elapsedMs = elapsed,
                            phase = ProbePhase.RESPONSE,
                            httpCode = code,
                            detail = "body too short length=${body.length}",
                            attempt = attempt
                        )
                    }

                    RouteProbeResult(
                        url = baseUrl,
                        status = ProbeStatus.OK,
                        elapsedMs = elapsed,
                        phase = ProbePhase.RESPONSE,
                        httpCode = code,
                        attempt = attempt
                    )
                }
        } catch (e: Exception) {
            val elapsed = System.currentTimeMillis() - startedAt
            RouteProbeResult(
                url = baseUrl,
                status = classifyFailure(e, listener.phase),
                elapsedMs = elapsed,
                phase = listener.phase,
                detail = "${e.javaClass.simpleName}: ${e.message.orEmpty()}",
                attempt = attempt
            )
        }
    }

    private fun classifyFailure(error: Exception, phase: ProbePhase): ProbeStatus {
        val message = error.message.orEmpty().lowercase()

        return when {
            error is UnknownHostException ->
                ProbeStatus.DNS_FAILED

            error is SSLException ||
                error is CertificateException ->
                ProbeStatus.TLS_FAILED

            error is SocketTimeoutException ||
                error is InterruptedIOException -> {
                when {
                    phase == ProbePhase.DNS -> ProbeStatus.DNS_FAILED
                    phase == ProbePhase.CONNECT -> ProbeStatus.CONNECT_TIMEOUT
                    phase == ProbePhase.TLS -> ProbeStatus.TLS_FAILED
                    phase == ProbePhase.RESPONSE ||
                        message.contains("read timed") ->
                        ProbeStatus.READ_TIMEOUT

                    else -> ProbeStatus.CONNECT_TIMEOUT
                }
            }

            error is ConnectException ->
                ProbeStatus.CONNECT_FAILED

            phase == ProbePhase.DNS ->
                ProbeStatus.DNS_FAILED

            phase == ProbePhase.TLS ->
                ProbeStatus.TLS_FAILED

            phase == ProbePhase.CONNECT ->
                ProbeStatus.CONNECT_FAILED

            else ->
                ProbeStatus.NETWORK_ERROR
        }
    }

    private class PhaseListener : EventListener() {
        @Volatile
        var phase: ProbePhase = ProbePhase.UNKNOWN
            private set

        override fun callStart(call: Call) {
            phase = ProbePhase.CONNECT
        }

        override fun dnsStart(call: Call, domainName: String) {
            phase = ProbePhase.DNS
        }

        override fun connectStart(
            call: Call,
            inetSocketAddress: java.net.InetSocketAddress,
            proxy: Proxy
        ) {
            phase = ProbePhase.CONNECT
        }

        override fun secureConnectStart(call: Call) {
            phase = ProbePhase.TLS
        }

        override fun requestHeadersEnd(call: Call, request: Request) {
            phase = ProbePhase.RESPONSE
        }
    }
}
