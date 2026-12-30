package com.tvproxy.app.data

import android.content.Context
import android.content.SharedPreferences
import com.tvproxy.app.core.CoreKernelProvider
import com.tvproxy.app.core.KernelConfigAdapter
import com.tvproxy.app.model.SplitTunnelConfig
import com.tvproxy.app.model.SplitTunnelMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray

/**
 * 负责持久化与校验当前激活内核（Sing-box JSON / Mihomo YAML）配置及分应用分流配置。
 */
class ConfigRepository(
    context: Context,
    private val configAdapter: KernelConfigAdapter = CoreKernelProvider.createConfigAdapter()
) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _splitTunnelConfig = MutableStateFlow(loadSplitTunnelConfig())
    val splitTunnelConfig: StateFlow<SplitTunnelConfig> = _splitTunnelConfig.asStateFlow()

    private val _configUpdatedAt = MutableStateFlow(prefs.getLong(KEY_UPDATED_AT, 0L))
    val configUpdatedAt: StateFlow<Long> = _configUpdatedAt.asStateFlow()

    val coreName: String
        get() = configAdapter.coreName

    val configFormat: String
        get() = configAdapter.configFormat

    val configFileAccept: String
        get() = configAdapter.configFileAccept

    /**
     * 获取当前可直接交给内核启动的有效配置（自动确保开启 127.0.0.1:9090 Clash API）。
     */
    fun getEffectiveConfig(): String {
        val raw = prefs.getString(configAdapter.storageKey, null)?.takeIf { it.isNotBlank() }
            ?: configAdapter.defaultConfig
        return configAdapter.normalizeAndValidate(raw)
    }

    fun getRawConfig(): String {
        return prefs.getString(configAdapter.storageKey, null)?.takeIf { it.isNotBlank() }
            ?: configAdapter.defaultConfig
    }

    /**
     * 读取配置中 Clash API 的 secret（如有），供本地 REST / WebSocket 客户端鉴权使用。
     */
    fun getClashApiSecret(): String {
        return runCatching {
            configAdapter.extractClashApiSecret(getEffectiveConfig())
        }.getOrDefault("")
    }

    /**
     * 保存手机端传来的内核配置（由当前 flavor 的 [KernelConfigAdapter] 执行语法校验与规范化）。
     */
    fun saveConfig(rawConfig: String): Result<String> {
        return runCatching {
            val normalized = configAdapter.normalizeAndValidate(rawConfig.trim())
            val now = System.currentTimeMillis()
            prefs.edit()
                .putString(configAdapter.storageKey, normalized)
                .putLong(KEY_UPDATED_AT, now)
                .apply()
            _configUpdatedAt.value = now
            normalized
        }
    }

    /**
     * 保存手机端下发的分流模式与包名列表。
     */
    fun saveSplitTunnelConfig(config: SplitTunnelConfig) {
        val cleaned = config.copy(
            packages = config.packages.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        )
        val jsonArray = JSONArray().apply {
            cleaned.packages.sorted().forEach { put(it) }
        }
        prefs.edit()
            .putString(KEY_SPLIT_MODE, cleaned.mode.name)
            .putString(KEY_SPLIT_PACKAGES, jsonArray.toString())
            .apply()
        _splitTunnelConfig.value = cleaned
    }

    private fun loadSplitTunnelConfig(): SplitTunnelConfig {
        val modeName = prefs.getString(KEY_SPLIT_MODE, SplitTunnelMode.GLOBAL.name)
        val mode = runCatching { SplitTunnelMode.valueOf(modeName.orEmpty()) }
            .getOrDefault(SplitTunnelMode.GLOBAL)
        val packagesJson = prefs.getString(KEY_SPLIT_PACKAGES, "[]").orEmpty()
        val packages = buildSet {
            runCatching {
                val arr = JSONArray(packagesJson)
                for (i in 0 until arr.length()) {
                    val pkg = arr.optString(i).trim()
                    if (pkg.isNotEmpty()) add(pkg)
                }
            }
        }
        return SplitTunnelConfig(mode = mode, packages = packages)
    }

    companion object {
        private const val PREFS_NAME = "tvproxy_preferences"
        private const val KEY_SPLIT_MODE = "split_tunnel_mode"
        private const val KEY_SPLIT_PACKAGES = "split_tunnel_packages"
        private const val KEY_UPDATED_AT = "config_updated_at"

        const val CLASH_API_HOST = "127.0.0.1"
        const val CLASH_API_PORT = 9090
        const val CLASH_API_ADDRESS = "$CLASH_API_HOST:$CLASH_API_PORT"
    }
}
