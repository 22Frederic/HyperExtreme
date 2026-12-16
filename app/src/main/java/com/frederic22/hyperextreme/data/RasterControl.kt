package com.frederic22.hyperextreme.data

import com.frederic22.hyperextreme.R
import android.content.Context

/** Raster 的 LSPosed 壁纸关闭入口。 */
object RasterControl {
    fun disable(ctx: Context, toastText: String? = ctx.getString(R.string.raster_off), expectedGeneration: Long? = null) =
        HookWallpaperControl.disable(ctx, HookWallpaperControl.Chain.RASTER, toastText, expectedGeneration)
}
