package com.imashnake.animite.media

import android.app.DownloadManager
import android.os.Environment
import androidx.core.net.toUri
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.navigation.toRoute
import com.anigooli.core.logging.AppLog
import com.anigooli.downloads.DownloadEpisodeEntity
import com.anigooli.downloads.DownloadRepository
import com.anigooli.downloads.PreBufferManager
import com.anigooli.library.AnimeTitleNormalizer
import com.anigooli.library.LibraryRepository
import com.anigooli.streaming.AudioTrack
import com.anigooli.streaming.CensorshipVersion
import com.anigooli.streaming.EpisodePlayerNavigator
import com.anigooli.streaming.EpisodeStreamBundle
import com.anigooli.streaming.Hanime1Parser
import com.anigooli.streaming.HentaiStreamParser
import com.anigooli.streaming.HentaimamaParser
import com.anigooli.streaming.JikanAnimeInfo
import com.anigooli.streaming.JikanMetadataClient
import com.anigooli.streaming.ProviderAnimeDetails
import com.anigooli.streaming.QualitySelector
import com.anigooli.streaming.ResolvedAnimeVersions
import com.anigooli.streaming.StreamingRepository
import com.imashnake.animite.api.anilist.AnilistMediaRepository
import com.imashnake.animite.api.anilist.FranchiseResolver
import com.imashnake.animite.api.anilist.OrganizedFranchise
import com.imashnake.animite.api.anilist.sanitize.media.Media
import com.imashnake.animite.api.anilist.type.MediaType
import com.imashnake.animite.api.preferences.CENSORSHIP_UNCENSORED
import com.imashnake.animite.api.preferences.MANGA_SORT_NEWEST_FIRST
import com.imashnake.animite.api.preferences.MANGA_SORT_OLDEST_FIRST
import com.imashnake.animite.api.preferences.PLAYER_MPV
import com.imashnake.animite.api.preferences.PreferencesRepository
import com.imashnake.animite.core.resource.Resource
import com.imashnake.animite.core.resource.Resource.Companion.asResource
import com.imashnake.animite.core.ui.Constants
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import javax.inject.Inject

private const val STOP_TIMEOUT_MS = 5_000L

/** Streaming episode list and active download state for an anime page. */
data class StreamingEpisodesUiState(
    /** True while resolving the provider show ID and episode numbers. */
    val isLoading: Boolean = false,
    /** Provider show ID if matched. */
    val providerId: String? = null,
    /** Available uncensored/censored provider entries when resolved. */
    val availableVersions: ResolvedAnimeVersions? = null,
    /** Available Japanese / subbed episode strings (e.g. ["1", "2", ...]). */
    val subEpisodes: List<String> = emptyList(),
    /** Available English dubbed episode strings (empty if no dub exists). */
    val dubEpisodes: List<String> = emptyList(),
    /** True once English dub availability/count has been checked for the loaded provider. */
    val dubChecked: Boolean = false,
    /** Optional episode title map keyed by episode number string. */
    val episodeTitles: Map<String, String> = emptyMap(),
    /** Episode currently being resolved to launch playback/download. */
    val busyEpisode: String? = null,
    /** Non-null error message when stream or episode lookup fails. */
    val errorMessage: String? = null,
    /** Transient status message (e.g. download started or MPV missing fallback). */
    val statusMessage: String? = null,
) {
    /** Returns the cached episode list for [audioTrack] without triggering a network reload. */
    fun episodesFor(audioTrack: AudioTrack): List<String> = when (audioTrack) {
        AudioTrack.JAPANESE -> subEpisodes
        AudioTrack.ENGLISH_DUB -> dubEpisodes
    }
}

/** ViewModel backing [MediaPage], franchise resolution, offline list toggle, and episode streaming/downloads. */
@HiltViewModel
@OptIn(ExperimentalCoroutinesApi::class)
@Suppress("TooManyFunctions", "LongParameterList")
class MediaPageViewModel @Inject constructor(
    private val mediaRepository: AnilistMediaRepository,
    private val franchiseResolver: FranchiseResolver,
    private val streamingRepository: StreamingRepository,
    private val jikanMetadataClient: JikanMetadataClient,
    private val downloadRepository: DownloadRepository,
    private val preBufferManager: PreBufferManager,
    private val libraryRepository: LibraryRepository,
    private val playerNavigator: EpisodePlayerNavigator,
    private val preferencesRepository: PreferencesRepository,
    savedStateHandle: SavedStateHandle,
) : ViewModel() {
    private val navArgs = savedStateHandle.toRoute<MediaPage>()
    private val parsedMediaType = MediaType.safeValueOf(navArgs.mediaType)
    private val refreshTrigger = MutableSharedFlow<Boolean>(extraBufferCapacity = 1)
    private val loadedJikanEpisodePages = HashSet<Int>()
    private var resolvedMalId: Int? = navArgs.malId?.takeIf { it > 0 }
    private val _isRefreshing = MutableStateFlow(false)

    /** True while a manual pull-to-refresh is fetching fresh metadata and streaming episodes. */
    val isRefreshing: StateFlow<Boolean> = _isRefreshing.asStateFlow()

    /** Navigation source tag for shared element transitions. */
    val source = savedStateHandle.getStateFlow(Constants.SOURCE, navArgs.source)
    /** Active AniList media ID. */
    val id = savedStateHandle.getStateFlow(Constants.ID, navArgs.id)
    /** True if this page displays an anime (streamable). */
    val isAnime: Boolean = parsedMediaType == MediaType.ANIME

    /** Character/staff carousel list size preference. */
    val listSize = preferencesRepository.listSize.filterNotNull().stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = 10,
    )

    /** Persisted user preference for sorting the Mangas relation row newest-first vs oldest-first. */
    val mangaNewestFirst: StateFlow<Boolean> = preferencesRepository.mangaRelationsSortOrder
        .map { it == MANGA_SORT_NEWEST_FIRST }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), false)

    /** Remembered audio track for this specific anime (falls back to Global Settings default: Japanese). */
    val audioTrack: StateFlow<AudioTrack> = combine(
        libraryRepository.observePlaybackPrefs(navArgs.id),
        preferencesRepository.defaultAudioTrack,
    ) { perAnime, globalDefault ->
        AudioTrack.safeValueOf(perAnime?.audioTrack ?: globalDefault)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), AudioTrack.JAPANESE)

    /** Remembered English subtitles toggle for this specific anime (falls back to Global default: ON). */
    val subtitlesEnabled: StateFlow<Boolean> = combine(
        libraryRepository.observePlaybackPrefs(navArgs.id),
        preferencesRepository.defaultSubtitlesEnabled,
    ) { perAnime, globalDefault ->
        perAnime?.subtitlesEnabled ?: globalDefault ?: true
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), true)

    /** Persisted preference controlling whether episode names appear alongside episode numbers. */
    val showEpisodeNames: StateFlow<Boolean> = preferencesRepository.showEpisodeNames
        .map { it ?: false }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), false)

    /** Remembered censorship version for this anime, defaulting to [CensorshipVersion.UNCENSORED]. */
    val censorshipVersion: StateFlow<CensorshipVersion> = combine(
        libraryRepository.observePlaybackPrefs(navArgs.id),
        preferencesRepository.defaultCensorshipVersion,
    ) { perAnime, globalDefault ->
        CensorshipVersion.safeValueOf(perAnime?.censorshipVersion ?: globalDefault ?: CENSORSHIP_UNCENSORED)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), CensorshipVersion.UNCENSORED)

    /** Last watched episode string for this anime if recorded. */
    val lastWatchedEpisode: StateFlow<String?> = libraryRepository.observePlaybackPrefs(navArgs.id)
        .map { it?.lastEpisode }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), null)

    /** Set of all episode numbers watched for this anime, persisted in local storage and memory. */
    val watchedEpisodes: StateFlow<Set<String>> = libraryRepository.observeWatchedEpisodes(navArgs.id)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), emptySet())

    /** Active and completed downloads mapped by episode number for quick inline status indicators. */
    val downloadsByEpisode: StateFlow<Map<String, DownloadEpisodeEntity>> =
        downloadRepository.observeEpisodesForAnime(navArgs.id)
            .map { list -> list.associateBy { it.episodeNumber } }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), emptyMap())

    /** Detailed media resource from AniList, or Jikan + provider fallback for provider-only entries. */
    val media = combine(
        combine(
            flow = refreshTrigger.onStart { emit(false) },
            flow2 = preferencesRepository.language.filterNotNull(),
            flow3 = preferencesRepository.listSize.filterNotNull(),
            transform = ::Triple,
        ).flatMapLatest { (forceRefresh, language, listSize) ->
            if (navArgs.id > 0) {
                mediaRepository.fetchMedia(
                    id = navArgs.id,
                    mediaType = parsedMediaType,
                    perPage = listSize,
                    language = Media.Language.safeValueOf(language),
                    useNetwork = forceRefresh,
                ).asResource()
            } else {
                flow {
                    val savedCover = navArgs.fallbackCoverImage
                        ?: libraryRepository.observeAllAnime().firstOrNull()
                            ?.firstOrNull { it.anime.anilistId == navArgs.id }
                            ?.anime?.coverUrl
                    // Immediately show cover image & title from search args without blocking on network.
                    emit(
                        Resource.success(
                            buildFallbackMedia(
                                jikan = null,
                                providerDetails = null,
                                fallbackCoverImage = savedCover,
                            )
                        )
                    )
                    val (jikanInfo, providerDetails) = coroutineScope {
                        val jikanDeferred = async {
                            navArgs.malId?.takeIf { it > 0 }?.let {
                                jikanMetadataClient.fetchByMalId(it, forceRefresh = forceRefresh)
                            } ?: navArgs.fallbackTitle?.let { q ->
                                jikanMetadataClient.searchAnime(q, limit = 1, forceRefresh = forceRefresh).firstOrNull()
                            }
                        }
                        val providerDeferred = async {
                            navArgs.providerId?.let { pid ->
                                streamingRepository.fetchProviderDetails(pid, forceRefresh = forceRefresh)
                            }
                        }
                        jikanDeferred.await() to providerDeferred.await()
                    }
                    jikanInfo?.malId?.takeIf { it > 0 }?.let { resolvedMalId = it }
                    emit(
                        Resource.success(
                            buildFallbackMedia(
                                jikan = jikanInfo,
                                providerDetails = providerDetails,
                                fallbackCoverImage = savedCover,
                            )
                        )
                    )
                }
            }
        },
        preferencesRepository.allowHentai.filterNotNull(),
    ) { res, allowHentai ->
        val data = res.data
        if (allowHentai || data == null) {
            res
        } else {
            Resource.success(
                data.copy(
                    relations = data.relations.filterNot { (_, related) -> related.isHentai }.toImmutableList(),
                    recommendations = data.recommendations.filterNot { it.isHentai }.toImmutableList(),
                )
            )
        }
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(1000),
        initialValue = Resource.loading(),
    )

    private val _franchise = MutableStateFlow<OrganizedFranchise?>(null)
    /** Multi-hop organized franchise sections (Main Seasons & Movies, OVAs, Mangas). */
    val franchise: StateFlow<OrganizedFranchise?> = combine(
        _franchise,
        preferencesRepository.allowHentai.filterNotNull(),
    ) { orgFranchise, allowHentai ->
        if (allowHentai || orgFranchise == null) {
            orgFranchise
        } else {
            orgFranchise.copy(
                mainSeasonsAndMovies = orgFranchise.mainSeasonsAndMovies.filterNot { it.media.isHentai },
                ovasAndSpecials = orgFranchise.ovasAndSpecials.filterNot { it.media.isHentai },
                mangas = orgFranchise.mangas.filterNot { it.media.isHentai },
            )
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), null)

    /** True when this entry or any related season/OVA/movie/manga in its franchise is in My List. */
    val isInOfflineList: StateFlow<Boolean> = combine(
        libraryRepository.observeAllAnime(),
        media,
        franchise,
    ) { entries, mediaRes, orgFranchise ->
        val currentMedia = mediaRes.data
        val relatedIds = collectRelatedAnilistIds(currentMedia, orgFranchise)
        val currentTitles = listOfNotNull(
            currentMedia?.englishTitle,
            currentMedia?.romajiTitle,
            currentMedia?.nativeTitle,
            currentMedia?.title,
        )
        entries.any { item ->
            (item.anime.anilistId != null && item.anime.anilistId in relatedIds) ||
                AnimeTitleNormalizer.titlesMatch(
                    listOf(item.anime.titleEnglish, item.anime.titleRomaji, item.anime.titleNative),
                    currentTitles,
                )
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), false)

    private val _streamingState = MutableStateFlow(StreamingEpisodesUiState())
    /** Resolved streaming episode list and busy/error state. */
    val streamingState: StateFlow<StreamingEpisodesUiState> = _streamingState.asStateFlow()

    init {
        viewModelScope.launch {
            combine(
                media,
                preferencesRepository.language.filterNotNull(),
                mangaNewestFirst,
            ) { mediaRes, lang, newestFirst ->
                Triple(mediaRes.data, Media.Language.safeValueOf(lang), newestFirst)
            }.collect { (loadedMedia, lang, newestFirst) ->
                if (loadedMedia != null && loadedMedia.id > 0) {
                    _franchise.value = franchiseResolver.resolveFranchise(
                        rootMedia = loadedMedia,
                        language = lang,
                        mangaNewestFirst = newestFirst,
                    )
                }
            }
        }

        if (isAnime) {
            viewModelScope.launch {
                val loadedMedia = media.filterNotNull().map { it.data }.firstOrNull { it != null }
                if (loadedMedia != null) {
                    loadStreamingEpisodes(loadedMedia)
                }
            }
        }
    }

    /** Retries resolving streaming episodes for the active anime. */
    fun retryStreamingLookup() {
        val loaded = media.value.data ?: return
        viewModelScope.launch {
            loadStreamingEpisodes(loaded, forceRefresh = true)
        }
    }

    /** Forcefully refreshes media metadata and streaming episodes from the network on pull-to-refresh. */
    fun refresh() {
        if (_isRefreshing.value) return
        viewModelScope.launch {
            _isRefreshing.value = true
            try {
                refreshTrigger.emit(true)
                val loaded = media.value.data
                if (isAnime && loaded != null) {
                    loadStreamingEpisodes(loaded, forceRefresh = true)
                }
            } finally {
                _isRefreshing.value = false
            }
        }
    }

    /** Toggles and persists the Oldest ↔ Newest sort order for the Mangas relation row. */
    fun toggleMangaSortOrder() = viewModelScope.launch {
        val next = if (mangaNewestFirst.value) MANGA_SORT_OLDEST_FIRST else MANGA_SORT_NEWEST_FIRST
        preferencesRepository.setMangaRelationsSortOrder(next)
    }

    /** Adds or removes this entry (or its whole franchise entry) from the Offline Personal Anime List. */
    fun toggleOfflineList() {
        val currentMedia = media.value.data ?: return
        val relatedIds = collectRelatedAnilistIds(currentMedia, _franchise.value)
        val candidateTitles = listOf(
            currentMedia.englishTitle,
            currentMedia.romajiTitle,
            currentMedia.nativeTitle,
            currentMedia.title,
        )
        viewModelScope.launch {
            if (isInOfflineList.value) {
                libraryRepository.removeByAnilistId(
                    anilistId = currentMedia.id,
                    relatedAnilistIds = relatedIds,
                    titles = candidateTitles,
                )
            } else {
                libraryRepository.addOrUpdateFromAnilist(
                    anilistId = currentMedia.id,
                    titleEnglish = currentMedia.englishTitle ?: currentMedia.title,
                    titleRomaji = currentMedia.romajiTitle,
                    titleNative = currentMedia.nativeTitle,
                    coverUrl = currentMedia.coverImage,
                    totalEpisodes = currentMedia.totalEpisodes,
                    genreNames = currentMedia.genres,
                    relatedAnilistIds = relatedIds,
                )
            }
        }
    }

    private fun collectRelatedAnilistIds(
        currentMedia: Media?,
        orgFranchise: OrganizedFranchise?,
    ): Set<Int> {
        val ids = LinkedHashSet<Int>()
        ids.add(navArgs.id)
        if (currentMedia != null) {
            ids.add(currentMedia.id)
            currentMedia.relations.forEach { (_, related) -> ids.add(related.id) }
        }
        if (orgFranchise != null) {
            orgFranchise.mainSeasonsAndMovies.forEach { ids.add(it.media.id) }
            orgFranchise.ovasAndSpecials.forEach { ids.add(it.media.id) }
            orgFranchise.mangas.forEach { ids.add(it.media.id) }
        }
        return ids
    }

    /** Updates and saves the audio track (`JAPANESE` or `ENGLISH_DUB`) specifically for this anime. */
    fun setAnimeAudioTrack(track: AudioTrack) = viewModelScope.launch {
        libraryRepository.savePlaybackPrefs(
            anilistId = navArgs.id,
            audioTrack = track.name,
            subtitlesEnabled = subtitlesEnabled.value,
        )
    }

    /** Toggles whether episode names are displayed alongside episode numbers and persists the choice. */
    fun toggleShowEpisodeNames() = viewModelScope.launch {
        val next = !showEpisodeNames.value
        preferencesRepository.setShowEpisodeNames(next)
        if (next) {
            loadEpisodeNamesForEpisode(1)
        }
    }

    /** Updates and persists the censored vs uncensored version choice for this anime and reloads episodes. */
    fun setCensorshipVersion(version: CensorshipVersion) = viewModelScope.launch {
        libraryRepository.savePlaybackPrefs(
            anilistId = navArgs.id,
            audioTrack = audioTrack.value.name,
            subtitlesEnabled = subtitlesEnabled.value,
            censorshipVersion = version.name,
        )
        val versions = _streamingState.value.availableVersions ?: return@launch
        val targetProvider = versions.providerFor(version)
        if (targetProvider.providerId != _streamingState.value.providerId) {
            _streamingState.update { it.copy(isLoading = true, errorMessage = null) }
            val episodesRes = streamingRepository.fetchEpisodesByTrack(targetProvider.providerId)
            episodesRes.onSuccess { epData ->
                _streamingState.update {
                    it.copy(
                        isLoading = false,
                        providerId = targetProvider.providerId,
                        subEpisodes = epData.subEpisodes,
                        dubEpisodes = epData.dubEpisodes,
                        dubChecked = epData.dubChecked,
                    )
                }
            }.onFailure { err ->
                AppLog.w("MediaPageViewModel", "Failed to load episodes for provider=${targetProvider.providerId}: ${err.message}", err)
                _streamingState.update {
                    it.copy(
                        isLoading = false,
                        providerId = targetProvider.providerId,
                        errorMessage = err.message,
                    )
                }
            }
        }
    }

    /** Manually toggles whether [episode] is marked watched in local storage and memory. */
    fun toggleEpisodeWatched(episode: String) = viewModelScope.launch {
        if (episode in watchedEpisodes.value) {
            libraryRepository.unmarkEpisodeWatched(navArgs.id, episode)
        } else {
            libraryRepository.markEpisodeWatched(navArgs.id, episode)
        }
    }

    /** Loads Jikan episode titles for the page containing [episodeNumber] when available. */
    fun loadEpisodeNamesForEpisode(episodeNumber: Int) {
        val malId = resolvedMalId ?: return
        val page = ((episodeNumber - 1).coerceAtLeast(0) / 100) + 1
        if (!loadedJikanEpisodePages.add(page)) return
        viewModelScope.launch {
            val fetched = jikanMetadataClient.fetchEpisodeTitles(malId, page)
            if (fetched.isNotEmpty()) {
                _streamingState.update { state ->
                    val merged = state.episodeTitles.toMutableMap()
                    fetched.forEach { (ep, title) ->
                        merged.putIfAbsent(ep, title)
                    }
                    state.copy(episodeTitles = merged)
                }
            }
        }
    }

    /** Streams [episode], respecting preferred player (`IN_APP` vs `MPV`) or forcing MPV when [forceMpv] is true. */
    fun watchEpisode(episode: String, forceMpv: Boolean = false) {
        val currentMedia = media.value.data ?: return
        val requestedAudio = audioTrack.value
        val existingDownload = downloadsByEpisode.value[episode]
        val localPath = existingDownload?.videoFilePath
        val localFile = localPath?.let(::File)
        if (localFile != null &&
            existingDownload.status == "COMPLETED" &&
            existingDownload.audioTrack.equals(requestedAudio.name, ignoreCase = true) &&
            localFile.exists() &&
            localFile.length() > 0L
        ) {
            val providerId = _streamingState.value.providerId
            viewModelScope.launch {
                libraryRepository.recordWatchHistory(
                    anilistId = currentMedia.id,
                    title = currentMedia.title ?: "Anime",
                    coverUrl = currentMedia.coverImage,
                    episodeWatched = episode,
                    providerId = providerId,
                    malId = resolvedMalId,
                )
            }
            if (forceMpv) {
                val ok = playerNavigator.openInExternalMpv(
                    title = "${currentMedia.title ?: "Anime"} - Episode $episode",
                    urlOrPath = localFile.absolutePath,
                    isLocalFile = true,
                    subtitleUrl = existingDownload.subtitleFilePath,
                )
                if (!ok) {
                    _streamingState.update { it.copy(statusMessage = "MPV not installed; opening in-app player") }
                    playerNavigator.openLocalFile(
                        anilistId = currentMedia.id,
                        animeTitle = currentMedia.title ?: "Anime",
                        episode = episode,
                        videoFilePath = localFile.absolutePath,
                        subtitleFilePath = existingDownload.subtitleFilePath,
                        genres = currentMedia.genres,
                    )
                }
            } else {
                playerNavigator.openLocalFile(
                    anilistId = currentMedia.id,
                    animeTitle = currentMedia.title ?: "Anime",
                    episode = episode,
                    videoFilePath = localFile.absolutePath,
                    subtitleFilePath = existingDownload.subtitleFilePath,
                    genres = currentMedia.genres,
                )
            }
            return
        }

        val providerId = _streamingState.value.providerId
        val allEps = _streamingState.value.episodesFor(audioTrack.value)

        viewModelScope.launch {
            _streamingState.update { it.copy(busyEpisode = episode, errorMessage = null) }
            val prefs = libraryRepository.getEffectivePlaybackPrefs(currentMedia.id)
            val quality = prefs.preferredQualityOverride
                ?: preferencesRepository.defaultStreamQuality.firstOrNull()
                ?: QualitySelector.standardQualities[3]
            val resumePosMs = libraryRepository.getEpisodeResumePositionMs(currentMedia.id, episode)
            val prefPlayer = preferencesRepository.preferredPlayer.firstOrNull()
            val useMpv = forceMpv || prefPlayer == PLAYER_MPV

            if (!useMpv) {
                val cachedLaunch = preBufferManager.findCachedSlotForLaunch(
                    anilistId = currentMedia.id,
                    episode = episode,
                    preferredQuality = quality,
                    preferredAudioName = requestedAudio.name,
                )
                if (cachedLaunch != null && (cachedLaunch.isComplete || cachedLaunch.coversPosition(resumePosMs))) {
                    AppLog.i(
                        "MediaPageViewModel",
                        "Launching pre-buffered episode=$episode slot=${cachedLaunch.slotKey} " +
                            "complete=${cachedLaunch.isComplete} resume=${resumePosMs}ms",
                    )
                    _streamingState.update { it.copy(busyEpisode = null) }
                    libraryRepository.recordWatchHistory(
                        anilistId = currentMedia.id,
                        title = currentMedia.title ?: "Anime",
                        coverUrl = currentMedia.coverImage,
                        episodeWatched = episode,
                        providerId = providerId,
                        malId = resolvedMalId,
                    )
                    playerNavigator.openOnlineStream(
                        anilistId = currentMedia.id,
                        animeTitle = currentMedia.title ?: "Anime",
                        coverUrl = currentMedia.coverImage,
                        providerId = providerId.orEmpty(),
                        episode = episode,
                        allEpisodes = allEps.ifEmpty { listOf(episode) },
                        bundle = EpisodeStreamBundle(
                            episode = episode,
                            requestedAudioTrack = requestedAudio,
                            actualAudioTrack = AudioTrack.safeValueOf(cachedLaunch.meta.audioTrack),
                            isDubFallback = false,
                            sources = listOf(cachedLaunch.source),
                            selectedSource = cachedLaunch.source,
                        ),
                        genres = currentMedia.genres,
                    )
                    return@launch
                }
            }

            if (providerId.isNullOrBlank()) {
                val fallbackCached = preBufferManager.findCachedSourceForEpisode(
                    anilistId = currentMedia.id,
                    episode = episode,
                    preferredAudioName = requestedAudio.name,
                )
                if (fallbackCached != null && !useMpv) {
                    _streamingState.update { it.copy(busyEpisode = null, statusMessage = "Playing pre-buffered cache offline") }
                    playerNavigator.openOnlineStream(
                        anilistId = currentMedia.id,
                        animeTitle = currentMedia.title ?: "Anime",
                        coverUrl = currentMedia.coverImage,
                        providerId = "",
                        episode = episode,
                        allEpisodes = allEps.ifEmpty { listOf(episode) },
                        bundle = EpisodeStreamBundle(
                            episode = episode,
                            requestedAudioTrack = requestedAudio,
                            actualAudioTrack = requestedAudio,
                            isDubFallback = false,
                            sources = listOf(fallbackCached),
                            selectedSource = fallbackCached,
                        ),
                        genres = currentMedia.genres,
                    )
                } else {
                    _streamingState.update {
                        it.copy(busyEpisode = null, errorMessage = "Episode $episode is unavailable offline")
                    }
                }
                return@launch
            }

            val res = streamingRepository.fetchEpisodeStreams(
                providerId = providerId,
                episode = episode,
                requestedAudioTrack = requestedAudio,
                preferredQuality = quality,
            )
            res.onSuccess { bundle ->
                _streamingState.update { it.copy(busyEpisode = null) }
                if (useMpv) {
                    val launched = playerNavigator.openInExternalMpv(
                        title = "${currentMedia.title ?: "Anime"} - Episode $episode",
                        urlOrPath = bundle.selectedSource.url,
                        isLocalFile = false,
                        referer = bundle.selectedSource.referer,
                        origin = bundle.selectedSource.origin,
                        audioUrl = bundle.selectedSource.audioUrl,
                        subtitleUrl = if (subtitlesEnabled.value) bundle.selectedSource.subtitleUrl else null,
                    )
                    if (launched) {
                        libraryRepository.recordWatchHistory(
                            anilistId = currentMedia.id,
                            title = currentMedia.title ?: "Anime",
                            coverUrl = currentMedia.coverImage,
                            episodeWatched = episode,
                            providerId = providerId,
                            malId = resolvedMalId,
                        )
                        libraryRepository.savePlaybackPrefs(
                            anilistId = currentMedia.id,
                            audioTrack = audioTrack.value.name,
                            subtitlesEnabled = subtitlesEnabled.value,
                            lastEpisode = episode,
                        )
                        return@onSuccess
                    }
                    _streamingState.update { it.copy(statusMessage = "MPV not installed; using in-app player") }
                }
                libraryRepository.recordWatchHistory(
                    anilistId = currentMedia.id,
                    title = currentMedia.title ?: "Anime",
                    coverUrl = currentMedia.coverImage,
                    episodeWatched = episode,
                    providerId = providerId,
                    malId = resolvedMalId,
                )
                playerNavigator.openOnlineStream(
                    anilistId = currentMedia.id,
                    animeTitle = currentMedia.title ?: "Anime",
                    coverUrl = currentMedia.coverImage,
                    providerId = providerId,
                    episode = episode,
                    allEpisodes = allEps,
                    bundle = bundle,
                    genres = currentMedia.genres,
                )
            }.onFailure { err ->
                AppLog.w("MediaPageViewModel", "Online stream resolution failed ep=$episode: ${err.message}", err)
                val cachedSource = preBufferManager.findCachedSourceForEpisode(
                    anilistId = currentMedia.id,
                    episode = episode,
                    preferredAudioName = requestedAudio.name,
                )
                if (cachedSource != null && !forceMpv) {
                    _streamingState.update { it.copy(busyEpisode = null, statusMessage = "Playing pre-buffered cache offline") }
                    playerNavigator.openOnlineStream(
                        anilistId = currentMedia.id,
                        animeTitle = currentMedia.title ?: "Anime",
                        coverUrl = currentMedia.coverImage,
                        providerId = providerId,
                        episode = episode,
                        allEpisodes = allEps,
                        bundle = EpisodeStreamBundle(
                            episode = episode,
                            requestedAudioTrack = requestedAudio,
                            actualAudioTrack = requestedAudio,
                            isDubFallback = false,
                            sources = listOf(cachedSource),
                            selectedSource = cachedSource,
                        ),
                        genres = currentMedia.genres,
                    )
                } else {
                    _streamingState.update {
                        it.copy(busyEpisode = null, errorMessage = err.message ?: "Unable to resolve episode $episode")
                    }
                }
            }
        }
    }

    /** Enqueues a full local download of [episode] for offline playback, reusing pre-buffer first. */
    fun downloadEpisode(episode: String) {
        val currentMedia = media.value.data ?: return
        val providerId = _streamingState.value.providerId
        val candidateTitles = listOfNotNull(
            currentMedia.englishTitle,
            currentMedia.romajiTitle,
            currentMedia.title,
            navArgs.fallbackTitle,
        ).distinct()
        viewModelScope.launch {
            _streamingState.update { it.copy(busyEpisode = episode, errorMessage = null) }
            val prefs = libraryRepository.getEffectivePlaybackPrefs(currentMedia.id)
            val quality = prefs.preferredQualityOverride
                ?: preferencesRepository.defaultStreamQuality.firstOrNull()
                ?: QualitySelector.standardQualities[3]

            val cachedLaunch = preBufferManager.findCachedSlotForLaunch(
                anilistId = currentMedia.id,
                episode = episode,
                preferredQuality = quality,
                preferredAudioName = audioTrack.value.name,
            )
            if (cachedLaunch != null && cachedLaunch.isComplete) {
                downloadRepository.enqueueDownload(
                    anilistId = currentMedia.id,
                    animeTitle = currentMedia.title ?: "Anime",
                    coverUrl = currentMedia.coverImage,
                    episodeNumber = episode,
                    audioTrack = AudioTrack.safeValueOf(cachedLaunch.meta.audioTrack),
                    source = cachedLaunch.source,
                    candidateTitles = candidateTitles,
                    providerId = providerId,
                )
                _streamingState.update {
                    it.copy(busyEpisode = null, statusMessage = "Saving pre-buffered Episode $episode")
                }
                return@launch
            }

            if (providerId.isNullOrBlank()) {
                _streamingState.update {
                    it.copy(busyEpisode = null, errorMessage = "Unable to download Episode $episode offline")
                }
                return@launch
            }

            val res = streamingRepository.fetchEpisodeStreams(
                providerId = providerId,
                episode = episode,
                requestedAudioTrack = audioTrack.value,
                preferredQuality = quality,
            )
            res.onSuccess { bundle ->
                val selected = bundle.selectedSource
                val targetHeight = selected.height.takeIf { it > 0 } ?: QualitySelector.parseHeight(selected.qualityLabel)
                val sameQualityBackups = bundle.sources.filter { src ->
                    src.url != selected.url && (
                        if (targetHeight > 0) {
                            (src.height.takeIf { it > 0 } ?: QualitySelector.parseHeight(src.qualityLabel)) == targetHeight
                        } else {
                            src.qualityLabel.equals(selected.qualityLabel, ignoreCase = true)
                        }
                    )
                }
                downloadRepository.enqueueDownload(
                    anilistId = currentMedia.id,
                    animeTitle = currentMedia.title ?: "Anime",
                    coverUrl = currentMedia.coverImage,
                    episodeNumber = episode,
                    audioTrack = bundle.actualAudioTrack,
                    source = selected,
                    backupSources = sameQualityBackups,
                    candidateTitles = candidateTitles,
                    providerId = providerId,
                )
                _streamingState.update {
                    it.copy(busyEpisode = null, statusMessage = "Pre-buffering & downloading Episode $episode")
                }
            }.onFailure { err ->
                AppLog.e("MediaPageViewModel", "Failed to queue download ep=$episode: ${err.message}", err)
                _streamingState.update {
                    it.copy(busyEpisode = null, errorMessage = err.message ?: "Failed to queue download")
                }
            }
        }
    }

    /** Pauses an active episode download. */
    fun pauseDownload(episodeId: String) = viewModelScope.launch {
        downloadRepository.pauseDownload(episodeId)
    }

    /** Resumes a paused or failed episode download. */
    fun resumeDownload(episodeId: String) = viewModelScope.launch {
        downloadRepository.resumeDownload(episodeId)
    }

    /** Clears transient status banner. */
    fun clearStatusMessage() {
        _streamingState.update { it.copy(statusMessage = null, errorMessage = null) }
    }

    private suspend fun loadStreamingEpisodes(loadedMedia: Media, forceRefresh: Boolean = false) {
        val initialTitles = buildMap {
            loadedMedia.streamingEpisodes.forEach { ep ->
                val num = ep.number?.trim()
                val epTitle = (ep.displayTitle ?: ep.title)?.trim()
                if (!num.isNullOrEmpty() && !epTitle.isNullOrEmpty()) {
                    put(num, epTitle)
                }
            }
        }
        _streamingState.update {
            it.copy(
                isLoading = true,
                errorMessage = null,
                episodeTitles = initialTitles,
            )
        }
        val titles = listOfNotNull(
            loadedMedia.englishTitle,
            loadedMedia.romajiTitle,
            loadedMedia.title,
            navArgs.fallbackTitle,
        )
        val versionsRes = streamingRepository.resolveAnimeVersions(
            anilistId = loadedMedia.id,
            candidateTitles = titles,
            explicitProviderId = navArgs.providerId,
            forceRefresh = forceRefresh,
        )
        val versions = versionsRes.getOrElse { err ->
            if (!applyOfflineEpisodesFallback(loadedMedia.id, err.message ?: "Unavailable on streaming provider")) {
                _streamingState.update {
                    it.copy(isLoading = false, errorMessage = err.message ?: "Unavailable on streaming provider")
                }
            }
            return
        }
        if (resolvedMalId == null) {
            resolvedMalId = versions.defaultProvider.malId?.takeIf { it > 0 }
        }
        val effectivePrefs = libraryRepository.getEffectivePlaybackPrefs(loadedMedia.id)
        val preferredVersion = CensorshipVersion.safeValueOf(effectivePrefs.censorshipVersion)
        val selectedProvider = versions.providerFor(preferredVersion)

        val episodesRes = streamingRepository.fetchEpisodesByTrack(
            providerId = selectedProvider.providerId,
            forceRefresh = forceRefresh,
        )
        episodesRes.onSuccess { epData ->
            _streamingState.update {
                it.copy(
                    isLoading = false,
                    providerId = selectedProvider.providerId,
                    availableVersions = versions,
                    subEpisodes = epData.subEpisodes,
                    dubEpisodes = epData.dubEpisodes,
                    dubChecked = epData.dubChecked,
                )
            }
            if (showEpisodeNames.value) {
                loadEpisodeNamesForEpisode(1)
            }
        }.onFailure { err ->
            AppLog.w("MediaPageViewModel", "Episode list fetch failed anilistId=${loadedMedia.id}: ${err.message}", err)
            if (!applyOfflineEpisodesFallback(loadedMedia.id, err.message)) {
                _streamingState.update {
                    it.copy(
                        isLoading = false,
                        providerId = selectedProvider.providerId,
                        availableVersions = versions,
                        errorMessage = err.message,
                    )
                }
            }
        }
    }

    private suspend fun applyOfflineEpisodesFallback(anilistId: Int, errMsg: String?): Boolean {
        val dbDownloads = downloadRepository.observeEpisodesForAnime(anilistId)
            .firstOrNull()
            .orEmpty()
            .filter { ep ->
                ep.status == "COMPLETED" &&
                    !ep.videoFilePath.isNullOrBlank() &&
                    File(ep.videoFilePath!!).let { it.exists() && it.length() > 0L }
            }
        val cachedPreBuf = preBufferManager.getCachedEpisodesForAnime(anilistId)

        val allEps = (dbDownloads.map { it.episodeNumber } + cachedPreBuf.map { it.episode })
            .distinct()
            .sortedBy { it.toDoubleOrNull() ?: Double.MAX_VALUE }
        if (allEps.isEmpty()) return false

        val dubEps = (
            dbDownloads.filter { it.audioTrack == AudioTrack.ENGLISH_DUB.name }.map { it.episodeNumber } +
                cachedPreBuf.filter { it.audioTrack == AudioTrack.ENGLISH_DUB.name }.map { it.episode }
            )
            .distinct()
            .sortedBy { it.toDoubleOrNull() ?: Double.MAX_VALUE }
        val subEps = (
            dbDownloads.filter { it.audioTrack != AudioTrack.ENGLISH_DUB.name }.map { it.episodeNumber } +
                cachedPreBuf.filter { it.audioTrack != AudioTrack.ENGLISH_DUB.name }.map { it.episode }
            )
            .distinct()
            .sortedBy { it.toDoubleOrNull() ?: Double.MAX_VALUE }
            .ifEmpty { allEps }

        AppLog.i(
            "MediaPageViewModel",
            "Offline episode list fallback anilistId=$anilistId eps=${allEps.size} reason=$errMsg",
        )
        _streamingState.update {
            it.copy(
                isLoading = false,
                subEpisodes = subEps,
                dubEpisodes = dubEps,
                dubChecked = true,
                errorMessage = null,
                statusMessage = "Offline — showing downloaded & pre-buffered episodes",
            )
        }
        return true
    }

    private fun buildFallbackMedia(
        jikan: JikanAnimeInfo?,
        providerDetails: ProviderAnimeDetails? = null,
        fallbackCoverImage: String? = null,
    ): Media {
        val displayTitle = jikan?.titleEnglish
            ?: jikan?.title
            ?: providerDetails?.title
            ?: navArgs.fallbackTitle
            ?: "Anime"
        val resolvedCover = fallbackCoverImage ?: jikan?.coverImageUrl ?: providerDetails?.coverImage
        val resolvedYear = jikan?.year ?: providerDetails?.year
        val format = jikan?.type?.let { Media.Format.safeValueOf(it.uppercase()) }
        val infoList = buildList {
            format?.let { add(Media.Info.Format(it)) }
            jikan?.episodes?.let { add(Media.Info.Item(Media.InfoItem.EPISODES, it.toString())) }
        }.toImmutableList()
        val isAdultProvider = navArgs.providerId?.let { pid ->
            HentaiStreamParser.isHentaiStreamProviderId(pid) ||
                HentaimamaParser.isHentaimamaProviderId(pid) ||
                Hanime1Parser.isHanime1ProviderId(pid)
        } == true
        val mergedGenres = buildList {
            addAll(jikan?.genres.orEmpty())
            addAll(providerDetails?.genres.orEmpty())
            if (isEmpty() && isAdultProvider) {
                add("Hentai")
            }
        }.distinctBy { it.lowercase() }.toImmutableList()
        val resolvedDescription = jikan?.synopsis?.takeIf { it.isNotBlank() }
            ?: providerDetails?.description.orEmpty()
        return Media(
            id = navArgs.id,
            bannerImage = resolvedCover,
            coverImage = resolvedCover,
            color = "#00000000",
            title = displayTitle,
            englishTitle = jikan?.titleEnglish ?: providerDetails?.title ?: navArgs.fallbackTitle,
            romajiTitle = jikan?.title ?: providerDetails?.title ?: navArgs.fallbackTitle,
            nativeTitle = jikan?.titleJapanese,
            mediaFormat = format,
            totalEpisodes = jikan?.episodes,
            startYear = resolvedYear,
            startMonth = null,
            startDay = null,
            otherTitles = listOfNotNull(
                jikan?.title,
                jikan?.titleEnglish,
                jikan?.titleJapanese,
                providerDetails?.title,
            ).distinct().toImmutableList(),
            description = resolvedDescription,
            nextAiring = null,
            info = infoList,
            year = resolvedYear?.toString(),
            season = null,
            rankings = persistentListOf(),
            genres = mergedGenres,
            characters = persistentListOf(),
            staff = persistentListOf(),
            trailer = null,
            streamingEpisodes = persistentListOf(),
            relations = persistentListOf(),
            recommendations = persistentListOf(),
        )
    }

    /** Builds a DownloadManager request for saving cover/banner images. */
    fun requestDownloadImage(imageUrl: String): DownloadManager.Request =
        DownloadManager.Request(imageUrl.toUri())
            .setMimeType("image/jpeg")
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setTitle("image.jpg")
            .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, "image.jpg")
}
