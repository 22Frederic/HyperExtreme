package com.frederic22.hyperextreme.ui

import com.frederic22.hyperextreme.R
import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.frederic22.hyperextreme.data.AliveFlag
import com.frederic22.hyperextreme.data.AppRestarter
import com.frederic22.hyperextreme.data.HookWallpaperControl
import com.frederic22.hyperextreme.data.HookWallpaperControl.Chain
import com.frederic22.hyperextreme.data.MaskPrefs
import com.frederic22.hyperextreme.data.MiuiWallpaperPackageName
import com.frederic22.hyperextreme.data.RasterFlag
import com.frederic22.hyperextreme.data.RestartTargets
import com.frederic22.hyperextreme.data.RootShell
import com.frederic22.hyperextreme.data.SpatialFlag
import com.frederic22.hyperextreme.data.SystemUiPackageName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** 一级和二级页均可成为更新后的首个入口。重启任务跟随应用进程，避免页面重建打断。 */
internal object UpdateRestart {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var closed = emptyList<Chain>()
    var asking by mutableStateOf(false)
        private set
    var running by mutableStateOf(false)
        private set
    val occupied get() = asking || running

    fun onEntry(context: Context, prefs: MaskPrefs) {
        val code = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode
        }.getOrNull() ?: return
        val previous = prefs.lastInstalledCode
        if (previous == code) return
        prefs.setLastInstalledCode(code)
        if (previous == 0L) return

        closed = listOf(Chain.ALIVE, Chain.RASTER, Chain.SPATIAL).filter {
            HookWallpaperControl.disable(context, it, null)
        }
        val mode = prefs.updateRestartMode
        if (mode == 2) {
            restart(context.applicationContext, automatic = true)
        } else {
            if (closed.isNotEmpty()) AppToast.show(context, closeMessage(context), long = true)
            asking = mode == 0
        }
    }

    fun ignore() { asking = false }

    fun confirm(context: Context) {
        if (asking) restart(context.applicationContext, automatic = false)
    }

    private fun closeMessage(app: Context) =
        app.getString(R.string.update_closed, closed.joinToString(app.getString(R.string.list_separator)) { app.getString(it.labelRes) })

    private fun restart(app: Context, automatic: Boolean) {
        if (running) return
        running = true
        asking = false
        scope.launch {
            try {
                val (successes, failures) = execute(app)
                val merge = automatic && closed.isNotEmpty()
                if (failures.isEmpty()) {
                    val message = when {
                        !automatic -> app.getString(R.string.restarted)
                        merge -> app.getString(R.string.merged_restart, closeMessage(app))
                        else -> app.getString(R.string.auto_restarted)
                    }
                    AppToast.show(app, message, long = merge)
                } else {
                    if (merge) AppToast.show(app, closeMessage(app), long = true)
                    if (successes > 0) AppToast.show(app, app.getString(R.string.partial_restart))
                    AppToast.show(app, failures.joinToString("\n"), long = true)
                }
            } finally {
                running = false
            }
        }
    }

    private suspend fun execute(app: Context): Pair<Int, List<String>> {
        if (!RootShell.isAvailable()) return 0 to listOf(app.getString(R.string.restart_no_root))
        if (closed.isNotEmpty()) {
            val published = withTimeoutOrNull(8000) {
                HookWallpaperControl.awaitPublished()
                true
            } == true
            if (!published || !closed.all { isDisabled(it) }) {
                return 0 to listOf(app.getString(R.string.restart_sync))
            }
            // 旧 Hook 每 250ms 检查一次停止指令。没有撤层回执，仍需先重建壁纸父层。
            delay(500)
        }
        val failures = mutableListOf<String>()
        var successes = 0
        val targets = RestartTargets.sortedBy {
            when (it.packageName) {
                MiuiWallpaperPackageName -> 0
                SystemUiPackageName -> 2
                else -> 1
            }
        }
        for (target in targets) {
            val result = AppRestarter.restartForUpdate(app, target) ?: continue
            if (result.ok) successes++
            else failures += app.getString(R.string.restart_reason, app.getString(target.labelRes), result.reason ?: app.getString(R.string.unknown))
        }
        return successes to failures
    }

    private fun isDisabled(chain: Chain): Boolean {
        val property = when (chain) {
            Chain.ALIVE -> AliveFlag.PROP_ACTIVE
            Chain.RASTER -> RasterFlag.PROP_ACTIVE
            Chain.SPATIAL -> SpatialFlag.PROP_ACTIVE
        }
        val result = RootShell.run("getprop $property")
        return result.ok && result.output.trim() == "0"
    }
}
