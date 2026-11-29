package com.anigooli.downloads

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HlsPlaylistParserTest {

    @Test
    fun `parses media playlist with init map and relative urls`() {
        val playlist = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-MAP:URI="init.mp4"
            #EXTINF:4.0,
            seg_001.m4s
            #EXTINF:4.0,
            /cdn/seg_002.m4s
            #EXTINF:4.0,
            //other.cdn.example/seg_003.m4s
        """.trimIndent()

        val parsed = HlsPlaylistParser.parseMediaPlaylist(playlist, "https://hls.example/video/1080p/index.m3u8?auth=abc")
        assertFalse(parsed.isMasterPlaylist)
        assertEquals("https://hls.example/video/1080p/init.mp4", parsed.initSegmentUrl)
        assertEquals(
            listOf(
                "https://hls.example/video/1080p/seg_001.m4s",
                "https://hls.example/cdn/seg_002.m4s",
                "https://other.cdn.example/seg_003.m4s",
            ),
            parsed.segmentUrls,
        )
        assertEquals(listOf(4_000L, 4_000L, 4_000L), parsed.segmentDurationsMs)
        assertEquals(listOf(0L, 4_000L, 8_000L), parsed.segmentStartTimesMs)
        assertEquals(12_000L, parsed.totalDurationMs)
    }

    @Test
    fun `detects master playlist cleanly`() {
        val master = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=2000000,RESOLUTION=1920x1080
            1080/prog.m3u8
        """.trimIndent()
        val parsed = HlsPlaylistParser.parseMediaPlaylist(master, "https://hls.example/master.m3u8")
        assertTrue(parsed.isMasterPlaylist)
        assertEquals(listOf("https://hls.example/1080/prog.m3u8"), parsed.segmentUrls)
    }

    @Test
    fun `tracks EXT-X-KEY AES-128 keys, IVs, and media sequence per segment`() {
        val playlist = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-MEDIA-SEQUENCE:10
            #EXT-X-KEY:METHOD=AES-128,URI="keys/k1.key"
            #EXTINF:4.0,
            seg_010.ts
            #EXT-X-KEY:METHOD=AES-128,URI="keys/k2.key",IV=0x0000000000000000000000000000002A
            #EXTINF:4.0,
            seg_011.ts
            #EXT-X-KEY:METHOD=NONE
            #EXTINF:4.0,
            seg_012.ts
        """.trimIndent()

        val parsed = HlsPlaylistParser.parseMediaPlaylist(playlist, "https://hls.example/video/index.m3u8")
        assertEquals(3, parsed.segmentKeys.size)
        assertEquals(
            HlsSegmentKey(
                method = "AES-128",
                keyUrl = "https://hls.example/video/keys/k1.key",
                ivHex = null,
                mediaSequence = 10L,
            ),
            parsed.segmentKeys[0],
        )
        assertEquals(
            HlsSegmentKey(
                method = "AES-128",
                keyUrl = "https://hls.example/video/keys/k2.key",
                ivHex = "0000000000000000000000000000002A",
                mediaSequence = 11L,
            ),
            parsed.segmentKeys[1],
        )
        assertNull(parsed.segmentKeys[2])
    }

    @Test
    fun `finds exact segment index for resume and seek timestamps`() {
        val starts = listOf(0L, 6_000L, 12_000L, 18_000L, 24_000L)
        val durations = listOf(6_000L, 6_000L, 6_000L, 6_000L, 6_000L)

        assertEquals(0, HlsPlaylistParser.findSegmentIndexForPosition(starts, durations, 0L))
        assertEquals(1, HlsPlaylistParser.findSegmentIndexForPosition(starts, durations, 6_000L))
        assertEquals(2, HlsPlaylistParser.findSegmentIndexForPosition(starts, durations, 15_500L))
        assertEquals(4, HlsPlaylistParser.findSegmentIndexForPosition(starts, durations, 999_000L))
    }

    @Test
    fun `computes contiguous and disjoint buffered ranges accurately`() {
        val starts = List(10) { it * 10_000L }
        val durations = List(10) { 10_000L }
        val total = 100_000L

        // Resumed at 40s (index 4), cached 4..7 (40s..80s) -> single range 0.4f..0.8f
        val singleRange = HlsPlaylistParser.computeBufferedRanges(
            completedIndices = setOf(4, 5, 6, 7),
            startTimesMs = starts,
            durationsMs = durations,
            totalDurationMs = total,
            totalSegments = 10,
        )
        assertEquals(1, singleRange.size)
        assertEquals(0.4f, singleRange[0].startFraction, 0.001f)
        assertEquals(0.8f, singleRange[0].endFraction, 0.001f)

        // Disjoint: [0..1] (0.0..0.2) and [4..6] (0.4..0.7)
        val disjoint = HlsPlaylistParser.computeBufferedRanges(
            completedIndices = setOf(0, 1, 4, 5, 6),
            startTimesMs = starts,
            durationsMs = durations,
            totalDurationMs = total,
            totalSegments = 10,
        )
        assertEquals(2, disjoint.size)
        assertEquals(0.0f, disjoint[0].startFraction, 0.001f)
        assertEquals(0.2f, disjoint[0].endFraction, 0.001f)
        assertEquals(0.4f, disjoint[1].startFraction, 0.001f)
        assertEquals(0.7f, disjoint[1].endFraction, 0.001f)
    }

    @Test
    fun `trimToCachedPlaylistFrom preserves tail up to last contiguous cached segment around anchor`() {
        val playlist = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXTINF:10.0,
            seg0.ts
            #EXTINF:10.0,
            seg1.ts
            #EXTINF:10.0,
            seg2.ts
            #EXTINF:10.0,
            seg3.ts
            #EXTINF:10.0,
            seg4.ts
        """.trimIndent()
        val cached = setOf("https://cdn.example/seg2.ts", "https://cdn.example/seg3.ts")
        val trimmed = HlsPlaylistParser.trimToCachedPlaylistFrom(
            playlistText = playlist,
            baseUrl = "https://cdn.example/index.m3u8",
            anchorSegmentIndex = 2,
            isVariantCached = { false },
            isSegmentCached = { it in cached },
        )
        assertTrue(trimmed.contains("https://cdn.example/seg2.ts"))
        assertTrue(trimmed.contains("https://cdn.example/seg3.ts"))
        assertFalse(trimmed.contains("seg4.ts"))
        assertTrue(trimmed.trimEnd().endsWith("#EXT-X-ENDLIST"))
    }
}
