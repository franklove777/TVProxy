package com.tvproxy.app.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.tvproxy.app.ui.theme.TVProxyColors

/**
 * TV 遥控器强焦点反馈卡片：
 * 选中时触发：
 * 1. 平滑放大 `scale(1.06f)`
 * 2. 亮色粗边框 (`3.dp`) + 阴影浮起
 * 3. 背景高亮
 */
@Composable
fun FocusableTvCard(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    isActive: Boolean = false,
    cornerRadius: Dp = 18.dp,
    unfocusedContainerColor: Color = if (isActive) TVProxyColors.SurfaceActive else TVProxyColors.Surface,
    focusedContainerColor: Color = if (isActive) TVProxyColors.SurfaceActiveHighlight else TVProxyColors.SurfaceHighlight,
    focusedBorderColor: Color = if (isActive) TVProxyColors.ActiveFocusBorder else TVProxyColors.FocusBorder,
    unfocusedBorderColor: Color = if (isActive) TVProxyColors.StatusGreen.copy(alpha = 0.55f) else TVProxyColors.UnfocusedBorder,
    onFocusChange: ((Boolean) -> Unit)? = null,
    content: @Composable BoxScope.(isFocused: Boolean) -> Unit
) {
    var isFocused by remember { mutableStateOf(false) }

    val cardScale by animateFloatAsState(
        targetValue = if (isFocused) 1.06f else 1.0f,
        animationSpec = tween(durationMillis = 150),
        label = "tvCardScale"
    )
    val containerColor by animateColorAsState(
        targetValue = if (isFocused) focusedContainerColor else unfocusedContainerColor,
        animationSpec = tween(durationMillis = 150),
        label = "tvCardBg"
    )
    val borderColor by animateColorAsState(
        targetValue = if (isFocused) focusedBorderColor else unfocusedBorderColor,
        animationSpec = tween(durationMillis = 150),
        label = "tvCardBorder"
    )

    val shape = RoundedCornerShape(cornerRadius)
    val interactionSource = remember { MutableInteractionSource() }

    Box(
        modifier = modifier
            .zIndex(if (isFocused) 2f else 0f)
            .scale(cardScale)
            .shadow(
                elevation = if (isFocused) 18.dp else 2.dp,
                shape = shape,
                ambientColor = focusedBorderColor,
                spotColor = focusedBorderColor
            )
            .clip(shape)
            .background(containerColor)
            .border(
                border = BorderStroke(
                    width = if (isFocused) 3.dp else 1.dp,
                    color = borderColor
                ),
                shape = shape
            )
            .onFocusChanged { focusState ->
                isFocused = focusState.isFocused
                onFocusChange?.invoke(focusState.isFocused)
            }
            .onPreviewKeyEvent { keyEvent ->
                if (enabled &&
                    keyEvent.type == KeyEventType.KeyUp &&
                    (keyEvent.key == Key.DirectionCenter ||
                        keyEvent.key == Key.Enter ||
                        keyEvent.key == Key.NumPadEnter)
                ) {
                    onClick()
                    true
                } else {
                    false
                }
            }
            .clickable(
                enabled = enabled,
                interactionSource = interactionSource,
                indication = null,
                onClick = onClick
            )
            .focusable(enabled = enabled, interactionSource = interactionSource)
    ) {
        content(isFocused)
    }
}
