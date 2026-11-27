package com.easysavevideo.app.save

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import android.graphics.SurfaceTexture
import android.media.AudioManager
import android.os.Build
import android.view.OrientationEventListener
import android.view.Surface
import android.view.TextureView
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.easysavevideo.app.R
import com.easysavevideo.app.library.thumbnail.OrdinaryMediaNativeResources
import com.easysavevideo.app.theme.EsvButton
import com.easysavevideo.app.theme.EsvComposeVisuals
import com.easysavevideo.app.theme.EsvSecondaryButton
import com.easysavevideo.app.theme.EsvText
import com.easysavevideo.app.theme.LocalEsvVisuals
import com.easysavevideo.app.theme.esvChipStyle
import com.easysavevideo.app.theme.esvCompactBodyStyle
import com.easysavevideo.app.theme.esvSubheadingStyle
import com.easysavevideo.app.ui.EsvGlyphs
import com.easysavevideo.app.ui.FullscreenVerticalZone
import com.easysavevideo.app.ui.VideoZoomTransform
import com.easysavevideo.app.ui.VideoZoomTransformState
import com.easysavevideo.app.ui.shell.EsvWindowLocale
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.FileInputStream
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

private const val HUD_AUTO_HIDE_MS = 3_500L
private const val TRANSIENT_HUD_MS = 1_100L
private const val LONG_PRESS_BOOST_DELAY_MS = 380L
private const val BOOST_SPEED = 2.0f

private data class CinemaPlayerPalette(
    val stageBg: Color,
    val onStage: Color,
    val onStageMuted: Color,
    val scrimAnchor: Color,
    val glassBg: Color,
    val glassBorder: Color,
    val hudPillBg: Color,
    val trackBg: Color,
    val accent: Color,
    val onAccent: Color,
    val sheetBg: Color,
    val sheetElevated: Color,
    val sheetText: Color,
    val sheetMuted: Color,
    val sheetBorder: Color,
    val sheetAccent: Color,
    val sheetOnAccent: Color,
    val error: Color,
    val transparent: Color,
)

@Composable
private fun rememberCinemaPalette(v: EsvComposeVisuals): CinemaPlayerPalette {
    val isDark = v.colors.bg.luminance() < 0.5f
    return if (isDark) {
        CinemaPlayerPalette(
            stageBg = lerp(v.colors.bg, v.colors.onAccent, 0.35f),
            onStage = v.colors.text,
            onStageMuted = v.colors.text.copy(alpha = 0.78f),
            scrimAnchor = v.colors.bg,
            glassBg = v.colors.bg.copy(alpha = 0.58f),
            glassBorder = v.colors.text.copy(alpha = 0.26f),
            hudPillBg = v.colors.elevated.copy(alpha = 0.90f),
            trackBg = v.colors.text.copy(alpha = 0.30f),
            accent = v.colors.accent,
            onAccent = v.colors.onAccent,
            sheetBg = v.colors.surface,
            sheetElevated = v.colors.elevated,
            sheetText = v.colors.text,
            sheetMuted = v.colors.muted,
            sheetBorder = v.colors.border,
            sheetAccent = v.colors.accent,
            sheetOnAccent = v.colors.onAccent,
            error = v.colors.error,
            transparent = v.colors.bg.copy(alpha = 0f),
        )
    } else {
        CinemaPlayerPalette(
            stageBg = v.colors.text,
            onStage = v.colors.surface,
            onStageMuted = v.colors.surface.copy(alpha = 0.84f),
            scrimAnchor = v.colors.text,
            glassBg = v.colors.text.copy(alpha = 0.58f),
            glassBorder = v.colors.surface.copy(alpha = 0.28f),
            hudPillBg = v.colors.text.copy(alpha = 0.88f),
            trackBg = v.colors.surface.copy(alpha = 0.34f),
            accent = lerp(v.colors.accent, v.colors.surface, 0.35f),
            onAccent = v.colors.text,
            sheetBg = v.colors.surface,
            sheetElevated = v.colors.elevated,
            sheetText = v.colors.text,
            sheetMuted = v.colors.muted,
            sheetBorder = v.colors.border,
            sheetAccent = v.colors.accent,
            sheetOnAccent = v.colors.onAccent,
            error = v.colors.error,
            transparent = v.colors.bg.copy(alpha = 0f),
        )
    }
}

internal enum class PlayerLoopMode {
    PLAY_ONCE,
    LOOP_SINGLE,
    LOOP_LIST;

    fun next(): PlayerLoopMode = entries[(ordinal + 1) % entries.size]
}

private fun loopModeIcon(mode: PlayerLoopMode): ImageVector = when (mode) {
    PlayerLoopMode.PLAY_ONCE -> EsvGlyphs.playOnce
    PlayerLoopMode.LOOP_SINGLE -> EsvGlyphs.repeatOne
    PlayerLoopMode.LOOP_LIST -> EsvGlyphs.repeatList
}

private fun loopModeLabelRes(mode: PlayerLoopMode): Int = when (mode) {
    PlayerLoopMode.PLAY_ONCE -> R.string.player_loop_mode_single
    PlayerLoopMode.LOOP_SINGLE -> R.string.player_loop_mode_one
    PlayerLoopMode.LOOP_LIST -> R.string.player_loop_mode_list
}

@Suppress("unused")
private val LEGACY_LOOP_LABEL_RES = R.string.player_loop_mode_loop

private enum class TransientFeedbackKind { REWIND, FORWARD, SPEED_BOOST, BRIGHTNESS, VOLUME, ASPECT, MUTED, UNMUTED, LOCKED, ZOOM, LOOP_MODE }

private data class TransientFeedbackState(
    val id: Long,
    val kind: TransientFeedbackKind,
    val value: Float = 0f,
    val aspectMode: PlayerAspectMode = PlayerAspectMode.FIT,
    val loopMode: PlayerLoopMode = PlayerLoopMode.PLAY_ONCE,
)

@Composable
internal fun CinemaVideoPlayerScreen(
    identity: Any,
    isForeground: Boolean,
    openPublishedMedia: () -> FileInputStream,
    onBack: () -> Unit,
    onReleaseUnconfirmed: () -> Unit,
    mediaInfo: PlaybackMediaInfo,
    onPrevious: (() -> Unit)? = null,
    onNext: (() -> Unit)? = null,
    onLoopToFirst: (() -> Unit)? = null,
    onShare: (() -> Unit)? = null,
    onExport: (() -> Unit)? = null,
    onEdit: (() -> Unit)? = null,
) {
    val v = LocalEsvVisuals.current
    val palette = rememberCinemaPalette(v)
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }

    var landscapeFullscreen by remember { mutableStateOf(false) }
    var landscapeClockwise by remember { mutableStateOf(true) }
    var manualLandscapeLock by remember { mutableStateOf<Boolean?>(null) }
    var screenLocked by remember { mutableStateOf(false) }
    var sheetVisible by remember { mutableStateOf(false) }
    var loopMode by remember(context) { mutableStateOf(PlaybackModeStore.readPlayerLoopMode(context)) }
    var wasBackgrounded by remember(identity) { mutableStateOf(false) }
    var retryGeneration by remember(identity) { mutableIntStateOf(0) }
    var hasForegroundOnce by remember(identity) { mutableStateOf(false) }

    LaunchedEffect(isForeground) {
        if (!isForeground && hasForegroundOnce) {
            wasBackgrounded = true
            sheetVisible = false
        } else if (isForeground) {
            hasForegroundOnce = true
        }
    }

    var admitted by remember(identity, retryGeneration, isForeground) { mutableStateOf(false) }
    var fenced by remember(identity, retryGeneration, isForeground) { mutableStateOf(false) }
    LaunchedEffect(identity, retryGeneration, isForeground) {
        if (!isForeground) {
            admitted = false
            return@LaunchedEffect
        }
        admitted = false
        fenced = false
        // Wait for any previous MediaPlayer/thumbnail native release before mounting next player.
        while (OrdinaryMediaNativeResources.isOccupied && !OrdinaryMediaNativeResources.requiresRestart) {
            delay(50)
        }
        fenced = OrdinaryMediaNativeResources.requiresRestart
        admitted = !fenced
    }

    var activePlayingForKeepScreenOn by remember { mutableStateOf(false) }
    DisposableEffect(activity, landscapeFullscreen, activePlayingForKeepScreenOn) {
        val window = activity?.window
        if (window != null) {
            val lightBars = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            window.insetsController?.setSystemBarsAppearance(0, lightBars)
            if (landscapeFullscreen) {
                window.insetsController?.let { controller ->
                    controller.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                    controller.hide(WindowInsets.Type.systemBars())
                }
            } else {
                window.insetsController?.show(WindowInsets.Type.systemBars())
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                window.attributes = window.attributes.apply {
                    layoutInDisplayCutoutMode = if (landscapeFullscreen) {
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                    } else {
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT
                    }
                }
            }
            if (activePlayingForKeepScreenOn) {
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            } else {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
        onDispose { }
    }

    val isLandscapeMedia = (mediaInfo.width ?: 0) > (mediaInfo.height ?: 0)
    val latestScreenLocked by rememberUpdatedState(screenLocked)
    val latestLandscapeMedia by rememberUpdatedState(isLandscapeMedia)
    DisposableEffect(activity) {
        activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        val orientationListener = object : OrientationEventListener(context.applicationContext) {
            override fun onOrientationChanged(orientation: Int) {
                if (orientation == ORIENTATION_UNKNOWN || latestScreenLocked || !latestLandscapeMedia) return
                val physicalLandscape: Boolean
                val clockwiseStage: Boolean
                when {
                    orientation in 245..295 -> {
                        physicalLandscape = true
                        clockwiseStage = true
                    }
                    orientation in 65..115 -> {
                        physicalLandscape = true
                        clockwiseStage = false
                    }
                    orientation <= 25 || orientation >= 335 -> {
                        physicalLandscape = false
                        clockwiseStage = landscapeClockwise
                    }
                    else -> return
                }
                val locked = manualLandscapeLock
                if (locked != null) {
                    if (physicalLandscape == locked) {
                        manualLandscapeLock = null
                    } else {
                        return
                    }
                }
                landscapeClockwise = clockwiseStage
                if (landscapeFullscreen != physicalLandscape) {
                    landscapeFullscreen = physicalLandscape
                }
            }
        }.also {
            if (it.canDetectOrientation()) it.enable()
        }
        onDispose {
            orientationListener.disable()
            activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            activity?.window?.let { window ->
                val restoreLightBars = v.colors.bg.luminance() >= 0.5f
                val lightBars = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                    WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
                window.insetsController?.setSystemBarsAppearance(if (restoreLightBars) lightBars else 0, lightBars)
                window.insetsController?.show(WindowInsets.Type.systemBars())
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                val lp = window.attributes
                if (lp.screenBrightness >= 0f) {
                    lp.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT
                }
                window.attributes = lp
            }
        }
    }

    BackHandler {
        when {
            sheetVisible -> sheetVisible = false
            screenLocked -> screenLocked = false
            landscapeFullscreen -> {
                landscapeFullscreen = false
                manualLandscapeLock = false
            }
            else -> onBack()
        }
    }

    Box(Modifier.fillMaxSize().background(palette.stageBg)) {
        RotatableCinemaLayout(
            rotated = landscapeFullscreen,
            rotationDegrees = if (landscapeClockwise) 90f else -90f,
            modifier = Modifier.fillMaxSize(),
        ) {
            when {
                fenced -> CinemaFallbackOverlay(
                    title = stringResource(R.string.prev7_title),
                    message = stringResource(R.string.prev7_fenced),
                    palette = palette,
                    isError = true,
                    onBack = onBack,
                )
                !isForeground -> CinemaFallbackOverlay(
                    title = mediaInfo.title ?: stringResource(R.string.player_default_title),
                    message = stringResource(R.string.prev7_backgrounded),
                    palette = palette,
                    isError = false,
                    onBack = onBack,
                )
                !admitted -> CinemaWaitingOverlay(
                    title = mediaInfo.title ?: stringResource(R.string.player_default_title),
                    status = stringResource(R.string.prev7_waiting),
                    palette = palette,
                    onBack = onBack,
                )
                else -> {
                    key(identity, retryGeneration) {
                        val autoPlay = !wasBackgrounded
                        CinemaPlaybackStage(
                            identity = identity,
                            openPublishedMedia = openPublishedMedia,
                            autoPlay = autoPlay,
                            returnedFromBackground = wasBackgrounded,
                            mediaInfo = mediaInfo,
                            palette = palette,
                            landscapeFullscreen = landscapeFullscreen,
                            screenLocked = screenLocked,
                            sheetVisible = sheetVisible,
                            onPlayingChanged = { activePlayingForKeepScreenOn = it },
                            onToggleLandscape = {
                                val next = !landscapeFullscreen
                                landscapeFullscreen = next
                                manualLandscapeLock = next
                            },
                            onToggleLock = { screenLocked = !screenLocked },
                            onShowSheet = { sheetVisible = true },
                            onHideSheet = { sheetVisible = false },
                            onRetry = {
                                wasBackgrounded = false
                                retryGeneration++
                            },
                            onBack = onBack,
                            onReleaseUnconfirmed = onReleaseUnconfirmed,
                            loopMode = loopMode,
                            onCycleLoopMode = {
                                val next = loopMode.next()
                                loopMode = next
                                PlaybackModeStore.writePlayerLoopMode(context, next)
                            },
                            onPrevious = onPrevious,
                            onNext = onNext,
                            onLoopToFirst = onLoopToFirst,
                            onShare = onShare,
                            onExport = onExport,
                            onEdit = onEdit,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CinemaPlaybackStage(
    identity: Any,
    openPublishedMedia: () -> FileInputStream,
    autoPlay: Boolean,
    returnedFromBackground: Boolean,
    mediaInfo: PlaybackMediaInfo,
    palette: CinemaPlayerPalette,
    landscapeFullscreen: Boolean,
    screenLocked: Boolean,
    sheetVisible: Boolean,
    onPlayingChanged: (Boolean) -> Unit,
    onToggleLandscape: () -> Unit,
    onToggleLock: () -> Unit,
    onShowSheet: () -> Unit,
    onHideSheet: () -> Unit,
    onRetry: () -> Unit,
    onBack: () -> Unit,
    onReleaseUnconfirmed: () -> Unit,
    loopMode: PlayerLoopMode,
    onCycleLoopMode: () -> Unit,
    onPrevious: (() -> Unit)?,
    onNext: (() -> Unit)?,
    onLoopToFirst: (() -> Unit)?,
    onShare: (() -> Unit)?,
    onExport: (() -> Unit)?,
    onEdit: (() -> Unit)?,
) {
    val v = LocalEsvVisuals.current
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }
    val audioManager = remember(context) { context.getSystemService(AudioManager::class.java) }
    val scope = rememberCoroutineScope()

    var playback by remember(identity) { mutableStateOf(PreviewPlayback.OPENING) }
    var positionMillis by remember(identity) { mutableLongStateOf(0L) }
    var durationMillis by remember(identity) { mutableLongStateOf(mediaInfo.durationMillis ?: 0L) }
    var videoWidth by remember(identity) { mutableIntStateOf(mediaInfo.width ?: 0) }
    var videoHeight by remember(identity) { mutableIntStateOf(mediaInfo.height ?: 0) }
    var aspectRatio by remember(identity) {
        val ratio = if ((mediaInfo.width ?: 0) > 0 && (mediaInfo.height ?: 0) > 0) {
            (mediaInfo.width ?: 16).toFloat() / (mediaInfo.height ?: 9).toFloat()
        } else 16f / 9f
        mutableFloatStateOf(ratio)
    }
    var releaseUnconfirmed by remember(identity) { mutableStateOf(false) }

    var muted by remember(identity) { mutableStateOf(false) }
    var aspectMode by remember { mutableStateOf(PlayerAspectMode.FIT) }
    var selectedSpeed by remember(identity) { mutableFloatStateOf(1.0f) }
    var speedBoostActive by remember(identity) { mutableStateOf(false) }
    var showRemainingTime by remember { mutableStateOf(false) }
    var zoomState by remember(identity) { mutableStateOf(VideoZoomTransformState()) }

    LaunchedEffect(landscapeFullscreen, aspectMode) {
        zoomState = VideoZoomTransformState()
    }

    var hudVisible by remember(identity) { mutableStateOf(true) }
    var scrubOverrideMillis by remember(identity) { mutableStateOf<Long?>(null) }
    var dragSeekMillis by remember(identity) { mutableStateOf<Long?>(null) }
    var transientFeedback by remember { mutableStateOf<TransientFeedbackState?>(null) }
    var feedbackCounter by remember { mutableLongStateOf(0L) }

    fun pushFeedback(
        kind: TransientFeedbackKind,
        value: Float = 0f,
        mode: PlayerAspectMode = aspectMode,
        targetLoopMode: PlayerLoopMode = loopMode,
    ) {
        feedbackCounter += 1L
        transientFeedback = TransientFeedbackState(feedbackCounter, kind, value, mode, targetLoopMode)
    }

    LaunchedEffect(transientFeedback?.id) {
        val active = transientFeedback ?: return@LaunchedEffect
        if (active.kind != TransientFeedbackKind.SPEED_BOOST) {
            delay(TRANSIENT_HUD_MS)
            if (transientFeedback?.id == active.id) transientFeedback = null
        }
    }

    val currentReleaseFailure by rememberUpdatedState(onReleaseUnconfirmed)
    val session = remember(identity) {
        PublishedPreviewSession(
            openPublishedMedia = openPublishedMedia,
            onState = { next ->
                playback = next
                if (next == PreviewPlayback.ENDED) hudVisible = true
            },
            onSize = { w, h ->
                if (w > 0 && h > 0) {
                    videoWidth = w
                    videoHeight = h
                    aspectRatio = w.toFloat() / h.toFloat()
                }
            },
            onReleaseUnconfirmed = {
                releaseUnconfirmed = true
                currentReleaseFailure()
            },
            onProgress = { pos, dur ->
                if (dur > 0L) durationMillis = dur
                if (scrubOverrideMillis == null && dragSeekMillis == null) {
                    positionMillis = pos
                }
            },
            onSpeedChanged = { actual ->
                if (!speedBoostActive) selectedSpeed = actual
            },
            autoPlayOnPrepared = autoPlay,
            appContext = context.applicationContext,
        )
    }

    DisposableEffect(session) {
        onDispose {
            onPlayingChanged(false)
            session.close()
        }
    }

    LaunchedEffect(session, loopMode) {
        session.setLooping(loopMode == PlayerLoopMode.LOOP_SINGLE)
    }

    val latestOnNext by rememberUpdatedState(onNext)
    val latestOnLoopToFirst by rememberUpdatedState(onLoopToFirst)
    LaunchedEffect(playback, loopMode) {
        if (playback == PreviewPlayback.ENDED && loopMode == PlayerLoopMode.LOOP_LIST) {
            val nextFn = latestOnNext
            val firstFn = latestOnLoopToFirst
            when {
                nextFn != null -> nextFn()
                firstFn != null -> firstFn()
                else -> session.restart()
            }
        }
    }

    LaunchedEffect(playback) {
        onPlayingChanged(playback == PreviewPlayback.PLAYING)
        if (playback == PreviewPlayback.PLAYING) {
            while (true) {
                session.pollPosition()
                delay(250L)
            }
        }
    }

    val interactiveReady = playback in setOf(
        PreviewPlayback.READY,
        PreviewPlayback.PLAYING,
        PreviewPlayback.PAUSED,
        PreviewPlayback.ENDED,
    )
    val isDraggingSeek = scrubOverrideMillis != null || dragSeekMillis != null

    LaunchedEffect(hudVisible, playback, isDraggingSeek, sheetVisible, screenLocked, speedBoostActive) {
        if (hudVisible &&
            playback == PreviewPlayback.PLAYING &&
            !isDraggingSeek &&
            !sheetVisible &&
            !screenLocked &&
            !speedBoostActive
        ) {
            delay(HUD_AUTO_HIDE_MS)
            hudVisible = false
        }
    }

    fun togglePlayPause() {
        when (playback) {
            PreviewPlayback.PLAYING -> session.pause()
            PreviewPlayback.READY, PreviewPlayback.PAUSED, PreviewPlayback.ENDED -> session.play()
            else -> Unit
        }
    }

    fun stepSeekBy(deltaMillis: Int) {
        if (!interactiveReady) return
        val current = scrubOverrideMillis ?: positionMillis
        val nextPos = PreviewSeekPolicy.clamp(current + deltaMillis.toLong(), durationMillis)
        positionMillis = nextPos
        session.seekTo(nextPos, exact = true)
        if (deltaMillis < 0) pushFeedback(TransientFeedbackKind.REWIND, (abs(deltaMillis) / 1000).toFloat())
        else pushFeedback(TransientFeedbackKind.FORWARD, (deltaMillis / 1000).toFloat())
    }

    fun applySpeedChoice(speed: Float) {
        selectedSpeed = speed
        session.setSpeed(speed)
    }

    fun startSpeedBoost() {
        if (!interactiveReady || playback != PreviewPlayback.PLAYING || speedBoostActive) return
        speedBoostActive = true
        session.setSpeed(BOOST_SPEED)
        pushFeedback(TransientFeedbackKind.SPEED_BOOST, BOOST_SPEED)
    }

    fun stopSpeedBoost() {
        if (!speedBoostActive) return
        speedBoostActive = false
        session.setSpeed(selectedSpeed)
        if (transientFeedback?.kind == TransientFeedbackKind.SPEED_BOOST) {
            transientFeedback = null
        }
    }

    val safeDuration = durationMillis.coerceAtLeast(mediaInfo.durationMillis ?: 0L)
    val displayedPosition = dragSeekMillis ?: scrubOverrideMillis ?: positionMillis

    BoxWithConstraints(Modifier.fillMaxSize().clipToBounds()) {
        val density = LocalDensity.current
        val containerWPx = with(density) { maxWidth.toPx() }
        val containerHPx = with(density) { maxHeight.toPx() }
        val viewport = PreviewSeekPolicy.computeVideoViewportLayout(containerWPx, containerHPx, aspectRatio, aspectMode)
        val clipW = with(density) { viewport.clipWidth.toDp() }
        val clipH = with(density) { viewport.clipHeight.toDp() }
        val frameW = with(density) { viewport.contentWidth.toDp() }
        val frameH = with(density) { viewport.contentHeight.toDp() }

        // Video texture layer centered inside clipped aspect viewport.
        Box(
            modifier = Modifier
                .align(Alignment.Center)
                .size(clipW, clipH)
                .clipToBounds(),
            contentAlignment = Alignment.Center,
        ) {
            AndroidView(
                factory = { ctx ->
                    TextureView(ctx).apply {
                        isOpaque = true
                        surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                            override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                                session.attachSurface(Surface(st))
                            }
                            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) = Unit
                            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                                session.close()
                                return true
                            }
                            override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
                        }
                    }
                },
                modifier = Modifier
                    .size(frameW, frameH)
                    .graphicsLayer {
                        scaleX = zoomState.scale
                        scaleY = zoomState.scale
                        translationX = zoomState.translationX
                        translationY = zoomState.translationY
                    },
            )
        }

        // Stage gesture layer underneath interactive HUD buttons & scrub bar.
        StageGestureLayer(
            identity = identity,
            locked = screenLocked,
            canControl = interactiveReady,
            zoomState = zoomState,
            stageWidthPx = containerWPx,
            stageHeightPx = containerHPx,
            isPlaying = { playback == PreviewPlayback.PLAYING },
            getDurationMillis = { safeDuration },
            getCurrentMillis = { positionMillis },
            activity = activity,
            audioManager = audioManager,
            onToggleHud = { hudVisible = !hudVisible },
            onDoubleTapZone = { zone ->
                when (zone) {
                    DoubleTapZone.REWIND -> stepSeekBy(-10_000)
                    DoubleTapZone.TOGGLE_PLAY -> togglePlayPause()
                    DoubleTapZone.FORWARD -> stepSeekBy(10_000)
                }
            },
            onStartBoost = ::startSpeedBoost,
            onStopBoost = ::stopSpeedBoost,
            onHorizontalDragPreview = { target ->
                dragSeekMillis = target
            },
            onHorizontalDragCommit = { target ->
                dragSeekMillis = null
                positionMillis = target
                session.seekTo(target, exact = true)
            },
            onZoomChange = { next, showBadge ->
                stopSpeedBoost()
                zoomState = next
                if (showBadge) {
                    pushFeedback(TransientFeedbackKind.ZOOM, next.scale)
                }
            },
            onBrightnessChanged = { fraction -> pushFeedback(TransientFeedbackKind.BRIGHTNESS, fraction) },
            onVolumeChanged = { fraction -> pushFeedback(TransientFeedbackKind.VOLUME, fraction) },
        )

        // Edge-less error / loading overlay states.
        if (playback == PreviewPlayback.OPENING) {
            CinemaCenterProgressPill(stringResource(R.string.prev7_opening), palette, Modifier.align(Alignment.Center))
        } else if (playback == PreviewPlayback.FAILED) {
            CinemaFailedCard(
                message = stringResource(R.string.prev7_failed),
                palette = palette,
                onRetry = onRetry,
                onBack = onBack,
                modifier = Modifier.align(Alignment.Center).padding(v.spacingLarge),
            )
        }

        // Foreground resume notice when returning cleanly from background.
        if (returnedFromBackground && playback == PreviewPlayback.READY) {
            CinemaTopBannerPill(
                text = stringResource(R.string.player_background_resume_hint),
                palette = palette,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = if (landscapeFullscreen) 64.dp else 96.dp, start = 24.dp, end = 24.dp),
            )
        }

        // Horizontal gesture scrub HUD.
        dragSeekMillis?.let { target ->
            CinemaGestureSeekHud(
                currentMillis = target,
                durationMillis = safeDuration,
                deltaMillis = target - positionMillis,
                palette = palette,
                modifier = Modifier.align(Alignment.Center),
            )
        }

        // Transient HUD pills for double-tap seek, 2.0x boost, brightness, volume, mute, loop, aspect, lock.
        transientFeedback?.let { feedback ->
            if (dragSeekMillis == null) {
                val align = when (feedback.kind) {
                    TransientFeedbackKind.SPEED_BOOST,
                    TransientFeedbackKind.LOOP_MODE,
                    TransientFeedbackKind.ASPECT,
                    TransientFeedbackKind.MUTED,
                    TransientFeedbackKind.UNMUTED -> Alignment.TopCenter
                    else -> Alignment.Center
                }
                CinemaTransientFeedbackOverlay(
                    feedback = feedback,
                    palette = palette,
                    modifier = Modifier
                        .align(align)
                        .then(if (align == Alignment.TopCenter) Modifier.statusBarsPadding().padding(top = 72.dp) else Modifier),
                )
            }
        }

        // Locked state unlock-only HUD.
        AnimatedVisibility(
            visible = screenLocked && hudVisible && playback != PreviewPlayback.FAILED,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.fillMaxSize(),
        ) {
            Box(Modifier.fillMaxSize()) {
                val insetMod = if (landscapeFullscreen) {
                    Modifier.padding(horizontal = 24.dp, vertical = 16.dp)
                } else {
                    Modifier.statusBarsPadding().navigationBarsPadding().padding(v.spacingMedium)
                }
                Row(
                    modifier = Modifier
                        .align(Alignment.CenterStart)
                        .then(insetMod)
                        .clip(RoundedCornerShape(v.sheetCorner))
                        .background(palette.hudPillBg)
                        .border(v.borderWidth, palette.glassBorder, RoundedCornerShape(v.sheetCorner))
                        .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                        .clickable(role = Role.Button) {
                            onToggleLock()
                            hudVisible = true
                        }
                        .padding(horizontal = v.spacingMedium, vertical = v.spacingSmall),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(v.spacingSmall),
                ) {
                    Icon(EsvGlyphs.unlock, contentDescription = null, modifier = Modifier.size(20.dp), tint = palette.accent)
                    Text(
                        text = stringResource(R.string.player_unlock),
                        style = esvCompactBodyStyle().copy(color = palette.onStage, fontWeight = FontWeight.Medium),
                    )
                }
            }
        }

        // Main HUD overlay (Top bar, Center transport cluster, Bottom scrub bar & controls).
        val showMainHud = !screenLocked && !sheetVisible && playback != PreviewPlayback.FAILED &&
            (hudVisible || playback != PreviewPlayback.PLAYING || isDraggingSeek)

        AnimatedVisibility(
            visible = showMainHud,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.fillMaxSize(),
        ) {
            Box(Modifier.fillMaxSize()) {
                // Top gradient scrim + Top Bar.
                Box(
                    Modifier
                        .fillMaxWidth()
                        .align(Alignment.TopCenter)
                        .background(
                            Brush.verticalGradient(
                                listOf(
                                    palette.scrimAnchor.copy(alpha = 0.88f),
                                    palette.scrimAnchor.copy(alpha = 0.56f),
                                    palette.transparent,
                                ),
                            ),
                        ),
                ) {
                    CinemaTopBar(
                        title = mediaInfo.title ?: stringResource(R.string.player_default_title),
                        subtitle = buildPlayerSubtitle(mediaInfo, videoWidth, videoHeight, safeDuration),
                        landscape = landscapeFullscreen,
                        palette = palette,
                        onBack = {
                            if (landscapeFullscreen) onToggleLandscape() else onBack()
                        },
                        onShare = onShare,
                        onOpenInfo = onShowSheet,
                        modifier = Modifier
                            .fillMaxWidth()
                            .then(
                                if (landscapeFullscreen) Modifier.padding(horizontal = 24.dp, vertical = 12.dp)
                                else Modifier.statusBarsPadding().padding(horizontal = v.spacingSmall, vertical = v.spacingSmall),
                            ),
                    )
                }

                // Center Play / Pause / Rewind / Forward cluster.
                if (interactiveReady && dragSeekMillis == null) {
                    CinemaCenterTransport(
                        playing = playback == PreviewPlayback.PLAYING,
                        ended = playback == PreviewPlayback.ENDED,
                        palette = palette,
                        onRewind10 = { stepSeekBy(-10_000) },
                        onPlayPause = ::togglePlayPause,
                        onForward10 = { stepSeekBy(10_000) },
                        modifier = Modifier.align(Alignment.Center),
                    )
                }

                // Bottom gradient scrim + Scrub bar + Action strip.
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.BottomCenter)
                        .background(
                            Brush.verticalGradient(
                                listOf(
                                    palette.transparent,
                                    palette.scrimAnchor.copy(alpha = 0.58f),
                                    palette.scrimAnchor.copy(alpha = 0.92f),
                                ),
                            ),
                        )
                        .then(
                            if (landscapeFullscreen) Modifier.padding(horizontal = 24.dp, vertical = 12.dp)
                            else Modifier.navigationBarsPadding().padding(horizontal = v.spacingSmall, vertical = v.spacingSmall),
                        ),
                    verticalArrangement = Arrangement.spacedBy(v.spacingExtraSmall),
                ) {
                    if (zoomState.isZoomed) {
                        Row(
                            Modifier.fillMaxWidth().padding(bottom = 2.dp),
                            horizontalArrangement = Arrangement.End,
                        ) {
                            StripPillButton(
                                text = stringResource(R.string.player_zoom_reset) + " (${zoomState.formattedMultiplier()})",
                                active = true,
                                enabled = true,
                                palette = palette,
                                onClick = {
                                    zoomState = VideoZoomTransformState()
                                    pushFeedback(TransientFeedbackKind.ZOOM, 1f)
                                },
                            )
                        }
                    }
                    if (releaseUnconfirmed) {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(v.corner))
                                .background(palette.hudPillBg)
                                .border(v.borderWidth, palette.error.copy(alpha = 0.6f), RoundedCornerShape(v.corner))
                                .padding(horizontal = v.spacingCompact, vertical = v.spacingSmall),
                            horizontalArrangement = Arrangement.spacedBy(v.spacingSmall),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(EsvGlyphs.info, contentDescription = null, modifier = Modifier.size(16.dp), tint = palette.error)
                            Text(
                                text = stringResource(R.string.prev7_release_unconfirmed),
                                style = v.captionTextStyle.copy(color = palette.error),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }

                    CinemaTimeAndScrubRow(
                        positionMillis = displayedPosition,
                        durationMillis = safeDuration,
                        showRemaining = showRemainingTime,
                        enabled = interactiveReady && safeDuration > 0L,
                        palette = palette,
                        onToggleRemaining = { showRemainingTime = !showRemainingTime },
                        onScrubMove = { target ->
                            scrubOverrideMillis = target
                            positionMillis = target
                        },
                        onScrubCommit = { target ->
                            scrubOverrideMillis = null
                            positionMillis = target
                            session.seekTo(target, exact = true)
                        },
                    )

                    CinemaBottomActionStrip(
                        hasPrevious = onPrevious != null,
                        hasNext = onNext != null,
                        muted = muted,
                        loopMode = loopMode,
                        speed = if (speedBoostActive) BOOST_SPEED else selectedSpeed,
                        aspectMode = aspectMode,
                        landscapeFullscreen = landscapeFullscreen,
                        controlsEnabled = interactiveReady,
                        palette = palette,
                        onPrevious = onPrevious,
                        onNext = onNext,
                        onToggleMute = {
                            val nextMuted = !muted
                            muted = nextMuted
                            session.setMuted(nextMuted)
                            pushFeedback(if (nextMuted) TransientFeedbackKind.MUTED else TransientFeedbackKind.UNMUTED)
                        },
                        onOpenSpeed = onShowSheet,
                        onCycleLoop = {
                            val nextMode = loopMode.next()
                            onCycleLoopMode()
                            pushFeedback(TransientFeedbackKind.LOOP_MODE, targetLoopMode = nextMode)
                        },
                        onCycleAspect = {
                            val next = aspectMode.next()
                            aspectMode = next
                            pushFeedback(TransientFeedbackKind.ASPECT, mode = next)
                        },
                        onLock = {
                            onToggleLock()
                            hudVisible = false
                            pushFeedback(TransientFeedbackKind.LOCKED)
                        },
                        onToggleLandscape = onToggleLandscape,
                    )
                }
            }
        }

        // Info & Playback Settings Sheet.
        if (sheetVisible) {
            PlayerDetailsAndOptionsSheet(
                mediaInfo = mediaInfo,
                videoWidth = videoWidth,
                videoHeight = videoHeight,
                durationMillis = safeDuration,
                selectedSpeed = selectedSpeed,
                aspectMode = aspectMode,
                loopMode = loopMode,
                controlsEnabled = interactiveReady,
                palette = palette,
                onSelectSpeed = ::applySpeedChoice,
                onSelectAspect = { aspectMode = it },
                onCycleLoop = {
                    val nextMode = loopMode.next()
                    onCycleLoopMode()
                    pushFeedback(TransientFeedbackKind.LOOP_MODE, targetLoopMode = nextMode)
                },
                onRestart = {
                    onHideSheet()
                    session.restart()
                },
                onShare = onShare?.let { action -> { onHideSheet(); action() } },
                onExport = onExport?.let { action -> { onHideSheet(); action() } },
                onEdit = onEdit?.let { action -> { onHideSheet(); action() } },
                onDismiss = onHideSheet,
            )
        }
    }
}

@Composable
private fun StageGestureLayer(
    identity: Any,
    locked: Boolean,
    canControl: Boolean,
    zoomState: VideoZoomTransformState,
    stageWidthPx: Float,
    stageHeightPx: Float,
    isPlaying: () -> Boolean,
    getDurationMillis: () -> Long,
    getCurrentMillis: () -> Long,
    activity: Activity?,
    audioManager: AudioManager?,
    onToggleHud: () -> Unit,
    onDoubleTapZone: (DoubleTapZone) -> Unit,
    onStartBoost: () -> Unit,
    onStopBoost: () -> Unit,
    onHorizontalDragPreview: (Long) -> Unit,
    onHorizontalDragCommit: (Long) -> Unit,
    onZoomChange: (VideoZoomTransformState, showBadge: Boolean) -> Unit,
    onBrightnessChanged: (Float) -> Unit,
    onVolumeChanged: (Float) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val viewConfig = LocalViewConfiguration.current
    val currentLocked by rememberUpdatedState(locked)
    val currentCanControl by rememberUpdatedState(canControl)
    val currentZoomState by rememberUpdatedState(zoomState)
    val currentStageW by rememberUpdatedState(stageWidthPx)
    val currentStageH by rememberUpdatedState(stageHeightPx)
    val currentIsPlaying by rememberUpdatedState(isPlaying)
    val currentDuration by rememberUpdatedState(getDurationMillis)
    val currentPosition by rememberUpdatedState(getCurrentMillis)

    Box(
        Modifier
            .fillMaxSize()
            .pointerInput(identity) {
                detectTapGestures(
                    onPress = {
                        val boostJob = if (!currentLocked && currentCanControl && currentIsPlaying()) {
                            scope.launch {
                                delay(LONG_PRESS_BOOST_DELAY_MS)
                                onStartBoost()
                            }
                        } else null
                        try {
                            tryAwaitRelease()
                        } finally {
                            boostJob?.cancel()
                            onStopBoost()
                        }
                    },
                    onTap = { onToggleHud() },
                    onDoubleTap = { offset ->
                        if (!currentLocked && currentCanControl) {
                            onDoubleTapZone(PreviewSeekPolicy.resolveDoubleTapZone(offset.x, size.width.toFloat()))
                        } else if (currentLocked) {
                            onToggleHud()
                        }
                    },
                    onLongPress = {
                        // Keeps detectTapGestures from emitting onTap when releasing a hold-to-2x press.
                    },
                )
            }
            .pointerInput(identity, activity, audioManager) {
                val touchSlop = viewConfig.touchSlop
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    if (currentLocked || !currentCanControl) return@awaitEachGesture
                    var mode = GestureDragAxis.UNDECIDED
                    var totalDx = 0f
                    var totalDy = 0f
                    var seekStartMs = currentPosition()
                    var seekLatestMs = seekStartMs
                    val durationMs = currentDuration()
                    var startBrightness = currentWindowBrightness(activity)
                    var startVolume = currentStreamVolumeFraction(audioManager)
                    var verticalZone = VideoZoomTransform.verticalGestureZone(
                        down.position.x,
                        size.width.toFloat(),
                        currentZoomState.isZoomed,
                    )
                    var prevPinchDist = 0f
                    var prevCentroid = Offset.Zero

                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Main)
                        val pressed = event.changes.filter { it.pressed }
                        if (pressed.isEmpty()) {
                            if (mode == GestureDragAxis.HORIZONTAL) {
                                onHorizontalDragCommit(seekLatestMs)
                            }
                            break
                        }

                        if (pressed.size >= 2) {
                            if (mode == GestureDragAxis.HORIZONTAL) {
                                onHorizontalDragCommit(seekLatestMs)
                            }
                            val p0 = pressed[0].position
                            val p1 = pressed[1].position
                            val centroid = Offset((p0.x + p1.x) * 0.5f, (p0.y + p1.y) * 0.5f)
                            val dist = hypot((p1.x - p0.x).toDouble(), (p1.y - p0.y).toDouble()).toFloat()
                            if (mode != GestureDragAxis.PINCH) {
                                mode = GestureDragAxis.PINCH
                                prevPinchDist = dist
                                prevCentroid = centroid
                            } else {
                                val factor = if (prevPinchDist > 12f && dist > 12f) dist / prevPinchDist else 1f
                                val nextZoom = VideoZoomTransform.applyPinchAndPan(
                                    current = currentZoomState,
                                    zoomFactor = factor,
                                    panX = centroid.x - prevCentroid.x,
                                    panY = centroid.y - prevCentroid.y,
                                    viewportWidth = currentStageW.coerceAtLeast(size.width.toFloat()),
                                    viewportHeight = currentStageH.coerceAtLeast(size.height.toFloat()),
                                )
                                prevPinchDist = dist
                                prevCentroid = centroid
                                onZoomChange(nextZoom, true)
                            }
                            pressed.forEach { it.consume() }
                            continue
                        }

                        if (mode == GestureDragAxis.PINCH) {
                            // Wait until the remaining finger lifts after a two-finger pinch.
                            continue
                        }

                        val change = pressed.firstOrNull { it.id == down.id } ?: break
                        val delta = change.positionChange()
                        if (delta == Offset.Zero) continue
                        totalDx += delta.x
                        totalDy += delta.y

                        if (mode == GestureDragAxis.UNDECIDED) {
                            if (abs(totalDx) > touchSlop || abs(totalDy) > touchSlop) {
                                val zoomed = currentZoomState.isZoomed
                                verticalZone = VideoZoomTransform.verticalGestureZone(
                                    down.position.x,
                                    size.width.toFloat(),
                                    zoomed,
                                )
                                mode = when {
                                    zoomed && verticalZone != FullscreenVerticalZone.NONE &&
                                        VideoZoomTransform.isVerticalSwipe(totalDx, totalDy, touchSlop) -> GestureDragAxis.VERTICAL
                                    zoomed -> GestureDragAxis.PAN
                                    abs(totalDx) > abs(totalDy) * 1.15f ->
                                        if (durationMs > 0L) GestureDragAxis.HORIZONTAL else GestureDragAxis.IGNORED
                                    else -> GestureDragAxis.VERTICAL
                                }
                                seekStartMs = currentPosition()
                                startBrightness = currentWindowBrightness(activity)
                                startVolume = currentStreamVolumeFraction(audioManager)
                            }
                        }

                        when (mode) {
                            GestureDragAxis.HORIZONTAL -> {
                                change.consume()
                                val deltaMs = PreviewSeekPolicy.computeGestureSeekDeltaMillis(
                                    totalDx,
                                    size.width.toFloat().coerceAtLeast(1f),
                                    durationMs,
                                )
                                seekLatestMs = PreviewSeekPolicy.clamp(seekStartMs + deltaMs, durationMs)
                                onHorizontalDragPreview(seekLatestMs)
                            }
                            GestureDragAxis.VERTICAL -> {
                                change.consume()
                                val isRight = verticalZone == FullscreenVerticalZone.RIGHT_VOLUME
                                val level = PreviewSeekPolicy.computeVerticalGestureLevel(
                                    if (isRight) startVolume else startBrightness,
                                    totalDy,
                                    size.height.toFloat().coerceAtLeast(1f),
                                )
                                if (isRight) {
                                    applyStreamVolumeFraction(audioManager, level)
                                    onVolumeChanged(level)
                                } else if (verticalZone == FullscreenVerticalZone.LEFT_BRIGHTNESS) {
                                    applyWindowBrightness(activity, level)
                                    onBrightnessChanged(level)
                                }
                            }
                            GestureDragAxis.PAN -> {
                                change.consume()
                                val nextZoom = VideoZoomTransform.applyPinchAndPan(
                                    current = currentZoomState,
                                    zoomFactor = 1f,
                                    panX = delta.x,
                                    panY = delta.y,
                                    viewportWidth = currentStageW.coerceAtLeast(size.width.toFloat()),
                                    viewportHeight = currentStageH.coerceAtLeast(size.height.toFloat()),
                                )
                                onZoomChange(nextZoom, false)
                            }
                            GestureDragAxis.PINCH, GestureDragAxis.IGNORED, GestureDragAxis.UNDECIDED -> Unit
                        }
                    }
                }
            },
    )
}

private enum class GestureDragAxis { UNDECIDED, HORIZONTAL, VERTICAL, PAN, PINCH, IGNORED }

@Composable
private fun CinemaTopBar(
    title: String,
    subtitle: String,
    landscape: Boolean,
    palette: CinemaPlayerPalette,
    onBack: () -> Unit,
    onShare: (() -> Unit)?,
    onOpenInfo: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val v = LocalEsvVisuals.current
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(v.spacingSmall),
    ) {
        CinemaCircleIconButton(
            icon = EsvGlyphs.chevronStart,
            contentDescription = stringResource(if (landscape) R.string.player_fullscreen_exit else R.string.player_back),
            palette = palette,
            size = 48.dp,
            iconSize = 22.dp,
            onClick = onBack,
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                style = esvSubheadingStyle().copy(color = palette.onStage, fontWeight = FontWeight.SemiBold),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (subtitle.isNotEmpty()) {
                Text(
                    text = subtitle,
                    style = v.captionTextStyle.copy(color = palette.onStageMuted),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        onShare?.let { shareAction ->
            CinemaCircleIconButton(
                icon = EsvGlyphs.share,
                contentDescription = stringResource(R.string.player_action_share),
                palette = palette,
                size = 48.dp,
                iconSize = 20.dp,
                onClick = shareAction,
            )
        }
        CinemaCircleIconButton(
            icon = EsvGlyphs.more,
            contentDescription = stringResource(R.string.player_info),
            palette = palette,
            size = 48.dp,
            iconSize = 20.dp,
            onClick = onOpenInfo,
        )
    }
}

@Composable
private fun CinemaCenterTransport(
    playing: Boolean,
    ended: Boolean,
    palette: CinemaPlayerPalette,
    onRewind10: () -> Unit,
    onPlayPause: () -> Unit,
    onForward10: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val v = LocalEsvVisuals.current
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(v.spacingLarge),
    ) {
        CinemaSeekJumpButton(
            forward = false,
            contentDescription = stringResource(R.string.player_rewind_10),
            palette = palette,
            onClick = onRewind10,
        )
        val playPauseIcon = when {
            playing -> EsvGlyphs.pause
            ended -> EsvGlyphs.reload
            else -> EsvGlyphs.play
        }
        val playPauseLabel = stringResource(
            when {
                playing -> R.string.player_pause
                ended -> R.string.player_replay
                else -> R.string.player_play
            },
        )
        Box(
            modifier = Modifier
                .size(64.dp)
                .clip(CircleShape)
                .background(palette.hudPillBg)
                .border(v.borderWidth, palette.glassBorder, CircleShape)
                .clickable(
                    role = Role.Button,
                    onClick = onPlayPause,
                )
                .semantics {
                    contentDescription = playPauseLabel
                },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = playPauseIcon,
                contentDescription = null,
                modifier = Modifier.size(30.dp),
                tint = palette.accent,
            )
        }
        CinemaSeekJumpButton(
            forward = true,
            contentDescription = stringResource(R.string.player_forward_10),
            palette = palette,
            onClick = onForward10,
        )
    }
}

@Composable
private fun CinemaSeekJumpButton(
    forward: Boolean,
    contentDescription: String,
    palette: CinemaPlayerPalette,
    onClick: () -> Unit,
) {
    val v = LocalEsvVisuals.current
    Box(
        modifier = Modifier
            .size(50.dp)
            .clip(CircleShape)
            .background(palette.hudPillBg.copy(alpha = 0.78f))
            .border(v.borderWidth, palette.glassBorder, CircleShape)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { this.contentDescription = contentDescription },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = if (forward) EsvGlyphs.forward10 else EsvGlyphs.rewind10,
            contentDescription = null,
            modifier = Modifier.size(24.dp),
            tint = palette.onStage,
        )
        Text(
            text = "10",
            style = v.captionTextStyle.copy(
                color = palette.onStage,
                fontSize = v.captionTextStyle.fontSize * 0.72f,
                fontWeight = FontWeight.Bold,
            ),
        )
    }
}

@Composable
private fun CinemaCircleIconButton(
    icon: ImageVector,
    contentDescription: String,
    palette: CinemaPlayerPalette,
    modifier: Modifier = Modifier,
    size: Dp = 48.dp,
    iconSize: Dp = 20.dp,
    tint: Color = palette.onStage,
    backgroundColor: Color = palette.glassBg,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val v = LocalEsvVisuals.current
    val resolvedTint = if (enabled) tint else palette.onStageMuted.copy(alpha = 0.45f)
    Box(
        modifier = modifier
            .sizeIn(minWidth = size, minHeight = size)
            .clip(CircleShape)
            .background(backgroundColor)
            .border(v.borderWidth, palette.glassBorder.copy(alpha = if (enabled) 0.35f else 0.12f), CircleShape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { this.contentDescription = contentDescription },
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(iconSize), tint = resolvedTint)
    }
}

@Composable
private fun CinemaTimeAndScrubRow(
    positionMillis: Long,
    durationMillis: Long,
    showRemaining: Boolean,
    enabled: Boolean,
    palette: CinemaPlayerPalette,
    onToggleRemaining: () -> Unit,
    onScrubMove: (Long) -> Unit,
    onScrubCommit: (Long) -> Unit,
) {
    val v = LocalEsvVisuals.current
    var scrubbing by remember { mutableStateOf(false) }
    val scrubFraction = PreviewSeekPolicy.fraction(positionMillis, durationMillis)
    val startText = PreviewSeekPolicy.formatTimestamp(positionMillis)
    val endText = if (showRemaining && durationMillis > 0L) {
        "-${PreviewSeekPolicy.formatTimestamp((durationMillis - positionMillis).coerceAtLeast(0L))}"
    } else {
        PreviewSeekPolicy.formatTimestamp(durationMillis)
    }
    val seekBarLabel = stringResource(R.string.player_seek_bar_cd)

    Column(Modifier.fillMaxWidth()) {
        if (scrubbing && durationMillis > 0L) {
            Box(Modifier.fillMaxWidth().padding(bottom = 4.dp), contentAlignment = Alignment.Center) {
                Box(
                    Modifier
                        .clip(RoundedCornerShape(v.sheetCorner))
                        .background(palette.hudPillBg)
                        .border(v.borderWidth, palette.glassBorder, RoundedCornerShape(v.sheetCorner))
                        .padding(horizontal = v.spacingCompact, vertical = 4.dp),
                ) {
                    Text(
                        text = "$startText / ${PreviewSeekPolicy.formatTimestamp(durationMillis)}",
                        style = v.captionTextStyle.copy(
                            color = palette.accent,
                            fontWeight = FontWeight.SemiBold,
                            fontFeatureSettings = "tnum",
                        ),
                    )
                }
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(v.spacingSmall),
        ) {
            Text(
                text = startText,
                style = v.captionTextStyle.copy(
                    color = palette.onStage,
                    fontWeight = FontWeight.Medium,
                    fontFeatureSettings = "tnum",
                ),
            )
            VideoScrubBar(
                fraction = scrubFraction,
                enabled = enabled,
                palette = palette,
                contentDescription = seekBarLabel,
                onScrubChanged = { nextFraction, dragging, finished ->
                    scrubbing = dragging
                    val targetMs = PreviewSeekPolicy.fromFraction(nextFraction, durationMillis)
                    if (finished) {
                        onScrubCommit(targetMs)
                    } else {
                        onScrubMove(targetMs)
                    }
                },
                modifier = Modifier.weight(1f),
            )
            Text(
                text = endText,
                style = v.captionTextStyle.copy(
                    color = palette.onStageMuted,
                    fontWeight = FontWeight.Medium,
                    fontFeatureSettings = "tnum",
                ),
                modifier = Modifier
                    .clip(RoundedCornerShape(v.corner))
                    .clickable(enabled = durationMillis > 0L, role = Role.Button, onClick = onToggleRemaining)
                    .padding(horizontal = 4.dp, vertical = 4.dp),
            )
        }
    }
}

@Composable
private fun VideoScrubBar(
    fraction: Float,
    enabled: Boolean,
    palette: CinemaPlayerPalette,
    contentDescription: String,
    onScrubChanged: (fraction: Float, dragging: Boolean, finished: Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val clamped = fraction.coerceIn(0f, 1f)
    var activeDrag by remember { mutableStateOf(false) }
    val currentEnabled by rememberUpdatedState(enabled)
    val currentOnScrub by rememberUpdatedState(onScrubChanged)

    Box(
        modifier = modifier
            .height(48.dp)
            .semantics { this.contentDescription = contentDescription }
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    if (!currentEnabled || size.width <= 0) return@awaitEachGesture
                    down.consume()
                    activeDrag = true
                    var lastFraction = (down.position.x / size.width.toFloat()).coerceIn(0f, 1f)
                    currentOnScrub(lastFraction, true, false)

                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Main)
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        change.consume()
                        lastFraction = (change.position.x / size.width.toFloat()).coerceIn(0f, 1f)
                        if (!change.pressed) {
                            activeDrag = false
                            currentOnScrub(lastFraction, false, true)
                            break
                        }
                        currentOnScrub(lastFraction, true, false)
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.fillMaxWidth().height(18.dp)) {
            val trackHeight = if (activeDrag) 6.dp.toPx() else 4.dp.toPx()
            val radius = CornerRadius(trackHeight / 2f, trackHeight / 2f)
            val cy = size.height / 2f
            val thumbRadius = if (activeDrag) 8.dp.toPx() else 6.dp.toPx()
            val usableWidth = (size.width - thumbRadius * 2f).coerceAtLeast(1f)
            val thumbX = thumbRadius + usableWidth * clamped

            drawRoundRect(
                color = palette.trackBg,
                topLeft = Offset(thumbRadius, cy - trackHeight / 2f),
                size = Size(usableWidth, trackHeight),
                cornerRadius = radius,
            )
            if (clamped > 0f && enabled) {
                drawRoundRect(
                    color = palette.accent,
                    topLeft = Offset(thumbRadius, cy - trackHeight / 2f),
                    size = Size(usableWidth * clamped, trackHeight),
                    cornerRadius = radius,
                )
            }
            if (enabled) {
                if (activeDrag) {
                    drawCircle(
                        color = palette.accent.copy(alpha = 0.28f),
                        radius = thumbRadius + 5.dp.toPx(),
                        center = Offset(thumbX, cy),
                    )
                }
                drawCircle(
                    color = palette.onStage,
                    radius = thumbRadius,
                    center = Offset(thumbX, cy),
                )
                drawCircle(
                    color = palette.accent,
                    radius = thumbRadius * 0.45f,
                    center = Offset(thumbX, cy),
                )
            }
        }
    }
}

@Composable
private fun CinemaBottomActionStrip(
    hasPrevious: Boolean,
    hasNext: Boolean,
    muted: Boolean,
    loopMode: PlayerLoopMode,
    speed: Float,
    aspectMode: PlayerAspectMode,
    landscapeFullscreen: Boolean,
    controlsEnabled: Boolean,
    palette: CinemaPlayerPalette,
    onPrevious: (() -> Unit)?,
    onNext: (() -> Unit)?,
    onToggleMute: () -> Unit,
    onOpenSpeed: () -> Unit,
    onCycleLoop: () -> Unit,
    onCycleAspect: () -> Unit,
    onLock: () -> Unit,
    onToggleLandscape: () -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .widthIn(min = maxWidth),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                if (hasPrevious || hasNext) {
                    StripIconAction(
                        icon = EsvGlyphs.skipPrevious,
                        label = stringResource(R.string.player_previous),
                        enabled = hasPrevious,
                        active = false,
                        palette = palette,
                        onClick = { onPrevious?.invoke() },
                    )
                    StripIconAction(
                        icon = EsvGlyphs.skipNext,
                        label = stringResource(R.string.player_next),
                        enabled = hasNext,
                        active = false,
                        palette = palette,
                        onClick = { onNext?.invoke() },
                    )
                }
                StripIconAction(
                    icon = if (muted) EsvGlyphs.volumeOff else EsvGlyphs.volumeOn,
                    label = stringResource(if (muted) R.string.player_unmute else R.string.player_mute),
                    enabled = controlsEnabled,
                    active = muted,
                    palette = palette,
                    onClick = onToggleMute,
                )
                StripIconAction(
                    icon = loopModeIcon(loopMode),
                    label = stringResource(loopModeLabelRes(loopMode)),
                    enabled = controlsEnabled,
                    active = loopMode != PlayerLoopMode.PLAY_ONCE,
                    palette = palette,
                    onClick = onCycleLoop,
                )
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                StripPillButton(
                    text = PreviewSeekPolicy.formatSpeedMultiplier(speed),
                    active = abs(speed - 1.0f) > 0.01f,
                    enabled = controlsEnabled,
                    palette = palette,
                    onClick = onOpenSpeed,
                )
                StripPillButton(
                    text = stringResource(aspectModeLabelRes(aspectMode)),
                    active = aspectMode != PlayerAspectMode.FIT,
                    enabled = controlsEnabled,
                    palette = palette,
                    onClick = onCycleAspect,
                )
                StripIconAction(
                    icon = EsvGlyphs.lock,
                    label = stringResource(R.string.player_lock),
                    enabled = true,
                    active = false,
                    palette = palette,
                    onClick = onLock,
                )
                StripIconAction(
                    icon = if (landscapeFullscreen) EsvGlyphs.fullscreenExit else EsvGlyphs.fullscreenEnter,
                    label = stringResource(if (landscapeFullscreen) R.string.player_fullscreen_exit else R.string.player_fullscreen_enter),
                    enabled = true,
                    active = landscapeFullscreen,
                    palette = palette,
                    onClick = onToggleLandscape,
                )
            }
        }
    }
}

@Composable
private fun StripIconAction(
    icon: ImageVector,
    label: String,
    enabled: Boolean,
    active: Boolean,
    palette: CinemaPlayerPalette,
    onClick: () -> Unit,
) {
    val tint = when {
        !enabled -> palette.onStageMuted.copy(alpha = 0.40f)
        active -> palette.accent
        else -> palette.onStage
    }
    Box(
        modifier = Modifier
            .widthIn(min = 34.dp)
            .heightIn(min = 48.dp)
            .clip(CircleShape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 5.dp)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp), tint = tint)
    }
}

@Composable
private fun StripPillButton(
    text: String,
    active: Boolean,
    enabled: Boolean,
    palette: CinemaPlayerPalette,
    onClick: () -> Unit,
) {
    val v = LocalEsvVisuals.current
    Box(
        modifier = Modifier
            .sizeIn(minWidth = 40.dp, minHeight = 48.dp)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(v.corner))
                .background(if (active) palette.accent.copy(alpha = 0.22f) else palette.glassBg)
                .border(v.borderWidth, if (active) palette.accent else palette.glassBorder, RoundedCornerShape(v.corner))
                .padding(horizontal = 8.dp, vertical = 5.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = text,
                style = v.captionTextStyle.copy(
                    color = when {
                        !enabled -> palette.onStageMuted.copy(alpha = 0.45f)
                        active -> palette.accent
                        else -> palette.onStage
                    },
                    fontWeight = FontWeight.SemiBold,
                    fontFeatureSettings = "tnum",
                ),
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun CinemaGestureSeekHud(
    currentMillis: Long,
    durationMillis: Long,
    deltaMillis: Long,
    palette: CinemaPlayerPalette,
    modifier: Modifier = Modifier,
) {
    val v = LocalEsvVisuals.current
    val currentText = PreviewSeekPolicy.formatTimestamp(currentMillis)
    val totalText = PreviewSeekPolicy.formatTimestamp(durationMillis)
    val deltaSec = (deltaMillis / 1_000L).toInt()
    val deltaText = when {
        deltaSec < 0 -> stringResource(R.string.player_seek_back_hud, abs(deltaSec))
        deltaSec > 0 -> stringResource(R.string.player_seek_forward_hud, deltaSec)
        else -> null
    }
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(v.cardCorner))
            .background(palette.hudPillBg)
            .border(v.borderWidth, palette.glassBorder, RoundedCornerShape(v.cardCorner))
            .padding(horizontal = v.spacingLarge, vertical = v.spacingMedium),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(v.spacingExtraSmall),
    ) {
        Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = currentText,
                style = v.titleTextStyle.copy(color = palette.accent, fontFeatureSettings = "tnum"),
            )
            Text(
                text = "/ $totalText",
                style = v.bodyTextStyle.copy(color = palette.onStageMuted, fontFeatureSettings = "tnum"),
                modifier = Modifier.padding(bottom = 2.dp),
            )
        }
        deltaText?.let {
            Text(text = it, style = v.captionTextStyle.copy(color = palette.onStage))
        }
    }
}

@Composable
private fun CinemaTransientFeedbackOverlay(
    feedback: TransientFeedbackState,
    palette: CinemaPlayerPalette,
    modifier: Modifier = Modifier,
) {
    val v = LocalEsvVisuals.current
    when (feedback.kind) {
        TransientFeedbackKind.BRIGHTNESS, TransientFeedbackKind.VOLUME -> {
            val percent = (feedback.value * 100f).roundToInt().coerceIn(0, 100)
            val icon = if (feedback.kind == TransientFeedbackKind.BRIGHTNESS) EsvGlyphs.brightness else {
                if (percent == 0) EsvGlyphs.volumeOff else EsvGlyphs.volumeOn
            }
            val label = stringResource(
                if (feedback.kind == TransientFeedbackKind.BRIGHTNESS) R.string.player_brightness_hud else R.string.player_volume_hud,
                percent,
            )
            Column(
                modifier = modifier
                    .widthIn(min = 160.dp)
                    .clip(RoundedCornerShape(v.cardCorner))
                    .background(palette.hudPillBg)
                    .border(v.borderWidth, palette.glassBorder, RoundedCornerShape(v.cardCorner))
                    .padding(horizontal = v.spacingMedium, vertical = v.spacingCompact),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(v.spacingSmall),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
                    Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp), tint = palette.accent)
                    Text(label, style = esvCompactBodyStyle().copy(color = palette.onStage, fontFeatureSettings = "tnum"))
                }
                Box(Modifier.width(120.dp).height(4.dp).clip(RoundedCornerShape(2.dp)).background(palette.trackBg)) {
                    Box(Modifier.fillMaxWidth(feedback.value.coerceIn(0f, 1f)).fillMaxHeight().background(palette.accent))
                }
            }
        }
        TransientFeedbackKind.SPEED_BOOST -> {
            CinemaFeedbackBadge(EsvGlyphs.forward10, stringResource(R.string.player_speed_boost), palette, modifier)
        }
        TransientFeedbackKind.REWIND -> {
            CinemaFeedbackBadge(EsvGlyphs.rewind10, stringResource(R.string.player_seek_back_hud, feedback.value.roundToInt()), palette, modifier)
        }
        TransientFeedbackKind.FORWARD -> {
            CinemaFeedbackBadge(EsvGlyphs.forward10, stringResource(R.string.player_seek_forward_hud, feedback.value.roundToInt()), palette, modifier)
        }
        TransientFeedbackKind.ASPECT -> {
            CinemaFeedbackBadge(EsvGlyphs.aspectFit, stringResource(aspectModeLabelRes(feedback.aspectMode)), palette, modifier)
        }
        TransientFeedbackKind.MUTED -> {
            CinemaFeedbackBadge(EsvGlyphs.volumeOff, stringResource(R.string.player_muted_badge), palette, modifier)
        }
        TransientFeedbackKind.UNMUTED -> {
            CinemaFeedbackBadge(EsvGlyphs.volumeOn, stringResource(R.string.player_unmuted_badge), palette, modifier)
        }
        TransientFeedbackKind.LOCKED -> {
            CinemaFeedbackBadge(EsvGlyphs.lock, stringResource(R.string.player_locked_hint), palette, modifier)
        }
        TransientFeedbackKind.ZOOM -> {
            val scaleText = VideoZoomTransformState(scale = feedback.value).formattedMultiplier()
            CinemaFeedbackBadge(EsvGlyphs.aspectFit, stringResource(R.string.player_zoom_badge, scaleText), palette, modifier)
        }
        TransientFeedbackKind.LOOP_MODE -> {
            CinemaFeedbackBadge(loopModeIcon(feedback.loopMode), stringResource(loopModeLabelRes(feedback.loopMode)), palette, modifier)
        }
    }
}

@Composable
private fun CinemaFeedbackBadge(
    icon: ImageVector,
    text: String,
    palette: CinemaPlayerPalette,
    modifier: Modifier = Modifier,
) {
    val v = LocalEsvVisuals.current
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(v.sheetCorner))
            .background(palette.hudPillBg)
            .border(v.borderWidth, palette.glassBorder, RoundedCornerShape(v.sheetCorner))
            .padding(horizontal = v.spacingMedium, vertical = v.spacingSmall),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(v.spacingSmall),
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(18.dp), tint = palette.accent)
        Text(text, style = esvCompactBodyStyle().copy(color = palette.onStage, fontWeight = FontWeight.Medium))
    }
}

@Composable
private fun CinemaTopBannerPill(text: String, palette: CinemaPlayerPalette, modifier: Modifier = Modifier) {
    val v = LocalEsvVisuals.current
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(v.sheetCorner))
            .background(palette.hudPillBg)
            .border(v.borderWidth, palette.glassBorder, RoundedCornerShape(v.sheetCorner))
            .padding(horizontal = v.spacingMedium, vertical = v.spacingSmall),
    ) {
        Text(text, style = v.captionTextStyle.copy(color = palette.onStage), textAlign = TextAlign.Center)
    }
}

@Composable
private fun CinemaCenterProgressPill(text: String, palette: CinemaPlayerPalette, modifier: Modifier = Modifier) {
    val v = LocalEsvVisuals.current
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(v.cardCorner))
            .background(palette.hudPillBg)
            .border(v.borderWidth, palette.glassBorder, RoundedCornerShape(v.cardCorner))
            .padding(horizontal = v.spacingLarge, vertical = v.spacingMedium),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(v.spacingCompact),
    ) {
        CircularProgressIndicator(
            color = palette.accent,
            trackColor = palette.trackBg,
            strokeWidth = 3.dp,
            modifier = Modifier.size(32.dp),
        )
        Text(text, style = esvCompactBodyStyle().copy(color = palette.onStage))
    }
}

@Composable
private fun CinemaFailedCard(
    message: String,
    palette: CinemaPlayerPalette,
    onRetry: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val v = LocalEsvVisuals.current
    Column(
        modifier = modifier
            .widthIn(max = 360.dp)
            .clip(RoundedCornerShape(v.cardCorner))
            .background(palette.sheetBg)
            .border(v.borderWidth, palette.error.copy(alpha = 0.4f), RoundedCornerShape(v.cardCorner))
            .padding(v.spacingLarge),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(v.spacingMedium),
    ) {
        Icon(EsvGlyphs.info, contentDescription = null, modifier = Modifier.size(28.dp), tint = palette.error)
        EsvText(message, style = v.bodyTextStyle, color = palette.sheetText)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
            EsvSecondaryButton(stringResource(R.string.player_back), onBack, modifier = Modifier.weight(1f))
            EsvButton(stringResource(R.string.player_retry), onRetry, modifier = Modifier.weight(1f))
        }
    }
}

@Composable
private fun CinemaWaitingOverlay(title: String, status: String, palette: CinemaPlayerPalette, onBack: () -> Unit) {
    val v = LocalEsvVisuals.current
    Box(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
        Row(
            Modifier.align(Alignment.TopStart).padding(v.spacingSmall),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(v.spacingSmall),
        ) {
            CinemaCircleIconButton(EsvGlyphs.chevronStart, stringResource(R.string.player_back), palette, onClick = onBack)
            Text(title, style = esvSubheadingStyle().copy(color = palette.onStage), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        CinemaCenterProgressPill(status, palette, Modifier.align(Alignment.Center))
    }
}

@Composable
private fun CinemaFallbackOverlay(
    title: String,
    message: String,
    palette: CinemaPlayerPalette,
    isError: Boolean,
    onBack: () -> Unit,
) {
    val v = LocalEsvVisuals.current
    Box(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().padding(v.spacingLarge)) {
        CinemaCircleIconButton(
            icon = EsvGlyphs.chevronStart,
            contentDescription = stringResource(R.string.player_back),
            palette = palette,
            onClick = onBack,
            modifier = Modifier.align(Alignment.TopStart),
        )
        Column(
            modifier = Modifier
                .align(Alignment.Center)
                .widthIn(max = 420.dp)
                .clip(RoundedCornerShape(v.cardCorner))
                .background(palette.sheetBg)
                .border(v.borderWidth, (if (isError) palette.error else palette.sheetBorder).copy(alpha = 0.4f), RoundedCornerShape(v.cardCorner))
                .padding(v.spacingLarge),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(v.spacingMedium),
        ) {
            EsvText(title, style = v.sectionTextStyle, color = palette.sheetText)
            EsvText(message, style = v.bodyTextStyle, color = if (isError) palette.error else palette.sheetMuted)
            EsvButton(stringResource(R.string.player_back), onBack, modifier = Modifier.fillMaxWidth())
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PlayerDetailsAndOptionsSheet(
    mediaInfo: PlaybackMediaInfo,
    videoWidth: Int,
    videoHeight: Int,
    durationMillis: Long,
    selectedSpeed: Float,
    aspectMode: PlayerAspectMode,
    loopMode: PlayerLoopMode,
    controlsEnabled: Boolean,
    palette: CinemaPlayerPalette,
    onSelectSpeed: (Float) -> Unit,
    onSelectAspect: (PlayerAspectMode) -> Unit,
    onCycleLoop: () -> Unit,
    onRestart: () -> Unit,
    onShare: (() -> Unit)?,
    onExport: (() -> Unit)?,
    onEdit: (() -> Unit)?,
    onDismiss: () -> Unit,
) {
    val v = LocalEsvVisuals.current
    val dismissInteraction = remember { MutableInteractionSource() }
    val blockInteraction = remember { MutableInteractionSource() }
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.scrimAnchor.copy(alpha = 0.56f))
            .clickable(interactionSource = dismissInteraction, indication = null, onClick = onDismiss),
    ) {
        val sheetMaxHeight = (maxHeight * 0.82f).coerceAtLeast(240.dp)
        EsvWindowLocale {
            Column(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .widthIn(max = 600.dp)
                    .heightIn(max = sheetMaxHeight)
                    .clip(RoundedCornerShape(topStart = v.sheetCorner, topEnd = v.sheetCorner))
                    .background(palette.sheetBg)
                    .clickable(interactionSource = blockInteraction, indication = null, onClick = {})
                    .navigationBarsPadding()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = v.spacingLarge, vertical = v.spacingMedium),
                verticalArrangement = Arrangement.spacedBy(v.spacingMedium),
            ) {
                Box(
                    Modifier
                        .align(Alignment.CenterHorizontally)
                        .width(38.dp)
                        .height(4.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(palette.sheetBorder.copy(alpha = 0.45f)),
                )
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    EsvText(
                        text = mediaInfo.title ?: stringResource(R.string.player_default_title),
                        style = v.sectionTextStyle,
                        color = palette.sheetText,
                        maxLines = 2,
                        modifier = Modifier.weight(1f),
                    )
                    Icon(
                        imageVector = EsvGlyphs.close,
                        contentDescription = stringResource(R.string.player_back),
                        tint = palette.sheetMuted,
                        modifier = Modifier
                            .size(48.dp)
                            .clip(CircleShape)
                            .clickable(role = Role.Button, onClick = onDismiss)
                            .padding(12.dp),
                    )
                }

                // Speed chips.
                Column(verticalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
                    EsvText(stringResource(R.string.player_sheet_options_heading), style = esvSubheadingStyle(), color = palette.sheetText)
                    EsvText(stringResource(R.string.player_speed_label), style = v.captionTextStyle, color = palette.sheetMuted)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(v.spacingSmall), verticalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
                        for (option in PLAYER_SPEED_OPTIONS) {
                            val selected = abs(selectedSpeed - option) < 0.01f
                            SheetSelectableChip(
                                text = PreviewSeekPolicy.formatSpeedMultiplier(option),
                                selected = selected,
                                enabled = controlsEnabled,
                                palette = palette,
                                onClick = { onSelectSpeed(option) },
                            )
                        }
                    }
                    EsvText(stringResource(R.string.player_aspect_label), style = v.captionTextStyle, color = palette.sheetMuted)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(v.spacingSmall), verticalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
                        for (mode in PlayerAspectMode.entries) {
                            SheetSelectableChip(
                                text = stringResource(aspectModeLabelRes(mode)),
                                selected = aspectMode == mode,
                                enabled = controlsEnabled,
                                palette = palette,
                                onClick = { onSelectAspect(mode) },
                            )
                        }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
                        SheetSelectableChip(
                            text = stringResource(loopModeLabelRes(loopMode)),
                            selected = loopMode != PlayerLoopMode.PLAY_ONCE,
                            enabled = controlsEnabled,
                            palette = palette,
                            onClick = onCycleLoop,
                            modifier = Modifier.weight(1f),
                        )
                        SheetSelectableChip(
                            text = stringResource(R.string.player_restart),
                            selected = false,
                            enabled = controlsEnabled,
                            palette = palette,
                            onClick = onRestart,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }

                if (onShare != null || onExport != null || onEdit != null) {
                    Column(verticalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
                        EsvText(stringResource(R.string.player_sheet_actions_heading), style = esvSubheadingStyle(), color = palette.sheetText)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
                            onShare?.let { action ->
                                SheetQuickActionCard(EsvGlyphs.share, stringResource(R.string.player_action_share), palette, action, Modifier.weight(1f))
                            }
                            onExport?.let { action ->
                                SheetQuickActionCard(EsvGlyphs.download, stringResource(R.string.player_action_export), palette, action, Modifier.weight(1f))
                            }
                            onEdit?.let { action ->
                                SheetQuickActionCard(EsvGlyphs.tools, stringResource(R.string.player_action_edit), palette, action, Modifier.weight(1f))
                            }
                        }
                    }
                }

                // Verified metadata rows.
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(v.cardCorner))
                        .background(palette.sheetElevated)
                        .border(v.borderWidth, palette.sheetBorder.copy(alpha = 0.25f), RoundedCornerShape(v.cardCorner))
                        .padding(v.spacingMedium),
                    verticalArrangement = Arrangement.spacedBy(v.spacingSmall),
                ) {
                    EsvText(stringResource(R.string.player_sheet_details_heading), style = esvSubheadingStyle(), color = palette.sheetText)
                    val resolvedW = videoWidth.takeIf { it > 0 } ?: mediaInfo.width
                    val resolvedH = videoHeight.takeIf { it > 0 } ?: mediaInfo.height
                    val unknown = stringResource(R.string.player_unknown_value)
                    SheetMetaRow(stringResource(R.string.player_meta_source), stringResource(sourceKindLabelRes(mediaInfo.sourceKind)), palette)
                    if (mediaInfo.playlistCount > 1) {
                        SheetMetaRow(
                            stringResource(R.string.player_meta_source),
                            stringResource(R.string.player_meta_playlist, mediaInfo.playlistIndex + 1, mediaInfo.playlistCount),
                            palette,
                            overrideLabel = "-",
                            hideLabel = true,
                        )
                    }
                    SheetMetaRow(
                        stringResource(R.string.player_meta_resolution),
                        if (resolvedW != null && resolvedH != null) saveResolutionText(resolvedW, resolvedH) else unknown,
                        palette,
                    )
                    SheetMetaRow(
                        stringResource(R.string.player_meta_duration),
                        if (durationMillis > 0L) PreviewSeekPolicy.formatTimestamp(durationMillis) else unknown,
                        palette,
                    )
                    SheetMetaRow(
                        stringResource(R.string.player_meta_size),
                        mediaInfo.sizeBytes?.let { saveSizeText(it) } ?: unknown,
                        palette,
                    )
                    mediaInfo.audioTrackCount?.let { count ->
                        val audioText = if (count <= 0) stringResource(R.string.player_audio_none)
                        else stringResource(R.string.player_audio_count, count)
                        SheetMetaRow(stringResource(R.string.player_meta_audio), audioText, palette)
                    }
                    mediaInfo.createdAtMillis?.let { millis ->
                        val locale = currentComposeLocale()
                        val dateStr = com.easysavevideo.app.theme.formatEsvDateTime(millis, com.easysavevideo.app.theme.LocalEsvDateFormat.current, locale)
                        SheetMetaRow(stringResource(R.string.player_meta_date), dateStr, palette)
                    }
                }

                // Compact read-only guarantee pill.
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(v.corner))
                        .background(palette.sheetAccent.copy(alpha = 0.10f))
                        .border(v.borderWidth, palette.sheetAccent.copy(alpha = 0.25f), RoundedCornerShape(v.corner))
                        .padding(horizontal = v.spacingCompact, vertical = v.spacingSmall),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(v.spacingSmall),
                ) {
                    Icon(EsvGlyphs.shield, contentDescription = null, modifier = Modifier.size(16.dp), tint = palette.sheetAccent)
                    EsvText(stringResource(R.string.player_readonly_chip), style = v.captionTextStyle, color = palette.sheetMuted)
                }
            }
        }
    }
}

@Composable
private fun SheetSelectableChip(
    text: String,
    selected: Boolean,
    enabled: Boolean,
    palette: CinemaPlayerPalette,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val v = LocalEsvVisuals.current
    Box(
        modifier = modifier
            .sizeIn(minWidth = 56.dp, minHeight = 48.dp)
            .clip(RoundedCornerShape(v.corner))
            .background(if (selected) palette.sheetAccent else palette.sheetElevated)
            .border(
                v.borderWidth,
                if (selected) palette.sheetAccent else palette.sheetBorder.copy(alpha = 0.30f),
                RoundedCornerShape(v.corner),
            )
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = v.spacingMedium, vertical = v.spacingCompact),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            style = esvChipStyle().copy(
                color = when {
                    !enabled -> palette.sheetMuted
                    selected -> palette.sheetOnAccent
                    else -> palette.sheetText
                },
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            ),
            maxLines = 1,
        )
    }
}

@Composable
private fun SheetQuickActionCard(
    icon: ImageVector,
    label: String,
    palette: CinemaPlayerPalette,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val v = LocalEsvVisuals.current
    Column(
        modifier = modifier
            .sizeIn(minHeight = 64.dp)
            .clip(RoundedCornerShape(v.corner))
            .background(palette.sheetElevated)
            .border(v.borderWidth, palette.sheetBorder.copy(alpha = 0.28f), RoundedCornerShape(v.corner))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(vertical = v.spacingSmall, horizontal = v.spacingSmall),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(v.spacingExtraSmall),
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp), tint = palette.sheetAccent)
        EsvText(label, style = v.captionTextStyle, color = palette.sheetText, maxLines = 1)
    }
}

@Composable
private fun SheetMetaRow(
    label: String,
    value: String,
    palette: CinemaPlayerPalette,
    overrideLabel: String? = null,
    hideLabel: Boolean = false,
) {
    val v = LocalEsvVisuals.current
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        if (!hideLabel) {
            EsvText(overrideLabel ?: label, style = v.captionTextStyle, color = palette.sheetMuted, modifier = Modifier.weight(1f))
        } else {
            Spacer(Modifier.weight(1f))
        }
        EsvText(value, style = esvCompactBodyStyle(), color = palette.sheetText)
    }
}

/** Compact inline preview for EditorScreen: crisp modern player box without full-screen chrome. */
@Composable
internal fun CompactInlineVideoPlayer(
    identity: Any,
    isForeground: Boolean,
    openPublishedMedia: () -> FileInputStream,
    onReleaseUnconfirmed: () -> Unit,
) {
    val v = LocalEsvVisuals.current
    val palette = rememberCinemaPalette(v)
    val context = LocalContext.current

    if (!isForeground) {
        EsvText(stringResource(R.string.prev7_backgrounded), style = v.captionTextStyle, color = v.colors.muted)
        return
    }

    var admitted by remember(identity) { mutableStateOf(false) }
    var fenced by remember(identity) { mutableStateOf(false) }
    LaunchedEffect(identity) {
        admitted = false
        fenced = false
        while (OrdinaryMediaNativeResources.isOccupied && !OrdinaryMediaNativeResources.requiresRestart) delay(50)
        fenced = OrdinaryMediaNativeResources.requiresRestart
        admitted = !fenced
    }

    when {
        fenced -> EsvText(stringResource(R.string.prev7_fenced), color = v.colors.error, style = v.captionTextStyle)
        !admitted -> EsvText(stringResource(R.string.prev7_waiting), style = v.captionTextStyle, color = v.colors.muted)
        else -> {
            var playback by remember(identity) { mutableStateOf(PreviewPlayback.OPENING) }
            var aspectRatio by remember(identity) { mutableFloatStateOf(16f / 9f) }
            var positionMillis by remember(identity) { mutableLongStateOf(0L) }
            var durationMillis by remember(identity) { mutableLongStateOf(0L) }
            var muted by remember(identity) { mutableStateOf(false) }
            var speedIndex by remember(identity) { mutableIntStateOf(2) } // 1.0x
            var scrubOverride by remember(identity) { mutableStateOf<Long?>(null) }
            var releaseUnconfirmed by remember(identity) { mutableStateOf(false) }
            val currentReleaseFailure by rememberUpdatedState(onReleaseUnconfirmed)
            val session = remember(identity) {
                PublishedPreviewSession(
                    openPublishedMedia = openPublishedMedia,
                    onState = { playback = it },
                    onSize = { w, h -> if (w > 0 && h > 0) aspectRatio = w.toFloat() / h.toFloat() },
                    onReleaseUnconfirmed = { releaseUnconfirmed = true; currentReleaseFailure() },
                    onProgress = { pos, dur ->
                        if (dur > 0L) durationMillis = dur
                        if (scrubOverride == null) positionMillis = pos
                    },
                    autoPlayOnPrepared = false,
                    appContext = context.applicationContext,
                )
            }
            DisposableEffect(session) { onDispose { session.close() } }
            LaunchedEffect(playback) {
                if (playback == PreviewPlayback.PLAYING) {
                    while (true) {
                        session.pollPosition()
                        delay(250L)
                    }
                }
            }

            val interactiveReady = playback in setOf(
                PreviewPlayback.READY,
                PreviewPlayback.PLAYING,
                PreviewPlayback.PAUSED,
                PreviewPlayback.ENDED,
            )
            val displayedPos = scrubOverride ?: positionMillis
            val maxVideoHeight = minOf(220.dp, LocalConfiguration.current.screenHeightDp.dp * 0.34f)
            val ratio = aspectRatio.coerceIn(0.25f, 4f)

            Column(verticalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
                BoxWithConstraints(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = maxVideoHeight)
                        .clip(RoundedCornerShape(v.cardCorner))
                        .background(palette.stageBg)
                        .border(v.borderWidth, palette.glassBorder, RoundedCornerShape(v.cardCorner)),
                    contentAlignment = Alignment.Center,
                ) {
                    val frameWidth = minOf(maxWidth, maxVideoHeight * ratio)
                    val frameHeight = frameWidth / ratio
                    AndroidView(
                        factory = { ctx ->
                            TextureView(ctx).apply {
                                isOpaque = true
                                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                                    override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                                        session.attachSurface(Surface(st))
                                    }
                                    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) = Unit
                                    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                                        session.close()
                                        return true
                                    }
                                    override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
                                }
                            }
                        },
                        modifier = Modifier.size(frameWidth, frameHeight),
                    )
                    if (playback == PreviewPlayback.OPENING) {
                        CircularProgressIndicator(color = palette.accent, modifier = Modifier.size(28.dp))
                    } else if (interactiveReady) {
                        Box(
                            modifier = Modifier
                                .size(52.dp)
                                .clip(CircleShape)
                                .background(palette.hudPillBg.copy(alpha = if (playback == PreviewPlayback.PLAYING) 0.45f else 0.88f))
                                .border(v.borderWidth, palette.glassBorder, CircleShape)
                                .clickable(role = Role.Button) {
                                    if (playback == PreviewPlayback.PLAYING) session.pause() else session.play()
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = if (playback == PreviewPlayback.PLAYING) EsvGlyphs.pause else EsvGlyphs.play,
                                contentDescription = stringResource(if (playback == PreviewPlayback.PLAYING) R.string.player_pause else R.string.player_play),
                                modifier = Modifier.size(24.dp),
                                tint = palette.accent,
                            )
                        }
                    }
                }

                // Slim scrub bar & compact quick strip inside inline container.
                if (durationMillis > 0L) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(v.corner))
                            .background(palette.stageBg)
                            .padding(horizontal = v.spacingSmall),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(v.spacingSmall),
                    ) {
                        Text(
                            text = PreviewSeekPolicy.formatTimestamp(displayedPos),
                            style = v.captionTextStyle.copy(color = palette.onStage, fontFeatureSettings = "tnum"),
                        )
                        VideoScrubBar(
                            fraction = PreviewSeekPolicy.fraction(displayedPos, durationMillis),
                            enabled = interactiveReady,
                            palette = palette,
                            contentDescription = stringResource(R.string.player_seek_bar_cd),
                            onScrubChanged = { nextFraction, dragging, finished ->
                                val target = PreviewSeekPolicy.fromFraction(nextFraction, durationMillis)
                                if (finished) {
                                    scrubOverride = null
                                    positionMillis = target
                                    session.seekTo(target, exact = true)
                                } else if (dragging) {
                                    scrubOverride = target
                                    positionMillis = target
                                }
                            },
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = PreviewSeekPolicy.formatTimestamp(durationMillis),
                            style = v.captionTextStyle.copy(color = palette.onStageMuted, fontFeatureSettings = "tnum"),
                        )
                    }
                }

                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(v.spacingExtraSmall),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    EsvSecondaryButton(
                        text = stringResource(if (playback == PreviewPlayback.PLAYING) R.string.prev7_pause else R.string.prev7_play),
                        onClick = { if (playback == PreviewPlayback.PLAYING) session.pause() else session.play() },
                        enabled = interactiveReady,
                    )
                    EsvSecondaryButton(stringResource(R.string.prev7_back15), { session.seekBy(-15_000) }, enabled = interactiveReady)
                    EsvSecondaryButton(stringResource(R.string.prev7_forward15), { session.seekBy(15_000) }, enabled = interactiveReady)
                    EsvSecondaryButton(
                        text = PreviewSeekPolicy.formatSpeedMultiplier(PLAYER_SPEED_OPTIONS[speedIndex]),
                        onClick = {
                            speedIndex = (speedIndex + 1) % PLAYER_SPEED_OPTIONS.size
                            session.setSpeed(PLAYER_SPEED_OPTIONS[speedIndex])
                        },
                        enabled = interactiveReady,
                    )
                    EsvSecondaryButton(
                        text = stringResource(if (muted) R.string.player_unmute else R.string.player_mute),
                        onClick = {
                            muted = !muted
                            session.setMuted(muted)
                        },
                        enabled = interactiveReady,
                    )
                    EsvSecondaryButton(stringResource(R.string.prev7_restart), session::restart, enabled = interactiveReady)
                }

                if (releaseUnconfirmed) {
                    EsvText(stringResource(R.string.prev7_release_unconfirmed), color = v.colors.error, style = v.captionTextStyle)
                } else if (playback == PreviewPlayback.FAILED) {
                    EsvText(stringResource(R.string.prev7_failed), color = v.colors.error, style = v.captionTextStyle)
                }
            }
        }
    }
}

@Composable
private fun RotatableCinemaLayout(
    rotated: Boolean,
    rotationDegrees: Float = 90f,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Layout(content = content, modifier = modifier) { measurables, constraints ->
        val width = constraints.maxWidth
        val height = constraints.maxHeight
        val childConstraints = if (rotated) {
            Constraints.fixed(width = height, height = width)
        } else {
            Constraints.fixed(width = width, height = height)
        }
        val placeables = measurables.map { it.measure(childConstraints) }
        layout(width, height) {
            placeables.forEach { placeable ->
                if (rotated) {
                    val cx = (width - placeable.width) / 2
                    val cy = (height - placeable.height) / 2
                    placeable.placeWithLayer(cx, cy) {
                        rotationZ = rotationDegrees
                    }
                } else {
                    placeable.placeRelative(0, 0)
                }
            }
        }
    }
}

@Composable
private fun buildPlayerSubtitle(
    mediaInfo: PlaybackMediaInfo,
    videoWidth: Int,
    videoHeight: Int,
    durationMillis: Long,
): String {
    val parts = mutableListOf<String>()
    parts += stringResource(sourceKindLabelRes(mediaInfo.sourceKind))
    val w = videoWidth.takeIf { it > 0 } ?: mediaInfo.width
    val h = videoHeight.takeIf { it > 0 } ?: mediaInfo.height
    if (w != null && h != null) {
        parts += saveResolutionText(w, h)
    }
    mediaInfo.sizeBytes?.let { parts += saveSizeText(it) }
    if (durationMillis > 0L) {
        parts += PreviewSeekPolicy.formatTimestamp(durationMillis)
    }
    if (mediaInfo.playlistCount > 1) {
        parts += stringResource(R.string.player_meta_playlist, mediaInfo.playlistIndex + 1, mediaInfo.playlistCount)
    }
    return parts.joinToString(" · ")
}

private fun aspectModeLabelRes(mode: PlayerAspectMode): Int = when (mode) {
    PlayerAspectMode.FIT -> R.string.player_aspect_fit
    PlayerAspectMode.FILL -> R.string.player_aspect_fill
    PlayerAspectMode.WIDE_16_9 -> R.string.player_aspect_wide
}

private fun sourceKindLabelRes(kind: PlaybackSourceKind): Int = when (kind) {
    PlaybackSourceKind.DIRECT_DOWNLOAD -> R.string.player_source_direct
    PlaybackSourceKind.STREAM_DOWNLOAD -> R.string.player_source_stream
    PlaybackSourceKind.RECORDING -> R.string.player_source_record
    PlaybackSourceKind.LIBRARY -> R.string.player_source_library
}

@Composable
private fun currentComposeLocale(): Locale = LocalConfiguration.current.locales.let {
    if (it.isEmpty) Locale.ROOT else it[0]
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

private fun currentWindowBrightness(activity: Activity?): Float {
    val explicit = activity?.window?.attributes?.screenBrightness ?: -1f
    return if (explicit in 0f..1f) explicit else 0.5f
}

private fun applyWindowBrightness(activity: Activity?, level: Float) {
    val window = activity?.window ?: return
    val lp = window.attributes
    lp.screenBrightness = level.coerceIn(0.02f, 1.0f)
    window.attributes = lp
}

private fun currentStreamVolumeFraction(manager: AudioManager?): Float {
    if (manager == null) return 0.5f
    val max = manager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
    val current = manager.getStreamVolume(AudioManager.STREAM_MUSIC)
    return (current.toFloat() / max.toFloat()).coerceIn(0f, 1f)
}

private fun applyStreamVolumeFraction(manager: AudioManager?, level: Float) {
    if (manager == null) return
    val max = manager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
    val target = (level.coerceIn(0f, 1f) * max.toFloat()).roundToInt().coerceIn(0, max)
    runCatching { manager.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0) }
}
