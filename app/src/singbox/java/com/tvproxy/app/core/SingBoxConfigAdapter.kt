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

        // Android 非 Root 环境下 system 栈易因内核权限启动失败，自动升级为纯用户态 gvisor 栈
        val inbounds = root.optJSONArray("inbounds")
        if (inbounds != null) {
            for (i in 0 until inbounds.length()) {
                val inbound = inbounds.optJSONObject(i) ?: continue
                if (inbound.optString("type").equals("tun", ignoreCase = true)) {
                    val stack = inbound.optString("stack").lowercase()
                    if (stack.isBlank() || stack == "system") {
                        inbound.put("stack", "gvisor")
                    }
                    // 移除 sing-box 1.12 中已废弃的 inbound.sniff 字段
                    if (inbound.has("sniff")) {
                        inbound.remove("sniff")
                    }
                }
            }
        }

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
                  { "type": "https", "tag": "dns_remote", "server": "1.1.1.1", "detour": "PROXY" },
                  { "type": "udp", "tag": "dns_local", "server": "223.5.5.5" }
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
                  "stack": "gvisor"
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
                }
              ],
              "route": {
                "auto_detect_interface": true,
                "default_domain_resolver": "dns_local",
                "rules": [
                  { "action": "sniff" },
                  { "protocol": "dns", "action": "hijack-dns" },
                  { "ip_is_private": true, "outbound": "direct" },
                  { "clash_mode": "direct", "outbound": "direct" },
                  { "clash_mode": "global", "outbound": "PROXY" }
                ],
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
