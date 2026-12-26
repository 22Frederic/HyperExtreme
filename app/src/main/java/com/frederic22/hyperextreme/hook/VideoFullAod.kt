package com.frederic22.hyperextreme.hook

import android.database.ContentObserver
import android.graphics.RenderEffect
import android.graphics.Shader
import android.os.Handler
import android.os.Looper
import android.view.TextureView
import com.frederic22.hyperextreme.data.MaskProvider
import io.github.libxposed.api.XposedInterface
import java.lang.ref.WeakReference

internal object VideoFullAod {
    private var manager = WeakReference<Any>(null)
    private var observing = false
    private var allowed = false
    private var active: () -> Boolean = { false }

    fun install(module: HookEntry, loader: ClassLoader) {
        val cls = loader.loadClass("com.android.keyguard.fullaod.MiuiFullAodManager")
        val update = cls.getDeclaredMethod("updateSettings")
        val depth = cls.getField("isVideoDepthEnable")
        val playback = cls.getField("isSupportPlayBack")
        val dozing = cls.getField("isDozing")
        val full = cls.getMethod("fullAodEnable")
        active = {
            manager.get()?.let { depth.getBoolean(it) && full.invoke(it) == true } == true
        }
        module.hook(update).intercept(object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val host = chain.thisObject ?: return chain.proceed()
                manager = WeakReference(host)
                runCatching {
                    if (!observing) HookRuntime.appContext()?.contentResolver?.let { resolver ->
                        val uri = MaskProvider.configUri().buildUpon().appendPath("video_full_aod").build()
                        resolver.registerContentObserver(uri, false, object : ContentObserver(Handler(Looper.getMainLooper())) {
                            override fun onChange(selfChange: Boolean) {
                                runCatching {
                                    DynamicWallpaperHooks.videoFullAod(true)
                                    manager.get()?.let { update.invoke(it) }
                                }.onFailure { HookRuntime.log("视频景深：刷新 AOD 资格失败 $it") }
                            }
                        })
                        observing = true
                    }
                }.onFailure { HookRuntime.log("视频景深：监听开关失败 $it") }
                val changed = runCatching {
                    allowed = depth.getBoolean(host) && DynamicWallpaperHooks.videoFullAod()
                    if (allowed && !playback.getBoolean(host)) {
                        playback.setBoolean(host, true)
                        true
                    } else false
                }.getOrDefault(false)
                try {
                    if (changed) HookRuntime.log("视频景深：放行全屏 AOD")
                    return chain.proceed()
                } finally {
                    if (changed) runCatching { playback.setBoolean(host, false) }
                }
            }
        })
        // 此无参方法固定向壁纸服务发送位置 0。只过滤息屏中的请求。
        val wallpaper = loader.loadClass("com.android.keyguard.wallpaper.MiuiKeyguardWallPaperManager")
        module.hook(wallpaper.getDeclaredMethod("updateVideoWallpaperFrame")).intercept(object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                if (allowed && runCatching { active() && dozing.getBoolean(manager.get()) }.getOrDefault(false)) {
                    HookRuntime.log("视频景深：全屏 AOD 保留暂停帧")
                    return null
                }
                return chain.proceed()
            }
        })
    }

    private var holder = WeakReference<Any>(null)
    private var radius = 0
    private var render: ((Any, Int) -> Unit)? = null

    fun installBlur(module: HookEntry, loader: ClassLoader) {
        val cls = loader.loadClass("com.miui.keyguard.VideoDepthSurfaceHolder")
        val background = cls.getField("backgroundTextureView")
        val black = cls.getField("blackStatusEffect")
        val dim = cls.getField("dimBlurEffect")
        render = { host, px ->
            val view = background.get(host) as? TextureView
            if (view != null) {
                // 按小米 updateRenderEffect 的顺序还原原生链，只给背景追加模糊。
                val a = black.get(host) as? RenderEffect
                val b = dim.get(host) as? RenderEffect
                val base = if (a != null && b != null) RenderEffect.createChainEffect(a, b) else a ?: b
                val blur = if (px > 0) RenderEffect.createBlurEffect(px.toFloat(), px.toFloat(), Shader.TileMode.CLAMP) else null
                view.setRenderEffect(if (blur != null && base != null) RenderEffect.createChainEffect(blur, base) else blur ?: base)
            }
        }
        val capture = object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val result = chain.proceed()
                chain.thisObject?.let {
                    holder = WeakReference(it)
                    if (radius > 0) runCatching { render?.invoke(it, radius) }
                }
                return result
            }
        }
        cls.declaredConstructors.forEach { module.hook(it).intercept(capture) }
        module.hook(cls.getDeclaredMethod("updateRenderEffect")).intercept(capture)
    }

    fun blur(px: Int) {
        runCatching {
            val next = if (px > 0 && active()) px else 0
            if (next == radius) return
            radius = next
            holder.get()?.let {
                render?.invoke(it, next)
                HookRuntime.log("视频景深：背景模糊 $next")
            }
        }.onFailure { HookRuntime.log("视频景深：背景模糊失败 $it") }
    }
}
