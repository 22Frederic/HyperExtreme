package com.frederic22.hyperextreme.hook

import android.animation.ValueAnimator
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.database.ContentObserver
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.UserManager
import android.provider.Settings
import android.view.SurfaceControl
import android.view.View
import android.view.WindowInsets
import com.frederic22.hyperextreme.data.MaskProvider
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.lang.ref.WeakReference
import java.util.IdentityHashMap
import java.util.concurrent.Executors

/** 导航窗口只负责原条绘制。跟随层是应用任务下的独立圆角颜色层。 */
internal object HandleFollow {
    private class Pill(val view: WeakReference<View>, val box: Rect, val radius: Float, val color: Int, val alpha: Float)
    private class Copy(val layer: SurfaceControl, val pill: Pill, val frozen: Boolean) {
        var alpha = 0f
        var ready = false
        var hold = false
        var appFade: ValueAnimator? = null
        var crossStart = 0f
        var color = pill.color
        var opacity = pill.alpha
    }
    private val main = Handler(Looper.getMainLooper())
    private val reads = Executors.newSingleThreadExecutor { Thread(it, "HandlePrefs").apply { isDaemon = true } }
    private val copies = IdentityHashMap<SurfaceControl, Copy>()
    @Volatile private var sample: Pill? = null
    @Volatile private var enabled = false
    @Volatile private var hideHome = false
    private var hook: XposedInterface.HookHandle? = null
    private var revision = 0
    private var originalAlpha = 1f
    private var reveal: ValueAnimator? = null

    // 镜像淡完后原条渐显。释放副本时保留已经开始的渐变，反向手势立即打断。
    private fun setOriginal(target: Float, fadeIn: Boolean = false) {
        if (fadeIn && reveal?.isRunning == true) return
        reveal?.cancel()
        reveal = null
        if (!fadeIn || (hideHome && home) || originalAlpha == target) {
            originalAlpha = target
            return
        }
        reveal = ValueAnimator.ofFloat(originalAlpha, target).apply {
            duration = BarFollowMirror.OPEN_FINISH_MS
            addUpdateListener {
                originalAlpha = it.animatedValue as Float
                sample?.view?.get()?.invalidate()
            }
            start()
        }
    }

    private var home = false
    private var inTransition = false
    private var remaining = 60
    private fun log(msg: String) {
        if (remaining-- > 0) HookRuntime.log("HX_HANDLE $msg")
    }

    private fun allowed(ctx: Context) = runCatching {
        Settings.Secure.getInt(ctx.contentResolver, "navigation_mode", -1) == 2 &&
            Settings.Global.getInt(ctx.contentResolver, "hide_gesture_line", 1) == 0
    }.getOrDefault(false)

    fun install(module: XposedModule, loader: ClassLoader) {
        fun register() {
            val ctx = HookRuntime.appContext()
            if (ctx == null) {
                main.postDelayed({ register() }, 500)
                return
            }
            log("监听系统手势设置及模块开关")
            val resolver = ctx.contentResolver
            val uri = MaskProvider.configUri()
            fun refresh() {
                val rev = ++revision
                if (!allowed(ctx)) {
                    stop()
                    return
                }
                if (ctx.getSystemService(UserManager::class.java)?.isUserUnlocked == false) return
                reads.execute {
                    val config = runCatching {
                        resolver.call(uri, MaskProvider.METHOD_DYNAMIC, null, null)
                    }.onFailure(::failure).getOrNull()
                    main.post {
                        if (rev != revision) return@post
                        if (config == null) {
                            main.postDelayed({ if (rev == revision) refresh() }, 3000)
                            return@post
                        }
                        if (!config.getBoolean(MaskProvider.KEY_HANDLE_FOLLOW) || !allowed(ctx)) {
                            stop()
                            return@post
                        }
                        runCatching {
                            hideHome = config.getBoolean(MaskProvider.KEY_HANDLE_HIDE_HOME)
                            if (hook == null) start(module, loader)
                            enabled = true
                            foreground()
                            sample?.view?.get()?.invalidate()
                            log("已启用 hideHome=$hideHome")
                        }.onFailure(::failure)
                    }
                }
            }
            val observer = object : ContentObserver(main) {
                override fun onChange(selfChange: Boolean) = refresh()
            }
            resolver.registerContentObserver(Settings.Secure.getUriFor("navigation_mode"), false, observer)
            resolver.registerContentObserver(Settings.Global.getUriFor("hide_gesture_line"), false, observer)
            resolver.registerContentObserver(uri.buildUpon().appendPath(MaskProvider.KEY_HANDLE_FOLLOW).build(), false, observer)
            if (ctx.getSystemService(UserManager::class.java)?.isUserUnlocked == false) {
                ctx.registerReceiver(object : BroadcastReceiver() {
                    override fun onReceive(context: Context, intent: Intent) {
                        context.unregisterReceiver(this)
                        refresh()
                    }
                }, IntentFilter(Intent.ACTION_USER_UNLOCKED), Context.RECEIVER_NOT_EXPORTED)
            }
            ForegroundGate.addListener { foreground() }
            refresh()
        }
        main.post { runCatching { register() }.onFailure(::failure) }
    }

    fun foreground() {
        if (enabled && !inTransition) updateHome(ForegroundGate.zone == ForegroundGate.HOME || ForegroundGate.recents)
    }

    fun available() = enabled && sample?.let { valid(it) } == true

    private fun updateHome(value: Boolean) {
        if (home == value) return
        home = value
        sample?.view?.get()?.invalidate()
    }

    fun gesture(state: Int) {
        if (!enabled) return
        val isHome = when (state) {
            0, 1, 15 -> true
            2, 7, 9, 13 -> false
            else -> return
        }
        main.post { if (enabled && inTransition) updateHome(isHome) }
    }

    @Synchronized private fun stop() {
        if (hook == null && !enabled) return
        enabled = false
        inTransition = false
        setOriginal(1f)
        val v = sample?.view?.get()
        sample = null
        runCatching { hook?.unhook() }.onFailure(::failure)
        hook = null
        val old = copies.values.toList()
        copies.clear()
        removeLayers(old, v)
        v?.invalidate()
        log("已卸载原条 Hook")
    }

    private fun start(module: XposedModule, loader: ClassLoader) {
        val base = "com.android.systemui.navigationbar."
        val controller = loader.loadClass(base + "HomeHandleVisibilityController")
        val instance = controller.getDeclaredField("instance").apply { isAccessible = true }
        val info = controller.getMethod("getHomeHandleInfo")
        val handle = controller.getMethod("getHomeHandleView")
        val type = info.returnType
        val box = type.getField("bounds")
        val radius = type.getField("cornerRadius")
        val color = type.getField("color")
        val alpha = type.getField("alpha")
        val draw = loader.loadClass(base + "gestural.NavigationHandle").getDeclaredMethod("onDraw", Canvas::class.java)
        hook = module.hook(draw).intercept(object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val v = chain.thisObject as? View ?: return chain.proceed()
                if (!enabled || Looper.myLooper() != Looper.getMainLooper() || v.display?.displayId != 0)
                    return chain.proceed()
                val p = runCatching {
                    val owner = instance.get(null) ?: return@runCatching null
                    if (handle.invoke(owner) !== v) return@runCatching null
                    val data = info.invoke(owner) ?: return@runCatching null
                    Pill(WeakReference(v), Rect(box.get(data) as Rect), radius.getFloat(data),
                        color.getInt(data), alpha.getFloat(data))
                }.onFailure(::failure).getOrNull() ?: return chain.proceed()
                if (sample?.view?.get() !== v) log("原条 bounds=${p.box} radius=${p.radius} alpha=${p.alpha}")
                sample = p
                val factor = when {
                    !valid(p) -> 1f
                    hideHome && home -> 0f
                    else -> originalAlpha
                }
                if (inTransition) refreshColor(p)
                if (factor >= 1f) return chain.proceed()
                val canvas = chain.getArg(0) as Canvas
                val checkpoint = if (factor <= 0f) canvas.save().also { canvas.clipRect(0, 0, 0, 0) }
                    else canvas.saveLayerAlpha(0f, 0f, v.width.toFloat(), v.height.toFloat(), (255 * factor).toInt())
                return try { chain.proceed() } finally { canvas.restoreToCount(checkpoint) }
            }
        })
        runCatching { (instance.get(null)?.let { handle.invoke(it) } as? View)?.invalidate() }
    }

    private fun valid(p: Pill): Boolean {
        val v = p.view.get() ?: return false
        val dm = v.resources.displayMetrics
        return v.isAttachedToWindow && v.isShown && v.windowVisibility == View.VISIBLE && v.alpha > 0f &&
            v.resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT &&
            !p.box.isEmpty && p.box.bottom <= dm.heightPixels && p.box.top > dm.heightPixels / 2 &&
            p.radius > 0 && p.alpha > 0 && v.rootWindowInsets?.isVisible(WindowInsets.Type.ime()) != true
    }

    @Synchronized fun attach(tx: Any, key: SurfaceControl, parent: SurfaceControl, frozen: Boolean) {
        if (!enabled || (frozen && (hideHome || copies.isEmpty()))) return
        val pill = sample ?: return log("无原条采样")
        if (!valid(pill)) return log("跳过隐藏、键盘、横屏或非手势模式")
        val builder = SurfaceControl.Builder().setName(if (frozen) "HX_HANDLE_HOME" else "HX_HANDLE_APP")
        builder.javaClass.getMethod("setColorLayer").invoke(builder)
        val layer = builder.build()
        try {
            val t = tx as SurfaceControl.Transaction
            val r = pill.box
            t.reparent(layer, parent)
            t.setPosition(layer, r.left.toFloat(), r.top.toFloat())
            t.setLayer(layer, Int.MAX_VALUE - 1)
            color(t, layer, pill.color)
            t.javaClass.getMethod("setCrop", SurfaceControl::class.java, Rect::class.java)
                .invoke(t, layer, Rect(0, 0, r.width(), r.height()))
            t.javaClass.getMethod("setCornerRadius", SurfaceControl::class.java, Float::class.javaPrimitiveType)
                .invoke(t, layer, pill.radius)
            t.setAlpha(layer, 0f)
            t.setVisibility(layer, false)
            copies[key] = Copy(layer, pill, frozen)
        } catch (e: Throwable) {
            layer.release()
            throw e
        }
    }


    private fun color(t: SurfaceControl.Transaction, layer: SurfaceControl, c: Int) {
        t.javaClass.getMethod("setColor", SurfaceControl::class.java, FloatArray::class.java)
            .invoke(t, layer, floatArrayOf(Color.red(c)/255f, Color.green(c)/255f, Color.blue(c)/255f))
    }

    // 与导航窗口下一次绘制一起提交，避免半透明的原条与副本同时出现。
    private fun submit(t: SurfaceControl.Transaction, v: View?) {
        if (v != null && v.isAttachedToWindow && v.isShown && v.isHardwareAccelerated) {
            v.invalidate()
            if (runCatching { v.rootSurfaceControl?.applyTransactionOnDraw(t) }.getOrNull() == true) return
        }
        t.apply()
    }

    private fun removeLayers(old: List<Copy>, v: View?) {
        if (old.isEmpty()) return
        runCatching {
            SurfaceControl.Transaction().use { t ->
                for (copy in old) t.reparent(copy.layer, null)
                submit(t, v)
            }
        }.onFailure(::failure)
        old.forEach { it.layer.release() }
    }

    @Synchronized fun mounted(key: SurfaceControl, shrinking: Boolean, crossFade: Boolean, immediate: Boolean) {
        val app = copies[key] ?: return
        if (crossFade && immediate) app.alpha = 0f
        main.post {
            synchronized(this) {
                if (copies[key] !== app) return@post
                val v = app.pill.view.get() ?: return@post
                runCatching {
                    if (!valid(app.pill)) return@post
                    SurfaceControl.Transaction().use { t ->
                        for (c in copies.values) {
                            if (c.ready) continue
                            t.setVisibility(c.layer, true)
                            t.setAlpha(c.layer, c.alpha * c.opacity)
                            c.ready = true
                        }
                        submit(t, v)
                    }
                    if (crossFade && !hideHome) app.crossStart = originalAlpha
                    setOriginal(app.crossStart * (1f - app.alpha))
                    home = shrinking
                    inTransition = true
                    if (crossFade && immediate) returnToApp(key)
                }.onFailure(::failure)
            }
        }
    }

    @Synchronized private fun refreshColor(p: Pill) {
        runCatching {
            for (c in copies.values) {
                if (!c.ready || c.frozen || (c.color == p.color && c.opacity == p.alpha)) continue
                SurfaceControl.Transaction().use { t ->
                    color(t, c.layer, p.color)
                    t.setAlpha(c.layer, c.alpha * p.alpha)
                    t.apply()
                }
                c.color = p.color
                c.opacity = p.alpha
            }
        }.onFailure(::failure)
    }

    // 多任务复用收缩会话时状态栏直接恢复。提示线从当前透明度独立淡入。
    @Synchronized fun returnToApp(key: SurfaceControl) {
        val c = copies[key] ?: return
        if (c.appFade != null) return
        if (c.alpha >= 1f) return
        val animator = ValueAnimator.ofFloat(c.alpha, 1f)
        c.appFade = animator
        main.post {
            synchronized(this) {
                if (copies[key] !== c || c.appFade !== animator) return@post
                c.crossStart = if (hideHome) 0f else originalAlpha
                updateHome(false)
                setOriginal(c.crossStart)
                sample?.view?.get()?.invalidate()
                animator.duration = BarFollowMirror.START_FADE_MS
                animator.addUpdateListener { frame ->
                    synchronized(this) {
                        if (copies[key] !== c || c.appFade !== frame) {
                            frame.cancel()
                            return@addUpdateListener
                        }
                        c.alpha = frame.animatedValue as Float
                        setOriginal(c.crossStart * (1f - frame.animatedFraction))
                        sample?.view?.get()?.invalidate()
                        if (c.ready) runCatching {
                            SurfaceControl.Transaction().use { t ->
                                t.setAlpha(c.layer, c.alpha * c.opacity)
                                t.apply()
                            }
                        }.onFailure(::failure)
                        if (c.alpha >= 1f) {
                            c.appFade = null
                            c.crossStart = 0f
                        }
                    }
                }
                animator.start()
            }
        }
    }

    @Synchronized fun finishing(key: SurfaceControl?, shrinking: Boolean) {
        val c = copies[key] ?: return
        c.hold = !shrinking && (c.alpha > 0.99f || c.appFade != null)
        main.post { if (copiesContain(c)) updateHome(shrinking) }
    }

    @Synchronized private fun copiesContain(c: Copy) = copies.containsValue(c)

    @Synchronized fun alpha(tx: Any, key: SurfaceControl, value: Float) {
        val c = copies[key] ?: return
        if (c.hold || (c.appFade != null && value == 1f)) return
        if (c.appFade != null || value < c.alpha) c.crossStart = 0f
        c.appFade = null
        val wasVisible = c.alpha > 0f
        c.alpha = value
        if (!c.frozen && (c.crossStart > 0f || wasVisible != (value > 0f))) main.post {
            if (inTransition && copiesContain(c)) {
                if (home && c.alpha <= 0f) setOriginal(1f, fadeIn = true)
                else if (c.appFade == null) setOriginal(c.crossStart * (1f - c.alpha))
                sample?.view?.get()?.invalidate()
            }
        }
        if (c.ready) (tx as SurfaceControl.Transaction).setAlpha(c.layer, value * c.opacity)
    }

    @Synchronized fun reparent(tx: Any, key: SurfaceControl, parent: SurfaceControl?) {
        val c = copies[key] ?: return
        if (parent != null) (tx as SurfaceControl.Transaction).reparent(c.layer, parent)
    }

    @Synchronized fun release(key: SurfaceControl) {
        val c = copies.remove(key) ?: return
        main.post {
            synchronized(this) {
                val v = sample?.view?.get()
                if (copies.isEmpty()) {
                    inTransition = false
                    val returningHome = home
                    foreground()
                    val continueFade = c.appFade != null && !returningHome
                    if (continueFade) setOriginal((originalAlpha + c.alpha).coerceAtMost(1f))
                    setOriginal(1f, fadeIn = continueFade || returningHome || home)
                    v?.invalidate()
                }
                removeLayers(listOf(c), v)
            }
        }
    }

    fun failure(e: Throwable) = log("跟随失败 $e")
}
