package com.tvproxy.app.data

import android.content.Context
import android.content.SharedPreferences
import com.tvproxy.app.model.SplitTunnelConfig
import com.tvproxy.app.model.SplitTunnelMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

/**
 * 负责持久化与校验 sing-box JSON 配置及分应用分流配置。
 */
class ConfigRepository(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _splitTunnelConfig = MutableStateFlow(loadSplitTunnelConfig())
    val splitTunnelConfig: StateFlow<SplitTunnelConfig> = _splitTunnelConfig.asStateFlow()

    private val _configUpdatedAt = MutableStateFlow(prefs.getLong(KEY_UPDATED_AT, 0L))
    val configUpdatedAt: StateFlow<Long> = _configUpdatedAt.asStateFlow()

    /**
     * 获取当前可直接交给 libbox.newService() 启动的 sing-box JSON 配置。
     * 自动确保 `experimental.clash_api.external_controller` 指向 `127.0.0.1:9090`。
     */
    fun getEffectiveSingBoxConfig(): String {
        val raw = prefs.getString(KEY_SINGBOX_CONFIG, null)?.takeIf { it.isNotBlank() }
            ?: DEFAULT_SINGBOX_CONFIG
        return ensureClashApiController(raw)
    }

    fun getRawSingBoxConfig(): String {
        return prefs.getString(KEY_SINGBOX_CONFIG, null)?.takeIf { it.isNotBlank() }
            ?: DEFAULT_SINGBOX_CONFIG
    }

    /**
     * 读取配置中 clash_api.secret（如有），供本地 REST / WebSocket 客户端鉴权使用。
     */
    fun getClashApiSecret(): String {
        return runCatching {
            val root = JSONObject(getEffectiveSingBoxConfig())
            root.optJSONObject("experimental")
                ?.optJSONObject("clash_api")
                ?.optString("secret", "")
                .orEmpty()
        }.getOrDefault("")
    }

    /**
     * 保存手机端传来的 sing-box JSON 配置（会做基本 JSON 语法校验）。
     */
    fun saveSingBoxConfig(configJson: String): Result<String> {
        return runCatching {
            val normalized = ensureClashApiController(configJson.trim())
            val now = System.currentTimeMillis()
            prefs.edit()
                .putString(KEY_SINGBOX_CONFIG, normalized)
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

    /**
     * 强制确保 sing-box 开启本地 Clash API (127.0.0.1:9090)，保证 TV 前端可轮询延迟与流量。
     */
    private fun ensureClashApiController(rawJson: String): String {
        val root = JSONObject(rawJson)
        val experimental = root.optJSONObject("experimental") ?: JSONObject().also {
            root.put("experimental", it)
        }
        val clashApi = experimental.optJSONObject("clash_api") ?: JSONObject().also {
            experimental.put("clash_api", it)
        }
        if (clashApi.optString("external_controller").isBlank()) {
            clashApi.put("external_controller", CLASH_API_ADDRESS)
        }
        return root.toString(2)
    }

    companion object {
        private const val PREFS_NAME = "tvproxy_preferences"
        private const val KEY_SINGBOX_CONFIG = "singbox_config_json"
        private const val KEY_SPLIT_MODE = "split_tunnel_mode"
        private const val KEY_SPLIT_PACKAGES = "split_tunnel_packages"
        private const val KEY_UPDATED_AT = "config_updated_at"

        const val CLASH_API_HOST = "127.0.0.1"
        const val CLASH_API_PORT = 9090
        const val CLASH_API_ADDRESS = "$CLASH_API_HOST:$CLASH_API_PORT"

        /**
         * 默认示例配置（包含 TUN 入站、127.0.0.1:9090 Clash API 与占位选择器），
         * 用户可通过手机扫码上传真实节点配置覆盖。
         */
        val DEFAULT_SINGBOX_CONFIG = """
            {
              "log": {
                "level": "info",
                "timestamp": true
              },
              "dns": {
                "servers": [
                  { "tag": "dns_remote", "address": "https://1.1.1.1/dns-query" },
                  { "tag": "dns_local", "address": "223.5.5.5", "detour": "direct" }
                ],
                "final": "dns_remote"
              },
              "inbounds": [
                {
                  "type": "tun",
                  "tag": "tun-in",
                  "interface_name": "tun0",
                  "address": ["172.19.0.1/30"],
                  "mtu": 9000,
                  "auto_route": true,
                  "strict_route": false,
                  "stack": "system",
                  "sniff": true
                }
              ],
              "outbounds": [
                {
                  "type": "selector",
                  "tag": "PROXY",
                  "outbounds": ["direct"],
                  "default": "direct"
                },
                {
                  "type": "direct",
                  "tag": "direct"
                },
                {
                  "type": "block",
                  "tag": "block"
                }
              ],
              "route": {
                "auto_detect_interface": true,
                "final": "PROXY"
              },
              "experimental": {
                "clash_api": {
                  "external_controller": "127.0.0.1:9090",
                  "default_mode": "rule"
                }
              }
            }
        """.trimIndent()
    }
}
