package com.tvproxy.app.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.IpPrefix
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.tvproxy.app.MainActivity
import com.tvproxy.app.R
import com.tvproxy.app.TVProxyApplication
import com.tvproxy.app.core.CoreKernelProvider
import com.tvproxy.app.core.ProxyKernelController
import com.tvproxy.app.core.TunConfig
import com.tvproxy.app.core.VpnHostCallback
import com.tvproxy.app.data.ConfigRepository
import com.tvproxy.app.model.SplitTunnelConfig
import com.tvproxy.app.model.SplitTunnelMode
import com.tvproxy.app.model.VpnState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.net.InetAddress

/**
 * 全局 VPN 状态持有器，方便 ViewModel 与局域网 HTTP 服务实时观察服务状态。
 */
object VpnStateHolder {
    private val _state = MutableStateFlow(VpnState.STOPPED)
    val state: StateFlow<VpnState> = _state.asStateFlow()

    private val _message = MutableStateFlow("代理未启动")
    val message: StateFlow<String> = _message.asStateFlow()

    internal fun update(newState: VpnState, message: String) {
        _state.value = newState
        _message.value = message
    }
}

/**
 * 安卓原生 VpnService 公共壳实现（内核无关）：
 * 1. 管理前台保活通知（适配 Android 8+ 通知渠道及 Android 14+ foregroundServiceType）。
 * 2. 通过 [CoreKernelProvider] 获取当前 flavor 对应的 [ProxyKernelController]（Sing-box 或 Mihomo），
 *    负责驱动内核的初始化、启动、热重载与停止。
 * 3. 实现 [VpnHostCallback]，根据内核桥接层传入的 [TunConfig] 以及手机端下发的白名单/黑名单分流规则，
 *    调用原生 `addAllowedApplication` 或 `addDisallowedApplication` 建立 TUN 虚拟网卡。
 */
class TVProxyVpnService : VpnService(), VpnHostCallback {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lifecycleMutex = Mutex()

    private lateinit var configRepository: ConfigRepository
    private lateinit var kernelController: ProxyKernelController

    private var tunInterface: ParcelFileDescriptor? = null

    override val serviceContext: Context
        get() = this

    override fun onCreate() {
        super.onCreate()
        configRepository = (application as TVProxyApplication).configRepository
        kernelController = CoreKernelProvider.createKernelController(this)
        createNotificationChannel()
        runCatching {
            kernelController.initialize(this)
        }.onFailure {
            Log.e(TAG, "Failed to initialize ${kernelController.coreName} kernel", it)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                promoteToForeground("正在启动 ${kernelController.coreName} 内核...")
                serviceScope.launch { startTunnelInternal() }
            }

            ACTION_RELOAD -> {
                if (VpnStateHolder.state.value == VpnState.RUNNING) {
                    promoteToForeground("正在热重载配置与分流名单...")
                    serviceScope.launch {
                        stopTunnelInternal(stopSelfAfter = false)
                        startTunnelInternal()
                    }
                }
            }

            ACTION_STOP -> {
                serviceScope.launch { stopTunnelInternal(stopSelfAfter = true) }
            }

            null -> {
                // 系统异常拉起（无 ACTION）时不保持空壳前台服务
                stopSelf()
                return START_NOT_STICKY
            }
        }
        return START_NOT_STICKY
    }

    override fun onRevoke() {
        Log.w(TAG, "VPN permission revoked by system")
        serviceScope.launch { stopTunnelInternal(stopSelfAfter = true) }
        super.onRevoke()
    }

    override fun onDestroy() {
        // 先取消协程再同步释放内核与 TUN fd，避免异步 stop 被 cancel 掉造成泄漏；
        // 若当前为 ERROR 状态，保留具体错误文案以便用户在电视/手机端看到失败原因
        serviceScope.cancel()
        closeResourcesSafely()
        val currentState = VpnStateHolder.state.value
        if (currentState != VpnState.STOPPED && currentState != VpnState.ERROR) {
            VpnStateHolder.update(VpnState.STOPPED, "代理已停止")
        }
        super.onDestroy()
    }

    private suspend fun startTunnelInternal() {
        lifecycleMutex.withLock {
            if (kernelController.isRunning()) {
                Log.d(TAG, "${kernelController.coreName} kernel already running")
                return
            }

            VpnStateHolder.update(
                VpnState.STARTING,
                "正在初始化 TUN 网卡与 ${kernelController.coreName} 内核..."
            )
            runCatching {
                val effectiveConfig = configRepository.getEffectiveConfig()
                kernelController.start(effectiveConfig)

                val outboundMode = configRepository.outboundMode.value
                val summary = "${kernelController.coreName} 运行中 · ${outboundMode.label}"
                VpnStateHolder.update(VpnState.RUNNING, summary)
                updateForegroundNotification("TVProxy 已连接", summary)
                Log.i(TAG, "${kernelController.coreName} VPN started successfully")
            }.onFailure { error ->
                Log.e(TAG, "Failed to start ${kernelController.coreName} VPN", error)
                closeResourcesSafely()
                VpnStateHolder.update(
                    VpnState.ERROR,
                    "启动失败: ${error.localizedMessage ?: "请检查 ${kernelController.coreName} 配置"}"
                )
                stopForegroundCompat()
                stopSelf()
            }
        }
    }

    private suspend fun stopTunnelInternal(stopSelfAfter: Boolean) {
        lifecycleMutex.withLock {
            VpnStateHolder.update(VpnState.STOPPING, "正在断开代理...")
            closeResourcesSafely()
            VpnStateHolder.update(VpnState.STOPPED, "代理已停止")
            if (stopSelfAfter) {
                stopForegroundCompat()
                stopSelf()
            }
        }
    }

    private fun closeResourcesSafely() {
        runCatching { kernelController.stop() }
            .onFailure { Log.w(TAG, "Error stopping ${kernelController.coreName} kernel", it) }
        runCatching { tunInterface?.close() }
            .onFailure { Log.w(TAG, "Error closing TUN fd", it) }
        tunInterface = null
    }

    override fun isVpnPrepared(): Boolean = prepare(this) == null

    override fun protectSocket(fd: Int): Boolean {
        val protected = protect(fd)
        if (!protected) {
            Log.w(TAG, "VpnService.protect(fd=$fd) returned false")
        }
        return protected
    }

    /**
     * 被当前 flavor 的内核桥接层回调：
     * 根据内核下发的 [TunConfig] + 手机端下发的分流名单构造 `VpnService.Builder` 并建立 TUN 网卡。
     */
    override fun openTun(config: TunConfig): Int {
        if (!isVpnPrepared()) {
            throw IllegalStateException("系统尚未授予 VPN 权限，请先在 TV 主界面授权")
        }

        val builder = Builder()
            .setSession(config.sessionName)
            .setMtu(config.mtu.takeIf { it > 0 } ?: DEFAULT_MTU)

        // 1. 写入 IPv4 / IPv6 TUN 网卡地址（兜底默认 172.19.0.1/30 防止空地址导致 establish 失败）
        if (config.inet4Addresses.isEmpty() && config.inet6Addresses.isEmpty()) {
            builder.addAddress("172.19.0.1", 30)
        } else {
            config.inet4Addresses.forEach { prefix ->
                builder.addAddress(prefix.address, prefix.prefixLength)
            }
            config.inet6Addresses.forEach { prefix ->
                builder.addAddress(prefix.address, prefix.prefixLength)
            }
        }

        // 2. 配置路由表（支持 autoRoute、DNS 以及排除局域网网段）
        if (config.autoRoute) {
            config.dnsServers.filter { it.isNotBlank() }.forEach { dns ->
                builder.addDnsServer(dns)
            }

            if (config.inet4Routes.isEmpty()) {
                builder.addRoute("0.0.0.0", 0)
            } else {
                config.inet4Routes.forEach { route ->
                    builder.addRoute(route.address, route.prefixLength)
                }
            }

            config.inet6Routes.forEach { route ->
                builder.addRoute(route.address, route.prefixLength)
            }

            // Android 13+ 支持显式排除路由，确保局域网 HTTP 控制台始终直连可达
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                config.inet4ExcludeRoutes.forEach { exclude ->
                    runCatching {
                        builder.excludeRoute(
                            IpPrefix(InetAddress.getByName(exclude.address), exclude.prefixLength)
                        )
                    }.onFailure {
                        Log.w(TAG, "excludeRoute failed for ${exclude.address}/${exclude.prefixLength}", it)
                    }
                }
            }
        }

        // 3. 绑定分应用分流策略（addAllowedApplication / addDisallowedApplication）
        val splitConfig = configRepository.splitTunnelConfig.value
        applySplitTunnelRules(builder, splitConfig)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setMetered(false)
        }

        val pfd = builder.establish()
            ?: throw IllegalStateException("VpnService.Builder.establish() 返回 null，无法创建 TUN 网卡")

        tunInterface?.close()
        tunInterface = pfd
        Log.i(
            TAG,
            "TUN established core=${kernelController.coreName}, fd=${pfd.fd}, mode=${splitConfig.mode}, pkgs=${splitConfig.packages.size}"
        )
        return pfd.fd
    }

    /**
     * 将白名单/黑名单分流规则应用到原生 Android `VpnService.Builder`：
     * - [SplitTunnelMode.WHITELIST]：自身与列表内应用调用 `addAllowedApplication` 走代理；列表为空时不做过滤。
     * - [SplitTunnelMode.BLACKLIST]：对列表内应用调用 `addDisallowedApplication` 直连，其余应用（含自身）走代理。
     * - [SplitTunnelMode.GLOBAL]：不做应用过滤，全部流量（含自身）走代理。
     *
     * 注意：不能把自身包名加入 `addDisallowedApplication`，否则本应用的连通性探测、订阅拉取都会绕过代理直连；
     * 内核出站 socket 已由平台桥接层通过 `VpnService.protect(fd)` 保护，不会产生流量回环。
     */
    private fun applySplitTunnelRules(builder: Builder, splitConfig: SplitTunnelConfig) {
        val selfPkg = packageName
        when (splitConfig.mode) {
            SplitTunnelMode.WHITELIST -> {
                val validAllowed = splitConfig.packages
                    .filter { it != selfPkg && isPackageInstalled(it) }

                if (validAllowed.isEmpty()) {
                    Log.w(TAG, "Whitelist is empty; falling back to global proxy without app filter")
                } else {
                    runCatching {
                        builder.addAllowedApplication(selfPkg)
                    }.onFailure {
                        Log.w(TAG, "addAllowedApplication failed for $selfPkg", it)
                    }
                    validAllowed.forEach { pkg ->
                        runCatching {
                            builder.addAllowedApplication(pkg)
                        }.onFailure {
                            Log.w(TAG, "addAllowedApplication failed for $pkg", it)
                        }
                    }
                }
            }

            SplitTunnelMode.BLACKLIST -> {
                splitConfig.packages
                    .filter { it != selfPkg && isPackageInstalled(it) }
                    .forEach { pkg ->
                        runCatching {
                            builder.addDisallowedApplication(pkg)
                        }.onFailure {
                            Log.w(TAG, "addDisallowedApplication failed for $pkg", it)
                        }
                    }
            }

            SplitTunnelMode.GLOBAL -> {
                // 不添加任何应用过滤
            }
        }
    }

    private fun isPackageInstalled(pkg: String): Boolean {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                packageManager.getPackageInfo(pkg, 0)
            }
            true
        }.getOrDefault(false)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                NOTIFICATION_CHANNEL_ID,
                getString(R.string.vpn_notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.vpn_notification_channel_desc)
                setShowBadge(false)
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(title: String, content: String): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, TVProxyVpnService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_vpn_notification)
            .setContentTitle(title)
            .setContentText(content)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openAppIntent)
            .addAction(0, "断开代理", stopIntent)
            .build()
    }

    private fun promoteToForeground(statusText: String) {
        val notification = buildNotification("TVProxy 正在运行", statusText)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateForegroundNotification(title: String, content: String) {
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildNotification(title, content))
    }

    private fun stopForegroundCompat() {
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    companion object {
        private const val TAG = "TVProxyVpnService"
        private const val NOTIFICATION_CHANNEL_ID = "tvproxy_vpn_keepalive"
        private const val NOTIFICATION_ID = 1001
        private const val DEFAULT_MTU = 9000

        const val ACTION_START = "com.tvproxy.app.action.VPN_START"
        const val ACTION_STOP = "com.tvproxy.app.action.VPN_STOP"
        const val ACTION_RELOAD = "com.tvproxy.app.action.VPN_RELOAD"

        fun start(context: Context) {
            val intent = Intent(context, TVProxyVpnService::class.java).apply {
                action = ACTION_START
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun reloadIfRunning(context: Context) {
            if (VpnStateHolder.state.value != VpnState.RUNNING) return
            runCatching {
                val intent = Intent(context, TVProxyVpnService::class.java).apply {
                    action = ACTION_RELOAD
                }
                // 服务已在前台运行，直接 startService 即可，避免 Android 12+ 后台启动前台服务受限
                context.startService(intent)
            }.onFailure {
                Log.w(TAG, "reloadIfRunning failed", it)
            }
        }

        fun stop(context: Context) {
            runCatching {
                val intent = Intent(context, TVProxyVpnService::class.java).apply {
                    action = ACTION_STOP
                }
                context.startService(intent)
            }.onFailure {
                Log.w(TAG, "stop service failed", it)
            }
        }
    }
}
