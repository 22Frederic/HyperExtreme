package com.frederic22.hyperextreme.hook

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.HardwareBuffer
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.view.Choreographer
import android.view.SurfaceControl
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowManager
import com.frederic22.hyperextreme.data.StatusBarFollowFlag
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 状态栏跟随 F3-a：普通全屏应用开合 + 渐变过渡 + 快速连续切换。
 *
 * 触发：OPEN(type=1) 与 1021(START_RECENTS_TRANSITION，回桌面/进多任务不区分)，
 * 仅默认屏唯一全屏应用任务（activityType=1, windowingMode=1, displayId=0）带有效 mStatusBarParent 且存在桌面任务。
 *
 * 行为：
 * - 快照由 StatusBarWindowView 离屏渲染生成（不依赖源栏 SF 可见性，源栏隐藏/快速切换时仍可抓到完整内容），
 *   过渡期间以 10Hz 兜底刷新（setIconsDark/applyDarkIntensity 变化时短时提速到 60Hz），内容变化才 setBuffer；
 * - 快照层在 startT 挂到任务 mStatusBarParent (0,0) 最高层 alpha=1，跟随应用视图缩放/位移/裁剪；
 * - 桌面 OPEN(1) 新开或点回已有任务时，冻结层挂到桌面任务并渐隐，应用镜像渐入且继续刷新。
 * - 多任务 TO_FRONT(3) 不建冻结层。已有任务结束时等待原栏就绪后单事务交还。
 * - 1021 收缩时快照保持 250ms 再渐隐，收到 HOME 时单独恢复原栏，快速重开立即恢复快照；
 * - 原栏、快照、冻结层独立计时，按主线程 Choreographer 帧时钟合并提交透明度；
 * - onFinished 立即释放接入资格（不再延迟 150ms），旧层/缓冲清理独立于新过渡，快速开关可接续；
 * - 新过渡挂载与旧层撤下在同一事务完成；合并/中止/看门狗/detach 兜底清理。
 */
internal object BarFollowMirror {
    private const val TRANSIT_OPEN = 1
    private const val TRANSIT_CLOSE = 2
    private const val TRANSIT_TO_FRONT = 3
    private const val TRANSIT_TO_BACK = 4
    private const val TRANSIT_CHANGE = 6
    private const val TRANSIT_START_RECENTS = 1021
    private const val TRANSIT_MIUI_CHANGE = 1022
    private const val WATCHDOG_MS = 8000L
    internal const val START_FADE_MS = 260L
    internal const val OPEN_FINISH_MS = 240L
    private const val SHRINK_HOLD_MS = 250L
    private const val REFRESH_MS = 100L
    private const val PULSE_MS = 16L
    private const val PULSE_HOLD_MS = 90L
    private const val CAPTURE_WAIT_MS = 60L
    private const val RECENT_FRAME_MS = 2000L

    private val installed = AtomicBoolean()
    private val lock = Any()
    private val handler = Handler(Looper.getMainLooper())
    private val watchdog = Runnable { resetAll("watchdog") }

    @Volatile private var statusRoot: SurfaceControl? = null
    @Volatile private var statusView: View? = null

    private var activeToken: Any? = null
    private var snap: SurfaceControl? = null
    private var snapBuf: SnapBuf? = null
    private var frozenSc: SurfaceControl? = null
    private var taskId: Int = -1
    private var parentId: String = "-"
    private var transType: Int = -1
    private var shrinkMode: Boolean = false
    private var mergeKeepParent: SurfaceControl? = null
    // onReady 记录（key=id(token)）：待播放/排队或正在播放的过渡语义，供 onMerged 重定向与 onFinished 交接使用
    private val tokenInfos = LinkedHashMap<String, TokenInfo>()
    private var tokenSeq: Long = 0L

    private var currentRootAlpha: Float = 1f
    private var currentSnapAlpha: Float = 1f
    private var currentFrozenAlpha = 0f
    private var rootTrack: AlphaTrack? = null
    private var snapTrack: AlphaTrack? = null
    private var frozenTrack: AlphaTrack? = null
    private var fadeDone: (() -> Unit)? = null
    private var intentSeq = 0L
    private var homeIntent = false
    // 同一收缩过渡也能反向回到已有应用，不能只凭最初的 transition type 判断最终方向。
    private var returningToApp = false
    private var previewSeq = 0L
    private val pending = ArrayList<PendingLayer>()
    private val refreshRunnable = Runnable { onRefreshTick() }
    private var nextRefreshAt = 0L
    private var pulseUntil = 0L
    @Volatile private var lastTintVal = -1f
    private var offDraw: Bitmap? = null
    private var offLast: Bitmap? = null
    private var hasLast = false
    private var recent: RecentFrame? = null
    private val sourceRevision = AtomicInteger()
    private val sourceDraw = ViewTreeObserver.OnDrawListener { sourceRevision.incrementAndGet() }
    private val expireRecent = object : Runnable {
        override fun run() {
            synchronized(lock) {
                val frame = recent ?: return
                val left = RECENT_FRAME_MS - (SystemClock.elapsedRealtime() - frame.at)
                if (left <= 0L) clearRecentLocked() else handler.postDelayed(this, left)
            }
        }
    }
    private var scanPixels: IntArray? = null
    private var forceViews: List<View> = emptyList()
    private var forceViewsOwner: View? = null
    // LAYER_TYPE_HARDWARE 视图（如电池图标）：软件离屏绘制会复用其 drawing cache，需每帧销毁强制重建
    private var hwCacheViews: List<View> = emptyList()
    private var hwCacheViewsOwner: View? = null
    // 超级岛避让通过 translationX 移动的四个容器（IslandStretchAnimation）。
    private var islandShiftViews: List<View> = emptyList()
    private var islandOffsets = FloatArray(0)
    private var readinessViews: List<View> = emptyList()
    private var barContainer: View? = null
    private var barContainerOwner: View? = null
    @Volatile private var barOffX = 0f
    @Volatile private var barOffY = 0f
    private var snapPosX = 0f
    private var snapPosY = 0f
    private var frozenPosX = 0f
    private var frozenPosY = 0f

    private class AlphaTrack(
        val layer: SurfaceControl, val from: Float, val to: Float,
        val start: Long, val duration: Long
    )

    private class PendingLayer(
        val snap: SurfaceControl?,
        var buf: SnapBuf?,
        val root: SurfaceControl?,
        val frozen: SurfaceControl?,
        val tokenId: String,
        val shrinking: Boolean,
        val waitSince: Long = 0L
    ) {
        var readyLastFrame = false
    }

    // 缓存、活动镜像和延迟清理各自持有独立引用，最后一个引用释放时才回收底层资源。
    private class SnapBuf(
        val buffer: HardwareBuffer, val hw: Bitmap?, private val refs: AtomicInteger = AtomicInteger(1)
    ) {
        private var closed = false

        @Synchronized fun share(): SnapBuf? {
            if (closed || hw == null || hw.isRecycled || buffer.isClosed) return null
            refs.incrementAndGet()
            return SnapBuf(buffer, hw, refs)
        }

        @Synchronized fun close() {
            if (closed) return
            closed = true
            if (refs.decrementAndGet() != 0) return
            runCatching { buffer.close() }
            runCatching { hw?.recycle() }
        }
    }

    private class RecentFrame(
        val view: View, val root: SurfaceControl, val rotation: Int, val buf: SnapBuf,
        var revision: Int, var at: Long, var minute: Long
    )

    private fun clearRecentLocked() {
        recent?.buf?.close()
        recent = null
        handler.removeCallbacks(expireRecent)
    }

    // 主线程刚绘制或逐像素比对过，此时 offLast 与缓存的硬件缓冲内容一致。
    private fun rememberFrame(view: View, buf: SnapBuf) {
        val root = statusRoot ?: return
        val rotation = view.display?.rotation ?: return
        synchronized(lock) {
            if (view !== statusView || root !== statusRoot || !root.isValid) return
            val frame = recent
            val now = SystemClock.elapsedRealtime()
            val minute = System.currentTimeMillis() / 60000L
            if (frame != null && frame.buf.buffer === buf.buffer && frame.view === view &&
                frame.root === root && frame.rotation == rotation) {
                frame.revision = sourceRevision.get()
                frame.at = now
                frame.minute = minute
                return
            }
            val shared = buf.share()
            if (frame == null && shared != null) handler.postDelayed(expireRecent, RECENT_FRAME_MS)
            frame?.buf?.close()
            recent = shared?.let { RecentFrame(view, root, rotation, it, sourceRevision.get(), now, minute) }
        }
    }

    private fun recentBuffer(view: View, w: Int, h: Int, verified: Boolean): SnapBuf? {
        val rotation = view.display?.rotation ?: return null
        synchronized(lock) {
            val frame = recent ?: return null
            if (frame.root !== statusRoot || view !== statusView || frame.view !== view ||
                !frame.root.isValid || frame.rotation != rotation || frame.buf.buffer.width != w ||
                frame.buf.buffer.height != h || SystemClock.elapsedRealtime() - frame.at >= RECENT_FRAME_MS ||
                frame.minute != System.currentTimeMillis() / 60000L) {
                clearRecentLocked()
                return null
            }
            // Shell 快速路径只接受原栏没有重绘、换色或请求布局的帧。其余情况由主线程比对像素。
            if (!verified && (frame.revision != sourceRevision.get() || view.isDirty || view.isLayoutRequested)) return null
            return frame.buf.share()
        }
    }

    private class SavedView(
        val v: View,
        val vis: Int,
        val alpha: Float,
        val tx: Float,
        val ty: Float
    )

    private class TokenInfo(
        val token: Any,
        val tokenId: String,
        val seq: Long,
        val at: Long,
        val type: Int,
        val mode: Int,
        val opening: Boolean,
        val shrinking: Boolean,
        val scopeOk: Boolean,
        val taskId: Int,
        val parent: SurfaceControl?,
        val frozenParent: SurfaceControl?,
        val reopen: Boolean,
        var active: Boolean = false
    ) {
        val hasDirection: Boolean get() = opening || shrinking
        val mergeable: Boolean get() = hasDirection && parent != null && parent.isValid
    }


    private class CaptureResult(
        val buf: SnapBuf?,
        val offsetX: Float = 0f,
        val offsetY: Float = 0f
    )

    private var framePosted = false
    private val tick = Choreographer.FrameCallback { frameTimeNanos -> onTick(frameTimeNanos / 1_000_000L) }
    private val postFrame = Runnable { Choreographer.getInstance().postFrameCallback(tick) }

    private fun log(text: String) {
        HookRuntime.log("BAR_F1 $text")
    }

    private fun layerId(sc: SurfaceControl?): String = when {
        sc == null -> "-"
        !sc.isValid -> "invalid"
        else -> runCatching {
            SurfaceControl::class.java.getMethod("getLayerId").invoke(sc).toString()
        }.getOrDefault("valid")
    }

    private fun id(token: Any?) = System.identityHashCode(token).toString(16)
    private fun Any.opt(name: String): Any? = runCatching { javaClass.getMethod(name).invoke(this) }.getOrNull()
    private fun Any.field(name: String): Any? = runCatching { javaClass.getField(name).get(this) }.getOrNull()

    private fun currentRootSurface(view: View): SurfaceControl? = runCatching {
        val root = view.javaClass.getMethod("getViewRootImpl").invoke(view)
        root?.javaClass?.getMethod("getSurfaceControl")?.invoke(root) as? SurfaceControl
    }.getOrNull()

    private fun lpInfo(view: View): String = runCatching {
        val lp = view.layoutParams as? WindowManager.LayoutParams
        if (lp == null) "lp=null"
        else "lp(t=${lp.type},g=${lp.gravity},x=${lp.x},y=${lp.y},w=${lp.width},h=${lp.height}," +
            "flags=${lp.flags})"
    }.getOrDefault("lp=err")

    private fun newTransaction(): Any = Class.forName("android.view.SurfaceControl\$Transaction")
        .getConstructor().newInstance()

    @Volatile private var statusSession = true

    private fun txDo(tx: Any, name: String, vararg args: Any?) {
        if (!statusSession && name == "setAlpha" && args[0] === statusRoot) return
        val m = tx.javaClass.methods.first { it.name == name && it.parameterCount == args.size }
        m.invoke(tx, *args)
        if (name == "setAlpha" || name == "reparent") runCatching {
            val layer = args[0] as SurfaceControl
            if (name == "setAlpha") HandleFollow.alpha(tx, layer, args[1] as Float)
            else HandleFollow.reparent(tx, layer, args[1] as? SurfaceControl)
        }.onFailure(HandleFollow::failure)
    }

    private fun txSetBuffer(tx: Any, sc: SurfaceControl, buffer: HardwareBuffer) {
        val m = tx.javaClass.methods.first { m ->
            m.name == "setBuffer" && m.parameterCount == 2 &&
                m.parameterTypes[1].name == "android.hardware.HardwareBuffer"
        }
        m.invoke(tx, sc, buffer)
    }

    private fun release(sc: SurfaceControl?) {
        if (sc == null) return
        runCatching { HandleFollow.release(sc) }.onFailure(HandleFollow::failure)
        runCatching { SurfaceControl::class.java.getMethod("release").invoke(sc) }
    }

    /** 取一份独立 SurfaceControl 引用（用于缓存被合并过渡的目标任务父容器）。 */
    private fun copySurfaceControl(sc: SurfaceControl): SurfaceControl? = runCatching {
        SurfaceControl::class.java
            .getConstructor(SurfaceControl::class.java, String::class.java)
            .newInstance(sc, "BarFollowMirror") as SurfaceControl
    }.onFailure { log("copy SurfaceControl 失败 $it") }.getOrNull()

    private class AppTask(val tid: Int, val mode: Int, val parent: SurfaceControl?)

    private fun isOpeningMode(mode: Int): Boolean = mode == TRANSIT_OPEN || mode == TRANSIT_TO_FRONT
    private fun isShrinkingMode(mode: Int): Boolean = mode == TRANSIT_TO_BACK || mode == TRANSIT_CLOSE

    /**
     * 解析过渡语义（onReady 时调用）。记录每个 onReady 过渡的方向/目标任务/父容器独立引用，
     * 供 onMerged 重定向（双向）与 onFinished 排队交接使用。每次 onReady 只解析一次，不立即接管会话。
     */
    private fun parseReady(token: Any, info: Any, type: Int, at: Long): TokenInfo? {
        val changes = info.opt("getChanges") as? List<*> ?: return null
        var appCount = 0
        var homeCount = 0
        var homeParent: SurfaceControl? = null
        var homeToBack = false
        val appTasks = ArrayList<AppTask>()
        for (c in changes) {
            val task = c?.opt("getTaskInfo") ?: continue
            val mode = c?.opt("getMode") as? Int ?: -1
            val activityType = task.opt("getActivityType") as? Int
            val windowingMode = task.opt("getWindowingMode") as? Int
            val display = task.field("displayId") as? Int
            if (activityType == 2 && display == 0) {
                homeCount++
                val hp = task.field("mStatusBarParent") as? SurfaceControl
                if (hp != null && hp.isValid) {
                    homeParent = hp
                    homeToBack = mode == TRANSIT_TO_BACK
                }
            }
            if (activityType == 1 && windowingMode == 1 && display == 0) {
                appCount++
                val tid = task.field("taskId") as? Int ?: -1
                val p = task.field("mStatusBarParent") as? SurfaceControl
                appTasks.add(AppTask(tid, mode, if (p != null && p.isValid) p else null))
            }
        }
        val single = if (appTasks.size == 1) appTasks[0] else null
        // 单应用任务直接用其语义；多应用/切换应用时优先正在打开的应用任务，否则取最后一个带父容器的应用任务
        val pick = single ?: appTasks.firstOrNull { isOpeningMode(it.mode) && it.parent != null }
            ?: appTasks.lastOrNull { it.parent != null }
        val mode = pick?.mode ?: -1
        val opening = isOpeningMode(mode)
        val shrinking = isShrinkingMode(mode)
        val scopeOk = appCount == 1 && homeCount >= 1 && single != null && single.parent != null &&
            (opening || shrinking) && type != TRANSIT_MIUI_CHANGE
        // 仅允许正在收缩的全屏任务被明确的打开目标打断，常规应用间切换不建会话。
        val reopen = opening && pick != null && pick.tid > 0 && synchronized(lock) {
            activeToken != null && shrinkMode && (scopeOk ||
                (isOpeningMode(type) && appTasks.count { isOpeningMode(it.mode) } == 1 &&
                    appTasks.any { it.tid == taskId && (it == pick || isShrinkingMode(it.mode) || it.mode == TRANSIT_CHANGE) }))
        }
        val wantParent = (scopeOk || pick != null) && (opening || shrinking) && pick?.parent != null
        val cpParent = if (wantParent) copySurfaceControl(pick!!.parent!!) else null
        // 桌面点回已有任务时外层仍为 OPEN，应用为 TO_FRONT、桌面为 TO_BACK。
        val needFrozen = scopeOk && type == TRANSIT_OPEN &&
            (mode == TRANSIT_OPEN || (mode == TRANSIT_TO_FRONT && homeToBack && !reopen))
        val cpHome = if (needFrozen && homeParent != null) copySurfaceControl(homeParent) else null
        val seq = tokenSeq + 1L
        tokenSeq = seq
        return TokenInfo(
            token, id(token), seq, at, type, mode, opening, shrinking, scopeOk,
            pick?.tid ?: -1, cpParent, cpHome, reopen
        )
    }

    /** 淘汰过期/超量的 onReady 记录（保留 active 会话的条目），释放其父容器引用。必须在 lock 内调用。 */
    private fun pruneTokenInfosLocked(now: Long) {
        if (tokenInfos.size <= 24) {
            val it = tokenInfos.entries.iterator()
            while (it.hasNext()) {
                val e = it.next()
                if (!e.value.active && now - e.value.at > 5000L) {
                    releaseInfoLocked(e.value)
                    it.remove()
                }
            }
            return
        }
        val sorted = tokenInfos.values.sortedBy { it.seq }
        for (info in sorted) {
            if (tokenInfos.size <= 16) break
            if (info.active) continue
            tokenInfos.remove(info.tokenId)?.let { releaseInfoLocked(it) }
        }
    }

    private fun releaseInfoLocked(info: TokenInfo) {
        info.parent?.let { release(it) }
        info.frozenParent?.let { release(it) }
    }

    private fun clearTokenInfosLocked() {
        for (e in tokenInfos.values) releaseInfoLocked(e)
        tokenInfos.clear()
        releaseMergeKeepLocked()
    }

    private fun releaseMergeKeepLocked() {
        mergeKeepParent?.let { release(it) }
        mergeKeepParent = null
    }

    fun install(module: XposedModule, loader: ClassLoader) {
        if (!installed.compareAndSet(false, true)) return
        runCatching { HandleFollow.install(module, loader) }.onFailure(HandleFollow::failure)
        fun after(type: String, method: String, action: (Any) -> Unit) {
            runCatching {
                val m = Class.forName(type, false, loader).getDeclaredMethod(method)
                module.hook(m).intercept(object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        val result = chain.proceed()
                        runCatching { chain.getThisObject()?.let(action) }
                            .onFailure { log("$method 异常 $it") }
                        return result
                    }
                })
            }.onFailure { log("无法挂载 $type.$method $it") }
        }
        runCatching {
            val callback = Class.forName("com.android.wm.shell.recents.RecentsTransitionHandler\$1", false, loader)
            val method = callback.getDeclaredMethod("onGestureStateUpdated", Integer.TYPE)
            module.hook(method).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val state = chain.getArg(0) as? Int
                    val seq = synchronized(lock) { intentSeq }
                    val result = chain.proceed()
                    if (state != null) runCatching { onGesture(state, seq) }
                        .onFailure { log("gesture 异常 $it") }
                    return result
                }
            })
        }.onFailure { log("gesture 不可用，保留 finish 恢复 $it") }
        runCatching {
            val type = Class.forName("com.android.wm.shell.recents.RecentsTransitionHandler", false, loader)
            val method = type.getDeclaredMethod("resetTimeoutAnimationByController", IBinder::class.java)
            module.hook(method).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val token = chain.getArg(0) as? IBinder
                    val result = chain.proceed()
                    if (token != null) runCatching { onControllerReset(token) }
                        .onFailure { log("reuse 异常 $it") }
                    return result
                }
            })
        }.onFailure { log("复用回调不可用，保留手势及过渡处理 $it") }
        after("com.android.wm.shell.transition.Transitions", "onInit") { shell ->
            val type = shell.javaClass
            val observer = Class.forName(type.name + "\$TransitionObserver", false, type.classLoader)
            val proxy = Proxy.newProxyInstance(observer.classLoader, arrayOf(observer)) { self, method, args ->
                when (method.name) {
                    "hashCode" -> System.identityHashCode(self)
                    "equals" -> self === args?.firstOrNull()
                    "toString" -> "BarFollowMirror"
                    else -> {
                        if (args != null) {
                            runCatching {
                                when (method.name) {
                                    "onTransitionReady" -> onReady(args)
                                    "onTransitionMerged" -> onMerged(args)
                                    "onTransitionFinished" -> onFinished(args)
                                }
                            }.onFailure { log("${method.name} 异常 $it") }
                        }
                        null
                    }
                }
            }
            type.getMethod("registerObserver", observer).invoke(shell, proxy)
            log("已注册 Shell 观察者")
        }
        after("com.android.systemui.statusbar.window.StatusBarWindowView", "onAttachedToWindow") { obj ->
            val view = obj as View
            view.postDelayed({ captureSource(view) }, 500L)
        }
        after("com.android.systemui.statusbar.window.StatusBarWindowView", "onDetachedFromWindow") {
            statusView?.viewTreeObserver?.takeIf { it.isAlive }?.removeOnDrawListener(sourceDraw)
            resetAll("viewDetach")
            statusRoot = null
            statusView = null
            handler.removeCallbacks(refreshRunnable)
            releaseOffBitmapsOnMain()
            forceViewsOwner = null
            forceViews = emptyList()
            hwCacheViewsOwner = null
            hwCacheViews = emptyList()
            islandShiftViews = emptyList()
            readinessViews = emptyList()
            barContainerOwner = null
            barContainer = null
            barOffX = 0f
            barOffY = 0f
        }

        fun afterArgs(type: String, method: String, params: Array<Class<*>>, action: (XposedInterface.Chain) -> Unit) {
            runCatching {
                val m = Class.forName(type, false, loader).getDeclaredMethod(method, *params)
                module.hook(m).intercept(object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        val result = chain.proceed()
                        runCatching { action(chain) }.onFailure { log("$method 异常 $it") }
                        return result
                    }
                })
            }.onFailure { log("无法挂载 $type.$method $it") }
        }
        val boolT = Boolean::class.javaPrimitiveType!!
        afterArgs(
            "com.android.systemui.statusbar.phone.LightBarTransitionsController",
            "setIconsDark",
            arrayOf(boolT, boolT, boolT)
        ) { chain ->
            val self = chain.getThisObject() ?: return@afterArgs
            val applier = (self.field("mApplier")?.javaClass?.name ?: "")
            if (!applier.contains("DarkIconDispatcherImpl")) return@afterArgs
            notifyTintActivity()
        }
        afterArgs(
            "com.android.systemui.statusbar.phone.DarkIconDispatcherImpl",
            "applyDarkIntensity",
            arrayOf(Float::class.javaPrimitiveType!!)
        ) { chain ->
            val v = chain.getArg(0) as? Float ?: return@afterArgs
            val last = lastTintVal
            if (last >= 0f && kotlin.math.abs(v - last) <= 0.01f) return@afterArgs
            lastTintVal = v
            notifyTintActivity()
        }
    }

    private fun captureSource(view: View) {
        if (!view.isAttachedToWindow) return
        runCatching {
            val sc = currentRootSurface(view)
            if (sc != null && sc.isValid) {
                if (statusView !== view || statusRoot !== sc) {
                    synchronized(lock) { clearRecentLocked() }
                    hasLast = false
                }
                if (statusView !== view) {
                    statusView?.viewTreeObserver?.takeIf { it.isAlive }?.removeOnDrawListener(sourceDraw)
                    view.viewTreeObserver.addOnDrawListener(sourceDraw)
                    forceViewsOwner = null
                    forceViews = emptyList()
                    hwCacheViewsOwner = null
                    hwCacheViews = emptyList()
                    islandShiftViews = emptyList()
                    readinessViews = emptyList()
                }
                if (statusView !== view) {
                    barContainerOwner = null
                    barContainer = null
                    barOffX = 0f
                    barOffY = 0f
                }
                statusRoot = sc
                statusView = view
                log("source ready layer=${layerId(sc)} view=${view.width}x${view.height} ${lpInfo(view)}")
            } else {
                log("source 无效")
            }
        }.onFailure { log("captureSource 异常 $it") }
    }

    // ---------- 动画 ----------

    private fun onTick(now: Long) {
        val done = synchronized(lock) {
            framePosted = false
            var tx: Any? = null
            fun advance(a: AlphaTrack?, update: (Float) -> Unit): AlphaTrack? {
                if (a == null || !a.layer.isValid) return null
                if (now < a.start) return a
                val t = ((now - a.start).toFloat() / a.duration).coerceAtMost(1f)
                val alpha = if (t == 1f) a.to else a.from + (a.to - a.from) * t * t * (3f - 2f * t)
                val transaction = tx ?: newTransaction().also { tx = it }
                txDo(transaction, "setAlpha", a.layer, alpha)
                update(alpha)
                return if (t == 1f) null else a
            }
            rootTrack = advance(rootTrack) { currentRootAlpha = it }
            snapTrack = advance(snapTrack) { currentSnapAlpha = it }
            frozenTrack = advance(frozenTrack) { currentFrozenAlpha = it }
            tx?.let { transaction ->
                runCatching { txDo(transaction, "apply") }.onFailure { log("fade apply 失败 $it") }
            }
            if (rootTrack != null || snapTrack != null || frozenTrack != null) {
                scheduleTickLocked()
                null
            } else fadeDone.also { fadeDone = null }
        }
        if (done != null) runCatching { done.invoke() }.onFailure { log("fade onDone 异常 $it") }
        watchVisibleMirror()
    }

    // 主线程读取真实 View 状态，避开离屏绘制临时覆盖的 alpha 和 visibility。
    private fun originalReady(): Boolean {
        val view = statusView ?: return false
        if (!view.isShown || view.windowVisibility != View.VISIBLE || view.alpha < 0.999f) return false
        ensureForceViews(view)
        for (anchor in readinessViews) {
            if (anchor.visibility == View.GONE) continue
            if (!anchor.isShown) return false
            var v: View? = anchor
            while (v != null && v !== view) {
                if (v.alpha < 0.999f) return false
                v = v.parent as? View
            }
        }
        return true
    }

    private fun watchVisibleMirror() {
        if (!statusSession) return
        synchronized(lock) {
            if (refreshLayerLocked() == null || currentSnapAlpha <= 0f) return
            val p = pending.lastOrNull()
            if (p != null && p.waitSince != 0L) {
                val ready = originalReady()
                // 给原栏一次正常的绘制机会，避免交接到上帧仍被系统隐藏的内容。
                if (ready && p.readyLastFrame) {
                    finishReturnLocked(p, "ready")
                    return
                }
                p.readyLastFrame = ready
            }
            scheduleTickLocked()
            if (!islandMoved(record = false)) return
        }
        handler.removeCallbacks(refreshRunnable)
        onRefreshTick()
    }

    private fun scheduleTickLocked() {
        if (framePosted) return
        framePosted = true
        if (Looper.myLooper() == handler.looper) postFrame.run() else handler.post(postFrame)
    }

    /** 必须在 lock 内调用。 */
    private fun startFadeLocked(
        doRoot: Boolean,
        root: SurfaceControl?,
        rootFrom: Float,
        rootTo: Float,
        doSnap: Boolean,
        snapSc: SurfaceControl?,
        snapFrom: Float,
        snapTo: Float,
        durationMs: Long,
        delayMs: Long = 0L,
        onDone: (() -> Unit)?,
        doFrozen: Boolean = false,
        frozenSc: SurfaceControl? = null,
        frozenFrom: Float = 0f,
        frozenTo: Float = 0f
    ) {
        val start = SystemClock.uptimeMillis() + delayMs
        if (doRoot && root != null && (rootTrack?.layer !== root || rootTrack?.to != rootTo)) {
            rootTrack = AlphaTrack(root, rootFrom, rootTo, start, durationMs)
        }
        if (doSnap && snapSc != null) snapTrack = AlphaTrack(snapSc, snapFrom, snapTo, start, durationMs)
        if (doFrozen && frozenSc != null) frozenTrack = AlphaTrack(frozenSc, frozenFrom, frozenTo, start, durationMs)
        fadeDone = onDone
        scheduleTickLocked()
    }

    private fun cancelFadeLocked(keepRoot: Boolean = false) {
        if (!keepRoot) rootTrack = null
        snapTrack = null
        frozenTrack = null
        fadeDone = null
        // 已投递的帧只读取当前轨道，取消后为空操作，新动画可直接复用该帧。
    }

    private fun startSessionFade(token: Any) {
        synchronized(lock) {
            if (activeToken == null || activeToken !== token || snap == null) return
            val s = snap
            val r = statusRoot
            if (shrinkMode) {
                if (previewSeq != 0L) return
                startFadeLocked(
                    doRoot = false, root = r, rootFrom = currentRootAlpha, rootTo = currentRootAlpha,
                    doSnap = true, snapSc = s, snapFrom = currentSnapAlpha, snapTo = 0f,
                    durationMs = START_FADE_MS, delayMs = SHRINK_HOLD_MS, onDone = null
                )
            } else {
                val f = frozenSc
                val snapIn = currentSnapAlpha < 0.999f
                if (f != null && f.isValid) {
                    startFadeLocked(
                        doRoot = false, root = r, rootFrom = currentRootAlpha, rootTo = currentRootAlpha,
                        doSnap = snapIn, snapSc = s, snapFrom = currentSnapAlpha, snapTo = 1f,
                        durationMs = START_FADE_MS, onDone = null,
                        doFrozen = true, frozenSc = f, frozenFrom = 1f, frozenTo = 0f
                    )
                } else if (snapIn) {
                    startFadeLocked(
                        doRoot = false, root = r, rootFrom = currentRootAlpha, rootTo = currentRootAlpha,
                        doSnap = true, snapSc = s, snapFrom = currentSnapAlpha, snapTo = 1f,
                        durationMs = START_FADE_MS, onDone = null
                    )
                }
            }
        }
    }

    // ---------- 清理 ----------

    private fun restoreRootAlpha(reason: String) {
        val r = statusRoot ?: return
        if (!r.isValid) return
        runCatching {
            val tx = newTransaction()
            txDo(tx, "setAlpha", r, 1f)
            txDo(tx, "apply")
        }.onFailure { log("restoreRootAlpha 失败 reason=$reason $it") }
        synchronized(lock) { currentRootAlpha = 1f }
    }

    private fun detachPending(tx: Any, p: PendingLayer) {
        p.snap?.takeIf { it.isValid }?.let { txDo(tx, "reparent", it, null) }
        p.frozen?.takeIf { it.isValid }?.let { txDo(tx, "reparent", it, null) }
    }

    private fun releasePending(p: PendingLayer) {
        if (p.waitSince != 0L) handler.removeCallbacksAndMessages(p)
        release(p.snap)
        release(p.frozen)
        p.buf?.close()
    }

    // 锁内转移所有权。旧层由 SurfaceFlinger 持有至交接事务生效，清理时不得关闭新会话的缓冲。
    private fun takeReopenBufferLocked(root: SurfaceControl, w: Int, h: Int): SnapBuf? {
        val old = pending.lastOrNull { it.shrinking && it.root === root } ?: return null
        val buf = old.buf ?: return null
        if (buf.hw == null || buf.hw.isRecycled || buf.buffer.isClosed ||
            buf.buffer.width != w || buf.buffer.height != h) return null
        old.buf = null
        return buf
    }

    private fun disposePending(p: PendingLayer, reason: String) {
        synchronized(lock) {
            if (!pending.remove(p)) return
        }
        runCatching {
            val tx = newTransaction()
            detachPending(tx, p)
            txDo(tx, "apply")
        }.onFailure { log("dispose 事务失败 reason=$reason $it") }
        releasePending(p)
    }

    /** 看门狗 / detach：强制清理活动会话与所有待释放层，恢复原栏 alpha=1。 */
    private fun resetAll(reason: String) {
        var s: SurfaceControl? = null
        var buf: SnapBuf? = null
        var fz: SurfaceControl? = null
        var root: SurfaceControl? = null
        var type = -1
        var info = ""
        var items: List<PendingLayer> = emptyList()
        synchronized(lock) {
            clearRecentLocked()
            if (activeToken == null && pending.isEmpty() && currentRootAlpha == 1f && frozenSc == null &&
                tokenInfos.isEmpty() && mergeKeepParent == null) return
            cancelFadeLocked()
            handler.removeCallbacks(watchdog)
            handler.removeCallbacks(refreshRunnable)
            nextRefreshAt = 0L
            pulseUntil = 0L
            s = snap
            buf = snapBuf
            fz = frozenSc
            root = statusRoot
            type = transType
            items = pending.toList()
            pending.clear()
            info = "tok=${id(activeToken)} task=#$taskId parent=$parentId type=$type snap=${layerId(s)} frozen=${layerId(fz)}"
            activeToken = null
            snap = null
            snapBuf = null
            frozenSc = null
            taskId = -1
            transType = -1
            shrinkMode = false
            clearTokenInfosLocked()
            val tx = newTransaction()
            var any = false
            if (s != null && s.isValid) {
                txDo(tx, "reparent", s, null)
                any = true
            }
            if (fz != null && fz.isValid) {
                txDo(tx, "reparent", fz, null)
                any = true
            }
            for (p in items) {
                detachPending(tx, p)
                any = true
            }
            if (currentRootAlpha != 1f && root != null && root.isValid) {
                txDo(tx, "setAlpha", root, 1f)
                any = true
            }
            if (any) runCatching { txDo(tx, "apply") }.onFailure { log("reset apply 失败 $it") }
            release(s)
            release(fz)
            buf?.close()
            for (p in items) releasePending(p)
            currentRootAlpha = 1f
            currentSnapAlpha = 1f
        }
        log("reset reason=$reason $info pending=${items.size}")
    }

    // ---------- 过渡回调 ----------

    // 桌面复用同一过渡反向打开时没有新的 Ready。续时本身没有方向，只接受当前回桌面会话。
    private fun onControllerReset(token: IBinder) {
        synchronized(lock) {
            val active = activeToken ?: return
            if (active !== token || !shrinkMode || !homeIntent || previewSeq != 0L ||
                snap?.isValid != true || statusRoot?.isValid != true) {
                return
            }
            val tx = newTransaction()
            showAppLocked(tx)
            txDo(tx, "apply")
            // 保留 shrinkMode 和 token，下一次 HOME 仍由 onGesture 启动收缩。
            homeIntent = false
            returningToApp = true
        }
    }

    // OPEN 可能被桌面直接反向复用。回桌面时由原栏接替尚未淡完的冻结层，进多任务仍隐藏原栏。
    private fun reverseToShrinkLocked(
        tx: Any, layer: SurfaceControl, root: SurfaceControl, toHome: Boolean = false
    ): SurfaceControl? {
        val frozen = frozenSc
        val startAlpha = if (toHome && frozen != null && frozen.isValid) currentFrozenAlpha else 0f
        txDo(tx, "setAlpha", root, startAlpha)
        if (frozen != null && frozen.isValid) txDo(tx, "reparent", frozen, null)
        frozenSc = null
        currentFrozenAlpha = 0f
        cancelFadeLocked()
        homeIntent = toHome
        returningToApp = false
        shrinkMode = true
        currentRootAlpha = startAlpha
        val now = SystemClock.uptimeMillis()
        if (toHome && startAlpha < 1f) rootTrack = AlphaTrack(root, startAlpha, 1f, now, OPEN_FINISH_MS)
        snapTrack = AlphaTrack(layer, currentSnapAlpha, 0f, now, START_FADE_MS)
        scheduleTickLocked()
        return frozen
    }

    // Launcher 的回调没有 token，跨会话或已有更新的打开请求时不消费。
    private fun onGesture(state: Int, seq: Long) {
        synchronized(lock) {
            val token = activeToken ?: return
            if (seq != intentSeq || previewSeq != 0L) return
            HandleFollow.gesture(state)
            val root = statusRoot?.takeIf { it.isValid } ?: return
            if ((state == 1 || state == 0 || state == 15) && (!shrinkMode || returningToApp)) {
                val layer = snap?.takeIf { it.isValid } ?: return
                val tx = newTransaction()
                val frozen = reverseToShrinkLocked(tx, layer, root, toHome = state == 1)
                try {
                    txDo(tx, "apply")
                } finally {
                    release(frozen)
                }
                return
            }
            if (!shrinkMode) return
            // 仅收到手势打开信号、尚无打开过渡时，反向手势可以重新启动收缩。
            if ((state == 1 || state == 0 || state == 15) && snapTrack == null && currentSnapAlpha == 1f) {
                startSessionFade(token)
            }
            when (state) {
                1 -> {
                    if (homeIntent) return
                    returningToApp = false
                    homeIntent = true
                    revealHomeLocked(root)
                }
                0, 15, 2, 7, 9, 13 -> {
                    homeIntent = false
                    returningToApp = state == 7 || state == 9 || state == 13
                    rootTrack = null
                    if (state == 0 || state == 15) {
                        if (currentRootAlpha == 0f) return
                        val tx = newTransaction()
                        txDo(tx, "setAlpha", root, 0f)
                        txDo(tx, "apply")
                        currentRootAlpha = 0f
                    } else {
                        val tx = newTransaction()
                        showAppLocked(tx)
                        txDo(tx, "apply")
                    }
                }
            }
        }
    }

    private fun revealHomeLocked(root: SurfaceControl) {
        rootTrack = AlphaTrack(root, currentRootAlpha, 1f, SystemClock.uptimeMillis(), OPEN_FINISH_MS)
        scheduleTickLocked()
    }

    private fun showAppLocked(tx: Any) {
        val layer = snap?.takeIf { it.isValid } ?: return
        cancelFadeLocked()
        statusRoot?.takeIf { it.isValid }?.let {
            txDo(tx, "setAlpha", it, 0f)
            currentRootAlpha = 0f
        }
        HandleFollow.returnToApp(layer)
        txDo(tx, "setAlpha", layer, 1f)
        if (currentSnapAlpha == 0f) {
            handler.post {
                if (synchronized(lock) { snap === layer && activeToken != null && currentSnapAlpha > 0f }) {
                    handler.removeCallbacks(refreshRunnable)
                    onRefreshTick()
                }
            }
        }
        currentSnapAlpha = 1f
        scheduleTickLocked()
    }

    private fun onReady(args: Array<out Any?>) {
        // 「状态栏跟随」为测试功能，默认关（系统属性由模块 App 推送，每次过渡现读，切换无需重启 SystemUI）
        val withStatus = HookRuntime.systemProperty(StatusBarFollowFlag.PROP).trim() == "1"
        if (!withStatus && !HandleFollow.available()) return
        if (statusSession != withStatus) {
            resetAll("mode")
            statusSession = withStatus
        }
        val readyAt = SystemClock.uptimeMillis()
        val token = args[0] ?: return
        val infoObj = args[1] ?: return
        val type = infoObj.opt("getType") as? Int ?: return
        // 1022 是 Recents 回应用时 app 任务 CHANGE 收尾过渡（仅应用任务、无桌面任务），忽略
        if (type == TRANSIT_MIUI_CHANGE) return
        val root = statusRoot
        if (root == null || !root.isValid) {
            return
        }
        val parsed = parseReady(token, infoObj, type, readyAt) ?: return
        val key = id(token)
        synchronized(lock) {
            pruneTokenInfosLocked(readyAt)
            tokenInfos.remove(key)?.let { releaseInfoLocked(it) }
            tokenInfos[key] = parsed
            if (parsed.reopen && parsed.mergeable && activeToken != null && shrinkMode) {
                // Ready 即恢复可见性，父层及 token 所有权仍等 merge 或交接确认。
                previewSeq = parsed.seq
                val tx = newTransaction()
                showAppLocked(tx)
                txDo(tx, "apply")
                return
            }
            if (!parsed.scopeOk) {
                return
            }
            if (activeToken != null) {
                // 记录语义但不抢占正在播放的会话：等系统 onMerged 重定向（双向），或旧过渡 finish 时交接
                return
            }
        }
        startSession(parsed, token, root)
    }

    /**
     * 启动一次快照会话（主线程，activeToken 必须为空）。挂载属性写入独立事务并立即 apply，
     * 不依赖过渡的 startT（startT 在过渡被合并时会延迟到其他过渡 finish 才 apply）。
     */
    private fun startSession(info: TokenInfo, token: Any, root: SurfaceControl) {
        val opening = info.opening
        val shrinking = info.shrinking
        val parent = info.parent
        if (parent == null || !parent.isValid) {
            synchronized(lock) { tokenInfos.remove(info.tokenId)?.let { releaseInfoLocked(it) } }
            return
        }
        // 打开应用（OPEN / TO_FRONT）：快照从 alpha 0 淡入，让“出现”也有过渡；收缩路径保持 alpha=1 接替原栏
        val immediate = opening && (info.reopen || synchronized(lock) { pending.any { it.shrinking } })
        val snapStartAlpha = if (opening && !immediate) 0f else 1f
        val view = statusView
        val w = view?.width ?: 0
        val h = view?.height ?: 0
        if (view == null || w <= 0 || h <= 0) {
            synchronized(lock) { tokenInfos.remove(info.tokenId)?.let { releaseInfoLocked(it) } }
            return
        }
        val reopen = if (statusSession && immediate) synchronized(lock) { takeReopenBufferLocked(root, w, h) } else null
        val reused = if (statusSession) reopen ?: recentBuffer(view, w, h, verified = false) else null
        val cap = if (statusSession && reused == null) captureOffscreenSync(view, w, h) else null
        var hold: SnapBuf? = null
        if (reused != null) {
            hold = reused
        } else if (cap?.buf != null) {
            hold = cap.buf
        } else if (statusSession) {
            // 离屏不可用（刚启动尚未绘制或转换缓冲失败）时退回 SF 抓取
            val hb = captureStatusBar(root, w, h)
            if (hb != null) {
                hold = SnapBuf(hb, null)
                handler.post {
                    hasLast = false
                    synchronized(lock) { clearRecentLocked() }
                }
                log("离屏不可用，已回退到系统抓取 tok=${id(token)}")
            }
        }
        if (statusSession && hold == null) {
            synchronized(lock) { tokenInfos.remove(info.tokenId)?.let { releaseInfoLocked(it) } }
            log("snapshot 捕获失败 tok=${id(token)} size=${w}x$h")
            return
        }
        // 防烧屏位移：OLEDScreenHelper 会周期性平移 status_bar_container；离屏位图保持无偏移，层位置施加同一偏移
        val offX = cap?.offsetX ?: barOffX
        val offY = cap?.offsetY ?: barOffY
        val sc = runCatching {
            SurfaceControl.Builder()
                .setName("BAR_F1_SNAPSHOT")
                .setBufferSize(w, h)
                .setFormat(PixelFormat.RGBA_8888)
                .build()
        }.onFailure { log("snapshot 建层失败 $it") }.getOrNull()
        if (sc == null || !sc.isValid) {
            hold?.close()
            synchronized(lock) { tokenInfos.remove(info.tokenId)?.let { releaseInfoLocked(it) } }
            log("snapshot 建层无效 tok=${id(token)}")
            return
        }
        var frozen: SurfaceControl? = null
        val frozenParent = if (immediate) null else info.frozenParent
        if (frozenParent != null && frozenParent.isValid) {
            frozen = runCatching {
                SurfaceControl.Builder()
                    .setName("BAR_F1_FROZEN")
                    .setBufferSize(w, h)
                    .setFormat(PixelFormat.RGBA_8888)
                    .build()
            }.onFailure { log("frozen 建层失败 $it") }.getOrNull()
            if (frozen != null && !frozen.isValid) {
                release(frozen)
                frozen = null
            }
            if (frozen == null) log("frozen 建层无效 home=${layerId(frozenParent)} tok=${id(token)}")
        }
        val tid = info.taskId
        synchronized(lock) {
            if (activeToken != null || statusRoot !== root || tokenInfos[info.tokenId] !== info) {
                release(sc)
                release(frozen)
                hold?.close()
                if (tokenInfos[info.tokenId] === info) tokenInfos.remove(info.tokenId)?.let { releaseInfoLocked(it) }
                return
            }
            // 原栏隐藏、撤下旧层和挂载新层一起提交，失败时不打断尚在进行的收尾动画。
            val ok = runCatching {
                val tx = newTransaction()
                for (p in pending) detachPending(tx, p)
                runCatching { HandleFollow.attach(tx, sc, parent, false) }.onFailure(HandleFollow::failure)
                txDo(tx, "reparent", sc, parent)
                if (hold != null) txSetBuffer(tx, sc, hold.buffer)
                txDo(tx, "setPosition", sc, offX, offY)
                txDo(tx, "setLayer", sc, 0x7fffffff)
                txDo(tx, "setAlpha", sc, snapStartAlpha)
                txDo(tx, "show", sc)
                if (frozen != null && frozenParent != null) {
                    runCatching { HandleFollow.attach(tx, frozen, frozenParent, true) }.onFailure(HandleFollow::failure)
                    txDo(tx, "reparent", frozen, frozenParent)
                    if (hold != null) txSetBuffer(tx, frozen, hold.buffer)
                    txDo(tx, "setPosition", frozen, offX, offY)
                    txDo(tx, "setLayer", frozen, 0x7fffffff)
                    txDo(tx, "setAlpha", frozen, 1f)
                    txDo(tx, "show", frozen)
                }
                txDo(tx, "setAlpha", root, 0f)
                txDo(tx, "apply")
            }.onFailure { log("mount 事务失败 $it") }.isSuccess
            if (!ok) {
                release(sc)
                release(frozen)
                hold?.close()
                tokenInfos.remove(info.tokenId)?.let { releaseInfoLocked(it) }
                return
            }
            cancelFadeLocked()
            for (p in pending) {
                releasePending(p)
            }
            pending.clear()
            HandleFollow.mounted(sc, shrinking, opening && frozen == null, immediate)
            currentRootAlpha = 0f
            activeToken = token
            intentSeq = info.seq
            previewSeq = 0L
            homeIntent = false
            snap = sc
            snapBuf = hold
            frozenSc = frozen
            currentFrozenAlpha = if (frozen != null) 1f else 0f
            taskId = tid
            parentId = layerId(parent)
            transType = info.type
            shrinkMode = shrinking
            returningToApp = info.mode == TRANSIT_TO_FRONT
            currentSnapAlpha = snapStartAlpha
            snapPosX = offX
            snapPosY = offY
            frozenPosX = offX
            frozenPosY = offY
            info.active = true
            handler.removeCallbacks(watchdog)
            handler.postDelayed(watchdog, WATCHDOG_MS)
            startSessionFade(token)
            scheduleTickLocked()
        }
        handler.post {
            pulseUntil = 0L
            nextRefreshAt = 0L
            if (reused != null && synchronized(lock) { activeToken === token && snap === sc }) {
                handler.removeCallbacks(refreshRunnable)
                onRefreshTick()
            } else {
                startRefreshLoop(token)
            }
        }
    }

    private fun checkPreviewLocked() {
        val token = activeToken ?: return
        if (previewSeq == 0L || !shrinkMode) return
        previewSeq = tokenInfos.values.filter { it.reopen && it.seq > intentSeq && it.mergeable }
            .maxOfOrNull { it.seq } ?: 0L
        if (previewSeq == 0L) {
            startSessionFade(token)
            if (homeIntent) statusRoot?.let { revealHomeLocked(it) }
        }
    }

    private fun onMerged(args: Array<out Any?>) {
        val from = args[0]
        val into = args[1]
        val fromKey = id(from)
        val intoKey = id(into)
        synchronized(lock) {
            val fi = tokenInfos[fromKey]
            val ii = if (intoKey != fromKey) tokenInfos[intoKey] else null
            // 较新的过渡携带用户最新意图：
            // - 新 ready 的过渡被合并进正在播放的过渡：from 较新（args[0]）
            // - 正在播放的过渡被 abort、新 ready 过渡接管：into 较新（args[1]）
            val newer = when {
                fi != null && ii != null -> if (fi.seq >= ii.seq) fi else ii
                fi != null -> fi
                else -> ii
            }
            val active = activeToken
            if (active == null) {
                tokenInfos.remove(fromKey)?.let { releaseInfoLocked(it) }
                return
            }
            val activeIsFrom = active === from
            val activeIsInto = active === into
            if (!activeIsFrom && !activeIsInto) {
                tokenInfos.remove(fromKey)?.let { releaseInfoLocked(it) }
                checkPreviewLocked()
                return
            }
            // 合并后最终只会以 into 触发 onFinished
            if (activeIsFrom) activeToken = into
            val actNow = activeToken
            if (newer != null && !newer.active && newer.seq > intentSeq && newer.seq >= previewSeq &&
                newer.mergeable && retargetLocked(newer)) {
                intentSeq = newer.seq
                previewSeq = 0L
            }
            // 消费记录：from 总被合并掉；into 若是排队记录则语义已用于重定向
            tokenInfos.remove(fromKey)?.let { releaseInfoLocked(it) }
            if (intoKey != fromKey) {
                val e = tokenInfos[intoKey]
                if (e != null && !e.active) tokenInfos.remove(intoKey)?.let { releaseInfoLocked(it) }
            }
            checkPreviewLocked()
            if (activeIsFrom && actNow != null) {
                handler.removeCallbacks(refreshRunnable)
                nextRefreshAt = 0L
                val t: Any = actNow
                handler.post {
                    val ok = synchronized(lock) { activeToken === t && snap != null }
                    if (ok) startRefreshLoop(t)
                }
            }
        }
    }

    /**
     * 按较新的过渡语义重定向当前活动会话（双向）：shrink→open（立即显示，撤冻结层）、
     * open→shrink（撤冻结层，快照从当前 alpha 直接渐隐）；
     * 目标任务变化时重新挂到新应用任务的 mStatusBarParent。
     */
    private fun retargetLocked(info: TokenInfo): Boolean {
        val s = snap ?: return false
        if (!s.isValid) return false
        val tx = newTransaction()
        var any = false
        if (info.taskId > 0 && info.parent != null && info.parent.isValid &&
            (info.taskId != taskId || layerId(info.parent) != parentId)) {
            txDo(tx, "reparent", s, info.parent)
            txDo(tx, "setPosition", s, snapPosX, snapPosY)
            any = true
            mergeKeepParent?.let { release(it) }
            mergeKeepParent = copySurfaceControl(info.parent)
            taskId = info.taskId
            parentId = layerId(info.parent)
        }
        var dropFz: SurfaceControl? = null
        if (info.opening) {
            returningToApp = info.mode == TRANSIT_TO_FRONT
            if (shrinkMode) {
                shrinkMode = false
                val fz = frozenSc
                if (fz != null) {
                    frozenSc = null
                    if (fz.isValid) {
                        txDo(tx, "reparent", fz, null)
                        any = true
                    }
                    dropFz = fz
                }
                homeIntent = false
                showAppLocked(tx)
                any = true
            }
        } else {
            val root = statusRoot
            if ((!shrinkMode || returningToApp || previewSeq != 0L) && root != null && root.isValid) {
                dropFz = reverseToShrinkLocked(tx, s, root)
                any = true
            }
        }
        if (any) runCatching { txDo(tx, "apply") }.onFailure { log("retarget apply 失败 $it") }
        if (dropFz != null) {
            release(dropFz)
        }
        return true
    }

    private fun onFinished(args: Array<out Any?>) {
        val token = args[0]
        val aborted = args[1] as? Boolean ?: false
        val tokenKey = id(token)
        var localSnap: SurfaceControl? = null
        var localBuf: SnapBuf? = null
        var localFrozen: SurfaceControl? = null
        var localRoot: SurfaceControl? = null
        val tokStr = tokenKey
        var next: TokenInfo? = null
        var wasShrinking = false
        var directReturn = false
        synchronized(lock) {
            if (activeToken == null || activeToken !== token) {
                val removed = tokenInfos.remove(tokenKey)
                if (removed != null) {
                    releaseInfoLocked(removed)
                    if (removed.seq == previewSeq) checkPreviewLocked()
                }
                return
            }
            localSnap = snap
            localBuf = snapBuf
            localFrozen = frozenSc
            localRoot = statusRoot
            directReturn = returningToApp && !aborted && previewSeq == 0L
            wasShrinking = shrinkMode && !returningToApp
            returningToApp = false
            // 立即释放接入资格：不再延迟；清理交给 pending/动画
            activeToken = null
            snap = null
            snapBuf = null
            frozenSc = null
            taskId = -1
            transType = -1
            shrinkMode = false
            releaseMergeKeepLocked()
            handler.removeCallbacks(watchdog)
            handler.removeCallbacks(refreshRunnable)
            handler.post { nextRefreshAt = 0L; pulseUntil = 0L }
            cancelFadeLocked(keepRoot = homeIntent)
            // 若有排队等待播放的过渡（onReady 已到、未被合并），直接交接，不给旧会话做恢复淡入
            val now = SystemClock.uptimeMillis()
            next = tokenInfos.values
                .filter { it.tokenId != tokenKey && !it.active && it.seq > intentSeq && (it.scopeOk || it.reopen) && it.mergeable && now - it.at <= 3000L }
                .maxByOrNull { it.seq }
            if (next != null) cancelFadeLocked()
            previewSeq = 0L
            homeIntent = false
            tokenInfos.remove(tokenKey)?.let { releaseInfoLocked(it) }
        }
        HandleFollow.finishing(localSnap, if (aborted) !wasShrinking else wasShrinking)
        val handoff = next
        if (handoff != null) {
            val old = PendingLayer(localSnap, localBuf, localRoot, localFrozen, tokStr, wasShrinking)
            synchronized(lock) { pending.add(old) }
            try {
                val root = statusRoot
                if (root != null && root.isValid) startSession(handoff, handoff.token, root)
            } finally {
                if (synchronized(lock) { activeToken == null }) {
                    disposePending(old, "handoffFail")
                    restoreRootAlpha("handoffFail")
                }
            }
            return
        }
        // 已有任务仍用单事务替换，等待时继续刷新，不占用新过渡的接入资格。
        if (directReturn && localRoot != null && localRoot.isValid && localSnap != null && localSnap.isValid &&
            currentSnapAlpha > 0f) {
            synchronized(lock) {
                val p = PendingLayer(localSnap, localBuf, localRoot, localFrozen, tokStr, false, SystemClock.uptimeMillis())
                pending.add(p)
                handler.postAtTime({
                    synchronized(lock) { finishReturnLocked(p, "timeout") }
                }, p, p.waitSince + OPEN_FINISH_MS)
                scheduleTickLocked()
                resumePendingRefresh(p)
            }
            return
        }
        if (localFrozen != null) dropFrozen(localFrozen, "finish")
        synchronized(lock) {
            val p = PendingLayer(localSnap, localBuf, localRoot, null, tokStr, wasShrinking)
            pending.add(p)
            val doSnapFade = localSnap != null && localSnap.isValid && currentSnapAlpha > 0.01f
            if (doSnapFade) resumePendingRefresh(p)
            if (currentRootAlpha != 1f || doSnapFade) {
                startFadeLocked(
                    doRoot = currentRootAlpha != 1f, root = localRoot, rootFrom = currentRootAlpha, rootTo = 1f,
                    doSnap = doSnapFade, snapSc = localSnap, snapFrom = currentSnapAlpha, snapTo = 0f,
                    durationMs = OPEN_FINISH_MS,
                    onDone = { disposePending(p, "finishFade") }
                )
            } else {
                handler.post { disposePending(p, "finishHidden") }
            }
        }
    }

    private fun finishReturnLocked(p: PendingLayer, reason: String) {
        if (activeToken != null || !pending.remove(p)) return
        val root = p.root
        val ok = runCatching {
            val tx = newTransaction()
            if (root != null && root.isValid) txDo(tx, "setAlpha", root, 1f)
            detachPending(tx, p)
            txDo(tx, "apply")
        }.onFailure { log("return atomic 失败 tok=${p.tokenId} $it") }.isSuccess
        if (reason == "timeout") log("原栏等待超时 tok=${p.tokenId}")
        if (!ok || root !== statusRoot) restoreRootAlpha("returnFallback")
        currentRootAlpha = 1f
        currentSnapAlpha = 0f
        releasePending(p)
    }

    // ---------- 离屏渲染与刷新 ----------

    private fun ensureOffBitmaps(w: Int, h: Int) {
        if (offDraw?.width == w && offDraw?.height == h && offLast?.width == w && offLast?.height == h) return
        synchronized(lock) { clearRecentLocked() }
        offDraw?.recycle()
        offLast?.recycle()
        offDraw = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        offLast = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        hasLast = false
        scanPixels = null
    }

    private fun releaseOffBitmaps() {
        offDraw?.recycle()
        offLast?.recycle()
        offDraw = null
        offLast = null
        hasLast = false
        scanPixels = null
    }

    private fun releaseOffBitmapsOnMain() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            handler.post { releaseOffBitmaps() }
        } else {
            releaseOffBitmaps()
        }
    }

    private fun ensureBarContainer(root: View) {
        if (barContainerOwner === root) return
        val res = root.resources
        val pkg = root.context.packageName ?: "com.android.systemui"
        val id = runCatching { res.getIdentifier("status_bar_container", "id", pkg) }.getOrDefault(0)
        barContainer = if (id != 0) runCatching { root.findViewById<View>(id) }.getOrNull() else null
        barContainerOwner = root
    }

    private fun ensureForceViews(root: View) {
        if (forceViewsOwner === root) return
        ensureBarContainer(root)
        val res = root.resources
        val pkg = root.context.packageName ?: "com.android.systemui"
        val names = arrayOf("clock", "notificationIcons", "system_icons")
        val list = ArrayList<View>()
        val anchors = ArrayList<View>(2)
        val seen = java.util.IdentityHashMap<View, Boolean>()
        for (name in names) {
            val id = runCatching { res.getIdentifier(name, "id", pkg) }.getOrDefault(0)
            if (id == 0) continue
            val target = runCatching { root.findViewById<View>(id) }.getOrNull() ?: continue
            if (name == "clock" || name == "system_icons") anchors.add(target)
            var p: View? = target
            while (p != null && p !== root) {
                if (seen.put(p, true) == null) list.add(p)
                p = p.parent as? View
            }
        }
        // 防烧屏位移施加在 status_bar_container 的 translation 上：离屏位图始终按无偏移绘制，
        // 偏移量单独施加到快照层位置（setPosition），保持与原状态栏对齐。
        val bc = barContainer
        if (bc != null && bc !== root && seen.put(bc, true) == null) list.add(bc)
        readinessViews = anchors
        forceViews = list
        forceViewsOwner = root
        val hw = ArrayList<View>()
        collectHardwareLayerViews(root, hw)
        hwCacheViews = hw
        hwCacheViewsOwner = root
        val shiftIds = arrayOf(
            "phone_status_bar_left_container", "fullscreen_notification_icon_area",
            "system_icon_area", "privacy_area"
        )
        val shiftViews = ArrayList<View>()
        for (name in shiftIds) {
            val id = runCatching { res.getIdentifier(name, "id", pkg) }.getOrDefault(0)
            if (id == 0) continue
            val v = runCatching { root.findViewById<View>(id) }.getOrNull() ?: continue
            if (shiftViews.none { it === v }) shiftViews.add(v)
        }
        islandShiftViews = shiftViews
        islandOffsets = FloatArray(shiftViews.size * 2)
    }

    // 位移与上次绘制时比较。静止时每帧仅读取四组坐标，不做位图扫描和上传。
    private fun islandMoved(record: Boolean): Boolean {
        var moved = false
        for (i in islandShiftViews.indices) {
            val v = islandShiftViews[i]
            val x = v.translationX
            val y = v.translationY
            val j = i * 2
            if (islandOffsets[j] != x || islandOffsets[j + 1] != y) moved = true
            if (record) {
                islandOffsets[j] = x
                islandOffsets[j + 1] = y
            }
        }
        return moved
    }

    private fun collectHardwareLayerViews(v: View, out: MutableList<View>) {
        if (v.layerType == View.LAYER_TYPE_HARDWARE) out.add(v)
        if (v is android.view.ViewGroup) {
            for (i in 0 until v.childCount) collectHardwareLayerViews(v.getChildAt(i), out)
        }
    }

    /** 主线程：把状态栏窗口画进可复用的软件位图。 */
    @Suppress("DEPRECATION")
    private fun drawStatusBar(view: View, w: Int, h: Int): Bitmap? = runCatching {
        ensureForceViews(view)
        // 电池图标等 LAYER_TYPE_HARDWARE 视图在软件 Canvas 上会走 View 的 drawing cache，
        // 其内容更新（掉电/充电变绿/深浅色）不会重建该缓存；每帧销毁以强制 buildDrawingCache 调最新 onDraw
        for (hv in hwCacheViews) {
            runCatching { hv.destroyDrawingCache() }
        }
        ensureOffBitmaps(w, h)
        val bmp = offDraw ?: return@runCatching null
        // 先记录原状态栏当前的防烧屏偏移（随后会被临时归零以保证位图无偏移）
        val bc = barContainer
        if (bc != null) {
            barOffX = bc.translationX
            barOffY = bc.translationY
        }
        // 保留本次离屏内容对应的避让位移。
        islandMoved(record = true)
        bmp.eraseColor(Color.TRANSPARENT)
        val saved = ArrayList<SavedView>()
        for (v in forceViews) {
            val needVis = v.visibility == View.INVISIBLE
            val needAlpha = v.alpha < 0.999f
            // 只归零 status_bar_container 的防烧屏位移；其余容器（超级岛避让的 left/right/notification/privacy
            // translationX）必须保留，否则镜像会丢掉避让位置
            val needTx = v === bc && (v.translationX != 0f || v.translationY != 0f)
            if (needVis || needAlpha || needTx) {
                saved.add(SavedView(v, v.visibility, v.alpha, v.translationX, v.translationY))
                if (needVis) v.visibility = View.VISIBLE
                if (needAlpha) v.alpha = 1f
                if (needTx) {
                    v.translationX = 0f
                    v.translationY = 0f
                }
            }
        }
        try {
            val canvas = Canvas(bmp)
            view.draw(canvas)
            bmp
        } finally {
            for (i in saved.indices.reversed()) {
                val sv = saved[i]
                sv.v.visibility = sv.vis
                sv.v.alpha = sv.alpha
                sv.v.translationX = sv.tx
                sv.v.translationY = sv.ty
            }
        }
    }.onFailure { log("离屏 draw 异常 $it") }.getOrNull()

    private fun hasContent(bmp: Bitmap): Boolean {
        val w = bmp.width
        val h = bmp.height
        val need = w * h
        val arr = scanPixels?.takeIf { it.size == need } ?: IntArray(need).also { scanPixels = it }
        bmp.getPixels(arr, 0, w, 0, 0, w, h)
        var y = 0
        while (y < h) {
            val base = y * w
            var x = 0
            while (x < w) {
                if (((arr[base + x] ushr 24) and 0xFF) > 8) return true
                x += 2
            }
            y += 2
        }
        return false
    }

    /** 主线程：把软件位图转成可交给 SurfaceControl.setBuffer 的硬件缓冲。 */
    private fun toSnapBuf(bmp: Bitmap): SnapBuf? = runCatching {
        val hw = bmp.copy(Bitmap.Config.HARDWARE, false) ?: return@runCatching null
        val hb = runCatching {
            Bitmap::class.java.getMethod("getHardwareBuffer").invoke(hw) as? HardwareBuffer
        }.getOrNull()
        if (hb == null || hb.isClosed) {
            runCatching { hw.recycle() }
            return@runCatching null
        }
        SnapBuf(hb, hw)
    }.onFailure { log("离屏转缓冲异常 $it") }.getOrNull()

    private fun swapDrawAndLast() {
        val a = offDraw
        offDraw = offLast
        offLast = a
    }

    private fun captureOffscreenSync(view: View, w: Int, h: Int): CaptureResult? {
        if (Looper.myLooper() == Looper.getMainLooper()) return captureOffscreenOnMain(view, w, h)
        val latch = CountDownLatch(1)
        val out = arrayOfNulls<CaptureResult>(1)
        handler.post {
            try {
                out[0] = captureOffscreenOnMain(view, w, h)
            } catch (t: Throwable) {
                log("离屏初始异常 $t")
            } finally {
                latch.countDown()
            }
        }
        return try {
            if (latch.await(CAPTURE_WAIT_MS, TimeUnit.MILLISECONDS)) {
                out[0]
            } else {
                log("离屏初始等待超时 ${CAPTURE_WAIT_MS}ms")
                null
            }
        } catch (t: Throwable) {
            log("离屏初始等待异常 $t")
            null
        }
    }

    private fun captureOffscreenOnMain(view: View, w: Int, h: Int): CaptureResult? {
        val bmp = drawStatusBar(view, w, h) ?: return CaptureResult(null, barOffX, barOffY)
        val ox = barOffX
        val oy = barOffY
        if (!hasContent(bmp)) {
            // 当前 View 被隐藏（例如最近任务界面）时，用上一张有效离屏帧做兜底快照
            val cached = offLast
            if (hasLast && cached != null && cached.width == w && cached.height == h &&
                hasContent(cached)) {
                val sb = toSnapBuf(cached)
                if (sb != null) return CaptureResult(sb, ox, oy)
            }
            return CaptureResult(null, ox, oy)
        }
        val previous = offLast
        if (hasLast && previous != null && synchronized(lock) { recent != null } &&
            previous.sameAs(bmp)) {
            val hit = recentBuffer(view, w, h, verified = true)
            if (hit != null) {
                rememberFrame(view, hit)
                return CaptureResult(hit, ox, oy)
            }
        }
        val sb = toSnapBuf(bmp)
        if (sb == null) return CaptureResult(null, ox, oy)
        swapDrawAndLast()
        hasLast = true
        rememberFrame(view, sb)
        return CaptureResult(sb, ox, oy)
    }

    // 交接时 token 已结束，改用图层身份校验。已转移缓冲的旧层不再接受写入。
    private fun refreshLayerLocked(): SurfaceControl? {
        if (activeToken != null) return snap
        val p = pending.lastOrNull() ?: return null
        return if (p.buf != null && p.root === statusRoot && currentSnapAlpha > 0f) p.snap else null
    }

    private fun resumePendingRefresh(p: PendingLayer) {
        handler.post {
            synchronized(lock) {
                if (pending.lastOrNull() !== p || refreshLayerLocked() == null) return@post
                scheduleTickLocked()
            }
            if (!handler.hasCallbacks(refreshRunnable)) {
                nextRefreshAt = SystemClock.uptimeMillis() + REFRESH_MS
                handler.postDelayed(refreshRunnable, REFRESH_MS)
            }
        }
    }

    // 仅暂停完全隐藏后的常规采样。淡入首帧和图标换色期间继续刷新。
    private fun pauseRefreshLocked(now: Long): Boolean =
        currentSnapAlpha == 0f && snapTrack?.to != 1f && now >= pulseUntil

    private fun startRefreshLoop(token: Any) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            handler.post { startRefreshLoop(token) }
            return
        }
        synchronized(lock) {
            if (activeToken !== token || snap == null) return
        }
        val now = SystemClock.uptimeMillis()
        val delay = if (now < pulseUntil) PULSE_MS else REFRESH_MS
        handler.removeCallbacks(refreshRunnable)
        nextRefreshAt = now + delay
        handler.postDelayed(refreshRunnable, delay)
    }

    private fun notifyTintActivity() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            handler.post { notifyTintActivity() }
            return
        }
        sourceRevision.incrementAndGet()
        synchronized(lock) {
            if (refreshLayerLocked() == null) return
        }
        val now = SystemClock.uptimeMillis()
        pulseUntil = maxOf(pulseUntil, now + PULSE_HOLD_MS)
        if (nextRefreshAt == 0L || nextRefreshAt - now > PULSE_MS) {
            handler.removeCallbacks(refreshRunnable)
            nextRefreshAt = now + PULSE_MS
            handler.postDelayed(refreshRunnable, PULSE_MS)
        }
    }

    private fun onRefreshTick() {
        if (!statusSession) return
        val tickAt = SystemClock.uptimeMillis()
        nextRefreshAt = 0L
        val view: View?
        val snapSc: SurfaceControl?
        synchronized(lock) {
            if (pauseRefreshLocked(tickAt)) return
            snapSc = refreshLayerLocked()
            view = statusView
        }
        if (view == null || snapSc == null || !snapSc.isValid) return
        val w = view.width
        val h = view.height
        if (w > 0 && h > 0) {
            val bmp = drawStatusBar(view, w, h)
            // 隐藏过渡中的空帧不替换上一张有效缓冲。
            if (bmp != null && hasContent(bmp)) {
                if (!hasLast || offLast == null || !offLast!!.sameAs(bmp)) {
                    val newBuf = toSnapBuf(bmp)
                    if (newBuf != null) {
                        var old: SnapBuf? = null
                        var ok = false
                        synchronized(lock) {
                            if (refreshLayerLocked() === snapSc && snapSc.isValid) {
                                ok = runCatching {
                                    val tx = newTransaction()
                                    txSetBuffer(tx, snapSc, newBuf.buffer)
                                    txDo(tx, "apply")
                                }.onFailure { log("刷新 setBuffer 失败 $it") }.isSuccess
                                if (ok) {
                                    if (snap === snapSc) {
                                        old = snapBuf
                                        snapBuf = newBuf
                                    } else {
                                        val p = pending.last()
                                        old = p.buf
                                        p.buf = newBuf
                                    }
                                }
                            }
                        }
                        if (ok) {
                            swapDrawAndLast()
                            hasLast = true
                            rememberFrame(view, newBuf)
                            if (old != null) handler.postDelayed({ old!!.close() }, 120L)
                        } else {
                            newBuf.close()
                        }
                    }
                } else {
                    synchronized(lock) {
                        if (refreshLayerLocked() === snapSc) {
                            val buf = if (snap === snapSc) snapBuf else pending.lastOrNull()?.buf
                            if (buf != null) rememberFrame(view, buf)
                        }
                    }
                }
            }
            // 防烧屏偏移变化（OLEDScreenHelper 每 60s 平移一次）：同步移动快照层位置
            val curX = barOffX
            val curY = barOffY
            if (curX != snapPosX || curY != snapPosY) {
                var okPos = false
                synchronized(lock) {
                    if (refreshLayerLocked() === snapSc && snapSc.isValid) {
                        okPos = runCatching {
                            val tx = newTransaction()
                            txDo(tx, "setPosition", snapSc, curX, curY)
                            val fz = frozenSc
                            if (fz != null && fz.isValid) {
                                txDo(tx, "setPosition", fz, curX, curY)
                                frozenPosX = curX
                                frozenPosY = curY
                            }
                            txDo(tx, "apply")
                        }.onFailure { log("刷新 setPosition 失败 $it") }.isSuccess
                        if (okPos) {
                            snapPosX = curX
                            snapPosY = curY
                        }
                    }
                }
            }
        }
        val now = SystemClock.uptimeMillis()
        val delay = if (now < pulseUntil) PULSE_MS else REFRESH_MS
        synchronized(lock) {
            if (refreshLayerLocked() !== snapSc || pauseRefreshLocked(now)) return
        }
        handler.removeCallbacks(refreshRunnable)
        nextRefreshAt = now + delay
        handler.postDelayed(refreshRunnable, delay)
    }

    private fun dropFrozen(sc: SurfaceControl?, why: String) {
        if (sc == null) return
        val lid = layerId(sc)
        runCatching {
            val tx = newTransaction()
            if (sc.isValid) txDo(tx, "reparent", sc, null)
            txDo(tx, "apply")
        }.onFailure { log("frozen 移除失败 why=$why layer=$lid $it") }
        release(sc)
    }

    private fun captureStatusBar(root: SurfaceControl, w: Int, h: Int): HardwareBuffer? = runCatching {
        // captureLayers(layer, rect, scale) 默认 Builder 的 childrenOnly=true，会漏掉根层自身缓冲，
        // 必须用 LayerCaptureArgs.Builder 显式 setChildrenOnly(false)。
        val builderCls = Class.forName("android.window.ScreenCaptureInternal\$LayerCaptureArgs\$Builder")
        val builder = builderCls.getConstructor(SurfaceControl::class.java).newInstance(root)
        builderCls.getMethod("setChildrenOnly", Boolean::class.javaPrimitiveType).invoke(builder, false)
        builderCls.getMethod("setSourceCrop", Rect::class.java).invoke(builder, Rect(0, 0, w, h))
        builderCls.getMethod(
            "setFrameScale",
            Float::class.javaPrimitiveType,
            Float::class.javaPrimitiveType
        ).invoke(builder, 1f, 1f)
        val args = builderCls.getMethod("build").invoke(builder)
        val captureCls = Class.forName("android.window.ScreenCaptureInternal")
        val argsCls = Class.forName("android.window.ScreenCaptureInternal\$LayerCaptureArgs")
        val m = captureCls.getMethod("captureLayers", argsCls)
        val shot = m.invoke(null, args)
        shot?.javaClass?.getMethod("getHardwareBuffer")?.invoke(shot) as? HardwareBuffer
    }.onFailure { log("snapshot 捕获异常 $it") }.getOrNull()
}
