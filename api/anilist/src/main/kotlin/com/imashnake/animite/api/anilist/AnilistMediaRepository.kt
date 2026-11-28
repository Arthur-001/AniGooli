package com.imashnake.animite.api.anilist

import com.apollographql.apollo.ApolloClient
import com.apollographql.apollo.api.Optional
import com.apollographql.cache.normalized.FetchPolicy
import com.apollographql.cache.normalized.fetchPolicy
import com.imashnake.animite.api.anilist.sanitize.explore.FilterStrategy
import com.imashnake.animite.api.anilist.sanitize.media.Info
import com.imashnake.animite.api.anilist.sanitize.media.Media
import com.imashnake.animite.api.anilist.sanitize.media.MediaList
import com.imashnake.animite.api.anilist.sanitize.media.Page
import com.imashnake.animite.api.anilist.type.MediaSort
import com.imashnake.animite.api.anilist.type.MediaStatus
import com.imashnake.animite.api.anilist.type.MediaType
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onEach

private const val HENTAI = "Hentai"
private const val ANILIST_MAX_PER_PAGE = 50
private const val MAX_LATEST_EPISODES_API_PAGES = 5
private const val MAX_HOME_LATEST_EPISODES_API_PAGES = 2
private const val MIN_API_PAGES_BEFORE_EARLY_STOP = 3
private const val LATEST_EPISODES_CACHE_TTL_MS = 300_000L
private const val EXPLORE_PAGE_CACHE_TTL_MS = 300_000L
private const val MAX_EXPLORE_PAGE_CACHE_ENTRIES = 40
private const val EXPLORE_PAGE_CACHE_LOAD_FACTOR = 0.75f
private const val MILLIS_PER_SECOND = 1000L
private const val DATE_YEAR_MULTIPLIER = 10000
private const val START_DATE_OFFSET = 101
private const val END_DATE_OFFSET = 1231

/**
 * Internal model pairing a [Media.Medium] with its airing schedule metadata for Latest Episodes
 * filtering and pagination.
 */
internal data class LatestEpisodeEntry(
    val media: Media.Medium,
    val isAdult: Boolean,
    val status: MediaStatus?,
    val genres: Set<String>,
    val airingAt: Int,
    val episode: Int,
)

/**
 * Chunk calculation for fetching an Explore UI page larger than AniList's 50-item API cap.
 */
internal data class MultiChunkPlan(
    val firstApiPage: Int,
    val lastApiPage: Int,
    val offsetInFirstChunk: Int,
)

/**
 * Pure filtering, deduplication, and pagination helpers for Explore lists.
 */
internal object ExplorePaginationHelper {
    /**
     * Filters [entries] according to [filterStrategy] (defaulting to currently [MediaStatus.RELEASING]
     * anime unless explicit status filters are provided) and returns the requested [Page].
     */
    fun filterAndPaginateLatestEpisodes(
        entries: List<LatestEpisodeEntry>,
        filterStrategy: FilterStrategy,
    ): Page<Media.Medium> {
        val filtered = entries.asSequence()
            .filter { entry -> matchesLatestEpisodeFilters(entry, filterStrategy) }
            .map { it.media }
            .toList()

        val safePerPage = filterStrategy.perPage.coerceAtLeast(1)
        val lastPage = maxOf(1, (filtered.size + safePerPage - 1) / safePerPage)
        val safePage = filterStrategy.page.coerceIn(1, lastPage)
        val fromIndex = ((safePage - 1) * safePerPage).coerceAtMost(filtered.size)
        val toIndex = (fromIndex + safePerPage).coerceAtMost(filtered.size)
        val pageItems = filtered.subList(fromIndex, toIndex).toImmutableList()

        return Page(
            list = pageItems,
            info = Info(
                currentPage = safePage,
                lastPage = lastPage,
                hasNextPage = safePage < lastPage,
                perPage = safePerPage,
            ),
        )
    }

    private fun matchesLatestEpisodeFilters(
        entry: LatestEpisodeEntry,
        filterStrategy: FilterStrategy,
    ): Boolean {
        val isHentaiEntry = entry.isAdult || entry.genres.any { it.equals(HENTAI, ignoreCase = true) }
        val passesAdult = if (filterStrategy.isNsfwEnabled) {
            if (filterStrategy.isAdult) isHentaiEntry else true
        } else {
            !isHentaiEntry
        }
        val passesStatus = matchesStatusFilter(entry.status, filterStrategy)
        val passesSingleGenre = filterStrategy.genre?.let { it in entry.genres } ?: true
        val passesIncludedGenres = filterStrategy.includedGenres
            ?.let { required -> required.all { it in entry.genres } }
            ?: true
        val passesExcludedGenres = filterStrategy.excludedGenres
            ?.let { forbidden -> forbidden.none { it in entry.genres } }
            ?: true
        val passesSeason = filterStrategy.season
            ?.let { entry.media.season?.name == it.name }
            ?: true
        val passesYear = filterStrategy.year
            ?.let { entry.media.seasonYear == it }
            ?: true
        val formatName = entry.media.format?.name
        val passesIncludedFormats = filterStrategy.includedFormats
            ?.let { formats -> formatName != null && formats.any { it.name == formatName } }
            ?: true
        val passesExcludedFormats = filterStrategy.excludedFormats
            ?.let { formats -> formatName == null || formats.none { it.name == formatName } }
            ?: true

        return passesAdult &&
            passesStatus &&
            passesSingleGenre &&
            passesIncludedGenres &&
            passesExcludedGenres &&
            passesSeason &&
            passesYear &&
            passesIncludedFormats &&
            passesExcludedFormats
    }

    private fun matchesStatusFilter(
        status: MediaStatus?,
        filterStrategy: FilterStrategy,
    ): Boolean {
        val hasExplicitStatusFilter = !filterStrategy.includedStatuses.isNullOrEmpty() ||
            !filterStrategy.excludedStatuses.isNullOrEmpty()
        if (!hasExplicitStatusFilter) {
            return status == MediaStatus.RELEASING
        }
        val passesIncluded = filterStrategy.includedStatuses
            ?.let { status != null && status in it }
            ?: true
        val passesExcluded = filterStrategy.excludedStatuses
            ?.let { status == null || status !in it }
            ?: true
        return passesIncluded && passesExcluded
    }

    /**
     * Computes which 50-item AniList API pages must be fetched to satisfy UI [page] with [perPage].
     */
    fun computeMultiChunkPlan(
        page: Int,
        perPage: Int,
        apiPerPage: Int = ANILIST_MAX_PER_PAGE,
    ): MultiChunkPlan {
        val safePage = page.coerceAtLeast(1)
        val safePerPage = perPage.coerceAtLeast(1)
        val startIndex = (safePage - 1) * safePerPage
        val endIndex = startIndex + safePerPage
        return MultiChunkPlan(
            firstApiPage = startIndex / apiPerPage + 1,
            lastApiPage = (endIndex - 1) / apiPerPage + 1,
            offsetInFirstChunk = startIndex % apiPerPage,
        )
    }

    /**
     * Slices [combinedItems] to the requested UI page window, deduplicates items by id,
     * and calculates accurate [Info] bounds for [perPage] > 50.
     */
    @Suppress("LongParameterList")
    fun buildMultiChunkPage(
        combinedItems: List<Media.Medium>,
        page: Int,
        perPage: Int,
        offsetInFirstChunk: Int,
        apiLastPage: Int?,
        lastFetchedApiPage: Int,
        lastChunkSize: Int,
        lastChunkHasNextPage: Boolean?,
        apiPerPage: Int = ANILIST_MAX_PER_PAGE,
    ): Page<Media.Medium> {
        val safePage = page.coerceAtLeast(1)
        val safePerPage = perPage.coerceAtLeast(1)
        val fromIndex = offsetInFirstChunk.coerceIn(0, combinedItems.size)
        val toIndex = (fromIndex + safePerPage).coerceIn(fromIndex, combinedItems.size)
        val pageItems = combinedItems.subList(fromIndex, toIndex)
            .distinctBy { it.id }
            .toImmutableList()

        if (lastChunkHasNextPage == false) {
            val hasLeftoverInFetched = toIndex < combinedItems.size
            if (!hasLeftoverInFetched) {
                return Page(
                    list = pageItems,
                    info = Info(
                        currentPage = safePage,
                        lastPage = safePage,
                        hasNextPage = false,
                        perPage = safePerPage,
                    ),
                )
            }
            val totalItems = ((lastFetchedApiPage - 1) * apiPerPage + lastChunkSize)
                .coerceAtLeast(0)
            val computedLast = maxOf(1, (totalItems + safePerPage - 1) / safePerPage)
            return Page(
                list = pageItems,
                info = Info(
                    currentPage = safePage,
                    lastPage = maxOf(safePage, computedLast),
                    hasNextPage = true,
                    perPage = safePerPage,
                ),
            )
        }

        val estimatedMaxTotal = (apiLastPage ?: lastFetchedApiPage) * apiPerPage
        val computedLast = maxOf(1, (estimatedMaxTotal + safePerPage - 1) / safePerPage)
        return Page(
            list = pageItems,
            info = Info(
                currentPage = safePage,
                lastPage = maxOf(safePage + 1, computedLast),
                hasNextPage = true,
                perPage = safePerPage,
            ),
        )
    }
}

/**
 * In-memory LRU + TTL cache keyed by full [FilterStrategy] so Explore pages retain their own
 * isolated `pageInfo` and sorted items without colliding on Apollo's shared `Page` cache node.
 */
internal class ExplorePageCache(
    private val maxEntries: Int = MAX_EXPLORE_PAGE_CACHE_ENTRIES,
    private val ttlMs: Long = EXPLORE_PAGE_CACHE_TTL_MS,
) {
    private data class Entry(
        val page: Page<Media.Medium>,
        val cachedAtMs: Long,
    )

    private val entries = object : LinkedHashMap<FilterStrategy, Entry>(
        maxEntries,
        EXPLORE_PAGE_CACHE_LOAD_FACTOR,
        true,
    ) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<FilterStrategy, Entry>?,
        ): Boolean = size > maxEntries
    }

    /** Returns the cached [Page] for [key] if present and unexpired at [nowMs], else `null`. */
    fun get(key: FilterStrategy, nowMs: Long): Page<Media.Medium>? = synchronized(entries) {
        val entry = entries[key] ?: return null
        if (nowMs - entry.cachedAtMs >= ttlMs) {
            entries.remove(key)
            return null
        }
        entry.page
    }

    /** Stores [page] in the cache for [key] recorded at [nowMs]. */
    fun put(key: FilterStrategy, page: Page<Media.Medium>, nowMs: Long) {
        synchronized(entries) {
            entries[key] = Entry(page = page, cachedAtMs = nowMs)
        }
    }
}

/**
 * Repository for fetching [MediaQuery.Media] or a list of [MediaListQuery.Medium].
 *
 * @param apolloClient Default apollo client.
 * [fetchMediaList] - Fetches a list of [MediaListQuery.Medium].
 * [fetchMedia] - Fetches detailed media: [MediaQuery.Media].
 */
@Suppress("LongParameterList", "TooManyFunctions")
class AnilistMediaRepository(
    private val apolloClient: ApolloClient,
) {
    private data class LatestEpisodesCache(
        val language: Media.Language,
        val fetchedAtMs: Long,
        val entries: List<LatestEpisodeEntry>,
    )

    @Volatile
    private var latestEpisodesCache: LatestEpisodesCache? = null

    private val explorePageCache = ExplorePageCache()

    /** Fetches a small media list row for the Anime and Manga home screens. */
    fun fetchMediaList(
        useNetwork: Boolean,
        filterStrategy: FilterStrategy
    ): Flow<Result<MediaList>> = with(filterStrategy) {
        apolloClient.query(
            MediaListQuery(
                type = Optional.presentIfNotNull(mediaType),
                page = Optional.presentIfNotNull(page),
                perPage = Optional.presentIfNotNull(perPage),
                sort = Optional.presentIfNotNull(sort),
                season = Optional.presentIfNotNull(season),
                seasonYear = Optional.presentIfNotNull(year),
                isAdult = Optional.presentIfNotNull(if (isNsfwEnabled) null else false)
            )
        )
        .fetchPolicy(
            if (useNetwork) {
                FetchPolicy.NetworkFirst
            } else {
                FetchPolicy.CacheFirst
            }
        )
        .toFlow()
        .filter { it.exception == null }
        .asResult {
            MediaList(
                list = it.page?.media.orEmpty().filterNotNull().map { query ->
                    Media.Small(query.mediaSmall, language)
                }.toImmutableList(),
                filterStrategy = this,
            )
        }
    }

    /**
     * Fetches paginated media results for Explore, handling AniList's 50-item API cap
     * transparently when [FilterStrategy.perPage] is 75 or 100.
     */
    fun fetchMediaMediumList(
        useNetwork: Boolean,
        filterStrategy: FilterStrategy
    ): Flow<Result<Page<Media.Medium>>> = with(filterStrategy) {
        val effectiveSort = if (!search.isNullOrBlank() && isLatestEpisodes) {
            listOf(MediaSort.POPULARITY_DESC)
        } else {
            sort
        }
        val safePage = page.coerceAtLeast(1)
        val targetPerPage = perPage.coerceAtLeast(1)
        val cacheKey = copy(sort = effectiveSort, page = safePage, perPage = targetPerPage)
        val cachedPage = if (!useNetwork) {
            explorePageCache.get(cacheKey, System.currentTimeMillis())
        } else {
            null
        }
        val fetchPolicy = if (useNetwork) FetchPolicy.NetworkOnly else FetchPolicy.NetworkFirst

        when {
            cachedPage != null -> flowOf(Result.success(cachedPage))
            targetPerPage <= ANILIST_MAX_PER_PAGE -> {
                apolloClient.query(
                    buildMediaMediumListQuery(
                        filterStrategy = this,
                        queryPage = safePage,
                        queryPerPage = targetPerPage,
                        effectiveSort = effectiveSort,
                    )
                )
                    .fetchPolicy(fetchPolicy)
                    .toFlow()
                    .filter { it.exception == null }
                    .asResult { data ->
                        val items = data.page?.media.orEmpty()
                            .filterNotNull()
                            .map { query -> Media.Medium(query.mediaMedium, language) }
                            .distinctBy { it.id }
                            .toImmutableList()
                        Page(
                            list = items,
                            info = data.page?.pageInfo?.let { Info(it, targetPerPage) }
                        )
                    }
                    .onEach { result ->
                        result.getOrNull()?.let { freshPage ->
                            explorePageCache.put(cacheKey, freshPage, System.currentTimeMillis())
                        }
                    }
            }
            else -> fetchMediaMediumListMultiChunk(
                filterStrategy = this,
                cacheKey = cacheKey,
                targetPerPage = targetPerPage,
                effectiveSort = effectiveSort,
                fetchPolicy = fetchPolicy,
            )
        }
    }

    private fun fetchMediaMediumListMultiChunk(
        filterStrategy: FilterStrategy,
        cacheKey: FilterStrategy,
        targetPerPage: Int,
        effectiveSort: List<MediaSort>,
        fetchPolicy: FetchPolicy,
    ): Flow<Result<Page<Media.Medium>>> = flow {
        val safePage = filterStrategy.page.coerceAtLeast(1)
        val plan = ExplorePaginationHelper.computeMultiChunkPlan(
            page = safePage,
            perPage = targetPerPage,
            apiPerPage = ANILIST_MAX_PER_PAGE,
        )
        val combined = mutableListOf<Media.Medium>()
        var apiLastPage: Int? = null
        var lastChunkHasNextPage: Boolean? = null
        var lastFetchedApiPage = plan.firstApiPage
        var lastChunkSize = 0
        try {
            for (apiPage in plan.firstApiPage..plan.lastApiPage) {
                val response = apolloClient.query(
                    buildMediaMediumListQuery(
                        filterStrategy = filterStrategy,
                        queryPage = apiPage,
                        queryPerPage = ANILIST_MAX_PER_PAGE,
                        effectiveSort = effectiveSort,
                    )
                )
                    .fetchPolicy(fetchPolicy)
                    .execute()
                val data = response.data
                if (data == null) {
                    if (apiPage == plan.firstApiPage) {
                        val error = response.exception ?: IllegalStateException("Empty AniList response")
                        emit(Result.failure(error))
                        return@flow
                    }
                    break
                }
                val pageData = data.page
                val chunkItems = pageData?.media.orEmpty()
                    .filterNotNull()
                    .map { query -> Media.Medium(query.mediaMedium, filterStrategy.language) }
                combined.addAll(chunkItems)
                lastFetchedApiPage = apiPage
                lastChunkSize = chunkItems.size
                apiLastPage = pageData?.pageInfo?.lastPage
                lastChunkHasNextPage = pageData?.pageInfo?.hasNextPage
                if (lastChunkHasNextPage != true) {
                    break
                }
            }
            val builtPage = ExplorePaginationHelper.buildMultiChunkPage(
                combinedItems = combined,
                page = safePage,
                perPage = targetPerPage,
                offsetInFirstChunk = plan.offsetInFirstChunk,
                apiLastPage = apiLastPage,
                lastFetchedApiPage = lastFetchedApiPage,
                lastChunkSize = lastChunkSize,
                lastChunkHasNextPage = lastChunkHasNextPage,
                apiPerPage = ANILIST_MAX_PER_PAGE,
            )
            explorePageCache.put(cacheKey, builtPage, System.currentTimeMillis())
            emit(Result.success(builtPage))
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            emit(Result.failure(e))
        }
    }

    private fun buildMediaMediumListQuery(
        filterStrategy: FilterStrategy,
        queryPage: Int,
        queryPerPage: Int,
        effectiveSort: List<MediaSort>,
    ): MediaMediumListQuery = with(filterStrategy) {
        val useSeasonYear = season != null && year != null
        val startDate = if (!useSeasonYear && year != null) {
            year * DATE_YEAR_MULTIPLIER + START_DATE_OFFSET
        } else {
            null
        }
        val endDate = if (!useSeasonYear && year != null) {
            year * DATE_YEAR_MULTIPLIER + END_DATE_OFFSET
        } else {
            null
        }
        val seasonYear = if (useSeasonYear) year else null

        MediaMediumListQuery(
            type = Optional.presentIfNotNull(mediaType),
            page = Optional.presentIfNotNull(queryPage),
            perPage = Optional.presentIfNotNull(queryPerPage),
            sort = Optional.presentIfNotNull(effectiveSort),
            genre = Optional.presentIfNotNull(genre),
            genreIn = Optional.presentIfNotNull(includedGenres),
            genreNotIn = Optional.presentIfNotNull(excludedGenres),
            search = Optional.presentIfNotNull(search),
            season = Optional.presentIfNotNull(season),
            seasonYear = Optional.presentIfNotNull(seasonYear),
            startDate = Optional.presentIfNotNull(startDate),
            endDate = Optional.presentIfNotNull(endDate),
            formatIn = Optional.presentIfNotNull(includedFormats),
            formatNotIn = Optional.presentIfNotNull(excludedFormats),
            statusIn = Optional.presentIfNotNull(includedStatuses),
            statusNotIn = Optional.presentIfNotNull(excludedStatuses),
            isAdult = Optional.presentIfNotNull(
                if (isNsfwEnabled) {
                    if (isAdult) true else null
                } else {
                    false
                }
            ),
        )
    }

    /**
     * Fetches the most recently aired currently releasing anime episodes (ordered newest to oldest)
     * for the Anime home row.
     */
    fun fetchLatestEpisodesList(
        useNetwork: Boolean,
        filterStrategy: FilterStrategy,
    ): Flow<Result<MediaList>> = flow {
        val nowSeconds = (System.currentTimeMillis() / MILLIS_PER_SECOND).toInt()
        val targetPerPage = filterStrategy.perPage.coerceAtLeast(1)
        val fetchPolicy = if (useNetwork) FetchPolicy.NetworkOnly else FetchPolicy.CacheFirst
        val uniqueItems = LinkedHashMap<Int, Media.Small>()
        var apiPage = filterStrategy.page.coerceAtLeast(1)
        val maxPages = apiPage + MAX_HOME_LATEST_EPISODES_API_PAGES - 1
        try {
            while (uniqueItems.size < targetPerPage && apiPage <= maxPages) {
                val response = apolloClient.query(
                    LatestEpisodesQuery(
                        page = Optional.presentIfNotNull(apiPage),
                        perPage = Optional.presentIfNotNull(ANILIST_MAX_PER_PAGE),
                        airingAtLesser = Optional.presentIfNotNull(nowSeconds),
                    )
                )
                    .fetchPolicy(fetchPolicy)
                    .execute()
                val data = response.data
                if (data == null) {
                    if (uniqueItems.isEmpty()) {
                        val error = response.exception ?: IllegalStateException("Empty LatestEpisodes response")
                        emit(Result.failure(error))
                        return@flow
                    }
                    break
                }
                val schedules = data.page?.airingSchedules.orEmpty()
                collectSmallLatestEpisodes(schedules, filterStrategy, uniqueItems)
                if (data.page?.pageInfo?.hasNextPage != true || schedules.isEmpty()) {
                    break
                }
                apiPage++
            }
            val resultItems = uniqueItems.values
                .take(targetPerPage)
                .toImmutableList()
            emit(Result.success(MediaList(list = resultItems, filterStrategy = filterStrategy)))
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            emit(Result.failure(e))
        }
    }

    private fun collectSmallLatestEpisodes(
        schedules: List<LatestEpisodesQuery.AiringSchedule?>,
        filterStrategy: FilterStrategy,
        uniqueItems: LinkedHashMap<Int, Media.Small>,
    ) {
        schedules.forEach { schedule ->
            val media = schedule?.media ?: return@forEach
            if (media.status != MediaStatus.RELEASING) return@forEach
            val small = Media.Small(media.mediaSmall, filterStrategy.language)
            val isHentaiEntry = media.isAdult == true || small.isHentai
            if (!filterStrategy.isNsfwEnabled && isHentaiEntry) return@forEach
            if (!uniqueItems.containsKey(small.id)) {
                uniqueItems[small.id] = small
            }
        }
    }

    /**
     * Fetches the most recently aired anime episodes (ordered newest to oldest, globally
     * deduplicated across pages, defaulting to currently releasing anime) for the Explore list.
     */
    fun fetchLatestEpisodesMediumList(
        useNetwork: Boolean,
        filterStrategy: FilterStrategy,
    ): Flow<Result<Page<Media.Medium>>> = flow {
        val nowMs = System.currentTimeMillis()
        val cached = latestEpisodesCache
        val cacheHit = !useNetwork &&
            cached != null &&
            cached.language == filterStrategy.language &&
            nowMs - cached.fetchedAtMs < LATEST_EPISODES_CACHE_TTL_MS

        if (cacheHit) {
            emit(
                Result.success(
                    ExplorePaginationHelper.filterAndPaginateLatestEpisodes(
                        entries = cached.entries,
                        filterStrategy = filterStrategy,
                    )
                )
            )
            return@flow
        }

        try {
            val entries = fetchLatestEpisodesPages(useNetwork, filterStrategy.language, nowMs)
            emit(
                Result.success(
                    ExplorePaginationHelper.filterAndPaginateLatestEpisodes(
                        entries = entries,
                        filterStrategy = filterStrategy,
                    )
                )
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            emit(Result.failure(e))
        }
    }

    private suspend fun fetchLatestEpisodesPages(
        useNetwork: Boolean,
        language: Media.Language,
        nowMs: Long,
    ): List<LatestEpisodeEntry> {
        val nowSeconds = (nowMs / MILLIS_PER_SECOND).toInt()
        val fetchPolicy = if (useNetwork) FetchPolicy.NetworkOnly else FetchPolicy.CacheFirst
        val seenIds = LinkedHashSet<Int>()
        val collected = mutableListOf<LatestEpisodeEntry>()
        var fetchCompletedCleanly = true

        for (apiPage in 1..MAX_LATEST_EPISODES_API_PAGES) {
            val response = apolloClient.query(
                LatestEpisodesMediumQuery(
                    page = Optional.presentIfNotNull(apiPage),
                    perPage = Optional.presentIfNotNull(ANILIST_MAX_PER_PAGE),
                    airingAtLesser = Optional.presentIfNotNull(nowSeconds),
                )
            )
                .fetchPolicy(fetchPolicy)
                .execute()

            val data = response.data
            if (data == null) {
                fetchCompletedCleanly = false
                if (apiPage == 1) {
                    throw response.exception ?: IllegalStateException("Empty LatestEpisodesMedium response")
                }
                break
            }

            val schedules = data.page?.airingSchedules.orEmpty()
            if (schedules.isEmpty()) {
                break
            }

            val addedNew = collectMediumLatestEpisodes(schedules, language, seenIds, collected)
            val hasNextApiPage = data.page?.pageInfo?.hasNextPage == true
            if (!hasNextApiPage || (apiPage >= MIN_API_PAGES_BEFORE_EARLY_STOP && addedNew == 0)) {
                break
            }
        }

        if (fetchCompletedCleanly && collected.isNotEmpty()) {
            latestEpisodesCache = LatestEpisodesCache(
                language = language,
                fetchedAtMs = System.currentTimeMillis(),
                entries = collected.toList(),
            )
        }
        return collected
    }

    private fun collectMediumLatestEpisodes(
        schedules: List<LatestEpisodesMediumQuery.AiringSchedule?>,
        language: Media.Language,
        seenIds: MutableSet<Int>,
        collected: MutableList<LatestEpisodeEntry>,
    ): Int {
        var addedNew = 0
        schedules.forEach { schedule ->
            val media = schedule?.media ?: return@forEach
            val medium = Media.Medium(media.mediaMedium, language)
            if (seenIds.add(medium.id)) {
                addedNew++
                collected.add(
                    LatestEpisodeEntry(
                        media = medium,
                        isAdult = media.isAdult == true,
                        status = media.status,
                        genres = media.genres.orEmpty().filterNotNull().toSet(),
                        airingAt = schedule.airingAt,
                        episode = schedule.episode,
                    )
                )
            }
        }
        return addedNew
    }

    /** Fetches detailed metadata for a single anime or manga by [id]. */
    fun fetchMedia(
        id: Int?,
        mediaType: MediaType,
        perPage: Int = 10,
        language: Media.Language = Media.Language.ENGLISH,
        useNetwork: Boolean = false,
    ): Flow<Result<Media>> {
        return apolloClient.query(
            MediaQuery(
                id = Optional.presentIfNotNull(id),
                type = Optional.presentIfNotNull(mediaType),
                perPage = Optional.presentIfNotNull(perPage)
            )
        )
        .fetchPolicy(if (useNetwork) FetchPolicy.NetworkOnly else FetchPolicy.CacheFirst)
        .toFlow()
        .filter { it.exception == null }
        .asResult { Media(it.media!!, language) }
    }

    /** Fetches the full list of AniList genres. */
    suspend fun fetchMediaGenres(isAdult: Boolean) = apolloClient
        .query(GenresQuery())
        .fetchPolicy(FetchPolicy.CacheFirst)
        .execute()
        .data
        ?.GenreCollection
        ?.filterNotNull()
        ?.filter { genre -> if (!isAdult) genre != HENTAI else true }
        .orEmpty()
}
