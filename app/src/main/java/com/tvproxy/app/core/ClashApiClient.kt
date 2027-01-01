package com.tvproxy.app.core

import android.util.Log
import com.tvproxy.app.data.ConfigRepository
import com.tvproxy.app.model.ConnectionSummary
import com.tvproxy.app.model.ProxyGroup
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
import okhttp3.Dispatcher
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
    val nodes: List<ProxyNode>,
    val groups: List<ProxyGroup> = emptyList()
)

/**
 * 通用本地 Clash API (`127.0.0.1:9090`) 通信基类，同时兼容 Sing-box 与 Mihomo 内核：
 * - REST API：获取节点列表、切换代理节点、节点延迟测速、状态探测。
 * - WebSocket：持续订阅 `/traffic` 实时网速与 `/connections` 连接数及累计流量。
 *
 * 各 flavor 可在 `src/singbox` 与 `src/mihomo` 下继承本类扩展各自特有的控制接口或策略组匹配规则。
 */
open class ClashApiClient(
    private val host: String = ConfigRepository.CLASH_API_HOST,
    private val port: Int = ConfigRepository.CLASH_API_PORT,
    private val secretProvider: () -> String = { "" }
) : KernelApiClient {

    protected open val logTag: String = "ClashApiClient"

    protected open val preferredSelectorNames: List<String> =
        listOf("PROXY", "Proxy", "节点选择", "GLOBAL")

    protected val httpClient: OkHttpClient = OkHttpClient.Builder()
        .dispatcher(
            Dispatcher().apply {
                maxRequests = 64
                maxRequestsPerHost = 32
            }
        )
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .writeTimeout(3, TimeUnit.SECONDS)
        .pingInterval(15, TimeUnit.SECONDS)
        .build()

    private val delayHttpClient: OkHttpClient = httpClient.newBuilder()
        .callTimeout(4500, TimeUnit.MILLISECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .build()

    protected val baseHttpUrl: String
        get() = "http://$host:$port"

    protected val baseWsUrl: String
        get() = "ws://$host:$port"

    protected fun Request.Builder.withAuthHeader(): Request.Builder {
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
    override suspend fun isControllerReachable(): Boolean = withContext(Dispatchers.IO) {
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
    override suspend fun fetchProxyGroupSnapshot(): Result<ProxyGroupSnapshot> =
        withContext(Dispatchers.IO) {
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

                val allGroups = extractAllProxyGroups(proxiesObj)
                if (allGroups.isEmpty()) {
                    return@runCatching ProxyGroupSnapshot(
                        groupName = "PROXY",
                        selectedNode = "direct",
                        nodes = emptyList(),
                        groups = emptyList()
                    )
                }

                val primaryGroup = findPrimaryGroup(allGroups)
                ProxyGroupSnapshot(
                    groupName = primaryGroup.name,
                    selectedNode = primaryGroup.selectedNode,
                    nodes = primaryGroup.nodes,
                    groups = allGroups
                )
            }
        }

    /**
     * REST PUT `/proxies/{group}`：切换指定策略组的出站节点。
     */
    override suspend fun selectProxyNode(groupName: String, nodeName: String): Result<Unit> =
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
     * REST PATCH `/configs`：热切换出站路由模式（rule / global / direct），无需重启 VPN。
     */
    override suspend fun setOutboundMode(mode: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                val payload = JSONObject().put("mode", mode.lowercase()).toString()
                val request = Request.Builder()
                    .url("$baseHttpUrl/configs")
                    .withAuthHeader()
                    .patch(payload.toRequestBody(JSON_MEDIA_TYPE))
                    .build()

                httpClient.newCall(request).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        throw IllegalStateException("PATCH /configs mode=$mode failed: HTTP ${resp.code}")
                    }
                }
            }
        }

    /**
     * REST GET `/proxies/{name}/delay`：单节点延迟测速，超时或不可达返回 null。
     */
    override suspend fun testProxyDelay(
        nodeName: String,
        testUrl: String,
        timeoutMs: Int
    ): Int? = withContext(Dispatchers.IO) {
        runCatching {
            val encodedNode = encodePathSegment(nodeName)
            val encodedUrl = URLEncoder.encode(testUrl, "UTF-8")
            val request = Request.Builder()
                .url("$baseHttpUrl/proxies/$encodedNode/delay?url=$encodedUrl&timeout=$timeoutMs")
                .withAuthHeader()
                .get()
                .build()

            delayHttpClient.newCall(request).execute().use { resp ->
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
    override fun pollProxySnapshot(intervalMs: Long): Flow<Result<ProxyGroupSnapshot>> = flow {
        while (coroutineContext.isActive) {
            emit(fetchProxyGroupSnapshot())
            delay(intervalMs)
        }
    }

    /**
     * WebSocket 订阅 `ws://127.0.0.1:9090/traffic`：实时推送上行/下行速率，断线自动重连。
     */
    override fun observeTrafficStream(): Flow<TrafficStats> = observeWebSocketWithReconnect(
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
    override fun observeConnectionsStream(): Flow<ConnectionSummary> = observeWebSocketWithReconnect(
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
                Log.d(logTag, "WebSocket $path disconnected: ${e.message}")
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

    private fun extractAllProxyGroups(proxiesObj: JSONObject): List<ProxyGroup> {
        val groupTypes = setOf("selector", "urltest", "fallback", "loadbalance")
        val rawGroups = linkedMapOf<String, JSONObject>()

        val keys = proxiesObj.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val obj = proxiesObj.optJSONObject(key) ?: continue
            val type = obj.optString("type").lowercase()
            if (type in groupTypes && obj.optJSONArray("all") != null) {
                rawGroups[key] = obj
            }
        }
        if (rawGroups.isEmpty()) return emptyList()

        // 优先遵循 GLOBAL.all 中的配置声明顺序，避免 JSONObject 无序导致机场分类顺序混乱
        val orderedNames = mutableListOf<String>()
        val globalAll = proxiesObj.optJSONObject("GLOBAL")?.optJSONArray("all")
        if (globalAll != null) {
            for (i in 0 until globalAll.length()) {
                val name = globalAll.optString(i)
                if (name in rawGroups && name != "GLOBAL" && name !in orderedNames) {
                    orderedNames.add(name)
                }
            }
        }
        rawGroups.keys.forEach { name ->
            if (name != "GLOBAL" && name !in orderedNames) {
                orderedNames.add(name)
            }
        }
        // 仅当不存在其他策略组时才展示 GLOBAL
        if (orderedNames.isEmpty() && "GLOBAL" in rawGroups) {
            orderedNames.add("GLOBAL")
        }

        return orderedNames.mapNotNull { groupName ->
            val groupJson = rawGroups[groupName] ?: return@mapNotNull null
            val groupType = groupJson.optString("type").ifBlank { "Selector" }
            val currentNow = groupJson.optString("now", "")
            val allArray = groupJson.optJSONArray("all") ?: return@mapNotNull null
            val nodes = mutableListOf<ProxyNode>()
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
            if (nodes.isEmpty()) return@mapNotNull null
            ProxyGroup(
                name = groupName,
                type = groupType,
                selectedNode = currentNow.ifBlank { nodes.first().name },
                nodes = nodes
            )
        }
    }

    private fun findPrimaryGroup(groups: List<ProxyGroup>): ProxyGroup {
        for (preferred in preferredSelectorNames) {
            groups.firstOrNull { it.name.equals(preferred, ignoreCase = true) }?.let { return it }
        }
        return groups.firstOrNull { it.type.equals("selector", ignoreCase = true) } ?: groups.first()
    }

    protected open fun findPrimarySelectorGroup(proxiesObj: JSONObject): Pair<String, JSONObject>? {
        for (name in preferredSelectorNames) {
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

    protected fun encodePathSegment(segment: String): String {
        return URLEncoder.encode(segment, "UTF-8").replace("+", "%20")
    }

    companion object {
        const val DEFAULT_DELAY_TEST_URL = "http://www.gstatic.com/generate_204"
        const val DEFAULT_DELAY_TIMEOUT_MS = 5000
        private const val WS_RECONNECT_DELAY_MS = 2500L
        @JvmStatic
        protected val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
