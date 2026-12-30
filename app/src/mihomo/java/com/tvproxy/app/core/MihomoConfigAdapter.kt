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

        val nonCommentLines = trimmed.lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
        require(nonCommentLines.any { it.contains(":") }) {
            "无效的 YAML 配置：未检测到任何键值对"
        }

        val controllerRegex = Regex("(?m)^external-controller\\s*:\\s*(.+)$")
        val match = controllerRegex.find(trimmed)
        if (match == null) {
            return "external-controller: ${ConfigRepository.CLASH_API_ADDRESS}\n$trimmed"
        }

        val currentValue = stripYamlScalar(match.groupValues[1])
        if (currentValue.isBlank()) {
            return controllerRegex.replaceFirst(
                trimmed,
                "external-controller: ${ConfigRepository.CLASH_API_ADDRESS}"
            )
        }
        return trimmed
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
