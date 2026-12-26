package com.frederic22.hyperextreme.data

import android.content.Context

internal object DynamicLockWallpaper {
    fun detect(context: Context, preferSystemType: Boolean = true): Boolean {
        // 只拦截锁屏动态类型。桌面可独立使用动态壁纸，未知类型不按动态处理。
        fun dynamicType(type: String?) = when (type) {
            "video", "video_gallery", "linkage_video", "live_picker", "live",
            "maml", "sensor", "super_wallpaper" -> true
            else -> false
        }
        val type = runCatching {
            android.provider.Settings.Secure.getString(context.contentResolver, "flag_lock_wallpaper_type")
        }.getOrNull()
        if (preferSystemType && type in setOf("image", "dark")) return false
        return dynamicType(type) || runCatching {
            val info = org.json.JSONObject(WallpaperVersion.readTemplateInfo(context) ?: return@runCatching false)
                .optJSONObject("lockscreenInfo")?.optJSONObject("wallpaperInfo") ?: return@runCatching false
            info.optBoolean("isDepthVideo") || dynamicType(info.optString("resourceType"))
        }.getOrDefault(false)
    }
}
