package com.obs.yl

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build

object NetworkProfile {

    data class Snapshot(
        val transport: String,
        val generation: String = "",
        val validated: Boolean = false,
        val source: String = "无权限/系统不下发"
    ) {
        fun displayText(): String {
            val state = if (validated) "已联网" else "网络未验证"
            return if (generation.isBlank()) {
                "$transport · $state"
            } else {
                "$transport · $generation · $state"
            }
        }

        fun logText(): String = "$transport $generation validated=$validated source=$source"
    }

    fun inspect(context: Context): Snapshot {
        return runCatching {
            val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val network = manager.activeNetwork
            val capabilities = network?.let(manager::getNetworkCapabilities)
                ?: return@runCatching Snapshot("当前无可用网络")

            val transport = when {
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "VPN"
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "有线网络"
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "移动网络"
                else -> "其他网络"
            }
            val validated = capabilities.hasCapability(
                NetworkCapabilities.NET_CAPABILITY_VALIDATED
            )
            Snapshot(
                transport = transport,
                generation = if (transport == "移动网络") estimateMobileGeneration(capabilities) else "",
                validated = validated,
                source = if (transport == "移动网络") "NetCapabilities" else "网络传输类型"
            )
        }.getOrDefault(Snapshot("网络信息未知"))
    }

    fun describe(context: Context): String {
        return inspect(context).logText()
    }

    private fun estimateMobileGeneration(capabilities: NetworkCapabilities): String {
        // Android 的精确网络制式需要电话状态权限。界面不做授权拦截，
        // 这里按系统提供的下行带宽能力展示近似档位，避免误报精确 3G/4G/5G。
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val downlinkKbps = capabilities.linkDownstreamBandwidthKbps
            return when {
                downlinkKbps >= 100_000 -> "5G级"
                downlinkKbps >= 10_000 -> "4G级"
                downlinkKbps >= 1_000 -> "3G级"
                downlinkKbps > 0 -> "2G级"
                else -> ""
            }
        }
        return ""
    }
}
