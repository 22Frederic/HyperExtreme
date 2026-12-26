package com.frederic22.hyperextreme.data

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.provider.Settings
import org.json.JSONObject
import java.nio.ByteBuffer

internal object VideoDepthCheck {
    enum class Target { LOCK, BOTH }

    /** 检查当前用户的壁纸服务状态和编辑器模板。独立桌面不纳入替换范围。 */
    data class State(val target: Target, val fingerprint: String)

    fun current(context: Context): State? = runCatching {
        val resolver = context.contentResolver
        fun effect(which: Int) = Settings.Secure.getInt(resolver, "wallpaper_effect_type_$which", -1)
        if (Settings.Secure.getString(resolver, "flag_lock_wallpaper_type") != "video" ||
            effect(2) != 10
        ) return null
        val raw = WallpaperVersion.readTemplateInfo(context) ?: return null
        val template = JSONObject(raw)
        fun isDepth(info: JSONObject?): Boolean {
            val wp = info?.optJSONObject("wallpaperInfo") ?: return false
            return wp.optString("resourceType") == "video" && wp.optBoolean("isDepthVideo") &&
                wp.optInt("magicType") / 10000 == 10
        }
        if (!isDepth(template.optJSONObject("lockscreenInfo"))) return null
        val home = template.optJSONObject("homeInfo")
        val target = if (home?.optInt("followStatus") == 2) {
            if (effect(1) != 10 || !isDepth(home)) return null
            Target.BOTH
        } else Target.LOCK
        val hash = java.security.MessageDigest.getInstance("SHA-256").digest(raw.toByteArray())
        State(target, android.util.Base64.encodeToString(hash, android.util.Base64.NO_WRAP))
    }.getOrNull()

    /** Android 对 gpmd 的 MIME 标记不统一。核对视频及遮罩时间戳，并实际解压首帧。 */
    fun hasDepth(context: Context, uri: Uri): Boolean = runCatching {
        val ex = MediaExtractor()
        try {
            ex.setDataSource(context, uri, null)
            val formats = List(ex.trackCount) { ex.getTrackFormat(it) }
            fun mime(i: Int) = formats[i].getString(MediaFormat.KEY_MIME).orEmpty()
            val video = formats.indices.first { mime(it).startsWith("video/") }
            val width = formats[video].getInteger(MediaFormat.KEY_WIDTH)
            val height = formats[video].getInteger(MediaFormat.KEY_HEIGHT)
            val pixels = Math.multiplyExact(width, height)
            if (pixels <= 0 || pixels.toLong() * 5 > Runtime.getRuntime().maxMemory() / 2) return false
            ex.selectTrack(video)
            val start = ex.sampleTime
            if (start < 0) return false
            ex.unselectTrack(video)
            formats.indices.any { i ->
                if (mime(i).startsWith("video/") || mime(i).startsWith("audio/")) return@any false
                ex.selectTrack(i)
                try {
                    ex.seekTo(start, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                    val size = ex.sampleSize
                    if (ex.sampleTime != start || size !in 1L..pixels * 3L) return@any false
                    val bytes = ByteArray(size.toInt())
                    ex.readSampleData(ByteBuffer.wrap(bytes), 0) == bytes.size &&
                        DepthVideoTranscoder.rleDecode(bytes, ByteArray(pixels)) == pixels
                } finally {
                    ex.unselectTrack(i)
                }
            }
        } finally {
            ex.release()
        }
    }.getOrDefault(false)
}
