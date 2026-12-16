package com.frederic22.hyperextreme.ui

import androidx.compose.ui.res.stringResource
import com.frederic22.hyperextreme.R
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import androidx.compose.ui.state.ToggleableState
import top.yukonga.miuix.kmp.basic.Checkbox
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.LocalDismissState
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 「功能提醒」弹窗 —— 切到**系统壁纸服务（免 Root）**模式时弹一次（2026-10-30）。
 *
 * 两套壁纸**共用这一个组件**，正文由 [summary] 传入（结构完全一致，只换名词与按钮名）：
 * * 空间壁纸：默认值 资源默认值（2026-10-31 用户给的原话）；
 * * 光栅壁纸：同结构，`空间壁纸 → 光栅壁纸`、`跳转到服务页设置 → 跳转系统页`、
 *   `恢复到系统默认壁纸 → 恢复默认`（2026-11-04 用户要求「抄完整」，**不许删句**）。
 *
 * 「以后不再弹出该弹窗」默认不勾；**勾了并点确认才写入** —— 用户明确定过
 * "他自己勾的，又不是我们逼他勾的"，所以没有恢复入口。
 * ⚠️ 两套壁纸的"不再弹"是**两个独立的 prefs 值**（`spatial_mount_warned` /
 * `raster_mount_warned`），勾掉一套不会影响另一套。
 *
 * 骨架照 [ClearCacheDialog]：`WindowDialog` + `TextButtonLike`，**常驻组合树、用 show 控制**
 * （条件包裹会让退出动画播不出来）。
 */
@Composable
internal fun MountModeWarnDialog(
    show: Boolean,
    noMoreWarn: Boolean,
    onNoMoreWarnChange: (Boolean) -> Unit,
    onDismissRequest: () -> Unit,
    onConfirm: () -> Unit,
    summary: String = stringResource(R.string.spatial_warn),
) {
    AppGlassDialog(
        title = stringResource(R.string.notice),
        summary = summary,
        show = show,
        onDismissRequest = onDismissRequest,
    ) {
        val dismissState = LocalDismissState.current
        // 整行点击的统一振动（2026-11-18）：Checkbox 自己由 miuix 内部振，文字区域补上。
        val haptic = rememberClickHaptic()
        Column(modifier = Modifier.fillMaxWidth()) {
            Spacer(Modifier.height(8.dp))
            // 整行可点：点文字和点勾选框是一个意思（照 RestartDialog 的做法）。
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .clickable {
                        haptic()
                        onNoMoreWarnChange(!noMoreWarn)
                    }
                    .padding(horizontal = 12.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.dont_ask),
                    style = MiuixTheme.textStyles.main,
                    modifier = Modifier.weight(1f),
                )
                Checkbox(
                    state = ToggleableState(noMoreWarn),
                    onClick = { onNoMoreWarnChange(!noMoreWarn) },
                    // 玻璃弹窗专用配色（与 Normal 按钮同源），见 appCheckboxColors。
                    colors = appCheckboxColors(),
                )
            }
            Spacer(Modifier.height(16.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                TextButtonLike(
                    text = stringResource(R.string.cancel),
                    onClick = {
                        onDismissRequest()
                        dismissState?.invoke()
                    },
                )
                Spacer(Modifier.width(20.dp))
                TextButtonLike(
                    text = stringResource(R.string.confirm),
                    primary = true,
                    onClick = {
                        onConfirm()
                        dismissState?.invoke()
                    },
                )
            }
        }
    }
}
