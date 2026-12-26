package com.frederic22.hyperextreme.data

import com.frederic22.hyperextreme.R
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.Toast
import java.util.concurrent.Executors

/** 三条 LSPosed 壁纸共用的持久关闭入口和属性发布顺序。 */
internal object HookWallpaperControl {
    enum class Chain(val stopProperty: String, val label: String, val labelRes: Int) {
        SPATIAL("debug.hyperextreme.spatial_stop", "空间壁纸", R.string.spatial),
        RASTER("debug.hyperextreme.raster_stop", "光栅壁纸", R.string.raster),
        ALIVE("debug.hyperextreme.alive_stop", "Alive壁纸", R.string.alive),
    }

    private val publisher = Executors.newSingleThreadExecutor { r ->
        Thread(r, "WallpaperFlags").apply { isDaemon = true }
    }
    private var stopSequence = 0L

    fun publish(block: () -> Unit) {
        publisher.execute(block)
    }

    /** 属性短暂从关又变回开时，SystemUI 依然能看到上一轮关闭。仅在 publisher 线程生成。 */
    fun stopCommand(chain: Chain): String =
        "setprop ${chain.stopProperty} ${SystemClock.elapsedRealtimeNanos()}-${++stopSequence}; "

    @Synchronized
    fun checkDesktopWallpaper(ctx: Context, chain: Chain, currentId: Int, generation: Long) {
        if (currentId <= 0) return
        val prefs = MaskPrefs(ctx)
        if (generation != prefs.hookWallpaperGeneration(chain)) return
        val active = when (chain) {
            Chain.SPATIAL -> prefs.spatialActive
            Chain.RASTER -> prefs.rasterActiveId.isNotEmpty()
            Chain.ALIVE -> prefs.aliveActiveId.isNotEmpty()
        }
        if (!active) return
        val previousId = prefs.desktopWallpaperId(chain)
        if (previousId == 0) {
            prefs.setDesktopWallpaperId(chain, currentId)
        } else if (previousId != currentId) {
            disable(ctx, chain, ctx.getString(R.string.desktop_changed, ctx.getString(chain.labelRes)), generation,
                "桌面壁纸 ID $previousId → $currentId")
        }
    }

    @Synchronized
    fun disable(ctx: Context, chain: Chain, toastText: String?, expectedGeneration: Long? = null, reason: String? = null): Boolean {
        val app = ctx.applicationContext ?: ctx
        val prefs = MaskPrefs(app)
        val generation = prefs.hookWallpaperGeneration(chain)
        if (expectedGeneration != null && expectedGeneration != generation) return false
        when (chain) {
            Chain.SPATIAL -> {
                if (!prefs.spatialActive) return false
                prefs.setSpatialActive(null)
                prefs.setSpatialWallpaperFp("")
                SpatialFlag.push(false, null, prefs.spatialScope, prefs.spatialLockDepth)
            }
            Chain.RASTER -> {
                if (prefs.rasterActiveId.isEmpty()) return false
                prefs.setRasterActiveId(null)
                prefs.setRasterWallpaperFp("")
                RasterFlag.push(false, null, prefs.rasterScope)
            }
            Chain.ALIVE -> {
                if (prefs.aliveActiveId.isEmpty()) return false
                prefs.setAliveActiveId(null)
                prefs.setAliveWallpaperFp("")
                AliveFlag.push(false, null)
            }
        }
        RunLog.append(app, "壁纸取消应用", listOf(
            "壁纸=${chain.label} 代次=$generation 原因=${reason ?: toastText ?: "页面操作"}",
        ))
        if (toastText != null) {
            Handler(Looper.getMainLooper()).post {
                Toast.makeText(app, toastText, Toast.LENGTH_LONG).show()
            }
        }
        return true
    }

    /** 排在三条关闭指令后面，避免重启先于 setprop。 */
    suspend fun awaitPublished() {
        val done = kotlinx.coroutines.CompletableDeferred<Unit>()
        publish { done.complete(Unit) }
        done.await()
    }
}
