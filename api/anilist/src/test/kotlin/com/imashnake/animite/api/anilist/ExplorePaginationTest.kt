package com.imashnake.animite.api.anilist

import com.imashnake.animite.api.anilist.sanitize.explore.FilterStrategy
import com.imashnake.animite.api.anilist.sanitize.media.Media
import com.imashnake.animite.api.anilist.type.MediaFormat
import com.imashnake.animite.api.anilist.type.MediaSeason
import com.imashnake.animite.api.anilist.type.MediaSort
import com.imashnake.animite.api.anilist.type.MediaStatus
import com.imashnake.animite.api.anilist.type.MediaType
import kotlinx.collections.immutable.persistentListOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@Suppress("MagicNumber")
class ExplorePaginationTest {

    @Test
    fun `LATEST_EPISODES sort pollutes safely without throwing`() {
        assertEquals(MediaSort.UPDATED_AT_DESC, Media.Sort.pollute(Media.Sort.LATEST_EPISODES, isDescending = true))
        assertEquals(MediaSort.UPDATED_AT, Media.Sort.pollute(Media.Sort.LATEST_EPISODES, isDescending = false))
        assertEquals(Media.Sort.LATEST_EPISODES, Media.Sort.safeValueOf("LATEST_EPISODES"))
    }

    @Test
    fun `filterAndPaginateLatestEpisodes excludes finished anime by default`() {
        val entries = listOf(
            entry(id = 1, status = MediaStatus.RELEASING, airingAt = 1000),
            entry(id = 2, status = MediaStatus.FINISHED, airingAt = 950),
            entry(id = 3, status = MediaStatus.RELEASING, airingAt = 900),
            entry(id = 4, status = MediaStatus.CANCELLED, airingAt = 850),
        )

        val page = ExplorePaginationHelper.filterAndPaginateLatestEpisodes(
            entries = entries,
            filterStrategy = baseStrategy(page = 1, perPage = 25),
        )

        assertEquals(listOf(1, 3), page.list.map { it.id })
        assertEquals(1, page.info?.currentPage)
        assertEquals(1, page.info?.lastPage)
        assertEquals(false, page.info?.hasNextPage)
    }

    @Test
    fun `filterAndPaginateLatestEpisodes respects explicit status overrides`() {
        val entries = listOf(
            entry(id = 1, status = MediaStatus.RELEASING, airingAt = 1000),
            entry(id = 2, status = MediaStatus.FINISHED, airingAt = 950),
            entry(id = 3, status = MediaStatus.RELEASING, airingAt = 900),
        )

        val finishedOnly = ExplorePaginationHelper.filterAndPaginateLatestEpisodes(
            entries = entries,
            filterStrategy = baseStrategy(
                page = 1,
                perPage = 25,
                includedStatuses = listOf(MediaStatus.FINISHED),
            ),
        )
        assertEquals(listOf(2), finishedOnly.list.map { it.id })

        val excludingReleasing = ExplorePaginationHelper.filterAndPaginateLatestEpisodes(
            entries = entries,
            filterStrategy = baseStrategy(
                page = 1,
                perPage = 25,
                excludedStatuses = listOf(MediaStatus.RELEASING),
            ),
        )
        assertEquals(listOf(2), excludingReleasing.list.map { it.id })
    }

    @Test
    fun `filterAndPaginateLatestEpisodes filters nsfw adult hentai genres season year format`() {
        val entries = listOf(
            entry(
                id = 1,
                genres = setOf("Action", "Fantasy"),
                season = Media.Season.FALL,
                seasonYear = 2026,
                format = Media.Format.TV,
            ),
            entry(
                id = 2,
                isAdult = true,
                genres = setOf("Action", "Hentai"),
                season = Media.Season.FALL,
                seasonYear = 2026,
                format = Media.Format.OVA,
            ),
            entry(
                id = 3,
                isAdult = false,
                genres = setOf("Hentai"),
                season = Media.Season.FALL,
                seasonYear = 2026,
                format = Media.Format.OVA,
            ),
            entry(
                id = 4,
                genres = setOf("Comedy", "Slice of Life"),
                season = Media.Season.SUMMER,
                seasonYear = 2026,
                format = Media.Format.ONA,
            ),
        )

        val sfwPage = ExplorePaginationHelper.filterAndPaginateLatestEpisodes(
            entries = entries,
            filterStrategy = baseStrategy(page = 1, perPage = 25, isNsfwEnabled = false),
        )
        assertEquals(listOf(1, 4), sfwPage.list.map { it.id })

        val adultOnlyPage = ExplorePaginationHelper.filterAndPaginateLatestEpisodes(
            entries = entries,
            filterStrategy = baseStrategy(page = 1, perPage = 25, isNsfwEnabled = true, isAdult = true),
        )
        assertEquals(listOf(2, 3), adultOnlyPage.list.map { it.id })

        val filteredPage = ExplorePaginationHelper.filterAndPaginateLatestEpisodes(
            entries = entries,
            filterStrategy = baseStrategy(
                page = 1,
                perPage = 25,
                includedGenres = listOf("Action"),
                excludedGenres = listOf("Hentai"),
                season = MediaSeason.FALL,
                year = 2026,
                includedFormats = listOf(MediaFormat.TV),
                isNsfwEnabled = true,
            ),
        )
        assertEquals(listOf(1), filteredPage.list.map { it.id })
    }

    @Test
    fun `filterAndPaginateLatestEpisodes paginates 25 50 75 100 without duplicates`() {
        val entries = (1..115).map { idx ->
            entry(id = idx, airingAt = 10_000 - idx)
        }

        for (perPage in listOf(25, 50, 75, 100)) {
            val expectedLastPage = (entries.size + perPage - 1) / perPage
            val seenIds = mutableSetOf<Int>()

            for (pageNum in 1..expectedLastPage) {
                val page = ExplorePaginationHelper.filterAndPaginateLatestEpisodes(
                    entries = entries,
                    filterStrategy = baseStrategy(page = pageNum, perPage = perPage),
                )
                assertEquals(pageNum, page.info?.currentPage)
                assertEquals(expectedLastPage, page.info?.lastPage)
                assertEquals(pageNum < expectedLastPage, page.info?.hasNextPage)
                assertEquals(perPage, page.info?.perPage)
                assertTrue(page.list.all { seenIds.add(it.id) })
            }

            assertEquals(entries.size, seenIds.size)
        }
    }

    @Test
    fun `filterAndPaginateLatestEpisodes handles empty results cleanly`() {
        val page = ExplorePaginationHelper.filterAndPaginateLatestEpisodes(
            entries = emptyList(),
            filterStrategy = baseStrategy(page = 3, perPage = 100),
        )

        assertTrue(page.list.isEmpty())
        assertEquals(1, page.info?.currentPage)
        assertEquals(1, page.info?.lastPage)
        assertEquals(false, page.info?.hasNextPage)
    }

    @Test
    fun `computeMultiChunkPlan aligns 75 and 100 perPage with 50 item API pages`() {
        assertEquals(MultiChunkPlan(1, 2, 0), ExplorePaginationHelper.computeMultiChunkPlan(1, 75))
        assertEquals(MultiChunkPlan(2, 3, 25), ExplorePaginationHelper.computeMultiChunkPlan(2, 75))
        assertEquals(MultiChunkPlan(4, 5, 0), ExplorePaginationHelper.computeMultiChunkPlan(3, 75))

        assertEquals(MultiChunkPlan(1, 2, 0), ExplorePaginationHelper.computeMultiChunkPlan(1, 100))
        assertEquals(MultiChunkPlan(3, 4, 0), ExplorePaginationHelper.computeMultiChunkPlan(2, 100))
    }

    @Test
    fun `buildMultiChunkPage handles full partial leftover and deduplicated slices`() {
        val chunk12 = (1..80).map { medium(it) }
        val page1 = ExplorePaginationHelper.buildMultiChunkPage(
            combinedItems = chunk12,
            page = 1,
            perPage = 75,
            offsetInFirstChunk = 0,
            apiLastPage = 2,
            lastFetchedApiPage = 2,
            lastChunkSize = 30,
            lastChunkHasNextPage = false,
        )
        assertEquals((1..75).toList(), page1.list.map { it.id })
        assertEquals(1, page1.info?.currentPage)
        assertEquals(2, page1.info?.lastPage)
        assertEquals(true, page1.info?.hasNextPage)

        val chunk2 = (51..80).map { medium(it) }
        val page2 = ExplorePaginationHelper.buildMultiChunkPage(
            combinedItems = chunk2,
            page = 2,
            perPage = 75,
            offsetInFirstChunk = 25,
            apiLastPage = 2,
            lastFetchedApiPage = 2,
            lastChunkSize = 30,
            lastChunkHasNextPage = false,
        )
        assertEquals((76..80).toList(), page2.list.map { it.id })
        assertEquals(2, page2.info?.currentPage)
        assertEquals(2, page2.info?.lastPage)
        assertFalse(page2.info?.hasNextPage ?: true)

        val duplicatedChunk = listOf(medium(10), medium(10), medium(11))
        val dedupedPage = ExplorePaginationHelper.buildMultiChunkPage(
            combinedItems = duplicatedChunk,
            page = 1,
            perPage = 100,
            offsetInFirstChunk = 0,
            apiLastPage = 1,
            lastFetchedApiPage = 1,
            lastChunkSize = 3,
            lastChunkHasNextPage = false,
        )
        assertEquals(listOf(10, 11), dedupedPage.list.map { it.id })
    }

    private fun baseStrategy(
        page: Int,
        perPage: Int,
        includedGenres: List<String>? = null,
        excludedGenres: List<String>? = null,
        season: MediaSeason? = null,
        year: Int? = null,
        includedFormats: List<MediaFormat>? = null,
        excludedFormats: List<MediaFormat>? = null,
        includedStatuses: List<MediaStatus>? = null,
        excludedStatuses: List<MediaStatus>? = null,
        isAdult: Boolean = false,
        isNsfwEnabled: Boolean = false,
    ) = FilterStrategy(
        mediaType = MediaType.ANIME,
        sort = listOf(MediaSort.UPDATED_AT_DESC),
        page = page,
        perPage = perPage,
        includedGenres = includedGenres,
        excludedGenres = excludedGenres,
        season = season,
        year = year,
        includedFormats = includedFormats,
        excludedFormats = excludedFormats,
        includedStatuses = includedStatuses,
        excludedStatuses = excludedStatuses,
        isAdult = isAdult,
        isNsfwEnabled = isNsfwEnabled,
        isLatestEpisodes = true,
    )

    private fun entry(
        id: Int,
        status: MediaStatus = MediaStatus.RELEASING,
        isAdult: Boolean = false,
        genres: Set<String> = emptySet(),
        season: Media.Season? = null,
        seasonYear: Int? = null,
        format: Media.Format? = Media.Format.TV,
        airingAt: Int = 1000,
        episode: Int = 1,
    ) = LatestEpisodeEntry(
        media = medium(
            id = id,
            season = season,
            seasonYear = seasonYear,
            format = format,
        ),
        isAdult = isAdult,
        status = status,
        genres = genres,
        airingAt = airingAt,
        episode = episode,
    )

    private fun medium(
        id: Int,
        season: Media.Season? = null,
        seasonYear: Int? = null,
        format: Media.Format? = Media.Format.TV,
    ) = Media.Medium(
        id = id,
        coverImage = null,
        title = "Anime $id",
        season = season,
        seasonYear = seasonYear,
        studios = persistentListOf(),
        format = format,
        episodes = 12,
    )
}
