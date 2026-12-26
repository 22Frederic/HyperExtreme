package com.frederic22.hyperextreme.data

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.frederic22.hyperextreme.R

/** 所有来源在主线程汇合。重复通知不能把同一时刻的一次读取算成多次确认。 */
internal object AliveAodCheck {
    private val main = Handler(Looper.getMainLooper())
    private val chain = HookWallpaperControl.Chain.ALIVE
    private var pending: Runnable? = null
    private var confirmedOn = false
    private var offCount = 0
    private var generation: Long? = null
    private var lastLog = ""

    fun start(ctx: Context) = checkState(ctx, "启动")
    fun changed(ctx: Context) = checkState(ctx, "设置变化")

    fun fromSystemUi(ctx: Context, expected: Long) {
        main.post {
            if (expected == MaskPrefs(ctx).hookWallpaperGeneration(chain)) checkState(ctx, "SystemUI")
        }
    }

    private fun cancel() {
        pending?.let { main.removeCallbacks(it) }
        pending = null
        offCount = 0
    }

    private fun checkState(ctx: Context, source: String) {
        val prefs = MaskPrefs(ctx)
        val current = prefs.hookWallpaperGeneration(chain)
        val value = AodState.readEnabled(ctx.contentResolver)
        if (current != generation) {
            cancel()
            generation = current
            if (source == "复核") return
        }
        if (prefs.aliveActiveId.isEmpty()) {
            cancel()
            confirmedOn = value == true
            return
        }
        val immediate = source == "设置变化" && confirmedOn && value == false
        if (value == true || immediate) {
            cancel()
        } else {
            if (value == null) offCount = 0
            if (pending == null && value == false) offCount++
        }
        confirmedOn = value == true
        val disable = immediate || offCount >= 3
        val line = "来源=$source 代次=$current doze_always_on=$value 连续关闭=$offCount 取消=$disable"
        if (line != lastLog) {
            lastLog = line
            RunLog.append(ctx, "Alive 息屏自检", listOf(line))
        }
        if (disable) {
            cancel()
            AliveControl.disable(ctx, if (immediate) ctx.getString(R.string.aod_alive_off) else null,
                current, "AOD $line")
        } else if (value != true && pending == null) {
            pending = Runnable {
                pending = null
                checkState(ctx, "复核")
            }.also { main.postDelayed(it, 2_000L) }
        }
    }
}
