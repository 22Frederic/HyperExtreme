package com.frederic22.hyperextreme.hook

import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator

/** 时钟前景直接接收两路 OES 纹理的预乘合成结果。 */
internal object VideoSubjectOverlay {

    private const val ID_DEDUCTED = "deducted_image_view"
    private const val SYSTEMUI_PKG = "com.android.systemui"

    /** 与 `RasterOverlay` 的私有常量**同值**（那边的没暴露，改值要两边一起改）。 */
    private const val UNLOCK_FADE_MS = 40L
    private const val AOD_FADE_MS = 300L

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    @Volatile private var view: RasterOverlay.SubjectView? = null

    private var installedKey = ""
    private var leashScale = 1f

    /** 解锁淡出 / AOD 淡出已经起过（互斥：别让两条动画抢同一个 alpha）。 */
    private var fadeStarted = false

    /** 系统那个主体 ImageView（摘掉后留着，关闭时按原 index 插回）。 */
    private var systemSubject: View? = null
    private var systemSubjectParent: ViewGroup? = null
    private var systemSubjectIndex = 0
    private var systemSubjectVisibility = View.VISIBLE

    private var deductedId = 0

    /**
     * 本组要不要主体层（视频组 + 有 alpha 轨 + 「锁屏景深」开关开着）。
     *
     * 由 `RasterRenderer.startInternal` 写、`SpatialForegroundHider` 读。
     * 与 [RasterOverlay.active] **互斥** —— 视频组里 `runningLockDepth` 恒 false。
     */
    @Volatile private var enabled = false

    fun setEnabled(on: Boolean) {
        enabled = on
    }

    fun active(): Boolean = enabled

    fun attachedView(): View? = view?.takeIf { it.isAttachedToWindow }

    fun onContentGateChanged() {
        val v = view ?: return
        mainHandler.post { if (view === v) v.requestFrame() }
    }

    /**
     * 幂等装配（照 `RasterOverlay.ensure`）：主线程把 `SubjectView` 挂进 host 的 index 0。
     *
     * 由 `SpatialForegroundHider` 在锁屏元素显隐重算之后调用，所以锁屏视图重建 /
     * SystemUI 重启后能自己补回来。
     */
    fun ensure(host: ViewGroup) {
        if (!active()) return
        val key = RasterRenderer.currentKey() ?: return
        if (Looper.myLooper() == Looper.getMainLooper()) attach(host, key)
        else mainHandler.post { runCatching { attach(host, key) } }
    }

    /**
     * 把系统那个景深主体从父容器**摘掉**（不能设 INVISIBLE —— 系统的 folme 动画每帧翻回来）。
     * 照 `RasterOverlay.detachSystemSubject`。
     */
    fun detachSystemSubject(host: ViewGroup): Boolean {
        systemSubject?.let {
            if (systemSubjectParent === host) return true
            systemSubject = null
            systemSubjectParent = null
        }
        if (deductedId == 0) {
            deductedId = runCatching {
                host.context.resources.getIdentifier(ID_DEDUCTED, "id", SYSTEMUI_PKG)
            }.getOrDefault(0)
        }
        if (deductedId == 0) return false
        val v = host.rootView.findViewById<View>(deductedId) ?: return false
        val parent = v.parent as? ViewGroup ?: return false
        val idx = parent.indexOfChild(v)
        systemSubjectVisibility = v.visibility
        runCatching { parent.removeView(v) }.onFailure {
            HookRuntime.log("RASTER 视频景深 摘系统主体失败：${it.javaClass.simpleName}: ${it.message}")
            return false
        }
        systemSubject = v
        systemSubjectParent = parent
        systemSubjectIndex = idx
        HookRuntime.log("RASTER 视频景深 已摘掉系统主体（index=$idx）")
        return true
    }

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
        }
        HookRuntime.log("RASTER 视频景深 系统主体已插回（index=$systemSubjectIndex）")
    }

    private fun attach(host: ViewGroup, key: String) {
        val cur = view
        if (cur != null && cur.parent === host && installedKey == key) {
            if (cur.visibility != View.VISIBLE) cur.visibility = View.VISIBLE
            return
        }
        detach()
        val v = RasterOverlay.SubjectView(host.context, key, video = true)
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
            HookRuntime.log(
                "RASTER 视频景深 TextureView 插入前景层失败：${it.javaClass.simpleName}: ${it.message}",
            )
            return
        }
        view = v
        installedKey = key
        fadeStarted = false
        v.alpha = 1f
        v.scaleX = leashScale
        v.scaleY = leashScale
        HookRuntime.log(
            "RASTER 视频景深 主体层已插入（TextureView，key=$key，host=${host.javaClass.simpleName}）",
        )
    }

    private fun detach() {
        val v = view ?: return
        view = null
        installedKey = ""
        // 先摘 View（`isShown` 立刻变 false ⇒ 渲染器下一帧就不再往上画），再让渲染器拆资源。
        runCatching { (v.parent as? ViewGroup)?.removeView(v) }
    }

    /**
     * 移除 View 但**不改 [enabled]**（`SpatialForegroundHider` 的让路 / 换链分支会反复调）。
     *
     * `enabled` 是"这一组该不该有主体层"的唯一真相，只在 `RasterRenderer.startInternal`
     * 里写 —— 如果这里改它，MC 让路一次之后主体层就再也回不来了。
     */
    fun onDisabled() {
        val run = { detach(); restoreSystemSubject() }
        if (Looper.myLooper() == Looper.getMainLooper()) run()
        else mainHandler.post { runCatching { run() } }
    }

    // ───────────────────────── 状态（照 RasterOverlay 逐条同构）─────────────────────────

    /** 解锁退场：主体快速淡出。 */
    fun fadeOutOnUnlock() {
        val v = view ?: return
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { if (view === v) fadeOutOnUnlock() }
            return
        }
        if (fadeStarted) return
        fadeStarted = true
        v.animate().cancel()
        v.animate()
            .alpha(0f)
            .setDuration(UNLOCK_FADE_MS)
            .setInterpolator(DecelerateInterpolator())
            .start()
    }

    /** 回锁屏 / 重新亮屏：alpha 复位到 1（幂等）。 */
    fun resetAlpha() {
        val v = view ?: return
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { if (view === v) resetAlpha() }
            return
        }
        fadeStarted = false
        v.animate().cancel()
        v.alpha = 1f
        v.scaleX = leashScale
        v.scaleY = leashScale
    }

    fun onEnterAod() {
        val v = view ?: return
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { if (view === v) onEnterAod() }
            return
        }
        fadeStarted = true
        v.animate().cancel()
        v.animate()
            .alpha(0f)
            .setDuration(AOD_FADE_MS)
            .setInterpolator(DecelerateInterpolator())
            .start()
    }

    fun onExitAod() {
        val v = view ?: return
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { if (view === v) onExitAod() }
            return
        }
        fadeStarted = false
        v.animate().cancel()
        v.animate()
            .alpha(1f)
            .scaleX(leashScale)
            .scaleY(leashScale)
            .setDuration(AOD_FADE_MS)
            .setInterpolator(DecelerateInterpolator())
            .start()
    }

    /** leash 缩放（AOD 的 5% 等），照 `RasterOverlay.setLeashScale`。 */
    fun setLeashScale(scale: Float) {
        if (kotlin.math.abs(scale - leashScale) < 0.001f) return
        leashScale = scale
        val apply = {
            val v = view
            if (v != null && !fadeStarted) {
                v.scaleX = leashScale
                v.scaleY = leashScale
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) apply()
        else mainHandler.post(apply)
    }

}
