package com.imashnake.animite.explore.searchbar

import com.anigooli.streaming.JikanAnimeInfo
import com.anigooli.streaming.ProviderAnime
import com.imashnake.animite.api.anilist.sanitize.media.Info
import com.imashnake.animite.api.anilist.sanitize.media.Media
import com.imashnake.animite.api.anilist.sanitize.media.Page
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@Suppress("MagicNumber", "StringLiteralDuplication")
class ProviderSearchHelperTest {

    @Test
    fun `search for One ranks One Punch Man and ONE PIECE first ahead of short obscure titles`() {
        val helper = createHelper()
        val anilistPopularityOrder = listOf(
            medium(id = 21087, title = "One-Punch Man", searchTitles = listOf("One-Punch Man", "One Punch Man")),
            medium(id = 21, title = "ONE PIECE", searchTitles = listOf("ONE PIECE")),
            medium(id = 21092, title = "Chivalry of a Failed Knight", searchTitles = listOf("Rakudai Kishi no Cavalry")),
            medium(id = 20527, title = "One Week Friends", searchTitles = listOf("One Week Friends", "Isshuukan Friends.")),
            medium(id = 5040, title = "One Outs", searchTitles = listOf("One Outs")),
            medium(id = 187317, title = "AS ONE", searchTitles = listOf("AS ONE")),
            medium(id = 125513, title = "One Arm", searchTitles = listOf("One Arm", "Kataude")),
            medium(id = 102065, title = "001", searchTitles = listOf("001")),
        )

        val ranked = helper.rankByRelevance("One", anilistPopularityOrder)

        assertEquals(
            listOf(21087, 21, 20527, 5040, 125513, 187317, 21092, 102065),
            ranked.map { it.id },
        )
    }

    @Test
    fun `punctuation normalization matches One Punch Man and Re Zero accurately`() {
        val helper = createHelper()
        val items = listOf(
            medium(id = 1, title = "Re:ZERO -Starting Life in Another World-"),
            medium(id = 2, title = "One-Punch Man 2nd Season"),
            medium(id = 3, title = "One-Punch Man"),
        )

        val opmRanked = helper.rankByRelevance("One Punch Man", items)
        assertEquals(3, opmRanked.first().id)

        val reZeroRanked = helper.rankByRelevance("Re Zero", items)
        assertEquals(1, reZeroRanked.first().id)
    }

    @Test
    fun `searchTitles enables Romaji and English alias matching without duplicates`() {
        val helper = createHelper()
        val anilist = listOf(
            medium(
                id = 16498,
                title = "Attack on Titan",
                searchTitles = listOf("Attack on Titan", "Shingeki no Kyojin", "進撃の巨人"),
            ),
            medium(
                id = 100,
                title = "Attack on Titan: Junior High",
                searchTitles = listOf("Attack on Titan: Junior High", "Shingeki! Kyojin Chuugakkou"),
            ),
        )
        val providers = listOf(
            ProviderAnime(
                providerId = "hianime:attack-on-titan-112",
                anilistId = null,
                title = "Shingeki no Kyojin",
                englishTitle = "Attack on Titan",
                romajiTitle = "Shingeki no Kyojin",
            ),
        )
        val jikan = listOf(
            JikanAnimeInfo(
                malId = 16498,
                title = "Shingeki no Kyojin",
                titleEnglish = "Attack on Titan",
                genres = listOf("Action"),
            ),
        )

        val merged = helper.mergeAndCachePrefetched(
            query = "Shingeki no Kyojin",
            anilistResults = anilist,
            providerItems = providers,
            jikanItems = jikan,
            allowHentai = false,
        )

        assertEquals(listOf(16498, 100), merged.map { it.id })
        assertEquals(merged.size, merged.distinctBy { it.id }.size)
    }

    @Test
    fun `progressive search emits AniList fast while keeping isSearching true until slower sources finish`() = runTest {
        val helper = createHelper(
            providerFetcher = { _, _ ->
                delay(250L)
                listOf(
                    ProviderAnime(
                        providerId = "miruro-only-1",
                        anilistId = null,
                        title = "One Piece Fan Letter",
                    )
                )
            },
            jikanFetcher = { _ ->
                delay(350L)
                listOf(
                    JikanAnimeInfo(
                        malId = 99999,
                        title = "One Piece Film: Red",
                        titleEnglish = "One Piece Film: Red",
                        genres = listOf("Action"),
                    )
                )
            },
        )

        val emissions = helper.searchAnimeProgressive(
            query = "One",
            allowHentai = false,
            fetchAnilist = {
                delay(20L)
                Page(
                    list = listOf(
                        medium(id = 21087, title = "One-Punch Man"),
                        medium(id = 21, title = "ONE PIECE"),
                    ).toImmutableList(),
                    info = Info(currentPage = 1, lastPage = 5, hasNextPage = true, perPage = 25),
                )
            },
        ).toList()

        // First emission: immediate loading indicator
        assertTrue(emissions.first().isSearching)
        assertTrue(emissions.first().results.isEmpty())

        // Intermediate emission: AniList results shown immediately while slow providers/Jikan still run
        val firstWithResults = emissions.first { it.results.isNotEmpty() }
        assertTrue(firstWithResults.isSearching)
        assertEquals(listOf(21087, 21), firstWithResults.results.map { it.id })
        assertEquals(5, firstWithResults.pageInfo?.lastPage)

        // Final emission: all sources done, isSearching flips to false, zero duplicates
        val last = emissions.last()
        assertFalse(last.isSearching)
        assertEquals(4, last.results.size)
        assertEquals(last.results.size, last.results.distinctBy { it.id }.size)
    }

    @Test
    fun `allowHentai ON returns adult and SFW results cleanly with zero duplicates across all sources`() = runTest {
        var capturedIncludeAdult: Boolean? = null
        val helper = createHelper(
            providerFetcher = { _, includeAdult ->
                capturedIncludeAdult = includeAdult
                listOf(
                    // Same show on miruro with AniList ID
                    ProviderAnime(
                        providerId = "113417",
                        anilistId = 113417,
                        malId = 40746,
                        title = "Overflow",
                    ),
                    // Same show on hianime with variant tags
                    ProviderAnime(
                        providerId = "hianime:overflow-1434",
                        title = "Overflow (TV ver.)",
                    ),
                    ProviderAnime(
                        providerId = "hianime:overflow-uncensored-9744",
                        title = "Overflow (Uncensored)",
                    ),
                    // Same show on adult scrapers
                    ProviderAnime(
                        providerId = "hentaistream:overflow",
                        title = "Overflow",
                    ),
                    ProviderAnime(
                        providerId = "hentaimama:overflow",
                        title = "Overflow",
                    ),
                    // Provider-only hentai not returned by AniList
                    ProviderAnime(
                        providerId = "hanime1:8881",
                        title = "Overflow Special Night",
                    ),
                )
            },
            jikanFetcher = { _ ->
                listOf(
                    JikanAnimeInfo(
                        malId = 40746,
                        title = "Overflow",
                        titleEnglish = "Overflow",
                        genres = listOf("Hentai"),
                        rating = "Rx - Hentai",
                    ),
                    JikanAnimeInfo(
                        malId = 8882,
                        title = "Overflow OVA",
                        genres = listOf("Hentai"),
                        rating = "Rx - Hentai",
                    ),
                )
            },
        )

        val emissions = helper.searchAnimeProgressive(
            query = "Overflow",
            allowHentai = true,
            fetchAnilist = {
                Page(
                    list = listOf(
                        medium(id = 113417, title = "Overflow"),
                    ).toImmutableList(),
                    info = null,
                )
            },
        ).toList()

        assertEquals(true, capturedIncludeAdult)
        val final = emissions.last()
        assertFalse(final.isSearching)
        // Expected exactly 3 distinct items: AniList Overflow, hanime1 Overflow Special Night, Jikan Overflow OVA
        assertEquals(3, final.results.size)
        assertEquals(listOf("Overflow", "Overflow Special Night", "Overflow OVA"), final.results.map { it.title })
        assertEquals(final.results.size, final.results.distinctBy { it.id }.size)
        assertEquals(final.results.size, final.results.distinctBy { it.title?.lowercase() }.size)
    }

    @Test
    fun `allowHentai OFF excludes all hentai entries from providers and Jikan with zero duplicates`() = runTest {
        var capturedIncludeAdult: Boolean? = null
        val helper = createHelper(
            providerFetcher = { _, includeAdult ->
                capturedIncludeAdult = includeAdult
                listOf(
                    ProviderAnime(
                        providerId = "hianime:overflow-uncensored-9744",
                        title = "Overflow (Uncensored)",
                    ),
                    ProviderAnime(
                        providerId = "hentaistream:overflow",
                        title = "Overflow",
                    ),
                    ProviderAnime(
                        providerId = "hianime:overflow-sfw-ov",
                        anilistId = 9001,
                        title = "Overlord",
                    ),
                )
            },
            jikanFetcher = { _ ->
                listOf(
                    JikanAnimeInfo(
                        malId = 40746,
                        title = "Overflow",
                        genres = listOf("Hentai"),
                        rating = "Rx - Hentai",
                    ),
                    JikanAnimeInfo(
                        malId = 29803,
                        title = "Overlord",
                        genres = listOf("Action", "Fantasy"),
                        rating = "R - 17+",
                    ),
                )
            },
        )

        val emissions = helper.searchAnimeProgressive(
            query = "Over",
            allowHentai = false,
            fetchAnilist = {
                Page(
                    list = listOf(medium(id = 9001, title = "Overlord")).toImmutableList(),
                    info = null,
                )
            },
        ).toList()

        assertEquals(false, capturedIncludeAdult)
        val final = emissions.last()
        assertFalse(final.isSearching)
        assertEquals(listOf(9001), final.results.map { it.id })
        assertEquals(listOf("Overlord"), final.results.map { it.title })
        assertNull(helper.getCachedResults("Over", allowHentai = true))
        assertEquals(listOf(9001), helper.getCachedResults("Over", allowHentai = false)?.map { it.id })
    }

    @Test
    fun `allowHentai cache isolation prevents SFW and Hentai modes from contaminating each other`() {
        val helper = createHelper()
        val sfwItem = medium(id = 1, title = "Overflowing Courage")
        val hentaiItem = medium(id = 113417, title = "Overflow")

        helper.mergeAndCachePrefetched(
            query = "Overflow",
            anilistResults = listOf(sfwItem),
            providerItems = emptyList(),
            jikanItems = listOf(
                JikanAnimeInfo(
                    malId = 40746,
                    title = "Overflow",
                    genres = listOf("Hentai"),
                    rating = "Rx - Hentai",
                )
            ),
            allowHentai = false,
        )

        val sfwCached = helper.getCachedResults("Overflow", allowHentai = false)
        assertEquals(listOf(1), sfwCached?.map { it.id })
        assertNull(helper.getCachedResults("Overflow", allowHentai = true))

        helper.mergeAndCachePrefetched(
            query = "Overflow",
            anilistResults = listOf(sfwItem, hentaiItem),
            providerItems = emptyList(),
            jikanItems = emptyList(),
            allowHentai = true,
        )

        assertEquals(listOf(1), helper.getCachedResults("Overflow", allowHentai = false)?.map { it.id })
        assertEquals(listOf(113417, 1), helper.getCachedResults("Overflow", allowHentai = true)?.map { it.id })
    }

    @Test
    fun `synthetic IDs never overflow on Int MIN_VALUE and never duplicate`() {
        val helper = createHelper()
        val providers = listOf(
            ProviderAnime(providerId = "a", title = "Test Alpha"),
            ProviderAnime(providerId = "b", title = "Test Beta"),
        )
        val jikan = listOf(
            JikanAnimeInfo(malId = Int.MIN_VALUE, title = "Test Gamma"),
            JikanAnimeInfo(malId = Int.MAX_VALUE, title = "Test Delta"),
        )

        val merged = helper.mergeAndCachePrefetched(
            query = "Test",
            anilistResults = emptyList(),
            providerItems = providers,
            jikanItems = jikan,
            allowHentai = false,
        )

        assertEquals(4, merged.size)
        assertEquals(4, merged.distinctBy { it.id }.size)
        assertTrue(merged.all { it.id < 0 })
    }

    @Test
    fun `provider-only hentai entry preserves cover image in fallback metadata when Jikan has no match`() {
        val helper = createHelper()
        val coverUrl = "https://hentai.stream/media/thumb/9999/1.jpg"
        val merged = helper.mergeAndCachePrefetched(
            query = "Anal Vampire",
            anilistResults = emptyList(),
            providerItems = listOf(
                ProviderAnime(
                    providerId = "hentaistream:anal-vampire",
                    title = "Anal Vampire",
                    coverImage = coverUrl,
                ),
            ),
            jikanItems = emptyList(),
            allowHentai = true,
        )

        assertEquals(1, merged.size)
        val item = merged.single()
        assertEquals(coverUrl, item.coverImage)
        val meta = helper.getFallbackMeta(item.id)
        assertEquals("hentaistream:anal-vampire", meta?.providerId)
        assertEquals("Anal Vampire", meta?.fallbackTitle)
        assertEquals(coverUrl, meta?.fallbackCoverImage)
    }

    @Test
    fun `streaming provider batches emit fast providers without waiting for slower providers`() = runTest {
        val helper = ProviderSearchHelper(
            providerFetcher = { _, _ -> emptyList() },
            jikanFetcher = { _ ->
                delay(400L)
                emptyList()
            },
            providerStreamFetcher = { _, _ ->
                flow {
                    delay(50L)
                    emit(
                        listOf(
                            ProviderAnime(
                                providerId = "hianime:naruto-fast",
                                anilistId = null,
                                title = "Naruto Fast",
                            )
                        )
                    )
                    delay(300L)
                    emit(
                        listOf(
                            ProviderAnime(
                                providerId = "miruro:naruto-slow",
                                anilistId = null,
                                title = "Naruto Slow",
                            )
                        )
                    )
                }
            },
        )

        val emissions = helper.searchAnimeProgressive(
            query = "Naruto",
            allowHentai = false,
            fetchAnilist = {
                delay(20L)
                Page(
                    list = listOf(medium(id = 20, title = "Naruto")).toImmutableList(),
                    info = null,
                )
            },
        ).toList()

        // 0: initial loading, 1: AniList (20ms), 2: fast provider (50ms), 3: slow provider (350ms), 4: done (400ms)
        assertTrue(emissions.size >= 4)
        assertEquals(listOf("Naruto"), emissions[1].results.map { it.title })
        assertTrue(emissions[1].isSearching)
        assertEquals(listOf("Naruto", "Naruto Fast"), emissions[2].results.map { it.title })
        assertTrue(emissions[2].isSearching)
        val final = emissions.last()
        assertFalse(final.isSearching)
        assertEquals(listOf("Naruto", "Naruto Fast", "Naruto Slow"), final.results.map { it.title })
    }

    private fun createHelper(
        providerFetcher: suspend (String, Boolean) -> List<ProviderAnime> = { _, _ -> emptyList() },
        jikanFetcher: suspend (String) -> List<JikanAnimeInfo> = { _ -> emptyList() },
        providerStreamFetcher: (String, Boolean) -> Flow<List<ProviderAnime>> = { query, includeAdult ->
            flow {
                val items = providerFetcher(query, includeAdult)
                if (items.isNotEmpty()) emit(items)
            }
        },
    ) = ProviderSearchHelper(
        providerFetcher = providerFetcher,
        jikanFetcher = jikanFetcher,
        providerStreamFetcher = providerStreamFetcher,
    )

    private fun medium(
        id: Int,
        title: String,
        searchTitles: List<String> = listOf(title),
    ) = Media.Medium(
        id = id,
        coverImage = null,
        title = title,
        season = null,
        seasonYear = 2020,
        studios = persistentListOf(),
        format = Media.Format.TV,
        episodes = 12,
        searchTitles = searchTitles.toImmutableList(),
    )
}
