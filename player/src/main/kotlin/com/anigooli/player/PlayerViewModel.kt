package com.anigooli.player

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.ui.AspectRatioFrameLayout
import com.anigooli.core.logging.AppLog
import com.anigooli.downloads.DownloadRepository
import com.anigooli.downloads.PreBufferManager
import com.anigooli.downloads.PreBufferPolicy
import com.anigooli.downloads.PreBufferState
import com.anigooli.library.LibraryRepository
import com.anigooli.streaming.AudioTrack
import com.anigooli.streaming.EpisodeStreamBundle
import com.anigooli.streaming.ExtractorConfig
import com.anigooli.streaming.QualitySelector
import com.anigooli.streaming.StreamSource
import com.anigooli.streaming.StreamingRepository
import com.anigooli.streaming.SubtitleTrack
import com.imashnake.animite.api.preferences.DEFAULT_SUBTITLE_BG_COLOR_ARGB
import com.imashnake.animite.api.preferences.DEFAULT_SUBTITLE_BG_OPACITY
import com.imashnake.animite.api.preferences.DEFAULT_SUBTITLE_FONT_SIZE_SP
import com.imashnake.animite.api.preferences.DEFAULT_SUBTITLE_LINE_SPACING
import com.imashnake.animite.api.preferences.DEFAULT_SUBTITLE_TEXT_COLOR_ARGB
import com.imashnake.animite.api.preferences.DEFAULT_SUBTITLE_VERTICAL_POSITION
import com.imashnake.animite.api.preferences.DEFAULT_SUBTITLE_WIDTH_FRACTION
import com.imashnake.animite.api.preferences.PreferencesRepository
import com.imashnake.animite.api.preferences.SUBTITLE_EDGE_OUTLINE
import com.imashnake.animite.api.preferences.SUBTITLE_FONT_SANS_SERIF
import com.imashnake.animite.api.preferences.SUBTITLE_WEIGHT_MEDIUM
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import javax.inject.Inject

private const val VM_TAG = "PlayerViewModel"
private const val DEFAULT_SPEED = 1.0f
private const val MIN_SUB_FONT_SP = 10f
private const val MAX_SUB_FONT_SP = 48f
private const val MIN_SUB_WIDTH_FRAC = 0.4f
private const val MIN_SUB_LINE_SPACING = 1.0f
private const val MAX_SUB_LINE_SPACING = 1.6f
private const val MAX_SUB_DELAY_ABS_MS = 30_000L

/** Resize/aspect-ratio modes cycled inside [PlayerScreen]. */
enum class VideoAspectMode(val label: String, val media3ResizeMode: Int) {
    FIT("Fit", AspectRatioFrameLayout.RESIZE_MODE_FIT),
    FILL("Fill", AspectRatioFrameLayout.RESIZE_MODE_FILL),
    ZOOM("Zoom", AspectRatioFrameLayout.RESIZE_MODE_ZOOM),
}

/** Available subtitle font families. */
enum class SubtitleFontOption(val id: String, val label: String) {
    SANS_SERIF("SANS_SERIF", "Sans Serif"),
    SERIF("SERIF", "Serif"),
    MONOSPACE("MONOSPACE", "Monospace"),
    CURSIVE("CURSIVE", "Cursive");

    companion object {
        /** Resolves [SubtitleFontOption] from persisted [id], defaulting to [SANS_SERIF]. */
        fun fromId(id: String): SubtitleFontOption =
            entries.firstOrNull { it.id == id } ?: SANS_SERIF
    }
}

/** Available subtitle font weights. */
enum class SubtitleWeightOption(val id: String, val label: String) {
    NORMAL("NORMAL", "Regular"),
    MEDIUM("MEDIUM", "Medium"),
    BOLD("BOLD", "Bold");

    companion object {
        /** Resolves [SubtitleWeightOption] from persisted [id], defaulting to [MEDIUM]. */
        fun fromId(id: String): SubtitleWeightOption =
            entries.firstOrNull { it.id == id } ?: MEDIUM
    }
}

/** Available subtitle text edge styles. */
enum class SubtitleEdgeStyle(val id: String, val label: String) {
    OUTLINE("OUTLINE", "Outline"),
    SHADOW("SHADOW", "Shadow"),
    NONE("NONE", "None");

    companion object {
        /** Resolves [SubtitleEdgeStyle] from persisted [id], defaulting to [OUTLINE]. */
        fun fromId(id: String): SubtitleEdgeStyle =
            entries.firstOrNull { it.id == id } ?: OUTLINE
    }
}

/** Persistent real-time subtitle appearance configuration. */
data class SubtitleStyleConfig(
    /** Font family identifier. */
    val fontFamilyId: String = SUBTITLE_FONT_SANS_SERIF,
    /** Font size in sp. */
    val fontSizeSp: Float = DEFAULT_SUBTITLE_FONT_SIZE_SP,
    /** Vertical position (`0f` = bottom, `1f` = top). */
    val verticalPosition: Float = DEFAULT_SUBTITLE_VERTICAL_POSITION,
    /** Container max width fraction (`0.4f..1.0f`). */
    val widthFraction: Float = DEFAULT_SUBTITLE_WIDTH_FRACTION,
    /** Whether subtitle background box is enabled. */
    val backgroundEnabled: Boolean = true,
    /** ARGB color of the subtitle background box. */
    val backgroundColorArgb: Long = DEFAULT_SUBTITLE_BG_COLOR_ARGB,
    /** Opacity (`0f..1f`) of the subtitle background box. */
    val backgroundOpacity: Float = DEFAULT_SUBTITLE_BG_OPACITY,
    /** ARGB color of the subtitle text. */
    val textColorArgb: Long = DEFAULT_SUBTITLE_TEXT_COLOR_ARGB,
    /** Edge style identifier (`OUTLINE`, `SHADOW`, `NONE`). */
    val edgeStyleId: String = SUBTITLE_EDGE_OUTLINE,
    /** Font weight identifier (`NORMAL`, `MEDIUM`, `BOLD`). */
    val fontWeightId: String = SUBTITLE_WEIGHT_MEDIUM,
    /** Line height multiplier (`1.0f..1.6f`). */
    val lineSpacingMultiplier: Float = DEFAULT_SUBTITLE_LINE_SPACING,
)

/** Reactive UI state for the in-app Media3 gesture player. */
data class PlayerUiState(
    /** AniList ID if linked, or null for local non-AniList file. */
    val anilistId: Int? = null,
    /** Anime title displayed in the HUD. */
    val animeTitle: String = "",
    /** Cover URL for watch history tracking. */
    val coverUrl: String? = null,
    /** AniList genre names for auto-adding to the offline library. */
    val genres: List<String> = emptyList(),
    /** Upstream provider ID for episode/audio switching. */
    val providerId: String? = null,
    /** Current episode identifier. */
    val episode: String = "1",
    /** Ordered available episodes for Next/Prev navigation. */
    val allEpisodes: List<String> = emptyList(),
    /** True when playing a downloaded file offline. */
    val isLocalFile: Boolean = false,
    /** Local video file path when offline. */
    val localVideoPath: String? = null,
    /** Local subtitle path when offline. */
    val localSubtitlePath: String? = null,
    /** Available stream qualities/servers for current episode. */
    val sources: List<StreamSource> = emptyList(),
    /** Currently active stream source. */
    val selectedSource: StreamSource? = null,
    /** Active audio track (Japanese or English Dub), remembered per anime. */
    val audioTrack: AudioTrack = AudioTrack.JAPANESE,
    /** Whether English subtitles are active, remembered per anime. */
    val isSubtitlesEnabled: Boolean = true,
    /** True when English Dub was requested but fell back to Japanese. */
    val isDubFallback: Boolean = false,
    /** Current playback speed multiplier. */
    val playbackSpeed: Float = DEFAULT_SPEED,
    /** Active video scaling mode. */
    val aspectMode: VideoAspectMode = VideoAspectMode.FIT,
    /** Resume position in ms to seek to when source prepares. */
    val targetSeekPositionMs: Long = 0L,
    /** Active HTTP User-Agent used for stream requests. */
    val userAgent: String = ExtractorConfig.DEFAULT_USER_AGENT,
    /** True while fetching a new episode or switching audio track. */
    val isLoading: Boolean = false,
    /** Non-null when an error occurred loading an episode/track. */
    val errorMessage: String? = null,
    /** Non-null transient toast/banner message inside player (e.g. download started). */
    val statusBanner: String? = null,
    /** Live pre-buffer progress and seek-bar cached ranges. */
    val preBufferState: PreBufferState = PreBufferState(),
    /** Whether global pre-buffer toggle is enabled. */
    val isPreBufferEnabled: Boolean = true,
    /** Deterministic slot key for the current stream's cache. */
    val activeSlotKey: String? = null,
    /** Parsed timed subtitle cues for the active video. */
    val subtitleCues: List<SubtitleCue> = emptyList(),
    /** All available subtitle tracks across sources and local imports. */
    val availableSubtitles: List<SubtitleTrack> = emptyList(),
    /** Currently active subtitle track, or null if none selected/available. */
    val selectedSubtitle: SubtitleTrack? = null,
    /** True while fetching additional subtitle tracks across all streaming sources. */
    val isFetchingSubtitles: Boolean = false,
    /** Per-anime subtitle timing offset in ms (negative = earlier, positive = delayed). */
    val subtitleDelayMs: Long = 0L,
    /** Remembered preferred subtitle language/label for this anime. */
    val preferredSubtitleLang: String? = null,
    /** Raw subtitle text cached for standalone subtitle download. */
    val rawSubtitleText: String? = null,
    /** Live-editable, persisted subtitle styling configuration. */
    val subtitleStyle: SubtitleStyleConfig = SubtitleStyleConfig(),
    /** True while automatically resolving an alternate same-quality source. */
    val isFailoverInProgress: Boolean = false,
    /** True when all same-quality sources across providers failed and user action is required. */
    val areSameQualitySourcesExhausted: Boolean = false,
    /** Unique launch token so reopening the exact same episode always re-initializes cleanly. */
    val launchId: Long = 0L,
)

/**
 * ViewModel orchestrating per-anime audio/sub memory, seek-aware disk pre-buffering,
 * strict same-quality multi-source failover, quality switching, and pre-buffer-first downloads.
 */
@HiltViewModel
@Suppress("TooManyFunctions", "LongParameterList", "LargeClass")
class PlayerViewModel @Inject constructor(
    private val launchStore: PlayerLaunchStore,
    private val streamingRepository: StreamingRepository,
    private val downloadRepository: DownloadRepository,
    private val libraryRepository: LibraryRepository,
    val preBufferManager: PreBufferManager,
    private val externalPlayerLauncher: ExternalPlayerLauncher,
    private val preferencesRepository: PreferencesRepository,
    private val okHttpClient: OkHttpClient,
) : ViewModel() {

    private var subtitleLoadJob: Job? = null
    private var subtitleFetchAllJob: Job? = null
    private var backgroundRefreshJob: Job? = null
    private val failoverMutex = Mutex()
    private val failedSourceUrls = LinkedHashSet<String>()
    private val importedSubtitles = LinkedHashMap<String, String>()
    private var alternateProviderQueried = false

    @Volatile
    private var lastKnownPositionMs: Long = 0L

    private val _uiState = MutableStateFlow(PlayerUiState())
    /** Observable UI state for [PlayerScreen]. */
    val uiState: StateFlow<PlayerUiState> = _uiState.asStateFlow()

    init {
        observePreBufferAndPreferences()
        observeLaunchPayloads()
        observeSubtitleStyle()
    }

    private fun observePreBufferAndPreferences() {
        viewModelScope.launch {
            preBufferManager.state.collect { pb ->
                _uiState.update { state ->
                    if (state.isLocalFile) state else state.copy(preBufferState = pb)
                }
            }
        }
        viewModelScope.launch {
            preferencesRepository.preBufferEnabled.collect { raw ->
                val enabled = raw ?: true
                _uiState.update { it.copy(isPreBufferEnabled = enabled) }
                if (!enabled) {
                    preBufferManager.stopActivePreBuffer()
                }
            }
        }
        viewModelScope.launch {
            preBufferManager.failoverSuggestion.collect { event ->
                val current = _uiState.value
                if (!current.isLocalFile && event.slotKey == current.activeSlotKey) {
                    val resumeAt = lastKnownPositionMs.coerceAtLeast(current.targetSeekPositionMs)
                    AppLog.w(
                        VM_TAG,
                        "Pre-buffer triggered player source switch -> ${event.newSource.serverName} at ${resumeAt}ms",
                    )
                    _uiState.update { state ->
                        val updatedSources = (state.sources + event.newSource).distinctBy { it.url }
                        state.copy(
                            sources = updatedSources,
                            selectedSource = event.newSource,
                            targetSeekPositionMs = resumeAt,
                            errorMessage = null,
                            areSameQualitySourcesExhausted = false,
                            statusBanner = "Switched source: ${event.newSource.serverName} " +
                                "(${event.newSource.qualityLabel})",
                        )
                    }
                    loadSubtitlesForCurrentSource()
                }
            }
        }
    }

    private fun observeLaunchPayloads() {
        viewModelScope.launch {
            launchStore.pendingLaunch.collect { payload ->
                if (payload != null) {
                    initializeFromPayload(payload)
                }
            }
        }
    }

    private fun observeSubtitleStyle() {
        viewModelScope.launch {
            val typographyAndLayout = combine(
                preferencesRepository.subtitleFontFamily,
                preferencesRepository.subtitleFontSizeSp,
                preferencesRepository.subtitleVerticalPosition,
                preferencesRepository.subtitleWidthFraction,
            ) { font, size, pos, width ->
                SubtitleStyleConfig(
                    fontFamilyId = font ?: SUBTITLE_FONT_SANS_SERIF,
                    fontSizeSp = size ?: DEFAULT_SUBTITLE_FONT_SIZE_SP,
                    verticalPosition = pos ?: DEFAULT_SUBTITLE_VERTICAL_POSITION,
                    widthFraction = width ?: DEFAULT_SUBTITLE_WIDTH_FRACTION,
                )
            }
            val backgroundStyle = combine(
                preferencesRepository.subtitleBackgroundEnabled,
                preferencesRepository.subtitleBackgroundColorArgb,
                preferencesRepository.subtitleBackgroundOpacity,
            ) { enabled, colorArgb, opacity ->
                Triple(
                    enabled ?: true,
                    colorArgb ?: DEFAULT_SUBTITLE_BG_COLOR_ARGB,
                    opacity ?: DEFAULT_SUBTITLE_BG_OPACITY,
                )
            }
            val proTextStyle = combine(
                preferencesRepository.subtitleTextColorArgb,
                preferencesRepository.subtitleEdgeStyle,
                preferencesRepository.subtitleFontWeight,
                preferencesRepository.subtitleLineSpacing,
            ) { textColor, edgeStyle, weight, lineSpacing ->
                SubtitleStyleConfig(
                    textColorArgb = textColor ?: DEFAULT_SUBTITLE_TEXT_COLOR_ARGB,
                    edgeStyleId = edgeStyle ?: SUBTITLE_EDGE_OUTLINE,
                    fontWeightId = weight ?: SUBTITLE_WEIGHT_MEDIUM,
                    lineSpacingMultiplier = lineSpacing ?: DEFAULT_SUBTITLE_LINE_SPACING,
                )
            }
            combine(typographyAndLayout, backgroundStyle, proTextStyle) { base, (bgEnabled, bgColor, bgOpacity), pro ->
                base.copy(
                    backgroundEnabled = bgEnabled,
                    backgroundColorArgb = bgColor,
                    backgroundOpacity = bgOpacity,
                    textColorArgb = pro.textColorArgb,
                    edgeStyleId = pro.edgeStyleId,
                    fontWeightId = pro.fontWeightId,
                    lineSpacingMultiplier = pro.lineSpacingMultiplier,
                )
            }.collect { style ->
                _uiState.update { it.copy(subtitleStyle = style) }
            }
        }
    }

    @Suppress("LongMethod")
    private suspend fun initializeFromPayload(payload: PlayerLaunchPayload) {
        backgroundRefreshJob?.cancel()
        failedSourceUrls.clear()
        alternateProviderQueried = false

        val preBufferEnabled = preferencesRepository.preBufferEnabled.firstOrNull() != false
        val prefs = payload.anilistId?.let { libraryRepository.getEffectivePlaybackPrefs(it) }
        val resolvedAudio = prefs?.let { AudioTrack.safeValueOf(it.audioTrack) }
            ?: payload.streamBundle?.actualAudioTrack
            ?: AudioTrack.JAPANESE
        val resolvedSubs = prefs?.subtitlesEnabled ?: true
        val resolvedSubLang = prefs?.preferredSubtitleLang
        val resolvedSubDelay = prefs?.subtitleDelayMs ?: 0L
        val epResumePos = payload.anilistId?.let {
            libraryRepository.getEpisodeResumePositionMs(it, payload.episode)
        } ?: 0L
        val resumePos = when {
            epResumePos > 0L -> epResumePos
            prefs != null && prefs.lastEpisode == payload.episode -> prefs.lastPositionMs
            else -> 0L
        }
        lastKnownPositionMs = resumePos

        if (payload.isLocalFile) {
            preBufferManager.stopActivePreBuffer()
            val fileObj = payload.localVideoPath?.let(::File)
            val localTracks = payload.localSubtitlePath?.takeIf { it.isNotBlank() }?.let { subPath ->
                listOf(
                    SubtitleTrack(
                        url = subPath,
                        label = File(subPath).nameWithoutExtension.ifBlank { "Local Subtitle" },
                        sourceName = "Downloaded",
                        isDefault = true,
                        isLocal = true,
                    ),
                )
            }.orEmpty()
            val selectedLocalTrack = pickBestSubtitleTrack(localTracks, resolvedSubLang)
            AppLog.i(
                VM_TAG,
                "Init LOCAL playback ep=${payload.episode} exists=${fileObj?.exists()} " +
                    "size=${fileObj?.length() ?: 0L}B resume=${resumePos}ms path=${payload.localVideoPath}",
            )
            _uiState.value = PlayerUiState(
                anilistId = payload.anilistId,
                animeTitle = payload.animeTitle,
                coverUrl = payload.coverUrl,
                genres = payload.genres,
                providerId = null,
                episode = payload.episode,
                allEpisodes = payload.allEpisodes,
                isLocalFile = true,
                localVideoPath = payload.localVideoPath,
                localSubtitlePath = payload.localSubtitlePath,
                audioTrack = resolvedAudio,
                isSubtitlesEnabled = resolvedSubs,
                availableSubtitles = localTracks,
                selectedSubtitle = selectedLocalTrack,
                subtitleDelayMs = resolvedSubDelay,
                preferredSubtitleLang = resolvedSubLang,
                targetSeekPositionMs = resumePos,
                preBufferState = PreBufferState(isEnabled = preBufferEnabled),
                isPreBufferEnabled = preBufferEnabled,
                activeSlotKey = null,
                subtitleStyle = _uiState.value.subtitleStyle,
                launchId = payload.launchId,
            )
            loadSubtitlesForCurrentSource()
            return
        }

        val bundle = payload.streamBundle
        val rawActiveSource = bundle?.selectedSource
        val sources = bundle?.sources.orEmpty()
        val actualAudio = bundle?.actualAudioTrack ?: resolvedAudio
        val slotKey = if (rawActiveSource != null && payload.anilistId != null) {
            PreBufferPolicy.slotKey(payload.anilistId, payload.episode, rawActiveSource.qualityLabel, actualAudio.name)
        } else {
            null
        }
        val activeSource = if (slotKey != null && rawActiveSource != null) {
            preBufferManager.resolveReusableSource(slotKey, rawActiveSource)
        } else {
            rawActiveSource
        }
        val initialTracks = collectOnlineSubtitleTracks(bundle, sources, activeSource)
        val initialSelectedSub = pickBestSubtitleTrack(initialTracks, resolvedSubLang)

        AppLog.i(
            VM_TAG,
            "Init ONLINE playback ep=${payload.episode} quality=${activeSource?.qualityLabel} " +
                "server=${activeSource?.serverName} sources=${sources.size} resume=${resumePos}ms " +
                "preBufEnabled=$preBufferEnabled slot=$slotKey subs=${initialTracks.size}",
        )

        _uiState.value = PlayerUiState(
            anilistId = payload.anilistId,
            animeTitle = payload.animeTitle,
            coverUrl = payload.coverUrl,
            genres = payload.genres,
            providerId = payload.providerId,
            episode = payload.episode,
            allEpisodes = payload.allEpisodes,
            isLocalFile = false,
            sources = sources,
            selectedSource = activeSource,
            audioTrack = actualAudio,
            isSubtitlesEnabled = resolvedSubs,
            availableSubtitles = initialTracks,
            selectedSubtitle = initialSelectedSub,
            subtitleDelayMs = resolvedSubDelay,
            preferredSubtitleLang = resolvedSubLang,
            isDubFallback = bundle?.isDubFallback == true,
            targetSeekPositionMs = resumePos,
            preBufferState = preBufferManager.state.value,
            isPreBufferEnabled = preBufferEnabled,
            activeSlotKey = slotKey,
            subtitleStyle = _uiState.value.subtitleStyle,
            launchId = payload.launchId,
        )

        if (slotKey != null && activeSource != null) {
            if (preBufferEnabled) {
                val backups = StreamFailoverPolicy.sameQualityBackups(activeSource, sources)
                preBufferManager.startPreBuffer(
                    slotKey = slotKey,
                    source = activeSource,
                    startPositionMs = resumePos,
                    backupSources = backups,
                    anilistId = payload.anilistId ?: 0,
                    episode = payload.episode,
                    audioTrack = actualAudio.name,
                )
            } else {
                preBufferManager.stopActivePreBuffer()
            }
        }
        loadSubtitlesForCurrentSource()
        fetchAllSubtitleSources(quiet = true)

        if (sources.size <= 1 && !payload.providerId.isNullOrBlank() && payload.anilistId != null) {
            quietRefreshBackupSources(
                launchId = payload.launchId,
                providerId = payload.providerId,
                anilistId = payload.anilistId,
                episode = payload.episode,
                audioTrack = actualAudio,
                activeSource = activeSource,
                slotKey = slotKey,
            )
        }

        if (payload.anilistId != null) {
            libraryRepository.recordWatchHistory(
                anilistId = payload.anilistId,
                title = payload.animeTitle,
                coverUrl = payload.coverUrl,
                episodeWatched = payload.episode,
            )
        }
    }

    @Suppress("LongParameterList")
    private fun quietRefreshBackupSources(
        launchId: Long,
        providerId: String,
        anilistId: Int,
        episode: String,
        audioTrack: AudioTrack,
        activeSource: StreamSource?,
        slotKey: String?,
    ) {
        backgroundRefreshJob = viewModelScope.launch {
            val targetQuality = activeSource?.qualityLabel?.takeIf { it.isNotBlank() }
                ?: preferencesRepository.defaultStreamQuality.firstOrNull()
                ?: QualitySelector.standardQualities[3]
            val result = streamingRepository.fetchEpisodeStreams(
                providerId = providerId,
                episode = episode,
                requestedAudioTrack = audioTrack,
                preferredQuality = targetQuality,
            )
            result.onSuccess { freshBundle ->
                val state = _uiState.value
                if (state.launchId != launchId || state.isLocalFile) return@onSuccess
                val mergedSources = (state.sources + freshBundle.sources).distinctBy { it.url }
                _uiState.update { it.copy(sources = mergedSources) }
                if (slotKey != null &&
                    state.isPreBufferEnabled &&
                    !preBufferManager.isSlotComplete(slotKey)
                ) {
                    val primary = activeSource ?: freshBundle.selectedSource
                    val backups = StreamFailoverPolicy.sameQualityBackups(primary, mergedSources)
                    preBufferManager.startPreBuffer(
                        slotKey = slotKey,
                        source = primary,
                        startPositionMs = lastKnownPositionMs,
                        backupSources = backups,
                        anilistId = anilistId,
                        episode = episode,
                        audioTrack = audioTrack.name,
                    )
                }
            }
        }
    }

    /** Updates latest active playback timestamp and reprioritizes pre-buffering when user seeks. */
    fun onUserSeek(positionMs: Long) {
        val clamped = positionMs.coerceAtLeast(0L)
        lastKnownPositionMs = clamped
        val current = _uiState.value
        val slotKey = current.activeSlotKey
        if (!current.isLocalFile && current.isPreBufferEnabled && slotKey != null) {
            preBufferManager.updatePlaybackPosition(slotKey, clamped)
        }
    }

    /** Records current periodic playback timestamp for accurate failover resume. */
    fun updateActivePosition(positionMs: Long) {
        lastKnownPositionMs = positionMs.coerceAtLeast(0L)
    }

    /**
     * Switches automatically to the next healthy **exact same-quality** backup source on the current
     * provider, or queries alternate streaming providers (Miruro <-> HiAnime) when needed.
     * Never silently downgrades video quality.
     */
    @Suppress("LongMethod")
    fun tryFailoverSource(currentPositionMs: Long, reason: String) {
        viewModelScope.launch {
            failoverMutex.withLock {
                val current = _uiState.value
                if (current.isLocalFile || current.isLoading) return@withLock
                val currentSource = current.selectedSource ?: return@withLock
                val resumeAt = currentPositionMs.coerceAtLeast(lastKnownPositionMs)
                failedSourceUrls.add(currentSource.url)

                var candidatePool = current.sources
                var next = StreamFailoverPolicy.selectNextFailoverSource(
                    current = currentSource,
                    allSources = candidatePool,
                    failedUrls = failedSourceUrls,
                )

                if (next == null && !alternateProviderQueried && !current.providerId.isNullOrBlank()) {
                    alternateProviderQueried = true
                    _uiState.update {
                        it.copy(
                            isFailoverInProgress = true,
                            statusBanner = "Finding alternate ${currentSource.qualityLabel} source...",
                        )
                    }
                    val targetHeight = currentSource.height.takeIf { it > 0 }
                        ?: QualitySelector.parseHeight(currentSource.qualityLabel)
                    val altSources = streamingRepository.findAlternateSameQualitySources(
                        anilistId = current.anilistId,
                        candidateTitles = listOf(current.animeTitle),
                        currentProviderId = current.providerId,
                        episode = current.episode,
                        audioTrack = current.audioTrack,
                        targetHeight = targetHeight,
                        targetQualityLabel = currentSource.qualityLabel,
                    )
                    if (altSources.isNotEmpty()) {
                        candidatePool = (candidatePool + altSources).distinctBy { it.url }
                        next = StreamFailoverPolicy.selectNextFailoverSource(
                            current = currentSource,
                            allSources = candidatePool,
                            failedUrls = failedSourceUrls,
                        )
                    }
                }

                if (next != null) {
                    AppLog.w(
                        VM_TAG,
                        "Failover succeeded: ${currentSource.serverName} -> ${next.serverName} " +
                            "(${next.qualityLabel}) at ${resumeAt}ms reason=$reason",
                    )
                    val backups = StreamFailoverPolicy.sameQualityBackups(next, candidatePool, failedSourceUrls)
                    _uiState.update {
                        it.copy(
                            sources = candidatePool,
                            selectedSource = next,
                            targetSeekPositionMs = resumeAt,
                            isFailoverInProgress = false,
                            areSameQualitySourcesExhausted = false,
                            errorMessage = null,
                            statusBanner = "Switched source: ${next.serverName} (${next.qualityLabel})",
                        )
                    }
                    loadSubtitlesForCurrentSource()
                    val anilistId = current.anilistId
                    if (current.isPreBufferEnabled && anilistId != null) {
                        startPreBufferFor(anilistId, current.episode, next, current.audioTrack, resumeAt, backups)
                    }
                } else {
                    AppLog.e(
                        VM_TAG,
                        "All same-quality sources exhausted (${currentSource.qualityLabel}) " +
                            "slot=${current.activeSlotKey} reason=$reason",
                    )
                    _uiState.update {
                        it.copy(
                            sources = candidatePool,
                            isFailoverInProgress = false,
                            areSameQualitySourcesExhausted = true,
                            errorMessage = "All ${currentSource.qualityLabel} sources failed ($reason). " +
                                "Tap Retry or pick another quality.",
                        )
                    }
                }
            }
        }
    }

    /** Retries playback from [currentPositionMs], resetting failed source tracking. */
    fun retryPlayback(currentPositionMs: Long) {
        val current = _uiState.value
        val resumeAt = currentPositionMs.coerceAtLeast(0L)
        failedSourceUrls.clear()
        alternateProviderQueried = false
        _uiState.update {
            it.copy(
                errorMessage = null,
                areSameQualitySourcesExhausted = false,
                isFailoverInProgress = false,
                targetSeekPositionMs = resumeAt,
            )
        }
        val anilistId = current.anilistId
        val providerId = current.providerId
        if (!current.isLocalFile && !providerId.isNullOrBlank() && anilistId != null) {
            viewModelScope.launch {
                loadOnlineEpisode(
                    providerId = providerId,
                    anilistId = anilistId,
                    episode = current.episode,
                    audioTrack = current.audioTrack,
                    preservePositionMs = resumeAt,
                )
            }
        }
    }

    /** Switches to another quality/server source while preserving exact [currentPositionMs]. */
    fun selectQuality(source: StreamSource, currentPositionMs: Long) {
        val current = _uiState.value
        failedSourceUrls.clear()
        alternateProviderQueried = false
        lastKnownPositionMs = currentPositionMs
        AppLog.i(VM_TAG, "Selected quality=${source.qualityLabel} server=${source.serverName} at ${currentPositionMs}ms")
        _uiState.update {
            it.copy(
                selectedSource = source,
                targetSeekPositionMs = currentPositionMs,
                errorMessage = null,
                areSameQualitySourcesExhausted = false,
                statusBanner = "Quality: ${source.qualityLabel}",
            )
        }
        loadSubtitlesForCurrentSource()
        val anilistId = current.anilistId ?: return
        viewModelScope.launch {
            libraryRepository.savePlaybackPrefs(
                anilistId = anilistId,
                audioTrack = current.audioTrack.name,
                subtitlesEnabled = current.isSubtitlesEnabled,
                preferredQualityOverride = source.qualityLabel,
                lastEpisode = current.episode,
                lastPositionMs = currentPositionMs,
            )
            if (current.isPreBufferEnabled) {
                val backups = StreamFailoverPolicy.sameQualityBackups(source, current.sources)
                startPreBufferFor(anilistId, current.episode, source, current.audioTrack, currentPositionMs, backups)
            }
        }
    }

    /** Switches audio track (Japanese ↔ English Dub), persists choice for this anime, and reloads stream. */
    fun switchAudioTrack(track: AudioTrack, currentPositionMs: Long) {
        val current = _uiState.value
        if (current.isLocalFile || current.providerId.isNullOrBlank()) return
        val anilistId = current.anilistId ?: return
        AppLog.i(VM_TAG, "Switching audio track -> ${track.name} at ${currentPositionMs}ms")
        viewModelScope.launch {
            libraryRepository.savePlaybackPrefs(
                anilistId = anilistId,
                audioTrack = track.name,
                subtitlesEnabled = current.isSubtitlesEnabled,
                lastEpisode = current.episode,
                lastPositionMs = currentPositionMs,
            )
            loadOnlineEpisode(
                providerId = current.providerId,
                anilistId = anilistId,
                episode = current.episode,
                audioTrack = track,
                preservePositionMs = currentPositionMs,
            )
        }
    }

    /** Toggles subtitles ON/OFF and immediately persists the choice for this specific anime. */
    fun setSubtitlesEnabled(enabled: Boolean) {
        val current = _uiState.value
        _uiState.update {
            it.copy(
                isSubtitlesEnabled = enabled,
                statusBanner = if (enabled) "Subtitles ON" else "Subtitles OFF",
            )
        }
        val anilistId = current.anilistId ?: return
        viewModelScope.launch {
            libraryRepository.savePlaybackPrefs(
                anilistId = anilistId,
                audioTrack = current.audioTrack.name,
                subtitlesEnabled = enabled,
            )
        }
    }

    /** Selects a specific subtitle [track], enables subtitles, and persists the language preference per anime. */
    fun selectSubtitleTrack(track: SubtitleTrack) {
        val current = _uiState.value
        _uiState.update {
            it.copy(
                selectedSubtitle = track,
                isSubtitlesEnabled = true,
                preferredSubtitleLang = track.label,
                statusBanner = "Subtitle: ${track.label}",
            )
        }
        loadSubtitlesForCurrentSource()
        val anilistId = current.anilistId ?: return
        viewModelScope.launch {
            libraryRepository.savePlaybackPrefs(
                anilistId = anilistId,
                audioTrack = current.audioTrack.name,
                subtitlesEnabled = true,
                preferredSubtitleLang = track.label,
            )
        }
    }

    /** Queries all streaming sources (Miruro & HiAnime, Sub & Dub) for subtitle tracks of the active episode. */
    fun fetchAllSubtitleSources(quiet: Boolean = false) {
        val current = _uiState.value
        if (current.isLocalFile) return
        val launchId = current.launchId
        val episode = current.episode
        subtitleFetchAllJob?.cancel()
        subtitleFetchAllJob = viewModelScope.launch {
            _uiState.update { it.copy(isFetchingSubtitles = true) }
            val fetched = streamingRepository.fetchAllEpisodeSubtitles(
                anilistId = current.anilistId,
                candidateTitles = listOf(current.animeTitle),
                currentProviderId = current.providerId,
                episode = episode,
            )
            val latest = _uiState.value
            if (latest.launchId != launchId || latest.episode != episode) return@launch
            val merged = (latest.availableSubtitles + fetched).distinctBy { it.url }
            val newlySelected = latest.selectedSubtitle ?: pickBestSubtitleTrack(merged, latest.preferredSubtitleLang)
            val shouldLoadCues = latest.selectedSubtitle == null && newlySelected != null
            _uiState.update {
                it.copy(
                    availableSubtitles = merged,
                    selectedSubtitle = newlySelected,
                    isFetchingSubtitles = false,
                    statusBanner = if (!quiet) {
                        if (fetched.isNotEmpty()) {
                            "Loaded ${merged.size} subtitle track(s)"
                        } else {
                            "No additional subtitles found"
                        }
                    } else {
                        it.statusBanner
                    },
                )
            }
            if (shouldLoadCues) {
                loadSubtitlesForCurrentSource()
            }
        }
    }

    /** Imports a user-selected local subtitle file (`.srt`, `.vtt`, `.ass`, `.ssa`, `.sbv`, `.sub`, `.ttml`, `.lrc`). */
    fun importLocalSubtitle(displayName: String, bytes: ByteArray) {
        val cleanName = displayName.trim().ifBlank { "Imported Subtitle" }
        val decoded = SubtitleParser.decodeSubtitleBytes(bytes)
        val cues = SubtitleParser.parse(decoded)
        if (cues.isEmpty()) {
            _uiState.update { it.copy(statusBanner = "Unsupported or empty subtitle file") }
            return
        }
        val trackUrl = "imported://${System.nanoTime()}/$cleanName"
        importedSubtitles[trackUrl] = decoded
        val importedTrack = SubtitleTrack(
            url = trackUrl,
            label = cleanName,
            sourceName = "Imported",
            isDefault = true,
            isLocal = true,
        )
        val current = _uiState.value
        val updatedTracks = (listOf(importedTrack) + current.availableSubtitles).distinctBy { it.url }
        _uiState.update {
            it.copy(
                availableSubtitles = updatedTracks,
                selectedSubtitle = importedTrack,
                isSubtitlesEnabled = true,
                subtitleCues = cues,
                rawSubtitleText = decoded,
                statusBanner = "Imported $cleanName (${cues.size} cues)",
            )
        }
    }

    /** Adjusts subtitle timing offset by [deltaMs] (negative = earlier, positive = delayed) and persists per anime. */
    fun adjustSubtitleDelay(deltaMs: Long) {
        setSubtitleDelayMs(_uiState.value.subtitleDelayMs + deltaMs)
    }

    /** Sets subtitle timing offset to [delayMs] clamped within ±30s and persists per anime. */
    fun setSubtitleDelayMs(delayMs: Long) {
        val current = _uiState.value
        val clamped = delayMs.coerceIn(-MAX_SUB_DELAY_ABS_MS, MAX_SUB_DELAY_ABS_MS)
        _uiState.update { it.copy(subtitleDelayMs = clamped) }
        val anilistId = current.anilistId ?: return
        viewModelScope.launch {
            libraryRepository.savePlaybackPrefs(
                anilistId = anilistId,
                audioTrack = current.audioTrack.name,
                subtitlesEnabled = current.isSubtitlesEnabled,
                subtitleDelayMs = clamped,
            )
        }
    }

    /** Resets per-anime subtitle timing offset to `0ms`. */
    fun resetSubtitleDelay() {
        setSubtitleDelayMs(0L)
    }

    /** Loads the next or previous episode in [PlayerUiState.allEpisodes]. */
    fun navigateEpisode(targetEpisode: String) {
        val current = _uiState.value
        val providerId = current.providerId ?: return
        val anilistId = current.anilistId ?: return
        AppLog.i(VM_TAG, "Navigating episode ${current.episode} -> $targetEpisode")
        viewModelScope.launch {
            val epResumeMs = libraryRepository.getEpisodeResumePositionMs(anilistId, targetEpisode)
            loadOnlineEpisode(
                providerId = providerId,
                anilistId = anilistId,
                episode = targetEpisode,
                audioTrack = current.audioTrack,
                preservePositionMs = epResumeMs,
            )
            libraryRepository.recordWatchHistory(
                anilistId = anilistId,
                title = current.animeTitle,
                coverUrl = current.coverUrl,
                episodeWatched = targetEpisode,
            )
        }
    }

    /** Updates playback speed multiplier. */
    fun setPlaybackSpeed(speed: Float) {
        _uiState.update { it.copy(playbackSpeed = speed) }
    }

    /** Cycles video aspect ratio / zoom scaling mode. */
    fun cycleAspectMode() {
        val modes = VideoAspectMode.entries
        _uiState.update { state ->
            val next = modes[(modes.indexOf(state.aspectMode) + 1) % modes.size]
            state.copy(aspectMode = next, statusBanner = "Aspect: ${next.label}")
        }
    }

    /** Persists resume playback position and active watch time for the active anime & episode. */
    fun savePlaybackProgress(
        positionMs: Long,
        durationMs: Long = 0L,
        activeWatchDeltaMs: Long = 0L,
    ) {
        lastKnownPositionMs = positionMs.coerceAtLeast(0L)
        val current = _uiState.value
        val anilistId = current.anilistId ?: return
        viewModelScope.launch {
            libraryRepository.savePlaybackPrefs(
                anilistId = anilistId,
                audioTrack = current.audioTrack.name,
                subtitlesEnabled = current.isSubtitlesEnabled,
                lastEpisode = current.episode,
                lastPositionMs = positionMs,
            )
            if (activeWatchDeltaMs > 0L || positionMs > 0L || durationMs > 0L) {
                libraryRepository.recordActiveWatchProgress(
                    anilistId = anilistId,
                    episodeNumber = current.episode,
                    activeDeltaMs = activeWatchDeltaMs.coerceAtLeast(0L),
                    durationMs = durationMs,
                    animeTitle = current.animeTitle,
                    coverUrl = current.coverUrl,
                    lastPositionMs = positionMs,
                    genreNames = current.genres,
                )
            }
        }
    }

    /** Updates subtitle font family in real time and persists to preferences. */
    fun setSubtitleFontFamily(fontFamilyId: String) {
        _uiState.update { it.copy(subtitleStyle = it.subtitleStyle.copy(fontFamilyId = fontFamilyId)) }
        viewModelScope.launch { preferencesRepository.setSubtitleFontFamily(fontFamilyId) }
    }

    /** Updates subtitle font size in sp in real time and persists to preferences. */
    fun setSubtitleFontSize(sizeSp: Float) {
        val clamped = sizeSp.coerceIn(MIN_SUB_FONT_SP, MAX_SUB_FONT_SP)
        _uiState.update { it.copy(subtitleStyle = it.subtitleStyle.copy(fontSizeSp = clamped)) }
        viewModelScope.launch { preferencesRepository.setSubtitleFontSizeSp(clamped) }
    }

    /** Updates subtitle vertical position (0 = bottom, 1 = top) in real time and persists. */
    fun setSubtitleVerticalPosition(position: Float) {
        val clamped = position.coerceIn(0f, 1f)
        _uiState.update { it.copy(subtitleStyle = it.subtitleStyle.copy(verticalPosition = clamped)) }
        viewModelScope.launch { preferencesRepository.setSubtitleVerticalPosition(clamped) }
    }

    /** Updates subtitle width fraction (0.4..1.0) in real time and persists. */
    fun setSubtitleWidthFraction(widthFraction: Float) {
        val clamped = widthFraction.coerceIn(MIN_SUB_WIDTH_FRAC, 1.0f)
        _uiState.update { it.copy(subtitleStyle = it.subtitleStyle.copy(widthFraction = clamped)) }
        viewModelScope.launch { preferencesRepository.setSubtitleWidthFraction(clamped) }
    }

    /** Toggles whether subtitle background is shown in real time and persists. */
    fun setSubtitleBackgroundEnabled(enabled: Boolean) {
        _uiState.update { it.copy(subtitleStyle = it.subtitleStyle.copy(backgroundEnabled = enabled)) }
        viewModelScope.launch { preferencesRepository.setSubtitleBackgroundEnabled(enabled) }
    }

    /** Updates subtitle background ARGB color in real time and persists. */
    fun setSubtitleBackgroundColor(argb: Long) {
        _uiState.update { it.copy(subtitleStyle = it.subtitleStyle.copy(backgroundColorArgb = argb)) }
        viewModelScope.launch { preferencesRepository.setSubtitleBackgroundColorArgb(argb) }
    }

    /** Updates subtitle background opacity (0..1) in real time and persists. */
    fun setSubtitleBackgroundOpacity(opacity: Float) {
        val clamped = opacity.coerceIn(0f, 1f)
        _uiState.update { it.copy(subtitleStyle = it.subtitleStyle.copy(backgroundOpacity = clamped)) }
        viewModelScope.launch { preferencesRepository.setSubtitleBackgroundOpacity(clamped) }
    }

    /** Updates subtitle text ARGB color in real time and persists. */
    fun setSubtitleTextColor(argb: Long) {
        _uiState.update { it.copy(subtitleStyle = it.subtitleStyle.copy(textColorArgb = argb)) }
        viewModelScope.launch { preferencesRepository.setSubtitleTextColorArgb(argb) }
    }

    /** Updates subtitle edge style (`OUTLINE`, `SHADOW`, `NONE`) in real time and persists. */
    fun setSubtitleEdgeStyle(edgeStyleId: String) {
        _uiState.update { it.copy(subtitleStyle = it.subtitleStyle.copy(edgeStyleId = edgeStyleId)) }
        viewModelScope.launch { preferencesRepository.setSubtitleEdgeStyle(edgeStyleId) }
    }

    /** Updates subtitle font weight (`NORMAL`, `MEDIUM`, `BOLD`) in real time and persists. */
    fun setSubtitleFontWeight(weightId: String) {
        _uiState.update { it.copy(subtitleStyle = it.subtitleStyle.copy(fontWeightId = weightId)) }
        viewModelScope.launch { preferencesRepository.setSubtitleFontWeight(weightId) }
    }

    /** Updates subtitle line-height multiplier (`1.0..1.6`) in real time and persists. */
    fun setSubtitleLineSpacing(multiplier: Float) {
        val clamped = multiplier.coerceIn(MIN_SUB_LINE_SPACING, MAX_SUB_LINE_SPACING)
        _uiState.update { it.copy(subtitleStyle = it.subtitleStyle.copy(lineSpacingMultiplier = clamped)) }
        viewModelScope.launch { preferencesRepository.setSubtitleLineSpacing(clamped) }
    }

    /** Resets all subtitle style settings to their default values and persists. */
    fun resetSubtitleStyle() {
        val defaults = SubtitleStyleConfig()
        _uiState.update { it.copy(subtitleStyle = defaults) }
        viewModelScope.launch {
            preferencesRepository.setSubtitleFontFamily(defaults.fontFamilyId)
            preferencesRepository.setSubtitleFontSizeSp(defaults.fontSizeSp)
            preferencesRepository.setSubtitleVerticalPosition(defaults.verticalPosition)
            preferencesRepository.setSubtitleWidthFraction(defaults.widthFraction)
            preferencesRepository.setSubtitleBackgroundEnabled(defaults.backgroundEnabled)
            preferencesRepository.setSubtitleBackgroundColorArgb(defaults.backgroundColorArgb)
            preferencesRepository.setSubtitleBackgroundOpacity(defaults.backgroundOpacity)
            preferencesRepository.setSubtitleTextColorArgb(defaults.textColorArgb)
            preferencesRepository.setSubtitleEdgeStyle(defaults.edgeStyleId)
            preferencesRepository.setSubtitleFontWeight(defaults.fontWeightId)
            preferencesRepository.setSubtitleLineSpacing(defaults.lineSpacingMultiplier)
        }
    }

    /** Enqueues a unified pre-buffer-first download of the active episode (video + optional subtitle). */
    fun downloadCurrentEpisode(includeSubtitle: Boolean = true) {
        val current = _uiState.value
        if (current.isLocalFile) return
        val source = current.selectedSource ?: return
        val anilistId = current.anilistId ?: return
        val backups = StreamFailoverPolicy.sameQualityBackups(source, current.sources)
        val alreadyFull = preBufferManager.isSlotComplete(current.activeSlotKey)
        viewModelScope.launch {
            downloadRepository.enqueueDownload(
                anilistId = anilistId,
                animeTitle = current.animeTitle,
                coverUrl = current.coverUrl,
                episodeNumber = current.episode,
                audioTrack = current.audioTrack,
                source = source,
                includeSubtitle = includeSubtitle,
                backupSources = backups,
                candidateTitles = listOf(current.animeTitle),
                providerId = current.providerId,
            )
            val prefix = if (alreadyFull) "Saving pre-buffered" else "Pre-buffering & downloading"
            val label = if (includeSubtitle && !source.subtitleUrl.isNullOrBlank()) {
                "$prefix video & subtitle"
            } else {
                "$prefix video"
            }
            _uiState.update {
                it.copy(statusBanner = label)
            }
        }
    }

    /** Downloads [track] (or the currently active subtitle) to `Downloads/AniGooli` for the user's Files app. */
    fun downloadSubtitleTrack(track: SubtitleTrack? = null) {
        val current = _uiState.value
        val targetTrack = track ?: current.selectedSubtitle
        viewModelScope.launch {
            val rawText = when {
                targetTrack != null && targetTrack.url.startsWith("imported://") -> {
                    importedSubtitles[targetTrack.url]
                }
                targetTrack != null && targetTrack.isLocal -> {
                    withContext(Dispatchers.IO) {
                        runCatching { File(targetTrack.url).readText(Charsets.UTF_8) }.getOrNull()
                    }
                }
                targetTrack != null && targetTrack == current.selectedSubtitle && !current.rawSubtitleText.isNullOrBlank() -> {
                    current.rawSubtitleText
                }
                targetTrack != null -> {
                    withContext(Dispatchers.IO) {
                        fetchSubtitleText(targetTrack.url, current.userAgent, targetTrack.referer, targetTrack.origin)
                            ?: fetchSubtitleText(targetTrack.url, current.userAgent, "", "")
                    }
                }
                else -> {
                    val subUrl = current.selectedSource?.subtitleUrl?.takeIf { it.isNotBlank() }
                    current.rawSubtitleText?.takeIf { it.isNotBlank() } ?: withContext(Dispatchers.IO) {
                        if (current.isLocalFile) {
                            val path = current.localSubtitlePath?.takeIf { it.isNotBlank() } ?: return@withContext null
                            runCatching { File(path).readText(Charsets.UTF_8) }.getOrNull()
                        } else {
                            val source = current.selectedSource ?: return@withContext null
                            val url = subUrl ?: return@withContext null
                            fetchSubtitleText(url, current.userAgent, source.referer, source.origin)
                                ?: fetchSubtitleText(url, current.userAgent, "", "")
                        }
                    }
                }
            }
            if (rawText.isNullOrBlank()) {
                _uiState.update { it.copy(statusBanner = "No subtitle available to download") }
                return@launch
            }
            val sourceUrlOrPath = targetTrack?.url
                ?: current.selectedSource?.subtitleUrl
                ?: current.localSubtitlePath
                ?: ""
            val ext = detectSubtitleExtension(sourceUrlOrPath)
            val result = downloadRepository.saveSubtitleFile(
                animeTitle = current.animeTitle,
                episodeNumber = current.episode,
                extension = ext,
                content = rawText,
                languageLabel = targetTrack?.label,
            )
            result.onSuccess { savedPath ->
                _uiState.update { it.copy(statusBanner = "Subtitle saved to $savedPath") }
            }.onFailure { err ->
                _uiState.update {
                    it.copy(statusBanner = "Subtitle download failed: ${err.message ?: "Error"}")
                }
            }
        }
    }

    /** Downloads only the active episode's subtitle file into the device Downloads/AniGooli folder. */
    fun downloadSubtitleOnly() {
        downloadSubtitleTrack(null)
    }

    /** Opens the currently playing video (online or local) in external MPV (`is.xyz.mpv`). */
    fun openInMpv(): Boolean {
        val current = _uiState.value
        val activeSubUrl = current.selectedSubtitle?.url?.takeIf { !current.selectedSubtitle.isLocal }
            ?: current.selectedSource?.subtitleUrl
        return if (current.isLocalFile) {
            val path = current.localVideoPath ?: return false
            externalPlayerLauncher.launchMpv(
                title = "${current.animeTitle} - Episode ${current.episode}",
                urlOrPath = path,
                isLocalFile = true,
                subtitleUrl = current.localSubtitlePath,
            )
        } else {
            val source = current.selectedSource ?: return false
            externalPlayerLauncher.launchMpv(
                title = "${current.animeTitle} - Episode ${current.episode}",
                urlOrPath = source.url,
                isLocalFile = false,
                referer = source.referer,
                origin = source.origin,
                audioUrl = source.audioUrl,
                subtitleUrl = if (current.isSubtitlesEnabled) activeSubUrl else null,
            )
        }
    }

    /** Clears transient status banner message. */
    fun clearStatusBanner() {
        _uiState.update { it.copy(statusBanner = null) }
    }

    @Suppress("LongMethod")
    private suspend fun loadOnlineEpisode(
        providerId: String,
        anilistId: Int,
        episode: String,
        audioTrack: AudioTrack,
        preservePositionMs: Long,
    ) {
        failedSourceUrls.clear()
        alternateProviderQueried = false
        lastKnownPositionMs = preservePositionMs
        _uiState.update {
            it.copy(
                isLoading = true,
                errorMessage = null,
                areSameQualitySourcesExhausted = false,
            )
        }
        val prefs = libraryRepository.getEffectivePlaybackPrefs(anilistId)
        val preferredQuality = prefs.preferredQualityOverride
            ?: preferencesRepository.defaultStreamQuality.firstOrNull()
            ?: QualitySelector.standardQualities[3]

        val preBufEnabled = preferencesRepository.preBufferEnabled.firstOrNull() != false
        val cachedLaunch = preBufferManager.findCachedSlotForLaunch(
            anilistId = anilistId,
            episode = episode,
            preferredQuality = preferredQuality,
            preferredAudioName = audioTrack.name,
        )
        if (cachedLaunch != null && (cachedLaunch.isComplete || cachedLaunch.coversPosition(preservePositionMs))) {
            val cachedTracks = collectOnlineSubtitleTracks(null, listOf(cachedLaunch.source), cachedLaunch.source)
            val chosenSub = pickBestSubtitleTrack(cachedTracks, _uiState.value.preferredSubtitleLang)
            _uiState.update {
                it.copy(
                    episode = episode,
                    sources = listOf(cachedLaunch.source),
                    selectedSource = cachedLaunch.source,
                    audioTrack = AudioTrack.safeValueOf(cachedLaunch.meta.audioTrack),
                    availableSubtitles = cachedTracks,
                    selectedSubtitle = chosenSub,
                    subtitleCues = emptyList(),
                    rawSubtitleText = null,
                    isDubFallback = false,
                    targetSeekPositionMs = preservePositionMs,
                    activeSlotKey = cachedLaunch.slotKey,
                    isPreBufferEnabled = preBufEnabled,
                    isLoading = false,
                )
            }
            loadSubtitlesForCurrentSource()
            fetchAllSubtitleSources(quiet = true)
            if (preBufEnabled) {
                preBufferManager.startPreBuffer(
                    slotKey = cachedLaunch.slotKey,
                    source = cachedLaunch.source,
                    startPositionMs = preservePositionMs,
                    anilistId = anilistId,
                    episode = episode,
                    audioTrack = cachedLaunch.meta.audioTrack,
                )
            }
            if (!cachedLaunch.isComplete) {
                quietRefreshBackupSources(
                    launchId = _uiState.value.launchId,
                    providerId = providerId,
                    anilistId = anilistId,
                    episode = episode,
                    audioTrack = audioTrack,
                    activeSource = cachedLaunch.source,
                    slotKey = cachedLaunch.slotKey,
                )
            }
            return
        }

        val result = streamingRepository.fetchEpisodeStreams(
            providerId = providerId,
            episode = episode,
            requestedAudioTrack = audioTrack,
            preferredQuality = preferredQuality,
        )
        result.onSuccess { bundle: EpisodeStreamBundle ->
            val slotKey = PreBufferPolicy.slotKey(
                anilistId = anilistId,
                episode = episode,
                qualityLabel = bundle.selectedSource.qualityLabel,
                audioTrack = bundle.actualAudioTrack.name,
            )
            val resolvedSource = preBufferManager.resolveReusableSource(slotKey, bundle.selectedSource)
            val tracks = collectOnlineSubtitleTracks(bundle, bundle.sources, resolvedSource)
            val chosenSub = pickBestSubtitleTrack(tracks, _uiState.value.preferredSubtitleLang)
            _uiState.update {
                it.copy(
                    episode = episode,
                    sources = bundle.sources,
                    selectedSource = resolvedSource,
                    audioTrack = bundle.actualAudioTrack,
                    availableSubtitles = tracks,
                    selectedSubtitle = chosenSub,
                    subtitleCues = emptyList(),
                    rawSubtitleText = null,
                    isDubFallback = bundle.isDubFallback,
                    targetSeekPositionMs = preservePositionMs,
                    activeSlotKey = slotKey,
                    isPreBufferEnabled = preBufEnabled,
                    isLoading = false,
                    statusBanner = if (bundle.isDubFallback) {
                        "English Dub unavailable — playing Japanese"
                    } else null,
                )
            }
            loadSubtitlesForCurrentSource()
            fetchAllSubtitleSources(quiet = true)
            if (preBufEnabled) {
                val backups = StreamFailoverPolicy.sameQualityBackups(resolvedSource, bundle.sources)
                preBufferManager.startPreBuffer(
                    slotKey = slotKey,
                    source = resolvedSource,
                    startPositionMs = preservePositionMs,
                    backupSources = backups,
                    anilistId = anilistId,
                    episode = episode,
                    audioTrack = bundle.actualAudioTrack.name,
                )
            }
        }.onFailure { err ->
            if (err is CancellationException) throw err
            val cached = preBufferManager.findCachedSourceForEpisode(
                anilistId = anilistId,
                episode = episode,
                preferredAudioName = audioTrack.name,
            )
            if (cached != null) {
                val slotKey = PreBufferPolicy.slotKey(
                    anilistId = anilistId,
                    episode = episode,
                    qualityLabel = cached.qualityLabel,
                    audioTrack = audioTrack.name,
                )
                _uiState.update {
                    it.copy(
                        episode = episode,
                        sources = listOf(cached),
                        selectedSource = cached,
                        audioTrack = audioTrack,
                        targetSeekPositionMs = preservePositionMs,
                        activeSlotKey = slotKey,
                        isLoading = false,
                        statusBanner = "Offline — playing pre-buffered cache",
                    )
                }
                if (preBufEnabled) {
                    preBufferManager.startPreBuffer(
                        slotKey = slotKey,
                        source = cached,
                        startPositionMs = preservePositionMs,
                        anilistId = anilistId,
                        episode = episode,
                        audioTrack = audioTrack.name,
                    )
                }
            } else {
                _uiState.update {
                    it.copy(isLoading = false, errorMessage = err.message ?: "Failed to load episode $episode")
                }
            }
        }
    }

    /** Ensures pre-buffering is active for the current online episode (respecting global toggle). */
    fun ensurePreBufferRunning() {
        val current = _uiState.value
        if (current.isLocalFile || !current.isPreBufferEnabled) return
        val anilistId = current.anilistId ?: return
        val source = current.selectedSource ?: return
        val backups = StreamFailoverPolicy.sameQualityBackups(source, current.sources)
        startPreBufferFor(anilistId, current.episode, source, current.audioTrack, lastKnownPositionMs, backups)
    }

    @Suppress("LongParameterList")
    private fun startPreBufferFor(
        anilistId: Int,
        episode: String,
        source: StreamSource,
        audioTrack: AudioTrack,
        startPosMs: Long,
        backupSources: List<StreamSource>,
    ) {
        val slotKey = PreBufferPolicy.slotKey(anilistId, episode, source.qualityLabel, audioTrack.name)
        _uiState.update { it.copy(activeSlotKey = slotKey) }
        preBufferManager.startPreBuffer(
            slotKey = slotKey,
            source = source,
            startPositionMs = startPosMs,
            backupSources = backupSources,
            anilistId = anilistId,
            episode = episode,
            audioTrack = audioTrack.name,
        )
    }

    private fun loadSubtitlesForCurrentSource() {
        subtitleLoadJob?.cancel()
        val current = _uiState.value
        subtitleLoadJob = viewModelScope.launch {
            val (rawText, cues) = withContext(Dispatchers.IO) {
                val track = current.selectedSubtitle
                when {
                    track != null && track.url.startsWith("imported://") -> {
                        val importedRaw = importedSubtitles[track.url]
                        importedRaw to (importedRaw?.let { SubtitleParser.parse(it) } ?: emptyList())
                    }
                    track != null && track.isLocal -> {
                        val bytes = runCatching { File(track.url).readBytes() }.getOrNull()
                        val text = bytes?.let { SubtitleParser.decodeSubtitleBytes(it) }
                        text to (text?.let { SubtitleParser.parse(it) } ?: emptyList())
                    }
                    track != null -> {
                        val raw = fetchSubtitleText(
                            url = track.url,
                            userAgent = current.userAgent,
                            referer = track.referer,
                            origin = track.origin,
                        ) ?: fetchSubtitleText(
                            url = track.url,
                            userAgent = current.userAgent,
                            referer = "",
                            origin = "",
                        )
                        if (raw.isNullOrBlank()) {
                            null to emptyList()
                        } else {
                            raw to SubtitleParser.parse(raw)
                        }
                    }
                    current.isLocalFile -> {
                        val path = current.localSubtitlePath?.takeIf { it.isNotBlank() }
                            ?: return@withContext (null to emptyList())
                        val bytes = runCatching { File(path).readBytes() }.getOrNull()
                        val text = bytes?.let { SubtitleParser.decodeSubtitleBytes(it) }
                        text to (text?.let { SubtitleParser.parse(it) } ?: emptyList())
                    }
                    else -> {
                        val source = current.selectedSource ?: return@withContext (null to emptyList())
                        val subUrl = source.subtitleUrl?.takeIf { it.isNotBlank() }
                            ?: return@withContext (null to emptyList())
                        val raw = fetchSubtitleText(
                            url = subUrl,
                            userAgent = current.userAgent,
                            referer = source.referer,
                            origin = source.origin,
                        ) ?: fetchSubtitleText(
                            url = subUrl,
                            userAgent = current.userAgent,
                            referer = "",
                            origin = "",
                        )
                        if (raw.isNullOrBlank()) {
                            null to emptyList()
                        } else {
                            raw to SubtitleParser.parse(raw)
                        }
                    }
                }
            }
            _uiState.update { it.copy(subtitleCues = cues, rawSubtitleText = rawText) }
        }
    }

    private fun collectOnlineSubtitleTracks(
        bundle: EpisodeStreamBundle?,
        sources: List<StreamSource>,
        activeSource: StreamSource?,
    ): List<SubtitleTrack> {
        val list = ArrayList<SubtitleTrack>()
        bundle?.subtitles?.let { list.addAll(it) }
        activeSource?.subtitles?.let { list.addAll(it) }
        sources.forEach { src ->
            list.addAll(src.subtitles)
            val fallbackUrl = src.subtitleUrl?.takeIf { it.isNotBlank() }
            if (fallbackUrl != null && list.none { it.url == fallbackUrl }) {
                list.add(
                    SubtitleTrack(
                        url = fallbackUrl,
                        label = "English",
                        language = "en",
                        sourceName = src.serverName,
                        isDefault = true,
                        referer = src.referer,
                        origin = src.origin,
                    ),
                )
            }
        }
        return list.distinctBy { it.url }
    }

    private fun pickBestSubtitleTrack(
        tracks: List<SubtitleTrack>,
        preferredLang: String?,
    ): SubtitleTrack? {
        if (tracks.isEmpty()) return null
        if (!preferredLang.isNullOrBlank()) {
            tracks.firstOrNull {
                it.label.equals(preferredLang, ignoreCase = true) ||
                    it.language.equals(preferredLang, ignoreCase = true)
            }?.let { return it }
            val preferredCanonical = SubtitleLanguageGrouper.canonicalLanguage(preferredLang, preferredLang)
            if (preferredCanonical != SubtitleLanguageGrouper.OTHER) {
                tracks.firstOrNull {
                    SubtitleLanguageGrouper.canonicalLanguage(it) == preferredCanonical
                }?.let { return it }
            }
            tracks.firstOrNull {
                it.label.contains(preferredLang, ignoreCase = true)
            }?.let { return it }
        }
        return tracks.firstOrNull {
            it.isDefault && SubtitleLanguageGrouper.canonicalLanguage(it) == SubtitleLanguageGrouper.ENGLISH
        } ?: tracks.firstOrNull {
            SubtitleLanguageGrouper.canonicalLanguage(it) == SubtitleLanguageGrouper.ENGLISH
        } ?: tracks.firstOrNull { it.isDefault } ?: tracks.first()
    }

    private fun detectSubtitleExtension(urlOrPath: String): String {
        val lower = urlOrPath.lowercase()
        return when {
            lower.contains(".srt") -> "srt"
            lower.contains(".ass") -> "ass"
            lower.contains(".ssa") -> "ssa"
            else -> "vtt"
        }
    }

    private fun fetchSubtitleText(
        url: String,
        userAgent: String,
        referer: String,
        origin: String,
    ): String? = runCatching {
        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", userAgent)
        if (referer.isNotBlank()) builder.header("Referer", referer)
        if (origin.isNotBlank()) builder.header("Origin", origin)
        okHttpClient.newCall(builder.build()).execute().use { resp ->
            if (resp.isSuccessful) resp.body?.string() else null
        }
    }.getOrNull()
}
