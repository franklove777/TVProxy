package com.tvproxy.app.data

import android.content.Context
import android.content.SharedPreferences
import com.tvproxy.app.core.CoreKernelProvider
import com.tvproxy.app.core.KernelConfigAdapter
import com.tvproxy.app.model.OutboundMode
import com.tvproxy.app.model.SplitTunnelConfig
import com.tvproxy.app.model.SplitTunnelMode
import com.tvproxy.app.model.SubscriptionProfile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * 负责持久化与校验多订阅档案、当前激活内核配置及分应用分流配置。
 */
class ConfigRepository(
    context: Context,
    private val configAdapter: KernelConfigAdapter = CoreKernelProvider.createConfigAdapter()
) {

    private val appContext = context.applicationContext
    private val prefs: SharedPreferences =
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val profilesDir: File =
        File(appContext.filesDir, "profiles_${configAdapter.configFormat}").apply { mkdirs() }

    @Volatile
    private var cachedClashApiSecret: String? = null

    private val _splitTunnelConfig = MutableStateFlow(loadSplitTunnelConfig())
    val splitTunnelConfig: StateFlow<SplitTunnelConfig> = _splitTunnelConfig.asStateFlow()

    private val _outboundMode = MutableStateFlow(loadOutboundMode())
    val outboundMode: StateFlow<OutboundMode> = _outboundMode.asStateFlow()

    private val _hideTimeoutNodes = MutableStateFlow(prefs.getBoolean(KEY_HIDE_TIMEOUT_NODES, true))
    val hideTimeoutNodes: StateFlow<Boolean> = _hideTimeoutNodes.asStateFlow()

    private val _configUpdatedAt = MutableStateFlow(prefs.getLong(KEY_UPDATED_AT, 0L))
    val configUpdatedAt: StateFlow<Long> = _configUpdatedAt.asStateFlow()

    private val _profiles = MutableStateFlow(loadProfiles())
    val profiles: StateFlow<List<SubscriptionProfile>> = _profiles.asStateFlow()

    private val _activeProfileId = MutableStateFlow(loadActiveProfileId())
    val activeProfileId: StateFlow<String?> = _activeProfileId.asStateFlow()

    val coreName: String
        get() = configAdapter.coreName

    val configFormat: String
        get() = configAdapter.configFormat

    val configFileAccept: String
        get() = configAdapter.configFileAccept

    fun getActiveProfile(): SubscriptionProfile? {
        val activeId = _activeProfileId.value ?: return null
        return _profiles.value.firstOrNull { it.id == activeId }
    }

    /**
     * 获取当前可直接交给内核启动的有效配置（自动确保开启 127.0.0.1:9090 Clash API 与当前出站模式）。
     */
    fun getEffectiveConfig(): String {
        val raw = getRawConfig()
        val normalized = configAdapter.normalizeAndValidate(raw)
        return SubscriptionConverter.applyOutboundMode(
            configContent = normalized,
            targetFormat = configAdapter.configFormat,
            mode = _outboundMode.value
        )
    }

    fun getRawConfig(): String {
        val activeId = _activeProfileId.value
        if (!activeId.isNullOrBlank()) {
            val file = profileFile(activeId)
            if (file.isFile) {
                val content = runCatching { file.readText(Charsets.UTF_8) }.getOrNull()
                if (!content.isNullOrBlank()) return content
            }
        }
        return prefs.getString(configAdapter.storageKey, null)?.takeIf { it.isNotBlank() }
            ?: configAdapter.defaultConfig
    }

    /**
     * 读取配置中 Clash API 的 secret（如有），供本地 REST / WebSocket 客户端鉴权使用。
     */
    fun getClashApiSecret(): String {
        cachedClashApiSecret?.let { return it }
        val secret = runCatching {
            configAdapter.extractClashApiSecret(getEffectiveConfig())
        }.getOrDefault("")
        cachedClashApiSecret = secret
        return secret
    }

    /**
     * 从本地保存的当前配置中提取节点预览列表，使手机导入或切换订阅后无需开启 VPN 即可立即在 TV 上看到全部节点。
     */
    fun getLocalNodesPreview(): LocalNodesPreview {
        return runCatching {
            SubscriptionConverter.extractPreviewNodes(getRawConfig(), configAdapter.configFormat)
        }.getOrDefault(LocalNodesPreview())
    }

    /**
     * 更新当前激活配置的默认节点（用于未开启 VPN 时在 TV 上提前选择节点）。
     */
    fun updatePreferredNode(groupName: String, nodeName: String) {
        val currentRaw = getRawConfig()
        val updated = SubscriptionConverter.updateDefaultSelectedNode(
            configContent = currentRaw,
            targetFormat = configAdapter.configFormat,
            groupName = groupName,
            nodeName = nodeName
        ) ?: return

        val activeId = _activeProfileId.value
        if (!activeId.isNullOrBlank()) {
            runCatching { writeProfileFile(profileFile(activeId), updated) }
        }
        prefs.edit().putString(configAdapter.storageKey, updated).apply()
        cachedClashApiSecret = null
    }

    /**
     * 手动保存/编辑当前配置（自动兼容 Sing-box JSON / Clash YAML / Base64 链接）。
     */
    fun saveConfig(rawConfig: String): Result<String> {
        return runCatching {
            val converted = SubscriptionConverter.convertForCore(rawConfig, configAdapter.configFormat).getOrThrow()
            val normalized = configAdapter.normalizeAndValidate(converted.configContent)
            val now = System.currentTimeMillis()

            val active = getActiveProfile()
            if (active != null) {
                writeProfileFile(profileFile(active.id), normalized)
                val updated = _profiles.value.map {
                    if (it.id == active.id) it.copy(updatedAtMs = now, nodeCount = converted.nodeCount) else it
                }
                persistProfiles(updated, active.id)
            } else {
                val id = UUID.randomUUID().toString()
                writeProfileFile(profileFile(id), normalized)
                val created = SubscriptionProfile(
                    id = id,
                    name = "手动配置",
                    updatedAtMs = now,
                    nodeCount = converted.nodeCount
                )
                persistProfiles(_profiles.value + created, id)
            }

            prefs.edit()
                .putString(configAdapter.storageKey, normalized)
                .putLong(KEY_UPDATED_AT, now)
                .apply()
            cachedClashApiSecret = null
            _configUpdatedAt.value = now
            normalized
        }
    }

    /**
     * 通过订阅 URL 拉取、解析流量/到期信息并自动转换保存为一个订阅档案，同时激活生效。
     */
    fun importProfileFromUrl(url: String, customName: String? = null): Result<Pair<SubscriptionProfile, String>> {
        return runCatching {
            val fetched = SubscriptionConverter.fetchSubscriptionUrl(
                url = url,
                preferClashYaml = configAdapter.configFormat.equals("yaml", ignoreCase = true)
            ).getOrThrow()

            val converted = SubscriptionConverter.convertForCore(
                fetched.rawContent,
                configAdapter.configFormat
            ).getOrThrow()
            val normalized = configAdapter.normalizeAndValidate(converted.configContent)
            val now = System.currentTimeMillis()
            val id = UUID.randomUUID().toString()
            val finalName = customName?.trim()?.takeIf { it.isNotEmpty() }
                ?: fetched.suggestedName
                ?: "云端订阅"

            writeProfileFile(profileFile(id), normalized)
            val profile = SubscriptionProfile(
                id = id,
                name = finalName,
                url = url.trim(),
                usedBytes = fetched.usedBytes,
                totalBytes = fetched.totalBytes,
                expireEpochSec = fetched.expireEpochSec,
                updatedAtMs = now,
                nodeCount = converted.nodeCount
            )
            persistProfiles(listOf(profile) + _profiles.value, id)
            syncLegacyActiveConfig(normalized, now)
            profile to converted.sourceFormat
        }
    }

    /**
     * 通过上传文件或粘贴内容创建订阅档案并激活生效。
     */
    fun importProfileFromContent(
        rawContent: String,
        customName: String? = null
    ): Result<Pair<SubscriptionProfile, String>> {
        return runCatching {
            val converted = SubscriptionConverter.convertForCore(rawContent, configAdapter.configFormat).getOrThrow()
            val normalized = configAdapter.normalizeAndValidate(converted.configContent)
            val now = System.currentTimeMillis()
            val id = UUID.randomUUID().toString()
            val finalName = customName?.trim()?.takeIf { it.isNotEmpty() } ?: "本地导入配置"

            writeProfileFile(profileFile(id), normalized)
            val profile = SubscriptionProfile(
                id = id,
                name = finalName,
                url = "",
                updatedAtMs = now,
                nodeCount = converted.nodeCount
            )
            persistProfiles(listOf(profile) + _profiles.value, id)
            syncLegacyActiveConfig(normalized, now)
            profile to converted.sourceFormat
        }
    }

    /**
     * 切换激活的订阅档案。
     */
    fun selectProfile(profileId: String): Result<SubscriptionProfile> {
        return runCatching {
            val target = _profiles.value.firstOrNull { it.id == profileId }
                ?: throw IllegalArgumentException("未找到对应的订阅配置")
            val content = profileFile(target.id).takeIf { it.isFile }?.readText(Charsets.UTF_8)
                ?: throw IllegalStateException("配置文件已丢失，请重新更新或导入")
            val normalized = configAdapter.normalizeAndValidate(content)
            val now = System.currentTimeMillis()
            persistProfiles(_profiles.value, target.id)
            syncLegacyActiveConfig(normalized, now)
            cachedClashApiSecret = null
            target
        }
    }

    /**
     * 刷新单个带 URL 的订阅档案。
     */
    fun refreshProfile(profileId: String): Result<SubscriptionProfile> {
        return runCatching {
            val target = _profiles.value.firstOrNull { it.id == profileId }
                ?: throw IllegalArgumentException("未找到对应的订阅配置")
            require(target.url.isNotBlank()) { "本地导入的配置没有订阅链接，无法在线更新" }

            val fetched = SubscriptionConverter.fetchSubscriptionUrl(
                url = target.url,
                preferClashYaml = configAdapter.configFormat.equals("yaml", ignoreCase = true)
            ).getOrThrow()
            val converted = SubscriptionConverter.convertForCore(
                fetched.rawContent,
                configAdapter.configFormat
            ).getOrThrow()
            val normalized = configAdapter.normalizeAndValidate(converted.configContent)
            val now = System.currentTimeMillis()

            writeProfileFile(profileFile(target.id), normalized)
            val updatedProfile = target.copy(
                usedBytes = if (fetched.totalBytes > 0) fetched.usedBytes else target.usedBytes,
                totalBytes = if (fetched.totalBytes > 0) fetched.totalBytes else target.totalBytes,
                expireEpochSec = if (fetched.expireEpochSec > 0) fetched.expireEpochSec else target.expireEpochSec,
                updatedAtMs = now,
                nodeCount = converted.nodeCount
            )
            val updatedList = _profiles.value.map { if (it.id == target.id) updatedProfile else it }
            persistProfiles(updatedList, _activeProfileId.value)
            if (_activeProfileId.value == target.id) {
                syncLegacyActiveConfig(normalized, now)
            }
            cachedClashApiSecret = null
            updatedProfile
        }
    }

    /**
     * 删除指定订阅档案。
     */
    fun deleteProfile(profileId: String): Boolean {
        val current = _profiles.value
        if (current.none { it.id == profileId }) return false
        runCatching { profileFile(profileId).delete() }
        val remaining = current.filterNot { it.id == profileId }
        val newActiveId = if (_activeProfileId.value == profileId) {
            remaining.firstOrNull()?.id
        } else {
            _activeProfileId.value
        }
        persistProfiles(remaining, newActiveId)
        cachedClashApiSecret = null
        val now = System.currentTimeMillis()
        if (newActiveId != null) {
            val content = runCatching { profileFile(newActiveId).readText(Charsets.UTF_8) }.getOrNull()
            if (!content.isNullOrBlank()) {
                syncLegacyActiveConfig(content, now)
            }
        } else {
            prefs.edit()
                .remove(configAdapter.storageKey)
                .putLong(KEY_UPDATED_AT, now)
                .apply()
            _configUpdatedAt.value = now
        }
        return true
    }

    /**
     * 保存手机端下发的分流模式与包名列表。
     */
    fun saveSplitTunnelConfig(config: SplitTunnelConfig) {
        val cleaned = config.copy(
            packages = config.packages.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        )
        val jsonArray = JSONArray().apply {
            cleaned.packages.sorted().forEach { put(it) }
        }
        prefs.edit()
            .putString(KEY_SPLIT_MODE, cleaned.mode.name)
            .putString(KEY_SPLIT_PACKAGES, jsonArray.toString())
            .apply()
        _splitTunnelConfig.value = cleaned
    }

    /**
     * 保存用户选择的出站路由模式（规则 / 全局 / 直连）。
     */
    fun saveOutboundMode(mode: OutboundMode) {
        prefs.edit().putString(KEY_OUTBOUND_MODE, mode.apiValue).apply()
        _outboundMode.value = mode
    }

    /**
     * 保存「是否隐藏超时节点」偏好（默认开启，用户可在电视端与手机端随时切换）。
     */
    fun saveHideTimeoutNodes(hide: Boolean) {
        prefs.edit().putBoolean(KEY_HIDE_TIMEOUT_NODES, hide).apply()
        _hideTimeoutNodes.value = hide
    }

    private fun loadOutboundMode(): OutboundMode {
        return OutboundMode.fromValue(prefs.getString(KEY_OUTBOUND_MODE, OutboundMode.RULE.apiValue))
    }

    private fun syncLegacyActiveConfig(normalized: String, updatedAt: Long) {
        prefs.edit()
            .putString(configAdapter.storageKey, normalized)
            .putLong(KEY_UPDATED_AT, updatedAt)
            .apply()
        cachedClashApiSecret = null
        _configUpdatedAt.value = updatedAt
    }

    private fun profileFile(id: String): File = File(profilesDir, "$id.cfg")

    /**
     * 先写临时文件再原子替换，避免并发的 Clash API 请求读取到半截配置。
     */
    private fun writeProfileFile(file: File, content: String) {
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeText(content, Charsets.UTF_8)
        if (!tmp.renameTo(file)) {
            file.writeText(content, Charsets.UTF_8)
            tmp.delete()
        }
    }

    private fun profilesStorageKey(): String = "${KEY_PROFILES_PREFIX}_${configAdapter.configFormat}"
    private fun activeProfileKey(): String = "${KEY_ACTIVE_PROFILE_PREFIX}_${configAdapter.configFormat}"

    private fun persistProfiles(list: List<SubscriptionProfile>, activeId: String?) {
        val array = JSONArray().apply {
            list.forEach { p ->
                put(
                    JSONObject().apply {
                        put("id", p.id)
                        put("name", p.name)
                        put("url", p.url)
                        put("usedBytes", p.usedBytes)
                        put("totalBytes", p.totalBytes)
                        put("expireEpochSec", p.expireEpochSec)
                        put("updatedAtMs", p.updatedAtMs)
                        put("nodeCount", p.nodeCount)
                    }
                )
            }
        }
        prefs.edit()
            .putString(profilesStorageKey(), array.toString())
            .apply {
                if (activeId != null) putString(activeProfileKey(), activeId)
                else remove(activeProfileKey())
            }
            .apply()
        _profiles.value = list
        _activeProfileId.value = activeId
    }

    private fun loadProfiles(): List<SubscriptionProfile> {
        val raw = prefs.getString(profilesStorageKey(), null).orEmpty()
        if (raw.isBlank()) return emptyList()
        return buildList {
            runCatching {
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val id = o.optString("id").trim()
                    if (id.isEmpty()) continue
                    add(
                        SubscriptionProfile(
                            id = id,
                            name = o.optString("name", "未命名配置"),
                            url = o.optString("url", ""),
                            usedBytes = o.optLong("usedBytes", 0L),
                            totalBytes = o.optLong("totalBytes", 0L),
                            expireEpochSec = o.optLong("expireEpochSec", 0L),
                            updatedAtMs = o.optLong("updatedAtMs", 0L),
                            nodeCount = o.optInt("nodeCount", 0)
                        )
                    )
                }
            }
        }
    }

    private fun loadActiveProfileId(): String? {
        return prefs.getString(activeProfileKey(), null)?.takeIf { it.isNotBlank() }
    }

    private fun loadSplitTunnelConfig(): SplitTunnelConfig {
        val modeName = prefs.getString(KEY_SPLIT_MODE, SplitTunnelMode.GLOBAL.name)
        val mode = runCatching { SplitTunnelMode.valueOf(modeName.orEmpty()) }
            .getOrDefault(SplitTunnelMode.GLOBAL)
        val packagesJson = prefs.getString(KEY_SPLIT_PACKAGES, "[]").orEmpty()
        val packages = buildSet {
            runCatching {
                val arr = JSONArray(packagesJson)
                for (i in 0 until arr.length()) {
                    val pkg = arr.optString(i).trim()
                    if (pkg.isNotEmpty()) add(pkg)
                }
            }
        }
        return SplitTunnelConfig(mode = mode, packages = packages)
    }

    companion object {
        private const val PREFS_NAME = "tvproxy_preferences"
        private const val KEY_SPLIT_MODE = "split_tunnel_mode"
        private const val KEY_SPLIT_PACKAGES = "split_tunnel_packages"
        private const val KEY_OUTBOUND_MODE = "outbound_route_mode"
        private const val KEY_HIDE_TIMEOUT_NODES = "hide_timeout_nodes"
        private const val KEY_UPDATED_AT = "config_updated_at"
        private const val KEY_PROFILES_PREFIX = "subscription_profiles"
        private const val KEY_ACTIVE_PROFILE_PREFIX = "active_profile_id"

        const val CLASH_API_HOST = "127.0.0.1"
        const val CLASH_API_PORT = 9090
        const val CLASH_API_ADDRESS = "$CLASH_API_HOST:$CLASH_API_PORT"
    }
}
