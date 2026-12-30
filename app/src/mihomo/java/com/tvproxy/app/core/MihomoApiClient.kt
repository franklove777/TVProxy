package com.tvproxy.app.core

import com.tvproxy.app.data.ConfigRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/**
 * Mihomo flavor 控制层客户端：
 * 复用 [ClashApiClient] 对接 Mihomo `external-controller` (`127.0.0.1:9090`)，
 * 并扩展 Mihomo 特有的策略组优先匹配与 `PUT /configs?force=true` 配置热重载能力。
 */
class MihomoApiClient(
    host: String = ConfigRepository.CLASH_API_HOST,
    port: Int = ConfigRepository.CLASH_API_PORT,
    secretProvider: () -> String = { "" }
) : ClashApiClient(host = host, port = port, secretProvider = secretProvider) {

    override val logTag: String = "MihomoApiClient"

    override val preferredSelectorNames: List<String> =
        listOf("PROXY", "Proxy", "节点选择", "🚀 节点选择", "🔰 节点选择", "GLOBAL")

    /**
     * 调用 Mihomo `PUT /configs?force=true` 在不中断 TUN 的前提下热重载 YAML 配置文件。
     */
    suspend fun reloadConfig(configPath: String, force: Boolean = true): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                val payload = JSONObject().put("path", configPath).toString()
                val request = Request.Builder()
                    .url("$baseHttpUrl/configs?force=$force")
                    .withAuthHeader()
                    .put(payload.toRequestBody(JSON_MEDIA_TYPE))
                    .build()

                httpClient.newCall(request).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        throw IllegalStateException("PUT /configs failed: HTTP ${resp.code}")
                    }
                }
            }
        }
}
