package com.frederic22.hyperextreme.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Point
import android.graphics.RectF
import android.hardware.display.DisplayManager
import android.util.Size
import android.view.Display
import com.frederic22.hyperextreme.spatial.SpatialCrop
import org.json.JSONObject
import kotlin.math.max
import kotlin.math.roundToInt

/** 平面取景以铺满屏幕为基准，中心坐标始终相对于整张原图。 */
internal object AliveCrop {
    // 留光第 0 帧的 G 通道，单位为 720 方形遮罩画布像素。
    const val PAPER_WIDTH = 324f
    const val PAPER_HEIGHT = 300f
    const val PAPER_CENTER_Y = 348f / 720f
    const val PAPER_RADIUS = 10f / PAPER_WIDTH
    const val PAPER_ASPECT = PAPER_WIDTH / PAPER_HEIGHT

    /** 从遮罩画布到原图的固定仿射映射。展开时只改变窗口，绝不按逐帧窗口高度重新 cover。 */
    fun paperTransform(crop: SpatialCrop.Crop, width: Int, height: Int, uv: FloatArray) {
        val rect = placement(crop, width.toFloat(), height.toFloat(), PAPER_WIDTH, PAPER_HEIGHT)
        uv[0] = (PAPER_WIDTH * .5f - rect.left) / rect.width()
        uv[1] = (PAPER_HEIGHT * .5f - rect.top) / rect.height()
        uv[2] = 720f / rect.width()
        uv[3] = 720f / rect.height()
    }

    /** 把旧版屏幕纹理上的照片窗口反算到原图坐标。超出手势范围的旧构图取最接近值。 */
    fun legacyPaperCrop(old: SpatialCrop.Crop, screen: Size, w: Float, h: Float): SpatialCrop.Crop {
        val sw = screen.width.toFloat()
        val sh = screen.height.toFloat()
        val c = clamp(old, w, h, sw, sh)
        val scale = max(sw / w, sh / h) * c.zoom
        val zoom = scale * 720f / sh / max(PAPER_WIDTH / w, PAPER_HEIGHT / h)
        return clamp(c.copy(
            cy = c.cy + (PAPER_CENTER_Y - 0.5f) * sh / (scale * h),
            zoom = zoom.coerceIn(SpatialCrop.ZOOM_MIN, SpatialCrop.ZOOM_MAX),
        ), w, h, PAPER_WIDTH, PAPER_HEIGHT)
    }

    @Suppress("DEPRECATION")
    fun screenSize(ctx: Context): Size {
        // 默认显示屏的完整逻辑尺寸，包含系统栏，跟随系统分辨率设置。
        val display = ctx.getSystemService(DisplayManager::class.java)
            ?.getDisplay(Display.DEFAULT_DISPLAY)
        val size = Point()
        display?.getRealSize(size)
        if (size.x <= 0 || size.y <= 0) {
            val dm = ctx.resources.displayMetrics
            size.set(dm.widthPixels, dm.heightPixels)
        }
        // 横屏重启 SystemUI 时仍按屏幕自然方向建层。物理模式只用于判断方向。
        val landscape = display?.mode?.let { it.physicalWidth > it.physicalHeight } ?: false
        return if ((size.x > size.y) == landscape) Size(size.x, size.y) else Size(size.y, size.x)
    }

    fun encode(crop: SpatialCrop.Crop): FloatArray =
        floatArrayOf(crop.cx, crop.cy, crop.zoom)

    fun decode(values: FloatArray?): SpatialCrop.Crop {
        if (values == null || values.size != 3 || values.any { !it.isFinite() }) return SpatialCrop.DEFAULT
        return SpatialCrop.clamp(SpatialCrop.Crop(values[0], values[1], values[2]))
    }

    fun read(meta: JSONObject?, key: String): SpatialCrop.Crop {
        val values = meta?.optJSONArray(key) ?: return SpatialCrop.DEFAULT
        return decode(FloatArray(3) { values.optDouble(it).toFloat() })
    }

    fun clamp(crop: SpatialCrop.Crop, srcW: Float, srcH: Float, outW: Float, outH: Float): SpatialCrop.Crop {
        val scale = max(outW / srcW, outH / srcH) * crop.zoom
        return SpatialCrop.clampHalf(crop, outW / (2f * srcW * scale), outH / (2f * srcH * scale))
    }

    fun placement(crop: SpatialCrop.Crop, srcW: Float, srcH: Float, outW: Float, outH: Float): RectF {
        val c = clamp(crop, srcW, srcH, outW, outH)
        val scale = max(outW / srcW, outH / srcH) * c.zoom
        val w = srcW * scale
        val h = srcH * scale
        val left = outW / 2f - c.cx * w
        val top = outH / 2f - c.cy * h
        return RectF(left, top, left + w, top + h)
    }

    /** 保留 alpha。返回值可能就是原图，回收由调用方负责。 */
    fun render(src: Bitmap, crop: SpatialCrop.Crop, w: Int, h: Int): Bitmap {
        if (crop == SpatialCrop.DEFAULT && src.width == w && src.height == h) return src
        val dst = placement(crop, src.width.toFloat(), src.height.toFloat(), w.toFloat(), h.toFloat())
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { out ->
            Canvas(out).drawBitmap(src, null, dst, Paint(Paint.FILTER_BITMAP_FLAG))
        }
    }

    fun preview(src: Bitmap, crop: SpatialCrop.Crop, screen: Size, width: Int): Bitmap =
        render(src, crop, width, (width * screen.height.toFloat() / screen.width).roundToInt())

    data class Applied(
        val aod: SpatialCrop.Crop,
        val lock: SpatialCrop.Crop,
        val desktop: SpatialCrop.Crop,
        val followLock: Boolean,
        val desktopBlur: Boolean,
    )

    fun readApplied(ctx: Context, id: String): Applied {
        val result = runCatching {
            ctx.contentResolver.call(MaskProvider.configUri(), MaskProvider.METHOD_ALIVE_CROP, id, null)
        }.getOrNull()
        return Applied(
            aod = decode(result?.getFloatArray("aodCrop")),
            lock = decode(result?.getFloatArray("lockCrop")),
            desktop = decode(result?.getFloatArray("desktopCrop")),
            followLock = result?.getBoolean("followLock") == true,
            desktopBlur = result?.getBoolean("desktopBlur") == true,
        )
    }
}
