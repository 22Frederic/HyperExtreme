package com.frederic22.hyperextreme.data

import com.frederic22.hyperextreme.R
import android.content.Context

/** Alive 的 LSPosed 壁纸关闭入口。 */
object AliveControl {
    fun disable(ctx: Context, toastText: String? = ctx.getString(R.string.alive_off), expectedGeneration: Long? = null, reason: String? = null) =
        HookWallpaperControl.disable(ctx, HookWallpaperControl.Chain.ALIVE, toastText, expectedGeneration, reason)
}
