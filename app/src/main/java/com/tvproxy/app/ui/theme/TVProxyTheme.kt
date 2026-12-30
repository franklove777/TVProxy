package com.tvproxy.app.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.darkColorScheme

object TVProxyColors {
    val Background = Color(0xFF070C18)
    val Surface = Color(0xFF111A2E)
    val SurfaceHighlight = Color(0xFF1D3354)
    val SurfaceActive = Color(0xFF0E3A2F)
    val SurfaceActiveHighlight = Color(0xFF155342)

    val FocusBorder = Color(0xFF38BDF8)       // 亮青色粗边框
    val ActiveFocusBorder = Color(0xFF34D399) // 运行态亮翠绿粗边框
    val UnfocusedBorder = Color(0xFF23324D)

    val TextPrimary = Color(0xFFF8FAFC)
    val TextSecondary = Color(0xFF94A3B8)
    val AccentCyan = Color(0xFF38BDF8)
    val StatusGreen = Color(0xFF34D399)
    val StatusAmber = Color(0xFFFBBF24)
    val StatusRed = Color(0xFFF87171)
}

@OptIn(ExperimentalTvMaterial3Api::class)
private val TVProxyDarkScheme = darkColorScheme(
    primary = TVProxyColors.AccentCyan,
    secondary = TVProxyColors.StatusGreen,
    background = TVProxyColors.Background,
    surface = TVProxyColors.Surface,
    onPrimary = Color(0xFF062033),
    onBackground = TVProxyColors.TextPrimary,
    onSurface = TVProxyColors.TextPrimary,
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
