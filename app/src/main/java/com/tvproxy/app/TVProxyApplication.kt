package com.tvproxy.app

import android.app.Application
import com.tvproxy.app.data.ConfigRepository
import com.tvproxy.app.data.InstalledAppsScanner

/**
 * 全局 Application，负责提供单例配置仓库与应用扫描器。
 */
class TVProxyApplication : Application() {

    lateinit var configRepository: ConfigRepository
        private set

    lateinit var installedAppsScanner: InstalledAppsScanner
        private set

    override fun onCreate() {
        super.onCreate()
        configRepository = ConfigRepository(this)
        installedAppsScanner = InstalledAppsScanner(this)
    }
}
