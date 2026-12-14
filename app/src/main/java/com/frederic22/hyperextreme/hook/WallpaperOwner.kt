package com.frederic22.hyperextreme.hook

import android.app.Application
import android.os.Bundle
import android.os.Process
import com.frederic22.hyperextreme.data.HookWallpaperControl.Chain
import com.frederic22.hyperextreme.data.MaskProvider

/** 每条链只保留最后一次挂层的归属。debug 属性随设备重启清空。 */
internal object WallpaperOwner {
    private val primary by lazy {
        Process.myUid() == Process.SYSTEM_UID && Application.getProcessName() == "com.android.systemui"
    }
    private val owner by lazy { "${Process.myPid()}-${Process.getStartElapsedRealtime()}" }
    private fun property(chain: Chain) = "debug.hyperextreme.owner_${chain.name.lowercase()}"
    private fun write(chain: Chain, value: String) {
        runCatching {
            Class.forName("android.os.SystemProperties")
                .getMethod("set", String::class.java, String::class.java)
                .invoke(null, property(chain), value)
            check(HookRuntime.systemProperty(property(chain)) == value)
        }.onFailure { HookRuntime.log("WALLPAPER_OWNER $chain 写入失败：$it") }
    }

    // 只在渲染器开始时读一次，不使用有缓存的配置，避免取到上一次应用的代次。
    fun generation(chain: Chain, key: String): Long = runCatching {
        if (!primary) return 0L
        HookRuntime.appContext()?.contentResolver?.call(
            MaskProvider.configUri(), MaskProvider.METHOD_LAYER_GENERATION, chain.name,
            Bundle().apply { putString("key", key) },
        )?.getLong("generation") ?: 0L
    }.onFailure { HookRuntime.log("WALLPAPER_OWNER $chain 读取代次失败：$it") }.getOrDefault(0L)

    @Synchronized fun mounted(chain: Chain, generation: Long, request: Long): String? {
        if (!primary) return null
        if (generation <= 0) {
            HookRuntime.log("WALLPAPER_OWNER $chain 未取得对应的应用代次，跳过标记")
            return null
        }
        val pid = HookRuntime.systemProperty(WallpaperProcWatch.PROP_PID).toIntOrNull() ?: return null
        val at = HookRuntime.systemProperty(WallpaperProcWatch.PROP_AT).toLongOrNull() ?: return null
        if (pid <= 0 || at <= 0) return null
        val record = "$owner:$pid:$at:$generation:$request"
        write(chain, record)
        return record
    }

    @Synchronized fun retired(chain: Chain, record: String) {
        // 旧事务的回调可能晚于同一张图的重新挂层。
        if (HookRuntime.systemProperty(property(chain)) == record) write(chain, "")
    }

    // 只由壁纸后台线程调用。首个线程执行检查，其余线程等待，主线程不参与。
    private val startup by lazy {
        runCatching { recover() }.onFailure { HookRuntime.log("WALLPAPER_OWNER 自检失败：$it") }
        Unit
    }
    fun awaitStartup() = startup

    private fun recover() {
        if (!primary) return
        val records = Chain.entries.associateWith { HookRuntime.systemProperty(property(it)) }
            .filterValues { it.isNotEmpty() && it.substringBefore(':') != owner }
        if (records.isEmpty()) return
        val pid = HookRuntime.systemProperty(WallpaperProcWatch.PROP_PID).toIntOrNull() ?: return
        val at = HookRuntime.systemProperty(WallpaperProcWatch.PROP_AT).toLongOrNull() ?: return
        if (pid <= 0 || at <= 0) return
        val generations = LongArray(Chain.entries.size)
        for ((chain, record) in records) {
            val parts = record.split(':')
            if (parts.size == 5 && parts[1].toIntOrNull() == pid && parts[2].toLongOrNull() == at) {
                generations[chain.ordinal] = parts[3].toLongOrNull() ?: 0
            } else {
                retired(chain, record)
            }
        }
        if (generations.none { it > 0 }) return
        for (attempt in 1..40) {
            val ctx = HookRuntime.appContext()
            if (ctx == null) {
                Thread.sleep(100)
                continue
            }
            val result = ctx.contentResolver.call(
                MaskProvider.configUri(), MaskProvider.METHOD_LAYER_RECOVER, null,
                Bundle().apply {
                    putInt("pid", pid)
                    putLong("at", at)
                    putLongArray(MaskProvider.KEY_HOOK_WALLPAPER_GENERATIONS, generations)
                },
            )?.getString("result")
            HookRuntime.log("WALLPAPER_OWNER 旧挂层自检：wallpaper=$pid 结果=$result")
            if (result == "reloaded" || result == "changed") {
                records.forEach { (chain, record) -> retired(chain, record) }
            }
            return
        }
        HookRuntime.log("WALLPAPER_OWNER 等待宿主超时，跳过本轮自检")
    }
}
