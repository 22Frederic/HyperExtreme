package com.frederic22.hyperextreme.hook

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.os.UserManager
import java.util.WeakHashMap
import android.os.Bundle
import android.os.SystemClock
import com.frederic22.hyperextreme.data.MaskProvider
import io.github.libxposed.api.XposedInterface

/** 只读开关，不走有文件同步副作用的 METHOD_CONFIG。 */
internal object DynamicWallpaperHooks {
    private data class Flags(val time: Long, val values: Bundle)
    @Volatile private var cached: Flags? = null

    private fun enabled(key: String) = readFlag(key) == true

    private fun readFlag(key: String): Boolean? {
        val now = SystemClock.elapsedRealtime()
        cached?.takeIf { now - it.time < 500 && it.values.containsKey(key) }?.let { return it.values.getBoolean(key) }
        val values = runCatching {
            HookRuntime.appContext()?.contentResolver?.call(
                MaskProvider.configUri(), MaskProvider.METHOD_DYNAMIC, null, null,
            )
        }.getOrNull()?.takeIf { it.containsKey(key) } ?: return null
        cached = Flags(now, values)
        return values.getBoolean(key)
    }

    fun videoFullAod(refresh: Boolean = false): Boolean {
        if (refresh) cached = null
        return enabled(MaskProvider.KEY_VIDEO_FULL_AOD)
    }

    private fun Any.getter(name: String): Any? = javaClass.getMethod(name).invoke(this)

    // 当前系统的这个时钟回调只负责将玻璃降级并写回设置。保留其他壁纸监听器。
    fun installGlassFallbackGuard(module: HookEntry, loader: ClassLoader) {
        val callback = loader.loadClass(
            "com.android.keyguard.clock.KeyguardClockContainer\$mMiuiKeyguardUpdateMonitorCallback\$1",
        )
        val owner = callback.getDeclaredField("this\$0").apply { isAccessible = true }
        val manager = owner.type.getDeclaredField("mMiuiKeyguardWallPaperManager").apply { isAccessible = true }
        val type = manager.type.getDeclaredField("mKeyguardWallpaperType").apply { isAccessible = true }
        val change = callback.getDeclaredMethod("onLockWallpaperChange", Boolean::class.javaPrimitiveType)
        module.hook(change).intercept(object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val protect = runCatching {
                    val current = type.get(manager.get(owner.get(chain.thisObject))) as? String ?: return@runCatching false
                    current.isNotBlank() && current != "image" && current != "gallery" &&
                        current != "super_save_power" && enabled(MaskProvider.KEY_DYNAMIC_GLASS)
                }.getOrDefault(false)
                return if (protect) null else chain.proceed()
            }
        })
        HookRuntime.log("动态壁纸柔光玻璃：已挂载 SystemUI 降级保护")
    }

    fun installGlass(module: HookEntry, loader: ClassLoader) {
        val editor = "com.miui.keyguard.editor"
        val device = loader.loadClass("com.miui.clock.utils.DeviceConfig")
            .getMethod("supportGlassEffect")
        fun allow(config: Any?): Boolean {
            val lock = config?.getter("getLockscreenInfo") ?: return false
            val type = lock.getter("getWallpaperInfo")?.getter("getResourceType") as? String
            if (type.isNullOrBlank() || type == "image" || type == "gallery") return false
            return lock.getter("getClockInfo")?.getter("getTemplateId") == "all_in_one" &&
                device.invoke(null) == true && enabled(MaskProvider.KEY_DYNAMIC_GLASS)
        }
        val view = loader.loadClass("$editor.edit.base.BaseTemplateView")
        val companion = loader.loadClass("$editor.viewmodel.EditFragmentViewModel\$Companion")
        val checks = listOf(
            view.getDeclaredMethod("isGlassDisabled"),
            companion.declaredMethods.single {
                it.name == "shouldDisableGlassEffect" && it.parameterCount == 2 &&
                    it.parameterTypes[0] == Int::class.javaPrimitiveType
            },
        )
        for (check in checks) {
            module.hook(check).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val result = chain.proceed()
                    if (result != true) return result
                    val unlock = runCatching {
                        if (check.parameterCount == 0) allow(chain.thisObject?.getter("getTemplateConfig"))
                        else chain.getArg(0) == 5 && allow(chain.getArg(1))
                    }.getOrDefault(false)
                    return if (unlock) false else result
                }
            })
        }
        HookRuntime.log("动态壁纸柔光玻璃：已挂载编辑器入口及效果回退检查")
        // 重载历史组合时 processDepthVideo 会直接把 5 改成 1，跳过通用检查。
        val process = loader.loadClass("$editor.data.template.TemplateApiImpl").declaredMethods.single {
            it.name == "processDepthVideo" && it.parameterCount == 3
        }
        module.hook(process).intercept(object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val config = chain.getArg(2)
                val clock = runCatching {
                    config?.getter("getLockscreenInfo")?.getter("getClockInfo")
                        ?.takeIf { it.getter("getClockEffect") == 5 }
                }.getOrNull()
                val result = chain.proceed()
                if (clock != null) runCatching {
                    if (clock.getter("getClockEffect") == 1 && allow(config)) {
                        clock.javaClass.getMethod("setClockEffect", Int::class.javaPrimitiveType).invoke(clock, 5)
                        HookRuntime.log("视频景深：恢复组合柔光玻璃")
                    }
                }.onFailure { HookRuntime.log("视频景深：恢复玻璃失败 $it") }
                return result
            }
        })
    }

    private val main by lazy { Handler(Looper.getMainLooper()) }
    private class PlayerFields(cls: Class<*>, loopName: String, playerName: String) {
        val loop = cls.getDeclaredField(loopName).apply { isAccessible = true }
        val player = cls.getDeclaredField(playerName).apply { isAccessible = true }
        val setLoop = player.type.getMethod("setLoop", Boolean::class.javaPrimitiveType, Int::class.javaPrimitiveType)
    }
    private data class Binding(val systemLoop: Boolean, val fields: PlayerFields)
    private val bindings = WeakHashMap<Any, Binding>()
    private var watching = false
    private var retryPending = false

    // null 表示尚未解锁或 Provider 暂不可用，不能用它覆盖已生效的设置。
    private fun loopFlag(): Boolean? {
        val context = HookRuntime.appContext() ?: return null
        if (context.getSystemService(UserManager::class.java)?.isUserUnlocked != true) return null
        return readFlag(MaskProvider.KEY_DYNAMIC_LOOP)
    }

    private fun syncPlayer(host: Any, flag: Boolean) {
        val binding = synchronized(bindings) { bindings[host] } ?: return
        val desired = binding.systemLoop || flag
        val fields = binding.fields
        if (fields.loop.getBoolean(host) == desired) return
        val player = fields.player.get(host) ?: return
        val result = fields.setLoop.invoke(player, desired, 0)
        if (result is Int && result < 0) return
        fields.loop.setBoolean(host, desired)
        HookRuntime.log("动态壁纸循环：同步 ${host.javaClass.simpleName} loop=$desired")
    }

    private fun refreshPlayers(attempt: Int = 0) {
        cached = null
        val flag = loopFlag()
        if (flag == null) {
            if (attempt < 5 && !retryPending) {
                retryPending = true
                main.postDelayed({
                    retryPending = false
                    refreshPlayers(attempt + 1)
                }, 1000L shl attempt)
            }
            return
        }
        val hosts = synchronized(bindings) { bindings.keys.toList() }
        hosts.forEach { host ->
            runCatching { syncPlayer(host, flag) }.onFailure { HookRuntime.log("循环同步失败：$it") }
        }
    }

    private fun watchLoop() {
        if (watching) return
        val context = HookRuntime.appContext() ?: return
        fun ready() {
            runCatching {
                val uri = MaskProvider.configUri().buildUpon().appendPath(MaskProvider.KEY_DYNAMIC_LOOP).build()
                context.contentResolver.registerContentObserver(uri, false, object : ContentObserver(main) {
                    override fun onChange(selfChange: Boolean) = refreshPlayers()
                })
            }.onFailure { HookRuntime.log("循环配置监听失败：$it") }
            refreshPlayers()
        }
        val user = context.getSystemService(UserManager::class.java) ?: return
        if (user.isUserUnlocked) {
            watching = true
            ready()
            return
        }
        val receiver = object : BroadcastReceiver() {
            private var finished = false
            override fun onReceive(ctx: Context, intent: Intent) {
                if (finished) return
                finished = true
                runCatching { context.unregisterReceiver(this) }
                ready()
            }
        }
        context.registerReceiver(receiver, IntentFilter(Intent.ACTION_USER_UNLOCKED), Context.RECEIVER_NOT_EXPORTED)
        watching = true
        // 注册期间刚好完成解锁时也执行一次。
        if (user.isUserUnlocked) receiver.onReceive(context, Intent(Intent.ACTION_USER_UNLOCKED))
    }

    fun installLoop(module: HookEntry, loader: ClassLoader) {
        val pkg = "com.miui.miwallpaper"
        // 直接读取引擎的原始结果，保留系统自身启用的循环，关闭模块时按实例恢复。
        for (depthVideo in listOf(false, true)) runCatching {
            val suffix = if (depthVideo) "VideoDepthEngineImpl" else "VideoEngineImpl"
            val base = loader.loadClass("$pkg.wallpaperservice.impl.$suffix")
            val owner = base.getDeclaredField(if (depthVideo) "p" else "e").apply { isAccessible = true }
            val cls = loader.loadClass(if (depthVideo) "$pkg.container.videodepth.VideoDepthManager"
                else "$pkg.container.video.FastPlayerImpl")
            val fields = if (depthVideo) PlayerFields(cls, "o", "i") else PlayerFields(cls, "m", "t")
            val query = object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val original = chain.proceed()
                    if (original !is Boolean) return original
                    return runCatching {
                        val host = owner.get(chain.thisObject)
                        if (cls.isInstance(host)) {
                            synchronized(bindings) { bindings[host] = Binding(original, fields) }
                            main.post { runCatching { watchLoop() }.onFailure { HookRuntime.log("循环监听失败：$it") } }
                        }
                        original || loopFlag() == true
                    }.getOrDefault(original)
                }
            }
            for (side in listOf("Desktop", "Keyguard")) {
                val engine = loader.loadClass("$pkg.wallpaperservice.impl.${side.lowercase()}.$side$suffix")
                module.hook(engine.getDeclaredMethod(if (depthVideo) "Q" else "U")).intercept(query)
            }
            val resume = object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    runCatching {
                        val host = chain.thisObject ?: return@runCatching
                        if (synchronized(bindings) { bindings.containsKey(host) }) {
                            loopFlag()?.let { syncPlayer(host, it) }
                        }
                    }.onFailure { HookRuntime.log("恢复播放时同步循环失败：$it") }
                    return chain.proceed()
                }
            }
            // 分别覆盖外层播放入口与内部恢复入口，重复调用只在状态变化时写入。
            for (name in if (depthVideo) listOf("l", "m") else listOf("start", "H")) {
                module.hook(cls.getDeclaredMethod(name)).intercept(resume)
            }
            HookRuntime.log("动态壁纸循环：已挂载 $suffix 播放恢复校正")
        }.onFailure { HookRuntime.log("动态壁纸循环：安装失败 depth=$depthVideo $it") }

        // FastPlayer 循环越过片尾时仍会上报完成。若写入 COMPETED(4)，
        // 解锁切换 Surface 后 startInternal 会误执行 seekto(0)。
        val depth = loader.loadClass("$pkg.container.videodepth.VideoDepthManager")
        // 实机 e() 将 o 传给 FastPlayer.setLoop，j(int) 读写 m。
        val loop = depth.getDeclaredField("o").apply { isAccessible = true }
        val state = depth.getDeclaredField("m").apply { isAccessible = true }
        val setState = depth.getDeclaredMethod("j", Int::class.javaPrimitiveType)
        check(loop.type == Boolean::class.javaPrimitiveType &&
            state.type == Int::class.javaPrimitiveType && setState.returnType == Void.TYPE)
        module.hook(setState).intercept(object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                if (chain.getArg(0) == 4 && runCatching {
                        val host = chain.thisObject
                        loop.getBoolean(host) && state.getInt(host) == 1 &&
                            enabled(MaskProvider.KEY_DYNAMIC_LOOP)
                    }.getOrDefault(false)
                ) return null
                return chain.proceed()
            }
        })
        HookRuntime.log("视频景深：已挂载循环播放进度保护")
    }
}
