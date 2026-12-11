package com.anigooli.downloads

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.nio.file.Files

class PreBufferManagerTest {

    @Test
    fun `supported prebuffer options span 500 MB to 4 GB and clamp safely to free memory`() {
        assertEquals(listOf(500, 1024, 1536, 2048, 3072, 4096), PreBufferPolicy.supportedOptionsMb)
        assertEquals("1 GB", PreBufferPolicy.formatMbLabel(1024))
        assertEquals("1.5 GB", PreBufferPolicy.formatMbLabel(1536))
        assertEquals("4 GB", PreBufferPolicy.formatMbLabel(4096))

        val hugeDisk = 50L * 1024 * 1024 * 1024
        val cap4Gb = PreBufferPolicy.computeEffectiveCapBytes(4096, hugeDisk)
        assertEquals(4096L * 1024 * 1024, cap4Gb)

        val smallDisk = 1200L * 1024 * 1024
        val clamped = PreBufferPolicy.computeEffectiveCapBytes(4096, smallDisk)
        assertEquals(700L * 1024 * 1024, clamped)

        assertTrue(PreBufferPolicy.computeSafeRamBufferMb(128) in 16..48)
        assertEquals(48, PreBufferPolicy.computeSafeRamBufferMb(2048))
    }

    @Test
    fun `disk store persists across restarts and reuses segments when CDN URLs rotate tokens`() {
        val root = Files.createTempDirectory("anigooli_disk_pb_reuse").toFile()
        val exportDir = Files.createTempDirectory("anigooli_disk_pb_export").toFile()
        try {
            val slot = PreBufferPolicy.slotKey(42, "1", "1080p", "JAPANESE")
            val oldPlaylistUrl = "https://cdn1.example/v1/master.m3u8?token=old"
            val seg0 = "https://cdn1.example/v1/seg0.ts?token=old"
            val seg1 = "https://cdn1.example/v1/seg1.ts?token=old"
            val seg2 = "https://cdn1.example/v1/seg2.ts?token=old"
            val segBytes1 = byteArrayOf(10, 20, 30, 40)
            val segBytes2 = byteArrayOf(50, 60, 70, 80)

            val store1 = DiskPreBufferStore(root)
            store1.putPlaylist(slot, oldPlaylistUrl, "#EXTM3U\n".toByteArray(), isPrimary = true, isVariant = true)
            store1.putKey(slot, "https://cdn1.example/key.bin?t=1", byteArrayOf(1, 2, 3, 4))
            // Simulate resuming at seg 1 (4:30) where seg 0 is NOT cached, only seg 1 & 2 are cached
            store1.writeSegmentFromStream(slot, 1, ByteArrayInputStream(segBytes1))
            store1.writeSegmentFromStream(slot, 2, ByteArrayInputStream(segBytes2))
            store1.writeMeta(
                slot,
                PreBufferSlotMeta(
                    anilistId = 42,
                    episode = "1",
                    audioTrack = "JAPANESE",
                    streamUrl = oldPlaylistUrl,
                    isHls = true,
                    segmentUrls = listOf(seg0, seg1, seg2),
                    segmentDurationsMs = listOf(10_000L, 10_000L, 10_000L),
                    segmentStartTimesMs = listOf(0L, 10_000L, 20_000L),
                    completedSegmentIndices = setOf(1, 2),
                    keyUrls = listOf("https://cdn1.example/key.bin?t=1"),
                    isComplete = false,
                    qualityLabel = "1080p",
                    height = 1080,
                    totalDurationMs = 30_000L,
                ),
            )

            // Simulate app crash / activity exit and reopen with new CDN URLs
            val store2 = DiskPreBufferStore(root)
            val reloaded = store2.readMeta(slot)
            assertNotNull(reloaded)
            assertEquals(setOf(1, 2), reloaded!!.completedSegmentIndices)
            assertFalse(store2.hasCacheCoveringPosition(slot, 0L))
            assertTrue(store2.hasCacheCoveringPosition(slot, 12_000L))

            val newPlaylistUrl = "https://cdn2.example/v2/master.m3u8?token=fresh"
            assertTrue(store2.canReuseSegmentsForNewPlaylist(reloaded, newSegmentCount = 3, newTotalDurationMs = 30_000L))

            val newSeg0 = "https://cdn2.example/v2/seg0.ts?token=fresh"
            val newSeg1 = "https://cdn2.example/v2/seg1.ts?token=fresh"
            val newSeg2 = "https://cdn2.example/v2/seg2.ts?token=fresh"
            store2.writeMeta(
                slot,
                reloaded.copy(
                    streamUrl = newPlaylistUrl,
                    segmentUrls = listOf(newSeg0, newSeg1, newSeg2),
                ),
            )

            // Rebound segment URLs resolve straight to existing disk files with zero duplication
            assertEquals(segBytes1.size.toLong(), store2.getSegmentFile(slot, newSeg1)?.length())
            assertEquals(segBytes2.size.toLong(), store2.getSegmentFile(slot, newSeg2)?.length())
            assertNull(store2.getSegmentFile(slot, newSeg0))

            // Export carries over cached segments under new URLs too
            val export = store2.exportTo(slot, newPlaylistUrl, exportDir)
            assertTrue(export.hasReusableData)
            assertFalse(export.isFullyPreBuffered)
            assertArrayEquals(segBytes1, export.exportedSegmentsByUrl[newSeg1]?.readBytes())
            assertArrayEquals(segBytes2, export.exportedSegmentsByIndex[2]?.readBytes())

            // Anime page offline fallback sees cached episode 1
            val cachedEps = store2.getCachedEpisodesForAnime(42)
            assertEquals(listOf("1"), cachedEps.map { it.episode })
        } finally {
            root.deleteRecursively()
            exportDir.deleteRecursively()
        }
    }

    @Test
    fun `LRU evicts older slots first then trims behind-playhead segments under tight cap`() {
        val root = Files.createTempDirectory("anigooli_disk_pb_lru").toFile()
        try {
            val store = DiskPreBufferStore(root)
            val capBytes = 1000L

            val slot1 = PreBufferPolicy.slotKey(101, "1", "1080p", "JAPANESE")
            store.putPlaylist(slot1, "https://cdn.example/ep1.m3u8", "#EXTM3U\n".toByteArray())
            store.putSegmentBytes(slot1, 0, ByteArray(600))
            store.writeMeta(
                slot1,
                PreBufferSlotMeta(
                    anilistId = 101,
                    episode = "1",
                    streamUrl = "https://cdn.example/ep1.m3u8",
                    isHls = true,
                    segmentUrls = listOf("s0"),
                    completedSegmentIndices = setOf(0),
                ),
            )

            Thread.sleep(5)
            val slot2 = PreBufferPolicy.slotKey(101, "2", "1080p", "JAPANESE")
            store.putPlaylist(slot2, "https://cdn.example/ep2.m3u8", "#EXTM3U\n".toByteArray())
            store.putSegmentBytes(slot2, 0, ByteArray(250))
            store.putSegmentBytes(slot2, 1, ByteArray(250))
            store.putSegmentBytes(slot2, 4, ByteArray(250))
            store.writeMeta(
                slot2,
                PreBufferSlotMeta(
                    anilistId = 101,
                    episode = "2",
                    streamUrl = "https://cdn.example/ep2.m3u8",
                    isHls = true,
                    segmentUrls = List(6) { "s$it" },
                    completedSegmentIndices = setOf(0, 1, 4),
                ),
            )

            // Adding 450B for slot2 at playhead index 4 evicts slot1 first AND trims seg 0 (behind playhead-2)
            val fits = store.ensureBudgetForIncoming(
                activeSlotKey = slot2,
                incomingBytes = 450L,
                capBytes = capBytes,
                activePlayheadIndex = 4,
            )
            assertTrue(fits)
            assertFalse(store.containsSlot(slot1))
            assertTrue(store.containsSlot(slot2))
            val meta2 = store.readMeta(slot2)!!
            assertFalse(0 in meta2.completedSegmentIndices)
            assertTrue(4 in meta2.completedSegmentIndices)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `MP4 sparse blocks verify completion and export contiguous prefix cleanly`() {
        val root = Files.createTempDirectory("anigooli_disk_pb_mp4").toFile()
        val exportDir = Files.createTempDirectory("anigooli_disk_pb_mp4_exp").toFile()
        try {
            val store = DiskPreBufferStore(root)
            val slot = PreBufferPolicy.slotKey(202, "1", "1080p", "JAPANESE")
            val streamUrl = "https://cdn.example/ep1.mp4"
            val blk0 = ByteArray(100) { 1 }
            val blk1 = ByteArray(50) { 2 }
            store.putMp4BlockBytes(slot, 0, blk0)
            store.putMp4BlockBytes(slot, 1, blk1)
            store.writeMeta(
                slot,
                PreBufferSlotMeta(
                    anilistId = 202,
                    episode = "1",
                    streamUrl = streamUrl,
                    isHls = false,
                    mp4BlockSize = 100,
                    mp4CompletedBlocks = setOf(0, 1),
                    mp4TotalBytes = 150L,
                    isComplete = true,
                ),
            )

            assertNotNull(store.hasVerifiedCompleteCache(slot))
            val export = store.exportTo(slot, streamUrl, exportDir)
            assertTrue(export.hasReusableData)
            assertTrue(export.isFullyPreBuffered)
            assertArrayEquals(blk0 + blk1, export.exportedMp4PartFile?.readBytes())
        } finally {
            root.deleteRecursively()
            exportDir.deleteRecursively()
        }
    }

    @Test
    fun `isSameStream matches URLs with rotating query tokens`() {
        assertTrue(
            PreBufferPolicy.isSameStream(
                "https://cdn.example.com/video/master.m3u8?token=abc&exp=1",
                "https://cdn.example.com/video/master.m3u8?token=xyz&exp=2",
            )
        )
        assertFalse(
            PreBufferPolicy.isSameStream(
                "https://cdn.example.com/video/ep1.mp4",
                "https://cdn.example.com/video/ep2.mp4",
            )
        )
    }

    @Test
    fun `hasVerifiedCompleteCache requires actual files on disk`() {
        val root = Files.createTempDirectory("anigooli_disk_pb_verify").toFile()
        try {
            val store = DiskPreBufferStore(root)
            val slot = "202_1_1080p_JAPANESE"
            val streamUrl = "https://cdn.example.com/ep1.mp4"
            store.writeMeta(
                slot,
                PreBufferSlotMeta(
                    streamUrl = streamUrl,
                    isHls = false,
                    mp4BlockSize = 100,
                    mp4CompletedBlocks = setOf(0),
                    mp4TotalBytes = 100L,
                    isComplete = true,
                ),
            )
            // Block 0 file was never written to disk
            assertNull(store.hasVerifiedCompleteCache(slot))

            store.putMp4BlockBytes(slot, 0, ByteArray(100))
            assertNotNull(store.hasVerifiedCompleteCache(slot))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `findCachedSlot strictly isolates Japanese and English Dub slots for same episode`() {
        val root = Files.createTempDirectory("anigooli_disk_pb_lang").toFile()
        try {
            val store = DiskPreBufferStore(root)
            val jpSlot = PreBufferPolicy.slotKey(999, "4", "1080p", "JAPANESE")
            store.putPlaylist(jpSlot, "https://cdn.example/jp.m3u8", "#EXTM3U\n".toByteArray())
            store.putSegmentBytes(jpSlot, 0, ByteArray(64))
            store.writeMeta(
                jpSlot,
                PreBufferSlotMeta(
                    anilistId = 999,
                    episode = "4",
                    audioTrack = "", // Legacy slot with blank audioTrack should still infer JAPANESE from key
                    streamUrl = "https://cdn.example/jp.m3u8",
                    isHls = true,
                    segmentUrls = listOf("s0"),
                    completedSegmentIndices = setOf(0),
                    qualityLabel = "1080p",
                ),
            )

            // Requesting ENGLISH_DUB must NOT return the cached JAPANESE slot
            assertNull(
                store.findCachedSlot(
                    anilistId = 999,
                    episode = "4",
                    preferredAudio = "ENGLISH_DUB",
                    preferredQuality = "1080p",
                ),
            )
            // Requesting JAPANESE returns the matching JAPANESE slot
            val jpMatch = store.findCachedSlot(
                anilistId = 999,
                episode = "4",
                preferredAudio = "JAPANESE",
                preferredQuality = "1080p",
            )
            assertNotNull(jpMatch)
            assertEquals(jpSlot, jpMatch!!.first)

            // Caching ENGLISH_DUB creates its own isolated slot and matches ENGLISH_DUB cleanly
            val dubSlot = PreBufferPolicy.slotKey(999, "4", "1080p", "ENGLISH_DUB")
            store.putPlaylist(dubSlot, "https://cdn.example/dub.m3u8", "#EXTM3U\n".toByteArray())
            store.putSegmentBytes(dubSlot, 0, ByteArray(64))
            store.writeMeta(
                dubSlot,
                PreBufferSlotMeta(
                    anilistId = 999,
                    episode = "4",
                    audioTrack = "ENGLISH_DUB",
                    streamUrl = "https://cdn.example/dub.m3u8",
                    isHls = true,
                    segmentUrls = listOf("d0"),
                    completedSegmentIndices = setOf(0),
                    qualityLabel = "1080p",
                ),
            )
            val dubMatch = store.findCachedSlot(
                anilistId = 999,
                episode = "4",
                preferredAudio = "ENGLISH_DUB",
                preferredQuality = "1080p",
            )
            assertNotNull(dubMatch)
            assertEquals(dubSlot, dubMatch!!.first)
        } finally {
            root.deleteRecursively()
        }
    }
}
