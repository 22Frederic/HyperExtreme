package com.frederic22.hyperextreme.data

import com.frederic22.hyperextreme.R
import android.content.Context

/** Spatial 的 LSPosed 壁纸关闭入口。 */
object SpatialControl {
    fun disable(ctx: Context, toastText: String? = ctx.getString(R.string.spatial_off), expectedGeneration: Long? = null) =
        HookWallpaperControl.disable(ctx, HookWallpaperControl.Chain.SPATIAL, toastText, expectedGeneration)
}
