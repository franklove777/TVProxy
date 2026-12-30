package com.tvproxy.app.core

import android.content.Context
import com.tvproxy.app.model.ConnectionSummary
import com.tvproxy.app.model.TrafficStats
import kotlinx.coroutines.flow.Flow

/**
 * 通用 CIDR 地址表示（不依赖任何具体代理内核库）。
 */
data class CidrAddress(
    val address: String,
    val prefixLength: Int
)

/**
 * 与内核无关的 Android TUN 网卡配置参数，由各 flavor 的平台桥接层构造并交给 [VpnHostCallback.openTun]。
 */
data class TunConfig(
    val sessionName: String,
    val mtu: Int = 9000,
    val inet4Addresses: List<CidrAddress> = emptyList(),
    val inet6Addresses: List<CidrAddress> = emptyList(),
    val autoRoute: Boolean = true,
    val dnsServers: List<String> = emptyList(),
    val inet4Routes: List<CidrAddress> = emptyList(),
    val inet6Routes: List<CidrAddress> = emptyList(),
    val inet4ExcludeRoutes: List<CidrAddress> = emptyList()
)

/**
 * 暴露给各 flavor 内核桥接层的 Android VpnService 宿主回调接口。
 */
interface VpnHostCallback {
    val serviceContext: Context
    fun openTun(config: TunConfig): Int
    fun protectSocket(fd: Int): Boolean
    fun isVpnPrepared(): Boolean
}

/**
 * 双核生命周期控制器契约：
 * - `singbox` flavor 由 `SingBoxKernelController` 实现（驱动 `libbox.aar`）。
 * - `mihomo` flavor 由 `MihomoKernelController` 实现（驱动 Mihomo 核心库）。
 */
interface ProxyKernelController {
    val coreName: String
    fun initialize(context: Context)
    fun start(configContent: String)
    fun stop()
    fun isRunning(): Boolean
}

/**
 * 内核配置适配器契约：屏蔽 Sing-box (JSON) 与 Mihomo (YAML) 的配置格式差异。
 */
interface KernelConfigAdapter {
    val coreName: String
    val configFormat: String
    val configFileAccept: String
    val storageKey: String
    val defaultConfig: String

    /**
     * 校验配置内容并确保本地 Clash API (`127.0.0.1:9090`) 已开启。
     */
    fun normalizeAndValidate(rawConfig: String): String

    /**
     * 从配置中提取本地 Clash API 的鉴权 secret（若未配置则返回空字符串）。
     */
    fun extractClashApiSecret(configContent: String): String
}

/**
 * 内核本地控制面通信契约（基于 127.0.0.1:9090 REST + WebSocket）。
 */
interface KernelApiClient {
    suspend fun isControllerReachable(): Boolean
    suspend fun fetchProxyGroupSnapshot(): Result<ProxyGroupSnapshot>
    suspend fun selectProxyNode(groupName: String, nodeName: String): Result<Unit>
    suspend fun setOutboundMode(mode: String): Result<Unit>
    suspend fun testProxyDelay(
        nodeName: String,
        testUrl: String = ClashApiClient.DEFAULT_DELAY_TEST_URL,
        timeoutMs: Int = ClashApiClient.DEFAULT_DELAY_TIMEOUT_MS
    ): Int?

    fun pollProxySnapshot(intervalMs: Long = 5_000L): Flow<Result<ProxyGroupSnapshot>>
    fun observeTrafficStream(): Flow<TrafficStats>
    fun observeConnectionsStream(): Flow<ConnectionSummary>
}
