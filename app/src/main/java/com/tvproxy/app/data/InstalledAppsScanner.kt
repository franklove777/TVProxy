package com.tvproxy.app.data

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import com.tvproxy.app.model.InstalledAppInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * App 启动时读取设备上已安装的非系统应用列表，供局域网手机端配置分流名单。
 */
class InstalledAppsScanner(private val context: Context) {

    suspend fun scanNonSystemApps(): List<InstalledAppInfo> = withContext(Dispatchers.IO) {
        val pm = context.packageManager
        val selfPackage = context.packageName

        val installedApplications: List<ApplicationInfo> =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getInstalledApplications(PackageManager.ApplicationInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.getInstalledApplications(0)
            }

        installedApplications
            .asSequence()
            .filter { appInfo ->
                val isSystemApp = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                val isUpdatedSystemApp =
                    (appInfo.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
                // 仅保留非系统应用（且排除 TVProxy 自身避免分流回环）
                !isSystemApp && !isUpdatedSystemApp && appInfo.packageName != selfPackage
            }
            .map { appInfo ->
                val label = runCatching {
                    pm.getApplicationLabel(appInfo)?.toString()?.trim()
                }.getOrNull().orEmpty().ifEmpty { appInfo.packageName }

                InstalledAppInfo(
                    packageName = appInfo.packageName,
                    label = label
                )
            }
            .distinctBy { it.packageName }
            .sortedBy { it.label.lowercase() }
            .toList()
    }
}
