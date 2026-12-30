package com.tvproxy.app.vpn

import android.content.Context
import android.util.Log
import com.tvproxy.app.core.ProxyKernelController
import com.tvproxy.app.core.VpnHostCallback
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Mihomo flavor 内核生命周期控制器：
 * 负责管理 Mihomo 工作目录、落盘 `config.yaml`、申请 TUN fd 并驱动 [MihomoCoreBinding] 启停。
 */
class MihomoKernelController(
    vpnHost: VpnHostCallback
) : ProxyKernelController {

    override val coreName: String = "Mihomo"

    private val platformBridge = MihomoPlatformBridge(vpnHost)
    private val running = AtomicBoolean(false)

    private lateinit var homeDir: File
    private lateinit var configFile: File

    override fun initialize(context: Context) {
        homeDir = File(context.filesDir, "mihomo").apply { mkdirs() }
        configFile = File(homeDir, "config.yaml")
        runCatching {
            MihomoCoreBinding.initHomeDir(homeDir)
        }.onFailure {
            Log.w(TAG, "MihomoCoreBinding.initHomeDir skipped or failed", it)
        }
    }

    override fun start(configContent: String) {
        if (running.get()) {
            Log.d(TAG, "Mihomo kernel already running")
            return
        }
        if (!::homeDir.isInitialized) {
            throw IllegalStateException("MihomoKernelController 尚未调用 initialize()")
        }

        configFile.writeText(configContent, Charsets.UTF_8)
        platformBridge.startDefaultNetworkMonitor()

        try {
            val tunFd = platformBridge.openTunInterface()
            MihomoCoreBinding.startCore(
                homeDir = homeDir,
                configFile = configFile,
                tunFd = tunFd,
                bridge = platformBridge
            )
            running.set(true)
        } catch (e: Throwable) {
            platformBridge.stopDefaultNetworkMonitor()
            runCatching { MihomoCoreBinding.stopCore() }
            running.set(false)
            throw e
        }
    }

    override fun stop() {
        if (running.getAndSet(false)) {
            runCatching { MihomoCoreBinding.stopCore() }
                .onFailure { Log.w(TAG, "Error stopping Mihomo core", it) }
        }
        platformBridge.stopDefaultNetworkMonitor()
    }

    override fun isRunning(): Boolean = running.get()

    companion object {
        private const val TAG = "MihomoKernelController"
    }
}
