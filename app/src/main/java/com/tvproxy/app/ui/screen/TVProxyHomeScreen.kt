package com.tvproxy.app.ui.screen

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.DataUsage
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.LightMode
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.SwapVert
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Widgets
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.tv.material3.Icon
import androidx.tv.material3.Text
import com.tvproxy.app.model.OutboundMode
import com.tvproxy.app.model.ProxyNode
import com.tvproxy.app.model.SubscriptionProfile
import com.tvproxy.app.model.TVProxyUiState
import com.tvproxy.app.model.VpnState
import com.tvproxy.app.ui.components.FocusableTvCard
import com.tvproxy.app.ui.components.MasterControlPanel
import com.tvproxy.app.ui.components.ProxyNodeGrid
import com.tvproxy.app.ui.components.QrConfigDialog
import com.tvproxy.app.ui.components.TopStatusBar
import com.tvproxy.app.ui.components.formatBytes
import com.tvproxy.app.ui.theme.TVProxyColors
import com.tvproxy.app.ui.theme.TVProxyFocusTokens
import kotlinx.coroutines.delay

/**
 * 电视端可模块化自由看板支持的功能卡片类型。
 */
enum class DashboardModuleType(
    val id: String,
    val title: String,
    val subtitle: String,
    val defaultEnabled: Boolean
) {
    OPERATION_MODE(
        id = "operation_mode",
        title = "运行模式",
        subtitle = "分流策略与代理状态",
        defaultEnabled = true
    ),
    REALTIME_SPEED(
        id = "realtime_speed",
        title = "实时网速",
        subtitle = "上下行实时吞吐速率",
        defaultEnabled = true
    ),
    NODE_DELAY(
        id = "node_delay",
        title = "节点延迟",
        subtitle = "当前节点延迟与测速",
        defaultEnabled = true
    ),
    ACTIVE_PROFILE(
        id = "active_profile",
        title = "当前订阅",
        subtitle = "订阅档案、流量与节点数",
        defaultEnabled = true
    ),
    CONNECTION_STATS(
        id = "connection_stats",
        title = "连接与流量",
        subtitle = "活跃连接与累计流量",
        defaultEnabled = false
    )
}

/**
 * 单个自由看板模块的配置项（顺序由所在列表下标决定）。
 */
data class DashboardModuleConfig(
    val type: DashboardModuleType,
    val enabled: Boolean = type.defaultEnabled
)

/**
 * 使用 SharedPreferences 持久化电视端自由看板的勾选与排序状态。
 */
private object DashboardLayoutStorage {
    private const val PREFS_NAME = "tvproxy_dashboard_layout"
    private const val KEY_MODULES = "modules_v1"

    fun defaultConfigs(): List<DashboardModuleConfig> =
        DashboardModuleType.entries.map { DashboardModuleConfig(type = it, enabled = it.defaultEnabled) }

    fun load(context: Context): List<DashboardModuleConfig> {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_MODULES, null).orEmpty()
        if (raw.isBlank()) return defaultConfigs()

        val byId = DashboardModuleType.entries.associateBy { it.id }
        val seen = mutableSetOf<DashboardModuleType>()
        val parsed = mutableListOf<DashboardModuleConfig>()

        raw.split(",").forEach { token ->
            val parts = token.split(":")
            val type = parts.getOrNull(0)?.let { byId[it] } ?: return@forEach
            if (seen.add(type)) {
                val enabled = parts.getOrNull(1)?.let { it == "1" } ?: type.defaultEnabled
                parsed.add(DashboardModuleConfig(type = type, enabled = enabled))
            }
        }

        // 前向兼容：补齐未来新增但本地尚未记录的模块
        DashboardModuleType.entries.forEach { type ->
            if (seen.add(type)) {
                parsed.add(DashboardModuleConfig(type = type, enabled = type.defaultEnabled))
            }
        }

        return parsed
    }

    fun save(context: Context, configs: List<DashboardModuleConfig>) {
        val serialized = configs.joinToString(",") { config ->
            "${config.type.id}:${if (config.enabled) "1" else "0"}"
        }
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_MODULES, serialized)
            .apply()
    }
}

/**
 * TVProxy 纯深色防眩光单屏主界面：
 * 1. 顶部状态栏 [TopStatusBar]
 * 2. 可模块化自由看板 [ModularDashboardStrip]（支持遥控器勾选、排序、增减功能卡片）
 * 3. 左侧主控开关区 [MasterControlPanel] + 右侧代理节点网格 [ProxyNodeGrid]
 *
 * 遥控器焦点控制保证：
 * - 页面首次渲染时，焦点自动锁定在左侧主控开关（[masterSwitchFocusRequester]）。
 * - 无论自由看板开启 0~N 个卡片或调整任意顺序，上下左右焦点路径均动态重算且闭合，杜绝焦点丢失。
 * - 二维码弹窗关闭后恢复焦点至主控开关；看板配置弹窗关闭后恢复焦点至「配置看板」卡片。
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun TVProxyHomeScreen(
    uiState: TVProxyUiState,
    onToggleVpn: () -> Unit,
    onSelectNode: (ProxyNode) -> Unit,
    onTestAllDelays: () -> Unit,
    onOpenQrDialog: () -> Unit,
    onDismissQrDialog: () -> Unit,
    onCycleOutboundMode: () -> Unit = {},
    onSelectProfile: (String) -> Unit = {}
) {
    val context = LocalContext.current
    var moduleConfigs by remember { mutableStateOf(DashboardLayoutStorage.load(context)) }
    var isDashboardConfigVisible by remember { mutableStateOf(false) }
    var isProfileDialogVisible by remember { mutableStateOf(false) }

    val masterSwitchFocusRequester = remember { FocusRequester() }
    val testDelayFocusRequester = remember { FocusRequester() }
    val qrConfigFocusRequester = remember { FocusRequester() }
    val firstNodeFocusRequester = remember { FocusRequester() }
    val themeToggleFocusRequester = remember { FocusRequester() }
    val dashboardConfigFocusRequester = remember { FocusRequester() }
    val moduleFocusRequesters = remember {
        DashboardModuleType.entries.associateWith { FocusRequester() }
    }

    val enabledModules = remember(moduleConfigs) {
        moduleConfigs.filter { it.enabled }
    }
    // 自由看板横向焦点序列：已启用模块卡片 + 常驻「深浅主题切换」 + 常驻「配置看板」入口
    val dashboardRowRequesters = remember(enabledModules) {
        enabledModules.map { moduleFocusRequesters.getValue(it.type) } +
            themeToggleFocusRequester +
            dashboardConfigFocusRequester
    }

    // 主控面板按上键 -> 看板最左侧卡片（全部隐藏时直达「配置看板」）
    val masterTopFocusTarget = dashboardRowRequesters.first()
    // 节点网格第一行按上键 -> 看板右侧对应卡片（优先第 2 张卡片，不足 2 张时落至末尾「配置看板」）
    val gridTopFocusTarget = if (enabledModules.size >= 2) {
        dashboardRowRequesters[1]
    } else {
        dashboardRowRequesters.last()
    }

    fun updateModuleConfigs(updated: List<DashboardModuleConfig>) {
        moduleConfigs = updated
        DashboardLayoutStorage.save(context, updated)
    }

    // 1. 初始化焦点：页面打开时默认锁定在左侧主控开关
    LaunchedEffect(Unit) {
        runCatching { masterSwitchFocusRequester.requestFocus() }
    }

    // 2. 二维码弹窗关闭后恢复焦点至主控开关
    var wasQrDialogOpen by remember { mutableStateOf(false) }
    LaunchedEffect(uiState.isQrDialogVisible) {
        if (uiState.isQrDialogVisible) {
            wasQrDialogOpen = true
            isDashboardConfigVisible = false
            isProfileDialogVisible = false
        } else if (wasQrDialogOpen) {
            wasQrDialogOpen = false
            delay(50)
            runCatching { masterSwitchFocusRequester.requestFocus() }
        }
    }

    // 4. 订阅切换弹窗关闭后恢复焦点至主控开关
    var wasProfileDialogOpen by remember { mutableStateOf(false) }
    LaunchedEffect(isProfileDialogVisible) {
        if (isProfileDialogVisible) {
            wasProfileDialogOpen = true
        } else if (wasProfileDialogOpen) {
            wasProfileDialogOpen = false
            if (!uiState.isQrDialogVisible) {
                delay(50)
                runCatching { masterSwitchFocusRequester.requestFocus() }
            }
        }
    }

    // 3. 自由看板配置弹窗关闭后恢复焦点至常驻的「配置看板」入口，避免增减/排序后丢焦
    var wasConfigDialogOpen by remember { mutableStateOf(false) }
    LaunchedEffect(isDashboardConfigVisible) {
        if (isDashboardConfigVisible) {
            wasConfigDialogOpen = true
        } else if (wasConfigDialogOpen) {
            wasConfigDialogOpen = false
            delay(50)
            runCatching { dashboardConfigFocusRequester.requestFocus() }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(TVProxyColors.Background)
            .padding(horizontal = 36.dp, vertical = 20.dp)
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            // 区域一：顶部状态栏（纯信息展示，不干扰遥控器焦点）
            TopStatusBar(uiState = uiState)

            Spacer(modifier = Modifier.height(12.dp))

            // 区域二：可模块化自由看板（动态渲染勾选与排序后的卡片 + 常驻主题切换与配置入口）
            ModularDashboardStrip(
                uiState = uiState,
                enabledModules = enabledModules,
                totalModuleCount = moduleConfigs.size,
                rowRequesters = dashboardRowRequesters,
                masterSwitchFocusRequester = masterSwitchFocusRequester,
                firstNodeFocusRequester = if (uiState.nodes.isNotEmpty()) firstNodeFocusRequester else null,
                onOpenQrDialog = onOpenQrDialog,
                onTestAllDelays = onTestAllDelays,
                onCycleOutboundMode = onCycleOutboundMode,
                onOpenProfileSwitcher = {
                    if (uiState.profiles.isEmpty()) onOpenQrDialog() else isProfileDialogVisible = true
                },
                onToggleTheme = { TVProxyColors.toggleMode(context) },
                onOpenDashboardConfig = { isDashboardConfigVisible = true }
            )

            Spacer(modifier = Modifier.height(14.dp))

            // 区域三：左侧主控开关区 + 右侧代理节点网格
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                horizontalArrangement = Arrangement.spacedBy(20.dp)
            ) {
                MasterControlPanel(
                    uiState = uiState,
                    masterSwitchFocusRequester = masterSwitchFocusRequester,
                    testDelayFocusRequester = testDelayFocusRequester,
                    qrConfigFocusRequester = qrConfigFocusRequester,
                    firstNodeFocusRequester = if (uiState.nodes.isNotEmpty()) firstNodeFocusRequester else null,
                    topFocusRequester = masterTopFocusTarget,
                    onToggleVpn = onToggleVpn,
                    onTestAllDelays = onTestAllDelays,
                    onOpenQrDialog = onOpenQrDialog,
                    modifier = Modifier.width(326.dp)
                )

                ProxyNodeGrid(
                    vpnState = uiState.vpnState,
                    groupName = uiState.activeGroupName,
                    nodes = uiState.nodes,
                    firstNodeFocusRequester = firstNodeFocusRequester,
                    masterSwitchFocusRequester = masterSwitchFocusRequester,
                    topFocusRequester = gridTopFocusTarget,
                    activeProfileName = uiState.activeProfileName,
                    onSelectNode = onSelectNode,
                    modifier = Modifier.weight(1f)
                )
            }
        }

        if (uiState.isQrDialogVisible) {
            QrConfigDialog(
                lanServerUrl = uiState.lanServerUrl,
                splitTunnelConfig = uiState.splitTunnelConfig,
                installedAppCount = uiState.installedApps.size,
                activeProfileName = uiState.activeProfileName,
                syncedNodeCount = uiState.nodes.size,
                onDismiss = onDismissQrDialog
            )
        }

        if (isProfileDialogVisible) {
            ProfileSwitchDialog(
                profiles = uiState.profiles,
                activeProfileId = uiState.activeProfileId,
                onSelectProfile = { profileId ->
                    onSelectProfile(profileId)
                    isProfileDialogVisible = false
                },
                onOpenQrImport = {
                    isProfileDialogVisible = false
                    onOpenQrDialog()
                },
                onDismiss = { isProfileDialogVisible = false }
            )
        }

        if (isDashboardConfigVisible) {
            DashboardModuleConfigDialog(
                moduleConfigs = moduleConfigs,
                onToggleModule = { targetType ->
                    val updated = moduleConfigs.map { config ->
                        if (config.type == targetType) config.copy(enabled = !config.enabled) else config
                    }
                    updateModuleConfigs(updated)
                },
                onMoveUp = { index ->
                    if (index in 1 until moduleConfigs.size) {
                        val updated = moduleConfigs.toMutableList()
                        val moved = updated.removeAt(index)
                        updated.add(index - 1, moved)
                        updateModuleConfigs(updated)
                    }
                },
                onMoveDown = { index ->
                    if (index in 0 until moduleConfigs.lastIndex) {
                        val updated = moduleConfigs.toMutableList()
                        val moved = updated.removeAt(index)
                        updated.add(index + 1, moved)
                        updateModuleConfigs(updated)
                    }
                },
                onResetDefault = {
                    updateModuleConfigs(DashboardLayoutStorage.defaultConfigs())
                },
                onDismiss = { isDashboardConfigVisible = false }
            )
        }
    }
}

/**
 * 自由看板横向卡片条：
 * - 严格按用户排序展示已勾选的功能卡片（运行模式 / 实时网速 / 节点延迟 / 连接与流量）。
 * - 末尾常驻「配置看板」入口卡片，确保即使用户隐藏全部模块时焦点树仍完整闭合。
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun ModularDashboardStrip(
    uiState: TVProxyUiState,
    enabledModules: List<DashboardModuleConfig>,
    totalModuleCount: Int,
    rowRequesters: List<FocusRequester>,
    masterSwitchFocusRequester: FocusRequester,
    firstNodeFocusRequester: FocusRequester?,
    onOpenQrDialog: () -> Unit,
    onTestAllDelays: () -> Unit,
    onCycleOutboundMode: () -> Unit,
    onOpenProfileSwitcher: () -> Unit,
    onToggleTheme: () -> Unit,
    onOpenDashboardConfig: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(88.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (enabledModules.isEmpty()) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(16.dp))
                    .background(TVProxyColors.Surface)
                    .border(1.5.dp, TVProxyColors.UnfocusedBorder, RoundedCornerShape(16.dp))
                    .padding(horizontal = 20.dp),
                contentAlignment = Alignment.CenterStart
            ) {
                Text(
                    text = "已隐藏全部自由看板卡片 · 选中右侧「配置看板」可随时勾选添加与排序",
                    color = TVProxyColors.TextSecondary,
                    fontSize = 14.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        } else {
            enabledModules.forEachIndexed { index, config ->
                val requester = rowRequesters[index]
                val leftTarget = if (index > 0) rowRequesters[index - 1] else FocusRequester.Cancel
                val rightTarget = rowRequesters[index + 1]
                val downTarget = if (index == 0) {
                    masterSwitchFocusRequester
                } else {
                    firstNodeFocusRequester ?: masterSwitchFocusRequester
                }

                DashboardModuleCard(
                    type = config.type,
                    uiState = uiState,
                    onClick = {
                        when (config.type) {
                            DashboardModuleType.OPERATION_MODE -> onCycleOutboundMode()
                            DashboardModuleType.ACTIVE_PROFILE -> onOpenProfileSwitcher()
                            DashboardModuleType.NODE_DELAY -> {
                                if (uiState.vpnState == VpnState.RUNNING && !uiState.isTestingAllDelays) {
                                    onTestAllDelays()
                                }
                            }
                            DashboardModuleType.REALTIME_SPEED,
                            DashboardModuleType.CONNECTION_STATS -> Unit
                        }
                    },
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .focusRequester(requester)
                        .focusProperties {
                            up = FocusRequester.Cancel
                            left = leftTarget
                            right = rightTarget
                            down = downTarget
                        }
                )
            }
        }

        // 常驻「暖白明亮 / 护眼深灰」一键主题切换卡片
        val themeIndex = rowRequesters.lastIndex - 1
        val themeRequester = rowRequesters[themeIndex]
        val themeLeftTarget = if (themeIndex > 0) rowRequesters[themeIndex - 1] else FocusRequester.Cancel
        val themeRightTarget = rowRequesters[rowRequesters.lastIndex]
        val themeDownTarget = if (enabledModules.isEmpty()) {
            masterSwitchFocusRequester
        } else {
            firstNodeFocusRequester ?: masterSwitchFocusRequester
        }

        FocusableTvCard(
            onClick = onToggleTheme,
            cornerRadius = 16.dp,
            focusedBorderColor = TVProxyColors.FocusBorder,
            focusedBorderWidth = TVProxyFocusTokens.FocusBorderWidth,
            modifier = Modifier
                .width(106.dp)
                .fillMaxHeight()
                .focusRequester(themeRequester)
                .focusProperties {
                    up = FocusRequester.Cancel
                    left = themeLeftTarget
                    right = themeRightTarget
                    down = themeDownTarget
                }
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 12.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.SpaceBetween,
                horizontalAlignment = Alignment.Start
            ) {
                Icon(
                    imageVector = if (TVProxyColors.isDark) Icons.Rounded.LightMode else Icons.Rounded.DarkMode,
                    contentDescription = "切换主题",
                    tint = TVProxyColors.StatusAmber,
                    modifier = Modifier.size(20.dp)
                )
                Column {
                    Text(
                        text = TVProxyColors.mode.label,
                        color = TVProxyColors.TextPrimary,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1
                    )
                    Text(
                        text = "OK 切主题",
                        color = TVProxyColors.TextSecondary,
                        fontSize = 11.sp,
                        maxLines = 1
                    )
                }
            }
        }

        // 常驻「配置看板」触发卡片
        val configIndex = rowRequesters.lastIndex
        val configRequester = rowRequesters[configIndex]
        val configLeftTarget = rowRequesters[themeIndex]
        val configDownTarget = firstNodeFocusRequester ?: masterSwitchFocusRequester

        FocusableTvCard(
            onClick = onOpenDashboardConfig,
            cornerRadius = 16.dp,
            focusedBorderColor = TVProxyColors.FocusBorderWhite,
            focusedBorderWidth = TVProxyFocusTokens.FocusBorderWidth,
            modifier = Modifier
                .width(128.dp)
                .fillMaxHeight()
                .focusRequester(configRequester)
                .focusProperties {
                    up = FocusRequester.Cancel
                    left = configLeftTarget
                    right = FocusRequester.Cancel
                    down = configDownTarget
                }
        ) { isFocused ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 12.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.SpaceBetween,
                horizontalAlignment = Alignment.Start
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Widgets,
                        contentDescription = "配置看板",
                        tint = if (isFocused) TVProxyColors.FocusBorderWhite else TVProxyColors.AccentCyan,
                        modifier = Modifier.size(19.dp)
                    )
                    Text(
                        text = "配置看板",
                        color = TVProxyColors.TextPrimary,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1
                    )
                }

                Column {
                    Text(
                        text = "${enabledModules.size} / $totalModuleCount 已启用",
                        color = if (isFocused) TVProxyColors.AccentCyan else TVProxyColors.TextSecondary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1
                    )
                    Text(
                        text = "OK 增减排序",
                        color = TVProxyColors.TextSecondary,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

/**
 * 自由看板单张功能卡片渲染。
 */
@Composable
private fun DashboardModuleCard(
    type: DashboardModuleType,
    uiState: TVProxyUiState,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val isRunning = uiState.vpnState == VpnState.RUNNING
    val selectedNode = uiState.nodes.firstOrNull {
        it.isSelected || it.name == uiState.selectedNodeName
    }

    val icon: ImageVector
    val iconTint: Color
    val badgeText: String
    val badgeColor: Color
    val primaryValue: String
    val primaryColor: Color
    val secondaryValue: String

    when (type) {
        DashboardModuleType.OPERATION_MODE -> {
            icon = Icons.Rounded.Tune
            iconTint = TVProxyColors.AccentCyan
            badgeText = "OK 切换"
            badgeColor = when (uiState.outboundMode) {
                OutboundMode.RULE -> TVProxyColors.StatusGreen
                OutboundMode.GLOBAL -> TVProxyColors.AccentCyan
                OutboundMode.DIRECT -> TVProxyColors.StatusAmber
            }
            primaryValue = uiState.outboundMode.label
            primaryColor = TVProxyColors.TextPrimary
            secondaryValue = uiState.outboundMode.summary
        }

        DashboardModuleType.REALTIME_SPEED -> {
            icon = Icons.Rounded.SwapVert
            iconTint = TVProxyColors.StatusGreen
            badgeText = if (isRunning) "实时" else "待机"
            badgeColor = if (isRunning) TVProxyColors.StatusGreen else TVProxyColors.TextSecondary
            primaryValue = "↓ ${formatBytes(uiState.traffic.downloadBytesPerSec)}/s"
            primaryColor = if (isRunning) TVProxyColors.StatusGreen else TVProxyColors.TextPrimary
            secondaryValue = "↑ ${formatBytes(uiState.traffic.uploadBytesPerSec)}/s"
        }

        DashboardModuleType.NODE_DELAY -> {
            val delayMs = selectedNode?.delayMs
            val isTesting = uiState.isTestingAllDelays || (selectedNode?.isTesting == true)
            icon = Icons.Rounded.Speed
            iconTint = TVProxyColors.AccentCyan
            badgeText = if (isTesting) "测速中" else "OK 测速"
            badgeColor = if (isTesting) TVProxyColors.AccentCyan else TVProxyColors.TextSecondary
            primaryValue = when {
                isTesting -> "测速中..."
                delayMs == null -> "-- ms"
                else -> "$delayMs ms"
            }
            primaryColor = when {
                isTesting -> TVProxyColors.AccentCyan
                delayMs == null -> TVProxyColors.TextSecondary
                delayMs < 150 -> TVProxyColors.StatusGreen
                delayMs < 350 -> TVProxyColors.StatusAmber
                else -> TVProxyColors.StatusRed
            }
            secondaryValue = "节点：${uiState.selectedNodeName}"
        }

        DashboardModuleType.ACTIVE_PROFILE -> {
            val activeProfile = uiState.profiles.firstOrNull { it.id == uiState.activeProfileId }
            icon = Icons.Rounded.Cloud
            iconTint = TVProxyColors.AccentCyan
            badgeText = "${uiState.profiles.size} 订阅"
            badgeColor = TVProxyColors.AccentCyan
            primaryValue = uiState.activeProfileName
            primaryColor = TVProxyColors.TextPrimary
            secondaryValue = if (activeProfile != null && activeProfile.totalBytes > 0) {
                "${formatBytes(activeProfile.usedBytes)} / ${formatBytes(activeProfile.totalBytes)} · OK 切换"
            } else {
                "共 ${activeProfile?.nodeCount ?: uiState.nodes.size} 节点 · OK 切换"
            }
        }

        DashboardModuleType.CONNECTION_STATS -> {
            icon = Icons.Rounded.DataUsage
            iconTint = TVProxyColors.StatusAmber
            badgeText = if (isRunning) "在线" else "离线"
            badgeColor = if (isRunning) TVProxyColors.StatusAmber else TVProxyColors.TextSecondary
            primaryValue = "${uiState.connections.activeConnections} 活跃连接"
            primaryColor = TVProxyColors.TextPrimary
            secondaryValue = "累计 ${
                formatBytes(uiState.connections.downloadTotalBytes + uiState.connections.uploadTotalBytes)
            }"
        }
    }

    FocusableTvCard(
        onClick = onClick,
        cornerRadius = 16.dp,
        focusedBorderColor = TVProxyColors.FocusBorder,
        focusedBorderWidth = TVProxyFocusTokens.FocusBorderWidth,
        modifier = modifier
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 16.dp, vertical = 11.dp),
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    modifier = Modifier.weight(1f, fill = false),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp)
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = type.title,
                        tint = iconTint,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = type.title,
                        color = TVProxyColors.TextSecondary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Spacer(modifier = Modifier.width(6.dp))

                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(badgeColor.copy(alpha = 0.16f))
                        .padding(horizontal = 7.dp, vertical = 2.dp)
                ) {
                    Text(
                        text = badgeText,
                        color = badgeColor,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1
                    )
                }
            }

            Column {
                Text(
                    text = primaryValue,
                    color = primaryColor,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = secondaryValue,
                    color = TVProxyColors.TextSecondary,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

private enum class ConfigFocusColumn {
    TOGGLE,
    MOVE_UP,
    MOVE_DOWN
}

private data class PendingConfigFocus(
    val column: ConfigFocusColumn,
    val rowIndex: Int,
    val token: Int
)

/**
 * 电视端遥控器自由看板配置弹窗：
 * - 完整二维焦点矩阵（勾选列 / 前移列 / 后移列 / 底部恢复默认与完成按钮），四向边界严格锁定。
 * - 点击「前移」或「后移」后焦点自动跟随被移动的模块行，连续按 OK 即可快速调整顺序，不丢焦、不跳焦。
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun DashboardModuleConfigDialog(
    moduleConfigs: List<DashboardModuleConfig>,
    onToggleModule: (DashboardModuleType) -> Unit,
    onMoveUp: (Int) -> Unit,
    onMoveDown: (Int) -> Unit,
    onResetDefault: () -> Unit,
    onDismiss: () -> Unit
) {
    val rowCount = moduleConfigs.size
    val toggleRequesters = remember(rowCount) { List(rowCount) { FocusRequester() } }
    val upRequesters = remember(rowCount) { List(rowCount) { FocusRequester() } }
    val downRequesters = remember(rowCount) { List(rowCount) { FocusRequester() } }
    val resetFocusRequester = remember { FocusRequester() }
    val doneFocusRequester = remember { FocusRequester() }

    var pendingFocus by remember { mutableStateOf<PendingConfigFocus?>(null) }
    var focusToken by remember { mutableIntStateOf(0) }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        LaunchedEffect(Unit) {
            if (toggleRequesters.isNotEmpty()) {
                runCatching { toggleRequesters.first().requestFocus() }
            }
        }

        LaunchedEffect(pendingFocus) {
            val target = pendingFocus ?: return@LaunchedEffect
            val requester = when (target.column) {
                ConfigFocusColumn.TOGGLE -> toggleRequesters.getOrNull(target.rowIndex)
                ConfigFocusColumn.MOVE_UP -> upRequesters.getOrNull(target.rowIndex)
                ConfigFocusColumn.MOVE_DOWN -> downRequesters.getOrNull(target.rowIndex)
            }
            if (requester != null) {
                runCatching { requester.requestFocus() }
            }
        }

        val enabledOrderPreview = moduleConfigs.filter { it.enabled }

        Column(
            modifier = Modifier
                .width(740.dp)
                .clip(RoundedCornerShape(22.dp))
                .background(TVProxyColors.SurfaceElevated)
                .border(2.dp, TVProxyColors.FocusBorder, RoundedCornerShape(22.dp))
                .padding(24.dp)
        ) {
            // 顶部标题与当前顺序实时预览
            Column(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = "自由看板模块配置",
                    color = TVProxyColors.TextPrimary,
                    fontSize = 21.sp,
                    fontWeight = FontWeight.Bold
                )
                Spacer(modifier = Modifier.height(3.dp))
                Text(
                    text = "方向键选择 · OK 勾选增减卡片或前移/后移排序 · 返回键保存退出",
                    color = TVProxyColors.TextSecondary,
                    fontSize = 12.sp
                )
                Spacer(modifier = Modifier.height(10.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(TVProxyColors.Background)
                        .border(1.dp, TVProxyColors.UnfocusedBorder, RoundedCornerShape(10.dp))
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Text(
                        text = if (enabledOrderPreview.isEmpty()) {
                            "当前展示顺序：已全部隐藏（仅保留右侧配置入口）"
                        } else {
                            "当前展示顺序：" + enabledOrderPreview.joinToString("  →  ") { it.type.title }
                        },
                        color = TVProxyColors.AccentCyan,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            Spacer(modifier = Modifier.height(14.dp))

            // 模块配置列表（每行固定：勾选开关 + 前移 + 后移）
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                moduleConfigs.forEachIndexed { rowIndex, config ->
                    val canMoveUp = rowIndex > 0
                    val canMoveDown = rowIndex < rowCount - 1

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(52.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        // Col 0: 模块启用/隐藏切换卡片
                        FocusableTvCard(
                            onClick = { onToggleModule(config.type) },
                            isActive = config.enabled,
                            cornerRadius = 14.dp,
                            focusedBorderWidth = TVProxyFocusTokens.CompactFocusBorderWidth,
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .focusRequester(toggleRequesters[rowIndex])
                                .focusProperties {
                                    left = FocusRequester.Cancel
                                    right = upRequesters[rowIndex]
                                    up = if (rowIndex > 0) toggleRequesters[rowIndex - 1] else FocusRequester.Cancel
                                    down = if (rowIndex < rowCount - 1) {
                                        toggleRequesters[rowIndex + 1]
                                    } else {
                                        resetFocusRequester
                                    }
                                }
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(horizontal = 16.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                                ) {
                                    Icon(
                                        imageVector = if (config.enabled) {
                                            Icons.Rounded.CheckCircle
                                        } else {
                                            Icons.Rounded.RadioButtonUnchecked
                                        },
                                        contentDescription = if (config.enabled) "已启用" else "未启用",
                                        tint = if (config.enabled) {
                                            TVProxyColors.StatusGreen
                                        } else {
                                            TVProxyColors.TextSecondary
                                        },
                                        modifier = Modifier.size(22.dp)
                                    )
                                    Box(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(6.dp))
                                            .background(TVProxyColors.Background)
                                            .padding(horizontal = 8.dp, vertical = 3.dp)
                                    ) {
                                        Text(
                                            text = "#${rowIndex + 1}",
                                            color = TVProxyColors.AccentCyan,
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.Bold
                                        )
                                    }
                                    Column {
                                        Text(
                                            text = config.type.title,
                                            color = TVProxyColors.TextPrimary,
                                            fontSize = 16.sp,
                                            fontWeight = FontWeight.Bold
                                        )
                                        Text(
                                            text = config.type.subtitle,
                                            color = TVProxyColors.TextSecondary,
                                            fontSize = 12.sp,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }

                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(
                                            if (config.enabled) {
                                                TVProxyColors.StatusGreen.copy(alpha = 0.16f)
                                            } else {
                                                TVProxyColors.PillBackground
                                            }
                                        )
                                        .padding(horizontal = 10.dp, vertical = 4.dp)
                                ) {
                                    Text(
                                        text = if (config.enabled) "已显示" else "已隐藏",
                                        color = if (config.enabled) {
                                            TVProxyColors.StatusGreen
                                        } else {
                                            TVProxyColors.TextSecondary
                                        },
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                }
                            }
                        }

                        // Col 1: 前移按钮（始终保持可聚焦，到顶时安全空操作，杜绝移动时焦点丢失）
                        FocusableTvCard(
                            onClick = {
                                if (canMoveUp) {
                                    onMoveUp(rowIndex)
                                    focusToken += 1
                                    pendingFocus = PendingConfigFocus(
                                        column = ConfigFocusColumn.MOVE_UP,
                                        rowIndex = rowIndex - 1,
                                        token = focusToken
                                    )
                                }
                            },
                            cornerRadius = 14.dp,
                            focusedBorderWidth = TVProxyFocusTokens.CompactFocusBorderWidth,
                            modifier = Modifier
                                .width(88.dp)
                                .fillMaxHeight()
                                .focusRequester(upRequesters[rowIndex])
                                .focusProperties {
                                    left = toggleRequesters[rowIndex]
                                    right = downRequesters[rowIndex]
                                    up = if (rowIndex > 0) upRequesters[rowIndex - 1] else FocusRequester.Cancel
                                    down = if (rowIndex < rowCount - 1) {
                                        upRequesters[rowIndex + 1]
                                    } else {
                                        doneFocusRequester
                                    }
                                }
                        ) {
                            Row(
                                modifier = Modifier.fillMaxSize(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.Center
                            ) {
                                val tint = if (canMoveUp) {
                                    TVProxyColors.TextPrimary
                                } else {
                                    TVProxyColors.TextSecondary.copy(alpha = 0.4f)
                                }
                                Icon(
                                    imageVector = Icons.Rounded.KeyboardArrowUp,
                                    contentDescription = "前移",
                                    tint = tint,
                                    modifier = Modifier.size(20.dp)
                                )
                                Spacer(modifier = Modifier.width(2.dp))
                                Text(
                                    text = "前移",
                                    color = tint,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }

                        // Col 2: 后移按钮（始终保持可聚焦，到底时安全空操作，杜绝移动时焦点丢失）
                        FocusableTvCard(
                            onClick = {
                                if (canMoveDown) {
                                    onMoveDown(rowIndex)
                                    focusToken += 1
                                    pendingFocus = PendingConfigFocus(
                                        column = ConfigFocusColumn.MOVE_DOWN,
                                        rowIndex = rowIndex + 1,
                                        token = focusToken
                                    )
                                }
                            },
                            cornerRadius = 14.dp,
                            focusedBorderWidth = TVProxyFocusTokens.CompactFocusBorderWidth,
                            modifier = Modifier
                                .width(88.dp)
                                .fillMaxHeight()
                                .focusRequester(downRequesters[rowIndex])
                                .focusProperties {
                                    left = upRequesters[rowIndex]
                                    right = FocusRequester.Cancel
                                    up = if (rowIndex > 0) downRequesters[rowIndex - 1] else FocusRequester.Cancel
                                    down = if (rowIndex < rowCount - 1) {
                                        downRequesters[rowIndex + 1]
                                    } else {
                                        doneFocusRequester
                                    }
                                }
                        ) {
                            Row(
                                modifier = Modifier.fillMaxSize(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.Center
                            ) {
                                val tint = if (canMoveDown) {
                                    TVProxyColors.TextPrimary
                                } else {
                                    TVProxyColors.TextSecondary.copy(alpha = 0.4f)
                                }
                                Icon(
                                    imageVector = Icons.Rounded.KeyboardArrowDown,
                                    contentDescription = "后移",
                                    tint = tint,
                                    modifier = Modifier.size(20.dp)
                                )
                                Spacer(modifier = Modifier.width(2.dp))
                                Text(
                                    text = "后移",
                                    color = tint,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            // 底部操作栏：恢复默认 + 完成返回
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                FocusableTvCard(
                    onClick = onResetDefault,
                    cornerRadius = 12.dp,
                    focusedBorderWidth = TVProxyFocusTokens.CompactFocusBorderWidth,
                    modifier = Modifier
                        .width(196.dp)
                        .fillMaxHeight()
                        .focusRequester(resetFocusRequester)
                        .focusProperties {
                            left = FocusRequester.Cancel
                            right = doneFocusRequester
                            up = toggleRequesters.lastOrNull() ?: FocusRequester.Cancel
                            down = FocusRequester.Cancel
                        }
                ) {
                    Row(
                        modifier = Modifier.fillMaxSize(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Refresh,
                            contentDescription = "恢复默认",
                            tint = TVProxyColors.AccentCyan,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "恢复默认看板",
                            color = TVProxyColors.TextPrimary,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }

                FocusableTvCard(
                    onClick = onDismiss,
                    cornerRadius = 12.dp,
                    focusedBorderColor = TVProxyColors.FocusBorderWhite,
                    focusedBorderWidth = TVProxyFocusTokens.FocusBorderWidth,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .focusRequester(doneFocusRequester)
                        .focusProperties {
                            left = resetFocusRequester
                            right = FocusRequester.Cancel
                            up = downRequesters.lastOrNull() ?: FocusRequester.Cancel
                            down = FocusRequester.Cancel
                        }
                ) {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "完成并返回主界面",
                            color = TVProxyColors.TextPrimary,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }
    }
}

/**
 * 电视端遥控器多订阅快速切换弹窗（对标 FlClash 配置页卡片）：
 * 支持方向键上下选择订阅档案并按 OK 立即切换，底部提供扫码导入新订阅入口。
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun ProfileSwitchDialog(
    profiles: List<SubscriptionProfile>,
    activeProfileId: String?,
    onSelectProfile: (String) -> Unit,
    onOpenQrImport: () -> Unit,
    onDismiss: () -> Unit
) {
    val visibleProfiles = remember(profiles) { profiles.take(6) }
    val itemRequesters = remember(visibleProfiles.size) { List(visibleProfiles.size) { FocusRequester() } }
    val importFocusRequester = remember { FocusRequester() }
    val closeFocusRequester = remember { FocusRequester() }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        LaunchedEffect(Unit) {
            val target = itemRequesters.firstOrNull() ?: importFocusRequester
            runCatching { target.requestFocus() }
        }

        Column(
            modifier = Modifier
                .width(680.dp)
                .clip(RoundedCornerShape(22.dp))
                .background(TVProxyColors.SurfaceElevated)
                .border(2.dp, TVProxyColors.FocusBorder, RoundedCornerShape(22.dp))
                .padding(24.dp)
        ) {
            Text(
                text = "切换订阅配置",
                color = TVProxyColors.TextPrimary,
                fontSize = 21.sp,
                fontWeight = FontWeight.Bold
            )
            Spacer(modifier = Modifier.height(3.dp))
            Text(
                text = "方向键选择已同步的订阅，按 OK 立即切换并热重载代理",
                color = TVProxyColors.TextSecondary,
                fontSize = 13.sp
            )

            Spacer(modifier = Modifier.height(14.dp))

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                visibleProfiles.forEachIndexed { idx, profile ->
                    val isActive = profile.id == activeProfileId
                    val metaText = if (profile.totalBytes > 0) {
                        "${formatBytes(profile.usedBytes)} / ${formatBytes(profile.totalBytes)} · ${profile.nodeCount} 节点"
                    } else {
                        "共 ${profile.nodeCount} 个节点"
                    }

                    FocusableTvCard(
                        onClick = { onSelectProfile(profile.id) },
                        isActive = isActive,
                        cornerRadius = 14.dp,
                        focusedBorderWidth = TVProxyFocusTokens.CompactFocusBorderWidth,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(58.dp)
                            .focusRequester(itemRequesters[idx])
                            .focusProperties {
                                left = FocusRequester.Cancel
                                right = FocusRequester.Cancel
                                up = if (idx > 0) itemRequesters[idx - 1] else FocusRequester.Cancel
                                down = if (idx < visibleProfiles.lastIndex) {
                                    itemRequesters[idx + 1]
                                } else {
                                    importFocusRequester
                                }
                            }
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(horizontal = 16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Cloud,
                                    contentDescription = profile.name,
                                    tint = if (isActive) TVProxyColors.StatusGreen else TVProxyColors.AccentCyan,
                                    modifier = Modifier.size(22.dp)
                                )
                                Column {
                                    Text(
                                        text = profile.name,
                                        color = TVProxyColors.TextPrimary,
                                        fontSize = 15.sp,
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = metaText,
                                        color = TVProxyColors.TextSecondary,
                                        fontSize = 12.sp,
                                        maxLines = 1
                                    )
                                }
                            }

                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(
                                        if (isActive) TVProxyColors.StatusGreen.copy(alpha = 0.16f)
                                        else TVProxyColors.PillBackground
                                    )
                                    .padding(horizontal = 10.dp, vertical = 4.dp)
                            ) {
                                Text(
                                    text = if (isActive) "当前生效" else "按 OK 切换",
                                    color = if (isActive) TVProxyColors.StatusGreen else TVProxyColors.TextSecondary,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(14.dp))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                FocusableTvCard(
                    onClick = onOpenQrImport,
                    cornerRadius = 12.dp,
                    focusedBorderWidth = TVProxyFocusTokens.CompactFocusBorderWidth,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .focusRequester(importFocusRequester)
                        .focusProperties {
                            left = FocusRequester.Cancel
                            right = closeFocusRequester
                            up = itemRequesters.lastOrNull() ?: FocusRequester.Cancel
                            down = FocusRequester.Cancel
                        }
                ) {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text(
                            text = "手机扫码导入 / 管理订阅",
                            color = TVProxyColors.TextPrimary,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }

                FocusableTvCard(
                    onClick = onDismiss,
                    cornerRadius = 12.dp,
                    focusedBorderColor = TVProxyColors.FocusBorderWhite,
                    focusedBorderWidth = TVProxyFocusTokens.FocusBorderWidth,
                    modifier = Modifier
                        .width(150.dp)
                        .fillMaxHeight()
                        .focusRequester(closeFocusRequester)
                        .focusProperties {
                            left = importFocusRequester
                            right = FocusRequester.Cancel
                            up = itemRequesters.lastOrNull() ?: FocusRequester.Cancel
                            down = FocusRequester.Cancel
                        }
                ) {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text(
                            text = "返回",
                            color = TVProxyColors.TextPrimary,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }
    }
}
