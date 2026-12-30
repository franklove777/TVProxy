package com.tvproxy.app.ui.screen

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.unit.dp
import com.tvproxy.app.model.ProxyNode
import com.tvproxy.app.model.TVProxyUiState
import com.tvproxy.app.ui.components.MasterControlPanel
import com.tvproxy.app.ui.components.ProxyNodeGrid
import com.tvproxy.app.ui.components.QrConfigDialog
import com.tvproxy.app.ui.components.TopStatusBar
import com.tvproxy.app.ui.theme.TVProxyColors
import kotlinx.coroutines.delay

/**
 * TVProxy 单屏三区主界面：
 * 1. 顶部状态栏 [TopStatusBar]
 * 2. 左侧主控开关与快捷操作区 [MasterControlPanel]
 * 3. 右侧代理节点网格 [ProxyNodeGrid]
 *
 * 焦点控制保证：
 * - 页面首次渲染时，焦点自动锁死在左侧主控开关（[masterSwitchFocusRequester]）。
 * - 二维码弹窗关闭后，延迟一帧立即恢复焦点至主控开关，杜绝电视端焦点丢失。
 */
@Composable
fun TVProxyHomeScreen(
    uiState: TVProxyUiState,
    onToggleVpn: () -> Unit,
    onSelectNode: (ProxyNode) -> Unit,
    onTestAllDelays: () -> Unit,
    onOpenQrDialog: () -> Unit,
    onDismissQrDialog: () -> Unit
) {
    val masterSwitchFocusRequester = remember { FocusRequester() }
    val testDelayFocusRequester = remember { FocusRequester() }
    val qrConfigFocusRequester = remember { FocusRequester() }
    val firstNodeFocusRequester = remember { FocusRequester() }

    // 1. 初始化焦点：页面打开时默认锁死在主控开关
    LaunchedEffect(Unit) {
        runCatching { masterSwitchFocusRequester.requestFocus() }
    }

    // 2. 弹窗关闭后恢复焦点到主控开关
    var wasDialogOpen by remember { mutableStateOf(false) }
    LaunchedEffect(uiState.isQrDialogVisible) {
        if (uiState.isQrDialogVisible) {
            wasDialogOpen = true
        } else if (wasDialogOpen) {
            wasDialogOpen = false
            // 等待 Dialog 窗口从焦点树完全卸载后再请求主开关焦点
            delay(50)
            runCatching { masterSwitchFocusRequester.requestFocus() }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(TVProxyColors.Background)
            .padding(horizontal = 36.dp, vertical = 26.dp)
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            // 区域一：顶部状态栏
            TopStatusBar(uiState = uiState)

            Spacer(modifier = Modifier.height(22.dp))

            // 区域二 & 区域三：左侧主控开关卡片 + 右侧节点网格
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                horizontalArrangement = Arrangement.spacedBy(24.dp)
            ) {
                MasterControlPanel(
                    uiState = uiState,
                    masterSwitchFocusRequester = masterSwitchFocusRequester,
                    testDelayFocusRequester = testDelayFocusRequester,
                    qrConfigFocusRequester = qrConfigFocusRequester,
                    firstNodeFocusRequester = if (uiState.nodes.isNotEmpty()) firstNodeFocusRequester else null,
                    onToggleVpn = onToggleVpn,
                    onTestAllDelays = onTestAllDelays,
                    onOpenQrDialog = onOpenQrDialog,
                    modifier = Modifier.width(340.dp)
                )

                ProxyNodeGrid(
                    vpnState = uiState.vpnState,
                    groupName = uiState.activeGroupName,
                    nodes = uiState.nodes,
                    firstNodeFocusRequester = firstNodeFocusRequester,
                    masterSwitchFocusRequester = masterSwitchFocusRequester,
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
                onDismiss = onDismissQrDialog
            )
        }
    }
}
