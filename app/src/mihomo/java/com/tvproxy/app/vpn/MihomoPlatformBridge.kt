package com.tvproxy.app.vpn

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Process
import android.system.OsConstants
import android.util.Log
import com.tvproxy.app.core.CidrAddress
import com.tvproxy.app.core.TunConfig
import com.tvproxy.app.core.VpnHostCallback
import java.io.File
import java.net.InetSocketAddress

/**
 * Mihomo 核心库与 Android 原生 `VpnService`（通过 [VpnHostCallback]）之间的平台桥接层。
 * 仅存在于 `src/mihomo` source set 中，与 `src/singbox` 的 `LibboxPlatformBridge` 完全隔离。
 *
 * 职责：
 * 1. `openTunInterface`：向宿主申请建立 Android TUN 虚拟网卡并返回原生 fd，供 Mihomo TUN 栈接管。
 * 2. `protectSocket`：将 `VpnService.protect(fd)` 暴露给 Mihomo 核心，防止出站流量回环。
 * 3. `startDefaultNetworkMonitor` / `stopDefaultNetworkMonitor`：追踪系统底层物理网卡与 DNS 变化。
 * 4. `findConnectionOwnerUid` / `packageNameByUid`：支持 Android 10+ 进程/应用维度路由归属查询。
 */
class MihomoPlatformBridge(
    private val vpnHost: VpnHostCallback
) {

    private val context: Context
        get() = vpnHost.serviceContext

    private val connectivityManager =
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    private var defaultNetworkCallback: ConnectivityManager.NetworkCallback? = null

    @Volatile
    var currentDefaultInterface: String = ""
        private set

    @Volatile
    var currentUpstreamDns: List<String> = emptyList()
        private set

    fun protectSocket(fd: Int): Boolean {
        return vpnHost.protectSocket(fd)
    }

    /**
     * 为 Mihomo TUN 栈建立 Android TUN 虚拟网卡，默认排除常见局域网私有网段以保障手机扫码配置页直连可达。
     */
    fun openTunInterface(
        mtu: Int = DEFAULT_MTU,
        gatewayAddress: String = DEFAULT_TUN_IPV4,
        gatewayPrefix: Int = DEFAULT_TUN_PREFIX,
        dnsServer: String = DEFAULT_TUN_DNS
    ): Int {
        val tunConfig = TunConfig(
            sessionName = "TVProxy Mihomo TUN",
            mtu = mtu,
            inet4Addresses = listOf(CidrAddress(gatewayAddress, gatewayPrefix)),
            autoRoute = true,
            dnsServers = listOf(dnsServer),
            inet4Routes = listOf(CidrAddress("0.0.0.0", 0)),
            inet4ExcludeRoutes = listOf(
                CidrAddress("10.0.0.0", 8),
                CidrAddress("172.16.0.0", 12),
                CidrAddress("192.168.0.0", 16)
            )
        )
        return vpnHost.openTun(tunConfig)
    }

    fun startDefaultNetworkMonitor(onNetworkChanged: (interfaceName: String, dnsServers: List<String>) -> Unit = { _, _ -> }) {
        stopDefaultNetworkMonitor()
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                updateNetworkInfo(network, onNetworkChanged)
            }

            override fun onCapabilitiesChanged(
                network: Network,
                networkCapabilities: NetworkCapabilities
            ) {
                updateNetworkInfo(network, onNetworkChanged)
            }

            override fun onLost(network: Network) {
                currentDefaultInterface = ""
                currentUpstreamDns = emptyList()
                onNetworkChanged("", emptyList())
            }
        }
        defaultNetworkCallback = callback
        runCatching {
            connectivityManager.registerNetworkCallback(request, callback)
        }.onFailure {
            Log.e(TAG, "Failed to register Mihomo default network monitor", it)
        }
    }

    fun stopDefaultNetworkMonitor() {
        defaultNetworkCallback?.let { cb ->
            runCatching { connectivityManager.unregisterNetworkCallback(cb) }
        }
        defaultNetworkCallback = null
    }

    fun findConnectionOwnerUid(
        ipProtocol: Int,
        sourceAddress: String,
        sourcePort: Int,
        destinationAddress: String,
        destinationPort: Int
    ): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return Process.INVALID_UID
        }
        return runCatching {
            val protocol = when (ipProtocol) {
                6 -> OsConstants.IPPROTO_TCP
                17 -> OsConstants.IPPROTO_UDP
                else -> ipProtocol
            }
            connectivityManager.getConnectionOwnerUid(
                protocol,
                InetSocketAddress(sourceAddress, sourcePort),
                InetSocketAddress(destinationAddress, destinationPort)
            )
        }.getOrDefault(Process.INVALID_UID)
    }

    fun packageNameByUid(uid: Int): String {
        return context.packageManager.getPackagesForUid(uid)?.firstOrNull().orEmpty()
    }

    private fun updateNetworkInfo(
        network: Network,
        onNetworkChanged: (String, List<String>) -> Unit
    ) {
        val linkProperties = connectivityManager.getLinkProperties(network) ?: return
        val iface = linkProperties.interfaceName.orEmpty()
        val dnsList = linkProperties.dnsServers.mapNotNull { it.hostAddress }
        currentDefaultInterface = iface
        currentUpstreamDns = dnsList
        onNetworkChanged(iface, dnsList)
    }

    companion object {
        private const val TAG = "MihomoPlatformBridge"
        const val DEFAULT_MTU = 9000
        const val DEFAULT_TUN_IPV4 = "172.19.0.1"
        const val DEFAULT_TUN_PREFIX = 30
        const val DEFAULT_TUN_DNS = "172.19.0.2"
    }
}

/**
 * Mihomo 核心库绑定适配层：
 * 对接放置于 `app/src/mihomo/libs/` 下的 Mihomo Android AAR（如 `mihomo.aar` / `libclash.aar`）。
 *
 * 说明：
 * - 不同社区构建的 Mihomo Android AAR 暴露的包名可能不同（如 `com.metacubex.mihomo.Mihomo`、
 *   `mihomo.Mihomo` 或 `com.github.kr328.clash.core.Clash`）。
 * - 默认通过运行时检测并调用常见 gomobile/JNI 入口，确保未放入自定义 AAR 前 `mihomo` flavor 也可顺利通过编译检查；
 *   放入目标 AAR 后，可按实际 AAR 的类签名直接替换为强类型静态调用。
 */
internal object MihomoCoreBinding {

    private const val TAG = "MihomoCoreBinding"

    private val CANDIDATE_ENTRY_CLASSES = listOf(
        "com.metacubex.mihomo.Mihomo",
        "mihomo.Mihomo",
        "com.github.kr328.clash.core.Clash"
    )

    @Volatile
    private var resolvedClass: Class<*>? = null

    fun initHomeDir(homeDir: File) {
        val clazz = resolveCoreClass() ?: return
        invokeOptionalStatic(clazz, "setup", arrayOf(String::class.java), arrayOf(homeDir.absolutePath))
            || invokeOptionalStatic(clazz, "setHomeDir", arrayOf(String::class.java), arrayOf(homeDir.absolutePath))
    }

    fun startCore(
        homeDir: File,
        configFile: File,
        tunFd: Int,
        bridge: MihomoPlatformBridge
    ) {
        val clazz = resolveCoreClass()
            ?: throw IllegalStateException(
                "未检测到 Mihomo 核心库，请将 mihomo.aar（或 libclash.aar）放入 app/src/mihomo/libs/ 并重新编译 mihomo flavor"
            )

        // 优先尝试 gomobile 常见签名: start(homeDir, configPath, tunFd) 或 startTun(fd, homeDir, configPath)
        val started = invokeOptionalStatic(
            clazz,
            "start",
            arrayOf(String::class.java, String::class.java, Int::class.javaPrimitiveType!!),
            arrayOf(homeDir.absolutePath, configFile.absolutePath, tunFd)
        ) || invokeOptionalStatic(
            clazz,
            "startTun",
            arrayOf(Int::class.javaPrimitiveType!!, String::class.java, String::class.java),
            arrayOf(tunFd, homeDir.absolutePath, configFile.absolutePath)
        ) || invokeOptionalStatic(
            clazz,
            "start",
            arrayOf(String::class.java),
            arrayOf(configFile.absolutePath)
        )

        if (!started) {
            throw IllegalStateException(
                "已找到 Mihomo 类 ${clazz.name}，但入口方法签名不匹配；请按 app/src/mihomo/libs/ 中的 AAR 签名更新 MihomoCoreBinding.startCore()"
            )
        }
        Log.i(TAG, "Started Mihomo core via ${clazz.name}, tunFd=$tunFd, iface=${bridge.currentDefaultInterface}")
    }

    fun stopCore() {
        val clazz = resolvedClass ?: resolveCoreClass() ?: return
        val stopped = invokeOptionalStatic(clazz, "stop", emptyArray(), emptyArray())
            || invokeOptionalStatic(clazz, "stopTun", emptyArray(), emptyArray())
            || invokeOptionalStatic(clazz, "shutdown", emptyArray(), emptyArray())
        if (!stopped) {
            Log.w(TAG, "No matching stop/stopTun/shutdown method found on ${clazz.name}")
        }
    }

    private fun resolveCoreClass(): Class<*>? {
        resolvedClass?.let { return it }
        for (className in CANDIDATE_ENTRY_CLASSES) {
            val found = runCatching { Class.forName(className) }.getOrNull()
            if (found != null) {
                resolvedClass = found
                return found
            }
        }
        return null
    }

    private fun invokeOptionalStatic(
        clazz: Class<*>,
        methodName: String,
        paramTypes: Array<Class<*>>,
        args: Array<Any>
    ): Boolean {
        val method = runCatching { clazz.getMethod(methodName, *paramTypes) }.getOrNull()
            ?: return false
        method.invoke(null, *args)
        return true
    }
}
