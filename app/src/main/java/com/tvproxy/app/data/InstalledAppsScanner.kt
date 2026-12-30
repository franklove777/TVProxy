package com.tvproxy.app.data

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import com.tvproxy.app.model.InstalledAppInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 读取电视端已安装应用列表，供手机端与电视端分应用分流使用：
 * 1. 合并 `getInstalledApplications`（所有非系统用户应用）与 `LAUNCHER / LEANBACK_LAUNCHER` 可启动应用，
 *    既包含第三方侧载 App，也能覆盖预装但可启动的视频/海外 App（YouTube、Netflix、爱奇艺、B站等），
 *    同时兼容部分国产电视 ROM 限制 `QUERY_ALL_PACKAGES` 的场景。
 */
class InstalledAppsScanner(private val context: Context) {

    suspend fun scanNonSystemApps(): List<InstalledAppInfo> = withContext(Dispatchers.IO) {
        val pm = context.packageManager
        val selfPackage = context.packageName
        val appMap = LinkedHashMap<String, InstalledAppInfo>()

        // 1. 优先扫描所有桌面 / Android TV 可启动应用（不受部分 ROM 屏蔽 getInstalledApplications 影响）
        val launcherCategories = listOf(
            Intent.CATEGORY_LEANBACK_LAUNCHER,
            Intent.CATEGORY_LAUNCHER
        )
        for (category in launcherCategories) {
            val intent = Intent(Intent.ACTION_MAIN).addCategory(category)
            val resolved = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0L))
                } else {
                    @Suppress("DEPRECATION")
                    pm.queryIntentActivities(intent, 0)
                }
            }.getOrDefault(emptyList())

            resolved.forEach { info ->
                val pkg = info.activityInfo?.packageName ?: return@forEach
                if (pkg == selfPackage || appMap.containsKey(pkg)) return@forEach
                val label = runCatching {
                    info.loadLabel(pm)?.toString()?.trim()
                }.getOrNull().orEmpty().ifEmpty { pkg }
                appMap[pkg] = InstalledAppInfo(packageName = pkg, label = label)
            }
        }

        // 2. 补充扫描所有非系统应用（含无桌面图标的第三方工具/后台组件）
        val installedApplications: List<ApplicationInfo> = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getInstalledApplications(PackageManager.ApplicationInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.getInstalledApplications(0)
            }
        }.getOrDefault(emptyList())

        installedApplications.forEach { appInfo ->
            val pkg = appInfo.packageName
            if (pkg == selfPackage || appMap.containsKey(pkg)) return@forEach
            val isSystemApp = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            val isUpdatedSystemApp = (appInfo.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
            if (!isSystemApp && !isUpdatedSystemApp) {
                val label = runCatching {
                    pm.getApplicationLabel(appInfo)?.toString()?.trim()
                }.getOrNull().orEmpty().ifEmpty { pkg }
                appMap[pkg] = InstalledAppInfo(packageName = pkg, label = label)
            }
        }

        appMap.values.sortedBy { it.label.lowercase() }
    }
}
