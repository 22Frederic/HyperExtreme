package com.frederic22.hyperextreme.ui

import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import com.frederic22.hyperextreme.R
import com.frederic22.hyperextreme.data.VideoDepthCheck
import com.frederic22.hyperextreme.data.depthFrame
import com.frederic22.hyperextreme.data.takeDepthCover
import com.frederic22.hyperextreme.data.DepthComposer
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.utils.springAnimateToPage
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card

@Composable
internal fun VideoDepthDetail(state: MaskUiState) {
    val context = LocalContext.current
    val haptic = rememberClickHaptic()
    val screen = rememberScreenSizePx()
    val density = LocalDensity.current
    val widthPx = screen.width * CARD_WIDTH_RATIO
    val width = with(density) { widthPx.toDp() }
    val radius = with(density) { rememberCardRadiusPx(widthPx, screen.width.toFloat()).toDp() }
    var selected by rememberSaveable { mutableStateOf<Uri?>(null) }
    var pending by rememberSaveable { mutableStateOf<Uri?>(null) }
    var preview by remember { mutableStateOf<Bitmap?>(null) }
    val picker = rememberLauncherForActivityResult(ImagePick.Video()) { result ->
        ImagePick.consume(context, result).firstOrNull()?.let { pending = it }
    }
    // 校验成功才提交候选。取消选择、选到普通 MP4 或读帧失败都不清空原预览。
    LaunchedEffect(pending, selected) {
        val uri = pending ?: selected?.takeIf { preview == null } ?: return@LaunchedEffect
        val valid = withContext(Dispatchers.IO) { VideoDepthCheck.hasDepth(context, uri) }
        val frame = if (!valid) null else withContext(Dispatchers.IO) {
            runCatching {
                MediaMetadataRetriever().use {
                    it.setDataSource(context, uri)
                    val w = widthPx.roundToInt()
                    val h = (screen.height * CARD_WIDTH_RATIO).roundToInt()
                    it.depthFrame(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, w, h).takeDepthCover(w, h)
                }
            }.getOrNull()
        }
        if (frame != null) {
            selected = uri
            preview = frame
        } else {
            if (pending == null) selected = null
            val message = if (valid) R.string.video_failed else R.string.video_depth_invalid
            AppToast.show(context, context.getString(message))
        }
        pending = null
    }
    val pager = rememberPagerState { 2 }
    val scope = rememberCoroutineScope()
    var tab by remember { mutableIntStateOf(pager.currentPage) }
    LaunchedEffect(pager.currentPage, pager.isScrollInProgress) {
        if (!pager.isScrollInProgress || pager.currentPage == pager.targetPage) tab = pager.currentPage
    }
    var rgb by remember { mutableStateOf<DepthComposer.Source?>(null) }
    var mask by remember { mutableStateOf<DepthComposer.Source?>(null) }
    var output by remember { mutableStateOf<File?>(null) }
    var checking by remember { mutableStateOf(false) }
    var progress by remember { mutableIntStateOf(-1) }
    var pickingMask by rememberSaveable { mutableStateOf(false) }
    var firstHeight by remember { mutableIntStateOf(0) }
    var secondHeight by remember { mutableIntStateOf(0) }
    fun invalidate() {
        output?.delete()
        output = null
    }
    DisposableEffect(Unit) { onDispose { invalidate() } }
    fun updateSource(isMask: Boolean, source: DepthComposer.Source?) {
        invalidate()
        if (isMask) mask = source else rgb = source
    }
    val sourcePicker = rememberLauncherForActivityResult(ImagePick.Video()) { result ->
        val uri = ImagePick.consume(context, result).firstOrNull() ?: return@rememberLauncherForActivityResult
        val isMask = pickingMask
        checking = true
        scope.launch {
            try {
                val candidate = withContext(Dispatchers.IO) {
                    if (!isMask && VideoDepthCheck.hasDepth(context, uri)) return@withContext null
                    DepthComposer.inspect(
                        context, uri, (screen.width * LOCK_CARD_WIDTH_RATIO).roundToInt(),
                        (screen.height * LOCK_CARD_WIDTH_RATIO).roundToInt(), isMask,
                    )
                }
                if (candidate == null) {
                    AppToast.show(context, context.getString(R.string.depth_source_has_mask))
                    return@launch
                }
                val other = if (isMask) rgb else mask
                val mismatch = other?.let { DepthComposer.mismatch(candidate, it) }
                if (mismatch != null) AppToast.show(context, context.getString(mismatch))
                else updateSource(isMask, candidate)
            } catch (e: CancellationException) {
                throw e
            } catch (e: DepthComposer.WrongVideoKind) {
                val message = if (isMask) R.string.depth_mask_gray else R.string.depth_source_color
                AppToast.show(context, context.getString(message))
            } catch (e: Exception) {
                android.util.Log.w("HyperExtreme", "视频景深素材检查失败", e)
                AppToast.show(context, context.getString(R.string.depth_input_invalid))
            } finally {
                checking = false
            }
        }
    }

    fun composeVideo() {
        val original = rgb ?: return
        val alpha = mask ?: return
        if (progress >= 0 || output != null || !state.requireActivated()) return
        val save = state.saveDepthVideo
        progress = 0
        scope.launch {
            var temp: File? = null
            var saveFailed = false
            try {
                withContext(Dispatchers.IO) {
                    val file = File.createTempFile("depth-composed-", ".mp4", context.cacheDir)
                    temp = file
                    DepthComposer.compose(context, original, alpha, file) { progress = it }
                    if (save) {
                        try {
                            DepthComposer.saveToGallery(context, original.uri, file)
                        } catch (e: Exception) {
                            android.util.Log.w("HyperExtreme", "视频保存到相册失败", e)
                            saveFailed = true
                        }
                    }
                }
                output = temp
                temp = null
                if (saveFailed) AppToast.show(context, context.getString(R.string.depth_save_failed))
            } catch (e: CancellationException) {
                throw e
            } catch (e: DepthComposer.WrongVideoKind) {
                updateSource(true, null)
                AppToast.show(context, context.getString(R.string.depth_mask_gray))
            } catch (e: Exception) {
                android.util.Log.w("HyperExtreme", "视频景深合成失败", e)
                AppToast.show(context, context.getString(R.string.depth_compose_failed))
            } finally {
                temp?.delete()
                progress = -1
            }
        }
    }

    val busy = state.busy || checking || progress >= 0 || pending != null || (selected != null && preview == null)
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberPageScroll())
            .padding(top = LocalTopBarHeight.current, bottom = 32.dp),
    ) {
        // 删除钮探出卡片顶部，给分页容器内部留出绘制和点击范围。
        val badgePad = cardBadgeOverflow(width).coerceAtMost(22.dp)
        RasterModeTabRow(
            selected = tab,
            onSelect = {
                tab = it
                scope.launch { pager.springAnimateToPage(it) }
            },
            backdrop = LocalPageBackdrop.current,
            labels = listOf(R.string.depth_import_video, R.string.depth_compose_import),
            modifier = Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, top = 12.dp, bottom = 22.dp - badgePad),
        )
        val play = state.dynamicVideoCards && !busy
        val finishedPreview = rememberVideoCards(play && pager.settledPage == 0, selected)
        val sourcePreviews = rememberVideoCards(play && pager.settledPage == 1, rgb?.uri, mask?.uri)
        // 两页内容只水平移动，插值高度仅用于定位下方选项。
        AdaptiveModeHeight(pager, firstHeight, secondHeight) {
            HorizontalPager(
                state = pager,
                beyondViewportPageCount = 1,
                verticalAlignment = Alignment.Top,
                modifier = Modifier.fillMaxWidth(),
            ) { page ->
                Column(
                    modifier = Modifier.fillMaxWidth().onSizeChanged {
                        if (page == 0) firstHeight = it.height else secondHeight = it.height
                    }.padding(top = badgePad),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    val cardArea = Modifier.fillMaxWidth()
                    val buttonWidth = width * 5f / 6f
                    if (page == 0) {
                        Box(cardArea, contentAlignment = Alignment.Center) {
                            PickCard(
                                cardW = width, cardH = width * screen.height / screen.width,
                                radius = radius, surface = rememberCardSurface(),
                                hasImage = selected != null, bitmap = preview, enabled = !busy,
                                videoPreview = finishedPreview.firstOrNull(),
                                onPick = {
                                    if (state.requireActivated()) {
                                        haptic()
                                        picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
                                    }
                                },
                                onClear = {
                                    if (!busy && state.requireActivated()) {
                                        haptic()
                                        selected = null
                                    }
                                },
                            )
                        }
                        Spacer(Modifier.height(24.dp))
                        DepthButton(stringResource(R.string.replace_now), buttonWidth, !busy && preview != null) {
                            val uri = selected ?: return@DepthButton
                            haptic()
                            state.replaceVideoDepth(uri) {
                                selected = null
                                preview = null
                            }
                        }
                    } else {
                        Box(cardArea, contentAlignment = Alignment.Center) {
                            DepthSourceCards(rgb, mask, !busy, sourcePreviews, onPick = { isMask ->
                                haptic()
                                if (state.requireActivated()) {
                                    pickingMask = isMask
                                    sourcePicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
                                }
                            }, onClear = { isMask ->
                                haptic()
                                updateSource(isMask, null)
                            })
                        }
                        Spacer(Modifier.height(24.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            val label = when {
                                progress >= 0 -> stringResource(R.string.depth_progress, progress)
                                output != null -> stringResource(R.string.depth_composed)
                                else -> stringResource(R.string.depth_compose)
                            }
                            DepthButton(label, buttonWidth, !busy && rgb != null && mask != null && output == null, progress >= 0) {
                                haptic()
                                composeVideo()
                            }
                            DepthButton(stringResource(R.string.replace_now), buttonWidth, !busy && output != null) {
                                haptic()
                                val file = output ?: return@DepthButton
                                state.replaceVideoDepth(Uri.fromFile(file)) {
                                    rgb = null
                                    mask = null
                                    invalidate()
                                }
                            }
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(24.dp))
        Card(modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp), insideMargin = PaddingValues(0.dp)) {
            SwitchRow(
                title = stringResource(R.string.cycle_screen),
                summary = stringResource(R.string.quick_preview),
                checked = state.autoScreenFlash,
                onCheckedChange = state::applyAutoScreenFlash,
                enabled = !busy,
            )
            SwitchRow(
                title = stringResource(R.string.video_full_aod),
                summary = null,
                checked = state.videoFullAod,
                onCheckedChange = state::applyVideoFullAod,
                enabled = !busy,
            )
            SwitchRow(
                title = stringResource(R.string.save_depth_video),
                summary = null,
                checked = state.saveDepthVideo,
                onCheckedChange = state::applySaveDepthVideo,
                enabled = !busy,
            )
        }
    }
}

@Composable
private fun DepthButton(label: String, width: androidx.compose.ui.unit.Dp, enabled: Boolean, progressing: Boolean = false, onClick: () -> Unit) {
    Button(
        modifier = Modifier.width(width),
        colors = ButtonDefaults.buttonColorsPrimary().fadeEnabled(enabled),
        enabled = enabled,
        onClick = onClick,
    ) {
        FadingActionText(label, progress = progressing)
    }
}

@Composable
private fun DepthSourceCards(
    rgb: DepthComposer.Source?, mask: DepthComposer.Source?, enabled: Boolean,
    previews: List<VideoCardPreview?>,
    onPick: (Boolean) -> Unit, onClear: (Boolean) -> Unit,
) {
    val screen = rememberScreenSizePx()
    val px = screen.width * LOCK_CARD_WIDTH_RATIO
    val density = LocalDensity.current
    val width = with(density) { px.toDp() }
    val radius = with(density) { rememberCardRadiusPx(px, screen.width.toFloat()).toDp() }
    val surface = rememberCardSurface()
    Row(horizontalArrangement = Arrangement.spacedBy(LOCK_CARD_GAP)) {
        for (title in listOf(R.string.depth_source_video, R.string.mask_name)) {
            val isMask = title == R.string.mask_name
            val source = if (isMask) mask else rgb
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                PickCard(
                    cardW = width, cardH = width * screen.height / screen.width,
                    radius = radius, surface = surface, hasImage = source != null, bitmap = source?.preview,
                    videoPreview = previews.getOrNull(if (isMask) 1 else 0),
                    enabled = enabled, onPick = { if (enabled) onPick(isMask) },
                    onClear = { if (enabled) onClear(isMask) },
                )
                LockCardTitle(text = stringResource(title), width = width)
            }
        }
    }
}
