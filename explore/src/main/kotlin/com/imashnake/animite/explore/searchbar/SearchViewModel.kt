package com.imashnake.animite.explore.searchbar

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.anigooli.core.logging.AppLog
import com.anigooli.core.logging.LogChannel
import com.imashnake.animite.api.anilist.AnilistSearchRepository
import com.imashnake.animite.api.anilist.sanitize.media.Media
import com.imashnake.animite.api.anilist.sanitize.media.Page
import com.imashnake.animite.api.anilist.sanitize.settings.Prefs
import com.imashnake.animite.api.anilist.type.MediaType
import com.imashnake.animite.api.preferences.PreferencesRepository
import com.imashnake.animite.core.ui.Constants
import com.imashnake.animite.core.ui.component.MediaCardSize
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject

private const val ANILIST_SEARCH_TIMEOUT_MS = 5_000L
private const val STATE_STOP_TIMEOUT_MS = 1_000L

/**
 * ViewModel powering the floating search bar ([SearchFrontDrop] / [SearchFab]),
 * streaming progressive results and active loading state across AniList, Jikan, and providers.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class SearchViewModel @Inject constructor(
    private val searchRepository: AnilistSearchRepository,
    private val providerSearchHelper: ProviderSearchHelper,
    private val savedStateHandle: SavedStateHandle,
    preferencesRepository: PreferencesRepository,
) : ViewModel() {
    private val mediaType = savedStateHandle.getStateFlow<MediaType?>(Constants.MEDIA_TYPE, null)
    private val draftQueryFlow = savedStateHandle.getStateFlow(DRAFT_QUERY, "")
    private val submittedQueryFlow = savedStateHandle.getStateFlow<String?>(SUBMITTED_QUERY, null)
    private val searchTrigger = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /** Current text inside the search input field (preserved across minimize/expand). */
    val draftQuery: StateFlow<String> = draftQueryFlow

    /** Last explicitly submitted query, or null if cleared. */
    val submittedQuery: StateFlow<String?> = submittedQueryFlow

    /** Effective card size for search results matching the Explore/global card size setting. */
    val cardSize: StateFlow<MediaCardSize> = combine(
        preferencesRepository.exploreCardSize,
        preferencesRepository.mediaCardSize,
    ) { pageOverride, globalDefault ->
        MediaCardSize.safeValueOf(pageOverride ?: globalDefault)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STATE_STOP_TIMEOUT_MS), MediaCardSize.COMPACT)

    /** Active user preferences relevant to search queries and adult filtering. */
    val prefs = combine(
        flow = preferencesRepository.isNsfwEnabled.filterNotNull(),
        flow2 = preferencesRepository.language.filterNotNull(),
        flow3 = preferencesRepository.listSize.filterNotNull(),
        flow4 = preferencesRepository.allowHentai.filterNotNull(),
        transform = { isNsfwEnabled, language, listSize, allowHentai ->
            Prefs(isNsfwEnabled, Media.Language.safeValueOf(language), listSize, allowHentai)
        }
    )

    /** Progressive search results and active multi-API loading indicator state. */
    val searchState: StateFlow<SearchProgress> = combine(
        mediaType.filterNotNull(),
        submittedQueryFlow,
        prefs,
        searchTrigger.onStart { emit(Unit) },
    ) { type, submitted, userPrefs, _ ->
        Triple(type, submitted, userPrefs)
    }.flatMapLatest { (mediaType, query, userPrefs) ->
        val trimmed = query?.trim().orEmpty()
        when {
            trimmed.isEmpty() -> {
                flowOf(SearchProgress(results = persistentListOf(), isSearching = false))
            }
            mediaType == MediaType.ANIME -> {
                providerSearchHelper.searchAnimeProgressive(
                    query = trimmed,
                    allowHentai = userPrefs.allowHentai,
                    forceRefresh = false,
                    cacheResult = true,
                    fetchAnilist = {
                        val list = searchRepository.fetchSearch(
                            type = mediaType,
                            search = trimmed,
                            isNsfwEnabled = userPrefs.allowHentai,
                            language = userPrefs.language,
                            perPage = userPrefs.listSize,
                        ).firstOrNull()?.getOrNull()
                        list?.let { Page(list = it, info = null) }
                    },
                )
            }
            else -> {
                searchNonAnimeProgressive(
                    mediaType = mediaType,
                    query = trimmed,
                    userPrefs = userPrefs,
                )
            }
        }
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(STATE_STOP_TIMEOUT_MS),
        initialValue = SearchProgress(results = persistentListOf(), isSearching = false),
    )

    private fun searchNonAnimeProgressive(
        mediaType: MediaType,
        query: String,
        userPrefs: Prefs,
    ): Flow<SearchProgress> = flow {
        val allowHentai = userPrefs.allowHentai
        val cacheKey = "${mediaType.name}:$query"
        val cached = providerSearchHelper.getCachedResults(cacheKey, allowHentai = allowHentai)
        if (cached != null) {
            AppLog.i(
                LogChannel.SEARCH,
                "SearchViewModel",
                "Cache hit type=${mediaType.name} query='$query' results=${cached.size} (0ms)",
            )
            emit(SearchProgress(results = cached, isSearching = false))
            return@flow
        }
        emit(SearchProgress(results = persistentListOf(), isSearching = true))
        val startMs = System.currentTimeMillis()
        AppLog.i(LogChannel.SEARCH, "SearchViewModel", "Search started: type=${mediaType.name}, query='$query'")
        var hasError = false
        val anilistList = withTimeoutOrNull(ANILIST_SEARCH_TIMEOUT_MS) {
            try {
                searchRepository.fetchSearch(
                    type = mediaType,
                    search = query,
                    isNsfwEnabled = allowHentai,
                    language = userPrefs.language,
                    perPage = userPrefs.listSize,
                ).firstOrNull()?.getOrNull()
            } catch (ce: CancellationException) {
                throw ce
            } catch (@Suppress("TooGenericExceptionCaught") e: Throwable) {
                AppLog.e(LogChannel.SEARCH, "SearchViewModel", "Non-anime search failed for '$query': ${e.message}", e)
                hasError = true
                null
            }
        }
        val ranked = providerSearchHelper.rankByRelevance(query, anilistList.orEmpty())
        val elapsedMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
        AppLog.i(
            LogChannel.SEARCH,
            "SearchViewModel",
            "Search done type=${mediaType.name} query='$query' results=${ranked.size} (${elapsedMs}ms, err=$hasError)",
        )
        if (ranked.isNotEmpty()) {
            providerSearchHelper.putCachedResults(cacheKey, ranked, allowHentai = allowHentai)
        }
        emit(
            SearchProgress(
                results = ranked,
                isSearching = false,
                hasError = anilistList == null || hasError,
            )
        )
    }

    /** Returns fallback metadata for [mediaId] when resolved via ani-cli or Jikan. */
    fun getFallbackMeta(mediaId: Int): SearchFallbackMeta? = providerSearchHelper.getFallbackMeta(mediaId)

    /** Sets active media type for search queries. */
    fun setMediaType(mediaType: MediaType) {
        savedStateHandle[Constants.MEDIA_TYPE] = mediaType
    }

    /** Updates draft input text without firing network requests, clearing results when blank. */
    fun updateDraftQuery(text: String) {
        savedStateHandle[DRAFT_QUERY] = text
        if (text.isBlank() && submittedQueryFlow.value != null) {
            savedStateHandle[SUBMITTED_QUERY] = null
        }
    }

    /** Submits the current [draftQuery] (or [explicitQuery]) to execute search and refresh cache. */
    fun submitSearch(explicitQuery: String? = null) {
        val target = (explicitQuery ?: draftQueryFlow.value).trim()
        if (target.isEmpty()) {
            clearSearch()
            return
        }
        val previous = submittedQueryFlow.value
        savedStateHandle[DRAFT_QUERY] = target
        savedStateHandle[SUBMITTED_QUERY] = target
        if (previous == target) {
            searchTrigger.tryEmit(Unit)
        }
    }

    /** Clears both draft and submitted search text and resets results. */
    fun clearSearch() {
        savedStateHandle[DRAFT_QUERY] = ""
        savedStateHandle[SUBMITTED_QUERY] = null
    }

    /** SavedStateHandle keys for preserved search queries. */
    companion object {
        /** Key for preserved unsent text in the search field. */
        const val DRAFT_QUERY = "draft_query"

        /** Key for the last submitted search query. */
        const val SUBMITTED_QUERY = "submitted_query"
    }
}
