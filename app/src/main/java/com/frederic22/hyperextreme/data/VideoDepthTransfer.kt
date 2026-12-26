package com.frederic22.hyperextreme.data

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileNotFoundException
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.UUID

/** 授权只存于本次请求所在进程。只允许编辑器领取一次、读一次、提交一次。 */
internal object VideoDepthTransfer {
    const val ARG = "hx_video_apply="
    const val SEGMENT = "video-depth"
    const val CLAIM = "video_depth_claim"
    const val COMMIT = "video_depth_commit"
    const val REFRESH = "video_depth_refresh"
    val refreshUri: Uri get() = MaskProvider.configUri().buildUpon().appendPath(REFRESH).build()
    const val ACK = "video_depth_ack"
    val uri: Uri get() = MaskProvider.configUri().buildUpon().appendPath(SEGMENT).build()

    enum class Result { OK, INVALID, CHANGED, FAILED, TIMEOUT }
    private enum class Phase { WAITING, CLAIMED, OPENED, COMMITTING, DONE }
    private class Request(val file: File, val hash: ByteArray, val state: VideoDepthCheck.State, val deadline: Long) {
        val id = UUID.randomUUID().toString()
        var retryableDeath = false
        val reply = CompletableDeferred<Result>()
        var phase = Phase.WAITING
    }

    private val gate = Mutex()
    private var active: Request? = null
    private var refresh: Pair<Long, VideoDepthCheck.State>? = null

    // 通知本身不授权刷新。只允许壁纸宿主领取刚刚成功提交的那一次。
    @Synchronized
    fun takeRefresh(pkg: String?): Bundle {
        if (pkg != "com.miui.miwallpaper") return Bundle.EMPTY
        val (expires, state) = refresh ?: return Bundle.EMPTY
        refresh = null
        if (SystemClock.elapsedRealtime() > expires) return Bundle.EMPTY
        return Bundle().apply {
            putString("fingerprint", state.fingerprint)
            putString("target", state.target.name)
        }
    }

    private fun request(pkg: String, id: String?): Request? = active?.takeIf {
        pkg == "com.miui.aod" && it.id == id && SystemClock.elapsedRealtime() < it.deadline
    }

    @Synchronized
    fun call(pkg: String, method: String, id: String?, extras: Bundle?): Bundle {
        val task = request(pkg, id) ?: return Bundle.EMPTY
        when {
            method == CLAIM && task.phase == Phase.WAITING -> {
                task.phase = Phase.CLAIMED
                return Bundle().apply {
                    putByteArray("sha256", task.hash)
                    putString("target", task.state.target.name)
                    putString("fingerprint", task.state.fingerprint)
                }
            }
            method == COMMIT && task.phase == Phase.OPENED -> {
                task.phase = Phase.COMMITTING
                return Bundle().apply { putBoolean("granted", true) }
            }
            method == ACK && task.phase != Phase.DONE -> {
                val result = Result.entries.firstOrNull { it.name == extras?.getString("result") }
                    ?: return Bundle.EMPTY
                if (result == Result.OK && task.phase != Phase.COMMITTING) return Bundle.EMPTY
                task.phase = Phase.DONE
                task.reply.complete(result)
            }
        }
        return Bundle.EMPTY
    }

    @Synchronized
    fun open(pkg: String, path: Uri, mode: String): ParcelFileDescriptor {
        val task = request(pkg, path.lastPathSegment)
        if (mode != "r" || task == null || task.phase != Phase.CLAIMED ||
            path != Uri.withAppendedPath(uri, task.id)
        ) throw FileNotFoundException("无效的视频景深请求")
        task.phase = Phase.OPENED
        return ParcelFileDescriptor.open(task.file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    suspend fun apply(context: Context, source: Uri, wake: (String, Long, Boolean) -> Boolean): Result {
        if (!gate.tryLock()) return Result.FAILED
        val file = File(context.cacheDir, "video-depth-injection.mp4")
        try {
            val state = VideoDepthCheck.current(context) ?: return Result.CHANGED
            val digest = MessageDigest.getInstance("SHA-256")
            requireNotNull(context.contentResolver.openInputStream(source)).use { input ->
                DigestOutputStream(file.outputStream(), digest).use { output ->
                    input.copyTo(output, 256 * 1024)
                }
            }
            // 选择器返回的 URI 内容可能在选完后变化，注入前核对实际快照。
            if (!VideoDepthCheck.hasDepth(context, Uri.fromFile(file))) return Result.INVALID
            if (VideoDepthCheck.current(context) != state) return Result.CHANGED
            val hash = digest.digest()
            val deadline = SystemClock.elapsedRealtime() + 120_000L
            repeat(3) { round ->
                if (VideoDepthCheck.current(context) != state) return Result.CHANGED
                val remaining = deadline - SystemClock.elapsedRealtime()
                if (remaining <= 0) return Result.TIMEOUT
                val task = Request(file, hash, state, deadline)
                synchronized(this) { active = task; refresh = null }
                val key = ARG + task.id
                val result = EditorWatch(key) {
                    synchronized(this) {
                        if (active === task && task.phase != Phase.DONE) {
                            task.retryableDeath = task.phase != Phase.COMMITTING
                            task.phase = Phase.DONE
                            task.reply.complete(Result.FAILED)
                        }
                    }
                }.use {
                    val sent = wake(key, (remaining + 999) / 1000, round > 0)
                    val left = deadline - SystemClock.elapsedRealtime()
                    // content 可能先于 Binder 死亡通知返回错误。
                    val wait = if (sent) left else minOf(left, 1000L)
                    withTimeoutOrNull(wait.coerceAtLeast(1L)) { task.reply.await() }
                        ?: if (sent || left <= 0) Result.TIMEOUT else Result.FAILED
                }
                val retry = synchronized(this) {
                    active = null
                    task.retryableDeath && round < 2
                }
                if (retry) {
                    android.util.Log.w("HyperExtreme", "编辑器在提交前退出，重新唤醒（第${round + 1}次重试）")
                    kotlinx.coroutines.delay(400)
                    return@repeat
                }
                if (result == Result.OK) {
                    synchronized(this) { refresh = (SystemClock.elapsedRealtime() + 15_000L) to state }
                    runCatching { context.contentResolver.notifyChange(refreshUri, null, 0) }
                        .onFailure { android.util.Log.w("HyperExtreme", "视频景深刷新通知失败", it) }
                }
                return result
            }
            return Result.FAILED
        } finally {
            synchronized(this) { active = null }
            if (file.exists() && !file.delete()) android.util.Log.w("HyperExtreme", "视频景深快照清理失败")
            gate.unlock()
        }
    }
}
