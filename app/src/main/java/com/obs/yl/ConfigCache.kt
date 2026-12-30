package com.obs.yl

import android.content.Context
import com.google.gson.Gson

object ConfigCache {

    private const val SP_NAME = "remote_config_cache"
    private const val KEY_CONFIG_JSON = "config_json"
    private const val KEY_CONFIG_SHA256 = "config_sha256"
    private const val KEY_LAST_GOOD_URL = "last_good_url"

    private val gson by lazy { Gson() }

    fun save(context: Context, config: RemoteConfig, plainText: String) {
        context.getSharedPreferences(SP_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_CONFIG_JSON, gson.toJson(config))
            .putString(KEY_CONFIG_SHA256, CryptoManager.sha256(plainText))
            .apply()
    }

    fun read(context: Context): RemoteConfig? {
        val sp = context.getSharedPreferences(SP_NAME, Context.MODE_PRIVATE)
        val raw = sp.getString(KEY_CONFIG_JSON, null) ?: return null
        return runCatching {
            gson.fromJson(raw, RemoteConfig::class.java)
        }.getOrNull()
    }

    /** 与 ConfigCache.read 使用相同存储，供调用方判断缓存是否过旧。 */
    fun isFresh(config: RemoteConfig?, maxAgeSeconds: Long): Boolean {
        if (config == null || config.timestamp <= 0L) return false
        if (config.expireAt > 0 &&
            System.currentTimeMillis() / 1000 > config.expireAt
        ) {
            return false
        }
        val ageSeconds = System.currentTimeMillis() / 1000 - config.timestamp
        return ageSeconds in 0..maxAgeSeconds
    }

    fun saveLastGoodUrl(context: Context, url: String) {
        if (url.isBlank()) return
        context.getSharedPreferences(SP_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LAST_GOOD_URL, url)
            .apply()
    }

    fun readLastGoodUrl(context: Context): String {
        return context.getSharedPreferences(SP_NAME, Context.MODE_PRIVATE)
            .getString(KEY_LAST_GOOD_URL, "")
            .orEmpty()
    }

    /** 在线配置已经成功读取到新列表时，清掉可能包含旧域名的本地配置。 */
    fun clearConfig(context: Context) {
        context.getSharedPreferences(SP_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_CONFIG_JSON)
            .remove(KEY_CONFIG_SHA256)
            .apply()
    }
}
