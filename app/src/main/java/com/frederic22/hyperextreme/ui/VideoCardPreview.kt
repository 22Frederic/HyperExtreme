package com.frederic22.hyperextreme.ui

import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import android.net.Uri
import android.view.Surface
import android.view.TextureView
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.fadeOut
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.*

private const val PREVIEW_LIMIT = 10_000
private const val LOOP_FADE = 300

internal class VideoCardPreview(val uri: Uri) {
    var texture by mutableStateOf<TextureView?>(null)
    var rendered = false
    var videoWidth = 0
    var videoHeight = 0

    fun crop(view: TextureView) {
        if (videoWidth <= 0 || videoHeight <= 0 || view.width <= 0 || view.height <= 0) return
        val ratio = videoWidth.toFloat() / videoHeight * view.height / view.width
        view.setTransform(Matrix().apply {
            setScale(maxOf(1f, ratio), maxOf(1f, 1f / ratio), view.width / 2f, view.height / 2f)
        })
    }
}

// 保留卡片原有封面，在其上方叠放透明的播放层。首帧到达后才显示播放层。
@Composable
internal fun VideoCardLayer(slot: VideoCardPreview?) {
    if (slot == null) return
    key(slot) {
        AndroidView(modifier = Modifier.fillMaxSize(), factory = { context ->
            TextureView(context).apply {
                alpha = 0.005f
                isOpaque = false
                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                    override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                        slot.texture = this@apply
                    }
                    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {
                        slot.crop(this@apply)
                    }
                    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                        if (slot.texture === this@apply) slot.texture = null
                        return true
                    }
                    override fun onSurfaceTextureUpdated(st: SurfaceTexture) {
                        if (!slot.rendered) {
                            slot.rendered = true
                            (parent as? android.view.View)?.invalidate()
                        }
                    }
                }
            }
        })
    }
}

@Composable
internal fun CarouselVideoLayer(uri: Uri, playing: Boolean) {
    AnimatedVisibility(
        visible = playing,
        enter = EnterTransition.None,
        exit = fadeOut(tween(LOOP_FADE)),
        modifier = Modifier.fillMaxSize(),
    ) {
        VideoCardLayer(rememberVideoCards(true, uri, playing = playing).firstOrNull())
    }
}

@Composable
internal fun rememberVideoCards(active: Boolean, vararg sources: Uri?, playing: Boolean = true): List<VideoCardPreview?> {
    if (!active || sources.all { it == null }) return emptyList()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var resumed by remember(lifecycle) { mutableStateOf(lifecycle.currentState == Lifecycle.State.RESUMED) }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, _ ->
            resumed = lifecycle.currentState == Lifecycle.State.RESUMED
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    if (!resumed) return emptyList()
    val context = LocalContext.current
    val slots = remember(sources.toList()) { sources.map { it?.let(::VideoCardPreview) } }
    val group = slots.filterNotNull()
    val views = group.mapNotNull { it.texture }
    val keepLastFrame by rememberUpdatedState(!playing)
    if (playing && views.size == group.size) {
        LaunchedEffect(group, views) {
            val players = mutableListOf<MediaPlayer>()
            val surfaces = mutableListOf<Surface>()
            val failed = CompletableDeferred<Unit>()
            var ended = false
            fun checkPlayers() = check(!failed.isCompleted)
            try {
                val ready = group.mapIndexed { i, slot ->
                    slot.rendered = false
                    val prepared = CompletableDeferred<Unit>()
                    val surface = Surface(requireNotNull(views[i].surfaceTexture))
                    surfaces.add(surface)
                    val player = MediaPlayer()
                    players.add(player)
                    player.setSurface(surface)
                    player.setVolume(0f, 0f)
                    player.setOnErrorListener { _, _, _ ->
                        failed.complete(Unit)
                        prepared.completeExceptionally(IllegalStateException("preview decoder"))
                        true
                    }
                    player.setOnVideoSizeChangedListener { _, w, h ->
                        slot.videoWidth = w
                        slot.videoHeight = h
                        slot.crop(views[i])
                    }
                    player.setOnPreparedListener { prepared.complete(Unit) }
                    player.setOnCompletionListener { ended = true }
                    player.setDataSource(context, slot.uri)
                    player.prepareAsync()
                    prepared
                }
                withTimeout(12_000) { ready.awaitAll() }
                val limit = minOf(PREVIEW_LIMIT, players.minOf { it.duration })
                check(limit > 0)
                while (isActive) {
                    checkPlayers()
                    ended = false
                    // 保持播放层可绘制，否则透明度为零时 TextureView 可能收不到首帧更新。
                    views.forEach { it.alpha = 0.005f }
                    players.forEach { it.start() }
                    withTimeout(5_000) {
                        while (!group.all { it.rendered }) {
                            checkPlayers()
                            delay(10)
                        }
                    }
                    views.forEach { it.alpha = 1f }
                    val start = android.os.SystemClock.elapsedRealtime()
                    while (!ended) {
                        checkPlayers()
                        val elapsed = android.os.SystemClock.elapsedRealtime() - start
                        val left = limit - players.maxOf { it.currentPosition }
                        if (left <= 0) break
                        check(elapsed < limit + 5_000L)
                        delay(minOf(40, left).toLong())
                    }
                    players.forEach { if (it.isPlaying) it.pause() }
                    // 两张卡共享同一次动画，末帧淡出后再在封面下同步回到开头。
                    Animatable(1f).animateTo(0f, tween(LOOP_FADE)) {
                        views.forEach { it.alpha = value }
                    }
                    val seeks = players.mapIndexed { i, player ->
                        group[i].rendered = false
                        val done = CompletableDeferred<Unit>()
                        player.setOnSeekCompleteListener { done.complete(Unit) }
                        player.seekTo(0L, MediaPlayer.SEEK_CLOSEST_SYNC)
                        done
                    }
                    withTimeout(5_000) { seeks.awaitAll() }
                }
            } catch (e: Exception) {
                if (e is CancellationException && !isActive) throw e
                android.util.Log.w("HyperExtreme", "视频卡片回退到静态封面", e)
            } finally {
                // 离开中心立即释放播放器，保留 TextureView 末帧供退出动画淡回封面。
                if (!keepLastFrame) views.forEach { it.alpha = 0f }
                players.forEach { it.release() }
                surfaces.forEach { it.release() }
            }
        }
    }
    return slots
}
