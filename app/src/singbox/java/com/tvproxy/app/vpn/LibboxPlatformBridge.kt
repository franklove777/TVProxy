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
import io.nekohasekai.libbox.InterfaceUpdateListener
import io.nekohasekai.libbox.LocalDNSTransport
import io.nekohasekai.libbox.NetworkInterfaceIterator
import io.nekohasekai.libbox.Notification
import io.nekohasekai.libbox.PlatformInterface
import io.nekohasekai.libbox.StringIterator
import io.nekohasekai.libbox.TunOptions
import io.nekohasekai.libbox.WIFIState
import java.net.InetSocketAddress
import java.net.NetworkInterface

/**
 * sing-box `libbox.aar` 与 Android 原生 `VpnService`（通过 [VpnHostCallback]）之间的桥接层。
 * 仅存在于 `src/singbox` source set 中，避免 `mihomo` flavor 编译时产生 `libbox` 依赖污染。
 *
 * 职责：
 * 1. `openTun(options)`：将 `libbox.TunOptions` 转换为通用 [TunConfig] 并回调宿主创建 TUN 网卡返回 fd。
 * 2. `autoDetectInterfaceControl(fd)`：调用 `VpnService.protect(fd)` 防止内核出站流量回环。
 * 3. `startDefaultInterfaceMonitor` / `closeDefaultInterfaceMonitor`：监听系统默认物理网卡切换。
 * 4. `findConnectionOwner` / `packageNameByUid` / `uidByPackageName`：供内核按应用归属匹配路由规则。
 *
 * 注意：不同主版本的 sing-box `libbox.aar` 在个别可选方法签名上可能略有演进，
 * 若升级 libbox 后出现 `overrides nothing`，按目标 AAR 的 `PlatformInterface` 增删对应方法即可。
 */
class LibboxPlatformBridge(
    private val vpnHost: VpnHostCallback
) : PlatformInterface {

    private val context: Context
        get() = vpnHost.serviceContext

    private val connectivityManager =
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    private var defaultNetworkCallback: ConnectivityManager.NetworkCallback? = null

    override fun usePlatformAutoDetectInterfaceControl(): Boolean = true

    override fun autoDetectInterfaceControl(fd: Int) {
        vpnHost.protectSocket(fd)
    }

    override fun openTun(options: TunOptions): Int {
        val inet4Addresses = buildList {
            val iter = options.inet4Address
            while (iter.hasNext()) {
                val prefix = iter.next()
                add(CidrAddress(prefix.address(), prefix.prefix()))
            }
        }
        val inet6Addresses = buildList {
            val iter = options.inet6Address
            while (iter.hasNext()) {
                val prefix = iter.next()
                add(CidrAddress(prefix.address(), prefix.prefix()))
            }
        }

        val dnsServers = buildList {
            val dns = runCatching { options.dnsServerAddress.value }.getOrNull()
            if (!dns.isNullOrBlank()) add(dns)
        }
        val inet4Routes = buildList {
            val iter = options.inet4RouteAddress
            while (iter.hasNext()) {
                val prefix = iter.next()
                add(CidrAddress(prefix.address(), prefix.prefix()))
            }
        }
        val inet6Routes = buildList {
            val iter = options.inet6RouteAddress
            while (iter.hasNext()) {
                val prefix = iter.next()
                add(CidrAddress(prefix.address(), prefix.prefix()))
            }
        }
        val inet4ExcludeRoutes = buildList {
            val iter = options.inet4RouteExcludeAddress
            while (iter.hasNext()) {
                val prefix = iter.next()
                add(CidrAddress(prefix.address(), prefix.prefix()))
            }
        }

        val tunConfig = TunConfig(
            sessionName = "TVProxy Sing-box TUN",
            mtu = options.mtu,
            inet4Addresses = inet4Addresses,
            inet6Addresses = inet6Addresses,
            autoRoute = options.autoRoute,
            dnsServers = dnsServers,
            inet4Routes = inet4Routes,
            inet6Routes = inet6Routes,
            inet4ExcludeRoutes = inet4ExcludeRoutes
        )
        return vpnHost.openTun(tunConfig)
    }

    override fun writeLog(message: String) {
        Log.d(TAG, message)
    }

    override fun useProcFS(): Boolean {
        // Android 10+ 限制读取 /proc/net，改由 ConnectivityManager.getConnectionOwnerUid 查询
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.Q
    }

    override fun findConnectionOwner(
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

    override fun packageNameByUid(uid: Int): String {
        val packages = context.packageManager.getPackagesForUid(uid)
        return packages?.firstOrNull().orEmpty()
    }

    override fun uidByPackageName(packageName: String): Int {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageUid(
                    packageName,
                    android.content.pm.PackageManager.PackageInfoFlags.of(0L)
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageUid(packageName, 0)
            }
        }.getOrDefault(Process.INVALID_UID)
    }

    override fun startDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                updateDefaultInterface(network, listener)
            }

            override fun onCapabilitiesChanged(
                network: Network,
                networkCapabilities: NetworkCapabilities
            ) {
                updateDefaultInterface(network, listener)
            }

            override fun onLost(network: Network) {
                listener.updateDefaultInterface("", -1, false, false)
            }
        }
        defaultNetworkCallback = callback
        runCatching {
            connectivityManager.registerNetworkCallback(request, callback)
        }.onFailure {
            Log.e(TAG, "Failed to register default interface monitor", it)
        }
    }

    override fun closeDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
        defaultNetworkCallback?.let { cb ->
            runCatching { connectivityManager.unregisterNetworkCallback(cb) }
        }
        defaultNetworkCallback = null
    }

    override fun getInterfaces(): NetworkInterfaceIterator {
        val interfaces = runCatching {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
        }.getOrDefault(emptyList())

        val libboxInterfaces = interfaces.mapNotNull { netIf ->
            runCatching {
                io.nekohasekai.libbox.NetworkInterface().apply {
                    index = netIf.index
                    mtu = netIf.mtu
                    name = netIf.name
                    var flags = 0
                    if (netIf.isUp) flags = flags or OsConstants.IFF_UP or OsConstants.IFF_RUNNING
                    if (netIf.isLoopback) flags = flags or OsConstants.IFF_LOOPBACK
                    if (netIf.isPointToPoint) flags = flags or OsConstants.IFF_POINTOPOINT
                    if (netIf.supportsMulticast()) flags = flags or OsConstants.IFF_MULTICAST
                    this.flags = flags
                }
            }.getOrNull()
        }

        return object : NetworkInterfaceIterator {
            private val iter = libboxInterfaces.iterator()
            override fun hasNext(): Boolean = iter.hasNext()
            override fun next(): io.nekohasekai.libbox.NetworkInterface = iter.next()
        }
    }

    override fun underNetworkExtension(): Boolean = false

    override fun includeAllNetworks(): Boolean = false

    override fun clearDNSCache() = Unit

    override fun readWIFIState(): WIFIState? = null

    override fun localDNSTransport(): LocalDNSTransport? = null

    override fun systemCertificates(): StringIterator {
        return object : StringIterator {
            override fun hasNext(): Boolean = false
            override fun len(): Int = 0
            override fun next(): String = ""
        }
    }

    override fun sendNotification(notification: Notification) {
        Log.i(TAG, "sing-box notification [${notification.title}]: ${notification.body}")
    }

    private fun updateDefaultInterface(network: Network, listener: InterfaceUpdateListener) {
        val linkProperties = connectivityManager.getLinkProperties(network) ?: return
        val interfaceName = linkProperties.interfaceName ?: return
        val interfaceIndex = runCatching {
            NetworkInterface.getByName(interfaceName)?.index ?: -1
        }.getOrDefault(-1)
        val caps = connectivityManager.getNetworkCapabilities(network)
        val isExpensive = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == false
        listener.updateDefaultInterface(interfaceName, interfaceIndex, isExpensive, false)
    }

    companion object {
        private const val TAG = "LibboxPlatformBridge"
    }
}
