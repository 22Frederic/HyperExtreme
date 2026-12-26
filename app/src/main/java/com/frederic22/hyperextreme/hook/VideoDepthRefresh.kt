package com.frederic22.hyperextreme.hook

import android.app.WallpaperColors
import android.content.BroadcastReceiver
import android.content.Context
import android.database.ContentObserver
import android.os.UserManager
import android.system.Os
import com.frederic22.hyperextreme.data.VideoDepthTransfer
import android.content.Intent
import android.content.IntentFilter
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.os.Process
import com.frederic22.hyperextreme.data.VideoDepthCheck
import java.io.File

/** 编辑器提交后由壁纸进程直接分发，避免依赖小米临时壁纸记录。 */
internal object VideoDepthRefresh {
    private const val PKG = "com.miui.miwallpaper"
    private val main = Handler(Looper.getMainLooper())
    private var registered = false

    // 留给原生缩略图监听器一次刷新机会。按文件身份检查，不能只看路径。
    private fun alreadyLoaded(dir: File, both: Boolean): Boolean = runCatching {
        val current = Os.stat(File(dir, if (both) "home_wallpaper_video.mp4" else "lock_wallpaper_video.mp4").path)
        File("/proc/self/fd").listFiles().orEmpty().any { fd ->
            val opened = runCatching { Os.stat(fd.path) }.getOrNull()
            opened?.st_ino == current.st_ino && opened.st_dev == current.st_dev
        }
    }.getOrDefault(false)

    fun install(loader: ClassLoader) {
        val controller = loader.loadClass("$PKG.manager.WallpaperServiceController")
        val instance = controller.getDeclaredMethod("o").apply { isAccessible = true }
        val callback = controller.getDeclaredField("R").apply { isAccessible = true }
        val change = callback.type.getMethod(
            "onWallpaperChanged", WallpaperColors::class.java, String::class.java, Int::class.javaPrimitiveType,
        )
        fun observe(context: Context) {
            if (registered) return
            val resolver = context.contentResolver
            val observer = object : ContentObserver(main) {
                override fun onChange(selfChange: Boolean) {
                    kotlin.concurrent.thread(name = "HX-VideoRefresh") {
                        runCatching {
                            val uri = VideoDepthTransfer.refreshUri
                            val request = resolver.call(uri, VideoDepthTransfer.REFRESH, null, null)
                            val fingerprint = request?.getString("fingerprint") ?: return@runCatching
                            val state = VideoDepthCheck.current(context) ?: return@runCatching
                            if (state.fingerprint != fingerprint || state.target.name != request.getString("target")) {
                                return@runCatching
                            }
                            val both = state.target == VideoDepthCheck.Target.BOTH
                            val sides = if (both) listOf(1, 2) else listOf(2)
                            val dir = File("/data/system/theme_magic/users/${Process.myUid() / 100000}/wallpaper/video")
                            Thread.sleep(1200)
                            if (alreadyLoaded(dir, both)) {
                                HookRuntime.log("视频景深：播放器已加载新文件，跳过重复刷新")
                                return@runCatching
                            }
                            val colors = sides.map { which ->
                                val side = if (which == 1) "home" else "lock"
                                val opts = BitmapFactory.Options().apply { inSampleSize = 8 }
                                val bitmap = checkNotNull(BitmapFactory.decodeFile(
                                    File(dir, "${side}_wallpaper_thumbnail.jpg").path, opts,
                                ))
                                try { WallpaperColors.fromBitmap(bitmap) } finally { bitmap.recycle() }
                            }
                            check(VideoDepthCheck.current(context) == state)
                            val target = checkNotNull(callback.get(instance.invoke(null)))
                            for ((index, which) in sides.withIndex()) {
                                change.invoke(target, colors[index], "video", which)
                                HookRuntime.log("视频景深原生刷新已提交：pid=${Process.myPid()} which=$which")
                            }
                        }.onFailure { HookRuntime.log("视频景深原生刷新失败：${it.cause ?: it}") }
                    }
                }
            }
            runCatching {
                resolver.registerContentObserver(VideoDepthTransfer.refreshUri, false, observer)
                registered = true
                HookRuntime.log("视频景深：原生刷新监听已注册")
            }.onFailure { HookRuntime.log("视频景深刷新监听失败：$it") }
        }

        fun register(attempt: Int) {
            val context = HookRuntime.appContext()
            if (context == null) {
                if (attempt < 30) main.postDelayed({ register(attempt + 1) }, 300L)
                return
            }
            val user = context.getSystemService(UserManager::class.java)
            if (user?.isUserUnlocked != false) return observe(context)
            val unlock = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context, intent: Intent) {
                    runCatching { context.unregisterReceiver(this) }
                    observe(context)
                }
            }
            context.registerReceiver(unlock, IntentFilter(Intent.ACTION_USER_UNLOCKED), Context.RECEIVER_NOT_EXPORTED)
            if (user.isUserUnlocked) unlock.onReceive(context, Intent(Intent.ACTION_USER_UNLOCKED))
        }
        main.post { register(0) }
    }
}
