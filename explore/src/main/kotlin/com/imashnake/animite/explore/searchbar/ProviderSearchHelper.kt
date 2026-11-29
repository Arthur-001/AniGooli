package com.imashnake.animite.explore.searchbar

import com.anigooli.core.logging.AppLog
import com.anigooli.core.logging.LogChannel
import com.anigooli.streaming.Hanime1Parser
import com.anigooli.streaming.HentaiStreamParser
import com.anigooli.streaming.HentaimamaParser
import com.anigooli.streaming.JikanAnimeInfo
import com.anigooli.streaming.JikanMetadataClient
import com.anigooli.streaming.ProviderAnime
import com.anigooli.streaming.StreamingRepository
import com.imashnake.animite.api.anilist.sanitize.media.Info
import com.imashnake.animite.api.anilist.sanitize.media.Media
import com.imashnake.animite.api.anilist.sanitize.media.Page
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.absoluteValue

private const val ANILIST_SEARCH_TIMEOUT_MS = 5_000L
private const val FALLBACK_SEARCH_TIMEOUT_MS = 2_500L
private const val JIKAN_SEARCH_LIMIT = 10
private const val JIKAN_GENRE_PREVIEW_LIMIT = 3
private const val MAX_CACHE_ENTRIES = 50
private const val MAX_FALLBACK_ENTRIES = 500
private const val SEARCH_CACHE_TTL_MS = 120_000L
private const val CACHE_LOAD_FACTOR = 0.75f
private const val TOTAL_PARALLEL_SOURCES = 3

private const val TIER_EXACT_MATCH = 6
private const val TIER_VARIANT_EXACT = 5
private const val TIER_PREFIX_WORD = 4
private const val TIER_WORD_MATCH = 3
private const val TIER_PREFIX_CHAR = 2
private const val TIER_SUBSTRING_MATCH = 1
private const val TIER_OTHER = 0

private val PUNCTUATION_REGEX = Regex("""[-:_/;,.!?'"()\[\]{}]+""")
private val WHITESPACE_REGEX = Regex("""\s+""")
private val VARIANT_TAG_REGEX = Regex(
    pattern = """\((?:uncensored|censored|tv\s*ver\.?|tv\s*version|dub|sub)\)""",
    option = RegexOption.IGNORE_CASE,
)

/** Resolved metadata for a search result sourced from `ani-cli` or Jikan fallback. */
data class SearchFallbackMeta(
    /** Provider ID on `ani-cli` (`miruro`) if found. */
    val providerId: String? = null,
    /** MyAnimeList ID if known. */
    val malId: Int? = null,
    /** Display title fallback. */
    val fallbackTitle: String? = null,
    /** Cover image URL fallback when AniList/Jikan metadata is unavailable. */
    val fallbackCoverImage: String? = null,
)

/**
 * Incremental search emission carrying merged [results], whether any API call
 * [isSearching], optional AniList [pageInfo], and error state [hasError].
 */
data class SearchProgress(
    /** Deduplicated and relevance-ranked search results available so far. */
    val results: ImmutableList<Media.Medium>,
    /** `true` while any parallel search API call is still running. */
    val isSearching: Boolean,
    /** Optional AniList pagination metadata for Explore search page 1. */
    val pageInfo: Info? = null,
    /** `true` if primary search failed and no results could be retrieved. */
    val hasError: Boolean = false,
)

private data class CachedSearchEntry(
    val results: ImmutableList<Media.Medium>,
    val cachedAtMs: Long,
)

private data class MergeState(
    val seenIds: HashSet<Int>,
    val seenNormalizedTitles: HashSet<String>,
    val seenMalIds: HashSet<Int>,
    val merged: ArrayList<Media.Medium>,
)

/**
 * Merges AniList, `ani-cli` ([StreamingRepository]), and Jikan (`sfw=false`) search results
 * progressively in parallel, deduplicates across languages/variants, ranks by tiered relevance
 * while preserving AniList popularity order, and caches results with TTL.
 */
@Singleton
@Suppress("TooManyFunctions")
class ProviderSearchHelper internal constructor(
    private val providerFetcher: suspend (String, Boolean) -> List<ProviderAnime>,
    private val jikanFetcher: suspend (String) -> List<JikanAnimeInfo>,
    private val providerStreamFetcher: (String, Boolean) -> Flow<List<ProviderAnime>> = { query, includeAdult ->
        flow {
            val items = providerFetcher(query, includeAdult)
            if (items.isNotEmpty()) emit(items)
        }
    },
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    @Inject
    constructor(
        streamingRepository: StreamingRepository,
        jikanMetadataClient: JikanMetadataClient,
    ) : this(
        providerFetcher = { query, includeAdult ->
            streamingRepository.searchProvider(query, includeAdult = includeAdult)
                .getOrDefault(emptyList())
        },
        jikanFetcher = { query ->
            jikanMetadataClient.searchAnime(query, limit = JIKAN_SEARCH_LIMIT)
        },
        providerStreamFetcher = { query, includeAdult ->
            streamingRepository.searchProviderProgressive(query, includeAdult = includeAdult)
        },
    )

    private val fallbackLookup = object : LinkedHashMap<Int, SearchFallbackMeta>(
        MAX_FALLBACK_ENTRIES,
        CACHE_LOAD_FACTOR,
        true,
    ) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<Int, SearchFallbackMeta>?,
        ): Boolean = size > MAX_FALLBACK_ENTRIES
    }

    private val searchCache = object : LinkedHashMap<String, CachedSearchEntry>(
        MAX_CACHE_ENTRIES,
        CACHE_LOAD_FACTOR,
        true,
    ) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, CachedSearchEntry>?,
        ): Boolean = size > MAX_CACHE_ENTRIES
    }

    /**
     * Returns cached search results for [query] and [allowHentai] mode if present and not expired,
     * or `null` on cache miss or expiration.
     */
    fun getCachedResults(query: String, allowHentai: Boolean = true): ImmutableList<Media.Medium>? {
        val entry = getCachedEntry(query, allowHentai) ?: return null
        val isExpired = clockMs() - entry.cachedAtMs >= SEARCH_CACHE_TTL_MS
        return if (isExpired) null else entry.results
    }

    /** Stores [results] in the in-memory TTL-backed LRU cache for [query] and [allowHentai] mode. */
    fun putCachedResults(query: String, results: ImmutableList<Media.Medium>, allowHentai: Boolean = true) {
        val key = cacheKey(query, allowHentai) ?: return
        val entry = CachedSearchEntry(results = results, cachedAtMs = clockMs())
        synchronized(searchCache) {
            searchCache[key] = entry
        }
    }

    /** Returns cached [SearchFallbackMeta] for a synthetic or matched media ID if available. */
    fun getFallbackMeta(mediaId: Int): SearchFallbackMeta? = synchronized(fallbackLookup) {
        fallbackLookup[mediaId]
    }

    /**
     * Runs AniList, streaming providers, and Jikan in parallel and emits [SearchProgress]
     * incrementally as each source completes while keeping `isSearching = true` until all
     * sources finish or time out.
     */
    @Suppress("LongMethod")
    fun searchAnimeProgressive(
        query: String,
        allowHentai: Boolean,
        forceRefresh: Boolean = false,
        cacheResult: Boolean = true,
        fetchAnilist: suspend () -> Page<Media.Medium>?,
    ): Flow<SearchProgress> = channelFlow {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) {
            send(SearchProgress(results = persistentListOf(), isSearching = false))
            return@channelFlow
        }

        val cachedEntry = if (cacheResult) getCachedEntry(trimmed, allowHentai) else null
        val isCacheFresh = cachedEntry != null && (clockMs() - cachedEntry.cachedAtMs) < SEARCH_CACHE_TTL_MS
        if (!forceRefresh && isCacheFresh && cachedEntry != null) {
            AppLog.i(
                LogChannel.SEARCH,
                "ProviderSearch",
                "Cache hit query='$trimmed' results=${cachedEntry.results.size} (0ms)",
            )
            send(SearchProgress(results = cachedEntry.results, isSearching = false))
            return@channelFlow
        }

        val searchStartMs = clockMs()
        AppLog.i(
            LogChannel.SEARCH,
            "ProviderSearch",
            "Anime search started: query='$trimmed' allowHentai=$allowHentai forceRefresh=$forceRefresh",
        )
        val initialResults = cachedEntry?.results ?: persistentListOf()
        send(SearchProgress(results = initialResults, isSearching = true))

        val stateLock = Mutex()
        var anilistPage: Page<Media.Medium>? = null
        var anilistFailed = false
        var anilistMs = -1L
        val providerItems = ArrayList<ProviderAnime>()
        val seenProviderIds = HashSet<String>()
        var providerMs = -1L
        var jikanItems: List<JikanAnimeInfo> = emptyList()
        var jikanMs = -1L
        var firstResultMs = -1L
        var pendingSources = TOTAL_PARALLEL_SOURCES
        var lastEmittedIds: List<Int>? = initialResults.map { it.id }.takeIf { it.isNotEmpty() }

        suspend fun publishUpdate(
            newAnilistPage: Page<Media.Medium>? = null,
            hasAnilist: Boolean = false,
            anilistError: Boolean = false,
            anilistDurationMs: Long = -1L,
            appendProviders: List<ProviderAnime>? = null,
            providerDurationMs: Long = -1L,
            newJikan: List<JikanAnimeInfo>? = null,
            jikanDurationMs: Long = -1L,
            decrementPending: Boolean = true,
        ) {
            stateLock.withLock {
                if (hasAnilist) {
                    anilistPage = newAnilistPage
                    anilistFailed = anilistError
                    if (anilistDurationMs >= 0L) anilistMs = anilistDurationMs
                }
                if (appendProviders != null) {
                    for (item in appendProviders) {
                        if (seenProviderIds.add(item.providerId)) {
                            providerItems.add(item)
                        }
                    }
                }
                if (providerDurationMs >= 0L) providerMs = providerDurationMs
                if (newJikan != null) {
                    jikanItems = newJikan
                }
                if (jikanDurationMs >= 0L) jikanMs = jikanDurationMs
                if (decrementPending) pendingSources -= 1

                val ranked = buildMergedAndRanked(
                    query = trimmed,
                    anilistResults = anilistPage?.list.orEmpty(),
                    providerItems = providerItems,
                    jikanItems = jikanItems,
                    allowHentai = allowHentai,
                )
                if (firstResultMs < 0L && ranked.isNotEmpty()) {
                    firstResultMs = (clockMs() - searchStartMs).coerceAtLeast(0L)
                }
                val stillSearching = pendingSources > 0
                val currentIds = ranked.map { it.id }
                val shouldEmit = currentIds != lastEmittedIds || !stillSearching
                if (!stillSearching && cacheResult && ranked.isNotEmpty()) {
                    putCachedResults(trimmed, ranked, allowHentai = allowHentai)
                }
                if (!stillSearching) {
                    val totalMs = (clockMs() - searchStartMs).coerceAtLeast(0L)
                    AppLog.i(
                        LogChannel.SEARCH,
                        "ProviderSearch",
                        "Anime search done query='$trimmed' total=${totalMs}ms firstResult=${firstResultMs}ms " +
                            "merged=${ranked.size} | anilist=${anilistPage?.list?.size ?: 0}(${anilistMs}ms," +
                            "err=$anilistFailed) providers=${providerItems.size}(${providerMs}ms) " +
                            "jikan=${jikanItems.size}(${jikanMs}ms)",
                    )
                }
                if (shouldEmit) {
                    lastEmittedIds = currentIds
                    send(
                        SearchProgress(
                            results = ranked,
                            isSearching = stillSearching,
                            pageInfo = anilistPage?.info,
                            hasError = !stillSearching && ranked.isEmpty() && anilistFailed,
                        )
                    )
                }
            }
        }

        launch {
            val t0 = clockMs()
            var fetched: Page<Media.Medium>? = null
            var failed = false
            try {
                fetched = withTimeoutOrNull(ANILIST_SEARCH_TIMEOUT_MS) { fetchAnilist() }
                if (fetched == null) {
                    failed = true
                    AppLog.w(
                        LogChannel.SEARCH,
                        "ProviderSearch",
                        "AniList anime search timed out or returned null for '$trimmed' (${clockMs() - t0}ms)",
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (@Suppress("TooGenericExceptionCaught") e: Throwable) {
                AppLog.e(LogChannel.SEARCH, "ProviderSearch", "AniList anime search failed for '$trimmed': ${e.message}", e)
                failed = true
            }
            publishUpdate(
                newAnilistPage = fetched,
                hasAnilist = true,
                anilistError = failed,
                anilistDurationMs = (clockMs() - t0).coerceAtLeast(0L),
            )
        }

        launch {
            val t0 = clockMs()
            try {
                withTimeoutOrNull(FALLBACK_SEARCH_TIMEOUT_MS) {
                    providerStreamFetcher(trimmed, allowHentai).collect { batch ->
                        if (batch.isNotEmpty()) {
                            publishUpdate(appendProviders = batch, decrementPending = false)
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (@Suppress("TooGenericExceptionCaught") e: Throwable) {
                AppLog.w(LogChannel.SEARCH, "ProviderSearch", "Provider stream search error: ${e.message}", e)
            }
            publishUpdate(
                providerDurationMs = (clockMs() - t0).coerceAtLeast(0L),
                decrementPending = true,
            )
        }

        launch {
            val t0 = clockMs()
            val jikan = safeFetch(FALLBACK_SEARCH_TIMEOUT_MS) {
                jikanFetcher(trimmed)
            }
            publishUpdate(
                newJikan = jikan,
                jikanDurationMs = (clockMs() - t0).coerceAtLeast(0L),
            )
        }
    }

    /**
     * Fetches `ani-cli` and Jikan (`sfw=false`) results for [query] in parallel with bounded timeouts,
     * optionally skipping adult-only scrapers when [includeAdult] is `false`.
     */
    suspend fun fetchProviderAndJikan(
        query: String,
        includeAdult: Boolean = true,
    ): Pair<List<ProviderAnime>, List<JikanAnimeInfo>> = coroutineScope {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return@coroutineScope emptyList<ProviderAnime>() to emptyList()
        val providerDeferred = async {
            safeFetch(FALLBACK_SEARCH_TIMEOUT_MS) { providerFetcher(trimmed, includeAdult) }
        }
        val jikanDeferred = async {
            safeFetch(FALLBACK_SEARCH_TIMEOUT_MS) { jikanFetcher(trimmed) }
        }
        providerDeferred.await() to jikanDeferred.await()
    }

    /**
     * Merges pre-fetched [providerItems] and [jikanItems] with [anilistResults],
     * ranks matches by relevance while preserving popularity order, and caches the result for [query].
     */
    @Suppress("LongParameterList")
    fun mergeAndCachePrefetched(
        query: String,
        anilistResults: List<Media.Medium>,
        providerItems: List<ProviderAnime>,
        jikanItems: List<JikanAnimeInfo>,
        cacheResult: Boolean = true,
        allowHentai: Boolean = true,
    ): ImmutableList<Media.Medium> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) {
            return anilistResults.distinctBy { it.id }.toImmutableList()
        }
        val ranked = buildMergedAndRanked(
            query = trimmed,
            anilistResults = anilistResults,
            providerItems = providerItems,
            jikanItems = jikanItems,
            allowHentai = allowHentai,
        )
        if (cacheResult && ranked.isNotEmpty()) {
            putCachedResults(trimmed, ranked, allowHentai = allowHentai)
        }
        return ranked
    }

    /**
     * Fetches `ani-cli` and Jikan (`sfw=false`) results for [query] in parallel with bounded timeouts,
     * merges them with [anilistResults], and sorts matches by relevance and popularity.
     */
    suspend fun mergeProviderResults(
        query: String,
        anilistResults: List<Media.Medium>,
        allowHentai: Boolean = true,
    ): ImmutableList<Media.Medium> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) {
            return anilistResults.distinctBy { it.id }.toImmutableList()
        }
        val (providerItems, jikanItems) = fetchProviderAndJikan(trimmed, includeAdult = allowHentai)
        return mergeAndCachePrefetched(
            query = trimmed,
            anilistResults = anilistResults,
            providerItems = providerItems,
            jikanItems = jikanItems,
            allowHentai = allowHentai,
        )
    }

    /**
     * Ranks [results] by tiered match quality against [query] while preserving
     * canonical AniList entries and original popularity order within each tier.
     */
    fun rankByRelevance(
        query: String,
        results: List<Media.Medium>,
    ): ImmutableList<Media.Medium> {
        val deduplicated = results.distinctBy { it.id }
        val normalizedQuery = normalizeTitle(query)
        if (normalizedQuery.isEmpty() || deduplicated.size <= 1) {
            return deduplicated.toImmutableList()
        }
        val wordRegex = Regex("""\b${Regex.escape(normalizedQuery)}\b""")
        return deduplicated.withIndex()
            .sortedWith(
                compareByDescending<IndexedValue<Media.Medium>> { (_, item) ->
                    computeMediaRelevanceTier(item, normalizedQuery, wordRegex)
                }
                    .thenByDescending { (_, item) -> item.id > 0 }
                    .thenBy { it.index },
            )
            .map { it.value }
            .toImmutableList()
    }

    private fun getCachedEntry(query: String, allowHentai: Boolean): CachedSearchEntry? {
        val key = cacheKey(query, allowHentai) ?: return null
        return synchronized(searchCache) { searchCache[key] }
    }

    private fun buildMergedAndRanked(
        query: String,
        anilistResults: List<Media.Medium>,
        providerItems: List<ProviderAnime>,
        jikanItems: List<JikanAnimeInfo>,
        allowHentai: Boolean,
    ): ImmutableList<Media.Medium> {
        val uniqueAnilist = anilistResults.distinctBy { it.id }
        val seenIds = uniqueAnilist.mapTo(HashSet(uniqueAnilist.size)) { it.id }
        val seenNormalizedTitles = HashSet<String>()
        uniqueAnilist.forEach { item ->
            val primaryNorm = item.title?.let(::normalizeForDedup)
            if (!primaryNorm.isNullOrEmpty()) {
                seenNormalizedTitles.add(primaryNorm)
            }
            item.searchTitles.forEach { alt ->
                val norm = normalizeForDedup(alt)
                if (norm.isNotEmpty()) seenNormalizedTitles.add(norm)
            }
        }
        val state = MergeState(
            seenIds = seenIds,
            seenNormalizedTitles = seenNormalizedTitles,
            seenMalIds = HashSet(),
            merged = ArrayList<Media.Medium>(uniqueAnilist.size + providerItems.size + jikanItems.size).apply {
                addAll(uniqueAnilist)
            },
        )
        val queryTokens = normalizeTitle(query)
            .split(" ")
            .filter { it.isNotEmpty() }

        appendProviderItems(state, providerItems, jikanItems, queryTokens, allowHentai)
        appendJikanItems(state, jikanItems, queryTokens, allowHentai)
        return rankByRelevance(query, state.merged)
    }

    private fun appendProviderItems(
        state: MergeState,
        providerItems: List<ProviderAnime>,
        jikanItems: List<JikanAnimeInfo>,
        queryTokens: List<String>,
        allowHentai: Boolean,
    ) {
        val jikanByMalId = jikanItems.associateBy { it.malId }
        for (provider in providerItems) {
            if (!allowHentai && provider.isAdultOnlyProvider()) continue
            val anilistId = provider.anilistId?.takeIf { it > 0 }
            if (anilistId != null && anilistId in state.seenIds) continue

            val dedupTitles = collectProviderDedupTitles(provider)
            if (dedupTitles.any { it in state.seenNormalizedTitles }) continue
            val matchTitles = collectProviderNormalizedTitles(provider)
            if (queryTokens.isNotEmpty() && !matchesQueryTokens(matchTitles, queryTokens)) continue

            val jikanMatch = provider.malId?.let { jikanByMalId[it] }
                ?: findBestJikanMatch(provider, jikanItems)
            if (!allowHentai && jikanMatch?.isHentai() == true) continue
            val malId = provider.malId ?: jikanMatch?.malId
            if (malId != null && malId in state.seenMalIds) continue
            if (malId != null) state.seenMalIds.add(malId)

            val resolvedId = anilistId ?: nextSyntheticId(provider.providerId.hashCode(), state.seenIds)
            state.seenIds.add(resolvedId)
            dedupTitles.forEach { state.seenNormalizedTitles.add(it) }

            val displayTitle = provider.englishTitle ?: provider.title
            val resolvedCover = jikanMatch?.coverImageUrl ?: provider.coverImage
            putFallbackMeta(
                mediaId = resolvedId,
                meta = SearchFallbackMeta(
                    providerId = provider.providerId,
                    malId = malId,
                    fallbackTitle = displayTitle,
                    fallbackCoverImage = resolvedCover,
                ),
            )
            state.merged.add(
                createProviderMedium(
                    resolvedId = resolvedId,
                    displayTitle = displayTitle,
                    coverImage = resolvedCover,
                    provider = provider,
                    jikanMatch = jikanMatch,
                )
            )
        }
    }

    private fun appendJikanItems(
        state: MergeState,
        jikanItems: List<JikanAnimeInfo>,
        queryTokens: List<String>,
        allowHentai: Boolean,
    ) {
        for (jikan in jikanItems) {
            if (!allowHentai && jikan.isHentai()) continue
            if (jikan.malId in state.seenMalIds) continue

            val dedupTitles = collectJikanDedupTitles(jikan)
            if (dedupTitles.any { it in state.seenNormalizedTitles }) continue
            val matchTitles = collectJikanNormalizedTitles(jikan)
            if (queryTokens.isNotEmpty() && !matchesQueryTokens(matchTitles, queryTokens)) continue

            val resolvedId = nextSyntheticId(jikan.malId, state.seenIds)
            state.seenIds.add(resolvedId)
            state.seenMalIds.add(jikan.malId)
            dedupTitles.forEach { state.seenNormalizedTitles.add(it) }

            val displayTitle = jikan.titleEnglish ?: jikan.title
            putFallbackMeta(
                mediaId = resolvedId,
                meta = SearchFallbackMeta(
                    providerId = null,
                    malId = jikan.malId,
                    fallbackTitle = displayTitle,
                    fallbackCoverImage = jikan.coverImageUrl,
                ),
            )
            state.merged.add(createJikanMedium(resolvedId, displayTitle, jikan))
        }
    }

    private fun createProviderMedium(
        resolvedId: Int,
        displayTitle: String,
        coverImage: String?,
        provider: ProviderAnime,
        jikanMatch: JikanAnimeInfo?,
    ): Media.Medium {
        val genrePreview = jikanMatch?.genres
            ?.take(JIKAN_GENRE_PREVIEW_LIMIT)
            ?.takeIf { it.isNotEmpty() }
            ?.toImmutableList()
            ?: persistentListOf("ani-cli")
        val searchTitles = listOfNotNull(
            provider.englishTitle,
            provider.romajiTitle,
            provider.title,
            jikanMatch?.titleEnglish,
            jikanMatch?.title,
            jikanMatch?.titleJapanese,
        )
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .toImmutableList()

        return Media.Medium(
            id = resolvedId,
            coverImage = coverImage,
            title = displayTitle,
            season = null,
            seasonYear = jikanMatch?.year ?: provider.seasonYear,
            studios = genrePreview,
            format = (jikanMatch?.type ?: provider.format)
                ?.let { Media.Format.safeValueOf(it.uppercase()) },
            episodes = jikanMatch?.episodes ?: provider.episodeCount,
            searchTitles = searchTitles,
        )
    }

    private fun createJikanMedium(
        resolvedId: Int,
        displayTitle: String,
        jikan: JikanAnimeInfo,
    ): Media.Medium {
        val searchTitles = listOfNotNull(
            jikan.titleEnglish,
            jikan.title,
            jikan.titleJapanese,
        )
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .toImmutableList()

        return Media.Medium(
            id = resolvedId,
            coverImage = jikan.coverImageUrl,
            title = displayTitle,
            season = null,
            seasonYear = jikan.year,
            studios = jikan.genres.take(JIKAN_GENRE_PREVIEW_LIMIT).toImmutableList(),
            format = jikan.type?.let { Media.Format.safeValueOf(it.uppercase()) },
            episodes = jikan.episodes,
            searchTitles = searchTitles,
        )
    }

    private fun putFallbackMeta(mediaId: Int, meta: SearchFallbackMeta) {
        synchronized(fallbackLookup) {
            fallbackLookup[mediaId] = meta
        }
    }

    private fun computeMediaRelevanceTier(
        item: Media.Medium,
        normalizedQuery: String,
        wordRegex: Regex,
    ): Int {
        var bestTier = TIER_OTHER
        item.title?.let { title ->
            bestTier = maxOf(bestTier, computeTitleMatchTier(title, normalizedQuery, wordRegex))
        }
        for (altTitle in item.searchTitles) {
            bestTier = maxOf(bestTier, computeTitleMatchTier(altTitle, normalizedQuery, wordRegex))
            if (bestTier == TIER_EXACT_MATCH) break
        }
        return bestTier
    }

    private fun computeTitleMatchTier(
        rawTitle: String,
        normalizedQuery: String,
        wordRegex: Regex,
    ): Int {
        val title = normalizeTitle(rawTitle)
        if (title.isEmpty()) return TIER_OTHER
        val strippedVariant = normalizeForDedup(rawTitle)
        return when {
            title == normalizedQuery -> TIER_EXACT_MATCH
            strippedVariant == normalizedQuery -> TIER_VARIANT_EXACT
            title.startsWith("$normalizedQuery ") ||
                strippedVariant.startsWith("$normalizedQuery ") -> TIER_PREFIX_WORD
            wordRegex.containsMatchIn(title) -> TIER_WORD_MATCH
            title.startsWith(normalizedQuery) -> TIER_PREFIX_CHAR
            title.contains(normalizedQuery) -> TIER_SUBSTRING_MATCH
            else -> TIER_OTHER
        }
    }

    private suspend inline fun <T> safeFetch(
        timeoutMs: Long,
        crossinline block: suspend () -> List<T>,
    ): List<T> = withTimeoutOrNull(timeoutMs) {
        try {
            block()
        } catch (ce: CancellationException) {
            throw ce
        } catch (@Suppress("TooGenericExceptionCaught") e: Throwable) {
            AppLog.w("ProviderSearch", "Provider/fallback search error: ${e.message}", e)
            emptyList()
        }
    }.orEmpty()

    private fun cacheKey(query: String, allowHentai: Boolean): String? {
        val normalized = normalizeKey(query)
        return if (normalized.isEmpty()) null else "$normalized|hentai=$allowHentai"
    }

    private fun JikanAnimeInfo.isHentai(): Boolean =
        genres.any { it.equals("Hentai", ignoreCase = true) } ||
            rating?.contains("Hentai", ignoreCase = true) == true

    private fun ProviderAnime.isAdultOnlyProvider(): Boolean =
        providerId.startsWith(HentaiStreamParser.PROVIDER_PREFIX) ||
            providerId.startsWith(HentaimamaParser.PROVIDER_PREFIX) ||
            providerId.startsWith(Hanime1Parser.PROVIDER_PREFIX)

    private fun normalizeKey(query: String): String = query.trim().lowercase()

    private fun normalizeTitle(raw: String): String =
        raw.lowercase()
            .replace(PUNCTUATION_REGEX, " ")
            .replace(WHITESPACE_REGEX, " ")
            .trim()

    private fun normalizeForDedup(raw: String): String =
        normalizeTitle(raw.replace(VARIANT_TAG_REGEX, " "))

    private fun collectProviderDedupTitles(provider: ProviderAnime): List<String> =
        listOfNotNull(provider.englishTitle, provider.romajiTitle, provider.title)
            .map(::normalizeForDedup)
            .filter { it.isNotEmpty() }
            .distinct()

    private fun collectProviderNormalizedTitles(provider: ProviderAnime): List<String> =
        listOfNotNull(provider.englishTitle, provider.romajiTitle, provider.title)
            .map(::normalizeTitle)
            .filter { it.isNotEmpty() }
            .distinct()

    private fun collectJikanDedupTitles(jikan: JikanAnimeInfo): List<String> =
        listOfNotNull(jikan.titleEnglish, jikan.title, jikan.titleJapanese)
            .map(::normalizeForDedup)
            .filter { it.isNotEmpty() }
            .distinct()

    private fun collectJikanNormalizedTitles(jikan: JikanAnimeInfo): List<String> =
        listOfNotNull(jikan.titleEnglish, jikan.title, jikan.titleJapanese)
            .map(::normalizeTitle)
            .filter { it.isNotEmpty() }
            .distinct()

    private fun matchesQueryTokens(candidateTitles: List<String>, queryTokens: List<String>): Boolean {
        return candidateTitles.any { title ->
            queryTokens.all { token -> title.contains(token) }
        }
    }

    private fun nextSyntheticId(seed: Int, seenIds: Set<Int>): Int {
        var candidate = -(seed.toLong().absoluteValue.coerceIn(1L, Int.MAX_VALUE.toLong()).toInt())
        while (candidate in seenIds) {
            candidate = if (candidate == Int.MIN_VALUE) -1 else candidate - 1
        }
        return candidate
    }

    private fun findBestJikanMatch(
        provider: ProviderAnime,
        jikanItems: List<JikanAnimeInfo>,
    ): JikanAnimeInfo? {
        val titles = collectProviderDedupTitles(provider)
        return jikanItems.firstOrNull { jikan ->
            val jikanTitles = collectJikanDedupTitles(jikan)
            titles.any { title -> jikanTitles.any { jt -> jt == title } }
        }
    }
}
