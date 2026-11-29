package com.anigooli.downloads

private const val TS_PACKET_SIZE = 188
private const val TS_SYNC_BYTE: Byte = 0x47
private const val TS_HEADER_SCAN_LIMIT = 8192
private const val MIN_FMP4_HEADER_BYTES = 8
private const val EXTRACTOR_SAMPLE_FLAG_SYNC = 1
private const val MUXER_BUFFER_FLAG_KEY_FRAME = 1
private const val DEFAULT_DISCONTINUITY_DROP_US = 2_000_000L
private const val DEFAULT_FRAME_STEP_US = 33_333L
private val FMP4_BOX_MARKERS = setOf("ftyp", "styp", "moof", "sidx", "moov", "mdat")

/**
 * Pure JVM-testable utilities for HLS-to-MP4 remuxing:
 * 1. Correct conversion of `MediaExtractor` sample flags to `MediaCodec` muxer flags.
 * 2. Stripping disguised non-TS garbage headers (e.g., PNG/HTML bytes) before MPEG-TS `0x47` packets.
 * 3. Shared-base monotonic PTS normalization across video and audio tracks.
 */
object DownloadRemuxUtils {

    /**
     * Maps `MediaExtractor.SAMPLE_FLAG_*` bits to `MediaCodec.BUFFER_FLAG_*` bits.
     *
     * Only `SAMPLE_FLAG_SYNC` (`1`) maps to `BUFFER_FLAG_KEY_FRAME` (`1`). Stripping flags such as
     * `SAMPLE_FLAG_PARTIAL_FRAME` (`4`) prevents corrupting `MediaMuxer` with
     * `BUFFER_FLAG_END_OF_STREAM` (`4`).
     */
    fun mapExtractorFlagsToMuxerFlags(extractorFlags: Int): Int {
        return if ((extractorFlags and EXTRACTOR_SAMPLE_FLAG_SYNC) != 0) {
            MUXER_BUFFER_FLAG_KEY_FRAME
        } else {
            0
        }
    }

    /**
     * Removes fake leading bytes (e.g. disguised PNG/JPEG/HTML headers) before the first
     * aligned MPEG-TS `0x47` sync packet sequence, leaving clean TS and fMP4 segments untouched.
     */
    @Suppress("ReturnCount")
    fun stripLeadingNonTsGarbage(bytes: ByteArray): ByteArray {
        if (bytes.size < TS_PACKET_SIZE * 2) return bytes
        if (bytes[0] == TS_SYNC_BYTE && bytes[TS_PACKET_SIZE] == TS_SYNC_BYTE) return bytes
        if (hasFmp4BoxHeader(bytes)) return bytes

        val maxScan = minOf(bytes.size - TS_PACKET_SIZE - 1, TS_HEADER_SCAN_LIMIT)
        for (i in 0..maxScan) {
            if (bytes[i] == TS_SYNC_BYTE && bytes[i + TS_PACKET_SIZE] == TS_SYNC_BYTE) {
                val thirdIdx = i + TS_PACKET_SIZE * 2
                val thirdOk = thirdIdx >= bytes.size || bytes[thirdIdx] == TS_SYNC_BYTE
                if (thirdOk) {
                    return if (i == 0) bytes else bytes.copyOfRange(i, bytes.size)
                }
            }
        }
        return bytes
    }

    private fun hasFmp4BoxHeader(bytes: ByteArray): Boolean {
        if (bytes.size < MIN_FMP4_HEADER_BYTES) return false
        val fourCc = String(bytes, 4, 4, Charsets.US_ASCII)
        return fourCc in FMP4_BOX_MARKERS
    }
}

/**
 * Normalizes presentation timestamps across multiple muxed tracks against one shared minimum base
 * timestamp while smoothing mid-stream segment timestamp resets / discontinuities.
 */
class SharedBasePtsNormalizer(
    private val discontinuityDropThresholdUs: Long = DEFAULT_DISCONTINUITY_DROP_US,
    private val defaultFrameStepUs: Long = DEFAULT_FRAME_STEP_US,
) {
    private var sharedBaseUs: Long = Long.MIN_VALUE
    private val trackOffsets = HashMap<Int, Long>()
    private val trackMaxPts = HashMap<Int, Long>()

    /** Peeks the normalized monotonic PTS (in microseconds) for [trackKey] without advancing state. */
    fun peekAdjustedPts(trackKey: Int, rawPtsUs: Long): Long {
        if (rawPtsUs < 0L) return (trackMaxPts[trackKey] ?: 0L).coerceAtLeast(0L)
        val base = if (sharedBaseUs != Long.MIN_VALUE) sharedBaseUs else rawPtsUs
        val offset = trackOffsets[trackKey] ?: 0L
        val maxPts = trackMaxPts[trackKey] ?: Long.MIN_VALUE
        val candidate = (rawPtsUs - base) + offset
        return if (maxPts != Long.MIN_VALUE && candidate < maxPts - discontinuityDropThresholdUs) {
            maxPts + defaultFrameStepUs
        } else {
            candidate.coerceAtLeast(0L)
        }
    }

    /** Commits and returns the normalized monotonic PTS for [trackKey], or null for negative invalid PTS. */
    fun commitPts(trackKey: Int, rawPtsUs: Long): Long? {
        if (rawPtsUs < 0L) return null
        if (sharedBaseUs == Long.MIN_VALUE) {
            sharedBaseUs = rawPtsUs
        } else if (rawPtsUs < sharedBaseUs && trackMaxPts.isEmpty()) {
            sharedBaseUs = rawPtsUs
        }
        val base = sharedBaseUs
        var offset = trackOffsets[trackKey] ?: 0L
        val maxPts = trackMaxPts[trackKey] ?: Long.MIN_VALUE
        var adjusted = (rawPtsUs - base) + offset

        if (maxPts != Long.MIN_VALUE && adjusted < maxPts - discontinuityDropThresholdUs) {
            val nextTarget = maxPts + defaultFrameStepUs
            offset = nextTarget - (rawPtsUs - base)
            trackOffsets[trackKey] = offset
            adjusted = nextTarget
        }
        adjusted = adjusted.coerceAtLeast(0L)
        if (adjusted > maxPts) {
            trackMaxPts[trackKey] = adjusted
        }
        return adjusted
    }
}
