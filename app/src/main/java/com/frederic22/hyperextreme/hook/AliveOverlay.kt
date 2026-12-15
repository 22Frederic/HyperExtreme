package com.frederic22.hyperextreme.hook

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.SurfaceTexture
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.ViewTreeObserver
import java.util.concurrent.atomic.AtomicLong
import android.view.View
import android.view.TextureView
import android.view.ViewGroup
import com.frederic22.hyperextreme.data.AliveCrop
import com.frederic22.hyperextreme.data.AliveFlag

/**
 * 六款 Alive 共用透明 TextureView。GL 线程从同一帧的背景纹理绘制主体，
 * View 负责锁屏层级、可见性和解锁淡出。每个 SurfaceTexture 独立管理提交序号。
 */
internal object AliveOverlay {

    private const val AUTHORITY = "com.frederic22.hyperextreme.provider"
    private const val ID_DEDUCTED = "deducted_image_view"
    private const val SYSTEMUI_PKG = "com.android.systemui"

    /** 解锁淡出时长，与空间壁纸的主体退场一致。 */
    private const val UNLOCK_FADE_MS = 40L

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val logged = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    private fun logOnce(tag: String): Boolean = logged.putIfAbsent(tag, true) == null

    private var deductedId = 0

    /** 我们自己的主体 View（插在 `keyguard_foreground_layer` 的 index 0）。 */
    @Volatile private var view: SubjectView? = null
    @Volatile private var installedKey = ""

    /** 解锁淡出进行中：这期间不再让渲染器推 alpha（但几何照推）。 */
    @Volatile private var fading = false

    /**
     * 锁屏态主体该用的缩放：**跟壁纸 leash 的预放大同步**（照 `SpatialOverlay` / `RasterOverlay`）。
     *
     * ## 为什么会有 5%
     *
     * 只有「AOD 与锁屏样式相同」（`miuiFullAodManager.fullAodEnable()`）这一种模式下，系统才会
     * 在锁屏态给壁纸 leash 常驻 `setMatrix(1.05)`（`linkageViewAnim` 的 `f = 1.05f`）。
     * 我们的 GL 两份（`he-alive-lock` / `he-alive-desk`）是那条 leash 的**子层** ⇒ 跟着放大 5%；
     * 而本 View 挂在 `keyguardForegroundLayer`（SystemUI 窗口内）⇒ **不吃 leash 矩阵**。
     * 两者就差 5%，视觉上正是「主体比背景小 0.05、轮廓对不齐」（2026-11-09 用户报的）。
     *
     * 自定义 AOD 模式下系统从不调 `doWallpaperScaleAnim` ⇒ leash 就是 1.0，这里也必须 1.0
     * （写死 1.05 会反向多放大，空间壁纸 2026-10-30 踩过）。
     *
     * 值由 `SpatialForegroundHider.syncLeashScale()` 在每次锁屏视图更新时下发；未确认前按 1.0。
     */
    @Volatile private var leashScale = 1f

    /**
     * 主体层**当前应有的 alpha**（渲染器每帧推、解锁淡出推 0、回锁屏推 1）。
     *
     * 单独存一份是为了 [attach]：`View` 的 `alpha` 默认是 **1**，前景层每次重建
     * 我们都会 new 一个新的 `SubjectView`（真机日志里一晚上插了十几次），
     * 新的那份在渲染器下一帧推值之前就是「完全不透明」—— 桌面→AOD 那一瞬
     * 主体会冒出来一下（2026-11-09 用户报的「还能看见主体层」）。
     * 出生就按这个值设，别再依赖「下一帧会推下来」。
     */
    @Volatile private var curAlpha = 1f

    /** 上一帧推过的值（变化超过阈值才投递主线程，避免 60fps 刷爆消息队列）。 */


    // ── 被我们摘下来的系统主体（照抄 RasterOverlay 的四个字段） ──
    private var systemSubject: View? = null
    private var systemSubjectParent: ViewGroup? = null
    private var systemSubjectIndex = 0
    private var systemSubjectVisibility = View.VISIBLE

    private fun resolveId(ctx: Context) {
        if (deductedId != 0) return
        runCatching {
            deductedId = ctx.resources.getIdentifier(ID_DEDUCTED, "id", SYSTEMUI_PKG)
            HookRuntime.log("ALIVE 景深 id 解析 ⇒ 系统主体视图=$deductedId")
        }
    }

    /**
     * 由 `SpatialForegroundHider` 在 `updateKeyguardElementsVisibility()` 之后调用。
     *
     * 幂等：host / key 没变就直接返回；变了才重建。系统每次状态变化都会走到 ⇒ 天然自愈。
     */
    fun ensure(host: ViewGroup) {
        // ⚠️ 必须同时看开关（2026-11-14 真机发现）：只看 KEY 的话，Alive 关掉之后
        // `alive_key` 还留在属性里（关闭时只把 active 置 0），这里会继续把系统景深主体
        // 摘掉、把我们的主体插进 `keyguard_foreground_layer` —— 日志里
        // `ALIVE 景深 已摘掉系统主体` 在 active=0 时还在刷，屏幕上就是"关了还留着东西"。
        if (HookRuntime.systemProperty(AliveFlag.PROP_ACTIVE) != "1") {
            runCatching { onDisabled() }
            return
        }
        // ⚠️ 还要看**渲染器在不在跑**（2026-11-14 真机）：AOD 关掉 / 启动失败时
        // `runningKey == null`，但 active 仍是 1、key 也还在 ⇒ 这里会把**上一帧的
        // 人像位图**继续插在 `keyguard_foreground_layer` 上。用户看到的就是
        // 「Alive 明明没在跑，锁屏上却还有我们的东西」，MC 的封面也会被它压住。
        if (!AliveRenderer.isRunning()) {
            runCatching { onDisabled() }
            return
        }
        val key = HookRuntime.systemProperty(AliveFlag.PROP_KEY)
        if (key.isEmpty()) return
        if (Looper.myLooper() == Looper.getMainLooper()) attach(host, key)
        else mainHandler.post { runCatching { attach(host, key) } }
    }

    /**
     * 把系统那个景深主体**从父容器摘掉**（照抄 `RasterOverlay.detachSystemSubject`）。
     *
     * ⚠️ 不能只设 `INVISIBLE`：系统的 folme 动画会在下一帧把可见性翻回来。必须 `removeView`。
     */
    fun detachSystemSubject(host: ViewGroup): Boolean {
        val held = systemSubject
        if (held != null) {
            if (systemSubjectParent === host) return true
            systemSubject = null
            systemSubjectParent = null
        }
        val ctx = host.context
        resolveId(ctx)
        if (deductedId == 0) return false
        val v = host.rootView.findViewById<View>(deductedId) ?: return false
        val parent = v.parent as? ViewGroup ?: return false
        val idx = parent.indexOfChild(v)
        systemSubjectVisibility = v.visibility
        runCatching { parent.removeView(v) }.onFailure {
            HookRuntime.log("ALIVE 景深 摘系统主体失败：${it.javaClass.simpleName}: ${it.message}")
            return false
        }
        systemSubject = v
        systemSubjectParent = parent
        systemSubjectIndex = idx
        HookRuntime.log("ALIVE 景深 已摘掉系统主体（index=$idx，visibility=$systemSubjectVisibility）")
        return true
    }

    /** 关闭时按原 index 插回系统主体（visibility 恢复原值，之后由系统重算接管）。 */
    private fun restoreSystemSubject() {
        val v = systemSubject ?: return
        val p = systemSubjectParent
        systemSubject = null
        systemSubjectParent = null
        if (p == null) return
        runCatching {
            if (v.parent == null) {
                p.addView(v, systemSubjectIndex.coerceIn(0, p.childCount))
            }
            v.visibility = systemSubjectVisibility
        }.onFailure {
            HookRuntime.log("ALIVE 景深 插回系统主体失败：${it.javaClass.simpleName}: ${it.message}")
        }
    }

    /** 锁屏状态变化后重新检查可见性，必要时向透明窗口提交清空帧。 */
    fun onContentGateChanged() {
        val v = view ?: return
        mainHandler.post { if (view === v) v.layer.requestFrame() }
    }

    /** 自检用（2026-11-22）：插进前景层的那个 View（没建 / 已 detach 就是 null）。 */
    internal fun attachedView(): View? = view?.layer?.takeIf { it.isAttachedToWindow }

    fun onDisabled() {
        if (view == null && installedKey.isEmpty() && systemSubject == null) return
        if (Looper.myLooper() == Looper.getMainLooper()) disabledOnMain()
        else mainHandler.post { runCatching { disabledOnMain() } }
    }

    private fun disabledOnMain() {
        runCatching { detach() }
        runCatching { restoreSystemSubject() }
    }

    /** 建/换我们自己的主体 View（照抄 `RasterOverlay.attach`）。 */
    private fun attach(host: ViewGroup, key: String) {
        val cur = view
        if (cur != null && cur.layer.parent === host && installedKey == key) return
        detach()

        val v = SubjectView(host.context, key)
        runCatching {
            host.addView(
                v.layer,
                0,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
        }.onFailure {
            HookRuntime.log("ALIVE 景深 插入前景层失败：${it.javaClass.simpleName}: ${it.message}")
            return
        }
        view = v
        installedKey = key
        fading = false
        // 出生就带上 leash 预放大与当前 alpha（否则第一次进锁屏会差 5%、
        // 桌面→AOD 那一瞬会冒出一个不透明的主体）
        v.layer.scaleX = leashScale
        v.layer.scaleY = leashScale
        v.layer.alpha = curAlpha
        // AOD 里插入（curAlpha=0）就别画
        v.layer.visibility = if (curAlpha <= 0.004f) View.INVISIBLE else View.VISIBLE
        runCatching { AliveRenderer.requestSubjectRefresh() }
        HookRuntime.log("ALIVE 景深 前景主体已插入（key=$key，host=${host.javaClass.simpleName}）")

        val ctx = host.context.applicationContext ?: host.context
        Thread {
            val bmp = readDepth(ctx, key)
            mainHandler.post {
                if (bmp == null) {
                    HookRuntime.log("ALIVE 景深 主体图读不出来（key=$key）")
                    return@post
                }
                if (view !== v) {
                    bmp.recycle()
                    return@post
                }
                v.setBitmap(bmp)
                HookRuntime.log("ALIVE 景深 主体已挂上（${bmp.width}×${bmp.height}，key=$key）")
            }
        }.apply { isDaemon = true }.start()
    }

    private fun detach() {
        val v = view ?: return
        view = null
        installedKey = ""
        runCatching { (v.layer.parent as? ViewGroup)?.removeView(v.layer) }
    }

    /** 读景深主体：`content://…/alive/<key>/depth`（优先 AICR 抠像，回落用户导入的遮罩）。 */
    private fun readDepth(ctx: Context, key: String): Bitmap? = runCatching {
        val uri = Uri.parse("content://$AUTHORITY/alive/$key/depth")
        if (logOnce("load-$key")) HookRuntime.log("ALIVE 景深 开始读 $uri")
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        ctx.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, bounds)
        }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        // 取景和尺寸必须与锁屏底图一致。
        val screen = AliveCrop.screenSize(ctx)
        val dstW = screen.width
        val dstH = screen.height
        var sample = 1
        val short = minOf(bounds.outWidth, bounds.outHeight)
        val cap = maxOf(dstW, dstH)
        while (short / (sample * 2) >= cap) sample *= 2
        val raw = ctx.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(
                it, null,
                BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                },
            )
        } ?: return null
        val crop = AliveCrop.readApplied(ctx, key).lock
        val framed = AliveCrop.render(raw, crop, dstW, dstH)
        if (framed !== raw) raw.recycle()
        // 颜色由背景提供，所有样式在锁屏取景后只保留遮罩。
        try {
            framed.extractAlpha()
        } finally {
            framed.recycle()
        }
    }.onFailure {
        HookRuntime.log("ALIVE 景深 读图失败：${it.javaClass.simpleName}: ${it.message}")
    }.getOrNull()

    // 主体由 GL 线程直接提交。仅淡出结束时需要恢复 View 属性。
    fun onSubjectFrame() {
        if (view == null || fading || curAlpha == 1f) return
        mainHandler.post {
            val v = view ?: return@post
            if (!fading) {
                curAlpha = 1f
                v.layer.alpha = 1f
                v.layer.visibility = View.VISIBLE
            }
        }
    }

    /** 结束解锁淡出，交还给 GL 帧回调恢复透明度。 */
    fun endFade() {
        if (!fading) return
        fading = false
    }

    /** 与系统 dismiss 同帧启动，避免主体在父层加模糊后仍滞留。 */
    fun fadeOutOnUnlock() {
        if (Looper.myLooper() == Looper.getMainLooper()) fadeOnMain()
        else mainHandler.post { fadeOnMain() }
    }

    private fun fadeOnMain() {
        val v = view ?: return
        if (fading) return
        fading = true
        curAlpha = 0f
        v.layer.animate().cancel()
        v.layer.animate()
            .alpha(0f)
            .setDuration(UNLOCK_FADE_MS)
            .setInterpolator(android.view.animation.DecelerateInterpolator())
            .withEndAction {
                if (fading && v.layer.alpha <= 0.004f) v.layer.visibility = View.INVISIBLE
            }
            .start()
    }

    /** 回锁屏 / 重新亮屏：复位到「不透明」。几何由 GL 线程统一采样。 */
    fun resetAlpha() {
        // ⚠️ `fading` 要先清 —— 否则 view 还没建（首次进锁屏）时下面 return，
        //    标志就永久卡 true，之后所有主体帧全被挡掉。
        fading = false
        curAlpha = 1f
        val v = view ?: return
        mainHandler.post {
            v.layer.animate().cancel()
            v.layer.alpha = 1f
            v.layer.visibility = View.VISIBLE
            // 幂等兜底：万一某次 sync 没赶上，回锁屏时也把 leash 缩放拉正
            v.layer.scaleX = leashScale
            v.layer.scaleY = leashScale
        }
    }

    /**
     * 由 `SpatialForegroundHider.syncLeashScale()` 下发（幂等，照 `RasterOverlay.setLeashScale`）。
     *
     * @param scale 「AOD 与锁屏样式相同」时为 1.05（跟随 leash 预放大），自定义 AOD 时为 1.0
     */
    fun setLeashScale(scale: Float) {
        if (kotlin.math.abs(scale - leashScale) < 0.001f) return
        leashScale = scale
        if (Looper.myLooper() == Looper.getMainLooper()) applyLeashScaleOnMain()
        else mainHandler.post { runCatching { applyLeashScaleOnMain() } }
        HookRuntime.log("ALIVE 景深 主体缩放 → $scale（跟随壁纸 leash 预放大）")
    }

    private fun applyLeashScaleOnMain() {
        val v = view ?: return
        v.layer.scaleX = leashScale
        v.layer.scaleY = leashScale
    }

    private class SubjectView(ctx: Context, private val key: String) {
        val layer = SubjectTexture(ctx)

        fun setBitmap(bmp: Bitmap) {
            layer.subject = bmp
            layer.requestFrame()
        }

        inner class SubjectTexture(ctx: Context) : TextureView(ctx), TextureView.SurfaceTextureListener {
            private var output: SurfaceTexture? = null
            // 每个 Surface 独立编号，旧窗口的尾帧不会触发新窗口重绘。
            private var submitted = AtomicLong()
            private var requested = 0L
            private var observer: ViewTreeObserver? = null
            private var update = runCatching {
                TextureView::class.java.getDeclaredMethod("updateLayerAndInvalidate").apply { isAccessible = true }
            }.onFailure {
                HookRuntime.log("ALIVE 主体绘制前同步不可用，保留系统通知：$it")
            }.getOrNull()
            private val beforeDraw = ViewTreeObserver.OnPreDrawListener {
                val frame = submitted.get()
                val method = update
                if (frame != requested && method != null && output != null && isAvailable && isShown) {
                    try {
                        method.invoke(this)
                        requested = frame
                    } catch (t: Throwable) {
                        update = null
                        HookRuntime.log("ALIVE 主体绘制前同步失败，保留系统通知：$t")
                    }
                }
                true
            }

            var subject: Bitmap? = null

            init {
                isOpaque = false
                surfaceTextureListener = this
            }

            fun requestFrame() {
                val token = output ?: return
                AliveRenderer.updateSubjectOutput(key, token, submitted, subject, width, height, KeyguardContentGate.allowDraw(this))
            }

            override fun onVisibilityAggregated(isVisible: Boolean) {
                super.onVisibilityAggregated(isVisible)
                requestFrame()
            }

            // 和锁屏壁纸 leash 使用相同的缩放中心，尺寸变化时重新计算。
            override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
                super.onSizeChanged(w, h, oldw, oldh)
                pivotX = w * 0.5f
                pivotY = h * 0.4f
            }

            override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
                submitted = AtomicLong()
                requested = 0L
                output = texture
                if (update != null) {
                    observer = viewTreeObserver.also { it.addOnPreDrawListener(beforeDraw) }
                }
                requestFrame()
            }

            override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) {
                requestFrame()
            }

            override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
                observer?.takeIf { it.isAlive }?.removeOnPreDrawListener(beforeDraw)
                observer = null
                output = null
                // GL 线程先销毁 EGLSurface，再释放对应的 SurfaceTexture。
                AliveRenderer.releaseSubjectOutput(texture)
                return false
            }

            override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = Unit
        }
    }
}
