package com.frederic22.hyperextreme.hook

import android.content.Context
import android.os.Binder
import android.os.Bundle
import com.frederic22.hyperextreme.data.EditorWatch
import com.frederic22.hyperextreme.data.MaskProvider
import java.util.concurrent.atomic.AtomicInteger

internal object EditorReplacement {
    private val jobs = AtomicInteger()
    private val lifetime = Binder()
    val busy get() = jobs.get() > 0

    fun run(context: Context, key: String, action: () -> Unit) {
        jobs.incrementAndGet()
        try {
            runCatching {
                context.contentResolver.call(MaskProvider.configUri(), EditorWatch.METHOD, key,
                    Bundle().apply { putBinder("editor", lifetime) })
            }.onFailure { HookRuntime.log("编辑器死亡监听注册失败：$it") }
            action()
        } finally {
            jobs.decrementAndGet()
        }
    }
}
