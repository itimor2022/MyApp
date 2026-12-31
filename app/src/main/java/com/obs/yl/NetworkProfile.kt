package com.obs.yl

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities

object NetworkProfile {

    fun describe(context: Context): String {
        return runCatching {
            val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val network = manager.activeNetwork
            val capabilities = network?.let(manager::getNetworkCapabilities)
                ?: return@runCatching "当前无可用网络"

            val transport = when {
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "移动网络"
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "有线网络"
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "VPN"
                else -> "其他网络"
            }
            val validated = capabilities.hasCapability(
                NetworkCapabilities.NET_CAPABILITY_VALIDATED
            )
            "$transport validated=$validated"
        }.getOrDefault("网络信息未知")
    }
}
