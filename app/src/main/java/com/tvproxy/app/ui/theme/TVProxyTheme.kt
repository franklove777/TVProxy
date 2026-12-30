package com.tvproxy.app.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.darkColorScheme

/**
 * TVProxy 投影仪防眩光纯深色配色与高饱和焦点光标规范：
 * 1. 全屏底色采用极深黑灰 (#0A0A0C)，消除暗室投影泛白与反光。
 * 2. 卡片表面使用低亮度中性炭灰，避免冷蓝底色带来的屏幕雾感。
 * 3. 遥控器焦点外框采用高饱和亮青 (#00E5FF) 或纯白 (#FFFFFF)，配合 3dp~4dp 粗描边实现瞬间锁定。
 */
object TVProxyColors {
    // 纯深色防眩光底色与低亮度中性层级
    val Background = Color(0xFF0A0A0C)
    val PureBlack = Color(0xFF000000)
    val Surface = Color(0xFF121216)
    val SurfaceElevated = Color(0xFF17171D)
    val SurfaceHighlight = Color(0xFF1C1E26)
    val SurfaceActive = Color(0xFF0D1F1A)
    val SurfaceActiveHighlight = Color(0xFF122C25)

    // 高饱和焦点光标外框色（高亮青 / 纯白）
    val FocusBorder = Color(0xFF00E5FF)        // 高饱和霓虹亮青色焦点光标
    val FocusBorderWhite = Color(0xFFFFFFFF)   // 纯白高光焦点光标
    val ActiveFocusBorder = Color(0xFFFFFFFF)  // 运行态/已选卡片聚焦时采用纯白高对比光标
    val UnfocusedBorder = Color(0xFF23242C)

    // 高对比文字与语义状态色
    val TextPrimary = Color(0xFFF5F7FA)
    val TextSecondary = Color(0xFF8D929E)
    val AccentCyan = Color(0xFF00E5FF)
    val StatusGreen = Color(0xFF00E676)
    val StatusAmber = Color(0xFFFFCA28)
    val StatusRed = Color(0xFFFF5252)
}

/**
 * TV 遥控器焦点视觉令牌（统一保证 3dp ~ 4dp 高光描边与瞬态反馈）。
 */
object TVProxyFocusTokens {
    val FocusBorderWidth = 4.dp
    val CompactFocusBorderWidth = 3.dp
    val UnfocusedBorderWidth = 1.dp
    val FocusGlowElevation = 20.dp
    const val FocusScale = 1.04f
    const val FocusAnimationMs = 80
}

@OptIn(ExperimentalTvMaterial3Api::class)
private val TVProxyDarkScheme = darkColorScheme(
    primary = TVProxyColors.AccentCyan,
    secondary = TVProxyColors.StatusGreen,
    background = TVProxyColors.Background,
    surface = TVProxyColors.Surface,
    surfaceVariant = TVProxyColors.SurfaceElevated,
    onPrimary = TVProxyColors.Background,
    onSecondary = TVProxyColors.Background,
    onBackground = TVProxyColors.TextPrimary,
    onSurface = TVProxyColors.TextPrimary,
    onSurfaceVariant = TVProxyColors.TextSecondary,
    error = TVProxyColors.StatusRed
)

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun TVProxyTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = TVProxyDarkScheme,
        content = content
    )
}
