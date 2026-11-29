package com.anigooli.downloads

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadRemuxUtilsTest {

    @Test
    fun `mapExtractorFlagsToMuxerFlags strips partial-frame and encrypted flags to avoid EOS corruption`() {
        // MediaExtractor: SYNC=1, ENCRYPTED=2, PARTIAL_FRAME=4
        // MediaCodec:     KEY_FRAME=1, CODEC_CONFIG=2, END_OF_STREAM=4
        assertEquals(0, DownloadRemuxUtils.mapExtractorFlagsToMuxerFlags(0))
        assertEquals(1, DownloadRemuxUtils.mapExtractorFlagsToMuxerFlags(1))
        assertEquals(0, DownloadRemuxUtils.mapExtractorFlagsToMuxerFlags(2))
        assertEquals(0, DownloadRemuxUtils.mapExtractorFlagsToMuxerFlags(4))
        assertEquals(1, DownloadRemuxUtils.mapExtractorFlagsToMuxerFlags(1 or 2 or 4))
    }

    @Test
    fun `stripLeadingNonTsGarbage removes fake image prefix while keeping clean TS and fMP4 intact`() {
        val tsPayload = ByteArray(188 * 3) { 0x11 }
        tsPayload[0] = 0x47
        tsPayload[188] = 0x47
        tsPayload[376] = 0x47

        // Disguised PNG header + padding before valid MPEG-TS sync packets
        val fakePngPrefix = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x01, 0x02)
        val disguised = fakePngPrefix + tsPayload
        val stripped = DownloadRemuxUtils.stripLeadingNonTsGarbage(disguised)
        assertArrayEquals(tsPayload, stripped)

        // Already clean TS stays untouched
        assertArrayEquals(tsPayload, DownloadRemuxUtils.stripLeadingNonTsGarbage(tsPayload))

        // fMP4 moof/ftyp segment stays untouched
        val fmp4 = byteArrayOf(0x00, 0x00, 0x00, 0x18) + "ftyp".toByteArray() + ByteArray(400)
        assertArrayEquals(fmp4, DownloadRemuxUtils.stripLeadingNonTsGarbage(fmp4))
    }

    @Test
    fun `SharedBasePtsNormalizer aligns video and audio to shared base and handles discontinuities`() {
        val normalizer = SharedBasePtsNormalizer(discontinuityDropThresholdUs = 2_000_000L, defaultFrameStepUs = 33_333L)

        // Video starts at 10s, audio starts at 10.02s -> shared base is 10s
        assertEquals(0L, normalizer.commitPts(0, 10_000_000L))
        assertEquals(20_000L, normalizer.commitPts(1, 10_020_000L))
        assertEquals(5_000_000L, normalizer.commitPts(0, 15_000_000L))

        // Segment discontinuity resets video PTS back to 0 -> continues monotonically after 5s
        val postJump = normalizer.commitPts(0, 100_000L)!!
        assertTrue(postJump > 5_000_000L)
        val nextFrame = normalizer.commitPts(0, 133_333L)!!
        assertEquals(postJump + 33_333L, nextFrame)
    }
}
