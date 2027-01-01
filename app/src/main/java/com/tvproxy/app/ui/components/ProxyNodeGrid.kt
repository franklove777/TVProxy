package com.tvproxy.app.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed as rowItemsIndexed
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import com.tvproxy.app.BuildConfig
import com.tvproxy.app.model.ProxyGroup
import com.tvproxy.app.model.ProxyNode
import com.tvproxy.app.model.VpnState
import com.tvproxy.app.ui.theme.TVProxyColors

private const val GRID_COLUMNS = 2

/**
 * 单屏三区布局 — 区域 3：右侧节点网格。
 *
 * 焦点边界规则：
 * - 第一行节点 (`index < GRID_COLUMNS`)：`up = topFocusRequester ?: FocusRequester.Cancel`（向上精准切入模块化看板或锁死上边界）。
 * - 第一列节点 (`index % GRID_COLUMNS == 0`)：`left = masterSwitchFocusRequester`（按左键精准跳回主控开关）。
 * - 最右列节点 (`index % GRID_COLUMNS == GRID_COLUMNS - 1`)：`right = FocusRequester.Cancel`。
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun ProxyNodeGrid(
    vpnState: VpnState,
    groupName: String,
    nodes: List<ProxyNode>,
    firstNodeFocusRequester: FocusRequester,
    masterSwitchFocusRequester: FocusRequester,
    onSelectNode: (ProxyNode) -> Unit,
    modifier: Modifier = Modifier,
    proxyGroups: List<ProxyGroup> = emptyList(),
    onSelectGroup: (String) -> Unit = {},
    hideTimeoutNodes: Boolean = true,
    isSortedByDelay: Boolean = false,
    onToggleHideTimeoutNodes: () -> Unit = {},
    topFocusRequester: FocusRequester? = null,
    activeProfileName: String = "默认配置"
) {
    val showGroupTabs = proxyGroups.size > 1
    val currentGroupObj = proxyGroups.firstOrNull { it.name == groupName }
    val isAutoGroup = currentGroupObj != null && !currentGroupObj.type.equals("Selector", ignoreCase = true)
    val gridState = rememberLazyGridState()

    val hiddenTimeoutCount = nodes.count { (it.delayMs ?: 0) < 0 && !it.isSelected }
    val visibleNodes = if (hideTimeoutNodes) {
        nodes.filter { (it.delayMs ?: 0) >= 0 || it.isSelected }
    } else {
        nodes
    }
    val hasToolbarRow = showGroupTabs || nodes.isNotEmpty()

    // 切换策略组时重置节点网格滚动位置，避免旧分组滚到底部导致新分组越界或错位
    LaunchedEffect(groupName) {
        runCatching { gridState.scrollToItem(0) }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .clip(RoundedCornerShape(20.dp))
            .background(TVProxyColors.SurfaceElevated)
            .border(1.5.dp, TVProxyColors.UnfocusedBorder, RoundedCornerShape(20.dp))
            .padding(20.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.weight(1f)
            ) {
                Text(
                    text = "代理节点 · $groupName",
                    color = TVProxyColors.TextPrimary,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (isAutoGroup) {
                    Spacer(modifier = Modifier.width(8.dp))
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(TVProxyColors.PillBackground)
                            .padding(horizontal = 8.dp, vertical = 2.dp)
                    ) {
                        Text(
                            text = "自动选优",
                            color = TVProxyColors.AccentCyan,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }
            Text(
                text = buildString {
                    append("订阅：$activeProfileName · ${visibleNodes.size}/${nodes.size} 项")
                    if (isSortedByDelay) append(" · 已按延迟排序")
                },
                color = TVProxyColors.TextSecondary,
                fontSize = 13.sp
            )
        }

        if (hasToolbarRow) {
            Spacer(modifier = Modifier.height(10.dp))
            LazyRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(horizontal = 2.dp)
            ) {
                if (showGroupTabs) {
                    rowItemsIndexed(
                        items = proxyGroups,
                        key = { index, item -> "${index}_${item.name}" }
                    ) { index, group ->
                        val isCurrent = group.name == groupName
                        val isFirst = index == 0

                        FocusableTvCard(
                            onClick = { onSelectGroup(group.name) },
                            isActive = isCurrent,
                            cornerRadius = 12.dp,
                            modifier = Modifier
                                .height(36.dp)
                                .focusProperties {
                                    up = topFocusRequester ?: FocusRequester.Cancel
                                    down = if (visibleNodes.isNotEmpty()) FocusRequester.Default else FocusRequester.Cancel
                                    if (isFirst) left = masterSwitchFocusRequester
                                }
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = group.name,
                                    color = if (isCurrent) TVProxyColors.TextPrimary else TVProxyColors.TextSecondary,
                                    fontSize = 13.sp,
                                    fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Spacer(modifier = Modifier.width(5.dp))
                                Text(
                                    text = "${group.nodes.size}",
                                    color = TVProxyColors.TextSecondary,
                                    fontSize = 11.sp
                                )
                            }
                        }
                    }
                }

                // 可由用户自由开关的「隐藏超时节点」胶囊按钮（默认开启）
                item(key = "toggle_hide_timeout") {
                    val toggleLabel = if (hideTimeoutNodes) {
                        if (hiddenTimeoutCount > 0) "已隐藏超时 ($hiddenTimeoutCount)" else "隐藏超时 · 开"
                    } else {
                        if (hiddenTimeoutCount > 0) "显示超时 ($hiddenTimeoutCount)" else "隐藏超时 · 关"
                    }
                    FocusableTvCard(
                        onClick = onToggleHideTimeoutNodes,
                        isActive = hideTimeoutNodes,
                        cornerRadius = 12.dp,
                        modifier = Modifier
                            .height(36.dp)
                            .focusProperties {
                                up = topFocusRequester ?: FocusRequester.Cancel
                                down = if (visibleNodes.isNotEmpty()) FocusRequester.Default else FocusRequester.Cancel
                                if (!showGroupTabs) left = masterSwitchFocusRequester
                                right = FocusRequester.Cancel
                            }
                    ) {
                        Box(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = toggleLabel,
                                color = if (hideTimeoutNodes) TVProxyColors.AccentCyan else TVProxyColors.TextSecondary,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1
                            )
                        }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        if (visibleNodes.isEmpty()) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = when {
                            nodes.isNotEmpty() && hideTimeoutNodes -> "当前分组内 ${nodes.size} 个节点均已超时"
                            vpnState == VpnState.RUNNING -> "正在从 127.0.0.1:9090 获取节点..."
                            else -> "尚未加载代理节点"
                        },
                        color = TVProxyColors.TextPrimary,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = if (nodes.isNotEmpty() && hideTimeoutNodes) {
                            "按上键选择「已隐藏超时」可切换显示全部超时节点，或点击左侧重新测速"
                        } else {
                            "请点击左侧「手机扫码导入订阅」，粘贴链接或识别二维码导入 ${BuildConfig.CORE_DISPLAY_NAME} 订阅"
                        },
                        color = TVProxyColors.TextSecondary,
                        fontSize = 14.sp
                    )
                }
            }
        } else {
            // 移除 focusRestorer()：在 Compose 1.7 中切换策略组动态替换 LazyVerticalGrid 全部节点时，
            // focusRestorer 持有的旧 PinnedHandle 释放会触发 IllegalStateException: Release should only be called once
            LazyVerticalGrid(
                columns = GridCells.Fixed(GRID_COLUMNS),
                state = gridState,
                modifier = Modifier
                    .fillMaxSize()
                    .focusRequester(firstNodeFocusRequester),
                contentPadding = PaddingValues(6.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
                horizontalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                itemsIndexed(
                    items = visibleNodes,
                    key = { index, item -> "${groupName}_${index}_${item.name}" }
                ) { index, node ->
                    val isFirstRow = index < GRID_COLUMNS
                    val isLeftColumn = index % GRID_COLUMNS == 0
                    val isRightColumn = index % GRID_COLUMNS == GRID_COLUMNS - 1

                    val itemModifier = Modifier
                        .fillMaxWidth()
                        .height(104.dp)
                        .focusProperties {
                            if (isFirstRow) {
                                up = if (hasToolbarRow) {
                                    FocusRequester.Default
                                } else {
                                    topFocusRequester ?: FocusRequester.Cancel
                                }
                            }
                            if (isLeftColumn) {
                                left = masterSwitchFocusRequester
                            }
                            if (isRightColumn) {
                                right = FocusRequester.Cancel
                            }
                        }

                    ProxyNodeCard(
                        node = node,
                        onClick = { onSelectNode(node) },
                        modifier = itemModifier
                    )
                }
            }
        }
    }
}

@Composable
private fun ProxyNodeCard(
    node: ProxyNode,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val delayColor = when {
        node.isTesting -> TVProxyColors.AccentCyan
        node.delayMs == null -> TVProxyColors.TextSecondary
        node.delayMs < 0 -> TVProxyColors.StatusRed
        node.delayMs < 150 -> TVProxyColors.StatusGreen
        node.delayMs < 350 -> TVProxyColors.StatusAmber
        else -> TVProxyColors.StatusRed
    }

    val delayText = when {
        node.isTesting -> "测速中..."
        node.delayMs == null -> "-- ms"
        node.delayMs < 0 -> "超时"
        else -> "${node.delayMs} ms"
    }

    FocusableTvCard(
        onClick = onClick,
        isActive = node.isSelected,
        cornerRadius = 16.dp,
        modifier = modifier
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(16.dp),
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f)
                ) {
                    if (node.isSelected) {
                        Box(
                            modifier = Modifier
                                .size(9.dp)
                                .clip(CircleShape)
                                .background(TVProxyColors.StatusGreen)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                    }
                    Text(
                        text = node.name,
                        color = TVProxyColors.TextPrimary,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(TVProxyColors.PillBackground)
                        .padding(horizontal = 8.dp, vertical = 3.dp)
                ) {
                    Text(
                        text = node.type,
                        color = TVProxyColors.TextSecondary,
                        fontSize = 12.sp
                    )
                }

                Text(
                    text = delayText,
                    color = delayColor,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }
    }
}
