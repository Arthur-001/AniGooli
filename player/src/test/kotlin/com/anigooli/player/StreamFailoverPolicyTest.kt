package com.anigooli.player

import com.anigooli.streaming.StreamSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamFailoverPolicyTest {

    private val src1080Primary = StreamSource(
        qualityLabel = "1080p",
        height = 1080,
        serverName = "Kiwi",
        url = "https://kiwi.example/1080.m3u8",
        isHls = true,
        subtitleUrl = "https://subs.example/en.vtt",
    )
    private val src1080Backup = StreamSource(
        qualityLabel = "1080p",
        height = 1080,
        serverName = "ZokoAnime",
        url = "https://zoko.example/1080.m3u8",
        isHls = true,
        subtitleUrl = "https://subs.example/en2.vtt",
    )
    private val src720 = StreamSource(
        qualityLabel = "720p",
        height = 720,
        serverName = "ZokoAnime",
        url = "https://zoko.example/720.m3u8",
        isHls = true,
    )
    private val src360 = StreamSource(
        qualityLabel = "360p",
        height = 360,
        serverName = "Kiwi",
        url = "https://kiwi.example/360.m3u8",
        isHls = true,
    )

    @Test
    fun `isSameQuality strictly matches selected resolution and rejects lower tiers`() {
        assertTrue(StreamFailoverPolicy.isSameQuality(src1080Primary, src1080Backup))
        assertFalse(StreamFailoverPolicy.isSameQuality(src1080Primary, src720))
        assertFalse(StreamFailoverPolicy.isSameQuality(src1080Primary, src360))
    }

    @Test
    fun `selectNextFailoverSource rotates same-quality servers and returns null when exhausted`() {
        val pool = listOf(src1080Primary, src720, src360, src1080Backup)

        val next = StreamFailoverPolicy.selectNextFailoverSource(
            current = src1080Primary,
            allSources = pool,
            failedUrls = setOf(src1080Primary.url),
        )
        assertEquals(src1080Backup, next)

        // Never downgrades to 720p or 360p once all 1080p sources fail
        val exhausted = StreamFailoverPolicy.selectNextFailoverSource(
            current = src1080Backup,
            allSources = pool,
            failedUrls = setOf(src1080Primary.url, src1080Backup.url),
        )
        assertNull(exhausted)
    }
}
