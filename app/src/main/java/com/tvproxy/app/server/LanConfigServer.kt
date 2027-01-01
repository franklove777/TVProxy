package com.tvproxy.app.server

import android.util.Base64
import android.util.Log
import com.tvproxy.app.core.ConnectivityChecker
import com.tvproxy.app.data.ConfigRepository
import com.tvproxy.app.data.SubscriptionConverter
import com.tvproxy.app.model.InstalledAppInfo
import com.tvproxy.app.model.IpEndpointInfo
import com.tvproxy.app.model.OutboundMode
import com.tvproxy.app.model.SplitTunnelConfig
import com.tvproxy.app.model.SplitTunnelMode
import com.tvproxy.app.model.SubscriptionProfile
import com.tvproxy.app.model.TVProxyUiState
import com.tvproxy.app.vpn.VpnStateHolder
import fi.iki.elonen.NanoHTTPD
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 轻量级局域网 HTTP 配置服务（基于 NanoHTTPD，默认监听 0.0.0.0:8080）。
 *
 * 手机端采用 FlClash 暖白 Material 3 风格，支持：
 * - 多订阅档案管理（URL 订阅拉取、流量与到期日期解析、一键切换、单条/全部刷新、删除）
 * - 二维码拍照/选图识别导入（内置 ZXing 解码，无需外部 CDN，兼容所有局域网 HTTP 手机浏览器）
 * - 本地文件导入与高级手动配置编辑（自动兼容 Sing-box JSON / Clash YAML / Base64 节点链接）
 * - 应用级白名单/黑名单分流管理
 */
class LanConfigServer(
    port: Int = DEFAULT_PORT,
    private val configRepository: ConfigRepository,
    private val installedAppsProvider: () -> List<InstalledAppInfo>,
    private val onRefreshInstalledApps: () -> List<InstalledAppInfo> = installedAppsProvider,
    private val uiStateProvider: () -> TVProxyUiState = { TVProxyUiState() },
    private val onConfigUpdated: () -> Unit,
    private val onSplitTunnelUpdated: (SplitTunnelConfig) -> Unit,
    private val onOutboundModeUpdated: (OutboundMode) -> Unit = {},
    private val onSelectNode: (String?, String) -> Pair<Boolean, String> = { _, _ -> false to "不支持切换节点" },
    private val onTestAllDelays: (String?) -> Unit = {},
    private val onSetHideTimeoutNodes: (Boolean) -> Unit = {},
    private val onToggleVpn: () -> Pair<Boolean, String> = { false to "请在电视端操作开关" },
    private val onCheckServices: () -> Unit = {},
    private val onRefreshIpInfo: () -> Unit = {},
    private val crashLogProvider: () -> String = { "" },
    cacheDir: File? = null
) : NanoHTTPD("0.0.0.0", port) {

    init {
        if (cacheDir != null) {
            val httpTmpDir = File(cacheDir, "nanohttpd_tmp").apply { mkdirs() }
            setTempFileManagerFactory(object : TempFileManagerFactory {
                override fun create(): TempFileManager = object : TempFileManager {
                    private val tempFiles = mutableListOf<TempFile>()

                    override fun clear() {
                        tempFiles.forEach { runCatching { it.delete() } }
                        tempFiles.clear()
                    }

                    override fun createTempFile(filenameHint: String?): TempFile {
                        val file = DefaultTempFile(httpTmpDir)
                        tempFiles.add(file)
                        return file
                    }
                }
            })
        }
    }

    override fun serve(session: IHTTPSession): Response {
        val uri = session.uri ?: "/"
        val method = session.method

        if (method == Method.OPTIONS) {
            return withCors(newFixedLengthResponse(Response.Status.OK, MIME_PLAINTEXT, ""))
        }

        return try {
            val response = when {
                method == Method.GET && uri == "/" -> serveMobileWebUi()
                method == Method.GET && uri == "/api/status" -> handleGetStatus()
                method == Method.GET && uri == "/api/config" -> handleGetConfig()
                method == Method.POST && uri == "/api/config" -> handlePostConfig(session)
                method == Method.GET && uri == "/api/profiles" -> handleGetProfiles()
                method == Method.POST && uri == "/api/profiles/import-url" -> handleImportProfileUrl(session)
                method == Method.POST && uri == "/api/profiles/import-content" -> handleImportProfileContent(session)
                method == Method.POST && uri == "/api/profiles/select" -> handleSelectProfile(session)
                method == Method.POST && uri == "/api/profiles/refresh" -> handleRefreshProfile(session)
                method == Method.POST && uri == "/api/profiles/delete" -> handleDeleteProfile(session)
                method == Method.POST && uri == "/api/qr/decode" -> handleDecodeQr(session)
                method == Method.GET && uri == "/api/apps" -> handleGetApps(session)
                method == Method.POST && uri == "/api/split-tunnel" -> handlePostSplitTunnel(session)
                method == Method.POST && uri == "/api/outbound-mode" -> handlePostOutboundMode(session)
                method == Method.GET && uri == "/api/nodes" -> handleGetNodes()
                method == Method.POST && uri == "/api/nodes/select" -> handleSelectNode(session)
                method == Method.POST && uri == "/api/nodes/test-all" -> handleTestAllNodes(session)
                method == Method.POST && uri == "/api/nodes/hide-timeout" -> handleSetHideTimeout(session)
                method == Method.POST && uri == "/api/vpn/toggle" -> handleToggleVpn()
                method == Method.GET && uri == "/api/services" -> handleGetServices()
                method == Method.POST && uri == "/api/services/check" -> handleCheckServices()
                method == Method.GET && uri == "/api/ip-info" -> handleGetIpInfo()
                method == Method.POST && uri == "/api/ip-info/refresh" -> handleRefreshIpInfo()
                method == Method.GET && uri == "/api/crash" -> newFixedLengthResponse(
                    Response.Status.OK,
                    "text/plain; charset=utf-8",
                    crashLogProvider().ifBlank { "No crash recorded." }
                )
                else -> jsonResponse(
                    Response.Status.NOT_FOUND,
                    JSONObject().put("error", "Not Found: $uri")
                )
            }
            withCors(response)
        } catch (e: Throwable) {
            Log.e(TAG, "Error serving $method $uri", e)
            withCors(
                jsonResponse(
                    Response.Status.INTERNAL_ERROR,
                    JSONObject().put("ok", false).put("error", e.message ?: "Internal server error")
                )
            )
        }
    }

    private fun handleGetStatus(): Response {
        val split = configRepository.splitTunnelConfig.value
        val activeProfile = configRepository.getActiveProfile()
        val ui = uiStateProvider()
        val payload = JSONObject().apply {
            put("coreName", configRepository.coreName)
            put("configFormat", configRepository.configFormat)
            put("vpnState", VpnStateHolder.state.value.name)
            put("vpnMessage", VpnStateHolder.message.value)
            put("splitMode", split.mode.name)
            put("splitPackageCount", split.packages.size)
            put("outboundMode", configRepository.outboundMode.value.apiValue)
            put("installedAppCount", installedAppsProvider().size)
            put("activeProfileName", activeProfile?.name ?: "默认配置")
            put("activeProfileNodeCount", ui.nodes.size.takeIf { it > 0 } ?: (activeProfile?.nodeCount ?: 0))
            put("profileCount", configRepository.profiles.value.size)
            put("selectedNodeName", ui.selectedNodeName)
            put("activeGroupName", ui.activeGroupName)
            put("downloadBps", ui.traffic.downloadBytesPerSec)
            put("uploadBps", ui.traffic.uploadBytesPerSec)
            put("activeConnections", ui.connections.activeConnections)
            put("uploadTotalBytes", ui.connections.uploadTotalBytes)
            put("downloadTotalBytes", ui.connections.downloadTotalBytes)
            put("totalTrafficBytes", ui.connections.downloadTotalBytes + ui.connections.uploadTotalBytes)
            put("memoryUsageBytes", ui.memoryUsageBytes)
            put(
                "trafficHistory",
                JSONArray().apply {
                    ui.trafficHistory.takeLast(40).forEach { s ->
                        put(JSONArray().put(s.uploadBps).put(s.downloadBps))
                    }
                }
            )
        }
        return jsonResponse(Response.Status.OK, payload)
    }

    private fun handleGetProfiles(): Response {
        val activeId = configRepository.activeProfileId.value
        val list = configRepository.profiles.value
        val arr = JSONArray().apply {
            list.forEach { put(profileToJson(it)) }
        }
        return jsonResponse(
            Response.Status.OK,
            JSONObject()
                .put("activeProfileId", activeId ?: JSONObject.NULL)
                .put("profiles", arr)
        )
    }

    private fun handleImportProfileUrl(session: IHTTPSession): Response {
        val body = readRequestBody(session)
        if (body.isBlank()) {
            return jsonResponse(Response.Status.BAD_REQUEST, JSONObject().put("error", "请求内容不能为空"))
        }
        val obj = JSONObject(body)
        val url = obj.optString("url").trim()
        val name = obj.optString("name").trim().ifBlank { null }
        if (url.isBlank()) {
            return jsonResponse(Response.Status.BAD_REQUEST, JSONObject().put("error", "请输入订阅链接 URL"))
        }

        // 若粘贴的其实是节点分享链接（vmess://、vless:// 等），自动转入内容导入流程
        val lower = url.lowercase()
        val result = if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
            configRepository.importProfileFromContent(url, name ?: "分享节点订阅")
        } else {
            configRepository.importProfileFromUrl(url, name)
        }

        return result.fold(
            onSuccess = { (profile, sourceFormat) ->
                onConfigUpdated()
                jsonResponse(
                    Response.Status.OK,
                    JSONObject()
                        .put("ok", true)
                        .put("profile", profileToJson(profile))
                        .put(
                            "message",
                            "导入成功（$sourceFormat，解析 ${profile.nodeCount} 个节点）并已同步至 TV"
                        )
                )
            },
            onFailure = { err ->
                jsonResponse(
                    Response.Status.BAD_REQUEST,
                    JSONObject()
                        .put("ok", false)
                        .put("error", err.message ?: "订阅导入失败")
                )
            }
        )
    }

    private fun handleImportProfileContent(session: IHTTPSession): Response {
        val body = readRequestBody(session)
        if (body.isBlank()) {
            return jsonResponse(Response.Status.BAD_REQUEST, JSONObject().put("error", "导入内容不能为空"))
        }
        val obj = JSONObject(body)
        val content = obj.optString("content").trim()
        val name = obj.optString("name").trim().ifBlank { null }
        if (content.isBlank()) {
            return jsonResponse(Response.Status.BAD_REQUEST, JSONObject().put("error", "配置内容不能为空"))
        }

        return configRepository.importProfileFromContent(content, name).fold(
            onSuccess = { (profile, sourceFormat) ->
                onConfigUpdated()
                jsonResponse(
                    Response.Status.OK,
                    JSONObject()
                        .put("ok", true)
                        .put("profile", profileToJson(profile))
                        .put(
                            "message",
                            "导入成功（$sourceFormat，解析 ${profile.nodeCount} 个节点）并已同步至 TV"
                        )
                )
            },
            onFailure = { err ->
                jsonResponse(
                    Response.Status.BAD_REQUEST,
                    JSONObject()
                        .put("ok", false)
                        .put("error", err.message ?: "配置解析失败")
                )
            }
        )
    }

    private fun handleSelectProfile(session: IHTTPSession): Response {
        val obj = JSONObject(readRequestBody(session))
        val id = obj.optString("id").trim()
        if (id.isBlank()) {
            return jsonResponse(Response.Status.BAD_REQUEST, JSONObject().put("error", "缺少订阅 ID"))
        }
        return configRepository.selectProfile(id).fold(
            onSuccess = { profile ->
                onConfigUpdated()
                jsonResponse(
                    Response.Status.OK,
                    JSONObject()
                        .put("ok", true)
                        .put("message", "已切换至「${profile.name}」并同步 TV")
                )
            },
            onFailure = { err ->
                jsonResponse(
                    Response.Status.BAD_REQUEST,
                    JSONObject().put("ok", false).put("error", err.message ?: "切换失败")
                )
            }
        )
    }

    private fun handleRefreshProfile(session: IHTTPSession): Response {
        val obj = JSONObject(readRequestBody(session))
        val refreshAll = obj.optBoolean("all", false)
        if (refreshAll) {
            val urlProfiles = configRepository.profiles.value.filter { it.url.isNotBlank() }
            if (urlProfiles.isEmpty()) {
                return jsonResponse(
                    Response.Status.BAD_REQUEST,
                    JSONObject().put("ok", false).put("error", "暂无可在线更新的 URL 订阅")
                )
            }
            var successCount = 0
            urlProfiles.forEach { p ->
                if (configRepository.refreshProfile(p.id).isSuccess) successCount++
            }
            if (successCount > 0) onConfigUpdated()
            return jsonResponse(
                Response.Status.OK,
                JSONObject()
                    .put("ok", successCount > 0)
                    .put("message", "已更新 $successCount / ${urlProfiles.size} 个云端订阅")
            )
        }

        val id = obj.optString("id").trim()
        if (id.isBlank()) {
            return jsonResponse(Response.Status.BAD_REQUEST, JSONObject().put("error", "缺少订阅 ID"))
        }
        return configRepository.refreshProfile(id).fold(
            onSuccess = { profile ->
                if (configRepository.activeProfileId.value == profile.id) {
                    onConfigUpdated()
                }
                jsonResponse(
                    Response.Status.OK,
                    JSONObject()
                        .put("ok", true)
                        .put("profile", profileToJson(profile))
                        .put("message", "已更新「${profile.name}」（${profile.nodeCount} 个节点）")
                )
            },
            onFailure = { err ->
                jsonResponse(
                    Response.Status.BAD_REQUEST,
                    JSONObject().put("ok", false).put("error", err.message ?: "刷新失败")
                )
            }
        )
    }

    private fun handleDeleteProfile(session: IHTTPSession): Response {
        val obj = JSONObject(readRequestBody(session))
        val id = obj.optString("id").trim()
        val deleted = configRepository.deleteProfile(id)
        if (!deleted) {
            return jsonResponse(
                Response.Status.NOT_FOUND,
                JSONObject().put("ok", false).put("error", "未找到该订阅")
            )
        }
        onConfigUpdated()
        return jsonResponse(
            Response.Status.OK,
            JSONObject().put("ok", true).put("message", "已删除订阅配置")
        )
    }

    private fun handleDecodeQr(session: IHTTPSession): Response {
        val body = readRequestBody(session)
        if (body.isBlank()) {
            return jsonResponse(Response.Status.BAD_REQUEST, JSONObject().put("error", "未收到二维码图片数据"))
        }
        val obj = JSONObject(body)
        val rawBase64 = obj.optString("imageBase64").trim()
        if (rawBase64.isBlank()) {
            return jsonResponse(Response.Status.BAD_REQUEST, JSONObject().put("error", "图片内容为空"))
        }
        val pureBase64 = rawBase64.substringAfter("base64,", rawBase64)
        val bytes = runCatching { Base64.decode(pureBase64, Base64.DEFAULT) }
            .getOrElse {
                return jsonResponse(Response.Status.BAD_REQUEST, JSONObject().put("error", "图片 Base64 格式无效"))
            }

        return SubscriptionConverter.decodeQrFromImageBytes(bytes).fold(
            onSuccess = { text ->
                jsonResponse(
                    Response.Status.OK,
                    JSONObject().put("ok", true).put("text", text)
                )
            },
            onFailure = { err ->
                jsonResponse(
                    Response.Status.BAD_REQUEST,
                    JSONObject()
                        .put("ok", false)
                        .put("error", err.message ?: "未识别到二维码，请确保二维码清晰完整")
                )
            }
        )
    }

    private fun handleGetConfig(): Response {
        val payload = JSONObject().apply {
            put("coreName", configRepository.coreName)
            put("configFormat", configRepository.configFormat)
            put("config", configRepository.getRawConfig())
        }
        return jsonResponse(Response.Status.OK, payload)
    }

    private fun handlePostConfig(session: IHTTPSession): Response {
        val body = readRequestBody(session)
        if (body.isBlank()) {
            return jsonResponse(
                Response.Status.BAD_REQUEST,
                JSONObject().put("error", "请求体不能为空")
            )
        }

        val rawConfig = runCatching {
            val obj = JSONObject(body)
            if (obj.has("config") && obj.get("config") is String) {
                obj.getString("config")
            } else {
                body
            }
        }.getOrElse { body }

        val saveResult = configRepository.saveConfig(rawConfig)
        return saveResult.fold(
            onSuccess = {
                onConfigUpdated()
                jsonResponse(
                    Response.Status.OK,
                    JSONObject()
                        .put("ok", true)
                        .put("message", "${configRepository.coreName} 配置已保存并同步至 TV")
                )
            },
            onFailure = { err ->
                jsonResponse(
                    Response.Status.BAD_REQUEST,
                    JSONObject()
                        .put("ok", false)
                        .put("error", "配置校验失败: ${err.message}")
                )
            }
        )
    }

    private fun handleGetApps(session: IHTTPSession): Response {
        val forceRefresh = session.parameters["refresh"]?.firstOrNull() == "1"
        val cached = installedAppsProvider()
        val apps = if (forceRefresh || cached.isEmpty()) onRefreshInstalledApps() else cached
        val split = configRepository.splitTunnelConfig.value

        val appsArray = JSONArray().apply {
            apps.forEach { app ->
                put(
                    JSONObject()
                        .put("packageName", app.packageName)
                        .put("label", app.label)
                )
            }
        }
        val selectedArray = JSONArray().apply {
            split.packages.sorted().forEach { put(it) }
        }

        val payload = JSONObject().apply {
            put("mode", split.mode.name)
            put("selectedPackages", selectedArray)
            put("apps", appsArray)
        }
        return jsonResponse(Response.Status.OK, payload)
    }

    private fun handlePostSplitTunnel(session: IHTTPSession): Response {
        val body = readRequestBody(session)
        if (body.isBlank()) {
            return jsonResponse(
                Response.Status.BAD_REQUEST,
                JSONObject().put("error", "分流配置不能为空")
            )
        }

        val obj = JSONObject(body)
        val modeName = obj.optString("mode", SplitTunnelMode.GLOBAL.name).uppercase()
        val mode = runCatching { SplitTunnelMode.valueOf(modeName) }
            .getOrElse {
                return jsonResponse(
                    Response.Status.BAD_REQUEST,
                    JSONObject().put("error", "不支持的分流模式: $modeName（可选 GLOBAL / WHITELIST / BLACKLIST）")
                )
            }

        val pkgArray = obj.optJSONArray("packages") ?: JSONArray()
        val packages = buildSet {
            for (i in 0 until pkgArray.length()) {
                val pkg = pkgArray.optString(i).trim()
                if (pkg.isNotEmpty()) add(pkg)
            }
        }

        val newConfig = SplitTunnelConfig(mode = mode, packages = packages)
        configRepository.saveSplitTunnelConfig(newConfig)
        onSplitTunnelUpdated(newConfig)

        return jsonResponse(
            Response.Status.OK,
            JSONObject()
                .put("ok", true)
                .put("mode", newConfig.mode.name)
                .put("count", newConfig.packages.size)
                .put("message", "分流名单已下发到 TV，若代理运行中将自动重建 TUN")
        )
    }

    private fun handlePostOutboundMode(session: IHTTPSession): Response {
        val body = readRequestBody(session)
        if (body.isBlank()) {
            return jsonResponse(Response.Status.BAD_REQUEST, JSONObject().put("error", "模式不能为空"))
        }
        val obj = JSONObject(body)
        val rawMode = obj.optString("mode").trim()
        val mode = OutboundMode.fromValue(rawMode)
        configRepository.saveOutboundMode(mode)
        onOutboundModeUpdated(mode)
        return jsonResponse(
            Response.Status.OK,
            JSONObject()
                .put("ok", true)
                .put("mode", mode.apiValue)
                .put("message", "已切换至「${mode.label}」（${mode.summary}）")
        )
    }

    private fun handleGetNodes(): Response {
        val ui = uiStateProvider()
        val arr = JSONArray().apply {
            ui.nodes.forEach { node ->
                put(
                    JSONObject()
                        .put("name", node.name)
                        .put("type", node.type)
                        .put("delayMs", node.delayMs ?: JSONObject.NULL)
                        .put("isSelected", node.isSelected)
                        .put("isTesting", node.isTesting)
                )
            }
        }
        val groupsArr = JSONArray().apply {
            ui.proxyGroups.forEach { group ->
                val membersArr = JSONArray().apply {
                    group.nodes.forEach { node ->
                        put(
                            JSONObject()
                                .put("name", node.name)
                                .put("type", node.type)
                                .put("delayMs", node.delayMs ?: JSONObject.NULL)
                                .put("isSelected", node.isSelected)
                                .put("isTesting", node.isTesting)
                        )
                    }
                }
                put(
                    JSONObject()
                        .put("name", group.name)
                        .put("type", group.type)
                        .put("selectedNode", group.selectedNode)
                        .put("nodes", membersArr)
                )
            }
        }
        return jsonResponse(
            Response.Status.OK,
            JSONObject()
                .put("groupName", ui.activeGroupName)
                .put("selectedNode", ui.selectedNodeName)
                .put("isTestingAllDelays", ui.isTestingAllDelays)
                .put("isSortedByDelay", ui.isSortedByDelay)
                .put("hideTimeoutNodes", ui.hideTimeoutNodes)
                .put("vpnState", ui.vpnState.name)
                .put("nodes", arr)
                .put("groups", groupsArr)
        )
    }

    private fun handleSelectNode(session: IHTTPSession): Response {
        val obj = JSONObject(readRequestBody(session))
        val name = obj.optString("name")
        val group = obj.optString("group").takeIf { it.isNotBlank() }
        if (name.isBlank()) {
            return jsonResponse(Response.Status.BAD_REQUEST, JSONObject().put("ok", false).put("error", "缺少节点名称"))
        }
        val (ok, message) = onSelectNode(group, name)
        return if (ok) {
            jsonResponse(
                Response.Status.OK,
                JSONObject().put("ok", true).put("message", message)
            )
        } else {
            jsonResponse(
                Response.Status.BAD_REQUEST,
                JSONObject().put("ok", false).put("error", message)
            )
        }
    }

    private fun handleTestAllNodes(session: IHTTPSession): Response {
        val ui = uiStateProvider()
        if (ui.vpnState.name != "RUNNING") {
            return jsonResponse(
                Response.Status.BAD_REQUEST,
                JSONObject().put("ok", false).put("error", "请先开启电视端代理后再测速")
            )
        }
        val priorityGroup = runCatching {
            val body = readRequestBody(session)
            if (body.isNotBlank()) JSONObject(body).optString("group").trim().ifBlank { null } else null
        }.getOrNull()
        onTestAllDelays(priorityGroup)
        return jsonResponse(
            Response.Status.OK,
            JSONObject().put("ok", true).put("message", "已开始高速并发测速，测完自动按延迟排序")
        )
    }

    private fun handleSetHideTimeout(session: IHTTPSession): Response {
        val body = readRequestBody(session)
        val hide = runCatching {
            JSONObject(body).optBoolean("hide", !uiStateProvider().hideTimeoutNodes)
        }.getOrDefault(!uiStateProvider().hideTimeoutNodes)
        onSetHideTimeoutNodes(hide)
        return jsonResponse(
            Response.Status.OK,
            JSONObject()
                .put("ok", true)
                .put("hideTimeoutNodes", hide)
                .put("message", if (hide) "已开启：隐藏超时节点" else "已关闭：显示全部节点（含超时）")
        )
    }

    private fun handleToggleVpn(): Response {
        val (ok, message) = onToggleVpn()
        return jsonResponse(
            if (ok) Response.Status.OK else Response.Status.BAD_REQUEST,
            JSONObject().put("ok", ok).put("message", message).put("error", if (ok) "" else message)
        )
    }

    private fun handleGetServices(): Response {
        val ui = uiStateProvider()
        val arr = JSONArray().apply {
            ui.serviceChecks.forEach { svc ->
                put(
                    JSONObject()
                        .put("id", svc.id)
                        .put("name", svc.name)
                        .put("status", svc.status.name)
                        .put("latencyMs", svc.latencyMs ?: JSONObject.NULL)
                        .put("region", svc.region)
                        .put("detail", svc.detail)
                )
            }
        }
        return jsonResponse(
            Response.Status.OK,
            JSONObject()
                .put("isChecking", ui.isCheckingServices)
                .put("services", arr)
        )
    }

    private fun handleCheckServices(): Response {
        onCheckServices()
        return jsonResponse(
            Response.Status.OK,
            JSONObject().put("ok", true).put("message", "已开始检测 Google / 流媒体 / AI 外网连通状态")
        )
    }

    private fun handleGetIpInfo(): Response {
        val ipInfo = uiStateProvider().ipInfo
        val payload = JSONObject()
            .put("isLoading", ipInfo.isLoading)
            .put("updatedAtMs", ipInfo.updatedAtMs)
            .put("exitIp", ipEndpointToJson(ipInfo.exitIp))
            .put("entryIp", ipEndpointToJson(ipInfo.entryIp))
        return jsonResponse(Response.Status.OK, payload)
    }

    private fun handleRefreshIpInfo(): Response {
        onRefreshIpInfo()
        return jsonResponse(
            Response.Status.OK,
            JSONObject().put("ok", true).put("message", "正在刷新出口与入口 IP 信息...")
        )
    }

    private fun ipEndpointToJson(info: IpEndpointInfo): JSONObject {
        return JSONObject().apply {
            put("ip", info.ip)
            put("country", info.country)
            put("countryCode", info.countryCode)
            put("flag", ConnectivityChecker.countryCodeToFlag(info.countryCode))
            put("region", info.region)
            put("city", info.city)
            put("isp", info.isp)
            put("org", info.org)
            put("asn", info.asn)
            put("timezone", info.timezone)
            put("error", info.error)
        }
    }

    private fun profileToJson(profile: SubscriptionProfile): JSONObject {
        return JSONObject().apply {
            put("id", profile.id)
            put("name", profile.name)
            put("url", profile.url)
            put("usedBytes", profile.usedBytes)
            put("totalBytes", profile.totalBytes)
            put("expireEpochSec", profile.expireEpochSec)
            put("updatedAtMs", profile.updatedAtMs)
            put("nodeCount", profile.nodeCount)
        }
    }

    private fun readRequestBody(session: IHTTPSession): String {
        // NanoHTTPD 2.3.1 在 Content-Type 未显式声明 charset 时默认按 US-ASCII 解码 postData，
        // 会把中文和 Emoji 节点名破坏成乱码导致「未找到节点」；在 parseBody 前强制补全 UTF-8。
        runCatching {
            val headers = session.headers
            val rawCt = headers["content-type"].orEmpty()
            if (!rawCt.contains("charset=", ignoreCase = true)) {
                val baseCt = rawCt.ifBlank { "application/json" }
                headers["content-type"] = "$baseCt; charset=utf-8"
            }
        }
        val files = HashMap<String, String>()
        session.parseBody(files)
        return files["postData"].orEmpty()
    }

    private fun jsonResponse(status: Response.Status, json: JSONObject): Response {
        return newFixedLengthResponse(status, "application/json; charset=utf-8", json.toString())
    }

    private fun withCors(response: Response): Response {
        response.addHeader("Access-Control-Allow-Origin", "*")
        response.addHeader("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
        response.addHeader("Access-Control-Allow-Headers", "Content-Type")
        return response
    }

    private fun serveMobileWebUi(): Response {
        val html = MOBILE_WEB_HTML
            .replace("__CORE_NAME__", configRepository.coreName)
            .replace("__CONFIG_FORMAT__", configRepository.configFormat)
            .replace("__CONFIG_FORMAT_UPPER__", configRepository.configFormat.uppercase())
        return newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", html).apply {
            addHeader("Cache-Control", "no-store, no-cache, must-revalidate")
        }
    }

    companion object {
        private const val TAG = "LanConfigServer"
        const val DEFAULT_PORT = 8080

        private val MOBILE_WEB_HTML = """
            <!DOCTYPE html>
            <html lang="zh-CN">
            <head>
              <meta charset="UTF-8" />
              <meta name="viewport" content="width=device-width, initial-scale=1.0, viewport-fit=cover" />
              <title>TVproxy 手机配置台</title>
              <style>
                :root {
                  --bg: #faf6f5;
                  --card: #ffffff;
                  --card-soft: #f4ecec;
                  --pill: #efe4e6;
                  --pill-active: #e8d9dc;
                  --border: #e7dcdc;
                  --border-active: #2e2426;
                  --ink: #1e1a1b;
                  --muted: #726669;
                  --accent: #5e444b;
                  --accent-btn: #2d2225;
                  --green: #229a53;
                  --green-bg: #e7f6ed;
                  --red: #d9383a;
                  --shadow: 0 8px 24px rgba(45, 34, 37, 0.06);
                }
                * { box-sizing: border-box; -webkit-tap-highlight-color: transparent; }
                body {
                  margin: 0;
                  font-family: -apple-system, BlinkMacSystemFont, "SF Pro Text", "PingFang SC", "Segoe UI", Roboto, sans-serif;
                  background: var(--bg);
                  color: var(--ink);
                  padding: 18px 16px 104px;
                }
                .wrap { max-width: 560px; margin: 0 auto; }

                /* Top Header (FlClash style) */
                .top-bar {
                  display: flex;
                  align-items: center;
                  justify-content: space-between;
                  margin-bottom: 18px;
                  padding: 4px 2px;
                }
                .page-title {
                  font-size: 28px;
                  font-weight: 700;
                  letter-spacing: -0.3px;
                  margin: 0;
                }
                .header-actions {
                  display: flex;
                  align-items: center;
                  gap: 8px;
                }
                .action-pill {
                  display: inline-flex;
                  align-items: center;
                  background: var(--pill);
                  border-radius: 999px;
                  padding: 4px;
                  gap: 4px;
                }
                .icon-btn {
                  width: 38px;
                  height: 38px;
                  border: none;
                  border-radius: 999px;
                  background: transparent;
                  color: var(--ink);
                  display: inline-flex;
                  align-items: center;
                  justify-content: center;
                  cursor: pointer;
                }
                .icon-btn:active { background: var(--pill-active); }
                .icon-btn.solo { background: var(--pill); }

                /* Subscription Profile Cards (FlClash style) */
                .profile-list { display: flex; flex-direction: column; gap: 12px; }
                .profile-card {
                  background: var(--card);
                  border: 1.5px solid var(--border);
                  border-radius: 22px;
                  padding: 15px 16px;
                  display: flex;
                  align-items: center;
                  gap: 14px;
                  cursor: pointer;
                  transition: background 0.15s, border-color 0.15s;
                }
                .profile-card.active {
                  background: var(--pill);
                  border-color: var(--border-active);
                }
                .cloud-badge {
                  width: 48px;
                  height: 48px;
                  border-radius: 15px;
                  background: var(--card-soft);
                  display: flex;
                  align-items: center;
                  justify-content: center;
                  flex-shrink: 0;
                  color: #5b4c50;
                }
                .profile-card.active .cloud-badge { background: rgba(255,255,255,0.65); }
                .profile-main { flex: 1; min-width: 0; }
                .profile-row1 {
                  display: flex;
                  align-items: center;
                  gap: 8px;
                  margin-bottom: 5px;
                  flex-wrap: wrap;
                }
                .profile-name {
                  font-size: 17px;
                  font-weight: 700;
                  white-space: nowrap;
                  overflow: hidden;
                  text-overflow: ellipsis;
                  max-width: 180px;
                }
                .expire-chip {
                  font-size: 12px;
                  font-weight: 600;
                  color: var(--accent);
                  background: rgba(94, 68, 75, 0.11);
                  padding: 2px 9px;
                  border-radius: 999px;
                }
                .profile-meta {
                  font-size: 13px;
                  color: var(--muted);
                }
                .progress-track {
                  height: 4px;
                  background: rgba(94, 68, 75, 0.12);
                  border-radius: 999px;
                  margin-top: 7px;
                  overflow: hidden;
                }
                .progress-bar {
                  height: 100%;
                  background: var(--accent);
                  border-radius: 999px;
                }
                .profile-right {
                  display: flex;
                  flex-direction: column;
                  align-items: flex-end;
                  gap: 8px;
                  flex-shrink: 0;
                }
                .time-label { font-size: 12px; color: var(--muted); }
                .mini-actions { display: flex; gap: 6px; }
                .mini-btn {
                  width: 30px;
                  height: 30px;
                  border: none;
                  border-radius: 999px;
                  background: rgba(94, 68, 75, 0.1);
                  color: var(--ink);
                  display: inline-flex;
                  align-items: center;
                  justify-content: center;
                  cursor: pointer;
                }
                .mini-btn.danger { color: var(--red); background: rgba(217, 56, 58, 0.1); }

                /* Empty state */
                .empty-card {
                  background: var(--card);
                  border: 1.5px dashed var(--border);
                  border-radius: 24px;
                  padding: 32px 20px;
                  text-align: center;
                }
                .empty-title { font-size: 18px; font-weight: 700; margin: 12px 0 6px; }
                .empty-desc { font-size: 13px; color: var(--muted); line-height: 1.6; margin-bottom: 18px; }
                .quick-cta-row { display: flex; gap: 10px; }

                /* Generic Cards & Dashboard */
                .card {
                  background: var(--card);
                  border: 1px solid var(--border);
                  border-radius: 22px;
                  padding: 16px;
                  margin-bottom: 12px;
                }
                .card-title {
                  font-size: 13px;
                  font-weight: 600;
                  color: var(--muted);
                  margin-bottom: 10px;
                  display: flex;
                  align-items: center;
                  justify-content: space-between;
                }
                .grid-2 { display: grid; grid-template-columns: minmax(0, 1fr) minmax(0, 1fr); gap: 12px; margin-bottom: 12px; }
                .grid-2 > .card { min-width: 0; overflow: hidden; }
                .grid-3 { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 8px; margin-top: 10px; }
                .metric-tile {
                  background: var(--bg);
                  border: 1px solid var(--border);
                  border-radius: 14px;
                  padding: 10px 10px;
                  min-width: 0;
                }
                .metric-label { font-size: 11px; color: var(--muted); }
                .metric-val { font-size: 14px; font-weight: 700; color: var(--ink); margin-top: 3px; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
                .chart-box {
                  background: var(--bg);
                  border: 1px solid var(--border);
                  border-radius: 16px;
                  padding: 10px 10px 6px;
                  margin-top: 8px;
                }
                .ip-block {
                  background: var(--bg);
                  border: 1px solid var(--border);
                  border-radius: 16px;
                  padding: 12px 14px;
                  margin-top: 10px;
                  overflow: hidden;
                }
                .ip-badge { font-size: 11px; font-weight: 700; color: var(--accent); margin-bottom: 6px; }
                .ip-main-row { display: flex; align-items: center; justify-content: space-between; gap: 8px; min-width: 0; }
                .ip-country { font-size: 17px; font-weight: 700; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
                .ip-addr { font-size: 13px; font-weight: 600; margin-top: 4px; font-family: ui-monospace, SFMono-Regular, Menlo, monospace; word-break: break-all; overflow-wrap: anywhere; line-height: 1.45; }
                .ip-meta-grid { display: grid; grid-template-columns: minmax(0, 1fr) minmax(0, 1fr); gap: 6px 12px; margin-top: 8px; font-size: 12px; color: var(--muted); line-height: 1.45; }
                .ip-meta-grid > div { min-width: 0; word-break: break-word; overflow-wrap: anywhere; }
                .ip-meta-grid b { color: var(--ink); font-weight: 600; }
                .stat-big { font-size: 20px; font-weight: 700; color: var(--ink); margin-top: 2px; }
                .stat-sub { font-size: 12px; color: var(--muted); margin-top: 4px; }
                .status-pill {
                  display: inline-flex;
                  align-items: center;
                  gap: 6px;
                  padding: 5px 12px;
                  border-radius: 999px;
                  font-size: 12px;
                  font-weight: 600;
                  background: var(--card-soft);
                  color: var(--ink);
                }
                .status-pill.on { background: var(--green-bg); color: var(--green); }
                .dot { width: 8px; height: 8px; border-radius: 999px; background: currentColor; }

                /* Buttons & Inputs */
                .btn {
                  width: 100%;
                  padding: 13px 16px;
                  border: none;
                  border-radius: 16px;
                  background: var(--accent-btn);
                  color: #ffffff;
                  font-weight: 700;
                  font-size: 15px;
                  cursor: pointer;
                }
                .btn.soft { background: var(--pill); color: var(--ink); }
                .btn:disabled { opacity: 0.55; }
                .input, textarea {
                  width: 100%;
                  padding: 12px 14px;
                  border-radius: 14px;
                  border: 1.5px solid var(--border);
                  background: var(--bg);
                  color: var(--ink);
                  font-size: 14px;
                  outline: none;
                }
                .input:focus, textarea:focus { border-color: var(--border-active); background: #fff; }
                textarea {
                  min-height: 200px;
                  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
                  font-size: 12px;
                  resize: vertical;
                }
                .field-label { font-size: 13px; font-weight: 600; color: var(--muted); margin: 12px 0 6px; display: block; }

                /* Mode chips & App list */
                .mode-list { display: flex; flex-direction: column; gap: 8px; }
                .mode-item {
                  padding: 12px 14px;
                  border-radius: 15px;
                  border: 1.5px solid transparent;
                  background: var(--bg);
                  display: flex;
                  align-items: center;
                  justify-content: space-between;
                  cursor: pointer;
                  font-size: 14px;
                  font-weight: 600;
                }
                .mode-item.selected {
                  background: var(--pill);
                  border-color: var(--border-active);
                }
                .mode-desc { font-size: 12px; font-weight: 400; color: var(--muted); margin-top: 2px; }
                .app-list {
                  max-height: 360px;
                  overflow-y: auto;
                  border: 1px solid var(--border);
                  border-radius: 16px;
                  background: #fff;
                  margin-top: 10px;
                }
                .app-item {
                  display: flex;
                  align-items: center;
                  justify-content: space-between;
                  padding: 12px 14px;
                  border-bottom: 1px solid #f2eaea;
                  gap: 12px;
                }
                .app-item:last-child { border-bottom: none; }
                .app-name { font-size: 14px; font-weight: 600; }
                .app-pkg { font-size: 11px; color: var(--muted); word-break: break-all; }
                .app-item input[type="checkbox"] { width: 20px; height: 20px; accent-color: var(--accent-btn); }

                /* Node grid & Airport Group Tabs (FlClash Proxy tab style) */
                .group-tabs {
                  display: flex;
                  gap: 8px;
                  overflow-x: auto;
                  padding-bottom: 10px;
                  margin-bottom: 2px;
                  -webkit-overflow-scrolling: touch;
                  scrollbar-width: none;
                }
                .group-tabs::-webkit-scrollbar { display: none; }
                .group-tab {
                  flex: 0 0 auto;
                  border: 1.5px solid var(--border);
                  background: var(--card);
                  color: var(--muted);
                  border-radius: 999px;
                  padding: 7px 14px;
                  font-size: 13px;
                  font-weight: 600;
                  cursor: pointer;
                  white-space: nowrap;
                }
                .group-tab.active {
                  background: var(--pill);
                  border-color: var(--border-active);
                  color: var(--ink);
                }
                .node-grid { display: grid; grid-template-columns: 1fr 1fr; gap: 10px; }
                .node-card {
                  background: var(--card);
                  border: 1.5px solid var(--border);
                  border-radius: 18px;
                  padding: 13px 14px;
                  cursor: pointer;
                  display: flex;
                  flex-direction: column;
                  justify-content: space-between;
                  min-height: 82px;
                }
                .node-card.active {
                  background: var(--pill);
                  border-color: var(--border-active);
                }
                .node-name {
                  font-size: 14px;
                  font-weight: 700;
                  line-height: 1.3;
                  display: -webkit-box;
                  -webkit-line-clamp: 2;
                  -webkit-box-orient: vertical;
                  overflow: hidden;
                  word-break: break-word;
                }
                .node-foot {
                  display: flex;
                  align-items: center;
                  justify-content: space-between;
                  margin-top: 8px;
                  font-size: 12px;
                }
                .node-type { color: var(--muted); }
                .delay-good { color: var(--green); font-weight: 700; }
                .delay-mid { color: #d97706; font-weight: 700; }
                .delay-bad { color: var(--red); font-weight: 700; }
                .delay-none { color: var(--muted); }

                /* Floating Bottom Pill Nav (FlClash signature) */
                .bottom-nav {
                  position: fixed;
                  left: 50%;
                  bottom: max(16px, env(safe-area-inset-bottom));
                  transform: translateX(-50%);
                  background: rgba(255, 255, 255, 0.94);
                  backdrop-filter: blur(16px);
                  border: 1px solid var(--border);
                  border-radius: 999px;
                  padding: 6px;
                  display: flex;
                  gap: 4px;
                  box-shadow: 0 10px 30px rgba(30, 26, 27, 0.12);
                  z-index: 30;
                }
                .nav-item {
                  border: none;
                  background: transparent;
                  color: var(--muted);
                  border-radius: 999px;
                  padding: 8px 14px;
                  display: flex;
                  flex-direction: column;
                  align-items: center;
                  gap: 2px;
                  font-size: 11px;
                  font-weight: 600;
                  cursor: pointer;
                  min-width: 66px;
                }
                .nav-item.active {
                  background: var(--pill);
                  color: var(--ink);
                }

                /* Bottom Sheet Modal */
                .sheet-mask {
                  position: fixed;
                  inset: 0;
                  background: rgba(30, 26, 27, 0.36);
                  display: none;
                  align-items: flex-end;
                  justify-content: center;
                  z-index: 50;
                }
                .sheet-mask.open { display: flex; }
                .sheet {
                  width: 100%;
                  max-width: 560px;
                  background: var(--bg);
                  border-radius: 26px 26px 0 0;
                  padding: 20px 18px max(24px, env(safe-area-inset-bottom));
                  max-height: 88vh;
                  overflow-y: auto;
                }
                .sheet-handle {
                  width: 40px;
                  height: 4px;
                  border-radius: 999px;
                  background: #d8cccc;
                  margin: 0 auto 16px;
                }
                .sheet-title { font-size: 19px; font-weight: 700; margin: 0 0 14px; }
                .method-list { display: flex; flex-direction: column; gap: 10px; }
                .method-btn {
                  width: 100%;
                  background: var(--card);
                  border: 1px solid var(--border);
                  border-radius: 18px;
                  padding: 14px 16px;
                  display: flex;
                  align-items: center;
                  gap: 14px;
                  text-align: left;
                  cursor: pointer;
                  color: var(--ink);
                }
                .method-btn:active { background: var(--pill); }
                .method-icon {
                  width: 42px;
                  height: 42px;
                  border-radius: 13px;
                  background: var(--pill);
                  display: flex;
                  align-items: center;
                  justify-content: center;
                  flex-shrink: 0;
                }
                .method-name { font-size: 15px; font-weight: 700; }
                .method-desc { font-size: 12px; color: var(--muted); margin-top: 2px; }

                .toast {
                  position: fixed;
                  left: 50%;
                  top: 20px;
                  transform: translateX(-50%);
                  background: var(--accent-btn);
                  color: #fff;
                  padding: 10px 18px;
                  border-radius: 999px;
                  font-size: 13px;
                  font-weight: 600;
                  display: none;
                  z-index: 80;
                  max-width: 90vw;
                  text-align: center;
                  box-shadow: 0 8px 24px rgba(0, 0, 0, 0.18);
                }

                /* Full-screen Live Camera QR Scanner */
                .qr-overlay {
                  position: fixed;
                  inset: 0;
                  background: #000;
                  z-index: 90;
                  display: none;
                  flex-direction: column;
                  align-items: center;
                  justify-content: center;
                }
                .qr-overlay.open { display: flex; }
                .qr-video {
                  position: absolute;
                  inset: 0;
                  width: 100%;
                  height: 100%;
                  object-fit: cover;
                }
                .qr-frame {
                  position: relative;
                  width: 248px;
                  height: 248px;
                  border: 2.5px solid #fff;
                  border-radius: 22px;
                  box-shadow: 0 0 0 9999px rgba(0, 0, 0, 0.56);
                  z-index: 2;
                }
                .qr-hint {
                  position: relative;
                  z-index: 2;
                  margin-top: 22px;
                  color: #fff;
                  font-size: 14px;
                  font-weight: 600;
                  text-align: center;
                  padding: 0 24px;
                  text-shadow: 0 2px 8px rgba(0, 0, 0, 0.6);
                }
                .qr-close-btn {
                  position: absolute;
                  top: max(18px, env(safe-area-inset-top));
                  right: 18px;
                  z-index: 3;
                  border: none;
                  border-radius: 999px;
                  background: rgba(0, 0, 0, 0.55);
                  color: #fff;
                  padding: 10px 18px;
                  font-size: 14px;
                  font-weight: 700;
                  cursor: pointer;
                }
              </style>
            </head>
            <body>
              <div class="wrap">
                <!-- TAB 1: 配置（订阅列表，对标 FlClash 配置页） -->
                <section id="tab-profiles">
                  <div class="top-bar">
                    <h1 class="page-title">配置</h1>
                    <div class="header-actions">
                      <div class="action-pill">
                        <button class="icon-btn" title="添加订阅" onclick="openAddSheet()">
                          <svg width="22" height="22" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round"><circle cx="12" cy="12" r="9"/><path d="M12 8v8M8 12h8"/></svg>
                        </button>
                        <button class="icon-btn" title="更新全部订阅" onclick="refreshAllProfiles()">
                          <svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M21 12a9 9 0 1 1-2.64-6.36"/><path d="M21 3v6h-6"/></svg>
                        </button>
                      </div>
                    </div>
                  </div>

                  <div id="profileList" class="profile-list"></div>
                </section>

                <!-- TAB 2: 代理（对标 FlClash 代理节点网格） -->
                <section id="tab-proxies" style="display:none">
                  <div class="top-bar">
                    <h1 class="page-title">代理</h1>
                    <div class="header-actions">
                      <button class="group-tab active" id="hideTimeoutBtn" style="padding:7px 12px;font-size:12px" onclick="toggleHideTimeout()">隐藏超时</button>
                      <button class="icon-btn solo" title="全部测速" onclick="testAllDelays()">
                        <svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.1" stroke-linecap="round" stroke-linejoin="round"><polygon points="13 2 3 14 12 14 11 22 21 10 12 10 13 2"/></svg>
                      </button>
                    </div>
                  </div>
                  <div id="proxyGroupTabs" class="group-tabs" style="display:none"></div>
                  <div class="card" style="padding:12px 16px;display:flex;align-items:center;justify-content:space-between">
                    <div>
                      <div style="font-size:15px;font-weight:700" id="proxyGroupTitle">PROXY</div>
                      <div style="font-size:12px;color:var(--muted)" id="proxySelectedHint">当前：未选择</div>
                    </div>
                    <span class="expire-chip" id="proxyCountChip">0 节点</span>
                  </div>
                  <div id="nodeGrid" class="node-grid"></div>
                </section>

                <!-- TAB 3: 仪表盘 -->
                <section id="tab-dashboard" style="display:none">
                  <div class="top-bar">
                    <h1 class="page-title">仪表盘</h1>
                    <span class="status-pill" id="dashVpnPill"><span class="dot"></span><span id="dashVpnText">连接中...</span></span>
                  </div>

                  <div class="card">
                    <div class="card-title">
                      <span>流量统计 · <span id="dashCoreName">__CORE_NAME__</span></span>
                      <span id="dashSpeedInline">↑ 0B/s &nbsp; ↓ 0B/s</span>
                    </div>
                    <div class="stat-big" id="dashStatusMsg" style="font-size:16px">正在同步电视端状态...</div>
                    <div class="chart-box">
                      <div style="display:flex;justify-content:space-between;font-size:11px;color:var(--muted);margin-bottom:4px">
                        <span id="dashChartPeak">峰值 0 B/s</span>
                        <span><span style="color:#d97706;font-weight:700">● 上传</span> &nbsp; <span style="color:#0284c7;font-weight:700">● 下载</span></span>
                      </div>
                      <svg id="trafficChartSvg" viewBox="0 0 320 96" preserveAspectRatio="none" style="width:100%;height:96px;display:block">
                        <line x1="0" y1="24" x2="320" y2="24" stroke="#e7dcdc" stroke-width="1" />
                        <line x1="0" y1="48" x2="320" y2="48" stroke="#e7dcdc" stroke-width="1" />
                        <line x1="0" y1="72" x2="320" y2="72" stroke="#e7dcdc" stroke-width="1" />
                        <path id="chartDownFill" d="" fill="rgba(2,132,199,0.16)" />
                        <path id="chartDownLine" d="" fill="none" stroke="#0284c7" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round" />
                        <path id="chartUpFill" d="" fill="rgba(217,119,6,0.12)" />
                        <path id="chartUpLine" d="" fill="none" stroke="#d97706" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" />
                      </svg>
                    </div>
                    <div class="grid-3">
                      <div class="metric-tile"><div class="metric-label">上传速度</div><div class="metric-val" id="mUpSpeed" style="color:#d97706">0 B/s</div></div>
                      <div class="metric-tile"><div class="metric-label">下载速度</div><div class="metric-val" id="mDownSpeed" style="color:#0284c7">0 B/s</div></div>
                      <div class="metric-tile"><div class="metric-label">活跃连接</div><div class="metric-val" id="mConnCount" style="color:var(--green)">0</div></div>
                      <div class="metric-tile"><div class="metric-label">上传量</div><div class="metric-val" id="mUpTotal">0 B</div></div>
                      <div class="metric-tile"><div class="metric-label">下载量</div><div class="metric-val" id="mDownTotal">0 B</div></div>
                      <div class="metric-tile"><div class="metric-label">内核占用</div><div class="metric-val" id="mMemUsage">--</div></div>
                    </div>
                    <button class="btn" id="dashToggleBtn" style="margin-top:12px" onclick="toggleTvVpn()">开启电视端代理</button>
                  </div>

                  <div class="card">
                    <div class="card-title">
                      <span>IP 信息（出口 / 入口）</span>
                      <div style="display:flex;gap:6px">
                        <button class="mini-btn" id="ipMaskBtn" style="width:auto;padding:0 10px;font-size:12px;font-weight:600" onclick="toggleIpMask()">隐藏 IP</button>
                        <button class="mini-btn" style="width:auto;padding:0 10px;font-size:12px;font-weight:700" onclick="refreshIpInfo()">刷新</button>
                      </div>
                    </div>
                    <div id="ipInfoContainer" style="font-size:13px;color:var(--muted)">正在获取出口与入口 IP...</div>
                  </div>

                  <div class="grid-2">
                    <div class="card" style="margin-bottom:0">
                      <div class="card-title"><span>当前配置</span></div>
                      <div class="stat-big" id="dashProfileName" style="font-size:17px">--</div>
                      <div class="stat-sub" id="dashNodeCount">0 个节点</div>
                    </div>
                    <div class="card" style="margin-bottom:0">
                      <div class="card-title"><span>当前节点</span></div>
                      <div class="stat-big" id="dashSelectedNode" style="font-size:15px;white-space:nowrap;overflow:hidden;text-overflow:ellipsis">未选择</div>
                      <div class="stat-sub" id="dashSplitSummary">全局代理 · 0 应用</div>
                    </div>
                  </div>

                  <div class="card">
                    <div class="card-title">
                      <span>出站模式</span>
                      <span id="dashOutboundLabel">规则模式</span>
                    </div>
                    <div class="mode-list">
                      <div class="mode-item" data-outbound="rule" onclick="setOutboundMode('rule')">
                        <div>
                          <div>规则</div>
                          <div class="mode-desc">国内常见域名与局域网直连，海外走代理（推荐）</div>
                        </div>
                        <span class="outbound-check"></span>
                      </div>
                      <div class="mode-item" data-outbound="global" onclick="setOutboundMode('global')">
                        <div>
                          <div>全局</div>
                          <div class="mode-desc">除局域网外，所有流量统一走代理</div>
                        </div>
                        <span class="outbound-check"></span>
                      </div>
                      <div class="mode-item" data-outbound="direct" onclick="setOutboundMode('direct')">
                        <div>
                          <div>直连</div>
                          <div class="mode-desc">所有流量直接连接，不经过代理节点</div>
                        </div>
                        <span class="outbound-check"></span>
                      </div>
                    </div>
                  </div>

                  <div class="card">
                    <div class="card-title">
                      <span>外网与服务连通检测</span>
                      <button class="mini-btn" style="width:auto;padding:0 12px;font-size:12px;font-weight:700" onclick="triggerServiceCheck()">一键检测</button>
                    </div>
                    <div id="serviceGrid" class="node-grid"></div>
                  </div>
                </section>

                <!-- TAB 3: 分流 -->
                <section id="tab-split" style="display:none">
                  <div class="top-bar">
                    <h1 class="page-title">访问控制</h1>
                  </div>

                  <div class="card">
                    <div class="card-title"><span>分流模式</span></div>
                    <div class="mode-list">
                      <div class="mode-item" data-mode="GLOBAL" onclick="setMode('GLOBAL')">
                        <div>
                          <div>全局代理</div>
                          <div class="mode-desc">除 TVProxy 自身外，所有电视应用统一走代理</div>
                        </div>
                        <span class="mode-check"></span>
                      </div>
                      <div class="mode-item" data-mode="WHITELIST" onclick="setMode('WHITELIST')">
                        <div>
                          <div>白名单模式</div>
                          <div class="mode-desc">仅下方勾选的应用走代理，其余直连</div>
                        </div>
                        <span class="mode-check"></span>
                      </div>
                      <div class="mode-item" data-mode="BLACKLIST" onclick="setMode('BLACKLIST')">
                        <div>
                          <div>黑名单模式</div>
                          <div class="mode-desc">下方勾选的应用绕过代理直连，其余走代理</div>
                        </div>
                        <span class="mode-check"></span>
                      </div>
                    </div>
                  </div>

                  <div class="card">
                    <div class="card-title">
                      <span>电视应用列表</span>
                      <div style="display:flex;align-items:center;gap:8px">
                        <span id="selectedAppCount">已选 0 个</span>
                        <button class="mini-btn" style="width:auto;padding:0 10px;font-size:12px;font-weight:600" onclick="loadApps(true)">刷新</button>
                      </div>
                    </div>
                    <input class="input" id="appSearch" placeholder="搜索应用名称或包名..." oninput="renderApps()" />
                    <div class="app-list" id="appList">正在读取 TV 应用列表...</div>
                    <button class="btn" style="margin-top:12px" onclick="saveSplitTunnel()">保存并应用到电视</button>
                  </div>
                </section>
              </div>

              <!-- 底部悬浮胶囊导航栏（复刻 FlClash 四栏） -->
              <nav class="bottom-nav">
                <button class="nav-item active" data-tab="profiles" onclick="switchNav('profiles', this)">
                  <svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><path d="M14 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8z"/><polyline points="14 2 14 8 20 8"/></svg>
                  <span>配置</span>
                </button>
                <button class="nav-item" data-tab="proxies" onclick="switchNav('proxies', this)">
                  <svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><circle cx="12" cy="12" r="9"/><path d="M3.6 9h16.8M3.6 15h16.8M12 3a14 14 0 0 1 0 18M12 3a14 14 0 0 0 0 18"/></svg>
                  <span>代理</span>
                </button>
                <button class="nav-item" data-tab="dashboard" onclick="switchNav('dashboard', this)">
                  <svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><rect x="3" y="3" width="7" height="7" rx="1.5"/><rect x="14" y="3" width="7" height="7" rx="1.5"/><rect x="3" y="14" width="7" height="7" rx="1.5"/><rect x="14" y="14" width="7" height="7" rx="1.5"/></svg>
                  <span>仪表盘</span>
                </button>
                <button class="nav-item" data-tab="split" onclick="switchNav('split', this)">
                  <svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><line x1="4" y1="6" x2="20" y2="6"/><line x1="4" y1="12" x2="20" y2="12"/><line x1="4" y1="18" x2="14" y2="18"/></svg>
                  <span>分流</span>
                </button>
              </nav>

              <!-- 隐藏选择器：直接调用后置摄像头扫码（不打开图库） & 本地配置文件 -->
              <input id="qrCameraInput" type="file" accept="image/*" capture="environment" style="display:none" onchange="handleQrImageSelected(event)" />
              <input id="localFileInput" type="file" accept=".json,.yaml,.yml,.txt" style="display:none" onchange="handleLocalFileSelected(event)" />

              <!-- 实时摄像头扫码遮罩层 -->
              <div class="qr-overlay" id="qrScannerOverlay">
                <button class="qr-close-btn" onclick="stopQrScan()">关闭</button>
                <video class="qr-video" id="qrVideo" autoplay playsinline muted></video>
                <div class="qr-frame"></div>
                <div class="qr-hint" id="qrScanHint">请将订阅二维码对准取景框，自动识别中...</div>
              </div>

              <!-- 底部弹窗：添加订阅方式选择 -->
              <div class="sheet-mask" id="addSheet" onclick="if(event.target===this) closeSheets()">
                <div class="sheet">
                  <div class="sheet-handle"></div>
                  <h2 class="sheet-title">添加订阅配置</h2>
                  <div class="method-list">
                    <button class="method-btn" onclick="openUrlImportModal()">
                      <div class="method-icon">
                        <svg width="22" height="22" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><path d="M10 13a5 5 0 0 0 7.54.54l3-3a5 5 0 0 0-7.07-7.07l-1.72 1.71"/><path d="M14 11a5 5 0 0 0-7.54-.54l-3 3a5 5 0 0 0 7.07 7.07l1.71-1.71"/></svg>
                      </div>
                      <div>
                        <div class="method-name">URL 订阅导入</div>
                        <div class="method-desc">粘贴机场订阅链接，自动兼容 Clash / Sing-box / 节点链接</div>
                      </div>
                    </button>

                    <button class="method-btn" onclick="startQrScan()">
                      <div class="method-icon">
                        <svg width="22" height="22" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><rect x="3" y="3" width="7" height="7"/><rect x="14" y="3" width="7" height="7"/><rect x="3" y="14" width="7" height="7"/><path d="M14 14h3v3h-3zM20 14v6h-6"/></svg>
                      </div>
                      <div>
                        <div class="method-name">摄像头扫码导入</div>
                        <div class="method-desc">申请相机权限直接扫描订阅二维码，自动识别并同步至 TV</div>
                      </div>
                    </button>

                    <button class="method-btn" onclick="triggerLocalFilePick()">
                      <div class="method-icon">
                        <svg width="22" height="22" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><path d="M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4"/><polyline points="17 8 12 3 7 8"/><line x1="12" y1="3" x2="12" y2="15"/></svg>
                      </div>
                      <div>
                        <div class="method-name">导入本地配置文件</div>
                        <div class="method-desc">选择手机里的 .yaml / .json / .txt 订阅文件</div>
                      </div>
                    </button>

                    <button class="method-btn" onclick="openManualEditModal()">
                      <div class="method-icon">
                        <svg width="22" height="22" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><polyline points="16 18 22 12 16 6"/><polyline points="8 6 2 12 8 18"/></svg>
                      </div>
                      <div>
                        <div class="method-name">高级：手动粘贴 / 编辑配置</div>
                        <div class="method-desc">查看或直接编辑当前 __CORE_NAME__ 配置原文</div>
                      </div>
                    </button>
                  </div>
                </div>
              </div>

              <!-- 底部弹窗：URL 订阅导入表单 -->
              <div class="sheet-mask" id="urlSheet" onclick="if(event.target===this) cancelAndCloseUrlSheet()">
                <div class="sheet">
                  <div class="sheet-handle"></div>
                  <h2 class="sheet-title">URL 订阅导入</h2>
                  <label class="field-label">订阅链接（支持 Clash / FlClash / Sing-box 订阅 URL 或节点链接）</label>
                  <input class="input" id="subUrlInput" type="url" placeholder="https://..." />
                  <label class="field-label">配置名称（可选，留空自动识别）</label>
                  <input class="input" id="subNameInput" placeholder="例如：主力机场" />
                  <div id="urlImportFeedback" style="display:none;margin-top:12px;padding:12px 14px;border-radius:14px;background:#fdf0f0;border:1px solid #f2c8c8;font-size:13px;line-height:1.55;color:#7a2224">
                    <div id="urlImportErrorText" style="margin-bottom:10px"></div>
                    <div style="display:flex;flex-wrap:wrap;gap:8px">
                      <button class="btn soft" style="flex:1;min-width:130px;padding:9px 10px;font-size:12px" onclick="tryPhoneRelayImport()">手机直拉推送到 TV</button>
                      <button class="btn soft" style="flex:1;min-width:130px;padding:9px 10px;font-size:12px" onclick="downloadSubOnPhone()">手机浏览器打开下载</button>
                      <button class="btn" style="flex:1;min-width:130px;padding:9px 10px;font-size:12px" onclick="triggerLocalFilePick()">选择刚下载的文件导入</button>
                    </div>
                  </div>
                  <div style="display:flex;gap:10px;margin-top:16px">
                    <button class="btn soft" id="cancelUrlBtn" style="flex:0 0 110px" onclick="cancelAndCloseUrlSheet()">取消</button>
                    <button class="btn" id="importUrlBtn" onclick="submitUrlImport()">拉取并同步至 TV</button>
                  </div>
                </div>
              </div>

              <!-- 底部弹窗：高级手动编辑 -->
              <div class="sheet-mask" id="manualSheet" onclick="if(event.target===this) closeSheets()">
                <div class="sheet">
                  <div class="sheet-handle"></div>
                  <h2 class="sheet-title">高级：编辑当前配置</h2>
                  <div style="font-size:12px;color:var(--muted);margin-bottom:8px">支持粘贴 Sing-box JSON、Clash YAML 或节点分享链接，系统将自动保留 127.0.0.1:9090 控制面板。</div>
                  <textarea id="configEditor" placeholder="加载中..."></textarea>
                  <div style="display:flex;gap:10px;margin-top:12px">
                    <button class="btn soft" style="flex:0 0 100px" onclick="closeSheets()">关闭</button>
                    <button class="btn" onclick="saveManualConfig()">保存并同步至 TV</button>
                  </div>
                </div>
              </div>

              <div class="toast" id="toast"></div>

              <script>
                let currentMode = 'GLOBAL';
                let selectedPkgs = new Set();
                let allApps = [];
                let profilesData = { activeProfileId: null, profiles: [] };
                // 订阅名称来自远程文件名/用户输入，避免直接拼进内联 JS 字符串造成引号注入
                let profileNamesById = {};

                function showToast(msg) {
                  const el = document.getElementById('toast');
                  el.textContent = msg;
                  el.style.display = 'block';
                  clearTimeout(window._t);
                  window._t = setTimeout(() => el.style.display = 'none', 3200);
                }

                function escapeHtml(s) {
                  return String(s || '').replace(/[&<>"']/g, m => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[m]));
                }

                function formatBytes(b) {
                  if (!b || b <= 0) return '0 B';
                  const units = ['B', 'KB', 'MB', 'GB', 'TB'];
                  let v = b, i = 0;
                  while (v >= 1024 && i < units.length - 1) { v /= 1024; i++; }
                  return (v >= 100 ? v.toFixed(0) : v.toFixed(1)) + units[i];
                }

                function formatExpireDate(epochSec) {
                  if (!epochSec || epochSec <= 0) return '';
                  const d = new Date(epochSec * 1000);
                  const y = d.getFullYear();
                  const m = String(d.getMonth() + 1).padStart(2, '0');
                  const day = String(d.getDate()).padStart(2, '0');
                  return y + '-' + m + '-' + day;
                }

                function formatRelativeTime(ms) {
                  if (!ms || ms <= 0) return '刚刚';
                  const diffSec = Math.max(0, Math.floor((Date.now() - ms) / 1000));
                  if (diffSec < 60) return '刚刚';
                  if (diffSec < 3600) return Math.floor(diffSec / 60) + ' 分钟前';
                  if (diffSec < 86400) return Math.floor(diffSec / 3600) + ' 小时前';
                  return Math.floor(diffSec / 86400) + ' 天前';
                }

                let activeTab = 'profiles';

                function switchNav(tab, btn) {
                  activeTab = tab;
                  document.querySelectorAll('.nav-item').forEach(b => b.classList.remove('active'));
                  if (btn) btn.classList.add('active');
                  ['profiles', 'proxies', 'dashboard', 'split'].forEach(t => {
                    document.getElementById('tab-' + t).style.display = t === tab ? 'block' : 'none';
                  });
                  if (tab === 'proxies') loadNodes().catch(() => {});
                  if (tab === 'dashboard') { loadStatus().catch(() => {}); loadIpInfo().catch(() => {}); loadServices().catch(() => {}); }
                  if (tab === 'split') loadApps(false).catch(() => {});
                }

                function closeSheets() {
                  ['addSheet', 'urlSheet', 'manualSheet'].forEach(id => {
                    document.getElementById(id).classList.remove('open');
                  });
                }

                function openAddSheet() {
                  closeSheets();
                  document.getElementById('addSheet').classList.add('open');
                }

                function openUrlImportModal(prefillUrl) {
                  closeSheets();
                  if (prefillUrl) document.getElementById('subUrlInput').value = prefillUrl;
                  document.getElementById('urlSheet').classList.add('open');
                  setTimeout(() => document.getElementById('subUrlInput').focus(), 80);
                }

                async function openManualEditModal() {
                  closeSheets();
                  document.getElementById('manualSheet').classList.add('open');
                  const cfg = await (await fetch('/api/config')).json();
                  document.getElementById('configEditor').value = cfg.config || '';
                }

                let qrStream = null;
                let qrScanTimer = null;
                let qrDecodeInFlight = false;

                function openCameraCaptureFallback() {
                  const inp = document.getElementById('qrCameraInput');
                  if (!inp) return;
                  inp.value = '';
                  inp.click();
                }

                function stopQrScan() {
                  if (qrScanTimer) {
                    clearInterval(qrScanTimer);
                    qrScanTimer = null;
                  }
                  qrDecodeInFlight = false;
                  if (qrStream) {
                    try { qrStream.getTracks().forEach(t => t.stop()); } catch (_) {}
                    qrStream = null;
                  }
                  const video = document.getElementById('qrVideo');
                  if (video) video.srcObject = null;
                  const overlay = document.getElementById('qrScannerOverlay');
                  if (overlay) overlay.classList.remove('open');
                }

                async function startQrScan() {
                  closeSheets();
                  // 部分手机浏览器在局域网 HTTP 下限制 getUserMedia，直接用 capture="environment" 调起后置摄像头（不进图库）
                  if (!navigator.mediaDevices || typeof navigator.mediaDevices.getUserMedia !== 'function') {
                    openCameraCaptureFallback();
                    return;
                  }
                  try {
                    const stream = await navigator.mediaDevices.getUserMedia({
                      video: { facingMode: { ideal: 'environment' } },
                      audio: false
                    });
                    qrStream = stream;
                    const video = document.getElementById('qrVideo');
                    const overlay = document.getElementById('qrScannerOverlay');
                    const hint = document.getElementById('qrScanHint');
                    video.srcObject = stream;
                    await video.play();
                    if (hint) hint.textContent = '请将订阅二维码对准取景框，自动识别中...';
                    overlay.classList.add('open');

                    const canvas = document.createElement('canvas');
                    const ctx = canvas.getContext('2d');
                    const nativeDetector = ('BarcodeDetector' in window)
                      ? new BarcodeDetector({ formats: ['qr_code'] })
                      : null;

                    qrScanTimer = setInterval(async () => {
                      if (qrDecodeInFlight || !qrStream || video.readyState < 2 || !video.videoWidth) return;
                      qrDecodeInFlight = true;
                      try {
                        let decoded = '';
                        if (nativeDetector) {
                          try {
                            const codes = await nativeDetector.detect(video);
                            if (codes && codes.length && codes[0].rawValue) {
                              decoded = codes[0].rawValue.trim();
                            }
                          } catch (_) {}
                        }
                        if (!decoded) {
                          const maxEdge = 720;
                          let w = video.videoWidth, h = video.videoHeight;
                          if (w > maxEdge || h > maxEdge) {
                            const r = Math.min(maxEdge / w, maxEdge / h);
                            w = Math.round(w * r);
                            h = Math.round(h * r);
                          }
                          canvas.width = w;
                          canvas.height = h;
                          ctx.drawImage(video, 0, 0, w, h);
                          const dataUrl = canvas.toDataURL('image/jpeg', 0.78);
                          const res = await fetchWithTimeout('/api/qr/decode', {
                            method: 'POST',
                            headers: { 'Content-Type': 'application/json; charset=utf-8' },
                            body: JSON.stringify({ imageBase64: dataUrl })
                          }, 5000);
                          const data = await res.json();
                          if (data.ok && data.text) decoded = data.text.trim();
                        }
                        if (decoded) {
                          stopQrScan();
                          showToast('已扫码识别，请确认导入');
                          openUrlImportModal(decoded);
                        }
                      } catch (_) {
                      } finally {
                        qrDecodeInFlight = false;
                      }
                    }, 450);
                  } catch (err) {
                    stopQrScan();
                    const name = err && err.name ? err.name : '';
                    if (name === 'NotAllowedError' || name === 'PermissionDeniedError') {
                      showToast('未授予相机权限，请在浏览器中允许访问摄像头后重试');
                    } else {
                      openCameraCaptureFallback();
                    }
                  }
                }

                function triggerLocalFilePick() {
                  closeSheets();
                  const inp = document.getElementById('localFileInput');
                  inp.value = '';
                  inp.click();
                }

                function renderProfiles() {
                  const box = document.getElementById('profileList');
                  const list = profilesData.profiles || [];
                  const activeId = profilesData.activeProfileId;

                  if (!list.length) {
                    box.innerHTML =
                      '<div class="empty-card">' +
                        '<svg width="42" height="42" viewBox="0 0 24 24" fill="none" stroke="#726669" stroke-width="1.6"><path d="M17.5 19H9a7 7 0 1 1 6.71-9h1.79a4.5 4.5 0 1 1 0 9Z"/></svg>' +
                        '<div class="empty-title">还没有订阅配置</div>' +
                        '<div class="empty-desc">直接粘贴你的 FlClash / Clash / Sing-box 订阅链接，或直接摄像头扫码导入，自动同步到电视。</div>' +
                        '<div class="quick-cta-row">' +
                          '<button class="btn" onclick="openUrlImportModal()">URL 订阅导入</button>' +
                          '<button class="btn soft" onclick="startQrScan()">扫码导入</button>' +
                        '</div>' +
                      '</div>';
                    return;
                  }

                  box.innerHTML = list.map(p => {
                    const isActive = p.id === activeId;
                    const expire = formatExpireDate(p.expireEpochSec);
                    const hasTraffic = p.totalBytes > 0;
                    const metaText = hasTraffic
                      ? (formatBytes(p.usedBytes) + ' / ' + formatBytes(p.totalBytes) + (p.nodeCount ? ' · ' + p.nodeCount + ' 节点' : ''))
                      : (p.nodeCount ? ('已解析 ' + p.nodeCount + ' 个节点') : '本地配置文件');
                    const pct = hasTraffic ? Math.min(100, Math.round((p.usedBytes / p.totalBytes) * 100)) : 0;

                    return '<div class="profile-card ' + (isActive ? 'active' : '') + '" onclick="selectProfile(\'' + p.id + '\')">' +
                      '<div class="cloud-badge">' +
                        '<svg width="24" height="24" viewBox="0 0 24 24" fill="currentColor"><path d="M19.35 10.04A7.49 7.49 0 0 0 12 4C9.11 4 6.6 5.64 5.35 8.04A5.994 5.994 0 0 0 0 14c0 3.31 2.69 6 6 6h13c2.76 0 5-2.24 5-5 0-2.64-2.05-4.78-4.65-4.96z"/></svg>' +
                      '</div>' +
                      '<div class="profile-main">' +
                        '<div class="profile-row1">' +
                          '<span class="profile-name">' + escapeHtml(p.name) + '</span>' +
                          (expire ? '<span class="expire-chip">' + expire + '</span>' : '') +
                        '</div>' +
                        '<div class="profile-meta">' + escapeHtml(metaText) + '</div>' +
                        (hasTraffic ? '<div class="progress-track"><div class="progress-bar" style="width:' + pct + '%"></div></div>' : '') +
                      '</div>' +
                      '<div class="profile-right">' +
                        '<span class="time-label">' + formatRelativeTime(p.updatedAtMs) + '</span>' +
                        '<div class="mini-actions">' +
                          (p.url ? '<button class="mini-btn" title="更新订阅" onclick="event.stopPropagation();refreshOneProfile(\'' + p.id + '\')"><svg width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2"><path d="M21 12a9 9 0 1 1-2.64-6.36"/><path d="M21 3v6h-6"/></svg></button>' : '') +
                          '<button class="mini-btn danger" title="删除" onclick="event.stopPropagation();deleteProfile(\'' + p.id + '\')"><svg width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2"><polyline points="3 6 5 6 21 6"/><path d="M19 6l-1 14H6L5 6"/></svg></button>' +
                        '</div>' +
                      '</div>' +
                    '</div>';
                  }).join('');
                }

                async function loadProfiles() {
                  const r = await fetch('/api/profiles');
                  profilesData = await r.json();
                  profileNamesById = {};
                  (profilesData.profiles || []).forEach(p => { profileNamesById[p.id] = p.name; });
                  renderProfiles();
                }

                async function loadStatus() {
                  const s = await (await fetch('/api/status')).json();
                  const isRunning = s.vpnState === 'RUNNING';
                  const pill = document.getElementById('dashVpnPill');
                  pill.classList.toggle('on', isRunning);
                  document.getElementById('dashVpnText').textContent = isRunning ? '运行中' : (s.vpnState === 'ERROR' ? '异常' : '未启动');
                  document.getElementById('dashCoreName').textContent = s.coreName || '__CORE_NAME__';
                  document.getElementById('dashStatusMsg').textContent = s.vpnMessage || '代理未启动';
                  document.getElementById('dashSpeedInline').textContent =
                    '↑ ' + formatBytes(s.uploadBps || 0) + '/s   ↓ ' + formatBytes(s.downloadBps || 0) + '/s';
                  const setTxt = (id, v) => { const el = document.getElementById(id); if (el) el.textContent = v; };
                  setTxt('mUpSpeed', formatBytes(s.uploadBps || 0) + '/s');
                  setTxt('mDownSpeed', formatBytes(s.downloadBps || 0) + '/s');
                  setTxt('mConnCount', String(s.activeConnections || 0));
                  setTxt('mUpTotal', formatBytes(s.uploadTotalBytes || 0));
                  setTxt('mDownTotal', formatBytes(s.downloadTotalBytes || 0));
                  setTxt('mMemUsage', s.memoryUsageBytes > 0 ? formatBytes(s.memoryUsageBytes) : '--');
                  renderTrafficChart(s.trafficHistory || []);
                  const toggleBtn = document.getElementById('dashToggleBtn');
                  if (toggleBtn) {
                    toggleBtn.textContent = isRunning ? '断开电视端代理' : '开启电视端代理';
                    toggleBtn.className = isRunning ? 'btn soft' : 'btn';
                  }
                  document.getElementById('dashProfileName').textContent = s.activeProfileName || '默认配置';
                  document.getElementById('dashNodeCount').textContent = (s.activeProfileNodeCount || 0) + ' 个节点';
                  document.getElementById('dashSelectedNode').textContent = s.selectedNodeName || '未选择';
                  const modeMap = { GLOBAL: '全局代理', WHITELIST: '白名单', BLACKLIST: '黑名单' };
                  document.getElementById('dashSplitSummary').textContent =
                    (modeMap[s.splitMode] || s.splitMode) + ' · ' + (s.splitPackageCount || 0) + ' 应用';
                  renderOutboundMode(s.outboundMode || 'rule');
                }

                let cachedGroups = [];
                let activePhoneGroupName = '';
                let cachedNodes = [];
                let latestTestingFlag = false;
                let latestSortedFlag = false;
                let hideTimeoutNodesEnabled = true;
                let fastTestPollTimer = null;

                function renderActivePhoneGroup() {
                  const tabsEl = document.getElementById('proxyGroupTabs');
                  if (tabsEl) {
                    if (cachedGroups.length > 1) {
                      tabsEl.style.display = 'flex';
                      tabsEl.innerHTML = cachedGroups.map((g, idx) =>
                        '<button class="group-tab ' + (g.name === activePhoneGroupName ? 'active' : '') + '" onclick="switchPhoneGroupByIndex(' + idx + ')">' +
                          escapeHtml(g.name) + ' (' + (g.nodes ? g.nodes.length : 0) + ')' +
                        '</button>'
                      ).join('');
                    } else {
                      tabsEl.style.display = 'none';
                    }
                  }

                  const activeGroup = cachedGroups.find(g => g.name === activePhoneGroupName) || cachedGroups[0];
                  const rawNodes = activeGroup ? (activeGroup.nodes || []) : [];
                  const hiddenCount = rawNodes.filter(n => n.delayMs != null && n.delayMs < 0 && !n.isSelected).length;
                  const nodes = hideTimeoutNodesEnabled
                    ? rawNodes.filter(n => !(n.delayMs != null && n.delayMs < 0 && !n.isSelected))
                    : rawNodes;
                  cachedNodes = nodes;

                  const hideBtn = document.getElementById('hideTimeoutBtn');
                  if (hideBtn) {
                    hideBtn.classList.toggle('active', hideTimeoutNodesEnabled);
                    hideBtn.textContent = hideTimeoutNodesEnabled
                      ? (hiddenCount > 0 ? ('已隐藏超时 (' + hiddenCount + ')') : '隐藏超时 · 开')
                      : (hiddenCount > 0 ? ('显示超时 (' + hiddenCount + ')') : '隐藏超时 · 关');
                  }

                  const groupTitle = activeGroup ? activeGroup.name : 'PROXY';
                  const groupType = activeGroup ? (activeGroup.type || 'Selector') : 'Selector';
                  const isAuto = groupType.toLowerCase() !== 'selector';
                  const selectedName = activeGroup ? (activeGroup.selectedNode || '未选择') : '未选择';

                  document.getElementById('proxyGroupTitle').textContent = groupTitle + (isAuto ? ' · 自动选优' : '');
                  document.getElementById('proxySelectedHint').textContent =
                    '当前：' + selectedName +
                    (latestTestingFlag ? '（测速中...）' : (latestSortedFlag ? ' · 已按延迟排序' : ''));
                  document.getElementById('proxyCountChip').textContent = nodes.length + '/' + rawNodes.length + ' 项';

                  const grid = document.getElementById('nodeGrid');
                  if (!nodes.length) {
                    const emptyTitle = (rawNodes.length && hideTimeoutNodesEnabled) ? '当前分组节点均超时' : '暂无节点';
                    const emptyDesc = (rawNodes.length && hideTimeoutNodesEnabled)
                      ? '已隐藏 ' + rawNodes.length + ' 个超时节点，可点击右上角「已隐藏超时」查看全部，或点击闪电图标重新测速'
                      : '请先在「配置」页导入订阅链接或二维码';
                    grid.innerHTML = '<div class="empty-card" style="grid-column:1 / -1"><div class="empty-title">' + emptyTitle + '</div><div class="empty-desc">' + emptyDesc + '</div></div>';
                    return;
                  }
                  grid.innerHTML = nodes.map((n, idx) => {
                    let delayCls = 'delay-none', delayTxt = '-- ms';
                    if (n.isTesting) { delayTxt = '测速中...'; }
                    else if (n.delayMs != null) {
                      if (n.delayMs < 0) {
                        delayTxt = '超时';
                        delayCls = 'delay-bad';
                      } else {
                        delayTxt = n.delayMs + ' ms';
                        delayCls = n.delayMs < 150 ? 'delay-good' : (n.delayMs < 350 ? 'delay-mid' : 'delay-bad');
                      }
                    }
                    return '<div class="node-card ' + (n.isSelected ? 'active' : '') + '" onclick="selectNodeByIndex(' + idx + ')">' +
                      '<div class="node-name">' + escapeHtml(n.name) + '</div>' +
                      '<div class="node-foot">' +
                        '<span class="node-type">' + escapeHtml(n.type) + '</span>' +
                        '<span class="' + delayCls + '">' + delayTxt + '</span>' +
                      '</div>' +
                    '</div>';
                  }).join('');
                }

                function switchPhoneGroupByIndex(idx) {
                  const g = cachedGroups[idx];
                  if (!g) return;
                  activePhoneGroupName = g.name;
                  renderActivePhoneGroup();
                }

                async function loadNodes() {
                  const data = await (await fetch('/api/nodes')).json();
                  latestTestingFlag = !!data.isTestingAllDelays;
                  latestSortedFlag = !!data.isSortedByDelay;
                  if (typeof data.hideTimeoutNodes === 'boolean') {
                    hideTimeoutNodesEnabled = data.hideTimeoutNodes;
                  }
                  const groups = data.groups && data.groups.length
                    ? data.groups
                    : [{
                        name: data.groupName || 'PROXY',
                        type: 'Selector',
                        selectedNode: data.selectedNode || '未选择',
                        nodes: data.nodes || []
                      }];
                  cachedGroups = groups;
                  if (!activePhoneGroupName || !cachedGroups.some(g => g.name === activePhoneGroupName)) {
                    activePhoneGroupName = data.groupName || (cachedGroups[0] ? cachedGroups[0].name : 'PROXY');
                  }
                  renderActivePhoneGroup();
                  if (!latestTestingFlag && fastTestPollTimer) {
                    clearInterval(fastTestPollTimer);
                    fastTestPollTimer = null;
                  }
                }

                async function toggleHideTimeout() {
                  const next = !hideTimeoutNodesEnabled;
                  hideTimeoutNodesEnabled = next;
                  renderActivePhoneGroup();
                  try {
                    const res = await fetchWithTimeout('/api/nodes/hide-timeout', {
                      method: 'POST',
                      headers: { 'Content-Type': 'application/json; charset=utf-8' },
                      body: JSON.stringify({ hide: next })
                    }, 10000);
                    const data = await res.json();
                    showToast(data.message || (next ? '已隐藏超时节点' : '已显示全部节点'));
                  } catch (e) {
                    showToast('同步开关失败：' + (e && e.message ? e.message : '网络异常'));
                  }
                }

                async function selectNodeByIndex(idx) {
                  const node = cachedNodes[idx];
                  if (!node) return;
                  const res = await fetchWithTimeout('/api/nodes/select', {
                    method: 'POST',
                    headers: { 'Content-Type': 'application/json; charset=utf-8' },
                    body: JSON.stringify({ group: activePhoneGroupName, name: node.name })
                  }, 15000);
                  const data = await res.json();
                  showToast(data.message || data.error || '已切换节点');
                  await Promise.all([loadNodes(), loadStatus()]);
                }

                async function testAllDelays() {
                  try {
                    const res = await fetchWithTimeout('/api/nodes/test-all', {
                      method: 'POST',
                      headers: { 'Content-Type': 'application/json; charset=utf-8' },
                      body: JSON.stringify({ group: activePhoneGroupName })
                    }, 10000);
                    const data = await res.json();
                    showToast(data.message || data.error || '已发起测速');
                    if (data.ok) {
                      loadNodes().catch(() => {});
                      if (fastTestPollTimer) clearInterval(fastTestPollTimer);
                      let ticks = 0;
                      fastTestPollTimer = setInterval(() => {
                        ticks += 1;
                        loadNodes().catch(() => {});
                        if (ticks >= 25) {
                          clearInterval(fastTestPollTimer);
                          fastTestPollTimer = null;
                        }
                      }, 1200);
                    }
                  } catch (e) {
                    showToast('测速请求失败：' + (e && e.message ? e.message : '请检查连接'));
                  }
                }

                async function toggleTvVpn() {
                  const res = await fetch('/api/vpn/toggle', { method: 'POST' });
                  const data = await res.json();
                  showToast(data.message || data.error || '已操作');
                  setTimeout(loadStatus, 900);
                }

                let cachedIpInfo = null;
                let maskIpEnabled = false;

                function maskIpText(ip) {
                  if (!ip) return '--';
                  if (!maskIpEnabled) return ip;
                  const s = String(ip);
                  const v4 = s.split('.');
                  if (v4.length === 4) return v4[0] + '.' + v4[1] + '.*.*';
                  const v6 = s.split(':');
                  return v6.length >= 3 ? (v6[0] + ':' + v6[1] + ':****:****') : '***';
                }

                function toggleIpMask() {
                  maskIpEnabled = !maskIpEnabled;
                  const btn = document.getElementById('ipMaskBtn');
                  if (btn) btn.textContent = maskIpEnabled ? '显示 IP' : '隐藏 IP';
                  renderIpInfo();
                }

                function renderIpEndpointBlock(title, info, isLoading) {
                  if (!info || !info.ip) {
                    const hint = isLoading ? '正在探测中...' : ((info && info.error) ? info.error : '暂无数据，请点击刷新');
                    return '<div class="ip-block"><div class="ip-badge">' + escapeHtml(title) + '</div><div style="font-size:13px;color:var(--muted)">' + escapeHtml(hint) + '</div></div>';
                  }
                  const loc = [info.city, info.region].filter(Boolean).filter((v, i, a) => a.indexOf(v) === i).join(', ') || '--';
                  return '<div class="ip-block">' +
                    '<div class="ip-badge">' + escapeHtml(title) + '</div>' +
                    '<div class="ip-main-row">' +
                      '<div class="ip-country">' + escapeHtml((info.flag || '🌐') + ' ' + (info.country || info.countryCode || '未知')) + '</div>' +
                      (info.asn ? '<span class="expire-chip">' + escapeHtml(info.asn) + '</span>' : '') +
                    '</div>' +
                    '<div class="ip-addr">IP: ' + escapeHtml(maskIpText(info.ip)) + '</div>' +
                    '<div class="ip-meta-grid">' +
                      '<div>服务商：<b>' + escapeHtml(info.isp || '--') + '</b></div>' +
                      '<div>组织：<b>' + escapeHtml(info.org || info.isp || '--') + '</b></div>' +
                      '<div>位置：<b>' + escapeHtml(loc) + '</b></div>' +
                      '<div>时区：<b>' + escapeHtml(info.timezone || '--') + '</b></div>' +
                    '</div>' +
                  '</div>';
                }

                function renderIpInfo() {
                  const box = document.getElementById('ipInfoContainer');
                  if (!box || !cachedIpInfo) return;
                  const isLoading = !!cachedIpInfo.isLoading;
                  box.innerHTML =
                    renderIpEndpointBlock('出口 IP · 代理出站', cachedIpInfo.exitIp, isLoading) +
                    renderIpEndpointBlock('入口 IP · 本地宽带直连', cachedIpInfo.entryIp, isLoading);
                }

                async function loadIpInfo() {
                  cachedIpInfo = await (await fetch('/api/ip-info')).json();
                  renderIpInfo();
                }

                async function refreshIpInfo() {
                  showToast('正在刷新出口与入口 IP...');
                  await fetch('/api/ip-info/refresh', { method: 'POST' });
                  loadIpInfo().catch(() => {});
                  setTimeout(() => loadIpInfo().catch(() => {}), 2000);
                  setTimeout(() => loadIpInfo().catch(() => {}), 4500);
                }

                function renderTrafficChart(samples) {
                  const downLine = document.getElementById('chartDownLine');
                  const downFill = document.getElementById('chartDownFill');
                  const upLine = document.getElementById('chartUpLine');
                  const upFill = document.getElementById('chartUpFill');
                  const peakEl = document.getElementById('dashChartPeak');
                  if (!downLine || !upLine) return;
                  let maxVal = 1024;
                  for (let i = 0; i < samples.length; i++) {
                    const pair = samples[i];
                    if (pair[0] > maxVal) maxVal = pair[0];
                    if (pair[1] > maxVal) maxVal = pair[1];
                  }
                  if (peakEl) peakEl.textContent = '峰值 ' + formatBytes(maxVal) + '/s';
                  if (samples.length < 2) {
                    downLine.setAttribute('d', '');
                    downFill.setAttribute('d', '');
                    upLine.setAttribute('d', '');
                    upFill.setAttribute('d', '');
                    return;
                  }
                  const W = 320, H = 90, TOP = 6;
                  function buildPaths(idxVal) {
                    const pts = samples.map((s, i) => {
                      const x = (W * i) / (samples.length - 1);
                      const r = Math.min(1, Math.max(0, (s[idxVal] || 0) / maxVal));
                      const y = TOP + (H - TOP) * (1 - r);
                      return [x, y];
                    });
                    let d = 'M ' + pts[0][0].toFixed(1) + ' ' + pts[0][1].toFixed(1);
                    for (let i = 1; i < pts.length; i++) {
                      const mx = ((pts[i - 1][0] + pts[i][0]) / 2).toFixed(1);
                      d += ' C ' + mx + ' ' + pts[i - 1][1].toFixed(1) + ', ' + mx + ' ' + pts[i][1].toFixed(1) + ', ' + pts[i][0].toFixed(1) + ' ' + pts[i][1].toFixed(1);
                    }
                    const fill = d + ' L ' + pts[pts.length - 1][0].toFixed(1) + ' ' + H + ' L ' + pts[0][0].toFixed(1) + ' ' + H + ' Z';
                    return [d, fill];
                  }
                  const dDown = buildPaths(1);
                  const dUp = buildPaths(0);
                  downLine.setAttribute('d', dDown[0]);
                  downFill.setAttribute('d', dDown[1]);
                  upLine.setAttribute('d', dUp[0]);
                  upFill.setAttribute('d', dUp[1]);
                }

                async function loadServices() {
                  const data = await (await fetch('/api/services')).json();
                  const list = data.services || [];
                  const grid = document.getElementById('serviceGrid');
                  if (!grid) return;
                  grid.innerHTML = list.map(s => {
                    let cls = 'delay-none', label = '待检测';
                    if (s.status === 'CHECKING') { label = '检测中...'; }
                    else if (s.status === 'AVAILABLE') {
                      cls = 'delay-good';
                      label = (s.region ? s.region + ' · ' : '可达 · ') + (s.latencyMs ? s.latencyMs + 'ms' : 'OK');
                    } else if (s.status === 'FAILED') {
                      cls = 'delay-bad';
                      label = s.detail || '失败';
                    }
                    return '<div class="node-card" style="min-height:62px;padding:10px 12px">' +
                      '<div class="node-name" style="font-size:13px">' + escapeHtml(s.name) + '</div>' +
                      '<div class="node-foot" style="margin-top:4px"><span class="' + cls + '">' + escapeHtml(label) + '</span></div>' +
                    '</div>';
                  }).join('');
                }

                async function triggerServiceCheck() {
                  const res = await fetch('/api/services/check', { method: 'POST' });
                  const data = await res.json();
                  showToast(data.message || '开始检测外网服务');
                  loadServices().catch(() => {});
                  setTimeout(() => loadServices().catch(() => {}), 2000);
                  setTimeout(() => loadServices().catch(() => {}), 4500);
                }

                async function loadApps(showFeedback) {
                  try {
                    const url = showFeedback ? '/api/apps?refresh=1' : '/api/apps';
                    const appsResp = await (await fetchWithTimeout(url, {}, 15000)).json();
                    allApps = appsResp.apps || [];
                    selectedPkgs = new Set(appsResp.selectedPackages || []);
                    setMode(appsResp.mode || 'GLOBAL');
                    renderApps();
                    if (showFeedback) showToast('已刷新电视应用（共 ' + allApps.length + ' 个）');
                  } catch (e) {
                    const reason = e && e.message ? '（' + escapeHtml(e.message) + '）' : '';
                    document.getElementById('appList').innerHTML =
                      '<div style="padding:18px;color:#d9383a;text-align:center;font-size:13px">读取应用列表失败' + reason + '，请点击右上角刷新重试</div>';
                  }
                }

                function renderOutboundMode(mode) {
                  const labels = { rule: '规则模式', global: '全局模式', direct: '直连模式' };
                  const el = document.getElementById('dashOutboundLabel');
                  if (el) el.textContent = labels[mode] || '规则模式';
                  document.querySelectorAll('[data-outbound]').forEach(item => {
                    const active = item.dataset.outbound === mode;
                    item.classList.toggle('selected', active);
                    const chk = item.querySelector('.outbound-check');
                    if (chk) chk.textContent = active ? '✓' : '';
                  });
                }

                async function setOutboundMode(mode) {
                  renderOutboundMode(mode);
                  const res = await fetch('/api/outbound-mode', {
                    method: 'POST',
                    headers: { 'Content-Type': 'application/json; charset=utf-8' },
                    body: JSON.stringify({ mode })
                  });
                  const data = await res.json();
                  showToast(data.message || data.error || '模式已更新');
                  loadStatus();
                }

                let urlImportAbortCtrl = null;
                let urlImportTimer = null;

                async function fetchWithTimeout(resource, options, timeoutMs) {
                  const opts = Object.assign({}, options || {});
                  let timer = null;
                  let localCtrl = null;
                  if (typeof AbortController !== 'undefined' && !opts.signal) {
                    localCtrl = new AbortController();
                    opts.signal = localCtrl.signal;
                    timer = setTimeout(() => localCtrl.abort(), timeoutMs || 25000);
                  }
                  try {
                    return await fetch(resource, opts);
                  } finally {
                    if (timer) clearTimeout(timer);
                  }
                }

                function clearUrlImportFeedback() {
                  const box = document.getElementById('urlImportFeedback');
                  if (box) box.style.display = 'none';
                }

                function showUrlImportError(msg) {
                  const box = document.getElementById('urlImportFeedback');
                  const txt = document.getElementById('urlImportErrorText');
                  if (txt) txt.textContent = msg;
                  if (box) box.style.display = 'block';
                }

                function cancelAndCloseUrlSheet() {
                  if (urlImportAbortCtrl) {
                    try { urlImportAbortCtrl.abort(); } catch (_) {}
                    urlImportAbortCtrl = null;
                  }
                  if (urlImportTimer) {
                    clearInterval(urlImportTimer);
                    urlImportTimer = null;
                  }
                  clearUrlImportFeedback();
                  closeSheets();
                }

                function downloadSubOnPhone() {
                  const url = document.getElementById('subUrlInput').value.trim();
                  if (!url) { showToast('请先输入订阅链接'); return; }
                  window.open(url, '_blank');
                  showToast('已用手机打开链接，下载完成后点「选择刚下载的文件导入」');
                }

                async function tryPhoneRelayImport() {
                  const url = document.getElementById('subUrlInput').value.trim();
                  const name = document.getElementById('subNameInput').value.trim();
                  if (!url) { showToast('请先输入订阅链接'); return; }
                  const btn = document.getElementById('importUrlBtn');
                  btn.disabled = true;
                  btn.textContent = '手机拉取中...';
                  try {
                    const remoteRes = await fetchWithTimeout(url, { method: 'GET' }, 15000);
                    if (!remoteRes.ok) throw new Error('HTTP ' + remoteRes.status);
                    const content = await remoteRes.text();
                    if (!content || !content.trim()) throw new Error('订阅内容为空');
                    btn.textContent = '正在同步至 TV...';
                    const res = await fetchWithTimeout('/api/profiles/import-content', {
                      method: 'POST',
                      headers: { 'Content-Type': 'application/json; charset=utf-8' },
                      body: JSON.stringify({ content, name: name || '手机中转订阅' })
                    }, 20000);
                    const data = await res.json();
                    showToast(data.message || data.error || '导入完成');
                    if (data.ok) {
                      document.getElementById('subUrlInput').value = '';
                      document.getElementById('subNameInput').value = '';
                      clearUrlImportFeedback();
                      closeSheets();
                      await Promise.all([loadProfiles(), loadStatus()]);
                    } else {
                      showUrlImportError(data.error || 'TV 解析失败');
                    }
                  } catch (e) {
                    showUrlImportError('手机浏览器直拉被机场跨域限制（CORS）拦截。请点「手机浏览器打开下载」保存订阅文件，再点「选择刚下载的文件导入」即可 1 秒完成。');
                  } finally {
                    btn.disabled = false;
                    btn.textContent = '拉取并同步至 TV';
                  }
                }

                async function submitUrlImport() {
                  const url = document.getElementById('subUrlInput').value.trim();
                  const name = document.getElementById('subNameInput').value.trim();
                  if (!url) { showToast('请先粘贴订阅链接'); return; }
                  clearUrlImportFeedback();
                  const btn = document.getElementById('importUrlBtn');
                  btn.disabled = true;
                  let elapsed = 0;
                  btn.textContent = '正在拉取并解析... (0s)';
                  if (urlImportTimer) clearInterval(urlImportTimer);
                  urlImportTimer = setInterval(() => {
                    elapsed += 1;
                    btn.textContent = '正在拉取并解析... (' + elapsed + 's)';
                  }, 1000);

                  let timeoutHandle = null;
                  let timedOut = false;
                  const fetchOpts = {
                    method: 'POST',
                    headers: { 'Content-Type': 'application/json; charset=utf-8' },
                    body: JSON.stringify({ url, name })
                  };
                  if (typeof AbortController !== 'undefined') {
                    urlImportAbortCtrl = new AbortController();
                    fetchOpts.signal = urlImportAbortCtrl.signal;
                    timeoutHandle = setTimeout(() => {
                      timedOut = true;
                      if (urlImportAbortCtrl) urlImportAbortCtrl.abort();
                    }, 22000);
                  }

                  try {
                    const res = await fetch('/api/profiles/import-url', fetchOpts);
                    const data = await res.json();
                    if (data.ok) {
                      showToast(data.message || '导入成功');
                      document.getElementById('subUrlInput').value = '';
                      document.getElementById('subNameInput').value = '';
                      clearUrlImportFeedback();
                      closeSheets();
                      await Promise.all([loadProfiles(), loadStatus()]);
                    } else {
                      const errMsg = data.error || '导入失败';
                      showToast(errMsg);
                      showUrlImportError(errMsg);
                    }
                  } catch (e) {
                    if (e && e.name === 'AbortError') {
                      const msg = timedOut
                        ? '等待电视拉取超时（22 秒）。通常是因为电视尚未开启代理，无法直连该机场订阅域名。请使用下方手机中转或下载导入：'
                        : '已取消本次拉取';
                      showToast(msg);
                      if (timedOut) showUrlImportError(msg);
                    } else {
                      const msg = '连接电视失败：' + (e && e.message ? e.message : '网络中断');
                      showToast(msg);
                      showUrlImportError(msg);
                    }
                  } finally {
                    if (timeoutHandle) clearTimeout(timeoutHandle);
                    if (urlImportTimer) {
                      clearInterval(urlImportTimer);
                      urlImportTimer = null;
                    }
                    urlImportAbortCtrl = null;
                    btn.disabled = false;
                    btn.textContent = '拉取并同步至 TV';
                  }
                }

                async function handleQrImageSelected(e) {
                  const file = e.target.files[0];
                  if (!file) return;
                  showToast('正在识别二维码...');
                  try {
                    // 1. 优先尝试手机浏览器原生 BarcodeDetector
                    let decodedText = '';
                    if ('BarcodeDetector' in window) {
                      try {
                        const bitmap = await createImageBitmap(file);
                        const detector = new BarcodeDetector({ formats: ['qr_code'] });
                        const codes = await detector.detect(bitmap);
                        if (codes && codes.length && codes[0].rawValue) {
                          decodedText = codes[0].rawValue.trim();
                        }
                      } catch (_) {}
                    }
                    // 2. 回退到电视端内置 ZXing 解码（零外部依赖，兼容全部浏览器）
                    if (!decodedText) {
                      const dataUrl = await compressImageToDataUrl(file, 1200);
                      const res = await fetchWithTimeout('/api/qr/decode', {
                        method: 'POST',
                        headers: { 'Content-Type': 'application/json; charset=utf-8' },
                        body: JSON.stringify({ imageBase64: dataUrl })
                      }, 20000);
                      const data = await res.json();
                      if (!data.ok) {
                        showToast(data.error || '未识别到二维码');
                        return;
                      }
                      decodedText = data.text || '';
                    }

                    if (!decodedText) {
                      showToast('未识别到有效二维码内容');
                      return;
                    }
                    showToast('已识别二维码，请确认导入');
                    openUrlImportModal(decodedText);
                  } catch (err) {
                    showToast('二维码识别失败：' + err.message);
                  }
                }

                function compressImageToDataUrl(file, maxEdge) {
                  return new Promise((resolve, reject) => {
                    const reader = new FileReader();
                    reader.onerror = () => reject(new Error('读取图片失败'));
                    reader.onload = () => {
                      const img = new Image();
                      img.onerror = () => resolve(reader.result);
                      img.onload = () => {
                        let w = img.width, h = img.height;
                        if (w > maxEdge || h > maxEdge) {
                          const ratio = Math.min(maxEdge / w, maxEdge / h);
                          w = Math.round(w * ratio);
                          h = Math.round(h * ratio);
                        }
                        const canvas = document.createElement('canvas');
                        canvas.width = w;
                        canvas.height = h;
                        canvas.getContext('2d').drawImage(img, 0, 0, w, h);
                        resolve(canvas.toDataURL('image/jpeg', 0.9));
                      };
                      img.src = reader.result;
                    };
                    reader.readAsDataURL(file);
                  });
                }

                async function handleLocalFileSelected(e) {
                  const file = e.target.files[0];
                  if (!file) return;
                  showToast('正在解析本地配置...');
                  try {
                    const text = await file.text();
                    const name = file.name.replace(/\.(json|yaml|yml|txt)$/i, '');
                    const res = await fetchWithTimeout('/api/profiles/import-content', {
                      method: 'POST',
                      headers: { 'Content-Type': 'application/json; charset=utf-8' },
                      body: JSON.stringify({ content: text, name })
                    }, 25000);
                    const data = await res.json();
                    showToast(data.message || data.error || '导入完成');
                    if (data.ok) {
                      clearUrlImportFeedback();
                      closeSheets();
                      await Promise.all([loadProfiles(), loadStatus()]);
                    }
                  } catch (err) {
                    showToast('本地文件导入失败：' + (err && err.message ? err.message : '请求超时'));
                  }
                }

                async function selectProfile(id) {
                  try {
                    const res = await fetchWithTimeout('/api/profiles/select', {
                      method: 'POST',
                      headers: { 'Content-Type': 'application/json; charset=utf-8' },
                      body: JSON.stringify({ id })
                    }, 15000);
                    const data = await res.json();
                    showToast(data.message || data.error || '已切换');
                    await Promise.all([loadProfiles(), loadStatus()]);
                  } catch (err) {
                    showToast('切换失败：' + (err && err.message ? err.message : '请求超时'));
                  }
                }

                async function refreshOneProfile(id) {
                  showToast('正在更新订阅...');
                  try {
                    const res = await fetchWithTimeout('/api/profiles/refresh', {
                      method: 'POST',
                      headers: { 'Content-Type': 'application/json; charset=utf-8' },
                      body: JSON.stringify({ id })
                    }, 25000);
                    const data = await res.json();
                    showToast(data.message || data.error || '更新完成');
                    await Promise.all([loadProfiles(), loadStatus()]);
                  } catch (err) {
                    showToast('更新订阅超时或失败：' + (err && err.message ? err.message : '请检查网络'));
                  }
                }

                async function refreshAllProfiles() {
                  showToast('正在更新全部订阅...');
                  try {
                    const res = await fetchWithTimeout('/api/profiles/refresh', {
                      method: 'POST',
                      headers: { 'Content-Type': 'application/json; charset=utf-8' },
                      body: JSON.stringify({ all: true })
                    }, 45000);
                    const data = await res.json();
                    showToast(data.message || data.error || '全部更新完成');
                    await Promise.all([loadProfiles(), loadStatus()]);
                  } catch (err) {
                    showToast('全部更新超时或失败：' + (err && err.message ? err.message : '请检查网络'));
                  }
                }

                async function deleteProfile(id) {
                  const name = profileNamesById[id] || '未命名配置';
                  if (!confirm('确认删除订阅「' + name + '」？')) return;
                  try {
                    const res = await fetchWithTimeout('/api/profiles/delete', {
                      method: 'POST',
                      headers: { 'Content-Type': 'application/json; charset=utf-8' },
                      body: JSON.stringify({ id })
                    }, 15000);
                    const data = await res.json();
                    showToast(data.message || data.error || '已删除');
                    await Promise.all([loadProfiles(), loadStatus()]);
                  } catch (err) {
                    showToast('删除失败：' + (err && err.message ? err.message : '请求超时'));
                  }
                }

                async function saveManualConfig() {
                  const raw = document.getElementById('configEditor').value;
                  if (!raw.trim()) { showToast('配置内容不能为空'); return; }
                  try {
                    const res = await fetchWithTimeout('/api/config', {
                      method: 'POST',
                      headers: { 'Content-Type': 'application/json; charset=utf-8' },
                      body: JSON.stringify({ config: raw })
                    }, 20000);
                    const data = await res.json();
                    showToast(data.message || data.error || '已保存');
                    if (data.ok) {
                      closeSheets();
                      await Promise.all([loadProfiles(), loadStatus()]);
                    }
                  } catch (err) {
                    showToast('保存失败：' + (err && err.message ? err.message : '请求超时'));
                  }
                }

                let filteredAppsCache = [];

                function setMode(mode) {
                  currentMode = mode;
                  document.querySelectorAll('[data-mode]').forEach(el => {
                    const active = el.dataset.mode === mode;
                    el.classList.toggle('selected', active);
                    const chk = el.querySelector('.mode-check');
                    if (chk) chk.textContent = active ? '✓' : '';
                  });
                }

                function renderApps() {
                  const kw = document.getElementById('appSearch').value.trim().toLowerCase();
                  document.getElementById('selectedAppCount').textContent = '已选 ' + selectedPkgs.size + ' 个';
                  const list = document.getElementById('appList');
                  filteredAppsCache = allApps.filter(a =>
                    (a.label || '').toLowerCase().includes(kw) || (a.packageName || '').toLowerCase().includes(kw)
                  );
                  if (!filteredAppsCache.length) {
                    list.innerHTML = '<div style="padding:18px;color:#726669;text-align:center;font-size:13px">暂无匹配的非系统应用</div>';
                    return;
                  }
                  list.innerHTML = filteredAppsCache.map((a, idx) => {
                    const checked = selectedPkgs.has(a.packageName) ? 'checked' : '';
                    return '<label class="app-item">' +
                      '<div><div class="app-name">' + escapeHtml(a.label) + '</div>' +
                      '<div class="app-pkg">' + escapeHtml(a.packageName) + '</div></div>' +
                      '<input type="checkbox" ' + checked + ' onchange="togglePkgByIndex(' + idx + ', this.checked)" />' +
                      '</label>';
                  }).join('');
                }

                function togglePkgByIndex(idx, checked) {
                  const app = filteredAppsCache[idx];
                  if (!app) return;
                  if (checked) selectedPkgs.add(app.packageName); else selectedPkgs.delete(app.packageName);
                  document.getElementById('selectedAppCount').textContent = '已选 ' + selectedPkgs.size + ' 个';
                }

                async function saveSplitTunnel() {
                  const res = await fetch('/api/split-tunnel', {
                    method: 'POST',
                    headers: { 'Content-Type': 'application/json; charset=utf-8' },
                    body: JSON.stringify({ mode: currentMode, packages: Array.from(selectedPkgs) })
                  });
                  const data = await res.json();
                  showToast(data.message || data.error || '已下发');
                  loadStatus();
                }

                async function bootstrap() {
                  await Promise.allSettled([loadProfiles(), loadStatus(), loadIpInfo(), loadNodes(), loadServices(), loadApps(false)]);
                  setInterval(() => {
                    loadStatus().catch(() => {});
                    if (activeTab === 'proxies') loadNodes().catch(() => {});
                    if (activeTab === 'dashboard') {
                      loadServices().catch(() => {});
                      loadIpInfo().catch(() => {});
                    }
                  }, 3000);
                }

                bootstrap().catch(err => showToast('加载失败：' + err.message));
              </script>
            </body>
            </html>
        """.trimIndent()
    }
}
