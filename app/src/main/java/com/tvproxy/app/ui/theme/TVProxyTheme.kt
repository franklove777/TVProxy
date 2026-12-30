package com.tvproxy.app.ui.theme

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.darkColorScheme
import androidx.tv.material3.lightColorScheme

/**
 * TVProxy 双模式主题：
 * - [WARM_LIGHT]（默认）：复刻 FlClash 暖白 Material 3 高对比浅色风，开灯投影清晰锐利、关灯柔和护眼。
 * - [SOFT_DARK]：中低亮度护眼深灰（非纯黑），兼顾暗室观影与投影仪可读性。
 */
enum class TVProxyThemeMode(val id: String, val label: String) {
    WARM_LIGHT("warm_light", "暖白明亮"),
    SOFT_DARK("soft_dark", "护眼深灰")
}

data class TVProxyPalette(
    val background: Color,
    val surface: Color,
    val surfaceElevated: Color,
    val surfaceHighlight: Color,
    val surfaceActive: Color,
    val surfaceActiveHighlight: Color,
    val pillBackground: Color,
    val pillBackgroundFocused: Color,
    val focusBorder: Color,
    val focusBorderWhite: Color,
    val activeFocusBorder: Color,
    val unfocusedBorder: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val accentCyan: Color,
    val statusGreen: Color,
    val statusAmber: Color,
    val statusRed: Color
)

private val WarmLightPalette = TVProxyPalette(
    background = Color(0xFFFAF6F5),             // FlClash 暖白纸感画布
    surface = Color(0xFFFFFFFF),                // 纯净圆角卡片面
    surfaceElevated = Color(0xFFF3ECEC),        // 柔和暖灰容器/弹窗/分组面板
    surfaceHighlight = Color(0xFFEFE3E5),       // 遥控器聚焦时柔和暖玫灰高亮
    surfaceActive = Color(0xFFE8F6EE),          // 运行态/已选卡片清透浅翠绿
    surfaceActiveHighlight = Color(0xFFD6F0E1),
    pillBackground = Color(0xFFEFE5E7),         // 胶囊标签柔和底色
    pillBackgroundFocused = Color(0xFFE4D5D9),
    focusBorder = Color(0xFF2563EB),            // 高饱和宝石蓝焦点外框（白墙开灯一眼锁焦）
    focusBorderWhite = Color(0xFF2B2224),       // 深墨咖高对比主操作焦点外框
    activeFocusBorder = Color(0xFF15803D),      // 运行态/已选卡片深翠绿焦点外框
    unfocusedBorder = Color(0xFFE3D7D7),        // 清晰柔和暖灰描边
    textPrimary = Color(0xFF1E1A1B),            // 高对比深墨字
    textSecondary = Color(0xFF665B5E),          // 清晰暖灰次要文字
    accentCyan = Color(0xFF2563EB),             // 主题强调色
    statusGreen = Color(0xFF16A34A),            // FlClash 同款清晰低延迟绿
    statusAmber = Color(0xFFD97706),            // 清晰暖琥珀
    statusRed = Color(0xFFDC2626)               // 清晰高延迟/错误红
)

private val SoftDarkPalette = TVProxyPalette(
    background = Color(0xFF1C1B1E),             // 护眼深炭灰（非纯黑，避免投影灰雾）
    surface = Color(0xFF28262B),                // 清晰抬升卡片面
    surfaceElevated = Color(0xFF323036),        // 弹窗与分组底面
    surfaceHighlight = Color(0xFF3D3843),       // 聚焦高亮底面
    surfaceActive = Color(0xFF19392B),          // 运行态深翠绿底面
    surfaceActiveHighlight = Color(0xFF224D3A),
    pillBackground = Color(0xFF3A3640),
    pillBackgroundFocused = Color(0xFF4A4452),
    focusBorder = Color(0xFF38BDF8),            // 高亮青蓝焦点外框
    focusBorderWhite = Color(0xFFFFFFFF),       // 纯白焦点外框
    activeFocusBorder = Color(0xFF4ADE80),      // 亮翠绿运行态焦点外框
    unfocusedBorder = Color(0xFF45414C),        // 可辨识深灰描边
    textPrimary = Color(0xFFF7F4F5),            // 高对比柔白字
    textSecondary = Color(0xFFB9B1B4),          // 清晰浅灰次要文字
    accentCyan = Color(0xFF38BDF8),
    statusGreen = Color(0xFF4ADE80),
    statusAmber = Color(0xFFFBBF24),
    statusRed = Color(0xFFF87171)
)

/**
 * 持久化保存电视端浅色 / 深色主题选择。
 */
object TVProxyThemeStorage {
    private const val PREFS_NAME = "tvproxy_theme_prefs"
    private const val KEY_THEME_MODE = "theme_mode_v1"

    fun load(context: Context): TVProxyThemeMode {
        val raw = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_THEME_MODE, TVProxyThemeMode.WARM_LIGHT.id)
        return TVProxyThemeMode.entries.firstOrNull { it.id == raw } ?: TVProxyThemeMode.WARM_LIGHT
    }

    fun save(context: Context, mode: TVProxyThemeMode) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_THEME_MODE, mode.id)
            .apply()
    }
}

/**
 * 响应式配色门面：所有界面组件通过 [TVProxyColors] 读取颜色，切换 [mode] 时整屏即时重绘。
 */
object TVProxyColors {
    var mode: TVProxyThemeMode by mutableStateOf(TVProxyThemeMode.WARM_LIGHT)
        private set

    private val current: TVProxyPalette
        get() = when (mode) {
            TVProxyThemeMode.WARM_LIGHT -> WarmLightPalette
            TVProxyThemeMode.SOFT_DARK -> SoftDarkPalette
        }

    val isDark: Boolean
        get() = mode == TVProxyThemeMode.SOFT_DARK

    fun applyMode(newMode: TVProxyThemeMode) {
        mode = newMode
    }

    fun toggleMode(context: Context): TVProxyThemeMode {
        val next = if (mode == TVProxyThemeMode.WARM_LIGHT) {
            TVProxyThemeMode.SOFT_DARK
        } else {
            TVProxyThemeMode.WARM_LIGHT
        }
        mode = next
        TVProxyThemeStorage.save(context, next)
        return next
    }

    val Background: Color get() = current.background
    val Surface: Color get() = current.surface
    val SurfaceElevated: Color get() = current.surfaceElevated
    val SurfaceHighlight: Color get() = current.surfaceHighlight
    val SurfaceActive: Color get() = current.surfaceActive
    val SurfaceActiveHighlight: Color get() = current.surfaceActiveHighlight
    val PillBackground: Color get() = current.pillBackground
    val PillBackgroundFocused: Color get() = current.pillBackgroundFocused

    val FocusBorder: Color get() = current.focusBorder
    val FocusBorderWhite: Color get() = current.focusBorderWhite
    val ActiveFocusBorder: Color get() = current.activeFocusBorder
    val UnfocusedBorder: Color get() = current.unfocusedBorder

    val TextPrimary: Color get() = current.textPrimary
    val TextSecondary: Color get() = current.textSecondary
    val AccentCyan: Color get() = current.accentCyan
    val StatusGreen: Color get() = current.statusGreen
    val StatusAmber: Color get() = current.statusAmber
    val StatusRed: Color get() = current.statusRed
}

/**
 * TV 遥控器焦点视觉令牌（保持 3dp ~ 3.5dp 高对比粗描边与瞬态反馈）。
 */
object TVProxyFocusTokens {
    val FocusBorderWidth = 3.5.dp
    val CompactFocusBorderWidth = 3.dp
    val UnfocusedBorderWidth = 1.5.dp
    val FocusGlowElevation = 14.dp
    const val FocusScale = 1.035f
    const val FocusAnimationMs = 80
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun TVProxyTheme(content: @Composable () -> Unit) {
    val context = LocalContext.current
    // 首次渲染时同步本地持久化的主题偏好
    androidx.compose.runtime.LaunchedEffect(Unit) {
        TVProxyColors.applyMode(TVProxyThemeStorage.load(context))
    }

    val colorScheme = if (TVProxyColors.isDark) {
        darkColorScheme(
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
    } else {
        lightColorScheme(
            primary = TVProxyColors.AccentCyan,
            secondary = TVProxyColors.StatusGreen,
            background = TVProxyColors.Background,
            surface = TVProxyColors.Surface,
            surfaceVariant = TVProxyColors.SurfaceElevated,
            onPrimary = Color.White,
            onSecondary = Color.White,
            onBackground = TVProxyColors.TextPrimary,
            onSurface = TVProxyColors.TextPrimary,
            onSurfaceVariant = TVProxyColors.TextSecondary,
            error = TVProxyColors.StatusRed
        )
    }

    MaterialTheme(
        colorScheme = colorScheme,
        content = content
    )
}
