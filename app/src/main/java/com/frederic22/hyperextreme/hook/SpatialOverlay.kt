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

/** 时钟前景只显示 GL 线程提交的透明主体，缩放和淡出仍由锁屏视图控制。 */
internal object SpatialOverlay {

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

    private fun resolveIds(ctx: Context) {
        if (fgLayerId != 0 && deductedId != 0) return
        runCatching {
            fgLayerId = ctx.resources.getIdentifier(ID_FOREGROUND_LAYER, "id", SYSTEMUI_PKG)
            deductedId = ctx.resources.getIdentifier(ID_DEDUCTED, "id", SYSTEMUI_PKG)
            HookRuntime.log("SPATIAL 景深 id 解析 ⇒ 前景层=$fgLayerId，系统主体=$deductedId")
        }
    }

    /**
     * 是否该接管前景层。
     *
     * 三个条件同时成立：界面开关开着（属性） + 非桌面档 + **渲染器确实按这个配置起来了**
     * （`lockDepthOn` 读的是 `runningLockDepth`，不是属性 —— 生效中改开关不会立刻生效，
     * 这条语义与「生效范围」一致）。
     */
    fun active(): Boolean = SpatialRenderer.lockDepthOn()

    /**
     * 诊断用（问题一探针，v1.5.73）：前景主体的一行状态摘要。
     *
     * 只在**主线程**调（`doBlurAndDim` 的 hook 就在主线程），否则读到的是旧值。
     * 输出形如 `att=true vis=0 a=1.0`；没插进树时是 `none`。
     */
    internal fun probeState(): String {
        val v = view ?: return "none"
        return "att=${v.isAttachedToWindow} vis=${v.visibility} a=${"%.2f".format(v.alpha)}"
    }

    /** 自检用（2026-11-22）：插进前景层的那个 View（没建 / 已 detach 就是 null）。 */
    internal fun attachedView(): View? = view?.takeIf { it.isAttachedToWindow }

    // ───────────────── 解锁退场（2026-10-30，v1.5.74，问题一）─────────────────
    //
    // ## 为什么主体必须自己淡出
    //
    // `KeyguardPanelViewController#startUnlockKeyguardDismissAnim` L7634-7653：直接解锁
    // （`!keyguardBouncerShowing`）时系统会把 `keyguardBouncerFraction` 用 **200ms** 拉到 1，
    // 每帧 `doBlurAndDim(value, false, 14)` ⇒ 景深开时 `applyDepthMiBlurEffect(ratio, 前景层)`
    // ⇒ `view.setMiSelfBlur(...)` 作用于**整棵前景层子树**，我们插进去的主体跟着糊。
    //
    // 系统自己不露馅，是因为它同时对自己的主体做了 `setDepthTransitionAlpha(0f)`；
    // 我们把系统主体摘掉了、换成了自己的，就必须自己补这一步。
    //
    // 时长 **40ms**（2026-10-30 用户实测调整：120ms 仍嫌"消失得不够早"）：
    // 系统 ramp 在 62ms 时 ratio 已到 0.5，此时我们必须已经基本透明。

    private const val UNLOCK_FADE_MS = 40L

    /** 已启动过退场淡出（幂等用；两个触发点先后到达时只让第一个生效）。 */
    @Volatile private var unlockFadeStarted = false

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

    /**
     * 回锁屏 / 重新亮屏：把主体 alpha 复位到 1（幂等）。
     *
     * 由 [SpatialRenderer.requestRaiseLocked] 的放行路径调用 —— **必须无条件调**，
     * 不能挂在"锁屏份 alpha 需要复位"那个分支里：GL 的 alpha 可能本来就是 1，
     * 而主体已经被上一次解锁淡到 0 了（那样回锁屏就永远没有前景主体）。
     */
    fun resetAlpha() {
        if (Looper.myLooper() == Looper.getMainLooper()) resetOnMain()
        else mainHandler.post { runCatching { resetOnMain() } }
    }

    private fun resetOnMain() {
        val v = view ?: return
        unlockFadeStarted = false
        v.animate().cancel()
        if (v.alpha < 0.99f) {
            // **不要硬切**（2026-10-30 用户实测：从黑屏进锁屏时主体比背景先亮）。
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

    // ───────────────── AOD 进 / 出（2026-10-30，v1.5.76） ─────────────────
    //
    // ## 为什么锁屏态要跟 `leashScale`
    //
    // **只有「与锁屏一致」（`fullAodEnable()`）模式下**，系统才会在锁屏态给壁纸 leash
    // 常驻 `setMatrix(1.05)`（`linkageViewAnim` L1601-1607 的 `f = 1.05f`），我们的 GL 两份
    // 是它的子层 ⇒ 跟着放大 5%；本 View 在 `keyguardForegroundLayer`（窗口内）不吃 leash
    // 矩阵 ⇒ 差 5%、边缘一圈重影。**自定义 AOD 模式下系统从不调 `doWallpaperScaleAnim`**
    // ⇒ leash 就是 1.0，这里也必须 1.0（2026-10-30 用户实测：写死 1.05 会多放大）。
    //
    // 模式由 [SpatialForegroundHider] 每次 `updateKeyguardElementsVisibility` 时反射
    // `miuiFullAodManager.fullAodEnable()` 后通过 [setLeashScale] 下发；未确认前按 1.0。
    //
    // ## AOD 时只淡出、**不要自己缩放**
    //
    // 系统的 `doDeductedImageScaleAnim(f)` 会把 `animationViews`（含 `constraintLayout`
    // —— 本 View 的**祖先**）设成 `f − 0.05`：锁屏 1.00 / AOD 0.95。也就是说系统的 5%
    // 缩放我们**已经被动吃到**；再自己缩一次就是双重缩放（进出各多缩一圈，
    // 2026-10-30 用户实测"莫名多缩放一次"）。详见 [enterAodOnMain] 的注释。

    /**
     * 锁屏态主体该用的缩放：`fullAodEnable()` 为 true 时 **1.05**（跟 leash 的预放大），
     * 否则 **1.0**。默认 1.0 —— 宁可与背景差 5%，也不要凭空多放大。
     */
    @Volatile private var leashScale = 1f

    private const val AOD_FADE_MS = 300L

    /** 由 [SpatialForegroundHider] 在每次锁屏视图更新时下发（幂等）。 */
    fun setLeashScale(scale: Float) {
        if (kotlin.math.abs(scale - leashScale) < 0.001f) return
        leashScale = scale
        if (Looper.myLooper() == Looper.getMainLooper()) applyLeashScaleOnMain()
        else mainHandler.post { runCatching { applyLeashScaleOnMain() } }
    }

    private fun applyLeashScaleOnMain() {
        val v = view ?: return
        // 退场 / AOD 淡出期间不插手动 scale（那时整段交给退场逻辑，值会在下次复位时生效）
        if (unlockFadeStarted) return
        v.scaleX = leashScale
        v.scaleY = leashScale
    }

    /** 进入 AOD：**只淡出，不动 scale**（理由见 [enterAodOnMain]）。 */
    fun onEnterAod(black: Float) {
        if (Looper.myLooper() == Looper.getMainLooper()) enterAodOnMain(black)
        else mainHandler.post { runCatching { enterAodOnMain(black) } }
    }

    /**
     * 进入 AOD 只做淡出。
     *
     * ## 为什么**不能**再自己缩放一次（2026-10-30 v1.5.81 定案）
     *
     * 系统的 `doDeductedImageScaleAnim(f, …)` 会把 `animationViews` 里的每个 View 设成
     * **`f − 0.05`**（L2249-2258），而那个列表含 `constraintLayout` —— 它正是
     * `keyguard_foreground_layer` 的**祖先**（L6468 用 `constraintLayout.findViewById(...)` 取层）。
     * 所以本 View **已经被动吃到**系统的这 5%：
     *
     * | 状态 | `f` | 祖先 scale | leash（GL 两份） |
     * |---|---|---|---|
     * | 锁屏 | 1.05 | **1.00** | 1.05 |
     * | 全屏 AOD | 1.00 | **0.95** | 1.00 |
     *
     * 锁屏态之所以看不出问题，是祖先的 `1.05 − 0.05 = 1.00` 恰好把我们的 1.05 抵平；
     * 进 AOD 后祖先变 0.95，若再自己缩到 1.0，总缩放就成 `0.95 × 1.0 = 0.95`
     * （背景是 1.00）⇒ 主体比背景小 5%，进出各多缩一圈。
     *
     * 正解：AOD 时需要的自身 scale = `leash(1.00) / 祖先(0.95) = 1.0526`，而 [leashScale] = 1.05
     * 已经几乎精确 ⇒ **保持不动**就自动对齐。
     *
     * ⚠️ 例外：视频景深壁纸（`depthVideoEnable`）时系统改用
     * `fullAodAnimationViewsForVideoDepth`，那个列表**不含** `constraintLayout` ⇒ 那条路上
     * 祖先不缩，得自己缩。我们是静态图，走不到；将来支持视频壁纸时这里要加分支。
     *
     * @param black 系统 `doWallpaperBlackAnim` 的目标压暗值（全屏 0.5 / 自定义 1.0）。
     *   当前不用 —— 保留是为了上面那个视频壁纸分支。
     */
    @Suppress("UNUSED_PARAMETER")
    private fun enterAodOnMain(black: Float) {
        val v = view ?: return
        unlockFadeStarted = true      // 与解锁淡出互斥：别让 40ms 那条把节奏抢走
        v.animate().cancel()
        v.animate()
            .alpha(0f)
            .setDuration(AOD_FADE_MS)
            .setInterpolator(android.view.animation.DecelerateInterpolator())
            .start()
    }

    /**
     * 退出 AOD（回锁屏）：alpha 淡回 1。
     *
     * `scale` 那一句是**幂等兜底**（某天真有残留被缩过也能自己拉回来）——
     * AOD 期间它从未被改过，所以动画到同一个值没有视觉变化，不构成"第二段缩放"。
     */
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
    }

    /**
     * 幂等装配：把我们的主体 View 挂进 `keyguard_foreground_layer` 的 index 0。
     *
     * **由 [SpatialForegroundHider] 在 `updateKeyguardElementsVisibility` 之后调用** ——
     * 系统每次算显隐都会走到那里，所以锁屏视图重建 / SystemUI 重启后能自己补回来。
     */
    fun ensure(host: ViewGroup) {
        if (!active()) return
        val key = SpatialRenderer.currentKey() ?: return
        if (Looper.myLooper() == Looper.getMainLooper()) attach(host, key)
        else mainHandler.post { runCatching { attach(host, key) } }
    }

    /**
     * 把系统那个景深主体**从父容器摘掉**（2026-10-29，问题 2）。
     *
     * ## 为什么不是设 INVISIBLE
     *
     * `updateKeyguardElementsVisibility` 里对前景层算完显隐后会启动一个 folme 动画，
     * 它的 `onBegin`（反编译里是 `KeyguardDepthInteractor$updateDepthVisibility$1`）
     * 在 `isActualDisplayDepth == true` 时执行 `imageView.setVisibility(0)` —— 我们
     * proceed 之后压一次，它下一帧就翻回来。真机表现就是「系统主体还在，要重启 SystemUI
     * 才隐藏」（重启后动画没跑，压制才碰巧保住）。
     *
     * 摘掉之后系统再怎么设 visibility 都不显示；关闭时按原 index + 原 visibility 插回，
     * 系统自己会重算显隐。
     */
    fun detachSystemSubject(host: ViewGroup): Boolean {
        val held = systemSubject
        if (held != null) {
            // ⚠️ 不能拿 `held.rootView` 比：`removeView` 之后它的 parent 为 null，
            // `rootView` 会返回**它自己** ⇒ 永远不等于窗口根 ⇒ 每次调用都误判成"树重建"，
            // 把引用清掉，关闭时就没法插回了（2026-10-29 实测踩到）。
            // 正确判据：我们记下的原父容器就是当前这一层 ⇒ 同一棵树、已经摘过。
            if (systemSubjectParent === host) return true
            // 父容器变了 = 锁屏树重建：旧引用属于废弃树，丢掉，去新树里重摘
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
            HookRuntime.log("SPATIAL 景深 摘系统主体失败：${it.javaClass.simpleName}: ${it.message}")
            return false
        }
        systemSubject = v
        systemSubjectParent = parent
        systemSubjectIndex = idx
        HookRuntime.log("SPATIAL 景深 已摘掉系统主体（index=$idx，visibility=$systemSubjectVisibility）")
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
            HookRuntime.log("SPATIAL 景深 插回系统主体失败：${it.javaClass.simpleName}: ${it.message}")
        }
        HookRuntime.log("SPATIAL 景深 系统主体已插回（index=$systemSubjectIndex）")
    }

    private fun attach(host: ViewGroup, key: String) {
        val cur = view
        if (cur != null && cur.parent === host && installedKey == key) return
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
            HookRuntime.log("SPATIAL 景深 插入前景层失败：${it.javaClass.simpleName}: ${it.message}")
            return
        }
        view = v
        installedKey = key
        unlockFadeStarted = false
        // 出生即按 leash 的 1.05 摆放，避免插入后先露一帧"小一圈"的主体
        v.scaleX = leashScale
        v.scaleY = leashScale
        HookRuntime.log("SPATIAL 景深 前景主体已插入（key=$key，host=${host.javaClass.simpleName}）")
    }

    private fun detach() {
        val v = view ?: return
        view = null
        installedKey = ""
        runCatching { (v.parent as? ViewGroup)?.removeView(v) }
    }

    fun onContentGateChanged() {
        mainHandler.post { view?.requestFrame() }
    }

    fun onDisabled() {
        if (view == null && installedKey.isEmpty() && systemSubject == null) return
        if (Looper.myLooper() == Looper.getMainLooper()) disabledOnMain()
        else mainHandler.post { runCatching { disabledOnMain() } }
    }

    private fun disabledOnMain() {
        runCatching { detach() }
        runCatching { restoreSystemSubject() }
    }

    private class SubjectView(ctx: Context, private val key: String) : TextureView(ctx), TextureView.SurfaceTextureListener {
        private var output: SurfaceTexture? = null
        // 每个 Surface 独立编号，旧窗口的尾帧不会触发新窗口重绘。
        private var submitted = AtomicLong()
        private var requested = 0L
        private var observer: ViewTreeObserver? = null
        private var update = runCatching {
            TextureView::class.java.getDeclaredMethod("updateLayerAndInvalidate").apply { isAccessible = true }
        }.onFailure {
            HookRuntime.log("SPATIAL 主体绘制前同步不可用，保留系统通知：$it")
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
                    HookRuntime.log("SPATIAL 主体绘制前同步失败，保留系统通知：$t")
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
            SpatialRenderer.updateSubjectOutput(key, token, submitted, width, height, KeyguardContentGate.allowDraw(this))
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
            SpatialRenderer.releaseSubjectOutput(texture)
            return false
        }

        override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = Unit
    }
}
