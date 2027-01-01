package com.tvproxy.app.core

import com.tvproxy.app.model.IpEndpointInfo
import com.tvproxy.app.model.ServiceCheckResult
import com.tvproxy.app.model.ServiceCheckStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.TimeUnit

/**
 * 外网与主流海外流媒体/AI 服务连通性检测器 + 出口/入口公网 IP 信息探测器。
 */
object ConnectivityChecker {

    /**
     * 优先仅返回 IPv4 地址，避免国内移动/电信双栈宽带环境下 IP 探测走 IPv6 绕过代理或显示冗长 IPv6。
     */
    private val ipv4OnlyDns: Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val all = Dns.SYSTEM.lookup(hostname)
            val v4 = all.filterIsInstance<Inet4Address>()
            return v4.ifEmpty { all }
        }
    }

    private val client: OkHttpClient = OkHttpClient.Builder()
        .dns(ipv4OnlyDns)
        .callTimeout(10, TimeUnit.SECONDS)
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private const val UA =
        "Mozilla/5.0 (Linux; Android 13; TV) AppleWebKit/537.36 Chrome/126.0.0.0 Safari/537.36"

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

    fun countryCodeToFlag(countryCode: String): String {
        val code = countryCode.trim().uppercase()
        if (code.length != 2 || !code.all { it in 'A'..'Z' }) return "🌐"
        val first = Character.toChars(0x1F1E6 + (code[0] - 'A'))
        val second = Character.toChars(0x1F1E6 + (code[1] - 'A'))
        return String(first) + String(second)
    }

    /**
     * 探测代理出口 IP（访问海外 IP 接口，在规则/全局模式下走代理节点出口）。
     */
    suspend fun fetchExitIp(): IpEndpointInfo = withContext(Dispatchers.IO) {
        // 1. 首选 ipwho.is（HTTPS，字段完整：国家/地区/城市/ISP/组织/ASN/时区）
        runCatching {
            val body = httpGet("https://ipwho.is/")
            val json = JSONObject(body)
            if (json.optBoolean("success", true) && json.optString("ip").isNotBlank()) {
                val conn = json.optJSONObject("connection")
                val tz = json.optJSONObject("timezone")
                val rawAsn = conn?.optInt("asn", 0) ?: 0
                return@withContext IpEndpointInfo(
                    ip = json.optString("ip").trim(),
                    country = json.optString("country").trim(),
                    countryCode = json.optString("country_code").trim().uppercase(),
                    region = json.optString("region").trim(),
                    city = json.optString("city").trim(),
                    isp = conn?.optString("isp").orEmpty().trim(),
                    org = conn?.optString("org").orEmpty().trim(),
                    asn = if (rawAsn > 0) "AS$rawAsn" else "",
                    timezone = tz?.optString("id").orEmpty().trim()
                )
            }
        }

        // 2. 备选 api.ip.sb/geoip
        runCatching {
            val body = httpGet("https://api.ip.sb/geoip")
            val json = JSONObject(body)
            if (json.optString("ip").isNotBlank()) {
                val rawAsn = json.optInt("asn", 0)
                return@withContext IpEndpointInfo(
                    ip = json.optString("ip").trim(),
                    country = json.optString("country").trim(),
                    countryCode = json.optString("country_code").trim().uppercase(),
                    region = json.optString("region").trim(),
                    city = json.optString("city").trim(),
                    isp = json.optString("isp").trim(),
                    org = json.optString("organization").trim(),
                    asn = if (rawAsn > 0) "AS$rawAsn" else "",
                    timezone = json.optString("timezone").trim()
                )
            }
        }

        // 3. 备选 ip-api.com
        runCatching {
            val body = httpGet("http://ip-api.com/json/?lang=zh-CN")
            val json = JSONObject(body)
            if (json.optString("query").isNotBlank()) {
                val asStr = json.optString("as").trim()
                val asn = asStr.substringBefore(" ").takeIf { it.startsWith("AS", ignoreCase = true) }.orEmpty()
                return@withContext IpEndpointInfo(
                    ip = json.optString("query").trim(),
                    country = json.optString("country").trim(),
                    countryCode = json.optString("countryCode").trim().uppercase(),
                    region = json.optString("regionName").trim(),
                    city = json.optString("city").trim(),
                    isp = json.optString("isp").trim(),
                    org = json.optString("org").trim(),
                    asn = asn,
                    timezone = json.optString("timezone").trim()
                )
            }
        }

        IpEndpointInfo(error = "无法获取出口 IP，请检查代理连接")
    }

    /**
     * 探测本地入口/直连 IP（访问国内直连域名 qq.com / .cn，规则模式下走宽带直连）。
     */
    suspend fun fetchEntryIp(): IpEndpointInfo = withContext(Dispatchers.IO) {
        // 1. 首选腾讯国内直连接口（qq.com 已内置在国内直连列表，UTF-8 JSON）
        runCatching {
            val body = httpGet("https://r.inews.qq.com/api/ip2city")
            val json = JSONObject(body)
            val ip = json.optString("ip").trim()
            if (ip.isNotBlank()) {
                return@withContext IpEndpointInfo(
                    ip = ip,
                    country = json.optString("country").trim().ifBlank { "中国" },
                    countryCode = if (json.optString("country").contains("中国") || json.optString("country").isBlank()) "CN" else "",
                    region = json.optString("province").trim(),
                    city = json.optString("city").trim(),
                    isp = json.optString("isp").trim(),
                    timezone = "Asia/Shanghai"
                )
            }
        }

        // 2. 备选太平洋网络 .cn 接口（.cn 域名在规则模式下走直连）
        runCatching {
            val body = httpGet("https://whois.pconline.com.cn/ipJson.jsp?json=true")
            val json = JSONObject(body)
            val ip = json.optString("ip").trim()
            if (ip.isNotBlank()) {
                val addr = json.optString("addr").trim()
                val isp = addr.substringAfterLast(" ", "").trim()
                return@withContext IpEndpointInfo(
                    ip = ip,
                    country = "中国",
                    countryCode = "CN",
                    region = json.optString("pro").trim(),
                    city = json.optString("city").trim(),
                    isp = isp,
                    timezone = "Asia/Shanghai"
                )
            }
        }

        IpEndpointInfo(error = "无法获取本地入口 IP")
    }

    private fun httpGet(url: String): String {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", UA)
            .header("Accept", "application/json, text/plain, */*")
            .get()
            .build()
        return client.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
            resp.body?.string().orEmpty().trim()
        }
    }

    suspend fun probeService(item: ServiceCheckResult): ServiceCheckResult = withContext(Dispatchers.IO) {
        val startNs = System.nanoTime()
        runCatching {
            val request = Request.Builder()
                .url(item.probeUrl)
                .header("User-Agent", UA)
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
                msg.contains("timeout", ignoreCase = true) || msg.contains("timed out", ignoreCase = true) -> "连接超时"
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
