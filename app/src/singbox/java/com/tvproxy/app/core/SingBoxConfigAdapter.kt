package com.tvproxy.app.core

import com.tvproxy.app.data.ConfigRepository
import com.tvproxy.app.data.SubscriptionConverter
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
                    // 补齐 IPv6 TUN 地址，防止双栈宽带环境下 IPv6 流量绕过 VPN 直连泄漏
                    val addrArr = inbound.optJSONArray("address")
                    if (addrArr != null) {
                        var hasIpv6 = false
                        for (j in 0 until addrArr.length()) {
                            if (addrArr.optString(j).contains(":")) {
                                hasIpv6 = true
                                break
                            }
                        }
                        if (!hasIpv6) {
                            addrArr.put("fdfe:dcba:9876::1/126")
                        }
                    }
                }
            }
        }

        // 清理已保存或原生导入配置中 Sing-box v1.12 不支持的出站字段（如 YAML 解析残留的 flow: "null"）
        val outbounds = root.optJSONArray("outbounds")
        if (outbounds != null) {
            for (i in 0 until outbounds.length()) {
                val outbound = outbounds.optJSONObject(i) ?: continue
                sanitizeOutboundForSingBox(outbound)
            }
        }

        val experimental = root.optJSONObject("experimental") ?: JSONObject().also {
            root.put("experimental", it)
        }
        val clashApi = experimental.optJSONObject("clash_api") ?: JSONObject().also {
            experimental.put("clash_api", it)
        }
        // 导入配置可能自带其他端口或非本地监听地址，统一强制指向本地 127.0.0.1:9090
        clashApi.put("external_controller", ConfigRepository.CLASH_API_ADDRESS)
        return root.toString(2)
    }

    private fun sanitizeOutboundForSingBox(outbound: JSONObject) {
        val type = outbound.optString("type").lowercase()

        // 清理 TLS 中的无效字面量 "null"、非法 uTLS 指纹与非法 Reality short_id
        val tls = outbound.optJSONObject("tls")
        if (tls != null) {
            val sni = tls.optString("server_name").trim()
            if (sni.equals("null", ignoreCase = true) || sni == "~") {
                tls.remove("server_name")
            }

            val reality = tls.optJSONObject("reality")
            val hasValidReality = if (reality != null && reality.optBoolean("enabled", false)) {
                val pubKey = reality.optString("public_key").trim()
                if (pubKey.isBlank() || pubKey.equals("null", ignoreCase = true)) {
                    tls.remove("reality")
                    false
                } else {
                    if (reality.has("short_id")) {
                        val validSid = SubscriptionConverter.sanitizeRealityShortId(
                            reality.optString("short_id")
                        )
                        if (validSid != null) reality.put("short_id", validSid)
                        else reality.remove("short_id")
                    }
                    true
                }
            } else {
                false
            }

            val utls = tls.optJSONObject("utls")
            if (utls != null && utls.optBoolean("enabled", false)) {
                val validFp = SubscriptionConverter.sanitizeUtlsFingerprint(
                    rawFp = utls.optString("fingerprint"),
                    requireForReality = hasValidReality
                )
                if (validFp != null) utls.put("fingerprint", validFp)
                else tls.remove("utls")
            }
        }

        val transport = outbound.optJSONObject("transport")
        if (transport != null) {
            if (transport.optString("path").trim().equals("null", ignoreCase = true)) {
                transport.put("path", "/")
            }
            val headers = transport.optJSONObject("headers")
            if (headers != null && headers.optString("Host").trim().equals("null", ignoreCase = true)) {
                headers.remove("Host")
                if (headers.length() == 0) transport.remove("headers")
            }
        }

        when (type) {
            "vless" -> {
                if (outbound.has("flow")) {
                    val validFlow = SubscriptionConverter.sanitizeVlessFlow(
                        rawFlow = outbound.optString("flow"),
                        hasTls = tls?.optBoolean("enabled", false) == true,
                        hasTransport = transport != null
                    )
                    if (validFlow != null) outbound.put("flow", validFlow)
                    else outbound.remove("flow")
                }
            }

            "vmess" -> {
                val sec = outbound.optString("security").trim().lowercase()
                if (sec !in setOf("auto", "none", "zero", "aes-128-gcm", "chacha20-poly1305")) {
                    outbound.put("security", "auto")
                }
            }

            "hysteria2" -> {
                val obfs = outbound.optJSONObject("obfs")
                if (obfs != null) {
                    val obfsType = obfs.optString("type").trim().lowercase()
                    val obfsPwd = obfs.optString("password").trim()
                    if (obfsType != "salamander" || obfsPwd.isBlank() || obfsPwd.equals("null", ignoreCase = true)) {
                        outbound.remove("obfs")
                    }
                }
            }
        }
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
                "final": "dns_local"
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
