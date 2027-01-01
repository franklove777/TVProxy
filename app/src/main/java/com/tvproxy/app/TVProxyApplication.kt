package com.tvproxy.app

import android.app.Application
import android.util.Log
import com.tvproxy.app.data.ConfigRepository
import com.tvproxy.app.data.InstalledAppsScanner
import com.tvproxy.app.ui.theme.TVProxyColors
import com.tvproxy.app.ui.theme.TVProxyThemeStorage
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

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
        installCrashRecorder()
        TVProxyColors.applyMode(TVProxyThemeStorage.load(this))
        configRepository = ConfigRepository(this)
        installedAppsScanner = InstalledAppsScanner(this)
    }

    fun readLastCrashLog(): String {
        val file = File(filesDir, LAST_CRASH_FILE)
        return runCatching {
            if (file.isFile) file.readText(Charsets.UTF_8) else ""
        }.getOrDefault("")
    }

    private fun installCrashRecorder() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                val sw = StringWriter()
                throwable.printStackTrace(PrintWriter(sw))
                val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
                val report = "[$ts] thread=${thread.name}\n$sw"
                File(filesDir, LAST_CRASH_FILE).writeText(report, Charsets.UTF_8)
                Log.e("TVProxyCrash", report)
            }
            previous?.uncaughtException(thread, throwable)
        }
    }

    companion object {
        private const val LAST_CRASH_FILE = "last_crash.txt"
    }
}
