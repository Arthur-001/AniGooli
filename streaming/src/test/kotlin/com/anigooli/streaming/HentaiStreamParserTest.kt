package com.anigooli.streaming

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HentaiStreamParserTest {
    @Test
    fun `parses hentai stream search cards with relative thumbnails`() {
        val html = """
            <div class="vv-grid">
                <article class="vv-card" data-video-id="1400">
                    <a class="vv-thumb" href="/video/itadaki-seieki-episode-1-uncensored-eng/">
                        <img src="/media/thumb/1400/2.jpg" alt="Itadaki! Seieki Episode 1 [Uncensored ENG]" loading="lazy">
                    </a>
                    <div class="vv-card-body">
                        <h3><a href="/video/itadaki-seieki-episode-1-uncensored-eng/">Itadaki! Seieki Episode 1 [Uncensored ENG]</a></h3>
                    </div>
                </article>
            </div>
        """.trimIndent()

        val items = HentaiStreamParser.parseSearchHtml(html)
        assertEquals(1, items.size)
        assertEquals("hentaistream:itadaki-seieki-episode-1-uncensored-eng", items[0].providerId)
        assertEquals("Itadaki! Seieki Episode 1 [Uncensored ENG]", items[0].title)
        assertEquals("https://hentai.stream/media/thumb/1400/2.jpg", items[0].coverImage)
    }

    @Test
    fun `extracts direct mp4 stream url from hentai stream video page`() {
        val videoHtml = """
            <video src="https://hentai.stream/media/video/1400.mp4" controls></video>
        """.trimIndent()

        val parsed = HentaiStreamParser.parseVideoPageCandidates(videoHtml)
        assertEquals(1, parsed.candidates.size)
        assertEquals("https://hentai.stream/media/video/1400.mp4", parsed.candidates[0].url)
        assertEquals("mp4", parsed.candidates[0].format)
        assertEquals("https://hentai.stream/", parsed.candidates[0].referer)
        assertTrue(HentaiStreamParser.isHentaiStreamProviderId("hentaistream:itadaki-seieki-episode-1-uncensored-eng"))
    }

    @Test
    fun `parses synopsis, genres, cover, and year from adult provider detail pages`() {
        val hsHtml = """
            <html>
                <head>
                    <meta property="og:title" content="Anal Vampire">
                    <meta property="og:image" content="/media/thumb/9999/1.jpg">
                    <meta property="og:description" content="A dark supernatural adult OVA about a mysterious vampire.">
                </head>
                <body>
                    <h1>Anal Vampire</h1>
                    <a href="/tag/vampire/">Vampire</a>
                    <a href="/genre/uncensored/">Uncensored</a>
                    <span>Released 2021</span>
                </body>
            </html>
        """.trimIndent()
        val hsDetails = HentaiStreamParser.parseAnimeDetails(hsHtml)
        assertEquals("Anal Vampire", hsDetails.title)
        assertEquals("A dark supernatural adult OVA about a mysterious vampire.", hsDetails.description)
        assertEquals("https://hentai.stream/media/thumb/9999/1.jpg", hsDetails.coverImage)
        assertEquals(2021, hsDetails.year)
        assertTrue(hsDetails.genres.containsAll(listOf("Hentai", "Vampire", "Uncensored")))

        val hmHtml = """
            <html>
                <head><meta property="og:image" content="https://hentaimama.io/poster.jpg"></head>
                <body>
                    <h1>Overflow</h1>
                    <div class="wp-content"><p>Kazushi Sudou is a university student visited by his childhood friends.</p></div>
                    <a rel="tag" href="https://hentaimama.io/genres/romance/">Romance</a>
                    <span class="date">Jan. 06, 2020</span>
                </body>
            </html>
        """.trimIndent()
        val hmDetails = HentaimamaParser.parseAnimeDetails(hmHtml)
        assertEquals("Overflow", hmDetails.title)
        assertTrue(hmDetails.description?.contains("Kazushi Sudou") == true)
        assertEquals(2020, hmDetails.year)
        assertTrue(hmDetails.genres.containsAll(listOf("Hentai", "Romance")))

        val h1Html = """
            <html>
                <head><meta property="og:image" content="https://hanime1.me/thumb.jpg"></head>
                <body>
                    <h3 id="shareBtn-title">Test Adult OVA</h3>
                    <div class="video-caption-text">An original adult animation with full synopsis text.</div>
                    <a href="/search?tags=3D">3D</a>
                    <span>2023-05-11</span>
                </body>
            </html>
        """.trimIndent()
        val h1Details = Hanime1Parser.parseAnimeDetails(h1Html)
        assertEquals("Test Adult OVA", h1Details.title)
        assertTrue(h1Details.description?.contains("original adult animation") == true)
        assertEquals(2023, h1Details.year)
        assertTrue(h1Details.genres.containsAll(listOf("Hentai", "3D")))
    }
}
