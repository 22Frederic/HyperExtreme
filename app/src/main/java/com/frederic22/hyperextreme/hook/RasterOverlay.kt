package com.frederic22.hyperextreme.hook

import android.content.Context
import android.graphics.SurfaceTexture
import android.view.TextureView
import android.view.ViewTreeObserver
import java.util.concurrent.atomic.AtomicLong
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup

/** 图片光栅的透明时钟前景。场景和遮罩均由壁纸 GL 线程维护。 */
internal object RasterOverlay {

    /** 系统的前景层（`res/layout/keyguard_panel_view.xml` 第 3 个子层）。 */
    private const val ID_FOREGROUND_LAYER = "keyguard_foreground_layer"

    /** 系统景深主体（`keyguard_foreground_layer.xml` 里那个全屏 CENTER_CROP 的 ImageView）。 */
    private const val ID_DEDUCTED = "deducted_image_view"

    private const val SYSTEMUI_PKG = "com.android.systemui"
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    @Volatile private var view: SubjectView? = null

    @Volatile private var installedKey: String = ""

    /** 被我们摘掉的系统景深主体（关闭时要按原位插回）。 */
    private var systemSubject: View? = null
    private var systemSubjectParent: ViewGroup? = null
    private var systemSubjectIndex = 0
    private var systemSubjectVisibility = View.VISIBLE

    private var fgLayerId = 0
    private var deductedId = 0

    /** 锁屏态主体该用的缩放（跟 leash 的 1.05 预放大，日 1.0）。 */
    @Volatile private var leashScale = 1f
    private const val AOD_FADE_MS = 300L
    private const val UNLOCK_FADE_MS = 40L
    @Volatile private var unlockFadeStarted = false

    private fun resolveIds(ctx: Context) {
        if (fgLayerId != 0 && deductedId != 0) return
        runCatching {
            fgLayerId = ctx.resources.getIdentifier(ID_FOREGROUND_LAYER, "id", SYSTEMUI_PKG)
            deductedId = ctx.resources.getIdentifier(ID_DEDUCTED, "id", SYSTEMUI_PKG)
            HookRuntime.log("RASTER 景深 id 解析 ⇒ 前景层=$fgLayerId，系统主体=$deductedId")
        }
    }

    /** 是否该接管前景层：**渲染器确实按这个配置起来了**（不是属性本身，语义同空间壁纸）。 */
    fun active(): Boolean = RasterRenderer.lockDepthOn()

    // ───────────────── 解锁退场 / AOD / 缩放（与 SpatialOverlay 逐条同构）─────────────────

    /** 解锁退场：前景主体快速淡出（幂等，重复调用不会重启动画）。 */
    fun fadeOutOnUnlock() {
        if (Looper.myLooper() == Looper.getMainLooper()) fadeOutOnMain()
        else mainHandler.post { runCatching { fadeOutOnMain() } }
    }

    private fun fadeOutOnMain() {
        val v = view ?: return
        if (unlockFadeStarted) return
        unlockFadeStarted = true
        v.animate().cancel()
        v.animate()
            .alpha(0f)
            .setDuration(UNLOCK_FADE_MS)
            .setInterpolator(android.view.animation.DecelerateInterpolator())
            .start()
    }

    /** 回锁屏 / 重新亮屏：把主体 alpha 复位到 1（幂等）。 */
    fun resetAlpha() {
        if (Looper.myLooper() == Looper.getMainLooper()) resetOnMain()
        else mainHandler.post { runCatching { resetOnMain() } }
    }

    private fun resetOnMain() {
        val v = view ?: return
        unlockFadeStarted = false
        v.animate().cancel()
        v.requestFrame()
        if (v.alpha < 0.99f) {
            // 走 300ms 淡入，与系统壁纸的亮屏淡入同步；scale 一起走，避免单独跳一下。
            v.animate()
                .alpha(1f)
                .scaleX(leashScale)
                .scaleY(leashScale)
                .setDuration(AOD_FADE_MS)
                .setInterpolator(android.view.animation.DecelerateInterpolator())
                .start()
            return
        }
        v.scaleX = leashScale
        v.scaleY = leashScale
    }

    /** 由 `SpatialForegroundHider` 在每次锁屏视图更新时下发（幂等）。 */
    fun setLeashScale(scale: Float) {
        if (kotlin.math.abs(scale - leashScale) < 0.001f) return
        leashScale = scale
        if (Looper.myLooper() == Looper.getMainLooper()) applyLeashScaleOnMain()
        else mainHandler.post { runCatching { applyLeashScaleOnMain() } }
    }

    private fun applyLeashScaleOnMain() {
        val v = view ?: return
        if (unlockFadeStarted) return
        v.scaleX = leashScale
        v.scaleY = leashScale
    }

    /** 进入 AOD：**只淡出，不动 scale**（理由同空间壁纸：系统已经把祖先缩了 5%）。 */
    fun onEnterAod() {
        if (Looper.myLooper() == Looper.getMainLooper()) enterAodOnMain()
        else mainHandler.post { runCatching { enterAodOnMain() } }
    }

    private fun enterAodOnMain() {
        val v = view ?: return
        unlockFadeStarted = true      // 与解锁淡出互斥：别让 40ms 那条把节奏抢走
        v.animate().cancel()
        v.animate()
            .alpha(0f)
            .setDuration(AOD_FADE_MS)
            .setInterpolator(android.view.animation.DecelerateInterpolator())
            .start()
        v.requestFrame()
    }

    /** 退出 AOD（回锁屏）：alpha 淡回 1。 */
    fun onExitAod() {
        if (Looper.myLooper() == Looper.getMainLooper()) exitAodOnMain()
        else mainHandler.post { runCatching { exitAodOnMain() } }
    }

    private fun exitAodOnMain() {
        val v = view ?: return
        unlockFadeStarted = false
        v.animate().cancel()
        v.animate()
            .scaleX(leashScale)
            .scaleY(leashScale)
            .alpha(1f)
            .setDuration(AOD_FADE_MS)
            .setInterpolator(android.view.animation.DecelerateInterpolator())
            .start()
        v.requestFrame()
    }

    // ───────────────── 装配 / 拆卸 ─────────────────

    /**
     * 幂等装配：把我们的主体 View 挂进 `keyguard_foreground_layer` 的 index 0。
     *
     * **由 `SpatialForegroundHider` 在 `updateKeyguardElementsVisibility` 之后调用** ——
     * 系统每次算显隐都会走到那里，所以锁屏视图重建 / SystemUI 重启后能自己补回来。
     *
     * 与空间壁纸**互斥**：`keyguard_foreground_layer` 只有一个，谁在跑谁占。
     */
    fun ensure(host: ViewGroup) {
        if (!active()) return
        val key = RasterRenderer.currentKey() ?: return
        if (Looper.myLooper() == Looper.getMainLooper()) attach(host, key)
        else mainHandler.post { runCatching { attach(host, key) } }
    }

    /**
     * 把系统那个景深主体**从父容器摘掉**（理由见 `SpatialOverlay.detachSystemSubject`：
     * 设 INVISIBLE 会被系统的 folme 动画在下一帧翻回来）。
     */
    fun detachSystemSubject(host: ViewGroup): Boolean {
        val held = systemSubject
        if (held != null) {
            if (systemSubjectParent === host) return true
            systemSubject = null
            systemSubjectParent = null
        }
        val ctx = host.context
        resolveIds(ctx)
        if (deductedId == 0) return false
        val v = host.rootView.findViewById<View>(deductedId) ?: return false
        val parent = v.parent as? ViewGroup ?: return false
        val idx = parent.indexOfChild(v)
        systemSubjectVisibility = v.visibility
        runCatching { parent.removeView(v) }.onFailure {
            HookRuntime.log("RASTER 景深 摘系统主体失败：${it.javaClass.simpleName}: ${it.message}")
            return false
        }
        systemSubject = v
        systemSubjectParent = parent
        systemSubjectIndex = idx
        HookRuntime.log("RASTER 景深 已摘掉系统主体（index=$idx，visibility=$systemSubjectVisibility）")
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
                v.visibility = systemSubjectVisibility
            }
        }.onFailure {
            HookRuntime.log("RASTER 景深 插回系统主体失败：${it.javaClass.simpleName}: ${it.message}")
        }
        HookRuntime.log("RASTER 景深 系统主体已插回（index=$systemSubjectIndex）")
    }

    private fun attach(host: ViewGroup, key: String) {
        val cur = view
        if (cur != null && cur.parent === host && installedKey == key) {
            // 让路时只设了 GONE（纹理保留），这里原样抬回来即可（v1.22.108）
            if (cur.visibility != View.VISIBLE) cur.visibility = View.VISIBLE
            return
        }
        detach()

        val v = SubjectView(host.context, key)
        runCatching {
            host.addView(
                v,
                0,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
        }.onFailure {
            HookRuntime.log("RASTER 景深 插入前景层失败：${it.javaClass.simpleName}: ${it.message}")
            return
        }
        view = v
        installedKey = key
        unlockFadeStarted = false
        v.scaleX = leashScale
        v.scaleY = leashScale
        HookRuntime.log("RASTER 景深 前景主体已插入（key=$key，host=${host.javaClass.simpleName}）")
    }

    private fun detach() {
        val v = view ?: return
        view = null
        installedKey = ""
        runCatching { (v.parent as? ViewGroup)?.removeView(v) }
    }

    fun onContentGateChanged() {
        val v = view ?: return
        mainHandler.post { runCatching { v.requestFrame() } }
    }

    /** 自检用（2026-11-22）：插进前景层的那个 View（没建 / 已 detach 就是 null）。 */
    internal fun attachedView(): View? = view?.takeIf { it.isAttachedToWindow }

    fun onDisabled() = onDisabled(keepBitmaps = false)

    /** MC 让路时仅隐藏前景，遮罩纹理由渲染器保留。 */
    fun onDisabled(keepBitmaps: Boolean) {
        if (view == null && installedKey.isEmpty() && systemSubject == null) return
        if (Looper.myLooper() == Looper.getMainLooper()) disabledOnMain(keepBitmaps)
        else mainHandler.post { runCatching { disabledOnMain(keepBitmaps) } }
    }

    private fun disabledOnMain(keepBitmaps: Boolean) {
        if (keepBitmaps) {
            // 只藏起来：View / installedKey / 纹理全部保留，恢复时 attach() 会原样抬回来
            view?.let { if (it.visibility != View.GONE) it.visibility = View.GONE }
        } else {
            runCatching { detach() }
        }
        runCatching { restoreSystemSubject() }
    }

    /** 图片和视频共用窗口生命周期。异步回调同时核对组和类型，避免旧窗口接管新组。 */
    internal class SubjectView(
        ctx: Context, private val key: String, private val video: Boolean = false,
    ) : TextureView(ctx), TextureView.SurfaceTextureListener {
        private var output: SurfaceTexture? = null
        // 每个 Surface 独立编号，旧窗口的尾帧不会触发新窗口重绘。
        private var submitted = AtomicLong()
        private var requested = 0L
        private var observer: ViewTreeObserver? = null
        private var update = runCatching {
            TextureView::class.java.getDeclaredMethod("updateLayerAndInvalidate").apply { isAccessible = true }
        }.onFailure {
            HookRuntime.log("RASTER 主体绘制前同步不可用，保留系统通知：$it")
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
                    HookRuntime.log("RASTER 主体绘制前同步失败，保留系统通知：$t")
                }
            }
            true
        }

        init {
            isOpaque = false
            surfaceTextureListener = this
        }

        fun requestFrame() {
            val token = output ?: return
            RasterRenderer.updateSubjectOutput(key, video, token, submitted, width, height, KeyguardContentGate.allowDraw(this))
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
            RasterRenderer.releaseSubjectOutput(texture)
            return false
        }

        override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = Unit
    }
}
