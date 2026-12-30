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
import com.tvproxy.app.data.ConfigRepository
import com.tvproxy.app.model.SplitTunnelConfig
import com.tvproxy.app.model.SplitTunnelMode
import com.tvproxy.app.model.VpnState
import io.nekohasekai.libbox.BoxService
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.SetupOptions
import io.nekohasekai.libbox.TunOptions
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
import java.io.File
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
 * 安卓原生 VpnService 实现：
 * 1. 管理前台保活通知（适配 Android 8+ 通知渠道及 Android 14+ foregroundServiceType）。
 * 2. 驱动 sing-box (libbox.aar) 核心的启动、重启热重载与停止。
 * 3. 在建立 TUN 虚拟网卡时，根据手机端传来的白名单/黑名单应用分流规则，
 *    调用原生 `addAllowedApplication` 或 `addDisallowedApplication`。
 */
class TVProxyVpnService : VpnService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lifecycleMutex = Mutex()

    private lateinit var configRepository: ConfigRepository
    private lateinit var platformBridge: LibboxPlatformBridge

    private var boxService: BoxService? = null
    private var tunInterface: ParcelFileDescriptor? = null

    override fun onCreate() {
        super.onCreate()
        configRepository = (application as TVProxyApplication).configRepository
        platformBridge = LibboxPlatformBridge(this)
        createNotificationChannel()
        initLibboxEnvironment()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                promoteToForeground("正在启动 sing-box 内核...")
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
        }
        return START_STICKY
    }

    override fun onRevoke() {
        Log.w(TAG, "VPN permission revoked by system")
        serviceScope.launch { stopTunnelInternal(stopSelfAfter = true) }
        super.onRevoke()
    }

    override fun onDestroy() {
        serviceScope.launch { stopTunnelInternal(stopSelfAfter = false) }
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun initLibboxEnvironment() {
        val baseDir = File(filesDir, "sing-box").apply { mkdirs() }
        val workingDir = File(baseDir, "work").apply { mkdirs() }
        val tempDir = File(cacheDir, "sing-box-tmp").apply { mkdirs() }

        runCatching {
            val setupOptions = SetupOptions().apply {
                basePath = baseDir.absolutePath
                workingPath = workingDir.absolutePath
                tempPath = tempDir.absolutePath
                fixAndroidStack = true
            }
            Libbox.setup(setupOptions)
        }.onFailure {
            Log.e(TAG, "Libbox.setup failed", it)
        }
    }

    private suspend fun startTunnelInternal() = lifecycleMutex.withLock {
        if (boxService != null) {
            Log.d(TAG, "sing-box service already running")
            return
        }

        VpnStateHolder.update(VpnState.STARTING, "正在初始化 TUN 网卡与内核...")
        runCatching {
            val configJson = configRepository.getEffectiveSingBoxConfig()
            val service = Libbox.newService(configJson, platformBridge)
            service.start()
            boxService = service

            val splitConfig = configRepository.splitTunnelConfig.value
            val summary = "运行中 · ${splitConfig.mode.label}"
            VpnStateHolder.update(VpnState.RUNNING, summary)
            updateForegroundNotification("TVProxy 已连接", summary)
            Log.i(TAG, "sing-box VPN started successfully")
        }.onFailure { error ->
            Log.e(TAG, "Failed to start sing-box VPN", error)
            closeResourcesSafely()
            VpnStateHolder.update(
                VpnState.ERROR,
                "启动失败: ${error.localizedMessage ?: "请检查 sing-box 配置"}"
            )
            stopForegroundCompat()
            stopSelf()
        }
    }

    private suspend fun stopTunnelInternal(stopSelfAfter: Boolean) = lifecycleMutex.withLock {
        VpnStateHolder.update(VpnState.STOPPING, "正在断开代理...")
        closeResourcesSafely()
        VpnStateHolder.update(VpnState.STOPPED, "代理已停止")
        if (stopSelfAfter) {
            stopForegroundCompat()
            stopSelf()
        }
    }

    private fun closeResourcesSafely() {
        runCatching { boxService?.close() }.onFailure { Log.w(TAG, "Error closing BoxService", it) }
        boxService = null
        runCatching { tunInterface?.close() }.onFailure { Log.w(TAG, "Error closing TUN fd", it) }
        tunInterface = null
    }

    /**
     * 被 [LibboxPlatformBridge.openTun] 回调：
     * 根据内核下发的 [TunOptions] + 手机端下发的分流名单构造 `VpnService.Builder` 并建立 TUN 网卡。
     */
    internal fun openTunInterface(options: TunOptions): Int {
        if (prepare(this) != null) {
            throw IllegalStateException("系统尚未授予 VPN 权限，请先在 TV 主界面授权")
        }

        val builder = Builder()
            .setSession("TVProxy sing-box TUN")
            .setMtu(options.mtu.takeIf { it > 0 } ?: DEFAULT_MTU)

        // 1. 写入 IPv4 / IPv6 TUN 网卡地址
        val inet4Addresses = options.inet4Address
        while (inet4Addresses.hasNext()) {
            val prefix = inet4Addresses.next()
            builder.addAddress(prefix.address(), prefix.prefix())
        }
        val inet6Addresses = options.inet6Address
        while (inet6Addresses.hasNext()) {
            val prefix = inet6Addresses.next()
            builder.addAddress(prefix.address(), prefix.prefix())
        }

        // 2. 配置路由表（支持 auto_route 以及排除局域网网段）
        if (options.autoRoute) {
            val dnsServer = runCatching { options.dnsServerAddress.value }.getOrNull()
            if (!dnsServer.isNullOrBlank()) {
                builder.addDnsServer(dnsServer)
            }

            val inet4Routes = options.inet4RouteAddress
            var hasExplicitV4Route = false
            while (inet4Routes.hasNext()) {
                val prefix = inet4Routes.next()
                builder.addRoute(prefix.address(), prefix.prefix())
                hasExplicitV4Route = true
            }
            if (!hasExplicitV4Route) {
                builder.addRoute("0.0.0.0", 0)
            }

            val inet6Routes = options.inet6RouteAddress
            while (inet6Routes.hasNext()) {
                val prefix = inet6Routes.next()
                builder.addRoute(prefix.address(), prefix.prefix())
            }

            // Android 13+ 支持显式排除路由，确保局域网 HTTP 控制台始终直连可达
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val excludeV4 = options.inet4RouteExcludeAddress
                while (excludeV4.hasNext()) {
                    val prefix = excludeV4.next()
                    builder.excludeRoute(
                        IpPrefix(InetAddress.getByName(prefix.address()), prefix.prefix())
                    )
                }
            }
        }

        // 3. 绑定分应用分流策略（核心要求：addAllowedApplication / addDisallowedApplication）
        val splitConfig = configRepository.splitTunnelConfig.value
        applySplitTunnelRules(builder, splitConfig)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setMetered(false)
        }

        val pfd = builder.establish()
            ?: throw IllegalStateException("VpnService.Builder.establish() 返回 null，无法创建 TUN 网卡")

        tunInterface?.close()
        tunInterface = pfd
        Log.i(TAG, "TUN established fd=${pfd.fd}, mode=${splitConfig.mode}, pkgs=${splitConfig.packages.size}")
        return pfd.fd
    }

    /**
     * 将白名单/黑名单分流规则应用到原生 Android `VpnService.Builder`：
     * - [SplitTunnelMode.WHITELIST]：调用 `addAllowedApplication`，仅列表内应用走代理。
     * - [SplitTunnelMode.BLACKLIST]：先排除自身防回环，再对列表内应用调用 `addDisallowedApplication` 直连。
     * - [SplitTunnelMode.GLOBAL]：仅调用 `addDisallowedApplication(packageName)` 排除自身防回环。
     */
    private fun applySplitTunnelRules(builder: Builder, splitConfig: SplitTunnelConfig) {
        val selfPkg = packageName
        when (splitConfig.mode) {
            SplitTunnelMode.WHITELIST -> {
                val validAllowed = splitConfig.packages
                    .filter { it != selfPkg && isPackageInstalled(it) }

                if (validAllowed.isEmpty()) {
                    // 若白名单为空，降级为仅排除自身，避免系统把自身回环或无有效目标
                    Log.w(TAG, "Whitelist is empty; falling back to disallowing self only")
                    runCatching { builder.addDisallowedApplication(selfPkg) }
                } else {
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
                // 必须排除自身，避免 sing-box 代理及本地 8080 HTTP 服务陷入流量回环
                runCatching { builder.addDisallowedApplication(selfPkg) }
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
                runCatching { builder.addDisallowedApplication(selfPkg) }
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
            if (VpnStateHolder.state.value == VpnState.RUNNING) {
                val intent = Intent(context, TVProxyVpnService::class.java).apply {
                    action = ACTION_RELOAD
                }
                ContextCompat.startForegroundService(context, intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, TVProxyVpnService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }
}
