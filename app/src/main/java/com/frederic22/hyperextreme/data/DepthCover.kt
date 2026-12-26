package com.frederic22.hyperextreme.data

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.media.MediaMetadataRetriever
import kotlin.math.ceil

/** 先按覆盖目标所需的尺寸取完整画幅，保留两侧内容供灰度检测。 */
internal fun MediaMetadataRetriever.depthFrame(
    timeUs: Long, option: Int, width: Int, height: Int,
): Bitmap {
    require(width > 0 && height > 0)
    val rawW = extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
    val rawH = extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
    val rotation = extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
    val swap = rotation % 180 != 0
    val w = if (swap) rawH else rawW
    val h = if (swap) rawW else rawH
    if (w > width && h > height) {
        val scale = maxOf(width.toDouble() / w, height.toDouble() / h)
        val frame = getScaledFrameAtTime(timeUs, option, ceil(w * scale).toInt(), ceil(h * scale).toInt())
        if (frame != null) {
            if (frame.width >= width && frame.height >= height) return frame
            frame.recycle()
        }
    }
    return requireNotNull(getFrameAtTime(timeUs, option))
}

/** 接管临时帧，仅保留目标大小的居中可见区域。 */
internal fun Bitmap.takeDepthCover(w: Int, h: Int): Bitmap {
    if (width == w && height == h) return this
    try {
        val factor = maxOf(w.toFloat() / width, h.toFloat() / height)
        val transform = Matrix().apply {
            setScale(factor, factor)
            postTranslate((w - width * factor) / 2f, (h - height * factor) / 2f)
        }
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        Canvas(out).drawBitmap(this, transform, Paint(Paint.FILTER_BITMAP_FLAG))
        return out
    } finally {
        recycle()
    }
}
