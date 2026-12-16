package com.frederic22.hyperextreme.data

/**
 * 「状态栏跟随」的跨进程开关（测试功能，2026-12-15 加）。
 *
 * 消费方在 `com.android.systemui`（`hook/BarFollowMirror`），读不到模块私有 prefs；
 * 与 [AodEffectFlag] / [SpatialFlag] 一样走 `debug.*` 属性通道。
 *
 * `"1"` = 开，`"0"` / 空 = 关（**默认关**）。
 * 写入时机：界面切开关时（`MaskUiState.applyStatusBarFollowOn`）+ App 每次进程启动补推（`App.kt`）。
 */
object StatusBarFollowFlag {

    /** `1` = 开，`0` / 空 = 关。 */
    const val PROP = "debug.hyperextreme.statusbar_follow"

    /** 异步写属性；root 不可用时静默失败（界面状态仍然正确，只是不生效）。 */
    fun push(enabled: Boolean) {
        Thread {
            runCatching { RootShell.run("setprop $PROP ${if (enabled) 1 else 0}") }
        }.start()
    }
}
