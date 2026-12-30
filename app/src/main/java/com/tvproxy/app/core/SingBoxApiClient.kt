package com.tvproxy.app.core

import android.util.Log
import com.tvproxy.app.data.ConfigRepository
import com.tvproxy.app.model.ConnectionSummary
import com.tvproxy.app.model.ProxyNode
import com.tvproxy.app.model.TrafficStats
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

data class ProxyGroupSnapshot(
    val groupName: String,
    val selectedNode: String,
    val nodes: List<ProxyNode>
)

/**
 * 与本地 sing-box Clash API (`127.0.0.1:9090`) 通信的内核客户端：
 * - REST API：获取节点列表、切换代理节点、节点延迟测速、状态探测。
 * - WebSocket：持续订阅 `/traffic` 实时网速与 `/connections` 连接数及累计流量。
 */
class SingBoxApiClient(
    private val host: String = ConfigRepository.CLASH_API_HOST,
    private val port: Int = ConfigRepository.CLASH_API_PORT,
    private val secretProvider: () -> String = { "" }
) {

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .writeTimeout(3, TimeUnit.SECONDS)
        .pingInterval(15, TimeUnit.SECONDS)
        .build()

    private val baseHttpUrl: String
        get() = "http://$host:$port"

    private val baseWsUrl: String
        get() = "ws://$host:$port"

    private fun Request.Builder.withAuthHeader(): Request.Builder {
        val secret = secretProvider().trim()
        if (secret.isNotEmpty()) {
            header("Authorization", "Bearer $secret")
        }
        return this
    }

    private fun buildWsUrl(path: String): String {
        val secret = secretProvider().trim()
        return if (secret.isEmpty()) {
            "$baseWsUrl$path"
        } else {
            val encoded = URLEncoder.encode(secret, "UTF-8")
            "$baseWsUrl$path?token=$encoded"
        }
    }

    /**
     * 探测 127.0.0.1:9090 Clash API 是否在线。
     */
    suspend fun isControllerReachable(): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val request = Request.Builder()
                .url("$baseHttpUrl/version")
                .withAuthHeader()
                .get()
                .build()
            httpClient.newCall(request).execute().use { it.isSuccessful }
        }.getOrDefault(false)
    }

    /**
     * REST GET `/proxies`：解析主策略组、当前选中节点及各节点历史延迟。
     */
    suspend fun fetchProxyGroupSnapshot(): Result<ProxyGroupSnapshot> = withContext(Dispatchers.IO) {
        runCatching {
            val request = Request.Builder()
                .url("$baseHttpUrl/proxies")
                .withAuthHeader()
                .get()
                .build()

            val body = httpClient.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw IllegalStateException("GET /proxies failed: HTTP ${resp.code}")
                }
                resp.body?.string().orEmpty()
            }

            val root = JSONObject(body)
            val proxiesObj = root.optJSONObject("proxies") ?: JSONObject()

            val selectorEntry = findPrimarySelectorGroup(proxiesObj)
            if (selectorEntry == null) {
                return@runCatching ProxyGroupSnapshot(
                    groupName = "PROXY",
                    selectedNode = "direct",
                    nodes = emptyList()
                )
            }

            val (groupName, groupJson) = selectorEntry
            val currentNow = groupJson.optString("now", "")
            val allArray = groupJson.optJSONArray("all")
            val nodes = mutableListOf<ProxyNode>()

            if (allArray != null) {
                for (i in 0 until allArray.length()) {
                    val nodeName = allArray.optString(i)
                    if (nodeName.isBlank()) continue
                    val detail = proxiesObj.optJSONObject(nodeName)
                    val type = detail?.optString("type").orEmpty().ifBlank { "Proxy" }
                    val lastDelay = extractLatestDelay(detail)
                    nodes.add(
                        ProxyNode(
                            name = nodeName,
                            type = type,
                            delayMs = lastDelay,
                            isSelected = nodeName == currentNow
                        )
                    )
                }
            }

            ProxyGroupSnapshot(
                groupName = groupName,
                selectedNode = currentNow.ifBlank { nodes.firstOrNull()?.name ?: "未选择" },
                nodes = nodes
            )
        }
    }

    /**
     * REST PUT `/proxies/{group}`：切换指定策略组的出站节点。
     */
    suspend fun selectProxyNode(groupName: String, nodeName: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                val encodedGroup = encodePathSegment(groupName)
                val payload = JSONObject().put("name", nodeName).toString()
                val request = Request.Builder()
                    .url("$baseHttpUrl/proxies/$encodedGroup")
                    .withAuthHeader()
                    .put(payload.toRequestBody(JSON_MEDIA_TYPE))
                    .build()

                httpClient.newCall(request).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        throw IllegalStateException("PUT /proxies/$groupName failed: HTTP ${resp.code}")
                    }
                }
            }
        }

    /**
     * REST GET `/proxies/{name}/delay`：单节点延迟测速，超时或不可达返回 null。
     */
    suspend fun testProxyDelay(
        nodeName: String,
        testUrl: String = DEFAULT_DELAY_TEST_URL,
        timeoutMs: Int = DEFAULT_DELAY_TIMEOUT_MS
    ): Int? = withContext(Dispatchers.IO) {
        runCatching {
            val encodedNode = encodePathSegment(nodeName)
            val encodedUrl = URLEncoder.encode(testUrl, "UTF-8")
            val request = Request.Builder()
                .url("$baseHttpUrl/proxies/$encodedNode/delay?url=$encodedUrl&timeout=$timeoutMs")
                .withAuthHeader()
                .get()
                .build()

            httpClient.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val json = JSONObject(resp.body?.string().orEmpty())
                val delay = json.optInt("delay", -1)
                if (delay > 0) delay else null
            }
        }.getOrNull()
    }

    /**
     * 定时 REST 轮询流：每 [intervalMs] 毫秒拉取一次节点与状态，用于保持界面状态一致。
     */
    fun pollProxySnapshot(intervalMs: Long = 5_000L): Flow<Result<ProxyGroupSnapshot>> = flow {
        while (coroutineContext.isActive) {
            emit(fetchProxyGroupSnapshot())
            delay(intervalMs)
        }
    }

    /**
     * WebSocket 订阅 `ws://127.0.0.1:9090/traffic`：实时推送上行/下行速率，断线自动重连。
     */
    fun observeTrafficStream(): Flow<TrafficStats> = observeWebSocketWithReconnect(
        path = "/traffic",
        parser = { text ->
            val obj = JSONObject(text)
            TrafficStats(
                uploadBytesPerSec = obj.optLong("up", 0L),
                downloadBytesPerSec = obj.optLong("down", 0L)
            )
        }
    )

    /**
     * WebSocket 订阅 `ws://127.0.0.1:9090/connections`：实时推送活跃连接数与累计流量，断线自动重连。
     */
    fun observeConnectionsStream(): Flow<ConnectionSummary> = observeWebSocketWithReconnect(
        path = "/connections",
        parser = { text ->
            val obj = JSONObject(text)
            val connections = obj.optJSONArray("connections")
            ConnectionSummary(
                activeConnections = connections?.length() ?: 0,
                uploadTotalBytes = obj.optLong("uploadTotal", 0L),
                downloadTotalBytes = obj.optLong("downloadTotal", 0L)
            )
        }
    )

    private fun <T> observeWebSocketWithReconnect(
        path: String,
        parser: (String) -> T
    ): Flow<T> = flow {
        while (coroutineContext.isActive) {
            try {
                singleWebSocketSession(path, parser).collect { item ->
                    emit(item)
                }
            } catch (e: Exception) {
                Log.d(TAG, "WebSocket $path disconnected: ${e.message}")
            }
            delay(WS_RECONNECT_DELAY_MS)
        }
    }

    private fun <T> singleWebSocketSession(
        path: String,
        parser: (String) -> T
    ): Flow<T> = callbackFlow {
        val request = Request.Builder()
            .url(buildWsUrl(path))
            .withAuthHeader()
            .build()

        val ws = httpClient.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    runCatching { parser(text) }
                        .onSuccess { trySend(it) }
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    close()
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    close(t)
                }
            }
        )

        awaitClose {
            ws.close(1000, "Client unsubscribed")
        }
    }

    private fun findPrimarySelectorGroup(proxiesObj: JSONObject): Pair<String, JSONObject>? {
        val preferredNames = listOf("PROXY", "Proxy", "节点选择", "GLOBAL")
        for (name in preferredNames) {
            val obj = proxiesObj.optJSONObject(name)
            if (obj != null && obj.optJSONArray("all") != null) {
                return name to obj
            }
        }
        val keys = proxiesObj.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val obj = proxiesObj.optJSONObject(key) ?: continue
            val type = obj.optString("type").lowercase()
            if ((type == "selector" || type == "urltest") && obj.optJSONArray("all") != null) {
                return key to obj
            }
        }
        return null
    }

    private fun extractLatestDelay(detail: JSONObject?): Int? {
        val history = detail?.optJSONArray("history") ?: return null
        if (history.length() == 0) return null
        val last = history.optJSONObject(history.length() - 1) ?: return null
        val delay = last.optInt("delay", 0)
        return delay.takeIf { it > 0 }
    }

    private fun encodePathSegment(segment: String): String {
        return URLEncoder.encode(segment, "UTF-8").replace("+", "%20")
    }

    companion object {
        private const val TAG = "SingBoxApiClient"
        private const val DEFAULT_DELAY_TEST_URL = "http://www.gstatic.com/generate_204"
        private const val DEFAULT_DELAY_TIMEOUT_MS = 5000
        private const val WS_RECONNECT_DELAY_MS = 2500L
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
