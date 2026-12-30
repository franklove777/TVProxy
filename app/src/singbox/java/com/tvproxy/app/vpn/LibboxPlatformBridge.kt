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
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.LocalDNSTransport
import io.nekohasekai.libbox.NetworkInterfaceIterator
import io.nekohasekai.libbox.Notification
import io.nekohasekai.libbox.PlatformInterface
import io.nekohasekai.libbox.StringIterator
import io.nekohasekai.libbox.TunOptions
import io.nekohasekai.libbox.WIFIState
import java.net.Inet6Address
import java.net.InetSocketAddress
import java.net.InterfaceAddress
import java.net.NetworkInterface

/**
 * sing-box `libbox.aar` 与 Android 原生 `VpnService`（通过 [VpnHostCallback]）之间的桥接层。
 * 仅存在于 `src/singbox` source set 中，避免 `mihomo` flavor 编译时产生 `libbox` 依赖污染。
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
        // 先同步上报当前活跃物理网卡，确保 sing-box 启动瞬间即可解析默认出站接口
        runCatching {
            connectivityManager.activeNetwork?.let { active ->
                val caps = connectivityManager.getNetworkCapabilities(active)
                if (caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) {
                    updateDefaultInterface(active, listener)
                }
            }
        }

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
        val networkInterfaces = runCatching {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
        }.getOrDefault(emptyList())

        val libboxInterfaces = mutableListOf<io.nekohasekai.libbox.NetworkInterface>()
        val allNetworks = runCatching { connectivityManager.allNetworks }.getOrDefault(emptyArray())

        for (network in allNetworks) {
            runCatching {
                val linkProperties = connectivityManager.getLinkProperties(network) ?: return@runCatching
                val caps = connectivityManager.getNetworkCapabilities(network) ?: return@runCatching
                val ifName = linkProperties.interfaceName ?: return@runCatching
                val netIf = networkInterfaces.find { it.name == ifName } ?: return@runCatching

                val boxIf = io.nekohasekai.libbox.NetworkInterface().apply {
                    name = ifName
                    index = netIf.index
                    mtu = runCatching { netIf.mtu }.getOrDefault(1500)
                    addresses = StringListIterator(
                        netIf.interfaceAddresses.mapNotNull { it.toCidrPrefix() }
                    )
                    dnsServer = StringListIterator(
                        linkProperties.dnsServers.mapNotNull { it.hostAddress }
                    )
                    type = when {
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> Libbox.InterfaceTypeWIFI
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> Libbox.InterfaceTypeCellular
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> Libbox.InterfaceTypeEthernet
                        else -> Libbox.InterfaceTypeOther
                    }
                    var flags = 0
                    if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                        flags = flags or OsConstants.IFF_UP or OsConstants.IFF_RUNNING
                    }
                    if (netIf.isLoopback) flags = flags or OsConstants.IFF_LOOPBACK
                    if (netIf.isPointToPoint) flags = flags or OsConstants.IFF_POINTOPOINT
                    if (netIf.supportsMulticast()) flags = flags or OsConstants.IFF_MULTICAST
                    this.flags = flags
                    metered = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                }
                libboxInterfaces.add(boxIf)
            }
        }

        // 若系统 allNetworks 未返回任何有效接口，降级枚举普通 NetworkInterface
        if (libboxInterfaces.isEmpty()) {
            networkInterfaces.forEach { netIf ->
                runCatching {
                    val boxIf = io.nekohasekai.libbox.NetworkInterface().apply {
                        index = netIf.index
                        mtu = runCatching { netIf.mtu }.getOrDefault(1500)
                        name = netIf.name
                        addresses = StringListIterator(
                            netIf.interfaceAddresses.mapNotNull { it.toCidrPrefix() }
                        )
                        dnsServer = StringListIterator(emptyList())
                        var flags = 0
                        if (netIf.isUp) flags = flags or OsConstants.IFF_UP or OsConstants.IFF_RUNNING
                        if (netIf.isLoopback) flags = flags or OsConstants.IFF_LOOPBACK
                        if (netIf.isPointToPoint) flags = flags or OsConstants.IFF_POINTOPOINT
                        if (netIf.supportsMulticast()) flags = flags or OsConstants.IFF_MULTICAST
                        this.flags = flags
                    }
                    libboxInterfaces.add(boxIf)
                }
            }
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

    override fun systemCertificates(): StringIterator = StringListIterator(emptyList())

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

    private fun InterfaceAddress.toCidrPrefix(): String? {
        val addr = address ?: return null
        val host = if (addr is Inet6Address) {
            runCatching { Inet6Address.getByAddress(addr.address).hostAddress }.getOrNull()
        } else {
            addr.hostAddress
        } ?: return null
        return "$host/$networkPrefixLength"
    }

    private class StringListIterator(private val items: List<String>) : StringIterator {
        private var cursor = 0
        override fun len(): Int = items.size
        override fun hasNext(): Boolean = cursor < items.size
        override fun next(): String = items[cursor++]
    }

    companion object {
        private const val TAG = "LibboxPlatformBridge"
    }
}
