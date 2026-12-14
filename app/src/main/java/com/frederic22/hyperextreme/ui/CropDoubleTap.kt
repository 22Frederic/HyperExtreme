package com.frederic22.hyperextreme.ui

import androidx.compose.animation.core.EaseInOut
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.IntSize
import com.frederic22.hyperextreme.spatial.SpatialCrop
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/** 与手势层同生命周期。拖动、捏合、重置和离开页面都从当下帧接管。 */
internal class CropDoubleTap {
    private var animation: Job? = null
    private var target = SpatialCrop.ZOOM_MIN

    fun cancel() {
        animation?.cancel()
        animation = null
    }

    fun modifier(
        geometry: Any?,
        current: () -> SpatialCrop.Crop,
        apply: (SpatialCrop.Crop, IntSize, Float, Float, Float) -> Unit,
    ): Modifier = Modifier.pointerInput(geometry) {
        if (geometry == null) return@pointerInput
        coroutineScope {
            detectTapGestures(onDoubleTap = { point ->
                val box = size
                if (box.width <= 0 || box.height <= 0) return@detectTapGestures
                val start = current()
                val reverse = if (animation?.isActive == true) target == SpatialCrop.ZOOM_MAX
                    else start.zoom >= SpatialCrop.ZOOM_MAX - 0.001f
                cancel()
                target = if (reverse) SpatialCrop.ZOOM_MIN else SpatialCrop.ZOOM_MAX
                val dx = point.x - box.width / 2f
                val dy = point.y - box.height / 2f
                animation = launch {
                    animate(start.zoom, target, animationSpec = tween(200, easing = EaseInOut)) { zoom, _ ->
                        apply(start, box, dx, dy, zoom)
                    }
                }
            })
        }
    }
}

/** 以同一原始坐标计算每一帧，碰边后由各取景页按自己的可见范围夹紧。 */
internal fun SpatialCrop.Crop.zoomAt(
    zoomTo: Float, dx: Float, dy: Float, baseWidth: Float, baseHeight: Float,
): SpatialCrop.Crop {
    val delta = 1f / zoom - 1f / zoomTo
    return copy(cx = cx + dx / baseWidth * delta, cy = cy + dy / baseHeight * delta, zoom = zoomTo)
}
