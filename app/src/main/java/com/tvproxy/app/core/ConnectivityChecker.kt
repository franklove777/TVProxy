package com.tvproxy.app.core

import com.tvproxy.app.model.ServiceCheckResult
import com.tvproxy.app.model.ServiceCheckStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * 外网与主流海外流媒体/AI 服务连通性检测器（基于 TV 实际网络栈发起探测，验证当前代理是否真正可用）。
 */
object ConnectivityChecker {

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    fun defaultServices(): List<ServiceCheckResult> = listOf(
        ServiceCheckResult(id = "google", name = "Google", probeUrl = "https://www.google.com/generate_204"),
        ServiceCheckResult(id = "youtube", name = "YouTube", probeUrl = "https://www.youtube.com/generate_204"),
        ServiceCheckResult(id = "github", name = "GitHub", probeUrl = "https://github.com/robots.txt"),
        ServiceCheckResult(id = "netflix", name = "Netflix", probeUrl = "https://www.netflix.com/title/80018499"),
        ServiceCheckResult(id = "disney", name = "Disney+", probeUrl = "https://www.disneyplus.com/"),
        ServiceCheckResult(id = "chatgpt", name = "ChatGPT", probeUrl = "https://chatgpt.com/cdn-cgi/trace"),
        ServiceCheckResult(id = "claude", name = "Claude", probeUrl = "https://claude.ai/cdn-cgi/trace"),
        ServiceCheckResult(id = "spotify", name = "Spotify", probeUrl = "https://open.spotify.com/")
    )

    suspend fun probeService(item: ServiceCheckResult): ServiceCheckResult = withContext(Dispatchers.IO) {
        val startNs = System.nanoTime()
        runCatching {
            val request = Request.Builder()
                .url(item.probeUrl)
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 13; TV) AppleWebKit/537.36 Chrome/126.0.0.0 Safari/537.36")
                .get()
                .build()

            client.newCall(request).execute().use { resp ->
                val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).toInt().coerceAtLeast(1)
                val code = resp.code
                val bodyPreview = if (item.probeUrl.contains("cdn-cgi/trace")) {
                    resp.body?.string().orEmpty()
                } else {
                    ""
                }
                val region = Regex("(?m)^loc=([A-Z]{2,3})$")
                    .find(bodyPreview)
                    ?.groupValues?.getOrNull(1)
                    .orEmpty()

                val isOk = when (item.id) {
                    "google", "youtube" -> code in 200..399
                    "netflix" -> code in 200..399
                    else -> code in 200..403
                }

                if (isOk) {
                    item.copy(
                        status = ServiceCheckStatus.AVAILABLE,
                        latencyMs = elapsedMs,
                        region = region,
                        detail = if (region.isNotBlank()) "可达 · $region" else "可达"
                    )
                } else {
                    item.copy(
                        status = ServiceCheckStatus.FAILED,
                        latencyMs = elapsedMs,
                        region = region,
                        detail = "HTTP $code"
                    )
                }
            }
        }.getOrElse { err ->
            val msg = err.message.orEmpty()
            val shortReason = when {
                msg.contains("timeout", ignoreCase = true) -> "连接超时"
                msg.contains("Unable to resolve", ignoreCase = true) -> "DNS 失败"
                msg.contains("reset", ignoreCase = true) -> "连接重置"
                else -> "不可达"
            }
            item.copy(
                status = ServiceCheckStatus.FAILED,
                latencyMs = null,
                region = "",
                detail = shortReason
            )
        }
    }
}
