package com.tvproxy.app.core

import com.tvproxy.app.data.ConfigRepository

/**
 * Sing-box flavor 控制层客户端：
 * 复用 [ClashApiClient] 对接 sing-box `experimental.clash_api` (`127.0.0.1:9090`)。
 */
class SingBoxApiClient(
    host: String = ConfigRepository.CLASH_API_HOST,
    port: Int = ConfigRepository.CLASH_API_PORT,
    secretProvider: () -> String = { "" }
) : ClashApiClient(host = host, port = port, secretProvider = secretProvider) {

    override val logTag: String = "SingBoxApiClient"

    override val preferredSelectorNames: List<String> =
        listOf("PROXY", "Proxy", "select", "节点选择", "GLOBAL")
}
