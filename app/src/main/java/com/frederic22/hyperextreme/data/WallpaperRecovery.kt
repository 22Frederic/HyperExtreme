package com.frederic22.hyperextreme.data

import com.frederic22.hyperextreme.R
import android.content.Context
import android.os.Bundle
import com.frederic22.hyperextreme.data.HookWallpaperControl.Chain
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/** 只在主用户 SystemUI 的后台自检请求中调用。旧图层所属进程已经退出，无法直接摘层。 */
internal object WallpaperRecovery {
    private fun activeKey(prefs: MaskPrefs, chain: Chain): String = when (chain) {
        Chain.ALIVE -> prefs.aliveActiveId
        Chain.RASTER -> prefs.rasterActiveId
        Chain.SPATIAL -> if (prefs.spatialActive) prefs.spatialKey else ""
    }

    fun generation(prefs: MaskPrefs, name: String?, key: String?): Long = synchronized(HookWallpaperControl) {
        val chain = Chain.entries.find { it.name == name } ?: return 0L
        if (key.isNullOrEmpty() || activeKey(prefs, chain) != key) return 0L
        prefs.hookWallpaperGeneration(chain)
    }

    private var lastAttemptAt = 0L

    @Synchronized fun recover(ctx: Context, prefs: MaskPrefs, args: Bundle): String {
        val pid = args.getInt("pid")
        val at = args.getLong("at")
        val expected = args.getLongArray(MaskProvider.KEY_HOOK_WALLPAPER_GENERATIONS) ?: return "invalid"
        if (pid <= 1 || at <= 0 || expected.size != Chain.entries.size || expected.none { it > 0 }) {
            return "invalid"
        }
        if (at == lastAttemptAt) return "already attempted"
        // 只操作原先的壁纸主进程。先核实存活和启动标识，真正发信号时再核实一次。
        val guard = """
            [ "$(getprop debug.hyperextreme.wp_pid)" = "$pid" ] || exit 42
            [ "$(getprop debug.hyperextreme.wp_at)" = "$at" ] || exit 42
            [ "$(cat /proc/$pid/cmdline | tr '\000' '\n' | head -1)" = "$MiuiWallpaperPackageName" ] || exit 42
        """.trimIndent()
        val probe = RootShell.run(guard)
        if (!probe.ok) return if (probe.exitCode == 42) "changed" else "unavailable"

        val after = synchronized(HookWallpaperControl) {
            val active = Chain.entries.filter { activeKey(prefs, it).isNotEmpty() }
            if (active.any { expected[it.ordinal] != prefs.hookWallpaperGeneration(it) }) return "newer"
            for (chain in active) {
                HookWallpaperControl.disable(
                    ctx, chain, ctx.getString(R.string.recovery_off, ctx.getString(chain.labelRes)), expected[chain.ordinal],
                )
            }
            Chain.entries.map(prefs::hookWallpaperGeneration)
        }
        return runBlocking {
            if (withTimeoutOrNull(6000) { HookWallpaperControl.awaitPublished() } == null) {
                return@runBlocking "publish timeout"
            }
            val changed = synchronized(HookWallpaperControl) {
                Chain.entries.any { after[it.ordinal] != prefs.hookWallpaperGeneration(it) }
            }
            if (changed) return@runBlocking "newer"
            val inactive = listOf(AliveFlag.PROP_ACTIVE, RasterFlag.PROP_ACTIVE, SpatialFlag.PROP_ACTIVE)
                .joinToString("\n") { """[ "$(getprop $it)" != 1 ] || exit 43""" }
            val result = RootShell.run("$inactive\n$guard\nkill -15 $pid")
            if (!result.ok) return@runBlocking if (result.exitCode == 42) "changed" else "failed"
            lastAttemptAt = at
            WallpaperProc.noteKill()
            repeat(16) {
                delay(250)
                val current = WallpaperProc.pidOf()
                if (current != null && current != pid) return@runBlocking "reloaded"
            }
            "timeout"
        }
    }
}
