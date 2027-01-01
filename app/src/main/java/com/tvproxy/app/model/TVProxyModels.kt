package com.tvproxy.app.model

/**
 * VPN 代理服务运行状态
 */
enum class VpnState {
    STOPPED,
    STARTING,
    RUNNING,
    STOPPING,
    ERROR
}

/**
 * 出站路由模式（对齐 FlClash / Clash API 的规则 / 全局 / 直连三模式）
 */
enum class OutboundMode(
    val apiValue: String,
    val label: String,
    val shortLabel: String,
    val summary: String
) {
    RULE("rule", "规则模式", "规则", "国内与局域网直连 · 海外走代理"),
    GLOBAL("global", "全局模式", "全局", "除局域网外全部走代理"),
    DIRECT("direct", "直连模式", "直连", "全部流量直连不走代理");

    fun next(): OutboundMode = when (this) {
        RULE -> GLOBAL
        GLOBAL -> DIRECT
        DIRECT -> RULE
    }

    companion object {
        fun fromValue(raw: String?): OutboundMode {
            val normalized = raw?.trim()?.lowercase().orEmpty()
            return entries.firstOrNull { it.apiValue == normalized || it.name.equals(normalized, ignoreCase = true) }
                ?: RULE
        }
    }
}

/**
 * 分应用分流模式（对应 Android VpnService.Builder 的白名单 / 黑名单能力）
 */
enum class SplitTunnelMode(val label: String) {
    /** 全局模式：仅排除 TVProxy 自身防回环，其余应用全部走代理 */
    GLOBAL("全局代理"),

    /** 白名单模式：仅名单内的应用走代理（addAllowedApplication） */
    WHITELIST("白名单（仅所选走代理）"),

    /** 黑名单模式：名单内的应用绕过代理直连（addDisallowedApplication） */
    BLACKLIST("黑名单（绕过所选直连）")
}

/**
 * 分流配置模型
 */
data class SplitTunnelConfig(
    val mode: SplitTunnelMode = SplitTunnelMode.GLOBAL,
    val packages: Set<String> = emptySet()
)

/**
 * TV 上扫描到的非系统应用信息
 */
data class InstalledAppInfo(
    val packageName: String,
    val label: String
)

/**
 * 代理节点信息（来自 sing-box Clash API /proxies 及 /delay）
 */
data class ProxyNode(
    val name: String,
    val type: String,
    val delayMs: Int? = null,
    val isSelected: Boolean = false,
    val isTesting: Boolean = false
)

/**
 * 代理策略组（对应机场订阅的 proxy-groups 分类，如 节点选择 / 自动选择 / 香港节点 / 流媒体 等）
 */
data class ProxyGroup(
    val name: String,
    val type: String = "Selector",
    val selectedNode: String = "未选择",
    val nodes: List<ProxyNode> = emptyList()
)

/**
 * 实时网速数据（来自 ws://127.0.0.1:9090/traffic）
 */
data class TrafficStats(
    val uploadBytesPerSec: Long = 0L,
    val downloadBytesPerSec: Long = 0L
)

/**
 * 活跃连接与累计流量（来自 ws://127.0.0.1:9090/connections）
 */
data class ConnectionSummary(
    val activeConnections: Int = 0,
    val uploadTotalBytes: Long = 0L,
    val downloadTotalBytes: Long = 0L
)

/**
 * 订阅配置档案（对齐 FlClash 配置卡片：名称、订阅链接、已用/总流量、到期时间、更新时间）
 */
data class SubscriptionProfile(
    val id: String,
    val name: String,
    val url: String = "",
    val usedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val expireEpochSec: Long = 0L,
    val updatedAtMs: Long = 0L,
    val nodeCount: Int = 0
)

/**
 * 外网与常用海外服务连通性检测状态（对标 FlClash 服务状态面板）
 */
enum class ServiceCheckStatus {
    IDLE,
    CHECKING,
    AVAILABLE,
    FAILED
}

data class ServiceCheckResult(
    val id: String,
    val name: String,
    val probeUrl: String,
    val status: ServiceCheckStatus = ServiceCheckStatus.IDLE,
    val latencyMs: Int? = null,
    val region: String = "",
    val detail: String = ""
)

/**
 * 出口 / 入口公网 IP 归属与网络信息（对标 Clash Verge / FlClash IP 信息卡片）
 */
data class IpEndpointInfo(
    val ip: String = "",
    val country: String = "",
    val countryCode: String = "",
    val region: String = "",
    val city: String = "",
    val isp: String = "",
    val org: String = "",
    val asn: String = "",
    val timezone: String = "",
    val error: String = ""
)

data class IpInfoState(
    val isLoading: Boolean = false,
    val exitIp: IpEndpointInfo = IpEndpointInfo(),
    val entryIp: IpEndpointInfo = IpEndpointInfo(),
    val updatedAtMs: Long = 0L
)

/**
 * 实时网速采样点（用于流量统计双曲线图表）
 */
data class TrafficSample(
    val timestampMs: Long,
    val uploadBps: Long,
    val downloadBps: Long
)

/**
 * 顶部状态栏与主屏幕聚合 UI 状态
 */
data class TVProxyUiState(
    val vpnState: VpnState = VpnState.STOPPED,
    val statusMessage: String = "代理未启动",
    val activeGroupName: String = "PROXY",
    val selectedNodeName: String = "未选择",
    val proxyGroups: List<ProxyGroup> = emptyList(),
    val activeProfileName: String = "默认配置",
    val profiles: List<SubscriptionProfile> = emptyList(),
    val activeProfileId: String? = null,
    val outboundMode: OutboundMode = OutboundMode.RULE,
    val nodes: List<ProxyNode> = emptyList(),
    val serviceChecks: List<ServiceCheckResult> = emptyList(),
    val isCheckingServices: Boolean = false,
    val ipInfo: IpInfoState = IpInfoState(),
    val traffic: TrafficStats = TrafficStats(),
    val trafficHistory: List<TrafficSample> = emptyList(),
    val memoryUsageBytes: Long = 0L,
    val connections: ConnectionSummary = ConnectionSummary(),
    val splitTunnelConfig: SplitTunnelConfig = SplitTunnelConfig(),
    val installedApps: List<InstalledAppInfo> = emptyList(),
    val lanServerUrl: String = "",
    val isApiReachable: Boolean = false,
    val isTestingAllDelays: Boolean = false,
    val isSortedByDelay: Boolean = false,
    val hideTimeoutNodes: Boolean = true,
    val isQrDialogVisible: Boolean = false,
    val lastConfigUpdatedAt: Long = 0L
)
