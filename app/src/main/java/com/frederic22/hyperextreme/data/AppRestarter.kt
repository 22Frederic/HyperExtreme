package com.frederic22.hyperextreme.data

import com.frederic22.hyperextreme.R
import android.app.ActivityManager
import android.content.Context

/** 息屏与锁屏编辑 —— 同时是本模块的作用域进程。 */
const val AodPackageName = "com.miui.aod"

/** 系统界面 —— 第二个作用域（锁屏「自定义锁屏」按钮那条链跑在它里面）。 */
const val SystemUiPackageName = "com.android.systemui"

/**
 * 系统壁纸（miwallpaper）—— 壁纸层与视差主体/背景的**实际渲染进程**。
 *
 * 我们的视差两层是挂在壁纸 leash（`WallpaperWindowToken`）下的子 SurfaceControl，
 * 而那一层的实际内容由 miwallpaper 提供。**单独重启 SystemUI 后，旧进程留下的层
 * 不会被清理干净**，会出现「桌面层级固定在重启前的样子、模块怎么调都没反应」，
 * 只有重启 miwallpaper（壁纸层整体重建、其下子层一并销毁）才恢复 —— 所以它必须
 * 出现在重启列表里。
 */
const val MiuiWallpaperPackageName = "com.miui.miwallpaper"

/**
 * 小米澎湃 AI 引擎（`com.xiaomi.aicr`）—— 光栅壁纸「景深主体」的服务端（2026-11-05 起第五个作用域）。
 *
 * 只在 `hook/AicrHook` 里挂 `getPluginBinder`。**新勾选作用域后必须重启它**模块才会注入，
 * 否则用户会看到"勾了但没生效"。它带一串 `:coreService` / `:cognitionService` 子进程，
 * 重启方式见 [AppRestarter] 里的特殊分支。
 */
const val AicrPackageName = "com.xiaomi.aicr"

/**
 * 设置（`com.android.settings`）—— 2026-12-02 起第六个作用域，只服务「LOGO 调整」。
 *
 * ⚠️ 它的**界面跑在 `:remote` 子进程**（LSPosed 日志实测），`pidof com.android.settings`
 * 只匹配主进程 ⇒ 重启必须走 `am force-stop`（见 [AppRestarter] 的 force-stop 分支）。
 */
const val SettingsPackageName = "com.android.settings"

/** 系统更新（`com.android.updater`）—— 2026-12-02 起第七个作用域，同上。 */
const val UpdaterPackageName = "com.android.updater"

/** 一个可重启的目标：界面上的显示名 + 包名。 */
data class RestartTarget(val labelRes: Int, val packageName: String)

/** 顶栏刷新按钮弹出的多选列表（顺序就是界面上的顺序）。 */
val RestartTargets = listOf(
    RestartTarget(R.string.aod, AodPackageName),
    RestartTarget(R.string.system_ui, SystemUiPackageName),
    RestartTarget(R.string.wallpaper, MiuiWallpaperPackageName),
    RestartTarget(R.string.ai_engine, AicrPackageName),
    // 「LOGO 调整」的两个目标（2026-12-02）。必须能重启 —— 第一次开开关时 hook 才装得进去，
    // 不重启就得等系统自己回收进程。
    RestartTarget(R.string.settings, SettingsPackageName),
    RestartTarget(R.string.updater, UpdaterPackageName),
)

/**
 * 重启目标应用（= 结束它的进程，系统下次需要时会自己拉起来）。
 *
 * 为什么需要它：编辑器和 SystemUI 会把主体图 / 遮罩缓存在**内存**里
 * （`WallpaperInfo.subjectBitmap` 那类瞬态字段），换了文件之后它们可能还在用旧的。
 * 结束进程是最干脆的清缓存方式 —— 比在界面上"关景深再开一次"省事得多。
 *
 * 两条路：
 * * 有 root → `pidof` 取 pid，再 `kill -15` 发信号（**不是 `am force-stop`**，原因见 [restartWithRoot]）；
 * * 没有 root → `ActivityManager.killBackgroundProcesses()` 尽力而为（只对后台进程有效，
 *   目标应用若带前台服务就杀不掉）。
 *
 * **context.getString(R.string.not_running)也算失败**（用户指定）：重启这个动作没真正发生，就不该报成功。
 */
object AppRestarter {

    /** 仅升级流程允许跳过未运行的包。检查子进程，避免漏掉设置和 AI 引擎。 */
    private fun runningPids(target: String): Set<String>? {
        val ps = RootShell.run("ps -A -o PID,NAME")
        if (!ps.ok) return null
        val rows = ps.output.lineSequence().map { it.trim().split(Regex("\\s+"), limit = 2) }
            .filter { it.size == 2 && it[0].toIntOrNull() != null }.toList()
        if (rows.isEmpty()) return null
        // 与实际重启范围一致，SystemUI 的其他独立服务不属于主进程。
        val wholePackage = target == SettingsPackageName || target == UpdaterPackageName ||
            target == AicrPackageName
        return rows.filter { (_, name) ->
            name == target || (wholePackage && name.startsWith("$target:")) ||
                (target == AodPackageName && name == "$target:keyguardeditor")
        }.mapTo(mutableSetOf()) { it[0] }
    }

    /** null 表示没有旧进程需要处理。仅在 IO 线程调用。 */
    suspend fun restartForUpdate(context: Context, target: RestartTarget): Result? {
        val name = target.packageName
        val before = runningPids(name) ?: return Result(false, context.getString(R.string.process_list))
        if (before.isEmpty()) return null
        val result = restartWithRoot(context, name)
        if (!result.ok && !result.notRunning) return result
        if (name == MiuiWallpaperPackageName && result.ok) {
            WallpaperProc.noteKill()
            if (!WallpaperProc.awaitReady()) return Result(false, context.getString(R.string.wallpaper_restart))
        }
        // SystemUI 恢复后再发系统 Toast。其它非驻留应用由系统按需拉起。
        val attempts = if (name == SystemUiPackageName) 16 else 3
        repeat(attempts) {
            val now = runningPids(name) ?: return Result(false, context.getString(R.string.process_list))
            if (now.none { it in before } && (name != SystemUiPackageName || now.isNotEmpty())) {
                if (name == SystemUiPackageName) kotlinx.coroutines.delay(600)
                return if (result.ok) result else null
            }
            kotlinx.coroutines.delay(250)
        }
        return Result(false, context.getString(R.string.process_pending))
    }

    /**
     * 一次重启的结果。
     *
     * 只给"成没成 + 失败原因" —— 界面按「xx重启失败，原因xx」拼句子，
     * 应用名由界面层自己配（它手里有 [RestartTargets] 的显示名），这里只出原因。
     */
    data class Result(val ok: Boolean, val reason: String? = null, val notRunning: Boolean = false)

    fun restart(context: Context, target: String): Result {
        val result = if (RootShell.isAvailable()) {
            restartWithRoot(context, target)
        } else {
            restartWithoutRoot(context, target)
        }
        // 「重启壁纸」也是**壁纸进程重启**的一种（用户在顶栏刷新里手动杀）⇒ 登记一下，
        // 让紧随其后的「应用」先等重载完成再注入（2026-11-15，见 [WallpaperProc]）。
        if (result.ok && target == MiuiWallpaperPackageName) WallpaperProc.noteKill()
        return result
    }

    /**
     * 用 **`kill -15`**，不用 `am force-stop`。
     *
     * 真机实测（2026-09-29）：`am force-stop com.android.systemui` **结束不了 SystemUI 的进程**
     * —— 命令返回 0，`pidof` 复查却依然有该进程（原因未深究：既可能是系统对 persistent 应用
     * 拒绝了 force-stop，也可能是杀掉后立刻拉起了新的，两者对"我们要不要用它"结论相同）。
     * 换成 `kill -15` 后进程确实被结束、系统随即重新拉起 —— 做法对齐 HyperChanger 的
     * `SystemUiRestarter`（`pidof` + `kill -15`）。
     *
     * 判定用 **`/proc/<pid>` 是否还在**，而不是"`pidof` 还有没有输出"：
     * SystemUI 是常驻进程，被杀掉之后系统会**立刻拉起一个新进程**，
     * 只看"还在不在"必然把成功误判成失败（这正是上一版的问题）；看"原来是哪几个 pid、它们还在不在"才准。
     */
    private fun restartWithRoot(context: Context, target: String): Result {
        // AICR 有 `:coreService` / `:cognitionService` / `:actionprovider` 等一串子进程，
        // `pidof` 按主名只能匹配到一个；而插件服务恰恰跑在 `:coreService` 里 —— 只杀主进程
        // 等于没重启（2026-11-05 新增作用域时发现）。用 `am force-stop` 全杀。
        if (target == AicrPackageName) return restartAicr(context)
        // 设置 / 系统更新的**界面都在子进程**（settings 是 `:remote`，updater 也有一串）
        // ⇒ `pidof` 按主名只匹配主进程，通用脚本会留下真正加载界面的那个（= 重启了但没变）。
        // 这两个包用 `am force-stop` 结束整个进程组（2026-12-02 加）。
        if (target == SettingsPackageName || target == UpdaterPackageName) {
            val r = RootShell.run("am force-stop $target")
            return if (r.ok) Result(true) else Result(false, context.getString(R.string.stop_failed))
        }
        // 连子进程一起处理：aod 有两个进程名 —— 主进程 `com.miui.aod` 和编辑器子进程
        // `com.miui.aod:keyguardeditor`。用户开着锁屏编辑器时往往只有子进程在，
        // 只查主进程名会漏（真机反馈过）。对 SystemUI 来说第二个名字匹配不到，无害。
        val names = "$target $target:keyguardeditor"
        val script = buildString {
            append("before=\$(pidof ").append(names).append("); ")
            append("if [ -z \"\$before\" ]; then echo 'state=not_running'; exit 0; fi; ")
            append("kill_err=\$(kill -15 \$before 2>&1); kill_rc=\$?; ")
            append("sleep 1; ")
            append("alive=0; for p in \$before; do [ -d /proc/\$p ] && alive=1; done; ")
            append("echo \"state=done kill_rc=\$kill_rc alive=\$alive kill_err=[\$kill_err]\"")
        }
        val result = RootShell.run(script)
        val output = result.output
        return when (output.value("state")) {
            "not_running" -> Result(false, context.getString(R.string.not_running), notRunning = true)
            "done" -> {
                val killRc = output.value("kill_rc")?.toIntOrNull()
                when {
                    output.value("alive") == "0" -> Result(true)
                    killRc != null && killRc != 0 ->
                        Result(false, output.bracketed("kill_err") ?: context.getString(R.string.kill_error, killRc))
                    else -> Result(false, context.getString(R.string.process_alive))
                }
            }
            // 脚本没跑到 `state=`，说明 su 这一层就出问题了。
            else -> Result(false, context.getString(R.string.su_error, output.trim().ifBlank { context.getString(R.string.exit_code, result.exitCode) }))
        }
    }

    /**
     * 重启 AICR（`com.xiaomi.aicr`）—— 它的 `:coreService` 等子进程才是插件宿主。
     *
     * 用 `am force-stop`：按包名结束**整个进程组**；`pidof` 按主名只能匹配主进程，
     * 用通用脚本会留下子进程（等于没重启）。AICR 不是 persistent，杀完不会立刻自启，
     * 等下一次 bind（用户点「计算景深」）由系统拉起 —— 对"让模块重新注入"是等价的。
     */
    private fun restartAicr(context: Context): Result {
        RootShell.run("am force-stop $AicrPackageName")
        runCatching { Thread.sleep(500) }
        val left = RootShell.run("pidof $AicrPackageName").output.trim()
        return if (left.isEmpty()) Result(true) else Result(false, context.getString(R.string.process_alive))
    }

    private fun restartWithoutRoot(context: Context, target: String): Result {
        val manager = context.getSystemService(ActivityManager::class.java)
            ?: return Result(false, context.getString(R.string.no_manager))
        val requested = runCatching { manager.killBackgroundProcesses(target) }.isSuccess
        return if (requested) Result(true) else Result(false, context.getString(R.string.kill_root))
    }

    /** 从脚本输出里取 `key=value` 的 value。 */
    private fun String.value(key: String): String? =
        Regex("$key=(\\S+)").find(this)?.groupValues?.get(1)

    /** 从脚本输出里取 `key=[value]` 的 value（用于可能带空格的错误信息）。 */
    private fun String.bracketed(key: String): String? =
        Regex("$key=\\[([^\\]]*)]").find(this)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }
}
