package com.frederic22.hyperextreme.hook

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Bundle
import android.os.Process
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import com.frederic22.hyperextreme.data.VideoDepthCheck
import com.frederic22.hyperextreme.data.takeDepthCover
import com.frederic22.hyperextreme.data.VideoDepthTransfer
import com.frederic22.hyperextreme.data.VideoDepthTransfer.Result
import java.io.File
import java.io.InputStream
import java.security.DigestInputStream
import java.security.MessageDigest
import android.os.Binder
import org.json.JSONObject

/** 只响应模板 Provider 的一次性请求，不在启动、换壁纸或亮屏时重放。 */
internal object VideoDepthWriter {
    fun start(context: Context, id: String) {
        // 保持 Provider 调用直到回执完成，避免异步写入时提前丢失调用方优先级。
        val identity = Binder.clearCallingIdentity()
        try {
            EditorReplacement.run(context, VideoDepthTransfer.ARG + id) { receive(context, id) }
        } catch (e: Exception) {
            HookRuntime.log("视频景深请求失败：$e")
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    private fun receive(context: Context, id: String) {
        val resolver = context.contentResolver
        val api = VideoDepthTransfer.uri
        val ticket = resolver.call(api, VideoDepthTransfer.CLAIM, id, null) ?: return
        val hash = ticket.getByteArray("sha256") ?: return
        val result = try {
            val state = VideoDepthCheck.State(
                VideoDepthCheck.Target.valueOf(requireNotNull(ticket.getString("target"))),
                requireNotNull(ticket.getString("fingerprint")),
            )
            replace(context, state, hash, {
                requireNotNull(resolver.openInputStream(Uri.withAppendedPath(api, id)))
            }, {
                resolver.call(api, VideoDepthTransfer.COMMIT, id, null)?.getBoolean("granted") == true
            })
        } catch (e: Exception) {
            HookRuntime.log("视频景深写入失败：$e")
            Result.FAILED
        }
        HookRuntime.log("视频景深单次替换：$result")
        resolver.call(api, VideoDepthTransfer.ACK, id, Bundle().apply { putString("result", result.name) })
    }

    private class Entry(val dst: File) {
        val original: StructStat = Os.lstat(dst.path)
        var staged: File? = null
        var backup: File? = null
        fun stage(): File = scratch(dst, "part").also {
            check(it.createNewFile())
            staged = it
        }

        init {
            check(OsConstants.S_ISREG(original.st_mode) && original.st_size > 0)
        }

        fun unchanged(): Boolean {
            val now = Os.lstat(dst.path)
            return now.st_ino == original.st_ino && now.st_size == original.st_size &&
                now.st_mtime == original.st_mtime
        }

        fun matchMetadata(file: File) {
            val stat = Os.lstat(file.path)
            check(stat.st_uid == original.st_uid && stat.st_gid == original.st_gid)
            val label = "security.selinux"
            check(Os.getxattr(file.path, label).contentEquals(Os.getxattr(dst.path, label)))
            Os.chmod(file.path, original.st_mode and 511)
        }

        fun backUp() {
            val copy = scratch(dst, "old")
            backup = copy
            // 优先用同目录硬链接保留原 inode。文件系统不支持时退回私有副本。
            try {
                Os.link(dst.path, copy.path)
            } catch (e: android.system.ErrnoException) {
                check(copy.createNewFile())
                dst.inputStream().use { input ->
                    copy.outputStream().use { out ->
                        check(input.copyTo(out, 256 * 1024) == original.st_size)
                        out.fd.sync()
                    }
                }
                matchMetadata(copy)
            }
        }

        var installed: Long? = null

        fun install() {
            check(unchanged())
            val src = requireNotNull(staged)
            val inode = Os.lstat(src.path).st_ino
            matchMetadata(src)
            Os.rename(src.path, dst.path)
            installed = inode
            staged = null
        }
    }

    // 固定文件名仅用于本进程串行事务。恢复时只认预定义目标，绝不从记录读取路径。
    private fun scratch(dst: File, suffix: String) = File(dst.parentFile, ".hx-depth-v2-${dst.name}.$suffix")

    private fun signature(file: File): String {
        val st = Os.lstat(file.path)
        check(OsConstants.S_ISREG(st.st_mode))
        return "${st.st_dev}:${st.st_ino}:${st.st_size}:${st.st_mtime}"
    }

    private class Journal(templates: File, runtime: File) {
        private val record = File(templates, ".hx-depth-v2.pending")
        private val draft = File(templates, ".hx-depth-v2.draft")
        private val targets = listOf(
            File(templates, "videoWallpaper"), File(templates, "videoWallpaperHome"),
            File(runtime, "lock_wallpaper_video.mp4"), File(runtime, "home_wallpaper_video.mp4"),
            File(templates, "wallpaper"), File(templates, "wallpaper_home"),
            File(runtime, "home_wallpaper_thumbnail.jpg"), File(runtime, "lock_wallpaper_thumbnail.jpg"),
        )

        fun prepare(state: VideoDepthCheck.State, entries: List<Entry>) {
            val json = JSONObject().put("fingerprint", state.fingerprint)
            for (entry in entries) {
                json.put(entry.dst.name, JSONObject()
                    .put("next", signature(requireNotNull(entry.staged)))
                    .put("old", signature(requireNotNull(entry.backup))))
            }
            check(draft.createNewFile())
            draft.outputStream().use {
                it.write(json.toString().toByteArray())
                it.fd.sync()
            }
            Os.rename(draft.path, record.path)
        }

        fun finish() {
            check(record.delete())
        }

        fun recover(context: Context) {
            if (record.exists()) {
                val json = JSONObject(record.readText())
                val fingerprint = json.getString("fingerprint")
                // 只撤回仍然是本次安装的文件。回滚再次被中断时，已恢复的目标会被跳过。
                for (dst in targets) {
                    val row = json.optJSONObject(dst.name) ?: continue
                    if (scratch(dst, "part").exists()) continue
                    val current = checkNotNull(VideoDepthCheck.current(context)) { "暂时无法核验壁纸，保留事务记录" }
                    if (current.fingerprint != fingerprint) break
                    if (!dst.exists() || signature(dst) != row.getString("next")) continue
                    val old = scratch(dst, "old")
                    check(signature(old) == row.getString("old")) { "备份已变化，保留事务记录" }
                    Os.rename(old.path, dst.path)
                }
                finish()
                HookRuntime.log("视频景深中断事务已核对")
            }
            // 提交前退出或提交后未清理时没有 pending，临时文件均未被正式路径引用。
            for (dst in targets) {
                for (suffix in listOf("part", "old")) {
                    val f = scratch(dst, suffix)
                    if (f.exists()) check(f.delete()) { "无法清理 ${f.name}" }
                }
            }
            if (draft.exists()) check(draft.delete())
        }
    }

    /** 编辑器封面和系统缩略图均按原锁屏缩略图尺寸居中裁切。 */
    private fun stageCovers(video: File, previews: List<Entry>, thumbnails: List<Entry>) {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(thumbnails.last().dst.path, bounds)
        val width = bounds.outWidth
        val height = bounds.outHeight
        check(width > 0 && height > 0) { "无法读取原缩略图尺寸" }
        MediaMetadataRetriever().use { retriever ->
            // mediaserver 无权直接读取编辑器私有文件，由编辑器按需提供已校验的视频片段。
            retriever.setDataSource(object : android.media.MediaDataSource() {
                private val input = java.io.RandomAccessFile(video, "r")
                override fun getSize() = input.length()
                @Synchronized
                override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
                    input.seek(position)
                    return input.read(buffer, offset, size)
                }
                override fun close() = input.close()
            })
            val duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: error("无法读取视频时长")
            check(duration > 0)
            val full = requireNotNull(retriever.getFrameAtTime(
                duration * 1000L, MediaMetadataRetriever.OPTION_CLOSEST,
            ))
            try {
                val thumb = full.takeDepthCover(width, height)
                try {
                    stageCoverGroup(thumb, previews + thumbnails)
                } finally {
                    thumb.recycle()
                }
            } finally {
                if (!full.isRecycled) full.recycle()
            }
        }
    }

    private fun stageCoverGroup(bitmap: Bitmap, covers: List<Entry>) {
        val first = covers.first()
        val encoded = first.stage()
        encoded.outputStream().use { output ->
            check(bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSLESS, 100, output))
            output.fd.sync()
        }
        check(encoded.length() > 0)
        // 临时文件不能以 .jpg 结尾，否则会提前触发小米的 FileObserver。
        for (entry in covers.drop(1)) {
            val temp = entry.stage()
            encoded.inputStream().use { input ->
                temp.outputStream().use { output ->
                    check(input.copyTo(output, 256 * 1024) == encoded.length())
                    output.fd.sync()
                }
            }
        }
        HookRuntime.log("视频景深末帧 ${first.dst.name}：${bitmap.width}×${bitmap.height}，无损 WebP，${encoded.length()} 字节")
    }

    @Synchronized
    private fun replace(
        context: Context,
        state: VideoDepthCheck.State,
        hash: ByteArray,
        source: () -> InputStream,
        authorize: () -> Boolean,
    ): Result {
        if (VideoDepthCheck.current(context) != state) return Result.CHANGED
        val templates = File(context.createDeviceProtectedStorageContext().filesDir, "templates/current")
        val runtime = File("/data/system/theme_magic/users/${Process.myUid() / 100000}/wallpaper/video")
        val journal = Journal(templates, runtime)
        journal.recover(context)
        if (VideoDepthCheck.current(context) != state) return Result.CHANGED
        val both = state.target == VideoDepthCheck.Target.BOTH
        val videos = buildList {
            add(Entry(File(templates, "videoWallpaper")))
            if (both) add(Entry(File(templates, "videoWallpaperHome")))
            add(Entry(File(runtime, "lock_wallpaper_video.mp4")))
            if (both) add(Entry(File(runtime, "home_wallpaper_video.mp4")))
        }
        val previews = buildList {
            add(Entry(File(templates, "wallpaper")))
            if (both) add(Entry(File(templates, "wallpaper_home")))
        }
        // 两个正式 JPG 的 MOVED_TO 会触发播放器重建，提交和回滚均要放在最后。
        val thumbnails = buildList {
            if (both) add(Entry(File(runtime, "home_wallpaper_thumbnail.jpg")))
            add(Entry(File(runtime, "lock_wallpaper_thumbnail.jpg")))
        }
        val payload = videos + previews
        val entries = payload + thumbnails
        try {
            // 仅从模块取一次文件描述符。其余目标从已校验的首份临时文件流式复制。
            for ((index, entry) in videos.withIndex()) {
                val file = entry.stage()
                val digest = MessageDigest.getInstance("SHA-256")
                val input = if (index == 0) source() else requireNotNull(videos.first().staged).inputStream()
                DigestInputStream(input, digest).use { stream ->
                    file.outputStream().use { out ->
                        val n = stream.copyTo(out, 256 * 1024)
                        out.fd.sync()
                        check(n > 0 && file.length() == n && digest.digest().contentEquals(hash))
                    }
                }
            }
            stageCovers(requireNotNull(videos.first().staged), previews, thumbnails)
            entries.forEach { it.backUp() }
            if (entries.any { !it.unchanged() } || VideoDepthCheck.current(context) != state) {
                return Result.CHANGED
            }
            journal.prepare(state, entries)
            check(authorize()) { "请求已失效" }
            for (entry in payload) {
                if (VideoDepthCheck.current(context) != state) return Result.CHANGED
                entry.install()
            }
            if (VideoDepthCheck.current(context) != state) return Result.CHANGED
            thumbnails.forEach { it.install() }
            check(entries.all { Os.lstat(it.dst.path).st_ino == it.installed })
            journal.finish()
            HookRuntime.log("视频景深写入完成：范围=${state.target}，文件数=${entries.size}")
            return Result.OK
        } finally {
            runCatching { journal.recover(context) }
                .onFailure { HookRuntime.log("视频景深事务保留至下次恢复：$it") }
        }
    }
}
