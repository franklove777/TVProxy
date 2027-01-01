package com.tvproxy.app.data

import android.graphics.BitmapFactory
import android.util.Base64
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.tvproxy.app.model.OutboundMode
import com.tvproxy.app.model.ProxyGroup
import com.tvproxy.app.model.ProxyNode
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URLDecoder
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

data class SubscriptionFetchResult(
    val rawContent: String,
    val suggestedName: String?,
    val usedBytes: Long,
    val totalBytes: Long,
    val expireEpochSec: Long
)

data class ConvertedConfigResult(
    val configContent: String,
    val nodeCount: Int,
    val sourceFormat: String
)

data class LocalNodesPreview(
    val groupName: String = "PROXY",
    val selectedNode: String = "未选择",
    val nodes: List<ProxyNode> = emptyList(),
    val groups: List<ProxyGroup> = emptyList()
)

private data class ClashProxyGroupDef(
    val name: String,
    val type: String,
    val proxies: List<String>,
    val includeAll: Boolean = false,
    val filter: String = "",
    val excludeFilter: String = "",
    val url: String = "",
    val intervalSec: Int = 300,
    val tolerance: Int = 50
)

private data class RawSingBoxGroup(
    val tag: String,
    val type: String,
    val defaultTag: String,
    val members: List<String>
)

/**
 * 订阅拉取、二维码解码与多格式自动转换器（零新增第三方依赖）：
 * 1. 拉取订阅 URL 并自动解析 `subscription-userinfo`（已用/总流量、到期时间）与 `Content-Disposition` 文件名。
 * 2. 使用已引入的 ZXing 解码手机上传的二维码截图或拍照图片。
 * 3. 针对 Sing-box 内核自动识别并转换：
 *    - 原生 Sing-box JSON
 *    - Clash / FlClash YAML（行内 `{...}` 与块状多行格式均支持）
 *    - Base64 / 明文节点分享链接（vmess://、vless://、trojan://、ss://、hysteria2://、hy2://）
 */
object SubscriptionConverter {

    /**
     * Android TV 上 IPv6 往往不可达或黑洞，优先尝试 IPv4 可避免单次连接白等 10+ 秒。
     */
    private val ipv4FirstDns: Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val addresses = Dns.SYSTEM.lookup(hostname)
            return addresses.sortedBy { if (it is Inet4Address) 0 else 1 }
        }
    }

    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .dns(ipv4FirstDns)
        .callTimeout(15, TimeUnit.SECONDS)
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .writeTimeout(8, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private const val MAX_SUBSCRIPTION_BYTES = 12 * 1024 * 1024L

    fun fetchSubscriptionUrl(url: String, preferClashYaml: Boolean = false): Result<SubscriptionFetchResult> {
        return runCatching {
            val trimmedUrl = url.trim()
            require(trimmedUrl.startsWith("http://", ignoreCase = true) ||
                trimmedUrl.startsWith("https://", ignoreCase = true)) {
                "订阅链接必须以 http:// 或 https:// 开头"
            }

            val candidates = if (preferClashYaml) {
                listOf("clash-verge/v2.0.0", "clash.meta", "ClashforWindows/0.20.39")
            } else {
                listOf("clash.meta", "sing-box/1.12.25", "ClashforWindows/0.20.39")
            }

            var lastError: Throwable? = null
            for (ua in candidates) {
                val request = Request.Builder()
                    .url(trimmedUrl)
                    .header("User-Agent", ua)
                    .header("Accept", "*/*")
                    .get()
                    .build()

                try {
                    httpClient.newCall(request).execute().use { response ->
                        if (response.code == 403 || response.code == 400 || response.code == 406) {
                            lastError = IllegalStateException("订阅服务器拒绝了请求：HTTP ${response.code}")
                            return@use
                        }
                        if (!response.isSuccessful) {
                            throw IllegalStateException("拉取订阅失败：HTTP ${response.code}")
                        }
                        val contentLength = response.body?.contentLength() ?: -1L
                        if (contentLength > MAX_SUBSCRIPTION_BYTES) {
                            throw IllegalStateException("订阅内容过大（超过 12 MB），请确认输入的是订阅链接而非大文件")
                        }
                        val body = response.peekBody(MAX_SUBSCRIPTION_BYTES).string().trim()
                        if (body.isBlank()) {
                            lastError = IllegalStateException("订阅内容为空，请检查链接是否有效或已过期")
                            return@use
                        }

                        val userInfo = response.header("subscription-userinfo")
                            ?: response.header("Subscription-Userinfo")
                            .orEmpty()
                        val (usedBytes, totalBytes, expireSec) = parseUserInfoHeader(userInfo)

                        val disposition = response.header("content-disposition")
                            ?: response.header("Content-Disposition")
                            .orEmpty()
                        val suggestedName = parseFilenameFromDisposition(disposition)
                            ?: guessNameFromUrl(trimmedUrl)

                        return@runCatching SubscriptionFetchResult(
                            rawContent = body,
                            suggestedName = suggestedName,
                            usedBytes = usedBytes,
                            totalBytes = totalBytes,
                            expireEpochSec = expireSec
                        )
                    }
                } catch (e: UnknownHostException) {
                    throw IllegalStateException(
                        "电视无法解析该订阅域名（DNS 失败），可能机场域名需代理访问。请先用手机下载订阅文件后点击「选择本地文件导入」。",
                        e
                    )
                } catch (e: SocketTimeoutException) {
                    throw IllegalStateException(
                        "电视直连订阅超时（15 秒无响应），常见原因是该机场域名需翻墙访问或电视网络受阻。请点击下方「手机下载后导入」。",
                        e
                    )
                } catch (e: SSLException) {
                    throw IllegalStateException(
                        "电视 HTTPS 握手失败（${e.message ?: "TLS 异常"}），可能受网络拦截或电视系统证书限制。请点击下方「手机下载后导入」。",
                        e
                    )
                } catch (e: IOException) {
                    val detail = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
                    throw IllegalStateException(
                        "电视直连订阅失败（$detail），可能机场域名在电视直连环境下不可达。请点击下方「手机下载后导入」。",
                        e
                    )
                } catch (e: Exception) {
                    lastError = e
                    throw e
                }
            }
            throw (lastError ?: IllegalStateException("订阅拉取失败，请检查链接是否有效"))
        }
    }

    /**
     * 使用内置 ZXing 解码手机上传的二维码图片字节流。
     */
    fun decodeQrFromImageBytes(imageBytes: ByteArray): Result<String> {
        return runCatching {
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(imageBytes, 0, imageBytes.size, options)
            var sampleSize = 1
            while (options.outWidth / sampleSize > 1400 || options.outHeight / sampleSize > 1400) {
                sampleSize *= 2
            }
            val decodeOptions = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            val bitmap = BitmapFactory.decodeByteArray(imageBytes, 0, imageBytes.size, decodeOptions)
                ?: throw IllegalArgumentException("无法解析上传的图片，请选择清晰的 PNG/JPG 二维码截图")

            val width = bitmap.width
            val height = bitmap.height
            val pixels = IntArray(width * height)
            bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
            bitmap.recycle()

            val source = RGBLuminanceSource(width, height, pixels)
            val binaryBitmap = BinaryBitmap(HybridBinarizer(source))
            val hints = mapOf(
                DecodeHintType.TRY_HARDER to true,
                DecodeHintType.CHARACTER_SET to "UTF-8"
            )
            val text = MultiFormatReader().decode(binaryBitmap, hints).text?.trim().orEmpty()
            require(text.isNotBlank()) { "未在图片中识别到有效二维码内容" }
            text
        }
    }

    /**
     * 将任意常见订阅原文（Sing-box JSON / Clash YAML / Base64 节点链接）转换为目标内核可直接运行的配置。
     */
    fun convertForCore(rawInput: String, targetFormat: String): Result<ConvertedConfigResult> {
        return runCatching {
            val trimmed = rawInput.trim().removePrefix("\uFEFF")
            require(trimmed.isNotBlank()) { "配置内容不能为空" }

            if (targetFormat.equals("yaml", ignoreCase = true)) {
                val looksLikeClashConfig = looksLikeClashYaml(trimmed) ||
                    Regex("(?mi)^\\s*(?:proxy-providers|proxy-groups)\\s*:").containsMatchIn(trimmed)
                require(!trimmed.startsWith("{") && !trimmed.startsWith("[") && looksLikeClashConfig) {
                    "Mihomo 内核需要 Clash YAML 配置（需包含 proxies / proxy-groups 段），" +
                        "当前内容不是受支持的 Clash YAML，请导入 Clash 订阅或改用 Sing-box 内核"
                }
                val nodeCount = countClashProxies(trimmed)
                return@runCatching ConvertedConfigResult(
                    configContent = trimmed,
                    nodeCount = nodeCount,
                    sourceFormat = "Clash YAML"
                )
            }

            // 1. 原生 Sing-box JSON
            if (trimmed.startsWith("{")) {
                val root = JSONObject(trimmed)
                val outbounds = root.optJSONArray("outbounds")
                val nodeCount = countSingBoxProxyOutbounds(outbounds)
                val normalized = ensureSingBoxTunAndClashApi(root)
                return@runCatching ConvertedConfigResult(
                    configContent = normalized.toString(2),
                    nodeCount = nodeCount,
                    sourceFormat = "Sing-box JSON"
                )
            }

            // 2. Clash / FlClash YAML（包含 proxies: 段，保留机场 proxy-groups 分类）
            if (looksLikeClashYaml(trimmed)) {
                val proxyOutbounds = parseClashYamlToSingBoxOutbounds(trimmed)
                require(proxyOutbounds.isNotEmpty()) {
                    "已识别为 Clash 订阅，但未解析到受支持的节点（支持 SS / VMess / VLESS / Trojan / Hysteria2 / Socks5 / HTTP）"
                }
                val clashGroups = extractClashProxyGroups(trimmed)
                val config = buildSingBoxConfigFromOutbounds(proxyOutbounds, clashGroups)
                val groupNote = if (clashGroups.isNotEmpty()) "（保留 ${clashGroups.size} 个策略分组）" else ""
                return@runCatching ConvertedConfigResult(
                    configContent = config.toString(2),
                    nodeCount = proxyOutbounds.size,
                    sourceFormat = "Clash YAML 自动转换$groupNote"
                )
            }

            // 3. 明文或 Base64 节点分享链接列表
            val decodedLines = extractShareUriLines(trimmed)
            val uriOutbounds = parseShareUrisToSingBoxOutbounds(decodedLines)
            if (uriOutbounds.isNotEmpty()) {
                val config = buildSingBoxConfigFromOutbounds(uriOutbounds)
                return@runCatching ConvertedConfigResult(
                    configContent = config.toString(2),
                    nodeCount = uriOutbounds.size,
                    sourceFormat = "节点订阅链接自动转换"
                )
            }

            throw IllegalArgumentException(
                "暂不支持该订阅内容格式（未检测到 Sing-box JSON、Clash YAML 或标准节点分享链接）"
            )
        }
    }

    /**
     * 直接从本地保存的 Sing-box JSON / Clash YAML 配置中提取节点列表，
     * 供手机端导入或切换订阅后在电视端立即展示（无需先开启 VPN）。
     */
    fun extractPreviewNodes(configContent: String, targetFormat: String): LocalNodesPreview {
        val trimmed = configContent.trim().removePrefix("\uFEFF")
        if (trimmed.isBlank()) return LocalNodesPreview()

        if (targetFormat.equals("yaml", ignoreCase = true) || (!trimmed.startsWith("{") && looksLikeClashYaml(trimmed))) {
            val proxyMaps = extractClashProxyMaps(trimmed)
            val typeByName = mutableMapOf<String, String>()
            val allNodes = proxyMaps.mapIndexedNotNull { idx, map ->
                val name = map.str("name").ifBlank { return@mapIndexedNotNull null }
                val type = map.str("type").ifBlank { "Proxy" }
                typeByName[name] = type
                ProxyNode(name = name, type = type, isSelected = idx == 0)
            }
            val clashGroups = extractClashProxyGroups(trimmed)
            val groups = if (clashGroups.isNotEmpty()) {
                val groupTypeMap = clashGroups.associate { it.name to clashGroupDisplayType(it.type) }
                clashGroups.mapNotNull { def ->
                    val members = resolvePreviewClashGroupMembers(def, allNodes.map { it.name }, groupTypeMap.keys)
                    if (members.isEmpty()) return@mapNotNull null
                    val selected = members.first()
                    ProxyGroup(
                        name = def.name,
                        type = clashGroupDisplayType(def.type),
                        selectedNode = selected,
                        nodes = members.map { memberName ->
                            ProxyNode(
                                name = memberName,
                                type = groupTypeMap[memberName] ?: typeByName[memberName] ?: if (memberName == "direct") "Direct" else "Proxy",
                                isSelected = memberName == selected
                            )
                        }
                    )
                }
            } else {
                listOf(
                    ProxyGroup(
                        name = "PROXY",
                        type = "Selector",
                        selectedNode = allNodes.firstOrNull()?.name ?: "未选择",
                        nodes = allNodes
                    )
                )
            }
            val primary = groups.firstOrNull()
            return LocalNodesPreview(
                groupName = primary?.name ?: "PROXY",
                selectedNode = primary?.selectedNode ?: "未选择",
                nodes = primary?.nodes ?: allNodes,
                groups = groups
            )
        }

        return runCatching {
            val root = JSONObject(trimmed)
            val outbounds = root.optJSONArray("outbounds") ?: return@runCatching LocalNodesPreview()
            val nonNodeTypes = setOf("selector", "urltest", "direct", "block", "dns")
            val typeByTag = mutableMapOf<String, String>()
            val allProxyTags = mutableListOf<String>()

            val rawGroups = mutableListOf<RawSingBoxGroup>()

            for (i in 0 until outbounds.length()) {
                val obj = outbounds.optJSONObject(i) ?: continue
                val tag = obj.optString("tag").trim()
                val type = obj.optString("type").trim()
                val lowerType = type.lowercase()
                if (tag.isBlank()) continue

                typeByTag[tag] = when (lowerType) {
                    "selector" -> "Selector"
                    "urltest" -> "URLTest"
                    "direct" -> "Direct"
                    else -> type.ifBlank { "Proxy" }
                }

                if (lowerType == "selector" || lowerType == "urltest") {
                    val members = mutableListOf<String>()
                    val membersArray = obj.optJSONArray("outbounds")
                    if (membersArray != null) {
                        for (j in 0 until membersArray.length()) {
                            val memberTag = membersArray.optString(j).trim()
                            if (memberTag.isNotBlank() && !memberTag.equals("block", ignoreCase = true)) {
                                members.add(memberTag)
                            }
                        }
                    }
                    rawGroups.add(
                        RawSingBoxGroup(
                            tag = tag,
                            type = if (lowerType == "urltest") "URLTest" else "Selector",
                            defaultTag = obj.optString("default").trim(),
                            members = members.distinct()
                        )
                    )
                } else if (lowerType !in nonNodeTypes) {
                    allProxyTags.add(tag)
                }
            }

            val previewGroups = rawGroups
                .filter { it.members.isNotEmpty() }
                .map { g ->
                    val visibleMembers = if (g.members.size > 1) {
                        g.members
                    } else {
                        g.members
                    }
                    val selected = when {
                        g.defaultTag.isNotBlank() && g.defaultTag in visibleMembers -> g.defaultTag
                        visibleMembers.isNotEmpty() -> visibleMembers.first()
                        else -> "未选择"
                    }
                    ProxyGroup(
                        name = g.tag,
                        type = g.type,
                        selectedNode = selected,
                        nodes = visibleMembers.map { memberTag ->
                            ProxyNode(
                                name = memberTag,
                                type = typeByTag[memberTag] ?: "Proxy",
                                isSelected = memberTag == selected
                            )
                        }
                    )
                }

            val finalGroups = if (previewGroups.isNotEmpty()) {
                previewGroups
            } else if (allProxyTags.isNotEmpty()) {
                val selected = allProxyTags.first()
                listOf(
                    ProxyGroup(
                        name = "PROXY",
                        type = "Selector",
                        selectedNode = selected,
                        nodes = allProxyTags.distinct().map { tag ->
                            ProxyNode(
                                name = tag,
                                type = typeByTag[tag] ?: "Proxy",
                                isSelected = tag == selected
                            )
                        }
                    )
                )
            } else {
                emptyList()
            }

            // 优先匹配常见主策略组，否则保持配置中的第一个 Selector 分组
            val preferredGroupNames = listOf("PROXY", "Proxy", "select", "节点选择", "🚀 节点选择", "🔰 节点选择", "GLOBAL")
            val primaryGroup = preferredGroupNames.firstNotNullOfOrNull { name ->
                finalGroups.firstOrNull { it.name.equals(name, ignoreCase = true) }
            } ?: finalGroups.firstOrNull { it.type.equals("Selector", ignoreCase = true) }
                ?: finalGroups.firstOrNull()

            LocalNodesPreview(
                groupName = primaryGroup?.name ?: "PROXY",
                selectedNode = primaryGroup?.selectedNode ?: "未选择",
                nodes = primaryGroup?.nodes ?: emptyList(),
                groups = finalGroups
            )
        }.getOrDefault(LocalNodesPreview())
    }

    /**
     * 更新本地保存的 Sing-box 配置中策略组的默认选中节点（用于未开启 VPN 时在 TV 上提前选节点）。
     */
    fun updateDefaultSelectedNode(
        configContent: String,
        targetFormat: String,
        groupName: String,
        nodeName: String
    ): String? {
        if (!targetFormat.equals("json", ignoreCase = true)) return null
        return runCatching {
            val root = JSONObject(configContent)
            val outbounds = root.optJSONArray("outbounds") ?: return@runCatching null
            for (i in 0 until outbounds.length()) {
                val obj = outbounds.optJSONObject(i) ?: continue
                if (obj.optString("type").equals("selector", ignoreCase = true) &&
                    (obj.optString("tag") == groupName || groupName.isBlank())
                ) {
                    obj.put("default", nodeName)
                    return@runCatching root.toString(2)
                }
            }
            null
        }.getOrNull()
    }

    private fun parseUserInfoHeader(header: String): Triple<Long, Long, Long> {
        if (header.isBlank()) return Triple(0L, 0L, 0L)
        var upload = 0L
        var download = 0L
        var total = 0L
        var expire = 0L
        header.split(";").forEach { part ->
            val kv = part.trim().split("=", limit = 2)
            if (kv.size == 2) {
                val value = kv[1].trim().toDoubleOrNull()?.toLong() ?: 0L
                when (kv[0].trim().lowercase()) {
                    "upload" -> upload = value
                    "download" -> download = value
                    "total" -> total = value
                    "expire" -> expire = value
                }
            }
        }
        return Triple(upload + download, total, expire)
    }

    private fun parseFilenameFromDisposition(disposition: String): String? {
        if (disposition.isBlank()) return null
        val utf8Match = Regex("filename\\*=UTF-8''([^;\\s]+)", RegexOption.IGNORE_CASE)
            .find(disposition)
            ?.groupValues?.getOrNull(1)
        if (!utf8Match.isNullOrBlank()) {
            return decodePercentComponent(utf8Match).cleanProfileFilename()
        }
        val plainMatch = Regex("filename=\"?([^\";]+)\"?", RegexOption.IGNORE_CASE)
            .find(disposition)
            ?.groupValues?.getOrNull(1)
        return plainMatch?.trim()?.cleanProfileFilename()
    }

    private fun String.cleanProfileFilename(): String? {
        val cleaned = this
            .removeSuffix(".yaml")
            .removeSuffix(".yml")
            .removeSuffix(".json")
            .removeSuffix(".txt")
            .trim()
        return cleaned.takeIf { it.isNotEmpty() }
    }

    private fun guessNameFromUrl(url: String): String {
        return runCatching {
            val uri = URI(url)
            uri.host?.removePrefix("www.")?.takeIf { it.isNotBlank() } ?: "云端订阅"
        }.getOrDefault("云端订阅")
    }

    private fun countSingBoxProxyOutbounds(outbounds: JSONArray?): Int {
        if (outbounds == null) return 0
        val nonNodeTypes = setOf("selector", "urltest", "direct", "block", "dns")
        var count = 0
        for (i in 0 until outbounds.length()) {
            val type = outbounds.optJSONObject(i)?.optString("type").orEmpty().lowercase()
            if (type.isNotBlank() && type !in nonNodeTypes) count++
        }
        return count
    }

    private fun countClashProxies(yaml: String): Int {
        return extractClashProxyMaps(yaml).size
    }

    private fun looksLikeClashYaml(text: String): Boolean {
        return Regex("(?mi)^\\s*(?:proxies|proxy)\\s*:(?:\\s*#.*)?$").containsMatchIn(text)
    }

    private fun ensureSingBoxTunAndClashApi(root: JSONObject): JSONObject {
        // 确保有 TUN 入站，避免纯客户端配置启动后无法接管 TV 流量
        val inbounds = root.optJSONArray("inbounds") ?: JSONArray().also { root.put("inbounds", it) }
        var hasTun = false
        for (i in 0 until inbounds.length()) {
            if (inbounds.optJSONObject(i)?.optString("type") == "tun") {
                hasTun = true
                break
            }
        }
        if (!hasTun) {
            inbounds.put(defaultTunInbound())
        }

        val experimental = root.optJSONObject("experimental") ?: JSONObject().also {
            root.put("experimental", it)
        }
        val clashApi = experimental.optJSONObject("clash_api") ?: JSONObject().also {
            experimental.put("clash_api", it)
        }
        // 统一强制指向本地控制面地址，避免导入配置中的其他端口/监听地址导致控制层不可达
        clashApi.put("external_controller", ConfigRepository.CLASH_API_ADDRESS)
        return root
    }

    private fun defaultTunInbound(): JSONObject = JSONObject().apply {
        put("type", "tun")
        put("tag", "tun-in")
        put("interface_name", "tun0")
        // 双栈 TUN 地址（IPv4 + IPv6），避免国内 IPv6 宽带环境下海外 IPv6 流量绕过 VPN 泄漏
        put("address", JSONArray().put("172.19.0.1/30").put("fdfe:dcba:9876::1/126"))
        put("mtu", 9000)
        put("auto_route", true)
        put("strict_route", false)
        put("stack", "gvisor")
    }

    private fun buildSingBoxConfigFromOutbounds(
        proxyOutbounds: List<JSONObject>,
        clashGroups: List<ClashProxyGroupDef> = emptyList()
    ): JSONObject {
        val uniqueOutbounds = mutableListOf<JSONObject>()
        val usedTags = mutableSetOf("direct", "block", "dns-out")
        val proxyTags = mutableListOf<String>()
        val originalNameToTag = mutableMapOf<String, String>()

        proxyOutbounds.forEach { outbound ->
            val originalName = outbound.optString("tag").trim().ifBlank { "节点" }
            var tag = originalName
            if (tag in usedTags) {
                var idx = 2
                while ("$tag #$idx" in usedTags) idx++
                tag = "$tag #$idx"
                outbound.put("tag", tag)
            }
            usedTags.add(tag)
            proxyTags.add(tag)
            originalNameToTag.putIfAbsent(originalName, tag)
            uniqueOutbounds.add(outbound)
        }

        // 将机场 YAML 中的 proxy-groups 映射为 Sing-box selector / urltest，保留原始分类结构
        val builtGroupOutbounds = buildSingBoxGroupsFromClash(
            clashGroups = clashGroups,
            proxyTags = proxyTags,
            originalNameToTag = originalNameToTag,
            usedTags = usedTags
        )

        val primaryGroupTag: String
        val allOutbounds = JSONArray()

        if (builtGroupOutbounds.isNotEmpty()) {
            val preferredNames = listOf("PROXY", "Proxy", "节点选择", "🚀 节点选择", "🔰 节点选择", "手动切换", "选择节点")
            primaryGroupTag = preferredNames.firstNotNullOfOrNull { pref ->
                builtGroupOutbounds.firstOrNull {
                    it.optString("type") == "selector" && it.optString("tag").equals(pref, ignoreCase = true)
                }?.optString("tag")
            } ?: builtGroupOutbounds.firstOrNull { it.optString("type") == "selector" }?.optString("tag")
                ?: builtGroupOutbounds.first().optString("tag")

            builtGroupOutbounds.forEach { allOutbounds.put(it) }
            uniqueOutbounds.forEach { allOutbounds.put(it) }
            allOutbounds.put(JSONObject().put("type", "direct").put("tag", "direct"))
        } else {
            primaryGroupTag = "PROXY"
            val selectorOutbounds = JSONArray().apply {
                proxyTags.forEach { put(it) }
                put("direct")
            }
            allOutbounds.put(
                JSONObject().apply {
                    put("type", "selector")
                    put("tag", "PROXY")
                    put("outbounds", selectorOutbounds)
                    put("default", proxyTags.firstOrNull() ?: "direct")
                }
            )
            uniqueOutbounds.forEach { allOutbounds.put(it) }
            allOutbounds.put(JSONObject().put("type", "direct").put("tag", "direct"))
        }

        val domesticSuffixes = JSONArray().apply {
            DOMESTIC_DIRECT_DOMAIN_SUFFIXES.forEach { put(it) }
        }

        // 严格遵循 Sing-box v1.12.25 原生 DNS / Route 规范：
        // - 使用 type=https / type=udp 替代废弃的 legacy address
        // - 配置 default_domain_resolver = dns_local 解析节点服务器域名
        // - 配置 clash_mode (direct / global) + 国内常见域名直连，开箱支持 规则/全局/直连 三模式
        return JSONObject().apply {
            put("log", JSONObject().put("level", "info").put("timestamp", true))
            put(
                "dns",
                JSONObject().apply {
                    put(
                        "servers",
                        JSONArray().apply {
                            put(
                                JSONObject()
                                    .put("type", "https")
                                    .put("tag", "dns_remote")
                                    .put("server", "1.1.1.1")
                                    .put("detour", primaryGroupTag)
                            )
                            put(
                                JSONObject()
                                    .put("type", "udp")
                                    .put("tag", "dns_local")
                                    .put("server", "223.5.5.5")
                            )
                        }
                    )
                    put(
                        "rules",
                        JSONArray().apply {
                            put(
                                JSONObject()
                                    .put("clash_mode", "direct")
                                    .put("server", "dns_local")
                            )
                            put(
                                JSONObject()
                                    .put("clash_mode", "global")
                                    .put("server", "dns_remote")
                            )
                            put(
                                JSONObject()
                                    .put(
                                        "domain_suffix",
                                        JSONArray().apply {
                                            DOMESTIC_DIRECT_DOMAIN_SUFFIXES.forEach { put(it) }
                                        }
                                    )
                                    .put("server", "dns_local")
                            )
                        }
                    )
                    put("final", "dns_remote")
                }
            )
            put("inbounds", JSONArray().put(defaultTunInbound()))
            put("outbounds", allOutbounds)
            put(
                "route",
                JSONObject().apply {
                    put("auto_detect_interface", true)
                    put("default_domain_resolver", "dns_local")
                    put(
                        "rules",
                        JSONArray().apply {
                            put(JSONObject().put("action", "sniff"))
                            put(JSONObject().put("protocol", "dns").put("action", "hijack-dns"))
                            put(JSONObject().put("ip_is_private", true).put("outbound", "direct"))
                            put(JSONObject().put("clash_mode", "direct").put("outbound", "direct"))
                            put(JSONObject().put("clash_mode", "global").put("outbound", primaryGroupTag))
                            put(
                                JSONObject()
                                    .put("domain_suffix", domesticSuffixes)
                                    .put("outbound", "direct")
                            )
                        }
                    )
                    put("final", primaryGroupTag)
                }
            )
            put(
                "experimental",
                JSONObject().put(
                    "clash_api",
                    JSONObject()
                        .put("external_controller", ConfigRepository.CLASH_API_ADDRESS)
                        .put("default_mode", OutboundMode.RULE.apiValue)
                )
            )
        }
    }

    private fun buildSingBoxGroupsFromClash(
        clashGroups: List<ClashProxyGroupDef>,
        proxyTags: List<String>,
        originalNameToTag: Map<String, String>,
        usedTags: MutableSet<String>
    ): List<JSONObject> {
        if (clashGroups.isEmpty()) return emptyList()

        // 1. 为每个机场分组分配唯一合法 tag
        val groupDefs = mutableListOf<Pair<String, ClashProxyGroupDef>>()
        val groupNameToTag = linkedMapOf<String, String>()
        clashGroups.forEach { def ->
            val rawName = def.name.trim()
            if (rawName.isBlank() || rawName.equals("GLOBAL", ignoreCase = true)) return@forEach
            if (rawName in groupNameToTag) return@forEach
            var tag = rawName
            if (tag in usedTags) {
                var idx = 2
                while ("$tag #$idx" in usedTags) idx++
                tag = "$tag #$idx"
            }
            usedTags.add(tag)
            groupNameToTag[rawName] = tag
            groupDefs.add(tag to def)
        }
        if (groupDefs.isEmpty()) return emptyList()

        // 2. 解析各分组成员列表（支持显式 proxies 与 include-all / filter / exclude-filter）
        val resolvedMembers = linkedMapOf<String, MutableList<String>>()
        for ((groupTag, def) in groupDefs) {
            val members = linkedSetOf<String>()
            def.proxies.forEach { rawMember ->
                val m = rawMember.trim()
                when {
                    m.isBlank() -> Unit
                    m.equals("DIRECT", ignoreCase = true) -> members.add("direct")
                    m.equals("REJECT", ignoreCase = true) ||
                        m.equals("REJECT-DROP", ignoreCase = true) ||
                        m.equals("PASS", ignoreCase = true) -> Unit
                    m in groupNameToTag -> {
                        val refTag = groupNameToTag.getValue(m)
                        if (refTag != groupTag) members.add(refTag)
                    }
                    m in originalNameToTag -> members.add(originalNameToTag.getValue(m))
                }
            }

            if (def.includeAll || (def.proxies.isEmpty() && def.filter.isNotBlank())) {
                val includeRegex = def.filter.takeIf { it.isNotBlank() }?.let { compileFlexibleRegex(it) }
                val excludeRegex = def.excludeFilter.takeIf { it.isNotBlank() }?.let { compileFlexibleRegex(it) }
                proxyTags.forEach { pTag ->
                    val matchedInclude = includeRegex?.containsMatchIn(pTag) ?: true
                    val matchedExclude = excludeRegex?.containsMatchIn(pTag) ?: false
                    if (matchedInclude && !matchedExclude) {
                        members.add(pTag)
                    }
                }
            }
            resolvedMembers[groupTag] = members.toMutableList()
        }

        // 3. 检测并打破分组间的循环引用，避免 Sing-box 启动报 circular dependency
        val groupTagSet = resolvedMembers.keys
        val visiting = mutableSetOf<String>()
        val visited = mutableSetOf<String>()
        fun breakCycles(node: String) {
            visiting.add(node)
            val list = resolvedMembers[node] ?: return
            val iter = list.iterator()
            while (iter.hasNext()) {
                val next = iter.next()
                if (next in groupTagSet) {
                    if (next in visiting) {
                        iter.remove()
                    } else if (next !in visited) {
                        breakCycles(next)
                    }
                }
            }
            visiting.remove(node)
            visited.add(node)
        }
        groupTagSet.toList().forEach { tag ->
            if (tag !in visited) breakCycles(tag)
        }

        // 4. 迭代剪除空分组及对空分组的悬空引用，确保每个 Sing-box 策略组都合法非空
        val activeTags = groupTagSet.toMutableSet()
        var changed = true
        while (changed) {
            changed = false
            val toDrop = activeTags.filter { tag ->
                val list = resolvedMembers[tag].orEmpty()
                list.none { it !in groupTagSet || it in activeTags }
            }
            if (toDrop.isNotEmpty()) {
                activeTags.removeAll(toDrop.toSet())
                changed = true
            }
        }

        // 5. 生成 Sing-box selector / urltest JSON 对象
        return groupDefs.mapNotNull { (groupTag, def) ->
            if (groupTag !in activeTags) return@mapNotNull null
            val validMembers = resolvedMembers[groupTag].orEmpty()
                .filter { it !in groupTagSet || it in activeTags }
                .distinct()
            if (validMembers.isEmpty()) return@mapNotNull null

            val outboundsArray = JSONArray().apply { validMembers.forEach { put(it) } }
            val lowerType = def.type.lowercase()
            if (lowerType == "url-test" || lowerType == "fallback" || lowerType == "load-balance") {
                JSONObject().apply {
                    put("type", "urltest")
                    put("tag", groupTag)
                    put("outbounds", outboundsArray)
                    put("url", def.url.ifBlank { "https://www.gstatic.com/generate_204" })
                    put("interval", "${def.intervalSec.coerceIn(60, 3600)}s")
                    put("tolerance", def.tolerance.coerceIn(10, 500))
                }
            } else {
                JSONObject().apply {
                    put("type", "selector")
                    put("tag", groupTag)
                    put("outbounds", outboundsArray)
                    put("default", validMembers.first())
                }
            }
        }
    }

    private fun compileFlexibleRegex(pattern: String): Regex? {
        return runCatching { Regex(pattern) }.getOrNull()
            ?: runCatching { Regex(pattern, RegexOption.IGNORE_CASE) }.getOrNull()
    }

    private fun clashGroupDisplayType(rawType: String): String {
        return when (rawType.trim().lowercase()) {
            "url-test", "urltest" -> "URLTest"
            "fallback" -> "Fallback"
            "load-balance", "loadbalance" -> "LoadBalance"
            else -> "Selector"
        }
    }

    private fun resolvePreviewClashGroupMembers(
        def: ClashProxyGroupDef,
        allProxyNames: List<String>,
        groupNames: Set<String>
    ): List<String> {
        val proxySet = allProxyNames.toSet()
        val result = linkedSetOf<String>()
        def.proxies.forEach { m ->
            when {
                m.equals("DIRECT", ignoreCase = true) -> result.add("direct")
                m.equals("REJECT", ignoreCase = true) || m.equals("REJECT-DROP", ignoreCase = true) -> Unit
                m in groupNames && m != def.name -> result.add(m)
                m in proxySet -> result.add(m)
            }
        }
        if (def.includeAll || (def.proxies.isEmpty() && def.filter.isNotBlank())) {
            val inc = def.filter.takeIf { it.isNotBlank() }?.let { compileFlexibleRegex(it) }
            val exc = def.excludeFilter.takeIf { it.isNotBlank() }?.let { compileFlexibleRegex(it) }
            allProxyNames.forEach { name ->
                if ((inc?.containsMatchIn(name) ?: true) && !(exc?.containsMatchIn(name) ?: false)) {
                    result.add(name)
                }
            }
        }
        return result.toList()
    }

    /**
     * 解析 Clash YAML 中的 `proxy-groups:` 段，兼容块状多行列表与单行流式写法。
     */
    private fun extractClashProxyGroups(yaml: String): List<ClashProxyGroupDef> {
        val lines = yaml.replace("\r\n", "\n").split("\n")
        val sectionIdx = lines.indexOfFirst {
            Regex("^\\s*proxy-groups\\s*:(?:\\s*#.*)?$", RegexOption.IGNORE_CASE).matches(it)
        }
        if (sectionIdx < 0) return emptyList()

        val sectionIndent = lines[sectionIdx].indexOfFirst { !it.isWhitespace() }.coerceAtLeast(0)
        val result = mutableListOf<ClashProxyGroupDef>()

        var currentMap: MutableMap<String, Any>? = null
        var currentProxies: MutableList<String>? = null
        var inProxiesList = false
        var itemIndent = -1
        var proxiesKeyIndent = -1

        fun flushGroup() {
            val map = currentMap ?: return
            val name = map.str("name")
            if (name.isNotBlank()) {
                val inlineList = (map["proxies"] as? List<*>)?.mapNotNull { it?.toString()?.trim()?.takeIf { s -> s.isNotEmpty() } }
                val finalProxies = (currentProxies ?: emptyList()) + (inlineList ?: emptyList())
                result.add(
                    ClashProxyGroupDef(
                        name = name,
                        type = map.str("type").ifBlank { "select" },
                        proxies = finalProxies.distinct(),
                        includeAll = map.boolVal("include-all", "include-all-proxies"),
                        filter = map.str("filter"),
                        excludeFilter = map.str("exclude-filter"),
                        url = map.str("url"),
                        intervalSec = map.intVal("interval", default = 300),
                        tolerance = map.intVal("tolerance", default = 50)
                    )
                )
            }
            currentMap = null
            currentProxies = null
            inProxiesList = false
            proxiesKeyIndent = -1
        }

        for (i in (sectionIdx + 1) until lines.size) {
            val rawLine = lines[i]
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue

            val indent = rawLine.indexOfFirst { !it.isWhitespace() }
            if (indent <= sectionIndent && !trimmed.startsWith("-")) {
                break
            }

            // 单行流式分组：- { name: ..., type: select, proxies: [...] }
            if (trimmed.startsWith("-") && (itemIndent < 0 || indent <= itemIndent)) {
                val flowCandidate = trimmed.removePrefix("-").trim()
                if (flowCandidate.startsWith("{") && flowCandidate.endsWith("}")) {
                    flushGroup()
                    itemIndent = indent
                    val parsed = parseYamlFlowObjectWithLists(flowCandidate)
                    val name = parsed.str("name")
                    if (name.isNotBlank()) {
                        val list = (parsed["proxies"] as? List<*>)?.mapNotNull { it?.toString()?.trim()?.takeIf { s -> s.isNotEmpty() } } ?: emptyList()
                        result.add(
                            ClashProxyGroupDef(
                                name = name,
                                type = parsed.str("type").ifBlank { "select" },
                                proxies = list.distinct(),
                                includeAll = parsed.boolVal("include-all", "include-all-proxies"),
                                filter = parsed.str("filter"),
                                excludeFilter = parsed.str("exclude-filter"),
                                url = parsed.str("url"),
                                intervalSec = parsed.intVal("interval", default = 300),
                                tolerance = parsed.intVal("tolerance", default = 50)
                            )
                        )
                    }
                    continue
                }
            }

            // 处于当前分组的 proxies: 子列表中：- 节点名
            if (inProxiesList && trimmed.startsWith("-") && indent >= proxiesKeyIndent && (itemIndent < 0 || indent > itemIndent)) {
                val member = unquoteYaml(trimmed.removePrefix("-").trim())
                if (member.isNotBlank()) {
                    currentProxies?.add(member)
                }
                continue
            }

            // 新分组起始：- name: xxx
            if (trimmed.startsWith("- ")) {
                if (itemIndent < 0 || indent <= itemIndent) {
                    flushGroup()
                    itemIndent = indent
                    currentMap = mutableMapOf()
                    currentProxies = mutableListOf()
                    val firstPair = trimmed.removePrefix("- ").trim()
                    parseKeyValueLine(firstPair)?.let { (k, v) ->
                        if (k == "proxies" && v is String && v.startsWith("[") && v.endsWith("]")) {
                            currentProxies?.addAll(parseYamlInlineList(v))
                        } else if (k == "proxies" && v is String && v.isEmpty()) {
                            inProxiesList = true
                            proxiesKeyIndent = indent + 2
                        } else {
                            currentMap?.put(k, v)
                        }
                    }
                    continue
                }
            }

            val map = currentMap ?: continue
            val kv = parseKeyValueLine(trimmed) ?: continue
            val (key, value) = kv

            if (key == "proxies") {
                if (value is String && value.startsWith("[") && value.endsWith("]")) {
                    currentProxies?.addAll(parseYamlInlineList(value))
                    inProxiesList = false
                } else if (value is String && value.isEmpty()) {
                    inProxiesList = true
                    proxiesKeyIndent = indent
                } else {
                    inProxiesList = false
                }
            } else {
                inProxiesList = false
                map[key] = value
            }
        }
        flushGroup()
        return result
    }

    private fun parseYamlFlowObjectWithLists(text: String): Map<String, Any> {
        val inner = text.trim().removePrefix("{").removeSuffix("}").trim()
        if (inner.isEmpty()) return emptyMap()
        val result = mutableMapOf<String, Any>()
        for (token in splitTopLevel(inner, ',')) {
            val pair = parseKeyValueLine(token.trim()) ?: continue
            val (k, v) = pair
            if (v is String && v.startsWith("[") && v.endsWith("]")) {
                result[k] = parseYamlInlineList(v)
            } else if (v is String && v.startsWith("{") && v.endsWith("}")) {
                result[k] = parseYamlFlowObject(v)
            } else {
                result[k] = v
            }
        }
        return result
    }

    private fun parseYamlInlineList(text: String): List<String> {
        val inner = text.trim().removePrefix("[").removeSuffix("]").trim()
        if (inner.isEmpty()) return emptyList()
        return splitTopLevel(inner, ',')
            .map { unquoteYaml(it.trim()) }
            .filter { it.isNotBlank() }
    }

    /**
     * 将用户选定的出站模式（rule / global / direct）写入内核启动配置，
     * 并确保 Sing-box 路由规则包含 `clash_mode` 分支以支持实时热切换。
     */
    fun applyOutboundMode(
        configContent: String,
        targetFormat: String,
        mode: OutboundMode
    ): String {
        if (targetFormat.equals("yaml", ignoreCase = true)) {
            return if (Regex("(?mi)^mode\\s*:").containsMatchIn(configContent)) {
                configContent.replace(Regex("(?mi)^mode\\s*:.*$"), "mode: ${mode.apiValue}")
            } else {
                "mode: ${mode.apiValue}\n$configContent"
            }
        }

        return runCatching {
            val root = JSONObject(configContent)
            val experimental = root.optJSONObject("experimental") ?: JSONObject().also {
                root.put("experimental", it)
            }
            val clashApi = experimental.optJSONObject("clash_api") ?: JSONObject().also {
                experimental.put("clash_api", it)
            }
            clashApi.put("default_mode", mode.apiValue)

            val route = root.optJSONObject("route") ?: JSONObject().also { root.put("route", it) }
            val existingRules = route.optJSONArray("rules") ?: JSONArray()
            var hasDirectModeRule = false
            var hasGlobalModeRule = false
            for (i in 0 until existingRules.length()) {
                val r = existingRules.optJSONObject(i) ?: continue
                when (r.optString("clash_mode").lowercase()) {
                    "direct" -> hasDirectModeRule = true
                    "global" -> hasGlobalModeRule = true
                }
            }
            if (!hasDirectModeRule || !hasGlobalModeRule) {
                val finalOutbound = route.optString("final").ifBlank { "PROXY" }
                val mergedRules = JSONArray()
                // 先保留前置协议动作规则（sniff / hijack-dns）与私网直连，再插入 clash_mode 分支
                var inserted = false
                for (i in 0 until existingRules.length()) {
                    val r = existingRules.optJSONObject(i)
                    val isPreAction = r != null && (r.has("action") || r.optBoolean("ip_is_private", false))
                    if (!isPreAction && !inserted) {
                        if (!hasDirectModeRule) mergedRules.put(JSONObject().put("clash_mode", "direct").put("outbound", "direct"))
                        if (!hasGlobalModeRule) mergedRules.put(JSONObject().put("clash_mode", "global").put("outbound", finalOutbound))
                        inserted = true
                    }
                    mergedRules.put(existingRules.get(i))
                }
                if (!inserted) {
                    if (!hasDirectModeRule) mergedRules.put(JSONObject().put("clash_mode", "direct").put("outbound", "direct"))
                    if (!hasGlobalModeRule) mergedRules.put(JSONObject().put("clash_mode", "global").put("outbound", finalOutbound))
                }
                route.put("rules", mergedRules)
            }
            root.toString(2)
        }.getOrDefault(configContent)
    }

    private val DOMESTIC_DIRECT_DOMAIN_SUFFIXES = listOf(
        "cn",
        "qq.com", "weixin.com", "wechat.com", "qpic.cn",
        "bilibili.com", "bilivideo.com", "hdslb.com",
        "iqiyi.com", "qiyi.com", "youku.com", "mgtv.com", "cctv.com",
        "douyin.com", "toutiao.com", "bytedance.com", "kuaishou.com",
        "baidu.com", "bdstatic.com", "taobao.com", "tmall.com", "alicdn.com", "aliyun.com", "alipay.com",
        "jd.com", "360buyimg.com", "pinduoduo.com",
        "mi.com", "miui.com", "xiaomi.com", "huawei.com", "dangbei.com", "huan.tv",
        "netease.com", "163.com", "126.com", "weibo.com", "zhihu.com", "douban.com",
        "meituan.com", "dianping.com", "ctrip.com", "amap.com",
        "feishu.cn", "dingtalk.com", "wps.cn", "csdn.net", "gitee.com",
        "sohu.com", "le.com", "xunlei.com", "kugou.com", "kuwo.cn", "qqmusic.com"
    )

    // ==================== Clash YAML -> Sing-box Outbound 解析 ====================

    private fun parseClashYamlToSingBoxOutbounds(yaml: String): List<JSONObject> {
        val rawProxies = extractClashProxyMaps(yaml)
        return rawProxies.mapNotNull { map -> convertClashProxyMapToSingBox(map) }
    }

    private fun extractClashProxyMaps(yaml: String): List<Map<String, Any>> {
        val lines = yaml.replace("\r\n", "\n").split("\n")
        val proxiesIndex = lines.indexOfFirst {
            Regex("^\\s*(?:proxies|proxy)\\s*:(?:\\s*#.*)?$", RegexOption.IGNORE_CASE).matches(it)
        }
        if (proxiesIndex < 0) return emptyList()

        val proxiesIndent = lines[proxiesIndex].indexOfFirst { !it.isWhitespace() }.coerceAtLeast(0)
        val result = mutableListOf<Map<String, Any>>()
        var currentBlock: MutableMap<String, Any>? = null
        var currentNestedKey: String? = null
        var currentNestedMap: MutableMap<String, Any>? = null
        var itemIndent = -1

        fun flushBlock() {
            currentNestedKey?.let { key ->
                currentNestedMap?.let { nested -> currentBlock?.put(key, nested) }
            }
            currentNestedKey = null
            currentNestedMap = null
            currentBlock?.takeIf { it.isNotEmpty() }?.let { result.add(it) }
            currentBlock = null
        }

        for (i in (proxiesIndex + 1) until lines.size) {
            val rawLine = lines[i]
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue

            val indent = rawLine.indexOfFirst { !it.isWhitespace() }
            if (indent <= proxiesIndent && !trimmed.startsWith("-")) {
                break
            }

            // 单行流式写法：- { name: ..., type: ss, ... } 或 -{...}
            if (trimmed.startsWith("-")) {
                val flowCandidate = trimmed.removePrefix("-").trim()
                if (flowCandidate.startsWith("{") && flowCandidate.endsWith("}")) {
                    flushBlock()
                    val parsed = parseYamlFlowObject(flowCandidate)
                    if (parsed.isNotEmpty()) result.add(parsed)
                    continue
                }
            }

            // 块状条目起始：- name: xxx
            if (trimmed.startsWith("- ")) {
                if (itemIndent < 0 || indent <= itemIndent) {
                    flushBlock()
                    itemIndent = indent
                    currentBlock = mutableMapOf()
                    val firstPair = trimmed.removePrefix("- ").trim()
                    if (firstPair.startsWith("{") && firstPair.endsWith("}")) {
                        val parsed = parseYamlFlowObject(firstPair)
                        if (parsed.isNotEmpty()) result.add(parsed)
                        currentBlock = null
                    } else {
                        parseKeyValueLine(firstPair)?.let { (k, v) ->
                            currentBlock?.put(k, v)
                        }
                    }
                    continue
                }
            }

            val block = currentBlock ?: continue
            val kv = parseKeyValueLine(trimmed) ?: continue
            val (key, value) = kv

            if (indent > itemIndent + 2 && currentNestedKey != null && currentNestedMap != null) {
                currentNestedMap!![key] = value
            } else {
                currentNestedKey?.let { nk ->
                    currentNestedMap?.let { nm -> block[nk] = nm }
                }
                currentNestedKey = null
                currentNestedMap = null

                if (value is String && value.isEmpty()) {
                    currentNestedKey = key
                    currentNestedMap = mutableMapOf()
                } else if (value is String && value.startsWith("{") && value.endsWith("}")) {
                    block[key] = parseYamlFlowObject(value)
                } else {
                    block[key] = value
                }
            }
        }
        flushBlock()
        return result
    }

    private fun parseYamlFlowObject(text: String): Map<String, Any> {
        val inner = text.trim().removePrefix("{").removeSuffix("}").trim()
        if (inner.isEmpty()) return emptyMap()

        val result = mutableMapOf<String, Any>()
        val tokens = splitTopLevel(inner, ',')
        for (token in tokens) {
            val pair = parseKeyValueLine(token.trim()) ?: continue
            val (k, v) = pair
            if (v is String && v.startsWith("{") && v.endsWith("}")) {
                result[k] = parseYamlFlowObject(v)
            } else {
                result[k] = v
            }
        }
        return result
    }

    private fun splitTopLevel(input: String, delimiter: Char): List<String> {
        val parts = mutableListOf<String>()
        val sb = StringBuilder()
        var braceDepth = 0
        var bracketDepth = 0
        var inSingle = false
        var inDouble = false
        var escaped = false

        for (ch in input) {
            if (escaped) {
                sb.append(ch)
                escaped = false
                continue
            }
            if (ch == '\\' && inDouble) {
                sb.append(ch)
                escaped = true
                continue
            }
            when {
                ch == '\'' && !inDouble -> inSingle = !inSingle
                ch == '"' && !inSingle -> inDouble = !inDouble
                !inSingle && !inDouble && ch == '{' -> braceDepth++
                !inSingle && !inDouble && ch == '}' -> braceDepth = (braceDepth - 1).coerceAtLeast(0)
                !inSingle && !inDouble && ch == '[' -> bracketDepth++
                !inSingle && !inDouble && ch == ']' -> bracketDepth = (bracketDepth - 1).coerceAtLeast(0)
            }
            if (ch == delimiter && !inSingle && !inDouble && braceDepth == 0 && bracketDepth == 0) {
                parts.add(sb.toString())
                sb.clear()
            } else {
                sb.append(ch)
            }
        }
        if (sb.isNotEmpty()) parts.add(sb.toString())
        return parts
    }

    private fun parseKeyValueLine(line: String): Pair<String, Any>? {
        val colonIdx = findKeyValueColon(line)
        if (colonIdx <= 0) return null
        val key = unquoteYaml(line.substring(0, colonIdx).trim()).lowercase()
        val rawValue = line.substring(colonIdx + 1).trim()
        val isQuoted = rawValue.length >= 2 &&
            ((rawValue.startsWith("\"") && rawValue.endsWith("\"")) ||
                (rawValue.startsWith("'") && rawValue.endsWith("'")))
        // YAML 中未加引号的 null / ~ 表示空值，避免被当成字面量字符串 "null" 写入 Sing-box 配置
        val value = if (!isQuoted && (rawValue.equals("null", ignoreCase = true) || rawValue == "~")) {
            ""
        } else {
            unquoteYaml(rawValue)
        }
        return key to value
    }

    private fun findKeyValueColon(line: String): Int {
        var inSingle = false
        var inDouble = false
        for (i in line.indices) {
            val ch = line[i]
            if (ch == '\'' && !inDouble) inSingle = !inSingle
            else if (ch == '"' && !inSingle) inDouble = !inDouble
            else if (ch == ':' && !inSingle && !inDouble) {
                if (i == line.lastIndex || line[i + 1].isWhitespace()) {
                    return i
                }
            }
        }
        return line.indexOf(':')
    }

    private fun unquoteYaml(raw: String): String {
        val s = raw.trim()
        if (s.length >= 2 && ((s.startsWith("\"") && s.endsWith("\"")) ||
                (s.startsWith("'") && s.endsWith("'")))) {
            return s.substring(1, s.length - 1)
        }
        return s
    }

    private fun Map<String, Any>.str(vararg keys: String): String {
        for (k in keys) {
            val v = this[k]?.toString()?.trim()
            if (!v.isNullOrEmpty()) return v
        }
        return ""
    }

    private fun Map<String, Any>.intVal(vararg keys: String, default: Int = 0): Int {
        for (k in keys) {
            val v = this[k]?.toString()?.trim()?.toIntOrNull()
            if (v != null) return v
        }
        return default
    }

    private fun Map<String, Any>.boolVal(vararg keys: String, default: Boolean = false): Boolean {
        for (k in keys) {
            val v = this[k]?.toString()?.trim()?.lowercase() ?: continue
            if (v == "true" || v == "1" || v == "yes") return true
            if (v == "false" || v == "0" || v == "no") return false
        }
        return default
    }

    @Suppress("UNCHECKED_CAST")
    private fun Map<String, Any>.subMap(key: String): Map<String, Any> {
        return this[key] as? Map<String, Any> ?: emptyMap()
    }

    private val VALID_SS_METHODS = setOf(
        "none",
        "aes-128-gcm", "aes-192-gcm", "aes-256-gcm",
        "chacha20-ietf-poly1305", "xchacha20-ietf-poly1305",
        "2022-blake3-aes-128-gcm", "2022-blake3-aes-256-gcm", "2022-blake3-chacha20-poly1305"
    )

    private val VALID_VMESS_SECURITIES = setOf(
        "auto", "none", "zero", "aes-128-gcm", "chacha20-poly1305"
    )

    private val VALID_UTLS_FINGERPRINTS = setOf(
        "chrome", "firefox", "edge", "safari", "360", "qq", "ios", "android", "random", "randomized"
    )

    private val HEX_SHORT_ID_REGEX = Regex("^[0-9a-fA-F]{1,16}$")

    internal fun sanitizeVlessFlow(rawFlow: String, hasTls: Boolean, hasTransport: Boolean): String? {
        if (!hasTls || hasTransport) return null
        val normalized = rawFlow.trim().lowercase()
        return when (normalized) {
            "xtls-rprx-vision", "xtls-rprx-vision-udp443" -> "xtls-rprx-vision"
            else -> null
        }
    }

    internal fun sanitizeUtlsFingerprint(rawFp: String, requireForReality: Boolean): String? {
        val normalized = rawFp.trim().lowercase()
        return when {
            normalized in VALID_UTLS_FINGERPRINTS -> normalized
            requireForReality -> "chrome"
            else -> null
        }
    }

    internal fun sanitizeRealityShortId(rawSid: String): String? {
        val trimmed = rawSid.trim()
        return trimmed.takeIf { HEX_SHORT_ID_REGEX.matches(it) }
    }

    private fun convertClashProxyMapToSingBox(map: Map<String, Any>): JSONObject? {
        val type = map.str("type").lowercase()
        val tag = map.str("name").ifBlank { return null }
        val server = map.str("server").ifBlank { return null }
        if (server.any { it.isWhitespace() }) return null
        val port = map.intVal("port")
        if (port !in 1..65535) return null

        return when (type) {
            "ss", "shadowsocks" -> {
                val method = map.str("cipher", "method").lowercase().ifBlank { return null }
                if (method !in VALID_SS_METHODS) return null
                val password = map.str("password")
                JSONObject().apply {
                    put("type", "shadowsocks")
                    put("tag", tag)
                    put("server", server)
                    put("server_port", port)
                    put("method", method)
                    put("password", password)
                }
            }

            "vmess" -> {
                val uuid = map.str("uuid").ifBlank { return null }
                val rawCipher = map.str("cipher").lowercase()
                val security = if (rawCipher in VALID_VMESS_SECURITIES) rawCipher else "auto"
                JSONObject().apply {
                    put("type", "vmess")
                    put("tag", tag)
                    put("server", server)
                    put("server_port", port)
                    put("uuid", uuid)
                    put("security", security)
                    put("alter_id", map.intVal("alterid", "alter-id", default = 0))
                    attachClashTlsAndTransport(this, map, defaultTls = false)
                }
            }

            "vless" -> {
                val uuid = map.str("uuid").ifBlank { return null }
                JSONObject().apply {
                    put("type", "vless")
                    put("tag", tag)
                    put("server", server)
                    put("server_port", port)
                    put("uuid", uuid)
                    attachClashTlsAndTransport(this, map, defaultTls = false)
                    val flow = sanitizeVlessFlow(
                        rawFlow = map.str("flow"),
                        hasTls = optJSONObject("tls")?.optBoolean("enabled", false) == true,
                        hasTransport = has("transport")
                    )
                    if (flow != null) put("flow", flow)
                }
            }

            "trojan" -> {
                val password = map.str("password").ifBlank { return null }
                JSONObject().apply {
                    put("type", "trojan")
                    put("tag", tag)
                    put("server", server)
                    put("server_port", port)
                    put("password", password)
                    attachClashTlsAndTransport(this, map, defaultTls = true)
                }
            }

            "hysteria2", "hy2" -> {
                val password = map.str("password", "auth").ifBlank { return null }
                JSONObject().apply {
                    put("type", "hysteria2")
                    put("tag", tag)
                    put("server", server)
                    put("server_port", port)
                    put("password", password)
                    val obfsType = map.str("obfs").lowercase()
                    val obfsPwd = map.str("obfs-password")
                    if (obfsType == "salamander" && obfsPwd.isNotBlank()) {
                        put("obfs", JSONObject().put("type", "salamander").put("password", obfsPwd))
                    }
                    put(
                        "tls",
                        JSONObject().apply {
                            put("enabled", true)
                            val sni = map.str("sni", "servername")
                            if (sni.isNotBlank()) put("server_name", sni)
                            if (map.boolVal("skip-cert-verify")) put("insecure", true)
                        }
                    )
                }
            }

            "tuic" -> {
                val uuid = map.str("uuid").ifBlank { return null }
                val password = map.str("password")
                JSONObject().apply {
                    put("type", "tuic")
                    put("tag", tag)
                    put("server", server)
                    put("server_port", port)
                    put("uuid", uuid)
                    if (password.isNotBlank()) put("password", password)
                    put(
                        "tls",
                        JSONObject().apply {
                            put("enabled", true)
                            val sni = map.str("sni", "servername")
                            if (sni.isNotBlank()) put("server_name", sni)
                            if (map.boolVal("skip-cert-verify")) put("insecure", true)
                        }
                    )
                }
            }

            "socks5" -> JSONObject().apply {
                put("type", "socks")
                put("tag", tag)
                put("server", server)
                put("server_port", port)
                val user = map.str("username")
                val pwd = map.str("password")
                if (user.isNotBlank()) put("username", user)
                if (pwd.isNotBlank()) put("password", pwd)
            }

            "http" -> JSONObject().apply {
                put("type", "http")
                put("tag", tag)
                put("server", server)
                put("server_port", port)
                val user = map.str("username")
                val pwd = map.str("password")
                if (user.isNotBlank()) put("username", user)
                if (pwd.isNotBlank()) put("password", pwd)
                if (map.boolVal("tls")) {
                    put("tls", JSONObject().put("enabled", true).put("insecure", map.boolVal("skip-cert-verify")))
                }
            }

            else -> null
        }
    }

    private fun attachClashTlsAndTransport(
        outbound: JSONObject,
        map: Map<String, Any>,
        defaultTls: Boolean
    ) {
        val realityOpts = map.subMap("reality-opts")
        val tlsEnabled = defaultTls || map.boolVal("tls") || realityOpts.isNotEmpty()
        if (tlsEnabled) {
            val tlsObj = JSONObject().apply {
                put("enabled", true)
                val sni = map.str("servername", "sni")
                if (sni.isNotBlank()) put("server_name", sni)
                if (map.boolVal("skip-cert-verify")) put("insecure", true)
                val realityPubKey = realityOpts.str("public-key")
                val hasValidReality = realityPubKey.isNotBlank()
                val fp = sanitizeUtlsFingerprint(
                    rawFp = map.str("client-fingerprint"),
                    requireForReality = hasValidReality
                )
                if (fp != null) {
                    put("utls", JSONObject().put("enabled", true).put("fingerprint", fp))
                }
                if (hasValidReality) {
                    put(
                        "reality",
                        JSONObject().apply {
                            put("enabled", true)
                            put("public_key", realityPubKey)
                            val sid = sanitizeRealityShortId(realityOpts.str("short-id"))
                            if (sid != null) put("short_id", sid)
                        }
                    )
                }
            }
            outbound.put("tls", tlsObj)
        }

        when (map.str("network").lowercase()) {
            "ws" -> {
                val wsOpts = map.subMap("ws-opts")
                val headers = wsOpts.subMap("headers")
                val host = headers.str("host").ifBlank { wsOpts.str("host") }
                outbound.put(
                    "transport",
                    JSONObject().apply {
                        put("type", "ws")
                        put("path", wsOpts.str("path").ifBlank { "/" })
                        if (host.isNotBlank()) {
                            put("headers", JSONObject().put("Host", host))
                        }
                    }
                )
            }

            "grpc" -> {
                val grpcOpts = map.subMap("grpc-opts")
                val serviceName = grpcOpts.str("grpc-service-name", "service-name")
                if (serviceName.isNotBlank()) {
                    outbound.put(
                        "transport",
                        JSONObject().apply {
                            put("type", "grpc")
                            put("service_name", serviceName)
                        }
                    )
                }
            }
        }
    }

    // ==================== Base64 / Share URI -> Sing-box Outbound 解析 ====================

    private fun extractShareUriLines(raw: String): List<String> {
        val directLines = raw.lines().map { it.trim() }.filter { isShareUri(it) }
        if (directLines.isNotEmpty()) return directLines

        val compact = raw.replace("\\s+".toRegex(), "")
        val decoded = runCatching {
            decodeBase64Flexible(compact)
        }.getOrNull().orEmpty()

        return decoded.lines().map { it.trim() }.filter { isShareUri(it) }
    }

    private fun isShareUri(line: String): Boolean {
        val lower = line.lowercase()
        return lower.startsWith("vmess://") ||
            lower.startsWith("vless://") ||
            lower.startsWith("trojan://") ||
            lower.startsWith("ss://") ||
            lower.startsWith("hysteria2://") ||
            lower.startsWith("hy2://")
    }

    private fun parseShareUrisToSingBoxOutbounds(lines: List<String>): List<JSONObject> {
        return lines.mapNotNull { line ->
            runCatching {
                when {
                    line.startsWith("vmess://", ignoreCase = true) -> parseVmessUri(line)
                    line.startsWith("vless://", ignoreCase = true) -> parseVlessUri(line)
                    line.startsWith("trojan://", ignoreCase = true) -> parseTrojanUri(line)
                    line.startsWith("ss://", ignoreCase = true) -> parseSsUri(line)
                    line.startsWith("hysteria2://", ignoreCase = true) ||
                        line.startsWith("hy2://", ignoreCase = true) -> parseHysteria2Uri(line)
                    else -> null
                }
            }.getOrNull()
        }
    }

    private fun decodeBase64Flexible(input: String): String {
        val cleaned = input.trim().replace("-", "+").replace("_", "/")
        val padded = cleaned.padEnd(((cleaned.length + 3) / 4) * 4, '=')
        return String(Base64.decode(padded, Base64.DEFAULT), Charsets.UTF_8)
    }

    /**
     * 仅做百分号解码，不把 '+' 当作空格（分享链接 fragment / query 中 '+' 常是字面量）。
     */
    private fun decodePercentComponent(raw: String): String {
        return runCatching {
            URLDecoder.decode(raw.replace("+", "%2B"), "UTF-8")
        }.getOrDefault(raw)
    }

    private fun parseQueryParams(query: String?): Map<String, String> {
        if (query.isNullOrBlank()) return emptyMap()
        return query.split("&").mapNotNull { pair ->
            val kv = pair.split("=", limit = 2)
            if (kv[0].isBlank()) null
            else kv[0].lowercase() to decodePercentComponent(kv.getOrElse(1) { "" })
        }.toMap()
    }

    private fun decodeFragment(fragment: String?, fallback: String): String {
        if (fragment.isNullOrBlank()) return fallback
        return decodePercentComponent(fragment)
            .trim()
            .ifBlank { fallback }
    }

    private fun parseVmessUri(uri: String): JSONObject? {
        val b64 = uri.substringAfter("://").trim()
        val json = JSONObject(decodeBase64Flexible(b64))
        val server = json.optString("add").ifBlank { return null }
        val port = json.optString("port").toIntOrNull() ?: json.optInt("port", 0)
        val uuid = json.optString("id").ifBlank { return null }
        if (port <= 0) return null
        val tag = json.optString("ps").ifBlank { "$server:$port" }

        return JSONObject().apply {
            put("type", "vmess")
            put("tag", tag)
            put("server", server)
            put("server_port", port)
            put("uuid", uuid)
            val security = json.optString("scy").trim().lowercase()
                .takeIf { it in VALID_VMESS_SECURITIES } ?: "auto"
            put("security", security)
            put("alter_id", json.optString("aid").toIntOrNull() ?: json.optInt("aid", 0))

            if (json.optString("tls").equals("tls", ignoreCase = true)) {
                val sni = json.optString("sni").ifBlank { json.optString("host") }
                put(
                    "tls",
                    JSONObject().apply {
                        put("enabled", true)
                        if (sni.isNotBlank()) put("server_name", sni)
                    }
                )
            }
            if (json.optString("net").equals("ws", ignoreCase = true)) {
                val path = json.optString("path").ifBlank { "/" }
                val host = json.optString("host")
                put(
                    "transport",
                    JSONObject().apply {
                        put("type", "ws")
                        put("path", path)
                        if (host.isNotBlank()) put("headers", JSONObject().put("Host", host))
                    }
                )
            }
        }
    }

    private fun parseVlessUri(raw: String): JSONObject? {
        val rawFragment = raw.substringAfter("#", "").takeIf { raw.contains("#") }
        val uri = URI(raw.substringBefore("#"))
        val uuid = uri.userInfo?.takeIf { it.isNotBlank() } ?: return null
        val host = uri.host?.takeIf { it.isNotBlank() } ?: return null
        val port = uri.port.takeIf { it > 0 } ?: 443
        val params = parseQueryParams(uri.rawQuery)
        val tag = decodeFragment(rawFragment, "$host:$port")

        return JSONObject().apply {
            put("type", "vless")
            put("tag", tag)
            put("server", host)
            put("server_port", port)
            put("uuid", uuid)
            val security = params["security"].orEmpty().lowercase()
            val realityPubKey = params["pbk"].orEmpty().trim()
            val hasValidReality = security == "reality" && realityPubKey.isNotBlank()
            if (security == "tls" || hasValidReality) {
                put(
                    "tls",
                    JSONObject().apply {
                        put("enabled", true)
                        params["sni"]?.takeIf { it.isNotBlank() && !it.equals("null", ignoreCase = true) }
                            ?.let { put("server_name", it) }
                        if (params["allowinsecure"] == "1" || params["insecure"] == "1") {
                            put("insecure", true)
                        }
                        val fp = sanitizeUtlsFingerprint(
                            rawFp = params["fp"].orEmpty(),
                            requireForReality = hasValidReality
                        )
                        if (fp != null) {
                            put("utls", JSONObject().put("enabled", true).put("fingerprint", fp))
                        }
                        if (hasValidReality) {
                            put(
                                "reality",
                                JSONObject().apply {
                                    put("enabled", true)
                                    put("public_key", realityPubKey)
                                    sanitizeRealityShortId(params["sid"].orEmpty())
                                        ?.let { put("short_id", it) }
                                }
                            )
                        }
                    }
                )
            }

            when (params["type"].orEmpty().lowercase()) {
                "ws" -> put(
                    "transport",
                    JSONObject().apply {
                        put("type", "ws")
                        put("path", params["path"].orEmpty().ifBlank { "/" })
                        params["host"]?.takeIf { it.isNotBlank() }?.let {
                            put("headers", JSONObject().put("Host", it))
                        }
                    }
                )
                "grpc" -> {
                    val serviceName = params["servicename"].orEmpty().trim()
                    if (serviceName.isNotBlank()) {
                        put(
                            "transport",
                            JSONObject().apply {
                                put("type", "grpc")
                                put("service_name", serviceName)
                            }
                        )
                    }
                }
            }

            val flow = sanitizeVlessFlow(
                rawFlow = params["flow"].orEmpty(),
                hasTls = optJSONObject("tls")?.optBoolean("enabled", false) == true,
                hasTransport = has("transport")
            )
            if (flow != null) put("flow", flow)
        }
    }

    private fun parseTrojanUri(raw: String): JSONObject? {
        val rawFragment = raw.substringAfter("#", "").takeIf { raw.contains("#") }
        val uri = URI(raw.substringBefore("#"))
        val password = uri.userInfo?.takeIf { it.isNotBlank() } ?: return null
        val host = uri.host?.takeIf { it.isNotBlank() } ?: return null
        val port = uri.port.takeIf { it > 0 } ?: 443
        val params = parseQueryParams(uri.rawQuery)
        val tag = decodeFragment(rawFragment, "$host:$port")

        return JSONObject().apply {
            put("type", "trojan")
            put("tag", tag)
            put("server", host)
            put("server_port", port)
            // URI.userInfo 已完成百分号解码，不能再次 URLDecoder（否则 '+' 会被错误转成空格）
            put("password", password)
            put(
                "tls",
                JSONObject().apply {
                    put("enabled", true)
                    params["sni"]?.takeIf { it.isNotBlank() }?.let { put("server_name", it) }
                    if (params["allowinsecure"] == "1" || params["insecure"] == "1") {
                        put("insecure", true)
                    }
                }
            )
            if (params["type"].equals("ws", ignoreCase = true)) {
                put(
                    "transport",
                    JSONObject().apply {
                        put("type", "ws")
                        put("path", params["path"].orEmpty().ifBlank { "/" })
                        params["host"]?.takeIf { it.isNotBlank() }?.let {
                            put("headers", JSONObject().put("Host", it))
                        }
                    }
                )
            }
        }
    }

    private fun parseSsUri(raw: String): JSONObject? {
        val withoutScheme = raw.substringAfter("://")
        val fragment = withoutScheme.substringAfter("#", "").takeIf { withoutScheme.contains("#") }
        val mainPart = withoutScheme.substringBefore("#").substringBefore("?")

        val (userInfo, hostPort) = if (mainPart.contains("@")) {
            val left = mainPart.substringBefore("@")
            val decodedLeft = if (left.contains(":")) decodePercentComponent(left) else decodeBase64Flexible(left)
            decodedLeft to mainPart.substringAfter("@")
        } else {
            val decoded = decodeBase64Flexible(mainPart)
            decoded.substringBefore("@") to decoded.substringAfter("@")
        }

        val method = userInfo.substringBefore(":").lowercase()
        val password = userInfo.substringAfter(":", "")
        val host = hostPort.substringBeforeLast(":").removePrefix("[").removeSuffix("]")
        val port = hostPort.substringAfterLast(":").toIntOrNull() ?: return null
        if (method !in VALID_SS_METHODS || host.isBlank() || port !in 1..65535) return null

        val tag = decodeFragment(fragment, "$host:$port")
        return JSONObject().apply {
            put("type", "shadowsocks")
            put("tag", tag)
            put("server", host)
            put("server_port", port)
            put("method", method)
            put("password", password)
        }
    }

    private fun parseHysteria2Uri(raw: String): JSONObject? {
        val rawFragment = raw.substringAfter("#", "").takeIf { raw.contains("#") }
        val normalized = raw.substringBefore("#")
            .replaceFirst(Regex("^hy2://", RegexOption.IGNORE_CASE), "hysteria2://")
        val uri = URI(normalized)
        val password = uri.userInfo?.takeIf { it.isNotBlank() } ?: return null
        val host = uri.host?.takeIf { it.isNotBlank() } ?: return null
        val port = uri.port.takeIf { it > 0 } ?: 443
        val params = parseQueryParams(uri.rawQuery)
        val tag = decodeFragment(rawFragment, "$host:$port")

        return JSONObject().apply {
            put("type", "hysteria2")
            put("tag", tag)
            put("server", host)
            put("server_port", port)
            // URI.userInfo 已完成百分号解码，避免二次解码破坏含 '+' 的密码
            put("password", password)
            val obfs = params["obfs"]?.trim()?.lowercase().orEmpty()
            val obfsPwd = params["obfs-password"].orEmpty().trim()
            if (obfs == "salamander" && obfsPwd.isNotBlank()) {
                put("obfs", JSONObject().put("type", "salamander").put("password", obfsPwd))
            }
            put(
                "tls",
                JSONObject().apply {
                    put("enabled", true)
                    params["sni"]?.takeIf { it.isNotBlank() }?.let { put("server_name", it) }
                    if (params["insecure"] == "1") put("insecure", true)
                }
            )
        }
    }
}
