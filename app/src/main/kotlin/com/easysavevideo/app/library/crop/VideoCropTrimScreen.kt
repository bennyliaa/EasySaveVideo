package com.easysavevideo.app.library.crop

import android.graphics.Bitmap
import android.net.Uri
import android.os.SystemClock
import android.view.TextureView
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.DialogProperties
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import com.easysavevideo.app.R
import com.easysavevideo.app.theme.*
import com.easysavevideo.app.ui.EsvGlyphs
import com.easysavevideo.app.ui.shell.EsvDialog
import com.easysavevideo.core.model.BlackBorderCropSaveMode
import kotlinx.coroutines.delay
import java.io.File
import kotlin.math.abs

@androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
@Composable
fun VideoCropTrimScreen(
    runtime: AndroidVideoCropTrimRuntime,
    saveMode: BlackBorderCropSaveMode,
) {
    val state = runtime.session ?: return
    val v = LocalEsvVisuals.current
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val isLandscape = configuration.screenWidthDp > configuration.screenHeightDp

    var playheadMs by remember(state.sessionToken) { mutableLongStateOf(0L) }
    var stitchedPreviewPlaying by remember(state.sessionToken) { mutableStateOf(false) }
    var playingSegmentIndex by remember(state.sessionToken) { mutableIntStateOf(0) }
    var lastDragSeekUptimeMs by remember(state.sessionToken) { mutableLongStateOf(0L) }
    var textureViewRef by remember(state.sessionToken) { mutableStateOf<TextureView?>(null) }
    var frozenFrameBitmap by remember(state.sessionToken) { mutableStateOf<Bitmap?>(null) }

    DisposableEffect(state.sessionToken) {
        onDispose {
            frozenFrameBitmap?.let { bmp -> if (!bmp.isRecycled) bmp.recycle() }
            frozenFrameBitmap = null
        }
    }

    val activePlayer = remember(state.stagedPreviewPath, state.exporting) {
        val path = state.stagedPreviewPath
        if (path == null || state.loading || state.loadFailed || state.exporting) {
            null
        } else {
            runCatching {
                ExoPlayer.Builder(context.applicationContext).build().apply {
                    repeatMode = Player.REPEAT_MODE_OFF
                    playWhenReady = false
                    setSeekParameters(SeekParameters.EXACT)
                    setMediaItem(MediaItem.fromUri(Uri.fromFile(File(path))))
                    prepare()
                }
            }.getOrNull()
        }
    }

    DisposableEffect(activePlayer) {
        val p = activePlayer
        val listener = if (p == null) null else object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED && stitchedPreviewPlaying) {
                    stitchedPreviewPlaying = false
                }
            }
        }
        if (p != null && listener != null) {
            p.addListener(listener)
        }
        onDispose {
            stitchedPreviewPlaying = false
            if (p != null) {
                listener?.let { p.removeListener(it) }
                runCatching { p.stop() }
                runCatching { p.clearVideoSurface() }
                runCatching { p.release() }
            }
        }
    }

    fun seekSingleFrame(targetMs: Long, throttledDrag: Boolean) {
        val path = state.stagedPreviewPath ?: return
        val clamped = targetMs.coerceIn(0L, state.durationMs.coerceAtLeast(1L))
        playheadMs = clamped
        val now = SystemClock.uptimeMillis()
        if (throttledDrag && now - lastDragSeekUptimeMs < 65L) {
            return
        }
        lastDragSeekUptimeMs = now
        val p = activePlayer ?: return
        if (stitchedPreviewPlaying) {
            stitchedPreviewPlaying = false
            p.pause()
            p.setMediaItem(MediaItem.fromUri(Uri.fromFile(File(path))))
            p.prepare()
        } else if (p.mediaItemCount != 1) {
            p.pause()
            p.setMediaItem(MediaItem.fromUri(Uri.fromFile(File(path))))
            p.prepare()
        }
        // Always use EXACT seek so scrubbing never snaps +/-0.5s across a scene cut to an adjacent keyframe.
        p.setSeekParameters(SeekParameters.EXACT)
        p.seekTo(clamped)
    }

    fun toggleStitchedPreview() {
        val p = activePlayer ?: return
        val path = state.stagedPreviewPath ?: return
        if (stitchedPreviewPlaying) {
            stitchedPreviewPlaying = false
            p.pause()
            val resumePos = state.segments.getOrNull(state.selectedSegmentIndex)?.startMs ?: 0L
            p.setMediaItem(MediaItem.fromUri(Uri.fromFile(File(path))))
            p.prepare()
            p.setSeekParameters(SeekParameters.EXACT)
            p.seekTo(resumePos)
            playheadMs = resumePos
        } else {
            val uri = Uri.fromFile(File(path))
            val items = state.segments.map { seg ->
                MediaItem.Builder()
                    .setUri(uri)
                    .setClippingConfiguration(
                        MediaItem.ClippingConfiguration.Builder()
                            .setStartPositionUs(seg.startMs.coerceAtLeast(0L) * 1_000L)
                            .setEndPositionUs(seg.endMs.coerceAtLeast(seg.startMs + 50L) * 1_000L)
                            .setStartsAtKeyFrame(false)
                            .build(),
                    )
                    .build()
            }
            if (items.isNotEmpty()) {
                playingSegmentIndex = 0
                stitchedPreviewPlaying = true
                p.setMediaItems(items, 0, 0L)
                p.prepare()
                p.playWhenReady = true
            }
        }
    }

    LaunchedEffect(stitchedPreviewPlaying, activePlayer, state.segments) {
        val p = activePlayer ?: return@LaunchedEffect
        while (stitchedPreviewPlaying) {
            val idx = p.currentMediaItemIndex.coerceIn(0, (state.segments.size - 1).coerceAtLeast(0))
            playingSegmentIndex = idx
            val seg = state.segments.getOrNull(idx)
            if (seg != null) {
                playheadMs = (seg.startMs + p.currentPosition.coerceAtLeast(0L)).coerceIn(seg.startMs, seg.endMs)
            }
            delay(50L)
        }
    }

    BackHandler {
        if (state.exporting) runtime.cancelExport() else runtime.closeSession()
    }

    val displayedSegmentIndex = if (stitchedPreviewPlaying) playingSegmentIndex else state.selectedSegmentIndex
    val displayedCropRect = state.segments.getOrNull(displayedSegmentIndex)?.cropRect ?: state.activeCropRect
    val displayedAspectPreset = state.segments.getOrNull(displayedSegmentIndex)?.aspectPreset ?: state.activeAspectPreset

    EsvDialog(
        onDismissRequest = {
            if (!state.exporting) runtime.closeSession()
        },
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnBackPress = true,
            dismissOnClickOutside = false,
        ),
    ) {
        EsvBackdrop(Modifier.fillMaxSize()) {
            Column(
                Modifier
                    .fillMaxSize()
                    .padding(horizontal = v.spacingSmall, vertical = v.spacingSmall),
                verticalArrangement = Arrangement.spacedBy(v.spacingSmall),
            ) {
                // 1. Top Header Bar
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(v.spacingExtraSmall),
                ) {
                    IconButton(
                        onClick = { if (state.exporting) runtime.cancelExport() else runtime.closeSession() },
                        modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                    ) {
                        Icon(
                            EsvGlyphs.chevronStart,
                            contentDescription = stringResource(R.string.lib_crop_black_cancel),
                            modifier = Modifier.size(v.iconSize),
                            tint = v.colors.text,
                        )
                    }
                    Column(Modifier.weight(1f)) {
                        EsvText(stringResource(R.string.lib_vcrop_title), style = esvSubheadingStyle(), maxLines = 1)
                        EsvText(state.displayName, style = v.captionTextStyle, color = v.colors.muted, maxLines = 1)
                    }
                    TextButton(
                        onClick = {
                            stitchedPreviewPlaying = false
                            runtime.resetAll()
                            seekSingleFrame(0L, throttledDrag = false)
                        },
                        enabled = !state.loading && !state.loadFailed && !state.exporting,
                        modifier = Modifier.heightIn(min = 44.dp),
                    ) {
                        EsvText(
                            stringResource(R.string.lib_vcrop_reset),
                            style = esvChipStyle(),
                            color = if (!state.loading && !state.loadFailed && !state.exporting) v.colors.accent else v.colors.muted,
                        )
                    }
                }

                when {
                    state.loading -> {
                        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
                                LinearProgressIndicator(
                                    modifier = Modifier.width(180.dp),
                                    color = v.colors.accent,
                                    trackColor = v.colors.border,
                                )
                                EsvText(stringResource(R.string.lib_vcrop_loading), style = v.captionTextStyle, color = v.colors.muted)
                            }
                        }
                    }
                    state.loadFailed -> {
                        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
                                EsvText(stringResource(R.string.lib_vcrop_load_failed), color = v.colors.error)
                                EsvSecondaryButton(stringResource(R.string.lib_crop_black_cancel), onClick = runtime::closeSession)
                            }
                        }
                    }
                    else -> {
                        val previewHeight = if (isLandscape) 168.dp else 236.dp
                        val pixelBox = remember(displayedCropRect, state.displayWidth, state.displayHeight) {
                            VideoCropTrimPolicy.toPixelCropBox(displayedCropRect, state.displayWidth, state.displayHeight)
                        }

                        // 2. Fixed Interactive Video Preview + 8-Handle Spatial Crop Box
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(v.cardCorner))
                                .background(v.colors.surface, RoundedCornerShape(v.cardCorner))
                                .border(v.borderWidth, esvCardBorderColor(), RoundedCornerShape(v.cardCorner))
                                .padding(v.spacingSmall),
                            verticalArrangement = Arrangement.spacedBy(v.spacingExtraSmall),
                        ) {
                            InteractiveVideoCropStage(
                                displayWidth = state.displayWidth,
                                displayHeight = state.displayHeight,
                                cropRect = displayedCropRect,
                                aspectPreset = displayedAspectPreset,
                                posterBitmap = frozenFrameBitmap ?: state.initialPoster,
                                player = activePlayer,
                                enabled = !state.exporting && !stitchedPreviewPlaying,
                                onTextureViewReady = { tv -> textureViewRef = tv },
                                onDragCrop = { next, edgeOnly ->
                                    runtime.updateCropFromDrag(next, switchToFree = edgeOnly)
                                },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(previewHeight),
                            )

                            Row(
                                Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Row(
                                    Modifier
                                        .heightIn(min = 36.dp)
                                        .clip(RoundedCornerShape(v.corner))
                                        .background(
                                            if (stitchedPreviewPlaying) v.colors.accent else v.colors.elevated,
                                            RoundedCornerShape(v.corner),
                                        )
                                        .border(
                                            v.borderWidth,
                                            if (stitchedPreviewPlaying) v.colors.accent else esvCardBorderColor(),
                                            RoundedCornerShape(v.corner),
                                        )
                                        .clickable(enabled = !state.exporting && activePlayer != null, role = Role.Button) {
                                            toggleStitchedPreview()
                                        }
                                        .padding(horizontal = v.spacingSmall, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Icon(
                                        if (stitchedPreviewPlaying) EsvGlyphs.pause else EsvGlyphs.play,
                                        contentDescription = null,
                                        modifier = Modifier.size(15.dp),
                                        tint = if (stitchedPreviewPlaying) v.colors.onAccent else v.colors.accent,
                                    )
                                    EsvText(
                                        stringResource(
                                            if (stitchedPreviewPlaying) R.string.lib_vcrop_preview_pause else R.string.lib_vcrop_preview_play,
                                        ),
                                        style = esvChipStyle(),
                                        color = if (stitchedPreviewPlaying) v.colors.onAccent else v.colors.text,
                                    )
                                }

                                EsvText(
                                    stringResource(
                                        R.string.lib_vcrop_playhead_label,
                                        VideoCropTrimPolicy.formatMillisTenths(playheadMs),
                                        VideoCropTrimPolicy.formatMillisTenths(state.durationMs),
                                    ),
                                    style = v.captionTextStyle,
                                    color = v.colors.muted,
                                )
                            }
                        }

                        // 3. Scrollable Controls Area (Aspect Presets, Multi-Segment Trim/Stitch, Auto Black-Border Removal)
                        Column(
                            Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(v.spacingSmall),
                        ) {
                            // Section A: Spatial Crop Presets (per-segment independent + optional sync-to-all)
                            Column(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(v.cardCorner))
                                    .background(v.colors.surface, RoundedCornerShape(v.cardCorner))
                                    .border(v.borderWidth, esvCardBorderColor(), RoundedCornerShape(v.cardCorner))
                                    .padding(v.spacingSmall),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Row(
                                    Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    EsvText(stringResource(R.string.lib_vcrop_frame_section), style = v.sectionTextStyle)
                                    EsvText(
                                        stringResource(R.string.lib_vcrop_output_resolution, pixelBox.cropWidth, pixelBox.cropHeight),
                                        style = v.captionTextStyle,
                                        color = v.colors.accent,
                                    )
                                }
                                Row(
                                    Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    EsvText(
                                        stringResource(R.string.lib_vcrop_frame_hint),
                                        style = v.captionTextStyle,
                                        color = v.colors.muted,
                                        modifier = Modifier.weight(1f),
                                    )
                                    if (state.segments.size > 1) {
                                        Spacer(Modifier.width(6.dp))
                                        SmallOutlineActionPill(
                                            label = stringResource(R.string.lib_vcrop_sync_all_segments),
                                            enabled = !state.exporting,
                                            accent = true,
                                            onClick = runtime::syncCropToAllSegments,
                                        )
                                    }
                                }
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    val presets = listOf(
                                        CropAspectPreset.FULL to R.string.lib_vcrop_preset_full,
                                        CropAspectPreset.FREE to R.string.lib_vcrop_preset_free,
                                        CropAspectPreset.RATIO_16_9 to R.string.lib_vcrop_preset_16_9,
                                        CropAspectPreset.RATIO_9_16 to R.string.lib_vcrop_preset_9_16,
                                        CropAspectPreset.RATIO_4_3 to R.string.lib_vcrop_preset_4_3,
                                        CropAspectPreset.RATIO_1_1 to R.string.lib_vcrop_preset_1_1,
                                    )
                                    presets.forEach { (preset, labelRes) ->
                                        val selected = displayedAspectPreset == preset
                                        CropChipButton(
                                            label = stringResource(labelRes),
                                            selected = selected,
                                            enabled = !state.exporting,
                                            onClick = { runtime.selectAspectPreset(preset) },
                                        )
                                    }
                                }
                            }

                            // Section B: Multi-Segment Trim & Concatenate
                            val activeSeg = state.segments.getOrNull(state.selectedSegmentIndex)
                            val totalKeptMs = state.segments.sumOf { it.durationMs }
                            Column(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(v.cardCorner))
                                    .background(v.colors.surface, RoundedCornerShape(v.cardCorner))
                                    .border(v.borderWidth, esvCardBorderColor(), RoundedCornerShape(v.cardCorner))
                                    .padding(v.spacingSmall),
                                verticalArrangement = Arrangement.spacedBy(v.spacingSmall),
                            ) {
                                Row(
                                    Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    EsvText(stringResource(R.string.lib_vcrop_segments_section), style = v.sectionTextStyle)
                                    EsvText(
                                        stringResource(
                                            R.string.lib_vcrop_segments_summary,
                                            state.segments.size,
                                            VideoCropTrimPolicy.formatMillisTenths(totalKeptMs),
                                        ),
                                        style = v.captionTextStyle,
                                        color = v.colors.accent,
                                    )
                                }

                                // Segment chips
                                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    itemsIndexed(state.segments, key = { _, seg -> seg.id }) { idx, seg ->
                                        val selected = idx == displayedSegmentIndex
                                        CropChipButton(
                                            label = stringResource(
                                                R.string.lib_vcrop_segment_chip,
                                                idx + 1,
                                                VideoCropTrimPolicy.formatMillisTenths(seg.startMs),
                                                VideoCropTrimPolicy.formatMillisTenths(seg.endMs),
                                            ),
                                            selected = selected,
                                            enabled = !state.exporting,
                                            onClick = {
                                                runtime.selectSegment(idx)
                                                seekSingleFrame(seg.startMs, throttledDrag = false)
                                            },
                                        )
                                    }
                                }

                                // Add / Split / Reorder / Remove segment actions
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    val minDur = VideoCropTrimPolicy.minSegmentDurationFor(state.durationMs)
                                    val canSplit = activeSeg != null &&
                                        activeSeg.durationMs >= minDur * 2L &&
                                        state.segments.size < VideoCropTrimPolicy.MAX_SEGMENTS
                                    CropActionChip(
                                        icon = EsvGlyphs.plus,
                                        label = stringResource(R.string.lib_vcrop_add_segment),
                                        enabled = !state.exporting && state.segments.size < VideoCropTrimPolicy.MAX_SEGMENTS,
                                        onClick = {
                                            runtime.addNewSegment()
                                            val newest = runtime.session?.segments?.lastOrNull()
                                            if (newest != null) seekSingleFrame(newest.startMs, throttledDrag = false)
                                        },
                                    )
                                    CropActionChip(
                                        icon = EsvGlyphs.scissors,
                                        label = stringResource(R.string.lib_vcrop_split_segment),
                                        enabled = !state.exporting && canSplit,
                                        onClick = {
                                            runtime.splitActiveSegment(playheadMs)
                                            val curSeg = runtime.session?.let { s -> s.segments.getOrNull(s.selectedSegmentIndex) }
                                            if (curSeg != null) seekSingleFrame(curSeg.startMs, throttledDrag = false)
                                        },
                                    )
                                    if (state.segments.size > 1) {
                                        CropActionChip(
                                            icon = EsvGlyphs.chevronStart,
                                            label = stringResource(R.string.lib_vcrop_move_earlier),
                                            enabled = !state.exporting && state.selectedSegmentIndex > 0,
                                            onClick = { runtime.moveActiveSegment(-1) },
                                        )
                                        CropActionChip(
                                            icon = EsvGlyphs.chevron,
                                            label = stringResource(R.string.lib_vcrop_move_later),
                                            enabled = !state.exporting && state.selectedSegmentIndex < state.segments.lastIndex,
                                            onClick = { runtime.moveActiveSegment(1) },
                                        )
                                        CropActionChip(
                                            icon = EsvGlyphs.trash,
                                            label = stringResource(R.string.lib_vcrop_delete_segment),
                                            enabled = !state.exporting,
                                            destructive = true,
                                            onClick = {
                                                runtime.deleteActiveSegment()
                                                val curSeg = runtime.session?.let { s -> s.segments.getOrNull(s.selectedSegmentIndex) }
                                                if (curSeg != null) seekSingleFrame(curSeg.startMs, throttledDrag = false)
                                            },
                                        )
                                    }
                                }

                                // Interactive Dual-Handle Timeline Range Slider
                                if (activeSeg != null) {
                                    SegmentRangeTimelineBar(
                                        segments = state.segments,
                                        selectedIndex = state.selectedSegmentIndex,
                                        totalDurationMs = state.durationMs,
                                        playheadMs = playheadMs,
                                        enabled = !state.exporting,
                                        onScrubPlayhead = { ms, dragging -> seekSingleFrame(ms, throttledDrag = dragging) },
                                        onUpdateBounds = { newStart, newEnd, changedStart, dragging ->
                                            runtime.updateActiveSegmentBounds(newStart, newEnd)
                                            val updated = runtime.session?.let { s -> s.segments.getOrNull(s.selectedSegmentIndex) }
                                            if (updated != null) {
                                                seekSingleFrame(if (changedStart) updated.startMs else updated.endMs, throttledDrag = dragging)
                                            }
                                        },
                                    )

                                    // Start fine-tune row
                                    SegmentEndpointControlRow(
                                        label = stringResource(
                                            R.string.lib_vcrop_start_label,
                                            VideoCropTrimPolicy.formatMillisTenths(activeSeg.startMs),
                                        ),
                                        enabled = !state.exporting,
                                        onMinus = {
                                            val target = (activeSeg.startMs - 500L).coerceAtLeast(0L)
                                            runtime.updateActiveSegmentBounds(target, activeSeg.endMs)
                                            runtime.session?.segments?.getOrNull(state.selectedSegmentIndex)?.let {
                                                seekSingleFrame(it.startMs, throttledDrag = false)
                                            }
                                        },
                                        onPlus = {
                                            val target = activeSeg.startMs + 500L
                                            runtime.updateActiveSegmentBounds(target, activeSeg.endMs)
                                            runtime.session?.segments?.getOrNull(state.selectedSegmentIndex)?.let {
                                                seekSingleFrame(it.startMs, throttledDrag = false)
                                            }
                                        },
                                        onUsePlayhead = {
                                            runtime.updateActiveSegmentBounds(playheadMs, activeSeg.endMs)
                                            runtime.session?.segments?.getOrNull(state.selectedSegmentIndex)?.let {
                                                seekSingleFrame(it.startMs, throttledDrag = false)
                                            }
                                        },
                                    )

                                    // End fine-tune row
                                    SegmentEndpointControlRow(
                                        label = stringResource(
                                            R.string.lib_vcrop_end_label,
                                            VideoCropTrimPolicy.formatMillisTenths(activeSeg.endMs),
                                        ),
                                        enabled = !state.exporting,
                                        onMinus = {
                                            val target = (activeSeg.endMs - 500L).coerceAtLeast(0L)
                                            runtime.updateActiveSegmentBounds(activeSeg.startMs, target)
                                            runtime.session?.segments?.getOrNull(state.selectedSegmentIndex)?.let {
                                                seekSingleFrame(it.endMs, throttledDrag = false)
                                            }
                                        },
                                        onPlus = {
                                            val target = activeSeg.endMs + 500L
                                            runtime.updateActiveSegmentBounds(activeSeg.startMs, target)
                                            runtime.session?.segments?.getOrNull(state.selectedSegmentIndex)?.let {
                                                seekSingleFrame(it.endMs, throttledDrag = false)
                                            }
                                        },
                                        onUsePlayhead = {
                                            runtime.updateActiveSegmentBounds(activeSeg.startMs, playheadMs)
                                            runtime.session?.segments?.getOrNull(state.selectedSegmentIndex)?.let {
                                                seekSingleFrame(it.endMs, throttledDrag = false)
                                            }
                                        },
                                    )
                                }
                            }

                            // Section C: Auto Black-Border Removal Toggle (Default = Checked) + Backup Naming Note
                            Column(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(v.cardCorner))
                                    .background(v.colors.surface, RoundedCornerShape(v.cardCorner))
                                    .border(v.borderWidth, esvCardBorderColor(), RoundedCornerShape(v.cardCorner))
                                    .toggleable(
                                        value = state.autoRemoveBlackBorders,
                                        enabled = !state.exporting,
                                        role = Role.Checkbox,
                                        onValueChange = { runtime.setAutoRemoveBlackBorders(it) },
                                    )
                                    .padding(v.spacingSmall),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Row(
                                    Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(v.spacingSmall),
                                ) {
                                    Checkbox(
                                        checked = state.autoRemoveBlackBorders,
                                        onCheckedChange = null,
                                        enabled = !state.exporting,
                                        colors = CheckboxDefaults.colors(
                                            checkedColor = v.colors.accent,
                                            uncheckedColor = v.colors.border,
                                            checkmarkColor = v.colors.onAccent,
                                        ),
                                    )
                                    Column(Modifier.weight(1f)) {
                                        EsvText(
                                            stringResource(R.string.lib_vcrop_auto_deborder_title),
                                            style = v.bodyTextStyle.copy(fontWeight = FontWeight.Medium),
                                        )
                                        EsvText(
                                            stringResource(R.string.lib_vcrop_auto_deborder_desc),
                                            style = v.captionTextStyle,
                                            color = v.colors.muted,
                                        )
                                    }
                                }
                                EsvText(
                                    stringResource(
                                        if (saveMode == BlackBorderCropSaveMode.KEEP_BACKUP) {
                                            R.string.lib_vcrop_backup_hint_keep
                                        } else {
                                            R.string.lib_vcrop_backup_hint_overwrite
                                        },
                                    ),
                                    style = v.captionTextStyle,
                                    color = v.colors.muted,
                                )
                            }
                        }

                        // 4. Bottom Error Notice & Submit / Progress Bar
                        state.errorNotice?.let { err ->
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(v.corner))
                                    .background(v.colors.error.copy(alpha = 0.10f), RoundedCornerShape(v.corner))
                                    .border(v.borderWidth, v.colors.error.copy(alpha = 0.35f), RoundedCornerShape(v.corner))
                                    .padding(horizontal = v.spacingSmall, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(v.spacingSmall),
                            ) {
                                EsvText(err, style = v.captionTextStyle, color = v.colors.error, modifier = Modifier.weight(1f))
                                IconButton(onClick = runtime::dismissErrorNotice, modifier = Modifier.size(28.dp)) {
                                    Icon(EsvGlyphs.close, contentDescription = null, modifier = Modifier.size(16.dp), tint = v.colors.error)
                                }
                            }
                        }

                        if (state.exporting) {
                            Column(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(v.cardCorner))
                                    .background(v.colors.elevated, RoundedCornerShape(v.cardCorner))
                                    .border(v.borderWidth, esvCardBorderColor(), RoundedCornerShape(v.cardCorner))
                                    .padding(v.spacingSmall),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                val pct = state.exportProgressPercent
                                EsvText(
                                    if (pct in 0..100) {
                                        stringResource(R.string.lib_vcrop_exporting, pct)
                                    } else {
                                        stringResource(R.string.lib_vcrop_exporting_indeterminate)
                                    },
                                    style = v.captionTextStyle,
                                )
                                if (pct in 0..100) {
                                    LinearProgressIndicator(
                                        progress = { (pct / 100f).coerceIn(0f, 1f) },
                                        modifier = Modifier.fillMaxWidth(),
                                        color = v.colors.accent,
                                        trackColor = v.colors.border,
                                    )
                                } else {
                                    LinearProgressIndicator(
                                        modifier = Modifier.fillMaxWidth(),
                                        color = v.colors.accent,
                                        trackColor = v.colors.border,
                                    )
                                }
                                EsvSecondaryButton(
                                    stringResource(R.string.lib_crop_black_cancel),
                                    onClick = runtime::cancelExport,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        } else {
                            EsvButton(
                                stringResource(R.string.lib_vcrop_submit),
                                onClick = {
                                    stitchedPreviewPlaying = false
                                    runCatching { textureViewRef?.bitmap }
                                        .getOrNull()
                                        ?.let { snapped ->
                                            frozenFrameBitmap?.let { old -> if (!old.isRecycled) old.recycle() }
                                            frozenFrameBitmap = snapped
                                        }
                                    runtime.submit(saveMode = saveMode, resourcesContext = context)
                                },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun InteractiveVideoCropStage(
    displayWidth: Int,
    displayHeight: Int,
    cropRect: CropNormalizedRect,
    aspectPreset: CropAspectPreset,
    posterBitmap: Bitmap?,
    player: ExoPlayer?,
    enabled: Boolean,
    onTextureViewReady: (TextureView) -> Unit,
    onDragCrop: (CropNormalizedRect, Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val v = LocalEsvVisuals.current
    val density = LocalDensity.current
    val currentRect by rememberUpdatedState(cropRect)
    val currentPreset by rememberUpdatedState(aspectPreset)
    val currentOnDrag by rememberUpdatedState(onDragCrop)

    BoxWithConstraints(
        modifier = modifier
            .clip(RoundedCornerShape(v.corner))
            .background(v.colors.bg, RoundedCornerShape(v.corner)),
        contentAlignment = Alignment.TopStart,
    ) {
        val maxW = constraints.maxWidth.toFloat().coerceAtLeast(1f)
        val maxH = constraints.maxHeight.toFloat().coerceAtLeast(1f)
        val viewport = VideoCropTrimPolicy.fitVideoViewport(maxW, maxH, displayWidth, displayHeight)
        val vpLeftDp = with(density) { viewport.left.toDp() }
        val vpTopDp = with(density) { viewport.top.toDp() }
        val vpWidthDp = with(density) { viewport.width.toDp() }
        val vpHeightDp = with(density) { viewport.height.toDp() }

        posterBitmap?.let { bmp ->
            if (!bmp.isRecycled) {
                Image(
                    bitmap = bmp.asImageBitmap(),
                    contentDescription = null,
                    contentScale = ContentScale.FillBounds,
                    modifier = Modifier
                        .offset(x = vpLeftDp, y = vpTopDp)
                        .size(width = vpWidthDp, height = vpHeightDp),
                )
            }
        }

        if (player != null) {
            AndroidView(
                factory = { ctx ->
                    TextureView(ctx).apply {
                        isOpaque = false
                        player.setVideoTextureView(this)
                        onTextureViewReady(this)
                    }
                },
                update = { view ->
                    player.setVideoTextureView(view)
                    onTextureViewReady(view)
                },
                modifier = Modifier
                    .offset(x = vpLeftDp, y = vpTopDp)
                    .size(width = vpWidthDp, height = vpHeightDp),
            )
        }

        val maskColor = v.colors.bg.copy(alpha = 0.68f)
        val accentColor = v.colors.accent
        val handleCenterColor = v.colors.onAccent
        val gridColor = v.colors.onAccent.copy(alpha = 0.32f)
        val frameOutlineColor = v.colors.border.copy(alpha = 0.45f)

        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(displayWidth, displayHeight, enabled) {
                    if (!enabled) return@pointerInput
                    var activeHandle: CropDragHandle? = null
                    var workingRect = currentRect
                    detectDragGestures(
                        onDragStart = { pt ->
                            val vp = VideoCropTrimPolicy.fitVideoViewport(
                                size.width.toFloat(),
                                size.height.toFloat(),
                                displayWidth,
                                displayHeight,
                            )
                            val xNorm = ((pt.x - vp.left) / vp.width).toDouble()
                            val yNorm = ((pt.y - vp.top) / vp.height).toDouble()
                            val tolX = (28.dp.toPx() / vp.width).toDouble()
                            val tolY = (28.dp.toPx() / vp.height).toDouble()
                            workingRect = currentRect
                            activeHandle = VideoCropTrimPolicy.hitTestCropHandle(workingRect, xNorm, yNorm, tolX, tolY)
                        },
                        onDragEnd = { activeHandle = null },
                        onDragCancel = { activeHandle = null },
                        onDrag = { change, dragAmount ->
                            val handle = activeHandle ?: return@detectDragGestures
                            change.consume()
                            val vp = VideoCropTrimPolicy.fitVideoViewport(
                                size.width.toFloat(),
                                size.height.toFloat(),
                                displayWidth,
                                displayHeight,
                            )
                            val lockedRatio = if (handle.isEdgeOnly) null else currentPreset.aspectRatio
                            workingRect = VideoCropTrimPolicy.dragCropRect(
                                rect = workingRect,
                                handle = handle,
                                dxNorm = (dragAmount.x / vp.width).toDouble(),
                                dyNorm = (dragAmount.y / vp.height).toDouble(),
                                displayWidth = displayWidth,
                                displayHeight = displayHeight,
                                lockedAspectRatio = lockedRatio,
                            )
                            currentOnDrag(workingRect, handle.isEdgeOnly)
                        },
                    )
                },
        ) {
            val vp = VideoCropTrimPolicy.fitVideoViewport(
                size.width,
                size.height,
                displayWidth,
                displayHeight,
            )
            val rect = cropRect
            val cLeft = vp.left + (rect.left.toFloat() * vp.width)
            val cTop = vp.top + (rect.top.toFloat() * vp.height)
            val cRight = vp.left + (rect.right.toFloat() * vp.width)
            val cBottom = vp.top + (rect.bottom.toFloat() * vp.height)
            val vpRight = vp.left + vp.width
            val vpBottom = vp.top + vp.height

            // Dimmed outer regions around the selected crop area
            if (cTop > vp.top) {
                drawRect(maskColor, Offset(vp.left, vp.top), Size(vp.width, cTop - vp.top))
            }
            if (vpBottom > cBottom) {
                drawRect(maskColor, Offset(vp.left, cBottom), Size(vp.width, vpBottom - cBottom))
            }
            if (cLeft > vp.left && cBottom > cTop) {
                drawRect(maskColor, Offset(vp.left, cTop), Size(cLeft - vp.left, cBottom - cTop))
            }
            if (vpRight > cRight && cBottom > cTop) {
                drawRect(maskColor, Offset(cRight, cTop), Size(vpRight - cRight, cBottom - cTop))
            }

            // Full source frame subtle outline
            drawRect(
                color = frameOutlineColor,
                topLeft = Offset(vp.left, vp.top),
                size = Size(vp.width, vp.height),
                style = Stroke(width = 1.dp.toPx()),
            )

            // Rule-of-thirds grid inside selected crop box
            val cW = (cRight - cLeft).coerceAtLeast(1f)
            val cH = (cBottom - cTop).coerceAtLeast(1f)
            val gridStroke = 1.dp.toPx()
            for (step in 1..2) {
                val gx = cLeft + cW * (step / 3f)
                val gy = cTop + cH * (step / 3f)
                drawLine(gridColor, Offset(gx, cTop), Offset(gx, cBottom), strokeWidth = gridStroke)
                drawLine(gridColor, Offset(cLeft, gy), Offset(cRight, gy), strokeWidth = gridStroke)
            }

            // Selected crop rectangle border
            drawRect(
                color = accentColor,
                topLeft = Offset(cLeft, cTop),
                size = Size(cW, cH),
                style = Stroke(width = 2.dp.toPx()),
            )

            // 8 interactive handle nodes (4 corners + 4 edge midpoints)
            val midX = (cLeft + cRight) * 0.5f
            val midY = (cTop + cBottom) * 0.5f
            val handles = listOf(
                Offset(cLeft, cTop),
                Offset(midX, cTop),
                Offset(cRight, cTop),
                Offset(cLeft, midY),
                Offset(cRight, midY),
                Offset(cLeft, cBottom),
                Offset(midX, cBottom),
                Offset(cRight, cBottom),
            )
            val outerR = 6.dp.toPx()
            val innerR = 2.5.dp.toPx()
            handles.forEach { pt ->
                drawCircle(accentColor, radius = outerR, center = pt)
                drawCircle(handleCenterColor, radius = innerR, center = pt)
            }
        }
    }
}

@Composable
private fun SegmentRangeTimelineBar(
    segments: List<TrimSegmentSpec>,
    selectedIndex: Int,
    totalDurationMs: Long,
    playheadMs: Long,
    enabled: Boolean,
    onScrubPlayhead: (Long, Boolean) -> Unit,
    onUpdateBounds: (Long, Long, Boolean, Boolean) -> Unit,
) {
    val v = LocalEsvVisuals.current
    val safeTotal = totalDurationMs.coerceAtLeast(1L)
    val activeSeg = segments.getOrNull(selectedIndex) ?: return

    val currentActive by rememberUpdatedState(activeSeg)
    val currentPlayhead by rememberUpdatedState(playheadMs)
    val currentOnScrub by rememberUpdatedState(onScrubPlayhead)
    val currentOnUpdate by rememberUpdatedState(onUpdateBounds)

    val trackBg = v.colors.elevated
    val trackBorder = v.colors.border
    val otherSegFill = v.colors.accent.copy(alpha = 0.22f)
    val activeSegFill = v.colors.accent.copy(alpha = 0.48f)
    val handleColor = v.colors.accent
    val handleGripColor = v.colors.onAccent
    val playheadColor = v.colors.text

    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .height(44.dp)
            .pointerInput(safeTotal, enabled) {
                if (!enabled) return@pointerInput
                detectTapGestures { tap ->
                    val pad = 12.dp.toPx()
                    val usableW = (size.width - pad * 2f).coerceAtLeast(1f)
                    val frac = ((tap.x - pad) / usableW).coerceIn(0f, 1f)
                    val targetMs = (frac * safeTotal).toLong().coerceIn(0L, safeTotal)
                    currentOnScrub(targetMs, false)
                }
            }
            .pointerInput(safeTotal, enabled) {
                if (!enabled) return@pointerInput
                // 0 = playhead, 1 = start handle, 2 = end handle
                var dragMode = 0
                var workingStart = 0L
                var workingEnd = 0L
                var workingPlayhead = 0L
                detectDragGestures(
                    onDragStart = { pt ->
                        val pad = 12.dp.toPx()
                        val usableW = (size.width - pad * 2f).coerceAtLeast(1f)
                        val startX = pad + (currentActive.startMs.toFloat() / safeTotal.toFloat()) * usableW
                        val endX = pad + (currentActive.endMs.toFloat() / safeTotal.toFloat()) * usableW
                        val distStart = abs(pt.x - startX)
                        val distEnd = abs(pt.x - endX)
                        val hitRadius = 26.dp.toPx()
                        workingStart = currentActive.startMs
                        workingEnd = currentActive.endMs
                        workingPlayhead = currentPlayhead
                        dragMode = when {
                            distStart <= hitRadius && distStart <= distEnd -> 1
                            distEnd <= hitRadius -> 2
                            else -> {
                                val frac = ((pt.x - pad) / usableW).coerceIn(0f, 1f)
                                workingPlayhead = (frac * safeTotal).toLong().coerceIn(0L, safeTotal)
                                currentOnScrub(workingPlayhead, true)
                                0
                            }
                        }
                    },
                    onDragEnd = {
                        when (dragMode) {
                            1 -> currentOnUpdate(workingStart, workingEnd, true, false)
                            2 -> currentOnUpdate(workingStart, workingEnd, false, false)
                            else -> currentOnScrub(workingPlayhead, false)
                        }
                        dragMode = 0
                    },
                    onDragCancel = { dragMode = 0 },
                    onDrag = { change, dragAmount ->
                        change.consume()
                        val pad = 12.dp.toPx()
                        val usableW = (size.width - pad * 2f).coerceAtLeast(1f)
                        val deltaMs = ((dragAmount.x / usableW) * safeTotal.toFloat()).toLong()
                        val minDur = VideoCropTrimPolicy.minSegmentDurationFor(safeTotal)
                        when (dragMode) {
                            1 -> {
                                workingStart = (workingStart + deltaMs).coerceIn(0L, (workingEnd - minDur).coerceAtLeast(0L))
                                currentOnUpdate(workingStart, workingEnd, true, true)
                            }
                            2 -> {
                                workingEnd = (workingEnd + deltaMs).coerceIn((workingStart + minDur).coerceAtMost(safeTotal), safeTotal)
                                currentOnUpdate(workingStart, workingEnd, false, true)
                            }
                            else -> {
                                workingPlayhead = (workingPlayhead + deltaMs).coerceIn(0L, safeTotal)
                                currentOnScrub(workingPlayhead, true)
                            }
                        }
                    },
                )
            },
    ) {
        val pad = 12.dp.toPx()
        val usableW = (size.width - pad * 2f).coerceAtLeast(1f)
        val trackTop = 8.dp.toPx()
        val trackH = (size.height - 16.dp.toPx()).coerceAtLeast(8f)

        drawRoundRect(
            color = trackBg,
            topLeft = Offset(pad, trackTop),
            size = Size(usableW, trackH),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(6.dp.toPx()),
        )
        drawRoundRect(
            color = trackBorder,
            topLeft = Offset(pad, trackTop),
            size = Size(usableW, trackH),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(6.dp.toPx()),
            style = Stroke(width = 1.dp.toPx()),
        )

        segments.forEachIndexed { idx, seg ->
            if (idx != selectedIndex) {
                val sx = pad + (seg.startMs.toFloat() / safeTotal.toFloat()) * usableW
                val ex = pad + (seg.endMs.toFloat() / safeTotal.toFloat()) * usableW
                drawRect(otherSegFill, Offset(sx, trackTop), Size((ex - sx).coerceAtLeast(2f), trackH))
            }
        }

        val activeStartX = pad + (activeSeg.startMs.toFloat() / safeTotal.toFloat()) * usableW
        val activeEndX = pad + (activeSeg.endMs.toFloat() / safeTotal.toFloat()) * usableW
        drawRect(
            color = activeSegFill,
            topLeft = Offset(activeStartX, trackTop),
            size = Size((activeEndX - activeStartX).coerceAtLeast(2f), trackH),
        )
        drawRect(
            color = handleColor,
            topLeft = Offset(activeStartX, trackTop),
            size = Size((activeEndX - activeStartX).coerceAtLeast(2f), trackH),
            style = Stroke(width = 2.dp.toPx()),
        )

        val handleW = 10.dp.toPx()
        val handleH = (trackH + 8.dp.toPx()).coerceAtMost(size.height)
        val handleTop = (size.height - handleH) * 0.5f
        for (hx in listOf(activeStartX, activeEndX)) {
            drawRoundRect(
                color = handleColor,
                topLeft = Offset(hx - handleW * 0.5f, handleTop),
                size = Size(handleW, handleH),
                cornerRadius = androidx.compose.ui.geometry.CornerRadius(4.dp.toPx()),
            )
            drawLine(
                color = handleGripColor,
                start = Offset(hx, handleTop + 6.dp.toPx()),
                end = Offset(hx, handleTop + handleH - 6.dp.toPx()),
                strokeWidth = 1.5.dp.toPx(),
            )
        }

        val playX = pad + (playheadMs.coerceIn(0L, safeTotal).toFloat() / safeTotal.toFloat()) * usableW
        drawLine(
            color = playheadColor,
            start = Offset(playX, 2.dp.toPx()),
            end = Offset(playX, size.height - 2.dp.toPx()),
            strokeWidth = 2.dp.toPx(),
        )
        drawCircle(
            color = playheadColor,
            radius = 4.dp.toPx(),
            center = Offset(playX, 4.dp.toPx()),
        )
    }
}

@Composable
private fun SegmentEndpointControlRow(
    label: String,
    enabled: Boolean,
    onMinus: () -> Unit,
    onPlus: () -> Unit,
    onUsePlayhead: () -> Unit,
) {
    val v = LocalEsvVisuals.current
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        EsvText(label, style = v.captionTextStyle, modifier = Modifier.weight(1f), maxLines = 1)
        SmallOutlineActionPill(stringResource(R.string.lib_vcrop_step_minus), enabled = enabled, onClick = onMinus)
        SmallOutlineActionPill(stringResource(R.string.lib_vcrop_step_plus), enabled = enabled, onClick = onPlus)
        SmallOutlineActionPill(stringResource(R.string.lib_vcrop_set_from_playhead), enabled = enabled, accent = true, onClick = onUsePlayhead)
    }
}

@Composable
private fun SmallOutlineActionPill(
    label: String,
    enabled: Boolean,
    accent: Boolean = false,
    onClick: () -> Unit,
) {
    val v = LocalEsvVisuals.current
    val fg = when {
        !enabled -> v.colors.muted
        accent -> v.colors.accent
        else -> v.colors.text
    }
    Box(
        Modifier
            .heightIn(min = 32.dp)
            .clip(RoundedCornerShape(v.corner))
            .background(v.colors.elevated, RoundedCornerShape(v.corner))
            .border(v.borderWidth, if (accent && enabled) v.colors.accent.copy(alpha = 0.55f) else esvCardBorderColor(), RoundedCornerShape(v.corner))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 4.dp),
        contentAlignment = Alignment.Center,
    ) {
        EsvText(label, style = v.captionTextStyle, color = fg, maxLines = 1)
    }
}

@Composable
private fun CropChipButton(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val v = LocalEsvVisuals.current
    val bg = if (selected) v.colors.accent else v.colors.elevated
    val fg = when {
        !enabled -> v.colors.muted
        selected -> v.colors.onAccent
        else -> v.colors.text
    }
    Box(
        Modifier
            .heightIn(min = 36.dp)
            .clip(CircleShape)
            .background(bg, CircleShape)
            .border(v.borderWidth, if (selected) v.colors.accent else esvCardBorderColor(), CircleShape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        EsvText(label, style = esvChipStyle(), color = fg, maxLines = 1)
    }
}

@Composable
private fun CropActionChip(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    enabled: Boolean,
    destructive: Boolean = false,
    onClick: () -> Unit,
) {
    val v = LocalEsvVisuals.current
    val tint = when {
        !enabled -> v.colors.muted
        destructive -> v.colors.error
        else -> v.colors.text
    }
    Row(
        Modifier
            .heightIn(min = 36.dp)
            .clip(RoundedCornerShape(v.corner))
            .background(
                if (destructive && enabled) v.colors.error.copy(alpha = 0.08f) else v.colors.elevated,
                RoundedCornerShape(v.corner),
            )
            .border(
                v.borderWidth,
                if (destructive && enabled) v.colors.error.copy(alpha = 0.35f) else esvCardBorderColor(),
                RoundedCornerShape(v.corner),
            )
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(15.dp), tint = tint)
        EsvText(label, style = v.captionTextStyle, color = tint, maxLines = 1)
    }
}
