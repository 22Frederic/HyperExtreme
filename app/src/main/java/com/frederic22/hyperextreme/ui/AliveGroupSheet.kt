package com.frederic22.hyperextreme.ui

import androidx.compose.ui.res.stringResource
import android.net.Uri
import android.util.Size
import androidx.activity.compose.BackHandler
import com.frederic22.hyperextreme.data.CoverBitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.offset
import androidx.compose.ui.zIndex
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import com.frederic22.hyperextreme.R
import com.frederic22.hyperextreme.aicr.AicrVision
import com.frederic22.hyperextreme.data.AliveItem
import com.frederic22.hyperextreme.data.AliveCrop
import com.frederic22.hyperextreme.data.AliveDesktopBlur
import com.frederic22.hyperextreme.data.AlivePreview
import com.frederic22.hyperextreme.data.AliveStore
import com.frederic22.hyperextreme.spatial.SpatialCrop
import java.io.File
import com.frederic22.hyperextreme.data.MaskPrefs
import com.frederic22.hyperextreme.data.RasterStore
import com.frederic22.hyperextreme.ui.nav.NavBarBottomGap
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.DropdownArrowEndAction
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.LocalDismissState
import top.yukonga.miuix.kmp.squircle.squircleClip
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.glass.GlassBottomSheet
import top.yukonga.miuix.kmp.glass.GlassDialogButton
import top.yukonga.miuix.kmp.glass.GlassDialogButtonRole

/** 槽位尺寸 = 卡片流中间态卡片的 80%（与光栅浮页 `SLOT_SCALE` 同一个值）。 */
private const val ALIVE_SLOT_SCALE = 0.8f

/** 槽位间距（与光栅浮页 `SLOT_GAP` 逐值一致）。 */
private val ALIVE_SLOT_GAP = 12.dp

/** 息屏样式的下拉选项（下标对应 AliveStore 的样式 ID）。 */
internal val ALIVE_STYLE_LABELS = listOf(R.string.style_sail, R.string.style_glow, R.string.style_moon, R.string.style_dawn, R.string.style_peaks, R.string.style_galaxy)

/** 「参数调整卡」的圆角（miuix 功能卡标准 16dp；图片槽位另有自己的口径，见 [AliveSlot]）。 */
private val ALIVE_CARD_RADIUS = 16.dp

/**
 * Alive 壁纸的**编辑浮页**（2026-11-08）。
 *
 * 与光栅浮页（`RasterGroupSheet`）同一副骨架（顶栏 ✕ / ✓、底部按钮组、配色与
 * 启用条件都照抄），但内容只有**三个固定槽**，没有拖拽排序、没有多选：
 *
 * ```
 * [AOD]  [锁屏]  [桌面]        ← 三张等大
 *  AOD    锁屏    桌面         ← 卡片下 8dp，字号/颜色同选项 summary
 * 桌面与锁屏一致        [开关]
 * [计算锁屏景深] [删除锁屏景深]
 * [导入/更换锁屏的遮罩或主体]
 * ```
 *
 * * **AOD 卡**仅留光可点，有图取景，无图选图；
 * * **锁屏卡**点击导图，导入后立刻重算 AOD 预览；
 * * **桌面卡**点击导图；开了「桌面与锁屏一致」就置灰、直接显示锁屏那张。
 *
 * 保存条件：锁屏与桌面都有图（或开了「一致」）。
 */
@Composable
internal fun AliveGroupSheet(
    show: Boolean,
    group: AliveItem?,
    /**
     * 这一次是**新建**（页面刚建的空组）还是编辑已有卡。
     *
     * ⚠️ 不能靠 `group == null` 判断：新建流程也会先建一个空组再进浮页，
     * 那样标题永远是「编辑」（2026-11-08 用户指出）。
     */
    isNew: Boolean = false,
    onDismiss: () -> Unit,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val haptic = rememberClickHaptic()

    var working by remember { mutableStateOf<AliveItem?>(null) }

    /**
     * 编辑草稿（2026-11-09）。**浮页里所有改动都只进它，不写 meta.json** ——
     * 点 ✓ 才 [AliveStore.Draft.commit]，点 ✕ / 左上角关闭就 [AliveStore.Draft.rollback]。
     * 与光栅 `RasterGroupSheet` 的 `names` 同一语义。
     */
    var draft by remember { mutableStateOf<AliveStore.Draft?>(null) }
    var importing by remember { mutableStateOf(false) }
    /** AOD 预览正在算。 */
    var generating by remember { mutableStateOf(false) }
    /** 正在跑的景深任务（null = 空闲）；按钮文案靠它显示「处理中…」。 */
    var runningTask by remember { mutableStateOf<String?>(null) }
    /** 锁屏封面（Compose Bitmap），导入 / 换图后重解码。 */
    var lockBmp by remember { mutableStateOf<android.graphics.Bitmap?>(null) }
    var deskBmp by remember { mutableStateOf<android.graphics.Bitmap?>(null) }
    var aodBmp by remember { mutableStateOf<android.graphics.Bitmap?>(null) }
    var maskBusy by remember { mutableStateOf(false) }
    /** 等用户确认「尺寸与壁纸不一致」的那次导入（照光栅同一套流程）。 */
    var pendingMask by remember { mutableStateOf<Triple<AliveItem, Uri, RasterStore.SubjectProbe>?>(null) }
    /**
     * `close()` 的幂等守卫（2026-11-18）。
     *
     * 遮罩 tap 和下滑拖拽两套手势都可能在一次关闭里触发 `onDismissRequest`（光栅那边
     * 因此误删过整组）。这边虽然用 `isNew` 参数（快照）判断、二次调用只会重复 `rollback`，
     * 仍然加一层守卫，避免草稿被回滚两次。
     */
    var closed by remember { mutableStateOf(false) }
    var checking by remember { mutableStateOf(false) }
    var showDiscard by remember { mutableStateOf(false) }

    // 各槽按源图及取景各自缓存，修改桌面不会重解锁屏和 AOD。
    val screen = remember(ctx) { AliveCrop.screenSize(ctx) }
    val density = LocalDensity.current
    val slotW = with(density) { (screen.width * CARD_WIDTH_RATIO * ALIVE_SLOT_SCALE).toDp() }
    val slotH = slotW * (screen.height.toFloat() / screen.width)
    val output = with(density) { Size(slotW.roundToPx(), slotH.roundToPx()) }
    val blurRadius = remember(ctx) { AliveDesktopBlur.maxRadiusPx(ctx) }
    var lockKeyCached by remember { mutableStateOf<Pair<File, SpatialCrop.Crop>?>(null) }
    var deskKeyCached by remember { mutableStateOf<Triple<File, SpatialCrop.Crop, Int>?>(null) }
    var deskFadeMs by remember { mutableStateOf(COVER_FADE_MS) }
    // 预览仅在内存里更新，确认时才落盘，避免与锁屏景深同时改写草稿。
    val previewMutex = remember { Mutex() }
    var previewJob by remember { mutableStateOf<Job?>(null) }
    var previewDirty by remember { mutableStateOf(false) }
    var previewFailed by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    LaunchedEffect(draft) {
        val file = draft?.item?.aod
        val initial = file?.let { withContext(Dispatchers.IO) { AliveStore.decode(it, 720) } }
        if (!previewDirty) aodBmp = initial
    }
    LaunchedEffect(
        working?.lock, working?.desktop, working?.followLock,
        working?.lockCrop, working?.desktopCrop, working?.desktopBlur, screen, blurRadius,
    ) {
        val g = working ?: return@LaunchedEffect
        val lockKey = g.lock?.let { it to g.lockCrop }
        val deskKey = g.desktopSource?.let {
            Triple(it, g.desktopCrop, if (g.desktopBlur) blurRadius else 0)
        }
        if (lockKey != lockKeyCached) {
            lockBmp = withContext(Dispatchers.IO) {
                lockKey?.let { (file, crop) -> CoverBitmap.decode(file, output, aliveCrop = crop) }
            }
            lockKeyCached = lockKey
        }
        if (deskKey != deskKeyCached) {
            val old = deskKeyCached
            val next = when {
                deskKey == null -> null
                deskKey.third == 0 && (deskKey.first to deskKey.second) == lockKey -> lockBmp
                else -> withContext(Dispatchers.IO) {
                    val frame = CoverBitmap.decode(deskKey.first, output, aliveCrop = deskKey.second)
                    if (frame == null || deskKey.third == 0) frame else {
                        val blurred = AliveDesktopBlur.render(
                            frame, SpatialCrop.DEFAULT, screen, output.width, deskKey.third,
                        )
                        if (frame !== blurred) frame.recycle()
                        blurred
                    }
                }
            }
            deskFadeMs = if (old != null && deskKey != null &&
                old.first == deskKey.first && old.third != deskKey.third
            ) AliveDesktopBlur.FADE_MS else COVER_FADE_MS
            deskBmp = next
            deskKeyCached = deskKey
        }
        // ⚠️ **不要 recycle 旧的**：Compose 的 `asImageBitmap()` 仍持有引用，
        // 旧的被回收后下一次绘制直接抛「trying to use a recycled bitmap」。
        // 720 短边的几张小图交给 GC 就行，一次浮页最多重解三四回。
    }

    /**
     * 卡片流的滚动位置 —— **必须提到 `WindowBottomSheet` 外面**（2026-11-09 用户报
     * 「打开浮页 → 关闭 → 卡片自动跳到第一个」）。
     *
     * 写在里面的 `rememberScrollState()` 挂在浮页内容那棵子树上，miuix 收起浮页时会把
     * 内容移出组合 ⇒ 状态被丢掉，下次打开从 0 开始。放在这里就跟着 `AliveGroupSheet`
     * 自己的生命周期走（页面**常驻组合**它），开关多少次都停在原处。
     */
    val slotsScroll = rememberScrollState()

    /**
     * 重算 AOD 预览（只进草稿）。
     *
     * 源图看 [AliveItem.effectiveAodSrc]（「AOD 与锁屏一致」= 锁屏图，否则 = AOD 自己的图）；
     * 算法看 [AliveItem.style]：启航画圆球，其余样式使用各自的遮罩。
     * 源为空（留光 + 关一致 + 还没选图）时把预览清掉，卡片回到「新建」态。
     */
    fun regenerateAod(item: AliveItem, rollbackCrop: (() -> Unit)? = null) {
        previewJob?.cancel()
        val srcFile = item.effectiveAodSrc
        previewFailed = false
        generating = srcFile != null
        if (srcFile == null) {
            previewDirty = true
            aodBmp = null
            return
        }
        val crop = if (item.style == AliveStore.STYLE_LIUGUANG) item.aodCrop else item.lockCrop
        previewJob = scope.launch {
            // 解码和绘制不可中断，连切时只让最后一个请求排队，旧结果不回填。
            val preview = previewMutex.withLock {
                withContext(Dispatchers.IO) {
                    val src = AliveStore.decode(srcFile, 1080) ?: return@withContext null
                    try {
                        if (item.style in AliveStore.STYLE_LIUGUANG..AliveStore.STYLE_YINHE) {
                            AlivePreview.renderMask(ctx.assets, src, screen, crop, item.style)
                        } else {
                            AlivePreview.render(src, screen, crop)
                        }
                    } finally {
                        src.recycle()
                    }
                }
            }
            if (preview != null) {
                aodBmp = preview
                previewDirty = true
            } else {
                previewFailed = true
                if (rollbackCrop != null) {
                    snapshotFlow { importing || maskBusy || runningTask != null }.first { !it }
                    rollbackCrop()
                }
                AppToast.show(ctx, ctx.getString(R.string.preview_failed))
            }
            generating = false
        }
    }

    LaunchedEffect(show, group?.id) {
        if (!show) return@LaunchedEffect
        val g = group ?: return@LaunchedEffect
        // 每次打开都新建一份草稿：上次残留的改动不该跟着这一次
        previewJob?.cancel()
        previewJob = null
        generating = false
        previewDirty = false
        previewFailed = false
        saving = false
        aodBmp = null
        draft = AliveStore.Draft(g)
        working = g
        runningTask = null
        closed = false
        checking = false
        showDiscard = false
        // 旧窗口可能超出 2×。按迁移后的实际取景刷新草稿，不触碰已保存的预览。
        if (g.legacyPaperPreview && g.effectiveAodSrc != null) regenerateAod(g)
    }

    val cropEditor = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode != android.app.Activity.RESULT_OK || closed || !show) {
            return@rememberLauncherForActivityResult
        }
        val selection = HomeBgCropActivity.aliveSelection(result.data) ?: return@rememberLauncherForActivityResult
        val d = draft ?: return@rememberLauncherForActivityResult
        val current = working ?: return@rememberLauncherForActivityResult
        val (file, oldCrop) = when (selection.slot) {
            AliveStore.Slot.AOD -> {
                if (current.style != AliveStore.STYLE_LIUGUANG) return@rememberLauncherForActivityResult
                current.effectiveAodSrc to current.aodCrop
            }
            AliveStore.Slot.LOCK -> current.lock to current.lockCrop
            AliveStore.Slot.DESKTOP -> current.desktopSource to current.desktopCrop
        }
        val blurChanged = selection.slot == AliveStore.Slot.DESKTOP && current.desktopBlur != selection.desktopBlur
        if (selection.file != file || (selection.crop == oldCrop && !blurChanged)) {
            return@rememberLauncherForActivityResult
        }
        val next = d.setCrop(selection.slot, selection.crop, selection.desktopBlur)
        working = next
        if (selection.slot == AliveStore.Slot.AOD ||
            (selection.slot == AliveStore.Slot.LOCK && next.style != AliveStore.STYLE_LIUGUANG)
        ) {
            regenerateAod(next) {
                working = d.setCrop(selection.slot, oldCrop)
            }
        }
    }

    /**
     * 清掉一个槽（含它的景深附属）。锁屏槽连带把 AOD 预览一起删 —— 预览是从它算出来的。
     * **文件只登记、不删**（点了 ✓ 才真删）。
     */
    fun removeSlot(slot: AliveStore.Slot) {
        val d = draft ?: return
        haptic()
        scope.launch {
            importing = true
            try {
                val next = withContext(Dispatchers.IO) { d.clearSlot(slot) }
                working = next
                if (slot == AliveStore.Slot.AOD || (slot == AliveStore.Slot.LOCK && next.aodUsesLock)) {
                    regenerateAod(next)
                }
            } finally {
                importing = false
            }
        }
    }

    fun handlePick(slot: AliveStore.Slot, uri: Uri?) {
        if (uri == null) return
        val d = draft ?: return
        scope.launch {
            importing = true
            val next = withContext(Dispatchers.IO) { d.importImage(ctx, slot, uri) }
            importing = false
            if (next == null) {
                AppToast.show(ctx, ctx.getString(R.string.image_retry))
                return@launch
            }
            working = next
            // 锁屏图变了要重算（AOD 跟着锁屏时）；AOD 自己换图也要重算
            if (slot == AliveStore.Slot.LOCK || slot == AliveStore.Slot.AOD) regenerateAod(next)
        }
    }

    val lockPicker = rememberLauncherForActivityResult(ImagePick.One()) { r ->
        handlePick(AliveStore.Slot.LOCK, ImagePick.consume(ctx, r).firstOrNull())
    }
    val deskPicker = rememberLauncherForActivityResult(ImagePick.One()) { r ->
        handlePick(AliveStore.Slot.DESKTOP, ImagePick.consume(ctx, r).firstOrNull())
    }
    val aodPicker = rememberLauncherForActivityResult(ImagePick.One()) { r ->
        handlePick(AliveStore.Slot.AOD, ImagePick.consume(ctx, r).firstOrNull())
    }

    fun openLockSlot(item: AliveItem?) {
        val file = item?.lock
        if (file == null) {
            lockPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        } else {
            cropEditor.launch(HomeBgCropActivity.aliveIntent(ctx, file, AliveStore.Slot.LOCK, item.lockCrop))
        }
    }

    /**
     * 遮罩 / 主体导入（只对锁屏那张）。
     *
     * 与光栅的差别：**不做尺寸一致性弹窗** —— Alive 只有一张锁屏图，直接按原图尺寸
     * 缩放即可（错位风险由用户自己感知，少一次打断）。
     */
    /** 真正落盘：主体直接缩放存、遮罩合成成主体（都走草稿的 `importDepth`）。 */
    fun applyDepth(uri: Uri, kind: RasterStore.SubjectKind) {
        val d = draft ?: return
        scope.launch {
            maskBusy = true
            val next = withContext(Dispatchers.IO) { d.importDepth(ctx, uri, kind) }
            maskBusy = false
            if (next != null) {
                working = next
                AppToast.show(
                    ctx,
                    if (kind == RasterStore.SubjectKind.MASK) ctx.getString(R.string.mask_imported) else ctx.getString(R.string.subject_imported),
                )
            } else {
                AppToast.show(ctx, ctx.getString(R.string.import_failed))
            }
        }
    }

    /**
     * 导入遮罩 / 主体 —— **完全照光栅的流程**（2026-11-08 用户要求）：
     *
     * 1. `probeSubject` 判类型：有透明区域 ⇒ 主体；灰度 ⇒ 遮罩；都不是 ⇒ 拒绝；
     * 2. 尺寸与原图不一致 ⇒ 弹「尺寸与壁纸不一致」，确认后才继续；
     * 3. 落盘：主体直接缩放到锁屏图尺寸；**遮罩走 `MaskComposer.compose` 合成成主体**
     *    （黑→透明、白→保留），与光栅 `applySubject` 是同一套算法。
     */
    val maskPicker = rememberLauncherForActivityResult(ImagePick.One()) { r ->
        val uri = ImagePick.consume(ctx, r).firstOrNull()
            ?: return@rememberLauncherForActivityResult
        val g = working ?: return@rememberLauncherForActivityResult
        scope.launch {
            maskBusy = true
            val probe = withContext(Dispatchers.IO) { AliveStore.probeSubject(ctx, g, uri) }
            maskBusy = false
            when {
                probe == null -> AppToast.show(ctx, ctx.getString(R.string.unreadable))
                probe.kind == RasterStore.SubjectKind.INVALID ->
                    AppToast.show(ctx, ctx.getString(R.string.not_mask))
                !probe.sizeMatch -> pendingMask = Triple(g, uri, probe)
                else -> applyDepth(uri, probe.kind)
            }
        }
    }

    /** 计算 / 删除锁屏景深（AICR 抠图），与光栅同一套 `AicrVision`。结果只进草稿。 */
    fun computeDepth() {
        val d = draft ?: return
        val lock = working?.lock ?: return
        if (runningTask != null) return
        haptic()
        runningTask = "compute"
        scope.launch {
            val bmp = withContext(Dispatchers.IO) {
                val r = AicrVision.segmentFile(ctx, lock)
                r.bitmap ?: r.mask
            }
            val next = withContext(Dispatchers.IO) { d.setLockSubject(bmp) }
            bmp?.recycle()
            runningTask = null
            if (next.lockSubject == null) {
                AppToast.show(ctx, ctx.getString(R.string.depth_failed))
            } else {
                working = next
            }
        }
    }

    fun deleteDepth() {
        val d = draft ?: return
        if (runningTask != null) return
        haptic()
        runningTask = "delete"
        scope.launch {
            val next = withContext(Dispatchers.IO) { d.setLockSubject(null) }
            runningTask = null
            working = next
        }
    }

    /**
     * 收尾。**空组清理必须在这里做**（2026-11-08 真机 bug）：
     * 页面持有的 `group` 是**打开时的快照**，浮页里导入图片只改内部的 [working]，
     * 页面那个值永远是空组 ⇒ 如果让页面按 `isEmpty` 判空删组，点 ✓ 会把刚导入的整组删掉
     * （现象就是「点 ✓ 不保存」）。
     */
    /**
     * **取消**（左上角 ✕ / 下拉关闭 / 返回键）：什么都不存。
     *
     * - 编辑已有组：回滚草稿（只删本次新写的文件），`meta.json` 一个字节没动、
     *   旧的 `aod.png` / `*.subject.png` 也没被覆盖（草稿期写的是 `.draft`）；
     * - 新建组：整组目录删掉（含已经导入的图）。
     *
     * 用户 2026-11-09：「alive 壁纸控件更改过，即便点左上角关闭也会被存储，
     * 应该像光栅一样更改要点击右上角确认才生效」。
     */
    val busy = saving || importing || maskBusy || runningTask != null || checking
    val pendingEdits = working?.let { item ->
        group != null && item.copy(aod = group.aod, aodVer = group.aodVer) != group
    } == true

    fun close() {
        if (closed) return
        closed = true
        previewJob?.cancel()
        val d = draft
        val g = working
        if (isNew) {
            // 整组目录都没了，rollback 只是兜底
            d?.rollback()
            if (g != null) AliveStore.delete(g)
        } else {
            d?.rollback()
        }
        onDismiss()
    }

    /**
     * **确认**（右上角 ✓）：校验通过后才真正落盘。
     *
     * 校验口径（2026-11-09 用户要求「按实际状态提示」）：
     * * 锁屏：**永远必填**（AOD 层与转场都以它为源）；
     * * 桌面：开「桌面与锁屏一致」时跟随锁屏、不算缺；否则必填；
     * * AOD：只有「留光 + 关『AOD 与锁屏一致』」才算一槽（`aodPickable`），此时必填；
     *   其它情况 AOD 是用锁屏图算出来的，不参与校验。
     *
     * 文案统一成「AOD/锁屏/桌面还没有选择图片」，缺几项报几项（顺序 AOD → 锁屏 → 桌面）。
     * 原来那两条「锁屏和桌面都要选图」「至少给锁屏选一张图」已删 —— 它们说不出到底缺哪张。
     */
    fun requestClose() {
        if (closed || !show || busy || showDiscard || pendingMask != null) return
        val d = draft ?: return
        if (!pendingEdits) {
            close()
            return
        }
        checking = true
        scope.launch {
            val changed = withContext(Dispatchers.IO) { d.hasChanges() }
            if (draft !== d || closed) return@launch
            checking = false
            if (changed) showDiscard = true else close()
        }
    }

    fun finish() {
        if (closed || saving || busy || showDiscard) return
        val g = working
        if (g != null) {
            val missing = buildList {
                if (g.aodPickable && g.aodSrc == null) add("AOD")
                if (g.lock == null) add(ctx.getString(R.string.lock_screen))
                if (!g.followLock && g.desktop == null) add(ctx.getString(R.string.home_screen))
            }
            if (missing.isNotEmpty()) {
                AppToast.show(ctx, ctx.getString(R.string.missing_image, missing.joinToString("/")))
                return
            }
        }
        val d = draft ?: return
        saving = true
        scope.launch {
            try {
                if (previewFailed) regenerateAod(d.item)
                previewJob?.join()
                if (previewFailed || draft !== d || closed) return@launch
                if (previewDirty) {
                    val bitmap = aodBmp
                    val before = d.item.aodVer
                    val next = withContext(Dispatchers.IO) { d.setAod(bitmap) }
                    if (next.aodVer == before) {
                        AppToast.show(ctx, ctx.getString(R.string.preview_failed))
                        return@launch
                    }
                }
                android.util.Log.i(
                    "HX-ALIVE-UI",
                    "finish: isNew=$isNew id=${g?.id} style=${g?.style} lock=${g?.lock?.name} " +
                        "desk=${g?.desktop?.name} isEmpty=${g?.isEmpty} followLock=${g?.followLock}",
                )
                closed = true
                d.commit()
                // 新建的组排到第一个（与光栅 `RasterGroupSheet.finish` **完全同位置、同条件**）：
                // 顺序持久化在 `aliveGroupOrder`，页面 onDismiss 的 reload 会按它重排。
                // 编辑已有组不动顺序（v1.22.37 用户报过：一编辑就跳到第一个）。
                if (isNew && g != null && !g.isEmpty) {
                    val p = MaskPrefs(ctx)
                    p.setAliveGroupOrder(listOf(g.id) + p.aliveGroupOrder.filterNot { it == g.id })
                }
                onDismiss()
            } finally {
                saving = false
            }
        }
    }

    // 玻璃浮页（miuix 0.9.5）：窗口级 WindowBottomSheet → 同层级 GlassBottomSheet。
    // ⚠️ 它是 overlay（`renderInRootScaffold = true`），必须活在 Scaffold 子树内
    //（本函数由 AliveWallpaperPage 在页面 content 里调）；采样层见 [LocalPageBackdrop]。
    GlassBottomSheet(
        onDismissRequest = { requestClose() },
        modifier = groupSheetHandleBlocker(),
        allowDismiss = !busy && !showDiscard,
        enableNestedScroll = false,
        show = show,
        backdrop = LocalPageBackdrop.current,
        title = if (isNew) stringResource(R.string.alive_new) else stringResource(R.string.alive_edit),
        // **横向 24dp**（beta01 的观感，2026-11-25 用户要求恢复）：
        // rc01 把 `GlassBottomSheet` 的默认内边距抽成 `GlassBottomSheetDefaults.InsideMargin`
        // 并砍到 12dp ⇒ 卡片流贴边。写死旧值，不跟上游默认。
        insideMargin = DpSize(24.dp, 0.dp),
        startAction = {
            IconButton(onClick = { haptic(); requestClose() }) {
                AliveSheetIcon(AliveIconKind.Close, stringResource(R.string.close))
            }
        },
        endAction = {
            IconButton(onClick = { haptic(); finish() }) {
                AliveSheetIcon(AliveIconKind.Check, stringResource(R.string.done))
            }
        },
    ) { innerPadding ->
        // ⚠️ miuix 0.9.5-rc03（2026-11-30）起 `GlassBottomSheet.progressiveBlur` 默认 **false**
        // ⇒ 标题栏是**占位式**（`overlayHeader = false`），`PaddingValues` 恒为 0。
        // 这里继续吃 `innerPadding`：当前是空操作，但切回 `progressiveBlur = true`（覆盖式，
        // top = 实测 header 高度）时不用再补 —— 那时不吃就会顶到标题栏下面（rc01~rc02 的老坑）。
        val g = working
        BackHandler(enabled = show && pendingEdits && !showDiscard && pendingMask == null) {
            requestClose()
        }
        val idle = !busy && !showDiscard
        val hasSubject = g?.lockSubject != null
        val hasLock = g?.lock != null

        Column(
            modifier = Modifier
                .fillMaxWidth()
                // 标题栏留出的 top：rc03 默认占位式 ⇒ 恒 0；开 progressiveBlur 时才非 0（见上）。
                .padding(innerPadding)
                .padding(bottom = NavBarBottomGap),
        ) {
            // ── 三张卡 ──（尺寸 / 间距与光栅浮页的槽位逐值一致：0.45×0.8 屏宽、12dp 间距）
            // ⚠️ 徽标探出量必须留成 **Row 自己的 padding**（照光栅 `RasterGroupSheet` 的注释）：
            //    写在 `horizontalScroll` 外面只是把**视口**缩小，内容照样贴边、徽标照样被裁；
            //    `end` 还要额外加 badgePad，否则滚到底时末卡右半个钮会被裁掉。
            val badgePad = cardBadgeOverflow(slotW)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(slotsScroll),
                contentAlignment = Alignment.CenterStart,
            ) {
                Row(
                    // ⚠️ **不加 `padding(horizontal = 12.dp)`**（2026-11-09 用户报「按钮 / 卡片流
                    //    感觉在控件的框里面」）：光栅那页的卡片流是贴到浮页内容边界的
                    //    （`RasterGroupSheet` 的 Row 只有 `padding(end = badgePad)`），
                    //    这里多加 12dp 就会整体右移、视觉上「套了一层框」。
                    //    卡宽公式两边本来就一致（`屏宽 × 0.45 × 0.8`），不用动。
                    modifier = Modifier.padding(
                        end = badgePad,
                        top = badgePad,
                        bottom = badgePad,
                    ),
                    horizontalArrangement = Arrangement.spacedBy(ALIVE_SLOT_GAP),
                ) {
                // 留光共享锁屏原图时仍可独立取景，只有独立源图允许删除。
                val aodPickable = g?.aodPickable == true
                AliveSlot(
                    title = "AOD",
                    bitmap = aodBmp,
                    removeKey = g?.aodSrc,
                    openFilled = true,
                    enabled = idle && g?.style == AliveStore.STYLE_LIUGUANG,
                    // 只有「没有旧图可看」时才盖忙碌暗罩（首次生成 / 清空后重建）。
                    // 切样式时旧预览要一直留着，新图就绪后覆盖淡入 ——
                    // 中间压一层暗罩会让人误以为图没了（2026-11-09 用户要求）。
                    busy = generating && aodBmp == null,
                    width = slotW,
                    height = slotH,
                    // 自己选的图才给删（删完回到「新建」态）；跟随锁屏时这张是生成物，不给删
                    onRemove = if (!showDiscard && aodPickable && g?.aodSrc != null) {
                        ({ removeSlot(AliveStore.Slot.AOD) })
                    } else {
                        null
                    },
                    onClick = {
                        haptic()
                        val file = g?.effectiveAodSrc
                        when {
                            g != null && file != null -> cropEditor.launch(
                                HomeBgCropActivity.aliveIntent(ctx, file, AliveStore.Slot.AOD, g.aodCrop),
                            )
                            g?.aodUsesLock == true -> openLockSlot(g)
                            else -> aodPicker.launch(
                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                            )
                        }
                    },
                )
                // 锁屏有图时进入显示区域，空槽用于选图。
                AliveSlot(
                    title = stringResource(R.string.lock_screen),
                    openFilled = true,
                    bitmap = lockBmp,
                    enabled = idle,
                    width = slotW,
                    height = slotH,
                    onRemove = if (!showDiscard && g?.lock != null && lockBmp != null) ({ removeSlot(AliveStore.Slot.LOCK) }) else null,
                    onClick = {
                        haptic()
                        openLockSlot(g)
                    },
                )
                // 桌面始终编辑自己的取景，开「一致」时只共用源图。
                AliveSlot(
                    title = stringResource(R.string.home_screen),
                    openFilled = true,
                    bitmap = deskBmp,
                    fadeMs = deskFadeMs,
                    enabled = idle,
                    width = slotW,
                    height = slotH,
                    // 开「一致」时桌面显示的是锁屏那张，删除钮属于锁屏卡
                    onRemove = if (!showDiscard && g?.desktop != null && !g.followLock && deskBmp != null) {
                        ({ removeSlot(AliveStore.Slot.DESKTOP) })
                    } else {
                        null
                    },
                    onClick = {
                        haptic()
                        val file = g?.desktopSource
                        when {
                            file != null -> cropEditor.launch(
                                HomeBgCropActivity.aliveIntent(
                                    ctx, file, AliveStore.Slot.DESKTOP, g.desktopCrop, g.desktopBlur,
                                ),
                            )
                            g?.followLock == true -> openLockSlot(g)
                            else -> deskPicker.launch(
                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                            )
                        }
                    },
                )
                }
            }

            // 「尺寸与壁纸不一致」（照光栅同一条文案与交互）
            val pm = pendingMask
            AppGlassDialog(
                title = stringResource(R.string.mismatch),
                summary = if (pm == null) "" else {
                    val what = if (pm.third.kind == RasterStore.SubjectKind.MASK) stringResource(R.string.mask_name) else stringResource(R.string.subject_name)
                    stringResource(R.string.size_warning, what, pm.third.srcW, pm.third.srcH, pm.third.dstW, pm.third.dstH)
                },
                show = pm != null,
                onDismissRequest = { pendingMask = null },
            ) {
                val dismissState = LocalDismissState.current
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    // 与光栅 / 遮罩页的尺寸弹窗逐字一致：统一走 [TextButtonLike]
                    // （miuix TextButton + textButtonColors 会渲染成"取消纯文字 / 确定灰底"的错位观感）。
                    TextButtonLike(
                        text = stringResource(R.string.cancel),
                        onClick = {
                            pendingMask = null
                            dismissState?.invoke()
                        },
                    )
                    Spacer(Modifier.width(20.dp))
                    TextButtonLike(
                        text = stringResource(R.string.okay),
                        primary = true,
                        onClick = {
                            val p = pm
                            pendingMask = null
                            dismissState?.invoke()
                            if (p != null) applyDepth(p.second, p.third.kind)
                        },
                    )
                }
            }

            GroupDiscardDialog(showDiscard, onCancel = { showDiscard = false }) {
                showDiscard = false
                close()
            }

            // ── 选项 ──
            //
            // 三行**共用一个看不见的卡片**（2026-11-09 用户要求）：
            // 整块只有一圈 `squircleClip(16dp)`（把各行的 ripple 裁成卡片形状），
            // **不填色、不加描边**。每行各自可点，行内 16/12 内边距，行间不再加额外间距。
            val isLiuguang = g?.style == AliveStore.STYLE_LIUGUANG
            // 三行共用一块卡片（2026-11-09 用户要求「色值跟『删除锁屏景深』按钮一样」）。
            // 那个按钮是 miuix `Button` 的默认样式，容器色 = `colorScheme.secondaryVariant`
            //（`ButtonDefaults.buttonColors()` 的默认 containerColor）。
            // ⚠️ 不能用 `Card`：`CardDefaults` 的默认色是 `surface`，与浮页底色几乎相同 ⇒ 看不出卡片。
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    // 不加 horizontal 内边距：要和上面卡片流的第一张卡左对齐
                    .padding(top = 12.dp)
                    .squircleClip(ALIVE_CARD_RADIUS)
                    .background(rememberGlassCardSurface()),
            ) {
                // ① 息屏样式：下拉，无 summary
                AliveStyleRow(
                    title = stringResource(R.string.aod_style),
                    options = ALIVE_STYLE_LABELS.map { stringResource(it) },
                    selectedIndex = g?.style ?: AliveStore.STYLE_QIHANG,
                    enabled = idle,
                    onSelect = { index ->
                        haptic()
                        val d = draft ?: return@AliveStyleRow
                        val next = d.setStyle(index)
                        working = next
                        // 样式变了预览必须重算（球 ↔ 相片）
                        regenerateAod(next)
                    },
                )

                // ② AOD 与锁屏一致：只在「留光」下可点，默认开
                val aodRowEnabled = idle && isLiuguang
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = aodRowEnabled) {
                            haptic()
                            val d = draft ?: return@clickable
                            val cur = working ?: return@clickable
                            val next = d.setAodFollowLock(!cur.aodFollowLock)
                            working = next
                            regenerateAod(next)
                        },
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.aod_match),
                                style = MiuixTheme.textStyles.headline1,
                                // 不可点时标题跟着变淡（2026-11-09 用户要求）——
                                // 只让开关置灰的话，文字看着还能点
                                color = if (aodRowEnabled) {
                                    Color.Unspecified
                                } else {
                                    MiuixTheme.colorScheme.onSurfaceVariantSummary
                                },
                            )
                            Text(
                                text = stringResource(R.string.glow_only),
                                style = MiuixTheme.textStyles.body2,
                                // ⚠️ **不要 `copy(alpha = 1f)`**（2026-11-10 用户对比 miuix
                                //    标准 `SwitchRow` 发现）：`onSurfaceVariantSummary` 本身就是
                                //    约 60% 的黑，抬到 1 就变成**纯黑**、和标题一样。
                                //    不可点时用 `disabledOnSurface`（比 summary 更淡）。
                                color = if (aodRowEnabled) {
                                    MiuixTheme.colorScheme.onSurfaceVariantSummary
                                } else {
                                    MiuixTheme.colorScheme.disabledOnSurface
                                },
                            )
                        }
                        Switch(
                            checked = g?.aodUsesLock != false,
                            onCheckedChange = { on ->
                                haptic()
                                val d = draft ?: return@Switch
                                val next = d.setAodFollowLock(on)
                                working = next
                                regenerateAod(next)
                            },
                            enabled = aodRowEnabled,
                        )
                    }
                }

                // ③ 桌面与锁屏一致
                // 整行可点：点文字 / 点空白 / 点开关都是同一个意思
                //（开关自己的 `onCheckedChange` 也会被触发，但它会先吃掉这次点击，不会双翻转）
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = idle) {
                            haptic()
                            val d = draft ?: return@clickable
                            val cur = working ?: return@clickable
                            working = d.setFollowLock(!cur.followLock)
                        },
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(R.string.home_match),
                            style = MiuixTheme.textStyles.headline1,
                            modifier = Modifier.weight(1f),
                        )
                        Switch(
                            checked = g?.followLock == true,
                            onCheckedChange = { on ->
                                haptic()
                                val d = draft ?: return@Switch
                                working = d.setFollowLock(on)
                            },
                            enabled = idle,
                        )
                    }
                }
            }

            // ── 景深按钮（照光栅：常规底 + 彩色字，各占一半）──
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                AliveDepthButton(
                    text = stringResource(R.string.lock_compute),
                    tint = MiuixTheme.colorScheme.primary,
                    enabled = idle && hasLock && !hasSubject,
                    running = runningTask == "compute",
                    modifier = Modifier.weight(1f),
                    onClick = { computeDepth() },
                )
                AliveDepthButton(
                    text = stringResource(R.string.lock_delete),
                    tint = MiuixTheme.colorScheme.error,
                    enabled = idle && hasSubject,
                    running = runningTask == "delete",
                    modifier = Modifier.weight(1f),
                    onClick = { deleteDepth() },
                )
            }

            // ── 遮罩 / 主体 ──
            GlassDialogButton(
                onClick = {
                    haptic()
                    maskPicker.launch(
                        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                    )
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 12.dp),
                enabled = idle && hasLock,
                colors = top.yukonga.miuix.kmp.glass.GlassDialogButtonDefaults
                    .buttonColors(GlassDialogButtonRole.Primary).fadeEnabled(idle && hasLock),
                role = GlassDialogButtonRole.Primary,
            ) {
                FadingActionText(
                    text = when {
                        maskBusy -> stringResource(R.string.processing)
                        // 导入遮罩后产出锁屏主体，以 lockSubject 判断是否更换。
                        g?.lockSubject != null -> stringResource(R.string.lock_change)
                        else -> stringResource(R.string.lock_import)
                    },
                )
            }
        }

    }
}

/**
 * 「息屏样式」那一行（2026-11-09）。
 *
 * 入口是**下拉的样子**（标题 + 当前值 + 箭头），点开用 [WindowDialog] 列选项；
 * 弹窗样式照 `RestartDialog`（「选择要重启的应用」），选项左边带一张默认预览图。
 *
 * ⚠️ 为什么不用 miuix 的 `OverlayListPopup` / `DropdownRow`：它们的弹层是**独立 Popup 窗口**，
 * 而浮页 `WindowBottomSheet` 本身也是一个高层的 WindowManager 窗口 —— 层级压不过去，
 * 表现就是「点了没反应」或「弹出来埋在浮层下面」。浮页里唯一能盖在上面的只有 `WindowDialog`。
 */
@Composable
private fun AliveStyleRow(
    title: String,
    options: List<String>,
    selectedIndex: Int,
    enabled: Boolean,
    onSelect: (Int) -> Unit,
) {
    var pickerOpen by remember { mutableStateOf(false) }
    val haptic = rememberClickHaptic()
    val actionColor = MiuixTheme.colorScheme.onSurfaceVariantActions

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled) {
                haptic()
                pickerOpen = true
            }
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            style = MiuixTheme.textStyles.headline1,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = options.getOrElse(selectedIndex) { "" },
            fontSize = MiuixTheme.textStyles.body2.fontSize,
            color = if (enabled) actionColor else actionColor.copy(alpha = 0.4f),
            modifier = Modifier.padding(end = 8.dp),
        )
        DropdownArrowEndAction(
            actionColor = if (enabled) actionColor else actionColor.copy(alpha = 0.4f),
        )
    }

    AppGlassDialog(
        title = title,
        show = pickerOpen,
        onDismissRequest = { pickerOpen = false },
    ) {
        val dismissState = LocalDismissState.current
        val primary = MiuixTheme.colorScheme.primary
        Column(Modifier.fillMaxWidth().heightIn(max = 480.dp).verticalScroll(rememberScrollState())) {
            options.forEachIndexed { index, label ->
                val selected = index == selectedIndex
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .clickable {
                            // 选项也要有振动（2026-11-09 用户要求）——
                            // 之前在弹窗里点选项是「静默」的，手感与其它地方不一致
                            haptic()
                            onSelect(index)
                            pickerOpen = false
                            dismissState?.invoke()
                        }
                        .padding(horizontal = 12.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    // 左边的默认预览图（512×512，圆角在这里裁）
                    Image(
                        painter = painterResource(
                            when (index) {
                                AliveStore.STYLE_LIUGUANG -> R.drawable.alive_style_liuguang
                                AliveStore.STYLE_XINGYUE -> R.drawable.alive_style_xingyue
                                AliveStore.STYLE_QINGQI -> R.drawable.alive_style_qingqi
                                AliveStore.STYLE_SHANMAI -> R.drawable.alive_style_shanmai
                                AliveStore.STYLE_YINHE -> R.drawable.alive_style_yinhe
                                else -> R.drawable.alive_style_qihang
                            },
                        ),
                        contentDescription = label,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .size(56.dp)
                            // 平滑圆角（squircle），与卡片同一套，不用 RoundedCornerShape
                            .squircleClip(12.dp),
                    )
                    Spacer(Modifier.width(14.dp))
                    Text(
                        text = label,
                        style = MiuixTheme.textStyles.main,
                        color = if (selected) primary else Color.Unspecified,
                        modifier = Modifier.weight(1f),
                    )
                    if (selected) {
                        Text(
                            text = "✓",
                            style = MiuixTheme.textStyles.main,
                            color = primary,
                        )
                    }
                }
            }
        }
    }
}

/**
 * 一个槽位：有图显示封面，没图显示「新建」卡；卡片下方 8dp 是标题。
 *
 * 与光栅的 `SlotCard` 的区别：**没有选中描边、没有删除钮、没有拖拽** ——
 * 用户 2026-11-08 明确「不用加选中与换序」。
 */
/**
 * 一个槽位：有图显示封面，没图显示「新建」卡；卡片下方 8dp 是**居中**的标题。
 *
 * 卡宽 / 卡高由调用方按光栅浮页那套算好传进来（`屏宽 × 0.45 × 0.8`、高度按屏幕比例），
 * 保证三张与光栅的槽位一模一样大。
 *
 * 与光栅 `SlotCard` 的区别：**没有选中描边、没有删除钮、没有拖拽** ——
 * 用户 2026-11-08 明确「不用加选中与换序」。
 */
@Composable
private fun AliveSlot(
    title: String,
    bitmap: android.graphics.Bitmap?,
    enabled: Boolean,
    width: Dp,
    height: Dp,
    busy: Boolean = false,
    removeKey: Any? = bitmap,
    /** 有图时右上角出现删除钮（照光栅 `PickCard` 的 `RemoveBadge`）；null = 这个槽不能删。 */
    onRemove: (() -> Unit)? = null,
    openFilled: Boolean = false,
    fadeMs: Int = COVER_FADE_MS,
    onClick: () -> Unit,
) {
    // 缩略图圆角 = 系统屏幕圆角 × 卡宽比（2026-11-27，与卡片流 / 光栅槽位同一口径）。
    // 不是固定 16dp：卡片是「缩小的一屏」，换台圆角不同的设备必须跟着走。
    val slotDensity = LocalDensity.current
    val screen = rememberScreenSizePx()
    val slotRadiusPx = rememberCardRadiusPx(
        with(slotDensity) { width.toPx() },
        screen.width.toFloat(),
    )
    val slotRadius: Dp = with(slotDensity) { slotRadiusPx.toDp() }
    // 能否显示由图片归属和弹窗决定，解码、检查草稿等短暂忙碌只禁用点击。
    var removing by remember(removeKey, onRemove != null) { mutableStateOf(false) }
    val canRemove = enabled && onRemove != null
    val removeAction by androidx.compose.runtime.rememberUpdatedState(if (enabled) onRemove else null)
    val badge by androidx.compose.animation.core.animateFloatAsState(
        targetValue = if (onRemove != null && !removing) 1f else 0f,
        animationSpec = tween(BADGE_FADE_MS),
        label = "aliveBadge",
    )
    LaunchedEffect(removing, removeKey) {
        if (!removing) return@LaunchedEffect
        kotlinx.coroutines.delay(BADGE_FADE_MS.toLong())
        val remove = removeAction
        if (remove != null) remove() else removing = false
    }
    Column(
        modifier = Modifier.width(width),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // ⚠️ **外层不裁**（照光栅 `PickCard` 的注释）：删除钮用 `offset` 探出卡角，
        //    `squircleClip` 必须留在内层，否则钮探出去的那半颗会被一起裁成半圆。
        Box(modifier = Modifier.size(width, height)) {
            Box(
                modifier = Modifier
                    .size(width, height)
                    .squircleClip(slotRadius)
                    .then(
                        if (openFilled && bitmap != null) Modifier.clickable(enabled = enabled, onClick = onClick)
                        else Modifier,
                    )
                    // 内描边：与光栅 `SlotCard` 同一条（1dp 纯黑 alpha 0.1，画在内容之上）。
                    // `squircleStroke` 必须在 `squircleClip` 之后 —— 它用 `onDrawWithContent`
                    // 先画内容再描边，所以图片铺满时也盖不掉（2026-11-09 用户要求补齐）。
                    //
                    // ⚠️ **空槽（「新建」卡）不描边**（2026-11-09 用户要求，照光栅 `NewCard`）：
                    //    加号卡本身就是一块实心底，描边只会多出一圈轮廓；
                    //    有图才需要描边把边界从那块底色上勾出来。
                    .then(
                        if (bitmap != null) {
                            Modifier.cardStroke(slotRadius)
                        } else {
                            Modifier
                        },
                    ),
                contentAlignment = Alignment.Center,
            ) {
                // 只有新建卡与有图态之间需要双向淡变。两张照片切换时保留不透明底图。
                Crossfade(
                    targetState = bitmap != null,
                    animationSpec = tween(fadeMs),
                    label = "aliveSlot",
                ) { filled ->
                    if (!filled) {
                        NewCard(
                            cardW = width,
                            cardH = height,
                            radius = slotRadius,
                            modifier = Modifier,
                            surface = rememberGlassCardSurface(),
                            stroke = newCardStrokeColor(),
                            enabled = enabled,
                            // 不可点（AOD 跟随锁屏 / 桌面跟着锁屏）时把加号淡出
                            hideAddWhenDisabled = true,
                            onClick = onClick,
                        )
                    } else {
                        OverlayPreviewLayers(bitmap, title, width, height, fadeMs)
                    }
                }
                if (busy) {
                    // 只压一层暗（不再写「生成中…」文案 —— 2026-11-09 用户要求去掉）
                    Box(
                        modifier = Modifier
                            .size(width, height)
                            .background(Color.Black.copy(alpha = 0.35f)),
                    )
                }
            }
            // 删除钮：右上角、圆心落在卡片 1/4 处（与光栅 `CARD_BADGE_CENTER_RATIO` 一致），
            // 缩放与透明度同时变化，退出完成后再移除组件。
            if (badge > 0f) {
                val d = width * DELETE_CIRCLE_RATIO
                RemoveBadge(
                    diameter = d,
                    enabled = canRemove && !removing,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .zIndex(1f)
                        .offset(
                            x = d * CARD_BADGE_CENTER_RATIO,
                            y = -d * CARD_BADGE_CENTER_RATIO,
                        )
                        .graphicsLayer {
                            val sc = BADGE_FROM_SCALE + (1f - BADGE_FROM_SCALE) * badge
                            scaleX = sc
                            scaleY = sc
                            alpha = badge
                        },
                    onClick = { removing = true },
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        Text(
            text = title,
            style = MiuixTheme.textStyles.body2,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

private class PreviewLayer(val image: android.graphics.Bitmap, initial: Float) {
    val alpha = Animatable(initial)
}

@Composable
internal fun OverlayPreviewLayers(
    bitmap: android.graphics.Bitmap?, title: String, width: Dp, height: Dp, fadeMs: Int,
) {
    // 旧图保持原样。快速换图时上一轮停在当前透明度，新一轮从眼前的画面继续覆盖。
    var layers by remember { mutableStateOf(listOfNotNull(bitmap?.let { PreviewLayer(it, 1f) })) }
    LaunchedEffect(bitmap) {
        // 切到新建卡时，外层 Crossfade 还要用最后显示的画面淡出。
        val next = bitmap ?: return@LaunchedEffect
        if (layers.size == 1 && layers.first().image === next) return@LaunchedEffect
        val top = PreviewLayer(next, 0f)
        layers = layers + top
        top.alpha.animateTo(1f, tween(fadeMs))
        // LaunchedEffect 在目标变化时取消，只有完整淡入的这一轮才释放旧图引用。
        layers = listOf(top)
    }
    Box(Modifier.size(width, height)) {
        layers.forEachIndexed { index, layer ->
            Image(
                bitmap = layer.image.asImageBitmap(),
                contentDescription = if (index == layers.lastIndex) title else null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.size(width, height).graphicsLayer { alpha = layer.alpha.value },
            )
        }
    }
}

/** 景深按钮：玻璃浮页淡底与主题色或警示色文字。 */
@Composable
private fun AliveDepthButton(
    text: String,
    tint: Color,
    enabled: Boolean,
    running: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    GlassDialogButton(
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        // 玻璃浮页：容器色换成 tonal（onBackground 6%/14%），内容色保留 tint。
        colors = ButtonDefaults.buttonColors(
            color = rememberGlassCardSurface(),
            contentColor = tint,
        ).fadeEnabled(enabled),
    ) {
        FadingActionText(if (running) stringResource(R.string.processing) else text, maxLines = 1)
    }
}

private enum class AliveIconKind { Close, Check }

/** 顶栏 ✕ / ✓（自绘，与光栅 `SheetActionIcon` 同一条，保证笔画粗细一致）。 */
@Composable
private fun AliveSheetIcon(kind: AliveIconKind, contentDescription: String) {
    val tint = MiuixTheme.colorScheme.onSurface
    Canvas(
        modifier = Modifier
            .size(24.dp)
            .semantics { this.contentDescription = contentDescription },
    ) {
        val stroke = 2.dp.toPx()
        when (kind) {
            AliveIconKind.Close -> {
                drawLine(
                    color = tint,
                    start = Offset(size.width * 0.22f, size.height * 0.22f),
                    end = Offset(size.width * 0.78f, size.height * 0.78f),
                    strokeWidth = stroke,
                    cap = StrokeCap.Round,
                )
                drawLine(
                    color = tint,
                    start = Offset(size.width * 0.78f, size.height * 0.22f),
                    end = Offset(size.width * 0.22f, size.height * 0.78f),
                    strokeWidth = stroke,
                    cap = StrokeCap.Round,
                )
            }
            AliveIconKind.Check -> {
                val path = Path().apply {
                    moveTo(size.width * 0.20f, size.height * 0.54f)
                    lineTo(size.width * 0.40f, size.height * 0.74f)
                    lineTo(size.width * 0.80f, size.height * 0.28f)
                }
                drawPath(
                    path = path,
                    color = tint,
                    style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round),
                )
            }
        }
    }
}
