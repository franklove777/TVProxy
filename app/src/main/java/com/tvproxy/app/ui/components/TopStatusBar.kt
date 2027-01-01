package com.tvproxy.app.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import com.tvproxy.app.BuildConfig
import com.tvproxy.app.model.TVProxyUiState
import com.tvproxy.app.model.VpnState
import com.tvproxy.app.ui.theme.TVProxyColors
import java.util.Locale

/**
 * 单屏三区布局 — 区域 1：顶部状态栏（纯信息展示，不抢占 D-pad 上键焦点边界）。
 * 实时展示：VPN 连接态、127.0.0.1:9090 内核遥测速率、活跃连接数、累计流量与局域网配置地址。
 */
@Composable
fun TopStatusBar(
    uiState: TVProxyUiState,
    modifier: Modifier = Modifier
) {
    val statusColor = when (uiState.vpnState) {
        VpnState.RUNNING -> TVProxyColors.StatusGreen
        VpnState.STARTING, VpnState.STOPPING -> TVProxyColors.StatusAmber
        VpnState.ERROR -> TVProxyColors.StatusRed
        VpnState.STOPPED -> TVProxyColors.TextSecondary
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(TVProxyColors.Surface)
            .border(1.dp, TVProxyColors.UnfocusedBorder, RoundedCornerShape(16.dp))
            .padding(horizontal = 24.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        // 左侧品牌与内核状态
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(12.dp)
                    .clip(CircleShape)
                    .background(statusColor)
            )
            Spacer(modifier = Modifier.width(12.dp))
            Text(
                text = "TVproxy",
                color = TVProxyColors.TextPrimary,
                fontSize = 24.sp,
                fontWeight = FontWeight.Bold
            )
            Spacer(modifier = Modifier.width(8.dp))
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(TVProxyColors.AccentCyan.copy(alpha = 0.16f))
                    .padding(horizontal = 8.dp, vertical = 4.dp)
            ) {
                Text(
                    text = BuildConfig.CORE_DISPLAY_NAME,
                    color = TVProxyColors.AccentCyan,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }
            Spacer(modifier = Modifier.width(10.dp))
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(statusColor.copy(alpha = 0.16f))
                    .padding(horizontal = 10.dp, vertical = 4.dp)
            ) {
                Text(
                    text = uiState.statusMessage,
                    color = statusColor,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }

        // 右侧实时遥测（来自 127.0.0.1:9090 WebSocket /traffic & /connections）
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(22.dp)
        ) {
            TelemetryMetric(
                label = "实时下载",
                value = "${formatBytes(uiState.traffic.downloadBytesPerSec)}/s",
                accent = TVProxyColors.StatusGreen
            )
            TelemetryMetric(
                label = "实时上传",
                value = "${formatBytes(uiState.traffic.uploadBytesPerSec)}/s",
                accent = TVProxyColors.AccentCyan
            )
            TelemetryMetric(
                label = "活跃连接",
                value = "${uiState.connections.activeConnections}",
                accent = TVProxyColors.TextPrimary
            )
            TelemetryMetric(
                label = "累计流量",
                value = formatBytes(
                    uiState.connections.downloadTotalBytes + uiState.connections.uploadTotalBytes
                ),
                accent = TVProxyColors.TextPrimary
            )
            TelemetryMetric(
                label = "手机配置地址",
                value = uiState.lanServerUrl.removePrefix("http://"),
                accent = TVProxyColors.StatusAmber
            )
        }
    }
}

@Composable
private fun TelemetryMetric(
    label: String,
    value: String,
    accent: Color
) {
    Column(horizontalAlignment = Alignment.End) {
        Text(
            text = label,
            color = TVProxyColors.TextSecondary,
            fontSize = 11.sp
        )
        Text(
            text = value,
            color = accent,
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold
        )
    }
}

internal fun formatBytes(bytes: Long): String {
    if (bytes < 1024L) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
    val mb = kb / 1024.0
    if (mb < 1024.0) return String.format(Locale.US, "%.2f MB", mb)
    val gb = mb / 1024.0
    return String.format(Locale.US, "%.2f GB", gb)
}
