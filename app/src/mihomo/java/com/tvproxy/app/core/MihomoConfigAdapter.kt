package com.tvproxy.app.core

import com.tvproxy.app.data.ConfigRepository

/**
 * Mihomo (Clash.Meta) YAML 配置适配器：
 * - 提供默认 Mihomo TUN + External Controller 示例模板。
 * - 校验 YAML 基础结构并确保顶级 `external-controller` 指向 `127.0.0.1:9090`。
 * - 提取顶级 `secret` 字段供控制层鉴权。
 */
class MihomoConfigAdapter : KernelConfigAdapter {

    override val coreName: String = "Mihomo"
    override val configFormat: String = "yaml"
    override val configFileAccept: String = ".yaml,.yml,text/yaml,application/x-yaml"
    override val storageKey: String = "mihomo_config_yaml"
    override val defaultConfig: String = DEFAULT_MIHOMO_CONFIG

    override fun normalizeAndValidate(rawConfig: String): String {
        val trimmed = rawConfig.trim()
        require(trimmed.isNotEmpty()) { "Mihomo YAML 配置不能为空" }
        require(!trimmed.startsWith("{") && !trimmed.startsWith("[")) {
            "Mihomo 需要 Clash YAML 配置，当前内容不是 YAML"
        }

        val nonCommentLines = trimmed.lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
        require(nonCommentLines.any { it.contains(":") }) {
            "无效的 YAML 配置：未检测到任何键值对"
        }

        // 导入的完整配置可能自带其他端口/0.0.0.0 监听地址，统一强制指向本地 127.0.0.1:9090
        val controllerRegex = Regex("(?m)^external-controller\\s*:[^\\r\\n]*$")
        val controllerLine = "external-controller: ${ConfigRepository.CLASH_API_ADDRESS}"
        val withController = if (controllerRegex.containsMatchIn(trimmed)) {
            controllerRegex.replaceFirst(trimmed, controllerLine)
        } else {
            "$controllerLine\n$trimmed"
        }

        // 订阅配置可能开启 allow-lan，统一强制关闭，避免代理端口暴露到局域网
        val allowLanRegex = Regex("(?m)^allow-lan\\s*:[^\\r\\n]*$")
        val allowLanLine = "allow-lan: false"
        return if (allowLanRegex.containsMatchIn(withController)) {
            allowLanRegex.replaceFirst(withController, allowLanLine)
        } else {
            "$allowLanLine\n$withController"
        }
    }

    override fun extractClashApiSecret(configContent: String): String {
        val secretRegex = Regex("(?m)^secret\\s*:\\s*(.*)$")
        val rawValue = secretRegex.find(configContent)?.groupValues?.getOrNull(1).orEmpty()
        return stripYamlScalar(rawValue)
    }

    private fun stripYamlScalar(raw: String): String {
        val withoutComment = raw.substringBefore(" #").trim()
        return withoutComment
            .removeSurrounding("\"")
            .removeSurrounding("'")
            .trim()
    }

    companion object {
        val DEFAULT_MIHOMO_CONFIG = """
            mixed-port: 7890
            allow-lan: false
            mode: rule
            log-level: info
            external-controller: 127.0.0.1:9090
            secret: ""

            dns:
              enable: true
              enhanced-mode: fake-ip
              fake-ip-range: 198.18.0.1/16
              nameserver:
                - https://223.5.5.5/dns-query
                - https://1.1.1.1/dns-query

            tun:
              enable: true
              stack: system
              dns-hijack:
                - any:53
              auto-route: true
              auto-detect-interface: true

            proxies: []

            proxy-groups:
              - name: PROXY
                type: select
                proxies:
                  - DIRECT

            rules:
              - MATCH,PROXY
        """.trimIndent()
    }
}
