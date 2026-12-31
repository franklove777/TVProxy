package com.tvproxy.app.ui.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.tv.material3.Text
import com.tvproxy.app.model.SplitTunnelConfig
import com.tvproxy.app.server.QrCodeGenerator
import com.tvproxy.app.ui.theme.TVProxyColors

/**
 * 局域网二维码配置与分流状态弹窗。
 * 弹窗打开时自动聚焦到“关闭”按钮；弹窗关闭后由 [TVProxyHomeScreen] 强制将焦点恢复并锁死在主控开关上。
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun QrConfigDialog(
    lanServerUrl: String,
    splitTunnelConfig: SplitTunnelConfig,
    installedAppCount: Int,
    onDismiss: () -> Unit,
    activeProfileName: String = "默认配置",
    syncedNodeCount: Int = 0,
    onOpenTvApps: (() -> Unit)? = null
) {
    val closeButtonFocusRequester = remember { FocusRequester() }
    val appsButtonFocusRequester = remember { FocusRequester() }
    val qrBitmap = remember(lanServerUrl) {
        QrCodeGenerator.generateQrBitmap(lanServerUrl, sizePx = 420)
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        LaunchedEffect(Unit) {
            runCatching { closeButtonFocusRequester.requestFocus() }
        }

        Row(
            modifier = Modifier
                .width(680.dp)
                .clip(RoundedCornerShape(24.dp))
                .background(TVProxyColors.Surface)
                .border(2.dp, TVProxyColors.FocusBorder, RoundedCornerShape(24.dp))
                .padding(28.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(28.dp)
        ) {
            // 左侧二维码展示区
            Box(
                modifier = Modifier
                    .size(230.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .background(Color.White)
                    .border(1.5.dp, TVProxyColors.UnfocusedBorder, RoundedCornerShape(18.dp))
                    .padding(12.dp),
                contentAlignment = Alignment.Center
            ) {
                if (qrBitmap != null) {
                    Image(
                        bitmap = qrBitmap.asImageBitmap(),
                        contentDescription = "手机扫码配置二维码",
                        modifier = Modifier.size(206.dp)
                    )
                } else {
                    Text(
                        text = "二维码生成失败",
                        color = Color.Black,
                        fontSize = 14.sp
                    )
                }
            }

            // 右侧引导文案与当前分流摘要
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "手机扫码导入订阅与分流",
                    color = TVProxyColors.TextPrimary,
                    fontSize = 22.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = "手机连同一 Wi-Fi 扫码打开，支持 URL 订阅、二维码识别及多配置管理：",
                    color = TVProxyColors.TextSecondary,
                    fontSize = 14.sp
                )
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(TVProxyColors.SurfaceElevated)
                        .border(1.dp, TVProxyColors.UnfocusedBorder, RoundedCornerShape(10.dp))
                        .padding(horizontal = 14.dp, vertical = 10.dp)
                ) {
                    Text(
                        text = lanServerUrl,
                        color = TVProxyColors.AccentCyan,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold
                    )
                }

                Text(
                    text = if (syncedNodeCount > 0) {
                        "已同步订阅：$activeProfileName（共 $syncedNodeCount 个节点）"
                    } else {
                        "当前订阅：$activeProfileName（等待手机导入节点）"
                    },
                    color = if (syncedNodeCount > 0) TVProxyColors.StatusGreen else TVProxyColors.TextSecondary,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = "当前分流：${splitTunnelConfig.mode.label}",
                    color = TVProxyColors.AccentCyan,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium
                )
                Text(
                    text = "已勾选应用：${splitTunnelConfig.packages.size} / 已扫描非系统应用：$installedAppCount",
                    color = TVProxyColors.TextSecondary,
                    fontSize = 13.sp
                )

                Spacer(modifier = Modifier.height(6.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    if (onOpenTvApps != null) {
                        FocusableTvCard(
                            onClick = onOpenTvApps,
                            cornerRadius = 12.dp,
                            modifier = Modifier
                                .weight(1f)
                                .height(50.dp)
                                .focusRequester(appsButtonFocusRequester)
                                .focusProperties {
                                    left = FocusRequester.Cancel
                                    right = closeButtonFocusRequester
                                    up = FocusRequester.Cancel
                                    down = FocusRequester.Cancel
                                }
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(50.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = "电视应用 ($installedAppCount)",
                                    color = TVProxyColors.TextPrimary,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                    }

                    FocusableTvCard(
                        onClick = onDismiss,
                        cornerRadius = 12.dp,
                        modifier = Modifier
                            .weight(1.2f)
                            .height(50.dp)
                            .focusRequester(closeButtonFocusRequester)
                            .focusProperties {
                                left = if (onOpenTvApps != null) appsButtonFocusRequester else FocusRequester.Cancel
                                right = FocusRequester.Cancel
                                up = FocusRequester.Cancel
                                down = FocusRequester.Cancel
                            }
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(50.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "完成并返回主开关",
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
}
