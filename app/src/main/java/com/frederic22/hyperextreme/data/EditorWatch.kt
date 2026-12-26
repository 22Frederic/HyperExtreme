package com.frederic22.hyperextreme.data

import android.os.IBinder
import android.os.RemoteException
import java.util.concurrent.ConcurrentHashMap

/** 每次替换只监听实际接单的编辑器，结束后立即解绑。 */
internal class EditorWatch(private val key: String, private val onDeath: () -> Unit) :
    AutoCloseable, IBinder.DeathRecipient {
    companion object {
        const val METHOD = "watch_editor_apply"
        private val pending = ConcurrentHashMap<String, EditorWatch>()

        fun attach(key: String, binder: IBinder) {
            pending[key]?.link(binder)
        }
    }

    init { pending[key] = this }
    private var remote: IBinder? = null

    @Synchronized
    private fun link(binder: IBinder) {
        if (pending[key] !== this || remote != null) return
        try {
            binder.linkToDeath(this, 0)
            remote = binder
        } catch (_: RemoteException) {
            binderDied()
        }
    }

    override fun binderDied() {
        if (pending.remove(key, this)) onDeath()
    }

    @Synchronized
    override fun close() {
        pending.remove(key, this)
        remote?.unlinkToDeath(this, 0)
        remote = null
    }
}
