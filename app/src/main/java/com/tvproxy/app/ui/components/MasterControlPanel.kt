package com.tvproxy.app.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.QrCode2
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Icon
import androidx.tv.material3.Text
import com.tvproxy.app.model.TVProxyUiState
import com.tvproxy.app.model.VpnState
import com.tvproxy.app.ui.theme.TVProxyColors

/**
 * 单屏三区布局 — 区域 2：左侧主控开关卡片 + 辅助操作卡片。
 *
 * 焦点路径锁定规则：
 * - 主控开关：`left = Cancel`（左边界锁死）、`up = 顶部模块化看板（若存在）或 Cancel`、`down = 测速卡片`、`right = 右侧首节点（若存在）`。
 * - 辅助按钮：`left = Cancel`（左边界锁死）、`right = 右侧首节点`；最底部卡片 `down = Cancel`。
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun MasterControlPanel(
    uiState: TVProxyUiState,
    masterSwitchFocusRequester: FocusRequester,
    testDelayFocusRequester: FocusRequester,
    qrConfigFocusRequester: FocusRequester,
    firstNodeFocusRequester: FocusRequester?,
    onToggleVpn: () -> Unit,
    onTestAllDelays: () -> Unit,
    onOpenQrDialog: () -> Unit,
    modifier: Modifier = Modifier,
    topFocusRequester: FocusRequester? = null
) {
    val isRunning = uiState.vpnState == VpnState.RUNNING
    val isBusy = uiState.vpnState == VpnState.STARTING || uiState.vpnState == VpnState.STOPPING
    val rightTarget = firstNodeFocusRequester ?: FocusRequester.Cancel
    val upTarget = topFocusRequester ?: FocusRequester.Cancel

    Column(
        modifier = modifier.fillMaxHeight(),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // 1. 主控开关大卡片（初始化及弹窗关闭后焦点默认锁死在此处，始终保持可聚焦防止切换状态时丢焦）
        FocusableTvCard(
            onClick = { if (!isBusy) onToggleVpn() },
            enabled = true,
            isActive = isRunning,
            modifier = Modifier
                .fillMaxWidth()
                .weight(1.3f)
                .focusRequester(masterSwitchFocusRequester)
                .focusProperties {
                    left = FocusRequester.Cancel
                    up = upTarget
                    down = testDelayFocusRequester
                    right = rightTarget
                }
        ) { isFocused ->
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .fillMaxHeight()
                    .padding(18.dp),
                verticalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(46.dp)
                            .clip(CircleShape)
                            .background(
                                if (isRunning) TVProxyColors.StatusGreen.copy(alpha = 0.22f)
                                else TVProxyColors.AccentCyan.copy(alpha = 0.16f)
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.PowerSettingsNew,
                            contentDescription = "主控开关",
                            tint = if (isRunning) TVProxyColors.StatusGreen else TVProxyColors.AccentCyan,
                            modifier = Modifier.size(28.dp)
                        )
                    }

                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(
                                if (isFocused) TVProxyColors.PillBackgroundFocused
                                else TVProxyColors.PillBackground
                            )
                            .padding(horizontal = 12.dp, vertical = 5.dp)
                    ) {
                        Text(
                            text = if (isRunning) "按 OK 断开" else "按 OK 启动",
                            color = TVProxyColors.TextPrimary,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }

                Column {
                    Text(
                        text = when (uiState.vpnState) {
                            VpnState.RUNNING -> "代理已开启"
                            VpnState.STARTING -> "正在连接..."
                            VpnState.STOPPING -> "正在断开..."
                            VpnState.ERROR -> "启动异常"
                            VpnState.STOPPED -> "点击开启代理"
                        },
                        color = if (uiState.vpnState == VpnState.ERROR) {
                            TVProxyColors.StatusRed
                        } else {
                            TVProxyColors.TextPrimary
                        },
                        fontSize = 23.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    if (uiState.vpnState == VpnState.ERROR) {
                        Text(
                            text = uiState.statusMessage,
                            color = TVProxyColors.StatusRed,
                            fontSize = 12.sp,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis
                        )
                    } else {
                        Text(
                            text = "当前订阅：${uiState.activeProfileName} · ${uiState.selectedNodeName}",
                            color = TVProxyColors.TextSecondary,
                            fontSize = 13.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = "${uiState.outboundMode.label} · ${uiState.splitTunnelConfig.mode.label}",
                            color = TVProxyColors.AccentCyan,
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }

        // 2. 一键测速卡片（始终保持可聚焦，避免未连 VPN 时左侧上下焦点断链）
        FocusableTvCard(
            onClick = {
                if (isRunning && !uiState.isTestingAllDelays) {
                    onTestAllDelays()
                }
            },
            enabled = true,
            modifier = Modifier
                .fillMaxWidth()
                .height(68.dp)
                .focusRequester(testDelayFocusRequester)
                .focusProperties {
                    left = FocusRequester.Cancel
                    up = masterSwitchFocusRequester
                    down = qrConfigFocusRequester
                    right = rightTarget
                }
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .fillMaxHeight()
                    .padding(horizontal = 18.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Rounded.Speed,
                    contentDescription = "节点测速",
                    tint = TVProxyColors.AccentCyan,
                    modifier = Modifier.size(26.dp)
                )
                Spacer(modifier = Modifier.width(12.dp))
                Column {
                    val fastestNode = uiState.nodes
                        .filter { (it.delayMs ?: -1) > 0 }
                        .minByOrNull { it.delayMs ?: Int.MAX_VALUE }
                    Text(
                        text = if (uiState.isTestingAllDelays) "正在测速..." else "全部节点测速",
                        color = TVProxyColors.TextPrimary,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = when {
                            uiState.isTestingAllDelays -> "并发探测中，结果实时刷新"
                            !isRunning -> "请先开启代理后测速"
                            fastestNode != null -> "最快：${fastestNode.name} (${fastestNode.delayMs} ms)"
                            else -> "按 OK 并发测试全部节点延迟"
                        },
                        color = TVProxyColors.TextSecondary,
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }

        // 3. 手机扫码配置 & 应用分流入口卡片
        FocusableTvCard(
            onClick = onOpenQrDialog,
            modifier = Modifier
                .fillMaxWidth()
                .height(72.dp)
                .focusRequester(qrConfigFocusRequester)
                .focusProperties {
                    left = FocusRequester.Cancel
                    up = testDelayFocusRequester
                    down = FocusRequester.Cancel
                    right = rightTarget
                }
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .fillMaxHeight()
                    .padding(horizontal = 18.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Rounded.QrCode2,
                    contentDescription = "扫码配置",
                    tint = TVProxyColors.StatusAmber,
                    modifier = Modifier.size(28.dp)
                )
                Spacer(modifier = Modifier.width(12.dp))
                Column {
                    Text(
                        text = "手机扫码导入订阅 / 分流",
                        color = TVProxyColors.TextPrimary,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "URL/二维码导入 · ${uiState.installedApps.size} 个应用",
                        color = TVProxyColors.TextSecondary,
                        fontSize = 12.sp
                    )
                }
            }
        }
    }
}
