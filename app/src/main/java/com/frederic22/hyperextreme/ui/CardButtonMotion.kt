package com.frederic22.hyperextreme.ui

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.text.style.TextAlign
import top.yukonga.miuix.kmp.basic.ButtonColors
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

// enabled 即时控制点击，只对两组颜色插值，避免给点击状态引入延迟。
@Composable
internal fun ButtonColors.fadeEnabled(enabled: Boolean): ButtonColors {
    val t = animateFloatAsState(if (enabled) 1f else 0f, tween(BUTTON_FADE_MS)).value
    val bg = lerp(disabledColor, color, t)
    val fg = lerp(disabledContentColor, contentColor, t)
    return ButtonDefaults.buttonColors(
        color = bg, disabledColor = bg, contentColor = fg, disabledContentColor = fg,
    )
}

@Composable
internal fun FadingActionText(text: String, progress: Boolean = false, maxLines: Int = Int.MAX_VALUE) {
    // 百分比直接刷新；离开进度态时旧图层继续显示最后一个百分比。
    val lastProgress = remember { mutableStateOf(text) }
    if (progress) SideEffect { lastProgress.value = text }
    Crossfade(if (progress) null else text, animationSpec = tween(BUTTON_FADE_MS)) { label ->
        Text(
            text = label ?: if (progress) text else lastProgress.value, style = MiuixTheme.textStyles.button,
            textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth(), maxLines = maxLines,
        )
    }
}
