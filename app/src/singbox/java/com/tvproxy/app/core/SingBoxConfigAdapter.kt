package com.tvproxy.app.core

import com.tvproxy.app.data.ConfigRepository
import org.json.JSONObject

/**
 * Sing-box JSON 配置适配器：
 * - 提供默认 Sing-box TUN + Clash API 示例模板。
 * - 校验 JSON 语法并确保 `experimental.clash_api.external_controller` 指向 `127.0.0.1:9090`。
 * - 提取 `experimental.clash_api.secret` 供控制层鉴权。
 */
class SingBoxConfigAdapter : KernelConfigAdapter {

    override val coreName: String = "Sing-box"
    override val configFormat: String = "json"
    override val configFileAccept: String = ".json,application/json"
    override val storageKey: String = "singbox_config_json"
    override val defaultConfig: String = DEFAULT_SINGBOX_CONFIG

    override fun normalizeAndValidate(rawConfig: String): String {
        val root = JSONObject(rawConfig)
        val experimental = root.optJSONObject("experimental") ?: JSONObject().also {
            root.put("experimental", it)
        }
        val clashApi = experimental.optJSONObject("clash_api") ?: JSONObject().also {
            experimental.put("clash_api", it)
        }
        if (clashApi.optString("external_controller").isBlank()) {
            clashApi.put("external_controller", ConfigRepository.CLASH_API_ADDRESS)
        }
        return root.toString(2)
    }

    override fun extractClashApiSecret(configContent: String): String {
        return runCatching {
            val root = JSONObject(configContent)
            root.optJSONObject("experimental")
                ?.optJSONObject("clash_api")
                ?.optString("secret", "")
                .orEmpty()
        }.getOrDefault("")
    }

    companion object {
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
