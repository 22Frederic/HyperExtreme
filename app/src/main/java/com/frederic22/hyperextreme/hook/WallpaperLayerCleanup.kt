package com.frederic22.hyperextreme.hook

import android.os.Handler
import android.os.Looper
import android.view.SurfaceControl
import com.frederic22.hyperextreme.data.HookWallpaperControl.Chain
import java.util.concurrent.Executor

/** 管理当前一轮挂层。摘层不依赖 GL 线程能否及时从交换缓冲返回。 */
internal class WallpaperLayerCleanup(private val label: String) {
    private val handles = linkedSetOf<SurfaceControl>()
    private val chain = Chain.valueOf(label)
    private var generation = 0L
    private var mountedRecord: String? = null
    private var requested = 0L
    @Volatile var acceptingLayers = false
        private set

    @Synchronized fun requestStart(): Long = ++requested

    @Synchronized fun isLatest(request: Long): Boolean = requested == request

    fun begin(request: Long, key: String): Boolean {
        // Provider 调用在 GL 线程执行，不持有挂层锁，停用可以立即取消本轮。
        val current = WallpaperOwner.generation(chain, key)
        return accept(request, current)
    }

    @Synchronized private fun accept(request: Long, current: Long): Boolean {
        if (requested != request) return false
        generation = current
        acceptingLayers = true
        return true
    }

    @Synchronized fun track(surface: SurfaceControl) {
        if (!acceptingLayers) {
            surface.release()
            error("挂层已取消")
        }
        handles.add(surface)
    }

    @Synchronized fun mount(transaction: SurfaceControl.Transaction) {
        check(acceptingLayers) { "挂层已取消" }
        transaction.apply()
        mountedRecord = WallpaperOwner.mounted(chain, generation, requested)
    }

    @Synchronized fun whileActive(block: () -> Unit) {
        if (acceptingLayers) block()
    }

    @Synchronized fun cancel() {
        requested++
        detach()
    }

    @Synchronized fun detach() {
        acceptingLayers = false
        val layers = handles.toList()
        handles.clear()
        retire(layers, mountedRecord)
        mountedRecord = null
    }

    @Synchronized fun discard(layers: List<SurfaceControl>) {
        retire(layers.filter { handles.remove(it) })
    }

    private fun retire(layers: List<SurfaceControl>, record: String? = null, attempt: Int = 1) {
        if (layers.isEmpty()) return
        runCatching {
            SurfaceControl.Transaction().use { tx ->
                for (layer in layers) if (layer.isValid) {
                    tx.setVisibility(layer, false).reparent(layer, null)
                }
                tx.addTransactionCommittedListener(Executor { main.post(it) }) {
                    layers.forEach(SurfaceControl::release)
                    if (record != null) WallpaperOwner.retired(chain, record)
                    HookRuntime.log("$label 停用撤层已提交（${layers.size} 层）")
                }
                tx.apply()
            }
        }.onFailure {
            HookRuntime.log("$label 撤层事务失败（第 $attempt 次）：$it")
            if (attempt < 3) main.postDelayed({ retire(layers, record, attempt + 1) }, 40L)
        }
    }

    companion object {
        private val main by lazy { Handler(Looper.getMainLooper()) }
    }
}

