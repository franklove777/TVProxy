package com.tvproxy.app.vpn

import android.content.Context
import android.util.Log
import com.tvproxy.app.core.ProxyKernelController
import com.tvproxy.app.core.VpnHostCallback
import io.nekohasekai.libbox.BoxService
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.SetupOptions
import java.io.File

/**
 * Sing-box flavor 内核生命周期控制器：
 * 负责 `libbox.aar` 的环境初始化、服务启动与安全关闭。
 */
class SingBoxKernelController(
    vpnHost: VpnHostCallback
) : ProxyKernelController {

    override val coreName: String = "Sing-box"

    private val platformBridge = LibboxPlatformBridge(vpnHost)

    @Volatile
    private var boxService: BoxService? = null

    override fun initialize(context: Context) {
        val baseDir = File(context.filesDir, "sing-box").apply { mkdirs() }
        val workingDir = File(baseDir, "work").apply { mkdirs() }
        val tempDir = File(context.cacheDir, "sing-box-tmp").apply { mkdirs() }

        val setupOptions = SetupOptions().apply {
            basePath = baseDir.absolutePath
            workingPath = workingDir.absolutePath
            tempPath = tempDir.absolutePath
            fixAndroidStack = true
        }
        Libbox.setup(setupOptions)
    }

    override fun start(configContent: String) {
        if (boxService != null) {
            Log.d(TAG, "BoxService already running")
            return
        }
        val service = Libbox.newService(configContent, platformBridge)
        service.start()
        boxService = service
    }

    override fun stop() {
        runCatching { boxService?.close() }
            .onFailure { Log.w(TAG, "Error closing BoxService", it) }
        boxService = null
    }

    override fun isRunning(): Boolean = boxService != null

    companion object {
        private const val TAG = "SingBoxKernelController"
    }
}
