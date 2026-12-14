package com.anigooli.player

import android.app.PictureInPictureParams
import android.content.Context
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.provider.Settings
import android.util.Rational
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.net.toUri
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.FileDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.upstream.DefaultAllocator
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import androidx.media3.ui.PlayerView
import com.anigooli.core.logging.AppLog
import com.anigooli.core.logging.MemoryTelemetry
import com.anigooli.downloads.BufferedRange
import com.anigooli.streaming.AudioTrack
import com.anigooli.streaming.StreamSource
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.delay
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt

private const val TAG = "PlayerActivity"
private const val SEEK_DRAG_WINDOW_MS = 90_000f
private const val DOUBLE_TAP_SEEK_MS = 10_000L
private const val CONTROLS_AUTO_HIDE_MS = 3_500L
private const val POSITION_POLL_MS = 100L
private const val UPDATE_ACTIVE_POS_EVERY_TICKS = 10
private const val SAVE_PROGRESS_EVERY_TICKS = 50
private const val HEARTBEAT_EVERY_TICKS = 600
private const val PIP_RATIO_NUM = 16
private const val PIP_RATIO_DEN = 9
private const val MIN_ONLINE_BUFFER_MS = 10_000
private const val MAX_ONLINE_BUFFER_CAP_MS = 45_000
private const val MIN_LOCAL_BUFFER_MS = 2_000
private const val MAX_LOCAL_BUFFER_MS = 10_000
private const val LOCAL_PLAYBACK_START_MS = 250
private const val LOCAL_PLAYBACK_REBUFFER_MS = 500
private const val LOCAL_TARGET_BUFFER_BYTES = 16 * 1024 * 1024
private const val LOCAL_TS_SEARCH_BYTES = 2 * 1024 * 1024
private const val LOCAL_STALL_TIMEOUT_MS = 3_000L
private const val MAX_LOCAL_RECOVERY_ATTEMPTS = 2
private const val ONLINE_STALL_TIMEOUT_MS = 12_000L
private const val ONLINE_STALL_POLL_STEP_MS = 1_000L
private const val STALL_ADVANCE_THRESHOLD_MS = 200L
private const val BYTES_PER_KB = 1024
private const val REBUFFER_MIN_MS = 1_000
private const val REBUFFER_AFTER_SEEK_MS = 1_500
private const val END_OF_EPISODE_GUARD_MS = 2_000L
private const val FAST_FORWARD_HOLD_SPEED = 2.0f
private const val HALF_SCREEN_RATIO = 0.5f
private const val MAX_PINCH_ZOOM = 2.5f
private const val MIN_PINCH_ZOOM = 1.0f
private const val PERCENT_MAX = 100
private const val MAX_SYSTEM_BRIGHTNESS = 255f
private const val DEFAULT_SYSTEM_BRIGHTNESS = 128
private const val MIN_LOCAL_SEEK_RESUME_GAP_MS = 2_000L
private const val MIN_SPEED_FLOOR = 0.25f
private const val BANNER_CLEAR_DELAY_MS = 2_200L
private const val TAP_PILL_CLEAR_DELAY_MS = 900L
private const val MAX_POLL_ELAPSED_MULTIPLIER = 3L
private const val MS_PER_SECOND = 1000L
private const val SECONDS_PER_MINUTE = 60L
private const val SECONDS_PER_HOUR = 3600L
private const val MAX_IMPORT_SUB_BYTES = 10 * 1024 * 1024
private val SPEED_OPTIONS = listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f)

private enum class GestureHudType { SEEK, VOLUME, BRIGHTNESS, SPEED }

/**
 * Fullscreen landscape Media3 gesture player supporting touch-drag seek/volume/brightness,
 * double-tap ±10s, long-press 2x speed, pinch-zoom, quality selection, per-anime JP/Dub + Subtitles,
 * seek-aware disk pre-buffer timeline ranges, automatic same-quality multi-source failover,
 * resilient offline downloaded playback (zero pre-buffer), PiP, and External MPV launch.
 */
@AndroidEntryPoint(ComponentActivity::class)
class PlayerActivity : Hilt_PlayerActivity() {

    private val viewModel: PlayerViewModel by viewModels()
    private var initialBrightness: Float = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
    private var isInPipModeState = mutableStateOf(false)
    private var isPlaybackActiveForPip: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        hideSystemBars()
        initialBrightness = window.attributes.screenBrightness
        AppLog.i(
            TAG,
            "onCreate ${MemoryTelemetry.formatMemorySummary(this, viewModel.preBufferManager.getCacheSizeBytes())}",
        )

        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                val state by viewModel.uiState.collectAsStateWithLifecycle()
                PlayerScreen(
                    state = state,
                    isInPipMode = isInPipModeState.value,
                    viewModel = viewModel,
                    onAdjustBrightness = ::setWindowBrightness,
                    onEnterPip = ::enterPip,
                    onPlaybackActiveForPipChanged = { active -> isPlaybackActiveForPip = active },
                    onBack = {
                        AppLog.i(TAG, "User pressed Back exit")
                        finish()
                    },
                )
            }
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (
            PlayerLifecyclePolicy.shouldEnterPipOnUserLeave(
                isFinishing = isFinishing,
                isInPipMode = isInPictureInPictureMode,
                isPlaybackActive = isPlaybackActiveForPip,
            )
        ) {
            enterPip()
        }
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: android.content.res.Configuration,
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        isInPipModeState.value = isInPictureInPictureMode
        AppLog.i(TAG, "PiP mode changed -> $isInPictureInPictureMode")
    }

    override fun onDestroy() {
        AppLog.i(
            TAG,
            "onDestroy ${MemoryTelemetry.formatMemorySummary(this, viewModel.preBufferManager.getCacheSizeBytes())}",
        )
        setWindowBrightness(initialBrightness)
        super.onDestroy()
    }

    private fun hideSystemBars() {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    private fun setWindowBrightness(brightness: Float) {
        val lp = window.attributes
        lp.screenBrightness = brightness
        window.attributes = lp
    }

    private fun enterPip() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !isInPictureInPictureMode) {
            AppLog.i(TAG, "Entering Picture-in-Picture mode")
            val params = PictureInPictureParams.Builder()
                .setAspectRatio(Rational(PIP_RATIO_NUM, PIP_RATIO_DEN))
                .build()
            runCatching { enterPictureInPictureMode(params) }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
@Suppress("LongMethod", "CognitiveComplexMethod", "CyclomaticComplexMethod")
private fun PlayerScreen(
    state: PlayerUiState,
    isInPipMode: Boolean,
    viewModel: PlayerViewModel,
    onAdjustBrightness: (Float) -> Unit,
    onEnterPip: () -> Unit,
    onPlaybackActiveForPipChanged: (Boolean) -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val activity = context as? ComponentActivity
    val lifecycleOwner = LocalLifecycleOwner.current
    val audioManager = remember { context.getSystemService(Context.AUDIO_SERVICE) as AudioManager }
    val maxVolume = remember { audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1) }

    val latestState by rememberUpdatedState(state)

    val eventLogger = remember {
        PlayerEventLogger(
            context = context,
            slotProvider = { latestState.activeSlotKey },
            isLocalProvider = { latestState.isLocalFile },
            preBufferBytesProvider = { viewModel.preBufferManager.getCacheSizeBytes() },
        )
    }

    val exoPlayer = remember(state.isLocalFile) {
        buildConfiguredExoPlayer(
            context = context,
            isLocalFile = state.isLocalFile,
            onlineRamMb = viewModel.preBufferManager.recommendedRamBufferMb(),
        )
    }

    var isPlaying by remember { mutableStateOf(false) }
    var hasStoppedForExit by remember(exoPlayer) { mutableStateOf(false) }
    var isBuffering by remember { mutableStateOf(true) }
    var currentPosMs by remember { mutableLongStateOf(0L) }
    var durationMs by remember { mutableLongStateOf(0L) }
    var bufferedPosMs by remember { mutableLongStateOf(0L) }
    var pendingActiveWatchMs by remember { mutableLongStateOf(0L) }
    var showControls by remember { mutableStateOf(true) }
    var isLocked by remember { mutableStateOf(false) }
    var pinchScale by remember { mutableFloatStateOf(1f) }

    var showQualitySheet by remember { mutableStateOf(false) }
    var showSubtitleSheet by remember { mutableStateOf(false) }
    var showSpeedSheet by remember { mutableStateOf(false) }
    var showSubtitleStylePanel by remember { mutableStateOf(false) }
    var showDownloadSheet by remember { mutableStateOf(false) }

    val subtitleImportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val resolver = context.contentResolver
        val displayName = runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        }.getOrNull() ?: uri.lastPathSegment ?: "Imported.srt"
        val bytes = runCatching {
            resolver.openInputStream(uri)?.use { stream ->
                val raw = stream.readBytes()
                if (raw.size > MAX_IMPORT_SUB_BYTES) null else raw
            }
        }.getOrNull()
        if (bytes != null) {
            eventLogger.logUiAction("import_subtitle", displayName)
            viewModel.importLocalSubtitle(displayName, bytes)
            showSubtitleSheet = false
        } else {
            Toast.makeText(context, "Unable to read subtitle file", Toast.LENGTH_SHORT).show()
        }
    }

    var activeHud by remember { mutableStateOf<GestureHudType?>(null) }
    var seekPreviewMs by remember { mutableLongStateOf(0L) }
    var seekDeltaMs by remember { mutableLongStateOf(0L) }
    var volumeLevel by remember {
        mutableFloatStateOf(audioManager.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / maxVolume)
    }
    var brightnessLevel by remember {
        val winBright = (context as? ComponentActivity)?.window?.attributes?.screenBrightness ?: -1f
        val initial = if (winBright in 0f..1f) {
            winBright
        } else {
            runCatching {
                Settings.System.getInt(
                    context.contentResolver,
                    Settings.System.SCREEN_BRIGHTNESS,
                    DEFAULT_SYSTEM_BRIGHTNESS,
                ) / MAX_SYSTEM_BRIGHTNESS
            }.getOrDefault(HALF_SCREEN_RATIO).coerceIn(0.01f, 1f)
        }
        mutableFloatStateOf(initial)
    }
    var tapIndicatorText by remember { mutableStateOf<String?>(null) }
    var viewportSize by remember { mutableStateOf(IntSize(1, 1)) }
    var playerErrorText by remember { mutableStateOf<String?>(null) }
    var offlineCachedOnly by remember { mutableStateOf(false) }
    var knownDurationMs by remember { mutableLongStateOf(0L) }
    var pendingOfflineSeekMs by remember { mutableStateOf<Long?>(null) }
    var hasCheckedInitialEnd by remember { mutableStateOf(false) }
    var localRecoveryAttempt by remember { mutableIntStateOf(0) }
    var retryNonce by remember { mutableIntStateOf(0) }

    val latestTotalDurMs by rememberUpdatedState(maxOf(durationMs, knownDurationMs).coerceAtLeast(0L))

    LaunchedEffect(state.preBufferState.totalDurationMs, state.isLocalFile) {
        if (!state.isLocalFile) {
            val d = state.preBufferState.totalDurationMs
            if (d > knownDurationMs) knownDurationMs = d
        }
    }

    fun saveProgressNow() {
        val pos = exoPlayer.currentPosition.coerceAtLeast(currentPosMs)
        if (hasCheckedInitialEnd || pos > 0L) {
            viewModel.savePlaybackProgress(
                positionMs = pos,
                durationMs = maxOf(exoPlayer.duration.coerceAtLeast(0L), knownDurationMs),
                activeWatchDeltaMs = pendingActiveWatchMs,
            )
            pendingActiveWatchMs = 0L
        }
    }

    fun stopPlayerForExit() {
        if (hasStoppedForExit) {
            return
        }
        hasStoppedForExit = true
        saveProgressNow()
        exoPlayer.playWhenReady = false
        exoPlayer.pause()
        exoPlayer.stop()
        isPlaying = false
        onPlaybackActiveForPipChanged(false)
    }

    fun canAutoStartNow(): Boolean = !hasStoppedForExit && PlayerLifecyclePolicy.canAutoStartPlayback(
        lifecycleState = lifecycleOwner.lifecycle.currentState,
        isFinishing = activity?.isFinishing == true,
    )

    BackHandler {
        if (showSubtitleStylePanel) {
            showSubtitleStylePanel = false
        } else {
            stopPlayerForExit()
            onBack()
        }
    }

    DisposableEffect(lifecycleOwner, exoPlayer) {
        val observer = LifecycleEventObserver { _, event ->
            val finishing = activity?.isFinishing == true
            when (PlayerLifecyclePolicy.actionForEvent(event, finishing)) {
                LifecyclePlaybackAction.STOP -> {
                    AppLog.i(TAG, "Lifecycle $event (finishing=$finishing) -> stopping playback")
                    stopPlayerForExit()
                }
                LifecyclePlaybackAction.PAUSE -> {
                    if (!hasStoppedForExit) {
                        AppLog.i(TAG, "Lifecycle $event -> pausing playback (player not visible)")
                        saveProgressNow()
                        exoPlayer.playWhenReady = false
                        exoPlayer.pause()
                        isPlaying = false
                        onPlaybackActiveForPipChanged(false)
                    }
                }
                LifecyclePlaybackAction.NONE -> {
                    if (event == Lifecycle.Event.ON_RESUME && !finishing) {
                        viewModel.ensurePreBufferRunning()
                    }
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    fun maxOfflineSeekMs(): Long {
        val total = maxOf(durationMs, knownDurationMs)
        val frac = latestState.preBufferState.progressFraction
        if (latestState.isLocalFile || !offlineCachedOnly || frac >= 0.999f) {
            return total.coerceAtLeast(0L)
        }
        val playerDur = exoPlayer.duration.takeIf { it > 0L }
        val limitByFrac = if (total > 0L && frac > 0f) (total * frac).toLong() else Long.MAX_VALUE
        val bounded = when {
            playerDur != null && total > playerDur -> minOf(playerDur, limitByFrac)
            playerDur != null -> playerDur
            limitByFrac < Long.MAX_VALUE -> limitByFrac
            else -> 0L
        }
        return (bounded - REBUFFER_MIN_MS.toLong()).coerceAtLeast(0L)
    }

    fun seekSafely(targetMs: Long, sourceTag: String = "seek") {
        val total = maxOf(durationMs, knownDurationMs).coerceAtLeast(0L)
        val clamped = if (
            !latestState.isLocalFile &&
            offlineCachedOnly &&
            latestState.preBufferState.progressFraction < 0.999f
        ) {
            val limit = maxOfflineSeekMs()
            if (targetMs > limit) {
                val pct = (latestState.preBufferState.progressFraction * PERCENT_MAX).toInt()
                tapIndicatorText = "Only $pct% pre-buffered offline"
                limit
            } else {
                targetMs.coerceAtLeast(0L)
            }
        } else if (total > 0L) {
            targetMs.coerceIn(0L, total)
        } else {
            targetMs.coerceAtLeast(0L)
        }
        eventLogger.logUiAction(sourceTag, "target=${clamped}ms")
        viewModel.onUserSeek(clamped)

        val wasEnded = exoPlayer.playbackState == Player.STATE_ENDED
        if (exoPlayer.playbackState == Player.STATE_IDLE || playerErrorText != null) {
            playerErrorText = null
            exoPlayer.seekTo(clamped)
            exoPlayer.prepare()
            exoPlayer.playWhenReady = canAutoStartNow()
        } else {
            exoPlayer.seekTo(clamped)
            if (wasEnded) {
                exoPlayer.playWhenReady = canAutoStartNow()
            }
        }
        currentPosMs = clamped
    }

    // Wire player lifecycle, listener, and AnalyticsListener
    DisposableEffect(exoPlayer) {
        exoPlayer.addAnalyticsListener(eventLogger)
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
                onPlaybackActiveForPipChanged(exoPlayer.playWhenReady && !hasStoppedForExit)
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                onPlaybackActiveForPipChanged(playWhenReady && !hasStoppedForExit)
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                val nowBuffering = playbackState == Player.STATE_BUFFERING
                isBuffering = nowBuffering
                if (playbackState == Player.STATE_READY) {
                    hasCheckedInitialEnd = true
                    playerErrorText = null
                    val d = exoPlayer.duration.coerceAtLeast(0L)
                    durationMs = d
                    if (d > knownDurationMs) knownDurationMs = d
                    if (latestState.isLocalFile &&
                        localRecoveryAttempt == 1 &&
                        latestState.targetSeekPositionMs > MIN_LOCAL_SEEK_RESUME_GAP_MS &&
                        d > latestState.targetSeekPositionMs + END_OF_EPISODE_GUARD_MS &&
                        exoPlayer.currentPosition < MIN_LOCAL_SEEK_RESUME_GAP_MS
                    ) {
                        exoPlayer.seekTo(latestState.targetSeekPositionMs)
                        currentPosMs = latestState.targetSeekPositionMs
                    }
                    if (!latestState.isLocalFile && offlineCachedOnly && d > 0L && exoPlayer.currentPosition >= d) {
                        val safePos = (d - END_OF_EPISODE_GUARD_MS).coerceAtLeast(0L)
                        exoPlayer.seekTo(safePos)
                        currentPosMs = safePos
                    }
                } else if (playbackState == Player.STATE_ENDED) {
                    if (!hasCheckedInitialEnd && latestState.targetSeekPositionMs > 0L) {
                        hasCheckedInitialEnd = true
                        exoPlayer.seekTo(0L)
                        exoPlayer.playWhenReady = canAutoStartNow()
                        currentPosMs = 0L
                    } else if (
                        !latestState.isLocalFile &&
                        offlineCachedOnly &&
                        latestState.preBufferState.progressFraction < 0.999f
                    ) {
                        val pct = (latestState.preBufferState.progressFraction * PERCENT_MAX).toInt()
                        tapIndicatorText = "Reached $pct% pre-buffered limit (offline)"
                    }
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                isBuffering = false
                val activePos = exoPlayer.currentPosition.coerceAtLeast(currentPosMs)
                if (!latestState.isLocalFile) {
                    val isNetworkErr = isRecoverableStreamError(error)
                    val hasCachedData = latestState.preBufferState.bufferedBytes > 0L ||
                        viewModel.preBufferManager.hasCachedDataForSlot(latestState.activeSlotKey)
                    if (isNetworkErr && !latestState.areSameQualitySourcesExhausted && !offlineCachedOnly) {
                        tapIndicatorText = "Switching source..."
                        playerErrorText = null
                        viewModel.tryFailoverSource(activePos, error.errorCodeName)
                        return
                    }
                    if (isNetworkErr && hasCachedData) {
                        if (!offlineCachedOnly) {
                            val resumePos = if (activePos > 0L) activePos else latestState.targetSeekPositionMs
                            val limit = maxOfflineSeekMs()
                            pendingOfflineSeekMs = if (limit > 0L) resumePos.coerceAtMost(limit) else resumePos
                            offlineCachedOnly = true
                            playerErrorText = null
                            tapIndicatorText = "Offline • Playing pre-buffered section"
                        } else {
                            playerErrorText = null
                            tapIndicatorText = "Pre-buffered section ended"
                        }
                        return
                    }
                } else if (localRecoveryAttempt < MAX_LOCAL_RECOVERY_ATTEMPTS) {
                    eventLogger.logUiAction("local_error_recover", "attempt=${localRecoveryAttempt + 1}")
                    localRecoveryAttempt++
                    return
                }
                playerErrorText = error.localizedMessage ?: "Playback failed (${error.errorCodeName})"
            }
        }
        exoPlayer.addListener(listener)
        onDispose {
            if (!hasStoppedForExit) {
                saveProgressNow()
            }
            onPlaybackActiveForPipChanged(false)
            exoPlayer.removeListener(listener)
            exoPlayer.removeAnalyticsListener(eventLogger)
            exoPlayer.release()
        }
    }

    // Reset transient playback tracking when stream/file/launch changes
    LaunchedEffect(state.selectedSource, state.localVideoPath, state.isLocalFile, state.launchId) {
        offlineCachedOnly = false
        hasCheckedInitialEnd = false
        localRecoveryAttempt = 0
        durationMs = 0L
        currentPosMs = 0L
        bufferedPosMs = 0L
        isBuffering = true
        playerErrorText = null
        knownDurationMs = if (state.isLocalFile) {
            0L
        } else {
            state.preBufferState.totalDurationMs.coerceAtLeast(0L)
        }
        pendingOfflineSeekMs = null
    }

    // Prepare media source whenever stream source, local file, recovery attempt, or retry changes
    LaunchedEffect(
        state.selectedSource,
        state.localVideoPath,
        state.isLocalFile,
        state.launchId,
        offlineCachedOnly,
        localRecoveryAttempt,
        retryNonce,
    ) {
        if (hasStoppedForExit || activity?.isFinishing == true) {
            return@LaunchedEffect
        }
        playerErrorText = null
        if (state.isLocalFile) {
            val path = state.localVideoPath ?: return@LaunchedEffect
            val localFile = File(path)
            if (!localFile.exists() || localFile.length() == 0L) {
                isBuffering = false
                playerErrorText = "Downloaded video file not found"
                return@LaunchedEffect
            }
            val finalSource = buildLocalMediaSource(localFile, path, localRecoveryAttempt)
            val startPosMs = if (localRecoveryAttempt == 0) {
                state.targetSeekPositionMs.coerceAtLeast(0L)
            } else {
                0L
            }
            if (startPosMs > 0L) {
                exoPlayer.setMediaSource(finalSource, startPosMs)
            } else {
                exoPlayer.setMediaSource(finalSource)
            }
            val allowPlay = canAutoStartNow()
            exoPlayer.playWhenReady = allowPlay
            onPlaybackActiveForPipChanged(allowPlay)
            exoPlayer.prepare()
        } else {
            val source = state.selectedSource ?: return@LaunchedEffect
            val usePreBufferCache = state.isPreBufferEnabled ||
                viewModel.preBufferManager.hasCachedDataForSlot(state.activeSlotKey)
            val dataFactory = viewModel.preBufferManager.createDataSourceFactory(
                userAgent = state.userAgent,
                referer = source.referer,
                origin = source.origin,
                slotKeyOverride = if (usePreBufferCache) state.activeSlotKey else null,
                offlineCachedOnlyProvider = { offlineCachedOnly },
            )
            val builder = MediaItem.Builder().setUri(source.url.toUri())
            if (source.isHls) {
                builder.setMimeType(MimeTypes.APPLICATION_M3U8)
            }
            val videoSource = DefaultMediaSourceFactory(dataFactory).createMediaSource(builder.build())
            val finalSource = if (!source.audioUrl.isNullOrBlank()) {
                val audioUrl = source.audioUrl!!
                val audioItem = MediaItem.fromUri(audioUrl)
                val audioSource = if (audioUrl.substringBefore('?').endsWith(".m3u8", true) || source.isHls) {
                    HlsMediaSource.Factory(dataFactory).createMediaSource(audioItem)
                } else {
                    ProgressiveMediaSource.Factory(dataFactory).createMediaSource(audioItem)
                }
                MergingMediaSource(true, true, videoSource, audioSource)
            } else {
                videoSource
            }
            val seekTarget = (pendingOfflineSeekMs ?: state.targetSeekPositionMs).coerceAtLeast(0L)
            pendingOfflineSeekMs = null
            if (seekTarget > 0L) {
                exoPlayer.setMediaSource(finalSource, seekTarget)
            } else {
                exoPlayer.setMediaSource(finalSource)
            }
            val allowPlay = canAutoStartNow()
            exoPlayer.playWhenReady = allowPlay
            onPlaybackActiveForPipChanged(allowPlay)
            exoPlayer.prepare()
        }
    }

    // Local downloaded playback stall watchdog: auto-recovers within 3s instead of spinning indefinitely
    LaunchedEffect(state.isLocalFile, isBuffering, localRecoveryAttempt, state.localVideoPath, state.launchId) {
        if (state.isLocalFile && isBuffering && playerErrorText == null && !state.isLoading) {
            delay(LOCAL_STALL_TIMEOUT_MS)
            if (exoPlayer.playbackState == Player.STATE_BUFFERING && playerErrorText == null) {
                if (localRecoveryAttempt < MAX_LOCAL_RECOVERY_ATTEMPTS) {
                    val nextAttempt = localRecoveryAttempt + 1
                    AppLog.w(
                        TAG,
                        "Local playback stalled >${LOCAL_STALL_TIMEOUT_MS}ms; triggering recovery attempt $nextAttempt",
                    )
                    localRecoveryAttempt = nextAttempt
                } else {
                    isBuffering = false
                    playerErrorText = "Unable to decode downloaded video in built-in player. Try re-downloading it or open in MPV."
                    AppLog.e(
                        TAG,
                        "Local playback failed after $MAX_LOCAL_RECOVERY_ATTEMPTS recoveries: ${state.localVideoPath}",
                    )
                }
            }
        }
    }

    // Online buffering stall watchdog: auto-fails over to another same-quality source if frozen >12s
    LaunchedEffect(
        state.isLocalFile,
        isBuffering,
        state.selectedSource,
        state.isFailoverInProgress,
        state.areSameQualitySourcesExhausted,
        offlineCachedOnly,
    ) {
        if (!state.isLocalFile &&
            isBuffering &&
            !state.isLoading &&
            !state.isFailoverInProgress &&
            !state.areSameQualitySourcesExhausted &&
            !offlineCachedOnly &&
            playerErrorText == null &&
            state.errorMessage == null
        ) {
            var stalledMs = 0L
            var baselinePos = exoPlayer.currentPosition
            while (stalledMs < ONLINE_STALL_TIMEOUT_MS) {
                delay(ONLINE_STALL_POLL_STEP_MS)
                val nowPos = exoPlayer.currentPosition
                if (exoPlayer.playbackState != Player.STATE_BUFFERING || exoPlayer.isPlaying) {
                    return@LaunchedEffect
                }
                if (nowPos > baselinePos + STALL_ADVANCE_THRESHOLD_MS) {
                    baselinePos = nowPos
                    stalledMs = 0L
                } else {
                    stalledMs += ONLINE_STALL_POLL_STEP_MS
                }
            }
            AppLog.w(
                TAG,
                "Online buffering stalled >${ONLINE_STALL_TIMEOUT_MS}ms at ${baselinePos}ms; triggering failover " +
                    MemoryTelemetry.formatMemorySummary(context, viewModel.preBufferManager.getCacheSizeBytes()),
            )
            viewModel.tryFailoverSource(baselinePos, "Buffering stall")
        }
    }

    // Apply per-anime subtitle toggle immediately; disable ExoPlayer text track when Compose renders subtitles
    val hasExternalComposeSubtitles = state.subtitleCues.isNotEmpty()
    LaunchedEffect(state.isSubtitlesEnabled, state.selectedSource, state.localVideoPath, hasExternalComposeSubtitles) {
        exoPlayer.trackSelectionParameters = exoPlayer.trackSelectionParameters
            .buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !state.isSubtitlesEnabled || hasExternalComposeSubtitles)
            .setPreferredTextLanguage("en")
            .build()
    }

    // Apply playback speed
    LaunchedEffect(state.playbackSpeed) {
        exoPlayer.setPlaybackSpeed(state.playbackSpeed)
    }

    // Poll position, sync active playhead, periodically save progress, and log memory heartbeats
    LaunchedEffect(exoPlayer) {
        var tick = 0
        var lastPollMs = System.currentTimeMillis()
        while (true) {
            val now = System.currentTimeMillis()
            val elapsed = (now - lastPollMs).coerceIn(0L, POSITION_POLL_MS * MAX_POLL_ELAPSED_MULTIPLIER)
            lastPollMs = now

            currentPosMs = exoPlayer.currentPosition.coerceAtLeast(0L)
            val d = exoPlayer.duration.coerceAtLeast(0L)
            durationMs = d
            if (d > knownDurationMs) knownDurationMs = d
            bufferedPosMs = exoPlayer.bufferedPosition.coerceAtLeast(0L)
            if (exoPlayer.isPlaying) {
                val speed = exoPlayer.playbackParameters.speed.coerceAtLeast(MIN_SPEED_FLOOR)
                pendingActiveWatchMs += (elapsed * speed).toLong()
            }
            tick++
            if (tick % UPDATE_ACTIVE_POS_EVERY_TICKS == 0) {
                viewModel.updateActivePosition(currentPosMs)
            }
            if (tick % SAVE_PROGRESS_EVERY_TICKS == 0 && exoPlayer.isPlaying) {
                viewModel.savePlaybackProgress(
                    positionMs = currentPosMs,
                    durationMs = maxOf(durationMs, knownDurationMs),
                    activeWatchDeltaMs = pendingActiveWatchMs,
                )
                pendingActiveWatchMs = 0L
            }
            if (tick % HEARTBEAT_EVERY_TICKS == 0) {
                eventLogger.logHeartbeat(
                    posMs = currentPosMs,
                    durMs = maxOf(durationMs, knownDurationMs),
                    isPlaying = isPlaying,
                    isBuffering = isBuffering,
                )
            }
            delay(POSITION_POLL_MS)
        }
    }

    // Auto-hide controls after inactivity
    LaunchedEffect(showControls, isPlaying, isLocked) {
        if (showControls && isPlaying && !isLocked) {
            delay(CONTROLS_AUTO_HIDE_MS)
            showControls = false
        }
    }

    // Auto-clear transient banners & double-tap pills
    LaunchedEffect(state.statusBanner) {
        if (state.statusBanner != null) {
            delay(BANNER_CLEAR_DELAY_MS)
            viewModel.clearStatusBanner()
        }
    }
    LaunchedEffect(tapIndicatorText) {
        if (tapIndicatorText != null) {
            delay(TAP_PILL_CLEAR_DELAY_MS)
            tapIndicatorText = null
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .onSizeChanged { viewportSize = it },
    ) {
        AndroidView(
            factory = { ctx ->
                PlayerView(ctx).apply {
                    useController = false
                    keepScreenOn = true
                    subtitleView?.setApplyEmbeddedStyles(true)
                    subtitleView?.visibility = if (state.subtitleCues.isNotEmpty() || !state.isSubtitlesEnabled) {
                        View.GONE
                    } else {
                        View.VISIBLE
                    }
                    player = exoPlayer
                }
            },
            update = { view ->
                if (view.player !== exoPlayer) {
                    view.player = exoPlayer
                }
                view.resizeMode = state.aspectMode.media3ResizeMode
                view.keepScreenOn = isPlaying
                view.subtitleView?.visibility = if (state.subtitleCues.isNotEmpty() || !state.isSubtitlesEnabled) {
                    View.GONE
                } else {
                    View.VISIBLE
                }
            },
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    scaleX = pinchScale
                    scaleY = pinchScale
                },
        )

        // Touch gesture overlay (disabled when locked or in PiP)
        if (!isInPipMode) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(isLocked) {
                        if (isLocked) {
                            detectTapGestures(onTap = { showControls = !showControls })
                        } else {
                            detectTapGestures(
                                onTap = { showControls = !showControls },
                                onDoubleTap = { offset ->
                                    val width = viewportSize.width.coerceAtLeast(1)
                                    val delta = if (offset.x < width / 2f) -DOUBLE_TAP_SEEK_MS else DOUBLE_TAP_SEEK_MS
                                    seekSafely(exoPlayer.currentPosition + delta, "double_tap_seek")
                                    tapIndicatorText = if (delta < 0) "-10s" else "+10s"
                                },
                                onLongPress = {
                                    activeHud = GestureHudType.SPEED
                                    exoPlayer.setPlaybackSpeed(FAST_FORWARD_HOLD_SPEED)
                                    eventLogger.logUiAction("hold_2x_speed")
                                },
                                onPress = {
                                    tryAwaitRelease()
                                    if (activeHud == GestureHudType.SPEED) {
                                        activeHud = null
                                        exoPlayer.setPlaybackSpeed(latestState.playbackSpeed)
                                    }
                                },
                            )
                        }
                    }
                    .then(
                        if (!isLocked) {
                            Modifier
                                .pointerInput(Unit) {
                                    var dragType: GestureHudType? = null
                                    var dragStartX = 0f
                                    var startPosMs = 0L
                                    var accumulatedX = 0f
                                    var accumulatedVol = volumeLevel
                                    var accumulatedBright = brightnessLevel

                                    detectDragGestures(
                                        onDragStart = { startOffset ->
                                            dragType = null
                                            dragStartX = startOffset.x
                                            accumulatedX = 0f
                                            startPosMs = exoPlayer.currentPosition
                                            accumulatedVol = audioManager
                                                .getStreamVolume(AudioManager.STREAM_MUSIC)
                                                .toFloat() / maxVolume
                                            accumulatedBright = brightnessLevel
                                        },
                                        onDrag = { change, dragAmount ->
                                            change.consume()
                                            val width = viewportSize.width.coerceAtLeast(1).toFloat()
                                            val height = viewportSize.height.coerceAtLeast(1).toFloat()
                                            if (dragType == null) {
                                                dragType = if (
                                                    kotlin.math.abs(dragAmount.x) >= kotlin.math.abs(dragAmount.y)
                                                ) {
                                                    GestureHudType.SEEK
                                                } else if (dragStartX < width * HALF_SCREEN_RATIO) {
                                                    GestureHudType.BRIGHTNESS
                                                } else {
                                                    GestureHudType.VOLUME
                                                }
                                            }
                                            activeHud = dragType
                                            when (dragType) {
                                                GestureHudType.SEEK -> {
                                                    accumulatedX += dragAmount.x
                                                    val delta = ((accumulatedX / width) * SEEK_DRAG_WINDOW_MS).toLong()
                                                    seekDeltaMs = delta
                                                    val totalDur = latestTotalDurMs
                                                    seekPreviewMs = if (totalDur > 0L) {
                                                        (startPosMs + delta).coerceIn(0L, totalDur)
                                                    } else {
                                                        (startPosMs + delta).coerceAtLeast(0L)
                                                    }
                                                }
                                                GestureHudType.BRIGHTNESS -> {
                                                    accumulatedBright =
                                                        (accumulatedBright - dragAmount.y / height).coerceIn(0.01f, 1f)
                                                    brightnessLevel = accumulatedBright
                                                    onAdjustBrightness(accumulatedBright)
                                                }
                                                GestureHudType.VOLUME -> {
                                                    accumulatedVol =
                                                        (accumulatedVol - dragAmount.y / height).coerceIn(0f, 1f)
                                                    volumeLevel = accumulatedVol
                                                    val step = (accumulatedVol * maxVolume)
                                                        .roundToInt()
                                                        .coerceIn(0, maxVolume)
                                                    audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, step, 0)
                                                }
                                                else -> {}
                                            }
                                        },
                                        onDragEnd = {
                                            if (dragType == GestureHudType.SEEK) {
                                                seekSafely(seekPreviewMs, "swipe_seek")
                                            }
                                            dragType = null
                                            activeHud = null
                                        },
                                        onDragCancel = {
                                            dragType = null
                                            activeHud = null
                                        },
                                    )
                                }
                                .pointerInput(Unit) {
                                    awaitEachGesture {
                                        do {
                                            val event = awaitPointerEvent()
                                            val pressedCount = event.changes.count { it.pressed }
                                            if (pressedCount >= 2) {
                                                val zoom = event.calculateZoom()
                                                if (zoom != 1f) {
                                                    pinchScale =
                                                        (pinchScale * zoom).coerceIn(MIN_PINCH_ZOOM, MAX_PINCH_ZOOM)
                                                    event.changes.forEach { it.consume() }
                                                }
                                            }
                                        } while (event.changes.any { it.pressed })
                                    }
                                }
                        } else Modifier
                    ),
            )
        }

        val activeError = state.errorMessage ?: playerErrorText

        // Loading / Buffering spinner (hidden once a fatal error card is displayed)
        if ((isBuffering || state.isLoading || state.isFailoverInProgress) && activeError == null) {
            CircularProgressIndicator(
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.align(Alignment.Center),
            )
        }

        // Center Gesture HUD feedback
        activeHud?.let { hud ->
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = Color.Black.copy(alpha = 0.78f),
                modifier = Modifier.align(Alignment.Center),
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 14.dp),
                ) {
                    val label = when (hud) {
                        GestureHudType.SEEK -> {
                            val sign = if (seekDeltaMs >= 0) "+" else "-"
                            "${formatMs(seekPreviewMs)}  ($sign${formatMs(kotlin.math.abs(seekDeltaMs))})"
                        }
                        GestureHudType.BRIGHTNESS -> "Brightness ${(brightnessLevel * PERCENT_MAX).roundToInt()}%"
                        GestureHudType.VOLUME -> "Volume ${(volumeLevel * PERCENT_MAX).roundToInt()}%"
                        GestureHudType.SPEED -> "2.0x Speed >>"
                    }
                    Text(
                        text = label,
                        color = Color.White,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                    if (hud == GestureHudType.BRIGHTNESS || hud == GestureHudType.VOLUME) {
                        Spacer(Modifier.height(10.dp))
                        LinearProgressIndicator(
                            progress = { if (hud == GestureHudType.BRIGHTNESS) brightnessLevel else volumeLevel },
                            color = MaterialTheme.colorScheme.primary,
                            trackColor = Color.White.copy(alpha = 0.25f),
                            modifier = Modifier
                                .width(140.dp)
                                .height(6.dp)
                                .clip(RoundedCornerShape(3.dp)),
                        )
                    }
                }
            }
        }

        // Double-tap seek indicator
        tapIndicatorText?.let { text ->
            Surface(
                shape = CircleShape,
                color = Color.Black.copy(alpha = 0.72f),
                modifier = Modifier
                    .align(if (text.startsWith("-")) Alignment.CenterStart else Alignment.CenterEnd)
                    .padding(horizontal = 48.dp),
            ) {
                Text(
                    text = text,
                    color = Color.White,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp),
                )
            }
        }

        // Transient status banner
        state.statusBanner?.let { banner ->
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = Color.Black.copy(alpha = 0.8f),
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 64.dp),
            ) {
                Text(
                    text = banner,
                    color = Color.White,
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                )
            }
        }

        // Compose subtitle overlay
        if (((state.isSubtitlesEnabled && state.subtitleCues.isNotEmpty()) || showSubtitleStylePanel) &&
            !isInPipMode
        ) {
            val activeLines = remember(
                currentPosMs,
                state.subtitleCues,
                state.isSubtitlesEnabled,
                state.subtitleDelayMs,
            ) {
                if (state.isSubtitlesEnabled) {
                    SubtitleParser.activeCueTexts(state.subtitleCues, currentPosMs, state.subtitleDelayMs)
                } else {
                    emptyList()
                }
            }
            SubtitleOverlay(
                lines = activeLines,
                style = state.subtitleStyle,
                showControls = showControls,
                isPreviewMode = showSubtitleStylePanel,
            )
        }

        // Controls Overlay
        AnimatedVisibility(
            visible = showControls && !isInPipMode && !showSubtitleStylePanel,
            enter = fadeIn(),
            exit = fadeOut(),
        ) {
            if (isLocked) {
                Box(modifier = Modifier.fillMaxSize().padding(24.dp)) {
                    Surface(
                        shape = CircleShape,
                        color = Color.Black.copy(alpha = 0.75f),
                        modifier = Modifier
                            .align(Alignment.CenterStart)
                            .clip(CircleShape)
                            .clickable {
                                eventLogger.logUiAction("unlock_controls")
                                isLocked = false
                            },
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        ) {
                            Icon(Icons.Rounded.Lock, contentDescription = "Unlock", tint = Color.White)
                            Spacer(Modifier.width(6.dp))
                            Text("Unlock", color = Color.White, style = MaterialTheme.typography.labelLarge)
                        }
                    }
                }
            } else {
                PlayerControlsOverlay(
                    state = state,
                    isPlaying = isPlaying,
                    hasError = activeError != null,
                    currentPosMs = currentPosMs,
                    durationMs = maxOf(durationMs, knownDurationMs),
                    bufferedPosMs = bufferedPosMs,
                    onBack = {
                        stopPlayerForExit()
                        onBack()
                    },
                    onPlayPause = {
                        if (exoPlayer.playbackState == Player.STATE_IDLE || playerErrorText != null) {
                            eventLogger.logUiAction("play_retry")
                            seekSafely(currentPosMs, "play_retry")
                        } else if (exoPlayer.playbackState == Player.STATE_ENDED) {
                            eventLogger.logUiAction("replay")
                            seekSafely(0L, "replay")
                            exoPlayer.play()
                        } else if (exoPlayer.isPlaying) {
                            eventLogger.logUiAction("pause", "pos=${exoPlayer.currentPosition}ms")
                            exoPlayer.pause()
                        } else {
                            eventLogger.logUiAction("play", "pos=${exoPlayer.currentPosition}ms")
                            exoPlayer.play()
                        }
                    },
                    onSeekBy = { delta ->
                        seekSafely(exoPlayer.currentPosition + delta, "button_seek")
                    },
                    onSeekTo = { target ->
                        seekSafely(target, "seek_bar")
                    },
                    onPrevEpisode = {
                        val idx = state.allEpisodes.indexOf(state.episode)
                        if (idx > 0) {
                            eventLogger.logUiAction("prev_episode", "to=${state.allEpisodes[idx - 1]}")
                            viewModel.savePlaybackProgress(
                                positionMs = exoPlayer.currentPosition,
                                durationMs = maxOf(durationMs, knownDurationMs),
                                activeWatchDeltaMs = pendingActiveWatchMs,
                            )
                            pendingActiveWatchMs = 0L
                            viewModel.navigateEpisode(state.allEpisodes[idx - 1])
                        }
                    },
                    onNextEpisode = {
                        val idx = state.allEpisodes.indexOf(state.episode)
                        if (idx in 0 until state.allEpisodes.lastIndex) {
                            eventLogger.logUiAction("next_episode", "to=${state.allEpisodes[idx + 1]}")
                            viewModel.savePlaybackProgress(
                                positionMs = exoPlayer.currentPosition,
                                durationMs = maxOf(durationMs, knownDurationMs),
                                activeWatchDeltaMs = pendingActiveWatchMs,
                            )
                            pendingActiveWatchMs = 0L
                            viewModel.navigateEpisode(state.allEpisodes[idx + 1])
                        }
                    },
                    onLock = {
                        eventLogger.logUiAction("lock_controls")
                        isLocked = true
                    },
                    onPip = onEnterPip,
                    onDownload = {
                        eventLogger.logUiAction("open_download_sheet")
                        showDownloadSheet = true
                    },
                    onOpenMpv = {
                        eventLogger.logUiAction("open_mpv")
                        exoPlayer.pause()
                        if (!viewModel.openInMpv()) {
                            Toast.makeText(context, R.string.player_mpv_missing, Toast.LENGTH_SHORT).show()
                        }
                    },
                    onOpenQuality = {
                        eventLogger.logUiAction("open_quality_sheet")
                        showQualitySheet = true
                    },
                    onOpenSubtitles = {
                        eventLogger.logUiAction("open_subtitle_sheet")
                        showSubtitleSheet = true
                    },
                    onOpenSpeed = {
                        eventLogger.logUiAction("open_speed_sheet")
                        showSpeedSheet = true
                    },
                    onCycleAspect = {
                        pinchScale = 1f
                        eventLogger.logUiAction("cycle_aspect")
                        viewModel.cycleAspectMode()
                    },
                )
            }
        }

        // Actionable Error Overlay (rendered above Controls Overlay so center buttons never overlap it)
        if (activeError != null) {
            PlayerErrorCard(
                message = activeError,
                isLocalFile = state.isLocalFile,
                hasMultipleQualities = !state.isLocalFile && state.sources.size > 1,
                onRetry = {
                    eventLogger.logUiAction("error_retry", "local=${state.isLocalFile}")
                    playerErrorText = null
                    if (state.isLocalFile) {
                        localRecoveryAttempt = 0
                        isBuffering = true
                        retryNonce++
                    } else {
                        isBuffering = true
                        viewModel.retryPlayback(currentPosMs)
                        retryNonce++
                    }
                },
                onSwitchQuality = {
                    eventLogger.logUiAction("error_switch_quality")
                    showQualitySheet = true
                },
                onOpenMpv = {
                    eventLogger.logUiAction("error_open_mpv")
                    exoPlayer.pause()
                    if (!viewModel.openInMpv()) {
                        Toast.makeText(context, R.string.player_mpv_missing, Toast.LENGTH_SHORT).show()
                    }
                },
                modifier = Modifier.align(Alignment.Center),
            )
        }

        if (showSubtitleStylePanel && !isInPipMode) {
            SubtitleStylePanel(
                style = state.subtitleStyle,
                subtitleDelayMs = state.subtitleDelayMs,
                onAdjustDelay = viewModel::adjustSubtitleDelay,
                onResetDelay = viewModel::resetSubtitleDelay,
                onFontFamilyChange = viewModel::setSubtitleFontFamily,
                onFontWeightChange = viewModel::setSubtitleFontWeight,
                onFontSizeChange = viewModel::setSubtitleFontSize,
                onLineSpacingChange = viewModel::setSubtitleLineSpacing,
                onVerticalPositionChange = viewModel::setSubtitleVerticalPosition,
                onWidthFractionChange = viewModel::setSubtitleWidthFraction,
                onTextColorChange = viewModel::setSubtitleTextColor,
                onEdgeStyleChange = viewModel::setSubtitleEdgeStyle,
                onBackgroundEnabledChange = viewModel::setSubtitleBackgroundEnabled,
                onBackgroundColorChange = viewModel::setSubtitleBackgroundColor,
                onBackgroundOpacityChange = viewModel::setSubtitleBackgroundOpacity,
                onReset = viewModel::resetSubtitleStyle,
                onDismiss = { showSubtitleStylePanel = false },
            )
        }
    }

    if (showDownloadSheet) {
        val hasSub = !state.selectedSource?.subtitleUrl.isNullOrBlank() || state.subtitleCues.isNotEmpty()
        DownloadOptionsSheet(
            hasSubtitle = hasSub,
            onDownloadBoth = {
                showDownloadSheet = false
                eventLogger.logUiAction("download_both")
                viewModel.downloadCurrentEpisode(includeSubtitle = true)
            },
            onDownloadVideoOnly = {
                showDownloadSheet = false
                eventLogger.logUiAction("download_video_only")
                viewModel.downloadCurrentEpisode(includeSubtitle = false)
            },
            onDownloadSubtitleOnly = {
                showDownloadSheet = false
                eventLogger.logUiAction("download_subtitle_only")
                viewModel.downloadSubtitleOnly()
            },
            onDismiss = { showDownloadSheet = false },
        )
    }

    if (showQualitySheet) {
        QualityPickerSheet(
            sources = state.sources,
            selected = state.selectedSource,
            onSelect = { src ->
                showQualitySheet = false
                eventLogger.logUiAction("select_quality", "${src.qualityLabel}/${src.serverName}")
                viewModel.selectQuality(src, exoPlayer.currentPosition)
            },
            onDismiss = { showQualitySheet = false },
        )
    }

    if (showSubtitleSheet) {
        SubtitleMenuSheet(
            subtitlesEnabled = state.isSubtitlesEnabled,
            availableSubtitles = state.availableSubtitles,
            selectedSubtitle = state.selectedSubtitle,
            isFetchingSubtitles = state.isFetchingSubtitles,
            subtitleDelayMs = state.subtitleDelayMs,
            isLocalFile = state.isLocalFile,
            onToggleSubtitles = { enabled ->
                eventLogger.logUiAction("toggle_subtitles", "$enabled")
                viewModel.setSubtitlesEnabled(enabled)
            },
            onSelectTrack = { track ->
                eventLogger.logUiAction("select_subtitle_track", "${track.label}/${track.sourceName}")
                viewModel.selectSubtitleTrack(track)
            },
            onDownloadTrack = { track ->
                eventLogger.logUiAction("download_subtitle_track", track?.label ?: "active")
                viewModel.downloadSubtitleTrack(track)
            },
            onImportSubtitle = {
                eventLogger.logUiAction("launch_import_subtitle")
                subtitleImportLauncher.launch(arrayOf("*/*"))
            },
            onFetchAllSources = {
                eventLogger.logUiAction("fetch_all_subtitles")
                viewModel.fetchAllSubtitleSources(quiet = false)
            },
            onAdjustDelay = viewModel::adjustSubtitleDelay,
            onSetDelayMs = viewModel::setSubtitleDelayMs,
            onResetDelay = viewModel::resetSubtitleDelay,
            onOpenSubtitleStyle = {
                showSubtitleSheet = false
                showSubtitleStylePanel = true
            },
            onDismiss = { showSubtitleSheet = false },
        )
    }

    if (showSpeedSheet) {
        SpeedPickerSheet(
            currentSpeed = state.playbackSpeed,
            onSelectSpeed = { spd ->
                eventLogger.logUiAction("select_speed", "${spd}x")
                viewModel.setPlaybackSpeed(spd)
                showSpeedSheet = false
            },
            onDismiss = { showSpeedSheet = false },
        )
    }
}

private fun buildConfiguredExoPlayer(
    context: Context,
    isLocalFile: Boolean,
    onlineRamMb: Int,
): ExoPlayer {
    val loadControl = if (isLocalFile) {
        DefaultLoadControl.Builder()
            .setAllocator(DefaultAllocator(true, C.DEFAULT_BUFFER_SEGMENT_SIZE))
            .setTargetBufferBytes(LOCAL_TARGET_BUFFER_BYTES)
            .setBufferDurationsMs(
                MIN_LOCAL_BUFFER_MS,
                MAX_LOCAL_BUFFER_MS,
                LOCAL_PLAYBACK_START_MS,
                LOCAL_PLAYBACK_REBUFFER_MS,
            )
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()
    } else {
        val ramMs = (onlineRamMb * BYTES_PER_KB).coerceIn(MIN_ONLINE_BUFFER_MS, MAX_ONLINE_BUFFER_CAP_MS)
        DefaultLoadControl.Builder()
            .setAllocator(DefaultAllocator(true, C.DEFAULT_BUFFER_SEGMENT_SIZE))
            .setTargetBufferBytes(onlineRamMb * BYTES_PER_KB * BYTES_PER_KB)
            .setBufferDurationsMs(MIN_ONLINE_BUFFER_MS, ramMs, REBUFFER_MIN_MS, REBUFFER_AFTER_SEEK_MS)
            .setPrioritizeTimeOverSizeThresholds(false)
            .build()
    }
    val renderersFactory = DefaultRenderersFactory(context).setEnableDecoderFallback(true)
    val audioAttributes = AudioAttributes.Builder()
        .setUsage(C.USAGE_MEDIA)
        .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
        .build()
    return ExoPlayer.Builder(context, renderersFactory)
        .setLoadControl(loadControl)
        .setAudioAttributes(audioAttributes, true)
        .setHandleAudioBecomingNoisy(true)
        .build()
}

private fun buildLocalMediaSource(
    localFile: File,
    path: String,
    recoveryAttempt: Int,
): MediaSource {
    val dataFactory = FileDataSource.Factory()
    val mediaUri = Uri.fromFile(localFile)
    return if (path.endsWith(".m3u8", ignoreCase = true)) {
        HlsMediaSource.Factory(dataFactory).createMediaSource(
            MediaItem.Builder()
                .setUri(mediaUri)
                .setMimeType(MimeTypes.APPLICATION_M3U8)
                .build(),
        )
    } else {
        val extractorsFactory = DefaultExtractorsFactory()
            .setConstantBitrateSeekingEnabled(recoveryAttempt < MAX_LOCAL_RECOVERY_ATTEMPTS)
            .setTsExtractorTimestampSearchBytes(LOCAL_TS_SEARCH_BYTES)
            .setTsExtractorFlags(
                DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES or
                    DefaultTsPayloadReaderFactory.FLAG_DETECT_ACCESS_UNITS,
            )
        ProgressiveMediaSource.Factory(dataFactory, extractorsFactory)
            .createMediaSource(MediaItem.fromUri(mediaUri))
    }
}

private fun isRecoverableStreamError(error: PlaybackException): Boolean =
    error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
        error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ||
        error.errorCode == PlaybackException.ERROR_CODE_IO_UNSPECIFIED ||
        error.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS ||
        error.errorCode == PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND ||
        error.errorCode == PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE ||
        error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED ||
        error.errorCode == PlaybackException.ERROR_CODE_TIMEOUT

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PlayerErrorCard(
    message: String,
    isLocalFile: Boolean,
    hasMultipleQualities: Boolean,
    onRetry: () -> Unit,
    onSwitchQuality: () -> Unit,
    onOpenMpv: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.errorContainer,
        modifier = modifier
            .padding(24.dp)
            .widthIn(max = 460.dp),
    ) {
        Column(
            verticalArrangement = Arrangement.spacedBy(12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.padding(18.dp),
        ) {
            Text(
                text = message,
                color = MaterialTheme.colorScheme.onErrorContainer,
                style = MaterialTheme.typography.bodyMedium,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(onClick = onRetry) {
                    Text(if (isLocalFile) "Retry from Start" else "Retry")
                }
                if (hasMultipleQualities) {
                    OutlinedButton(onClick = onSwitchQuality) {
                        Text("Switch Quality")
                    }
                }
                OutlinedButton(onClick = onOpenMpv) {
                    Text("Open in MPV")
                }
            }
        }
    }
}

@Composable
@Suppress("LongParameterList", "LongMethod")
private fun PlayerControlsOverlay(
    state: PlayerUiState,
    isPlaying: Boolean,
    hasError: Boolean,
    currentPosMs: Long,
    durationMs: Long,
    bufferedPosMs: Long,
    onBack: () -> Unit,
    onPlayPause: () -> Unit,
    onSeekBy: (Long) -> Unit,
    onSeekTo: (Long) -> Unit,
    onPrevEpisode: () -> Unit,
    onNextEpisode: () -> Unit,
    onLock: () -> Unit,
    onPip: () -> Unit,
    onDownload: () -> Unit,
    onOpenMpv: () -> Unit,
    onOpenQuality: () -> Unit,
    onOpenSubtitles: () -> Unit,
    onOpenSpeed: () -> Unit,
    onCycleAspect: () -> Unit,
) {
    val epIdx = state.allEpisodes.indexOf(state.episode)
    val hasPrev = epIdx > 0
    val hasNext = epIdx in 0 until state.allEpisodes.lastIndex
    val showPreBufferUi = !state.isLocalFile &&
        (state.isPreBufferEnabled || state.preBufferState.bufferedRanges.isNotEmpty())

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    listOf(
                        Color.Black.copy(alpha = 0.72f),
                        Color.Transparent,
                        Color.Black.copy(alpha = 0.78f),
                    )
                )
            )
            .padding(horizontal = 20.dp, vertical = 14.dp),
    ) {
        // Top bar
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.align(Alignment.TopCenter).fillMaxWidth(),
        ) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back", tint = Color.White)
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "${state.animeTitle} — Ep ${state.episode}",
                    color = Color.White,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (showPreBufferUi && state.preBufferState.capBytes > 0L) {
                    val pct = if (state.preBufferState.isComplete) {
                        PERCENT_MAX
                    } else {
                        (state.preBufferState.progressFraction * PERCENT_MAX).roundToInt().coerceIn(0, PERCENT_MAX)
                    }
                    val suffix = if (state.preBufferState.isComplete) {
                        "Pre-buffered: 100%"
                    } else {
                        "Pre-buffer: $pct%"
                    }
                    Text(
                        text = suffix,
                        color = Color.White.copy(alpha = 0.8f),
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
            }

            if (!state.isLocalFile) {
                ControlPillButton(label = "Download", onClick = onDownload)
                Spacer(Modifier.width(6.dp))
            }
            ControlPillButton(label = "MPV", onClick = onOpenMpv)
            Spacer(Modifier.width(4.dp))
            IconButton(onClick = onPip) {
                MinimizePopoutIcon(tint = Color.White)
            }
            IconButton(onClick = onLock) {
                Icon(Icons.Rounded.Lock, contentDescription = "Lock screen", tint = Color.White)
            }
        }

        // Center playback buttons (hidden when an error card is shown)
        if (!hasError) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(24.dp),
                modifier = Modifier.align(Alignment.Center),
            ) {
                if (hasPrev) {
                    ControlPillButton(label = "Prev", onClick = onPrevEpisode)
                }
                ControlPillButton(label = "-10s", onClick = { onSeekBy(-DOUBLE_TAP_SEEK_MS) })
                Surface(
                    shape = CircleShape,
                    color = Color.White.copy(alpha = 0.22f),
                    modifier = Modifier
                        .size(64.dp)
                        .clip(CircleShape)
                        .clickable(onClick = onPlayPause),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        if (isPlaying) {
                            Text(
                                text = "II",
                                color = Color.White,
                                style = MaterialTheme.typography.headlineSmall,
                                fontWeight = FontWeight.Bold,
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Rounded.PlayArrow,
                                contentDescription = "Play",
                                tint = Color.White,
                                modifier = Modifier.size(38.dp),
                            )
                        }
                    }
                }
                ControlPillButton(label = "+10s", onClick = { onSeekBy(DOUBLE_TAP_SEEK_MS) })
                if (hasNext) {
                    ControlPillButton(label = "Next", onClick = onNextEpisode)
                }
            }
        }

        // Bottom bar: timeline + quick selectors
        Column(
            verticalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth(),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(formatMs(currentPosMs), color = Color.White, style = MaterialTheme.typography.labelMedium)
                Spacer(Modifier.width(10.dp))
                VideoSeekBar(
                    currentPosMs = currentPosMs,
                    durationMs = durationMs,
                    bufferedPosMs = bufferedPosMs,
                    bufferedRanges = if (showPreBufferUi) state.preBufferState.bufferedRanges else emptyList(),
                    preBufferFraction = state.preBufferState.progressFraction,
                    showPreBuffer = showPreBufferUi && state.preBufferState.capBytes > 0L,
                    onSeekTo = onSeekTo,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(10.dp))
                Text(formatMs(durationMs), color = Color.White, style = MaterialTheme.typography.labelMedium)
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (!state.isLocalFile) {
                    ControlPillButton(
                        label = state.selectedSource?.qualityLabel ?: "Quality",
                        onClick = onOpenQuality,
                    )
                }
                val subLabel = if (state.isSubtitlesEnabled) "Subtitle • ON" else "Subtitle • OFF"
                ControlPillButton(
                    label = subLabel,
                    onClick = onOpenSubtitles,
                )
                ControlPillButton(
                    label = "${state.playbackSpeed}x",
                    onClick = onOpenSpeed,
                )
                ControlPillButton(
                    label = state.aspectMode.label,
                    onClick = onCycleAspect,
                )
            }
        }
    }
}

@Composable
@Suppress("LongParameterList")
private fun VideoSeekBar(
    currentPosMs: Long,
    durationMs: Long,
    bufferedPosMs: Long,
    bufferedRanges: List<BufferedRange>,
    preBufferFraction: Float,
    showPreBuffer: Boolean,
    onSeekTo: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    val primaryColor = MaterialTheme.colorScheme.primary
    val trackBgColor = Color.White.copy(alpha = 0.20f)
    val exoBufferColor = Color.White.copy(alpha = 0.35f)
    val preBufferColor = Color.White.copy(alpha = 0.60f)

    var isDragging by remember { mutableStateOf(false) }
    var dragFraction by remember { mutableFloatStateOf(0f) }
    val latestDurationMs by rememberUpdatedState(durationMs)
    val latestOnSeekTo by rememberUpdatedState(onSeekTo)

    val currentFraction = if (durationMs > 0L) {
        (currentPosMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
    } else 0f
    val exoBufferedFraction = if (durationMs > 0L) {
        (bufferedPosMs.toFloat() / durationMs.toFloat()).coerceIn(currentFraction, 1f)
    } else 0f
    val displayFraction = if (isDragging) dragFraction else currentFraction
    val fallbackPreBufEnd = if (showPreBuffer && bufferedRanges.isEmpty()) {
        preBufferFraction.coerceIn(0f, 1f)
    } else 0f

    Canvas(
        modifier = modifier
            .height(28.dp)
            .pointerInput(Unit) {
                detectTapGestures { offset ->
                    if (latestDurationMs > 0L && size.width > 0) {
                        val frac = (offset.x / size.width.toFloat()).coerceIn(0f, 1f)
                        latestOnSeekTo((frac * latestDurationMs).toLong())
                    }
                }
            }
            .pointerInput(Unit) {
                detectHorizontalDragGestures(
                    onDragStart = { offset ->
                        if (latestDurationMs > 0L && size.width > 0) {
                            isDragging = true
                            dragFraction = (offset.x / size.width.toFloat()).coerceIn(0f, 1f)
                        }
                    },
                    onHorizontalDrag = { change, _ ->
                        change.consume()
                        if (latestDurationMs > 0L && size.width > 0) {
                            dragFraction = (change.position.x / size.width.toFloat()).coerceIn(0f, 1f)
                        }
                    },
                    onDragEnd = {
                        if (isDragging && latestDurationMs > 0L) {
                            latestOnSeekTo((dragFraction * latestDurationMs).toLong())
                        }
                        isDragging = false
                    },
                    onDragCancel = { isDragging = false },
                )
            },
    ) {
        val trackHeight = 3.dp.toPx()
        val centerY = size.height / 2f
        val trackTop = centerY - trackHeight / 2f
        val radius = CornerRadius(trackHeight / 2f, trackHeight / 2f)
        val width = size.width
        val minTipPx = 2.dp.toPx()

        // Unbuffered track background
        drawRoundRect(
            color = trackBgColor,
            topLeft = Offset(0f, trackTop),
            size = Size(width, trackHeight),
            cornerRadius = radius,
        )

        // ExoPlayer live ahead-of-playhead buffer
        if (exoBufferedFraction > currentFraction) {
            val startX = width * currentFraction
            val bufW = (width * exoBufferedFraction - startX).coerceAtLeast(minTipPx)
            drawRoundRect(
                color = exoBufferColor,
                topLeft = Offset(startX, trackTop),
                size = Size(bufW.coerceAtMost(width - startX), trackHeight),
                cornerRadius = radius,
            )
        }

        // Exact seek-aware pre-buffered range intervals (e.g. starting at 4:30 -> end)
        if (showPreBuffer) {
            if (bufferedRanges.isNotEmpty()) {
                for (range in bufferedRanges) {
                    val startX = (width * range.startFraction.coerceIn(0f, 1f))
                    val rawW = width * (range.endFraction.coerceIn(0f, 1f) - range.startFraction.coerceIn(0f, 1f))
                    val drawW = rawW.coerceAtLeast(minTipPx).coerceAtMost((width - startX).coerceAtLeast(0f))
                    if (drawW > 0f) {
                        drawRoundRect(
                            color = preBufferColor,
                            topLeft = Offset(startX, trackTop),
                            size = Size(drawW, trackHeight),
                            cornerRadius = radius,
                        )
                    }
                }
            } else if (fallbackPreBufEnd > 0f) {
                drawRoundRect(
                    color = preBufferColor,
                    topLeft = Offset(0f, trackTop),
                    size = Size(width * fallbackPreBufEnd, trackHeight),
                    cornerRadius = radius,
                )
            }
        }

        // Watched section
        val watchedWidth = width * displayFraction
        if (watchedWidth > 0f) {
            drawRoundRect(
                color = primaryColor,
                topLeft = Offset(0f, trackTop),
                size = Size(watchedWidth, trackHeight),
                cornerRadius = radius,
            )
        }

        // Circle thumb
        val thumbRadius = if (isDragging) 8.dp.toPx() else 6.5.dp.toPx()
        val thumbX = watchedWidth.coerceIn(thumbRadius, (width - thumbRadius).coerceAtLeast(thumbRadius))
        drawCircle(
            color = primaryColor,
            radius = thumbRadius,
            center = Offset(thumbX, centerY),
        )
    }
}

@Composable
private fun MinimizePopoutIcon(tint: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier.size(22.dp)) {
        val strokePx = 2.dp.toPx()
        val corner = CornerRadius(2.5.dp.toPx(), 2.5.dp.toPx())
        drawRoundRect(
            color = tint,
            topLeft = Offset(strokePx / 2f, strokePx / 2f),
            size = Size(size.width - strokePx, size.height - strokePx),
            cornerRadius = corner,
            style = Stroke(width = strokePx),
        )
        val miniW = size.width * 0.44f
        val miniH = size.height * 0.36f
        val pad = strokePx * 1.4f
        drawRoundRect(
            color = tint,
            topLeft = Offset(size.width - miniW - pad, size.height - miniH - pad),
            size = Size(miniW, miniH),
            cornerRadius = CornerRadius(1.5.dp.toPx(), 1.5.dp.toPx()),
        )
    }
}

@Composable
private fun ControlPillButton(label: String, onClick: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = Color.White.copy(alpha = 0.18f),
        modifier = Modifier
            .clip(RoundedCornerShape(18.dp))
            .clickable(onClick = onClick),
    ) {
        Text(
            text = label,
            color = Color.White,
            style = MaterialTheme.typography.labelMedium,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun QualityPickerSheet(
    sources: List<StreamSource>,
    selected: StreamSource?,
    onSelect: (StreamSource) -> Unit,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp)) {
            Text("Video Quality", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(8.dp))
            LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) {
                items(sources) { src ->
                    val isSelected = src == selected
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .clickable { onSelect(src) }
                            .padding(horizontal = 12.dp, vertical = 12.dp),
                    ) {
                        Text("${src.qualityLabel} (${src.serverName})")
                        if (isSelected) Icon(Icons.Rounded.Check, contentDescription = null)
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SpeedPickerSheet(
    currentSpeed: Float,
    onSelectSpeed: (Float) -> Unit,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp)) {
            Text("Playback Speed", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(8.dp))
            LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) {
                items(SPEED_OPTIONS) { spd ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .clickable { onSelectSpeed(spd) }
                            .padding(horizontal = 12.dp, vertical = 12.dp),
                    ) {
                        Text("${spd}x")
                        if (spd == currentSpeed) Icon(Icons.Rounded.Check, contentDescription = null)
                    }
                }
            }
        }
    }
}

private fun formatMs(ms: Long): String {
    val totalSec = (ms / MS_PER_SECOND).coerceAtLeast(0L)
    val hrs = totalSec / SECONDS_PER_HOUR
    val mins = (totalSec % SECONDS_PER_HOUR) / SECONDS_PER_MINUTE
    val secs = totalSec % SECONDS_PER_MINUTE
    return if (hrs > 0L) {
        String.format(Locale.getDefault(), "%d:%02d:%02d", hrs, mins, secs)
    } else {
        String.format(Locale.getDefault(), "%02d:%02d", mins, secs)
    }
}
