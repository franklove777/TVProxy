package com.tvproxy.app

import android.app.Application
import com.tvproxy.app.data.ConfigRepository
import com.tvproxy.app.data.InstalledAppsScanner
import com.tvproxy.app.ui.theme.TVProxyColors
import com.tvproxy.app.ui.theme.TVProxyThemeStorage

/**
 * 全局 Application，负责提供单例配置仓库、应用扫描器，并在首帧绘制前同步本地主题偏好。
 */
class TVProxyApplication : Application() {

    lateinit var configRepository: ConfigRepository
        private set

    lateinit var installedAppsScanner: InstalledAppsScanner
        private set

    override fun onCreate() {
        super.onCreate()
        TVProxyColors.applyMode(TVProxyThemeStorage.load(this))
        configRepository = ConfigRepository(this)
        installedAppsScanner = InstalledAppsScanner(this)
    }
}
