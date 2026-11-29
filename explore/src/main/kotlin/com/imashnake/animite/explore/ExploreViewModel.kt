package com.imashnake.animite.explore

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.navigation.toRoute
import com.anigooli.core.logging.AppLog
import com.anigooli.core.logging.LogChannel
import com.imashnake.animite.api.anilist.AnilistMediaRepository
import com.imashnake.animite.api.anilist.sanitize.explore.FilterStrategy
import com.imashnake.animite.api.anilist.sanitize.media.Media
import com.imashnake.animite.api.anilist.sanitize.media.Page
import com.imashnake.animite.api.anilist.sanitize.settings.Prefs
import com.imashnake.animite.api.anilist.type.MediaFormat
import com.imashnake.animite.api.anilist.type.MediaSeason
import com.imashnake.animite.api.anilist.type.MediaStatus
import com.imashnake.animite.api.anilist.type.MediaType
import com.imashnake.animite.api.preferences.PreferencesRepository
import com.imashnake.animite.core.resource.Resource
import com.imashnake.animite.core.resource.Resource.Companion.asResource
import com.imashnake.animite.core.ui.Constants
import com.imashnake.animite.core.ui.component.MediaCardSize
import com.imashnake.animite.explore.searchbar.ProviderSearchHelper
import com.imashnake.animite.explore.searchbar.SearchFallbackMeta
import com.imashnake.animite.navigation.ExploreRoute
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import javax.inject.Inject
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds

@HiltViewModel
@OptIn(ExperimentalCoroutinesApi::class)
class ExploreViewModel @Inject constructor(
    private val mediaListRepository: AnilistMediaRepository,
    private val providerSearchHelper: ProviderSearchHelper,
    savedStateHandle: SavedStateHandle,
    private val preferencesRepository: PreferencesRepository,
    private val stateStore: ExploreStateStore,
) : ViewModel() {
    /** Effective card size for the Explore tab (per-page override falling back to global preference). */
    val cardSize = combine(
        preferencesRepository.exploreCardSize,
        preferencesRepository.mediaCardSize,
    ) { pageOverride, globalDefault ->
        MediaCardSize.safeValueOf(pageOverride ?: globalDefault)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(1000), MediaCardSize.COMPACT)

    /** Updates and saves the card size preference for the Explore tab. */
    fun setCardSize(size: MediaCardSize) = viewModelScope.launch {
        preferencesRepository.setExploreCardSize(size.name)
    }

    /** Saved results-per-page count for Explore (25, 50, 75, or 100). */
    val explorePerPage: StateFlow<Int> = preferencesRepository.explorePerPage
        .filterNotNull()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(1000),
            initialValue = PreferencesRepository.DEFAULT_EXPLORE_PER_PAGE,
        )

    /** Persists the user's chosen results-per-page count (25, 50, 75, or 100). */
    fun setExplorePerPage(perPage: Int) = viewModelScope.launch {
        stateStore.page.value = 1
        preferencesRepository.setExplorePerPage(perPage)
    }

    private val navArgs = savedStateHandle.toRoute<ExploreRoute>()

    private val refreshTrigger = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    var useNetwork = false

    val selectedSort = stateStore.selectedSort
    val isDescending = stateStore.isDescending
    val isLatestEpisodes: StateFlow<Boolean> = selectedSort
        .map { it == Media.Sort.LATEST_EPISODES }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = stateStore.selectedSort.value == Media.Sort.LATEST_EPISODES,
        )

    val searchQuery = stateStore.searchQuery

    val mediaType = stateStore.mediaType

    private val _allGenres = stateStore.baseAllGenres
    private val allGenres = stateStore.allGenres
    private val includedGenres = stateStore.includedGenres
    private val excludedGenres = stateStore.excludedGenres
    private val genreSegregation = combine(
        flow = includedGenres,
        flow2 = excludedGenres,
        transform = ::Pair
    ).map { ChipFilterSegregation(it.first, it.second) }

    val chipGenreGroup = combine(
        allGenres,
        includedGenres,
        excludedGenres,
        preferencesRepository.allowHentai.filterNotNull(),
    ) { all, included, excluded, allowHentai ->
        val filterHentai: (Set<String>?) -> List<String> = { set ->
            set.orEmpty()
                .let { items -> if (allowHentai) items else items.filterNot { it.equals("Hentai", ignoreCase = true) } }
                .sorted()
        }
        ChipFilterGroup(
            type = ChipFilterType.GENRE,
            allFilters = filterHentai(all).toImmutableList(),
            includedFilters = filterHentai(included).toImmutableList(),
            excludedFilters = filterHentai(excluded).toImmutableList()
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = ChipFilterGroup(type = ChipFilterType.GENRE, persistentListOf(), persistentListOf(), persistentListOf())
    )

    val selectedSeason = stateStore.selectedSeason
    val selectedYear = stateStore.selectedYear
    val seasonYear = selectedSeason.combine(selectedYear) { season, year ->
        SeasonYear(season, year)
    }

    private val _allFormats = stateStore.baseAllFormats
    private val allFormats = stateStore.allFormats
    private val includedFormats = stateStore.includedFormats
    private val excludedFormats = stateStore.excludedFormats
    private val formatSegregation = combine(
        flow = includedFormats,
        flow2 = excludedFormats,
        transform = ::Pair
    ).map { ChipFilterSegregation(it.first, it.second) }

    val chipFormatGroup = combine(allFormats, includedFormats, excludedFormats) { (all, included, excluded) ->
        ChipFilterGroup(
            type = ChipFilterType.FORMAT,
            allFilters = all.orEmpty().sorted().toImmutableList(),
            includedFilters = included.orEmpty().sorted().toImmutableList(),
            excludedFilters = excluded.orEmpty().sorted().toImmutableList()
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = ChipFilterGroup(type = ChipFilterType.GENRE, persistentListOf(), persistentListOf(), persistentListOf())
    )

    private val _allStatuses = stateStore.baseAllStatuses
    private val allStatuses = stateStore.allStatuses
    private val includedStatuses = stateStore.includedStatuses
    private val excludedStatuses = stateStore.excludedStatuses
    private val statusSegregation = combine(
        flow = includedStatuses,
        flow2 = excludedStatuses,
        transform = ::Pair
    ).map { ChipFilterSegregation(it.first, it.second) }

    private val page = stateStore.page

    val chipStatusGroup = combine(allStatuses, includedStatuses, excludedStatuses) { (all, included, excluded) ->
        ChipFilterGroup(
            type = ChipFilterType.STATUS,
            allFilters = all.orEmpty().sorted().toImmutableList(),
            includedFilters = included.orEmpty().sorted().toImmutableList(),
            excludedFilters = excluded.orEmpty().sorted().toImmutableList()
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = ChipFilterGroup(type = ChipFilterType.GENRE, persistentListOf(), persistentListOf(), persistentListOf())
    )

    val mediaSort = selectedSort
        .combine(isDescending, ::Pair)
        .map { (sort, isDescending) -> Media.Sort.pollute(sort, isDescending) }

    val isAdult = stateStore.isAdult

    init {
        val hasExplicitRouteArgs = navArgs.sortName != null ||
            navArgs.season != null ||
            navArgs.year != null ||
            navArgs.genre != null ||
            navArgs.isLatestEpisodes

        if (hasExplicitRouteArgs && savedStateHandle.get<Boolean>(KEY_ROUTE_APPLIED) != true) {
            savedStateHandle[KEY_ROUTE_APPLIED] = true
            stateStore.hasLoadedSavedSort.value = true
            stateStore.searchQuery.value = null
            stateStore.mediaType.value = navArgs.mediaType ?: MediaType.ANIME.name
            val resolvedSort = if (navArgs.isLatestEpisodes) {
                Media.Sort.LATEST_EPISODES
            } else {
                navArgs.sortName?.let { Media.Sort.safeValueOf(it) } ?: Media.Sort.POPULARITY
            }
            stateStore.selectedSort.value = resolvedSort
            stateStore.isDescending.value = if (resolvedSort == Media.Sort.LATEST_EPISODES) {
                true
            } else {
                navArgs.isDescending ?: true
            }
            stateStore.selectedSeason.value = navArgs.season
            stateStore.selectedYear.value = navArgs.year
            val initialGenres = setOfNotNull(navArgs.genre)
            stateStore.includedGenres.value = initialGenres
            stateStore.excludedGenres.value = emptySet()
            _allGenres.value?.let { all -> stateStore.allGenres.value = all - initialGenres }
            stateStore.includedFormats.value = emptySet()
            stateStore.excludedFormats.value = emptySet()
            _allFormats.value?.let { all -> stateStore.allFormats.value = all }
            stateStore.includedStatuses.value = emptySet()
            stateStore.excludedStatuses.value = emptySet()
            _allStatuses.value?.let { all -> stateStore.allStatuses.value = all }
            stateStore.isAdult.value = navArgs.genre == "Hentai"
            stateStore.page.value = 1
        } else if (!stateStore.hasLoadedSavedSort.value) {
            viewModelScope.launch {
                val savedSortName = preferencesRepository.exploreSort.firstOrNull()
                val savedDescending = preferencesRepository.exploreSortDescending.firstOrNull() ?: true
                val resolvedSort = savedSortName
                    ?.let { Media.Sort.safeValueOf(it) }
                    ?: Media.Sort.LATEST_EPISODES
                val isManga = stateStore.mediaType.value == MediaType.MANGA.name
                val effectiveSort = if (isManga &&
                    (resolvedSort == Media.Sort.EPISODES || resolvedSort == Media.Sort.LATEST_EPISODES)
                ) {
                    Media.Sort.POPULARITY
                } else {
                    resolvedSort
                }
                stateStore.selectedSort.value = effectiveSort
                stateStore.isDescending.value = if (effectiveSort == Media.Sort.LATEST_EPISODES) {
                    true
                } else {
                    savedDescending
                }
                stateStore.hasLoadedSavedSort.value = true
            }
        }

        viewModelScope.launch(Dispatchers.IO) {
            if (_allGenres.value == null) {
                setAllFilters(
                    filterType = ChipFilterType.GENRE,
                    allFilters = mediaListRepository.fetchMediaGenres(isAdult = true).toSet(),
                )
            }
            if (_allFormats.value == null) {
                val activeType = MediaType.valueOf(stateStore.mediaType.value)
                val formats = if (activeType == MediaType.ANIME) {
                    Media.Format.animeFormats()
                } else {
                    Media.Format.mangaFormats()
                }.map { it.name }.toSet()
                setAllFilters(filterType = ChipFilterType.FORMAT, allFilters = formats)
            }
            if (_allStatuses.value == null) {
                setAllFilters(
                    filterType = ChipFilterType.STATUS,
                    allFilters = Media.Status.entries.map { it.name }.toSet(),
                )
            }
            navArgs.genre?.let { genre ->
                if (hasExplicitRouteArgs && genre !in includedGenres.value) {
                    includeFilter(filterType = ChipFilterType.GENRE, filter = genre)
                }
            }
        }
    }

    val filterSheetOptions = combine(
        flow = genreSegregation,
        flow2 = seasonYear,
        flow3 = formatSegregation,
        flow4 = statusSegregation,
        flow5 = isAdult,
        flow6 = mediaType.onEach {
            val activeMediaType = MediaType.valueOf(it)
            if (activeMediaType == MediaType.MANGA && stateStore.selectedSeason.value != null) {
                stateStore.selectedSeason.value = null
            }
            setAllFilters(
                filterType = ChipFilterType.FORMAT,
                allFilters = when (activeMediaType) {
                    MediaType.ANIME -> Media.Format.animeFormats()
                    else -> Media.Format.mangaFormats()
                }.map { format -> format.name }.toSet()
            )
        },
        transform = { genres, seasonYear, format, status, isAdult, type ->
            FilterSheetOptions(
                genres = genres,
                seasonYear = seasonYear,
                format = format,
                status = status,
                isAdult = isAdult,
                mediaType = type,
            )
        }
    )

    val isNsfwEnabled = combine(
        preferencesRepository.isNsfwEnabled.filterNotNull(),
        preferencesRepository.allowHentai.filterNotNull(),
    ) { nsfw, allowHentai -> nsfw && allowHentai }

    val prefs = combine(
        flow = preferencesRepository.isNsfwEnabled.filterNotNull(),
        flow2 = preferencesRepository.language.filterNotNull(),
        flow3 = preferencesRepository.explorePerPage.filterNotNull(),
        flow4 = preferencesRepository.allowHentai.filterNotNull(),
        transform = { isNsfwEnabled, language, explorePerPage, allowHentai ->
            Prefs(isNsfwEnabled, Media.Language.safeValueOf(language), explorePerPage, allowHentai)
        }
    )

    val filterStrategy = combine(
        flow = combine(selectedSort, mediaSort, ::Pair),
        flow2 = searchQuery,
        flow3 = filterSheetOptions,
        flow4 = page,
        flow5 = combine(
            prefs,
            stateStore.hasLoadedSavedSort.filter { it },
        ) { p, _ -> p },
        transform = { (rawSort, sort), searchQuery, filterSheetOptions, page, prefs ->
            val hasHentaiGenre = "Hentai" in filterSheetOptions.genres.included
            val allowHentai = prefs.allowHentai
            FilterStrategy(
                mediaType = MediaType.valueOf(filterSheetOptions.mediaType),
                sort = listOf(sort),
                page = page,
                search = searchQuery,
                includedGenres = filterSheetOptions.genres.included.toList().ifEmpty { null },
                excludedGenres = filterSheetOptions.genres.excluded.toList().ifEmpty { null },
                season = filterSheetOptions.seasonYear.season?.let { MediaSeason.safeValueOf(it) },
                year = filterSheetOptions.seasonYear.year,
                includedFormats = filterSheetOptions.format.included.map { MediaFormat.valueOf(it) }.ifEmpty { null },
                excludedFormats = filterSheetOptions.format.excluded.map { MediaFormat.valueOf(it) }.ifEmpty { null },
                includedStatuses = filterSheetOptions.status.included.map { MediaStatus.valueOf(it) }.ifEmpty { null },
                excludedStatuses = filterSheetOptions.status.excluded.map { MediaStatus.valueOf(it) }.ifEmpty { null },
                isAdult = allowHentai && (filterSheetOptions.isAdult || hasHentaiGenre),
                isNsfwEnabled = allowHentai && (prefs.isNsfwEnabled || !searchQuery.isNullOrBlank() || hasHentaiGenre),
                language = prefs.language,
                perPage = prefs.listSize,
                isLatestEpisodes = rawSort == Media.Sort.LATEST_EPISODES,
            )
        }
    )

    var shouldDebounce = false

    private val _isSearching = MutableStateFlow(false)

    /** `true` while any Explore search API call (AniList, Jikan, or streaming providers) is active. */
    val isSearching: StateFlow<Boolean> = _isSearching.asStateFlow()

    @OptIn(FlowPreview::class)
    val explorePage = combine(
        flow = filterStrategy,
        flow2 = refreshTrigger.onStart { emit(Unit) },
        transform = ::Pair,
    ).onEach { (strategy, _) ->
        _isSearching.value = !strategy.search.isNullOrBlank()
    }.debounce { (strategy, _) ->
        if (shouldDebounce && !strategy.search.isNullOrBlank()) {
            SEARCH_DEBOUNCE_MS
        } else {
            shouldDebounce = true
            0L
        }
    }.flatMapLatest { (filterStrategy, _) ->
        flow {
            try {
                if (filterStrategy.isLatestEpisodes && filterStrategy.search.isNullOrBlank()) {
                    _isSearching.value = false
                    emit(Resource.loading())
                    val t0 = System.currentTimeMillis()
                    val latest = mediaListRepository
                        .fetchLatestEpisodesMediumList(useNetwork, filterStrategy)
                        .asResource()
                        .firstOrNull()
                    val ms = (System.currentTimeMillis() - t0).coerceAtLeast(0L)
                    when (latest) {
                        is Resource.Success -> AppLog.i(
                            LogChannel.UI,
                            "ExploreViewModel",
                            "Browse latestEpisodes page=${filterStrategy.page} results=${latest.data.list.size} (${ms}ms)",
                        )
                        is Resource.Error -> AppLog.w(
                            LogChannel.UI,
                            "ExploreViewModel",
                            "Browse latestEpisodes failed page=${filterStrategy.page} (${ms}ms): ${latest.message}",
                        )
                        else -> Unit
                    }
                    emit(latest)
                    return@flow
                }

                val query = filterStrategy.search?.trim()
                val hasExtraFilters = filterStrategy.includedGenres != null ||
                    filterStrategy.excludedGenres != null ||
                    filterStrategy.season != null ||
                    filterStrategy.year != null ||
                    filterStrategy.includedFormats != null ||
                    filterStrategy.excludedFormats != null ||
                    filterStrategy.includedStatuses != null ||
                    filterStrategy.excludedStatuses != null ||
                    filterStrategy.isAdult

                if (!query.isNullOrEmpty() &&
                    filterStrategy.mediaType == MediaType.ANIME &&
                    filterStrategy.page == 1
                ) {
                    val allowHentaiInSearch = filterStrategy.isNsfwEnabled
                    var hasEmittedResults = false
                    providerSearchHelper.searchAnimeProgressive(
                        query = query,
                        allowHentai = allowHentaiInSearch,
                        forceRefresh = useNetwork,
                        cacheResult = !hasExtraFilters,
                        fetchAnilist = {
                            mediaListRepository
                                .fetchMediaMediumList(useNetwork, filterStrategy)
                                .asResource()
                                .firstOrNull()
                                ?.data
                        },
                    ).collect { progress ->
                        _isSearching.value = progress.isSearching
                        if (progress.results.isNotEmpty() || !progress.isSearching) {
                            hasEmittedResults = true
                            emit(
                                Resource.success(
                                    Page(list = progress.results, info = progress.pageInfo)
                                )
                            )
                        } else if (!hasEmittedResults) {
                            emit(Resource.loading())
                        }
                    }
                } else {
                    val isTextSearch = !query.isNullOrEmpty()
                    _isSearching.value = isTextSearch
                    emit(Resource.loading())
                    val t0 = System.currentTimeMillis()
                    val anilistResource = mediaListRepository
                        .fetchMediaMediumList(useNetwork, filterStrategy)
                        .asResource()
                        .firstOrNull()
                    val ms = (System.currentTimeMillis() - t0).coerceAtLeast(0L)
                    when (anilistResource) {
                        is Resource.Success -> AppLog.i(
                            LogChannel.UI,
                            "ExploreViewModel",
                            "Browse type=${filterStrategy.mediaType.name} page=${filterStrategy.page} " +
                                "query='${query.orEmpty()}' results=${anilistResource.data.list.size} (${ms}ms)",
                        )
                        is Resource.Error -> AppLog.w(
                            LogChannel.UI,
                            "ExploreViewModel",
                            "Browse failed type=${filterStrategy.mediaType.name} page=${filterStrategy.page} " +
                                "query='${query.orEmpty()}' (${ms}ms): ${anilistResource.message}",
                        )
                        else -> Unit
                    }
                    val rankedResource = if (isTextSearch && anilistResource is Resource.Success) {
                        val ranked = providerSearchHelper.rankByRelevance(
                            query = query,
                            results = anilistResource.data.list,
                        )
                        Resource.success(anilistResource.data.copy(list = ranked))
                    } else {
                        anilistResource
                    }
                    _isSearching.value = false
                    emit(rankedResource)
                }
            } finally {
                _isSearching.value = false
            }
        }
    }
    .stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(1000),
        initialValue = Resource.loading()
    )

    /** Returns fallback metadata for [mediaId] when resolved via ani-cli or Jikan. */
    fun getFallbackMeta(mediaId: Int): SearchFallbackMeta? = providerSearchHelper.getFallbackMeta(mediaId)

    fun setMediaSort(sort: Media.Sort) {
        AppLog.i(LogChannel.UI, "ExploreViewModel", "Sort changed -> ${sort.name}")
        stateStore.selectedSort.value = sort
        if (sort == Media.Sort.LATEST_EPISODES) {
            stateStore.isDescending.value = true
        }
        stateStore.page.value = 1
        viewModelScope.launch {
            preferencesRepository.setExploreSort(sort.name)
            if (sort == Media.Sort.LATEST_EPISODES) {
                preferencesRepository.setExploreSortDescending(true)
            }
        }
    }

    fun setIsDescending(isDescending: Boolean) {
        if (stateStore.selectedSort.value == Media.Sort.LATEST_EPISODES) {
            return
        }
        AppLog.i(LogChannel.UI, "ExploreViewModel", "Sort order descending -> $isDescending")
        stateStore.isDescending.value = isDescending
        stateStore.page.value = 1
        viewModelScope.launch {
            preferencesRepository.setExploreSortDescending(isDescending)
        }
    }

    fun setSearchQuery(searchQuery: String?) {
        stateStore.searchQuery.value = searchQuery
        stateStore.page.value = 1
    }

    /** Immediately executes the current search query without waiting for debounce. */
    fun submitSearchQuery() {
        AppLog.i(
            LogChannel.UI,
            "ExploreViewModel",
            "Explore search submitted query='${stateStore.searchQuery.value.orEmpty()}' type=${stateStore.mediaType.value}",
        )
        shouldDebounce = false
        refreshTrigger.tryEmit(Unit)
    }

    fun setMediaType(type: String) {
        if (stateStore.mediaType.value != type) {
            AppLog.i(LogChannel.UI, "ExploreViewModel", "MediaType changed -> $type")
            if (type == MediaType.MANGA.name &&
                (stateStore.selectedSort.value == Media.Sort.EPISODES ||
                    stateStore.selectedSort.value == Media.Sort.LATEST_EPISODES)
            ) {
                stateStore.selectedSort.value = Media.Sort.POPULARITY
            }
            stateStore.mediaType.value = type
            stateStore.page.value = 1
            resetFilter(ChipFilterType.FORMAT)
        }
    }

    private fun setAllFilters(filterType: ChipFilterType, allFilters: Set<String>?) {
        when (filterType) {
            ChipFilterType.GENRE -> {
                _allGenres.value = allFilters
                allGenres.value = allFilters
                    ?.minus(includedGenres.value)
                    ?.minus(excludedGenres.value)
            }
            ChipFilterType.FORMAT -> {
                _allFormats.value = allFilters
                allFormats.value = allFilters
                    ?.minus(includedFormats.value)
                    ?.minus(excludedFormats.value)
            }
            ChipFilterType.STATUS -> {
                _allStatuses.value = allFilters
                allStatuses.value = allStatuses.value ?: allFilters
            }
        }
    }

    fun includeFilter(filterType: ChipFilterType, filter: String?) {
        if (filter == null) return
        stateStore.page.value = 1
        when (filterType) {
            ChipFilterType.GENRE -> {
                includedGenres.value = includedGenres.value + filter
                allGenres.value = allGenres.value?.minus(filter)
            }
            ChipFilterType.FORMAT -> {
                includedFormats.value = includedFormats.value + filter
                allFormats.value = allFormats.value?.minus(filter)
            }
            ChipFilterType.STATUS -> {
                includedStatuses.value = includedStatuses.value + filter
                allStatuses.value = allStatuses.value?.minus(filter)
            }
        }
    }

    fun excludeFilter(filterType: ChipFilterType, filter: String?) {
        if (filter == null) return
        stateStore.page.value = 1
        when (filterType) {
            ChipFilterType.GENRE -> {
                excludedGenres.value = excludedGenres.value + filter
                includedGenres.value = includedGenres.value - filter
            }
            ChipFilterType.FORMAT -> {
                excludedFormats.value = excludedFormats.value + filter
                includedFormats.value = includedFormats.value - filter
            }
            ChipFilterType.STATUS -> {
                excludedStatuses.value = excludedStatuses.value + filter
                includedStatuses.value = includedStatuses.value - filter
            }
        }
    }

    fun clearFilter(filterType: ChipFilterType, filter: String?) {
        if (filter == null) return
        stateStore.page.value = 1
        when (filterType) {
            ChipFilterType.GENRE -> {
                allGenres.value = allGenres.value?.plus(filter)
                excludedGenres.value = excludedGenres.value - filter
            }
            ChipFilterType.FORMAT -> {
                allFormats.value = allFormats.value?.plus(filter)
                excludedFormats.value = excludedFormats.value - filter
            }
            ChipFilterType.STATUS -> {
                allStatuses.value = allStatuses.value?.plus(filter)
                excludedStatuses.value = excludedStatuses.value - filter
            }
        }
    }

    fun setMediaSeason(season: String?) {
        AppLog.i(LogChannel.UI, "ExploreViewModel", "Filter season -> $season")
        stateStore.selectedSeason.value = season
        stateStore.page.value = 1
    }

    fun setMediaYear(year: Int?) {
        AppLog.i(LogChannel.UI, "ExploreViewModel", "Filter year -> $year")
        stateStore.selectedYear.value = year
        stateStore.page.value = 1
    }

    fun setPage(page: Int) {
        AppLog.i(LogChannel.UI, "ExploreViewModel", "Page changed -> $page")
        stateStore.page.value = page
    }

    fun setIsAdult(isAdult: Boolean) {
        AppLog.i(LogChannel.UI, "ExploreViewModel", "Filter isAdult -> $isAdult")
        stateStore.isAdult.value = isAdult
        stateStore.page.value = 1
    }

    fun resetFilter(filterType: ChipFilterType) {
        stateStore.page.value = 1
        when (filterType) {
            ChipFilterType.GENRE -> {
                allGenres.value = _allGenres.value
                includedGenres.value = emptySet()
                excludedGenres.value = emptySet()
            }
            ChipFilterType.FORMAT -> {
                allFormats.value = _allFormats.value
                includedFormats.value = emptySet()
                excludedFormats.value = emptySet()
            }
            ChipFilterType.STATUS -> {
                allStatuses.value = _allStatuses.value
                includedStatuses.value = emptySet()
                excludedStatuses.value = emptySet()
            }
        }
    }

    fun reset() {
        AppLog.i(LogChannel.UI, "ExploreViewModel", "All Explore filters reset")
        stateStore.searchQuery.value = null
        stateStore.selectedSort.value = Media.Sort.LATEST_EPISODES
        stateStore.isDescending.value = true
        stateStore.selectedSeason.value = null
        stateStore.selectedYear.value = null
        stateStore.isAdult.value = false
        ChipFilterType.entries.forEach {
            resetFilter(it)
        }
        stateStore.page.value = 1
        viewModelScope.launch {
            preferencesRepository.setExplorePerPage(PreferencesRepository.DEFAULT_EXPLORE_PER_PAGE)
            preferencesRepository.setExploreSort(PreferencesRepository.DEFAULT_EXPLORE_SORT)
            preferencesRepository.setExploreSortDescending(true)
        }
    }

    fun refresh(setIsRefreshing: (Boolean) -> Unit) = viewModelScope.launch {
        AppLog.i(LogChannel.UI, "ExploreViewModel", "User pulled to refresh Explore")
        setIsRefreshing(true)
        useNetwork = true
        refreshTrigger.emit(Unit)
        delay(1500.milliseconds)
        useNetwork = false
        setIsRefreshing(false)
    }

    val yearRange = getYears()

    private fun getYears(): IntRange {
        val now = Clock.System.now()
        val timeZone = TimeZone.currentSystemDefault()
        val currentYear = now.toLocalDateTime(timeZone).year
        return EARLIEST_YEAR..currentYear + 1
    }

    companion object {
        private const val SEARCH_QUERY = "searchQuery"
        private const val SEARCH_DEBOUNCE_MS = 350L
        private const val EARLIEST_YEAR = 1940
        private const val KEY_ROUTE_APPLIED = "explore_route_applied"
    }

    enum class ChipFilterType(val tag: String) {
        GENRE(Constants.GENRES),
        FORMAT(Constants.FORMATS),
        STATUS(Constants.STATUSES)
    }

    data class ChipFilterGroup(
        val type: ChipFilterType,
        val allFilters: ImmutableList<String>,
        val includedFilters: ImmutableList<String>,
        val excludedFilters: ImmutableList<String>,
    )

    data class ChipFilterSegregation(
        val included: Set<String>,
        val excluded: Set<String>,
    )

    data class SeasonYear(
        val season: String?,
        val year: Int?,
    )

    data class FilterSheetOptions(
        val genres: ChipFilterSegregation,
        val seasonYear: SeasonYear,
        val format: ChipFilterSegregation,
        val status: ChipFilterSegregation,
        val isAdult: Boolean,
        val mediaType: String,
    )
}

inline fun <
        T1,
        T2,
        T3,
        T4,
        T5,
        T6,
        R
        > combine(
    flow: Flow<T1>,
    flow2: Flow<T2>,
    flow3: Flow<T3>,
    flow4: Flow<T4>,
    flow5: Flow<T5>,
    flow6: Flow<T6>,
    crossinline transform: suspend (
        T1,
        T2,
        T3,
        T4,
        T5,
        T6,
    ) -> R,
): Flow<R> = combine(
    flow,
    flow2,
    flow3,
    flow4,
    flow5,
    flow6,
) { args: Array<*> ->
    @Suppress("UNCHECKED_CAST")
    transform(
        args[0] as T1,
        args[1] as T2,
        args[2] as T3,
        args[3] as T4,
        args[4] as T5,
        args[5] as T6,
    )
}
