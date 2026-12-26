package com.frederic22.hyperextreme.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.content.ContentValues
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import com.frederic22.hyperextreme.R
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer

internal object DepthComposer {
    data class Source(
        val uri: Uri, val preview: Bitmap, val width: Int, val height: Int, val frames: Int,
        val delta: Int, val scale: Int, val matrix: List<Byte>,
    )

    private external fun encode(
        input: ByteBuffer, row: Int, pixel: Int, width: Int, height: Int,
        limited: Boolean, output: ByteBuffer,
    ): Int

    private fun open(ctx: Context, uri: Uri) = ParcelFileDescriptor.AutoCloseInputStream(
        requireNotNull(ctx.contentResolver.openFileDescriptor(uri, "r")),
    )

    private fun DepthMp4.info(uri: Uri, bitmap: Bitmap) =
        Source(uri, bitmap, width, height, count, delta, scale, matrix.toList())

    class WrongVideoKind : IllegalArgumentException()

    suspend fun inspect(ctx: Context, uri: Uri, w: Int, h: Int, isMask: Boolean): Source = open(ctx, uri).use {
        val track = DepthMp4(it.channel)
        val preview = MediaMetadataRetriever().use { reader ->
            reader.setDataSource(it.fd)
            val first = reader.depthFrame(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, w, h)
            // 与锁屏图片使用同一套色差阈值。视频解码得到不透明帧。
            fun colored(frame: Bitmap) = RasterStore.classify(frame) != RasterStore.SubjectKind.MASK
            var hasColor = colored(first)
            val samples = minOf(9, track.count)
            for (i in 1 until samples) {
                if (hasColor) break
                val frame = (i.toLong() * (track.count - 1) / (samples - 1)).toInt()
                val bitmap = requireNotNull(reader.getScaledFrameAtTime(
                    track.ptsUs(frame), MediaMetadataRetriever.OPTION_CLOSEST, 192, 192,
                ))
                hasColor = colored(bitmap)
                if (bitmap !== first) bitmap.recycle()
            }
            if (!isMask && !hasColor) hasColor = scanForColor(it.fd, track)
            if (isMask == hasColor) {
                first.recycle()
                throw WrongVideoKind()
            }
            first.takeDepthCover(w, h)
        }
        track.info(uri, preview)
    }

    // 两轨均为从零开始的恒定步长，比较有理数，不用浮点 fps 或取整后的毫秒。
    fun mismatch(a: Source, b: Source): Int? = when {
        a.width != b.width || a.height != b.height -> R.string.depth_size_mismatch
        a.matrix != b.matrix -> R.string.depth_rotation_mismatch
        a.delta.toLong() * b.scale != b.delta.toLong() * a.scale -> R.string.depth_fps_mismatch
        a.frames != b.frames -> R.string.depth_time_mismatch
        else -> null
    }

    suspend fun compose(ctx: Context, rgb: Source, mask: Source, out: File, progress: (Int) -> Unit) {
        System.loadLibrary("depth_alpha")
        open(ctx, rgb.uri).use { source ->
            val track = DepthMp4(source.channel)
            check(track.info(rgb.uri, rgb.preview) == rgb)
            open(ctx, mask.uri).use { alpha ->
                val other = DepthMp4(alpha.channel)
                check(other.info(mask.uri, mask.preview) == mask && mismatch(rgb, mask) == null)
                RandomAccessFile(out, "rw").use { target ->
                    val writer = track.Writer(target)
                    val extractor = MediaExtractor()
                    try {
                        extractor.setDataSource(alpha.fd)
                        val mime = if (other.hevc) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
                        val index = (0 until extractor.trackCount).single {
                            extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME) == mime
                        }
                        extractor.selectTrack(index)
                        decode(extractor, extractor.getTrackFormat(index), other, writer, progress)
                        writer.finish()
                    } finally {
                        extractor.release()
                    }
                }
            }
        }
        currentCoroutineContext().ensureActive()
        check(VideoDepthCheck.hasDepth(ctx, Uri.fromFile(out)))
    }

    fun saveToGallery(ctx: Context, source: Uri, file: File) {
        val resolver = ctx.contentResolver
        val name = runCatching {
            resolver.query(source, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            }
        }.getOrNull()?.substringBeforeLast('.')?.takeIf { it.isNotBlank() } ?: "Video"
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name + "_Depth.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/HyperExtreme/")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val uri = checkNotNull(resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values))
        try {
            checkNotNull(resolver.openOutputStream(uri)).use { out ->
                file.inputStream().use { input -> check(input.copyTo(out) == file.length()) }
            }
            values.clear()
            values.put(MediaStore.Video.Media.IS_PENDING, 0)
            check(resolver.update(uri, values, null, null) == 1)
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
    }

    private suspend fun scanForColor(fd: java.io.FileDescriptor, track: DepthMp4): Boolean {
        val ex = MediaExtractor()
        try {
            ex.setDataSource(fd)
            val i = (0 until ex.trackCount).single {
                ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
            }
            ex.selectTrack(i)
            return decode(ex, ex.getTrackFormat(i), track, null) {}
        } finally {
            ex.release()
        }
    }

    // 4:2:0 的中性灰色度为 128。按网格抽样，容忍压缩引入的轻微色差。
    private fun hasChroma(image: android.media.Image): Boolean {
        val rect = image.cropRect
        val u = image.planes[1]
        val v = image.planes[2]
        val ub = u.buffer
        val vb = v.buffer
        var total = 0
        var colored = 0
        for (y in rect.top / 2 until (rect.bottom + 1) / 2 step maxOf(1, rect.height() / 256)) {
            val rowU = ub.position() + y * u.rowStride
            val rowV = vb.position() + y * v.rowStride
            for (x in rect.left / 2 until (rect.right + 1) / 2 step maxOf(1, rect.width() / 256)) {
                val du = (ub.get(rowU + x * u.pixelStride).toInt() and 255) - 128
                val dv = (vb.get(rowV + x * v.pixelStride).toInt() and 255) - 128
                if (kotlin.math.abs(du) > 4 || kotlin.math.abs(dv) > 4) colored++
                total++
            }
        }
        return colored * 100 > total
    }

    // 无 writer 时仅检查原视频，找到彩色帧即可提前退出。
    private suspend fun decode(
        ex: MediaExtractor, format: MediaFormat, track: DepthMp4, writer: DepthMp4.Writer?,
        progress: (Int) -> Unit,
    ): Boolean {
        val w = track.width
        val h = track.height
        val packed = if (writer == null) null else ByteBuffer.allocateDirect(Math.multiplyExact(w * h, 2))
        val range = format.getInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
        format.setInteger(MediaFormat.KEY_ROTATION, 0)
        val codec = MediaCodec.createDecoderByType(requireNotNull(format.getString(MediaFormat.KEY_MIME)))
        try {
            codec.configure(format, null, null, 0)
            codec.start()
            val info = MediaCodec.BufferInfo()
            var submitted = 0
            var eos = false
            var frame = 0
            var lastProgress = SystemClock.elapsedRealtime()
            while (true) {
                currentCoroutineContext().ensureActive()
                check(SystemClock.elapsedRealtime() - lastProgress < 30_000L) { "Decoder stalled" }
                if (!eos) {
                    val i = codec.dequeueInputBuffer(5_000)
                    if (i >= 0) {
                        val buf = requireNotNull(codec.getInputBuffer(i))
                        buf.clear()
                        val n = ex.readSampleData(buf, 0)
                        if (n < 0) {
                            eos = true
                            codec.queueInputBuffer(i, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        } else {
                            // 依解码顺序送包，直接使用遮罩自身的显示时间，避免系统重复扣除 elst。
                            check(submitted < track.count)
                            codec.queueInputBuffer(i, 0, n, track.samplePtsUs(submitted++), 0)
                            ex.advance()
                        }
                    }
                }
                val i = codec.dequeueOutputBuffer(info, 5_000)
                if (i < 0) continue
                try {
                    if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        check(frame < track.count && kotlin.math.abs(info.presentationTimeUs - track.ptsUs(frame)) <= 1)
                        val outputRange = codec.getOutputFormat(i).getInteger(MediaFormat.KEY_COLOR_RANGE, range)
                        val limited = outputRange != MediaFormat.COLOR_RANGE_FULL
                        val bytes = requireNotNull(codec.getOutputImage(i)).use { image ->
                            val crop = image.cropRect
                            check(image.format == ImageFormat.YUV_420_888 && crop.width() == w && crop.height() == h)
                            if (hasChroma(image)) {
                                if (writer == null) return true
                                throw WrongVideoKind()
                            }
                            if (packed == null) return@use 0
                            val y = image.planes[0]
                            val buf = y.buffer.duplicate()
                            buf.position(buf.position() + crop.top * y.rowStride + crop.left * y.pixelStride)
                            packed.clear()
                            encode(buf.slice(), y.rowStride, y.pixelStride, w, h, limited, packed)
                        }
                        if (writer != null && packed != null) {
                            check(bytes in 1..packed.capacity())
                            packed.limit(bytes)
                            writer.append(packed)
                        }
                        frame++
                        progress((frame * 99L / track.count).toInt())
                        lastProgress = SystemClock.elapsedRealtime()
                    }
                } finally {
                    codec.releaseOutputBuffer(i, false)
                }
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
            }
            check(submitted == track.count && frame == track.count)
            return false
        } finally {
            codec.release()
        }
    }
}
