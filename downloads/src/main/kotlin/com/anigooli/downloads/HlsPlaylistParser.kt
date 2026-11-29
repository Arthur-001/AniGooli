package com.anigooli.downloads

import kotlinx.serialization.Serializable

private const val METHOD_NONE = "NONE"
private const val METHOD_AES_128 = "AES-128"
private const val MS_PER_SECOND = 1000.0
private const val MAX_BYTERANGE_PREFIX_LOOKAHEAD = 1

/** Normalized `[0f..1f]` interval representing a contiguous pre-buffered segment range on the timeline. */
@Serializable
data class BufferedRange(
    /** Normalized start position (`0f..1f`). */
    val startFraction: Float,
    /** Normalized end position (`0f..1f`, `>= startFraction`). */
    val endFraction: Float,
)

/** Per-segment encryption parameters parsed from `#EXT-X-KEY`. */
data class HlsSegmentKey(
    /** Encryption method (for example `"AES-128"` or `"NONE"`). */
    val method: String,
    /** Resolved key URL, or empty when [method] is `"NONE"`. */
    val keyUrl: String,
    /** Optional hex string from `IV=0x...`, or null to derive IV from [mediaSequence]. */
    val ivHex: String? = null,
    /** Media sequence number of the segment (`#EXT-X-MEDIA-SEQUENCE` + segment index). */
    val mediaSequence: Long = 0L,
)

/** Parsed HLS media playlist containing optional initialization segment, keys, durations, and ordered segments. */
data class HlsMediaPlaylist(
    /** Optional `#EXT-X-MAP` initialization segment URL (for fragmented MP4 streams). */
    val initSegmentUrl: String?,
    /** Ordered list of media segment URLs. */
    val segmentUrls: List<String>,
    /** Whether the playlist is a master playlist pointing to sub-playlists instead of segments. */
    val isMasterPlaylist: Boolean = false,
    /** Distinct `#EXT-X-KEY` encryption key URIs referenced by this playlist. */
    val keyUrls: List<String> = emptyList(),
    /** Sum of `#EXTINF` segment durations in milliseconds, or 0 if not declared. */
    val totalDurationMs: Long = 0L,
    /** Per-segment encryption key metadata aligned 1-to-1 with [segmentUrls]. */
    val segmentKeys: List<HlsSegmentKey?> = emptyList(),
    /** Optional encryption key metadata for [initSegmentUrl] when declared with an explicit IV. */
    val initSegmentKey: HlsSegmentKey? = null,
    /** Per-segment `#EXTINF` duration in milliseconds aligned 1-to-1 with [segmentUrls]. */
    val segmentDurationsMs: List<Long> = emptyList(),
    /** Cumulative start time in milliseconds aligned 1-to-1 with [segmentUrls]. */
    val segmentStartTimesMs: List<Long> = emptyList(),
)

/** Parses HLS `.m3u8` media playlists into absolute segment URLs, durations, and seek-range helpers. */
@Suppress("TooManyFunctions")
object HlsPlaylistParser {

    private val mapUriRegex = Regex("""URI="([^"]+)"""")
    private val keyMethodRegex = Regex("""METHOD=([^,\s]+)""")
    private val keyIvRegex = Regex("""IV=0[xX]([0-9a-fA-F]+)""")
    private val originRegex = Regex("""^(https?://[^/]+)""", RegexOption.IGNORE_CASE)

    /** Parses [playlistText] resolved relative to [baseUrl]. */
    @Suppress("LongMethod", "CyclomaticComplexMethod", "NestedBlockDepth")
    fun parseMediaPlaylist(playlistText: String, baseUrl: String): HlsMediaPlaylist {
        val normalized = playlistText.replace("\r", "")
        if (!normalized.contains("#EXTM3U")) {
            return HlsMediaPlaylist(initSegmentUrl = null, segmentUrls = emptyList())
        }
        val lines = normalized.split("\n")
        if (lines.any { it.trim().startsWith("#EXT-X-STREAM-INF:") }) {
            val firstVariant = extractFirstMasterVariantUrl(lines, baseUrl)
            return HlsMediaPlaylist(
                initSegmentUrl = null,
                segmentUrls = listOfNotNull(firstVariant),
                isMasterPlaylist = true,
            )
        }

        var initUrl: String? = null
        var initKey: HlsSegmentKey? = null
        val segments = ArrayList<String>()
        val segmentKeys = ArrayList<HlsSegmentKey?>()
        val segmentDurations = ArrayList<Long>()
        val segmentStartTimes = ArrayList<Long>()
        val keys = LinkedHashSet<String>()
        var totalDurationMs = 0L
        var pendingDurationMs = 0L
        var mediaSequence = 0L
        var activeMethod = METHOD_NONE
        var activeKeyUrl = ""
        var activeIvHex: String? = null

        for (rawLine in lines) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#EXT-X-MEDIA-SEQUENCE:")) {
                val seqStr = line.removePrefix("#EXT-X-MEDIA-SEQUENCE:").trim()
                mediaSequence = seqStr.toLongOrNull() ?: mediaSequence
            } else if (line.startsWith("#EXT-X-MAP:") && initUrl == null) {
                val rawUri = mapUriRegex.find(line)?.groupValues?.getOrNull(1)
                if (!rawUri.isNullOrBlank()) {
                    initUrl = resolveUrl(rawUri, baseUrl)
                    if (activeMethod.equals(METHOD_AES_128, ignoreCase = true) &&
                        activeKeyUrl.isNotEmpty() &&
                        activeIvHex != null
                    ) {
                        initKey = HlsSegmentKey(
                            method = activeMethod,
                            keyUrl = activeKeyUrl,
                            ivHex = activeIvHex,
                            mediaSequence = mediaSequence,
                        )
                    }
                }
            } else if (line.startsWith("#EXT-X-KEY:")) {
                val method = keyMethodRegex.find(line)?.groupValues?.getOrNull(1).orEmpty()
                if (method.equals(METHOD_NONE, ignoreCase = true)) {
                    activeMethod = METHOD_NONE
                    activeKeyUrl = ""
                    activeIvHex = null
                } else {
                    activeMethod = method.ifBlank { METHOD_AES_128 }
                    val rawUri = mapUriRegex.find(line)?.groupValues?.getOrNull(1)
                    val resolvedKey = if (!rawUri.isNullOrBlank()) resolveUrl(rawUri, baseUrl) else ""
                    activeKeyUrl = resolvedKey
                    activeIvHex = keyIvRegex.find(line)?.groupValues?.getOrNull(1)
                    if (resolvedKey.isNotEmpty()) keys.add(resolvedKey)
                }
            } else if (line.startsWith("#EXTINF:")) {
                val sec = line.removePrefix("#EXTINF:").substringBefore(',').trim().toDoubleOrNull()
                pendingDurationMs = if (sec != null && sec > 0.0) (sec * MS_PER_SECOND).toLong() else 0L
            } else if (!line.startsWith("#")) {
                segments.add(resolveUrl(line, baseUrl))
                segmentStartTimes.add(totalDurationMs)
                segmentDurations.add(pendingDurationMs)
                totalDurationMs += pendingDurationMs
                pendingDurationMs = 0L

                val keyForSeg = if (activeMethod.equals(METHOD_AES_128, ignoreCase = true) &&
                    activeKeyUrl.isNotEmpty()
                ) {
                    HlsSegmentKey(
                        method = activeMethod,
                        keyUrl = activeKeyUrl,
                        ivHex = activeIvHex,
                        mediaSequence = mediaSequence,
                    )
                } else {
                    null
                }
                segmentKeys.add(keyForSeg)
                mediaSequence++
            }
        }
        return HlsMediaPlaylist(
            initSegmentUrl = initUrl,
            segmentUrls = segments,
            isMasterPlaylist = false,
            keyUrls = keys.toList(),
            totalDurationMs = totalDurationMs,
            segmentKeys = segmentKeys,
            initSegmentKey = initKey,
            segmentDurationsMs = segmentDurations,
            segmentStartTimesMs = segmentStartTimes,
        )
    }

    /**
     * Resolves the 0-based segment index covering [positionMs] using cumulative [startTimesMs]
     * and [durationsMs]. Always clamped to `0 until totalSegmentCount` (or `0` when empty).
     */
    fun findSegmentIndexForPosition(
        startTimesMs: List<Long>,
        durationsMs: List<Long>,
        positionMs: Long,
        totalSegmentCount: Int = startTimesMs.size,
    ): Int {
        if (totalSegmentCount <= 0 || positionMs <= 0L || startTimesMs.isEmpty()) return 0
        val usableCount = minOf(totalSegmentCount, startTimesMs.size)
        var low = 0
        var high = usableCount - 1
        var matched = 0
        while (low <= high) {
            val mid = (low + high) ushr 1
            val segStart = startTimesMs[mid]
            if (segStart <= positionMs) {
                matched = mid
                low = mid + 1
            } else {
                high = mid - 1
            }
        }
        return matched.coerceIn(0, (totalSegmentCount - MAX_BYTERANGE_PREFIX_LOOKAHEAD).coerceAtLeast(0))
    }

    /**
     * Merges [completedIndices] into contiguous timeline [BufferedRange] intervals (`0f..1f`)
     * using segment start times and durations when known, or segment index ratios as fallback.
     */
    @Suppress("CyclomaticComplexMethod")
    fun computeBufferedRanges(
        completedIndices: Set<Int>,
        startTimesMs: List<Long>,
        durationsMs: List<Long>,
        totalDurationMs: Long,
        totalSegments: Int,
    ): List<BufferedRange> {
        if (completedIndices.isEmpty() || totalSegments <= 0) return emptyList()
        val sorted = completedIndices.asSequence()
            .filter { it in 0 until totalSegments }
            .distinct()
            .sorted()
            .toList()
        if (sorted.isEmpty()) return emptyList()

        val hasExactTiming = totalDurationMs > 0L &&
            startTimesMs.size == totalSegments &&
            durationsMs.size == totalSegments

        val ranges = ArrayList<BufferedRange>()
        var runStart = sorted.first()
        var runEnd = runStart

        fun flushRun() {
            val startFrac: Float
            val endFrac: Float
            if (hasExactTiming) {
                val denom = totalDurationMs.toFloat()
                startFrac = (startTimesMs[runStart].toFloat() / denom).coerceIn(0f, 1f)
                val endMs = startTimesMs[runEnd] + durationsMs[runEnd]
                endFrac = (endMs.toFloat() / denom).coerceIn(startFrac, 1f)
            } else {
                val denom = totalSegments.toFloat()
                startFrac = (runStart.toFloat() / denom).coerceIn(0f, 1f)
                endFrac = ((runEnd + 1).toFloat() / denom).coerceIn(startFrac, 1f)
            }
            if (endFrac > startFrac || totalSegments == 1) {
                ranges.add(BufferedRange(startFraction = startFrac, endFraction = endFrac))
            }
        }

        for (i in 1 until sorted.size) {
            val idx = sorted[i]
            if (idx == runEnd + 1) {
                runEnd = idx
            } else {
                flushRun()
                runStart = idx
                runEnd = idx
            }
        }
        flushRun()
        return ranges
    }

    private fun extractFirstMasterVariantUrl(lines: List<String>, baseUrl: String): String? {
        for (i in lines.indices) {
            if (lines[i].trim().startsWith("#EXT-X-STREAM-INF:")) {
                for (j in (i + 1) until lines.size) {
                    val candidate = lines[j].trim()
                    if (candidate.isNotEmpty() && !candidate.startsWith("#")) {
                        return resolveUrl(candidate, baseUrl)
                    }
                }
            }
        }
        return null
    }

    /** Resolves relative or protocol-relative [uri] against [baseUrl]. */
    fun resolveUrl(uri: String, baseUrl: String): String {
        val trimmed = uri.trim()
        if (trimmed.isEmpty()) return ""
        if (trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true)) return trimmed
        if (trimmed.startsWith("//")) return "https:$trimmed"
        val origin = originRegex.find(baseUrl)?.groupValues?.getOrNull(1).orEmpty()
        if (trimmed.startsWith("/")) return "$origin$trimmed"
        val baseNoQuery = baseUrl.substringBefore('?')
        val lastSlash = baseNoQuery.lastIndexOf('/')
        val baseDir = if (lastSlash >= 0) baseNoQuery.substring(0, lastSlash + 1) else "$origin/"
        return "$baseDir$trimmed"
    }

    /**
     * Rewrites [playlistText] into an offline-playable playlist containing only cached variants
     * (for master playlists) or the contiguous prefix of cached segments (for media playlists).
     */
    fun trimToCachedPlaylist(
        playlistText: String,
        baseUrl: String,
        isVariantCached: (String) -> Boolean,
        isSegmentCached: (String) -> Boolean,
    ): String = trimToCachedPlaylistFrom(
        playlistText = playlistText,
        baseUrl = baseUrl,
        anchorSegmentIndex = 0,
        isVariantCached = isVariantCached,
        isSegmentCached = isSegmentCached,
    )

    /**
     * Rewrites [playlistText] into an offline-playable playlist.
     *
     * When [anchorSegmentIndex] is `0`, preserves the contiguous cached prefix from segment `0`.
     * When [anchorSegmentIndex] is `> 0`, trims trailing uncached segments past the contiguous
     * cached run containing [anchorSegmentIndex] while preserving segment indices/timeline
     * positions through the cached tail and appending `#EXT-X-ENDLIST`.
     */
    @Suppress("LongMethod", "CyclomaticComplexMethod", "NestedBlockDepth")
    fun trimToCachedPlaylistFrom(
        playlistText: String,
        baseUrl: String,
        anchorSegmentIndex: Int = 0,
        isVariantCached: (String) -> Boolean,
        isSegmentCached: (String) -> Boolean,
    ): String {
        val normalized = playlistText.replace("\r", "")
        val lines = normalized.split("\n")
        if (lines.any { it.trim().startsWith("#EXT-X-STREAM-INF:") }) {
            return trimMasterPlaylist(lines, baseUrl, isVariantCached)
        }

        if (anchorSegmentIndex <= 0) {
            return trimMediaPrefixPlaylist(lines, baseUrl, isSegmentCached)
        }

        val parsed = parseMediaPlaylist(normalized, baseUrl)
        val segCount = parsed.segmentUrls.size
        if (segCount == 0) return ""
        val clampedAnchor = anchorSegmentIndex.coerceIn(0, segCount - 1)
        if (!isSegmentCached(parsed.segmentUrls[clampedAnchor])) {
            return trimMediaPrefixPlaylist(lines, baseUrl, isSegmentCached)
        }
        var lastCachedInRun = clampedAnchor
        while (lastCachedInRun + 1 < segCount && isSegmentCached(parsed.segmentUrls[lastCachedInRun + 1])) {
            lastCachedInRun++
        }

        val out = ArrayList<String>()
        var currentSegIdx = 0
        for (rawLine in lines) {
            if (currentSegIdx > lastCachedInRun) break
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#EXT-X-ENDLIST")) continue
            if (line.startsWith("#EXT-X-MAP:") || line.startsWith("#EXT-X-KEY:")) {
                val rawUri = mapUriRegex.find(line)?.groupValues?.getOrNull(1)
                if (!rawUri.isNullOrBlank()) {
                    out.add(line.replace(rawUri, resolveUrl(rawUri, baseUrl)))
                } else {
                    out.add(line)
                }
            } else if (line.startsWith("#")) {
                out.add(line)
            } else {
                out.add(resolveUrl(line, baseUrl))
                currentSegIdx++
            }
        }
        out.add("#EXT-X-ENDLIST")
        return out.joinToString("\n")
    }

    private fun trimMasterPlaylist(
        lines: List<String>,
        baseUrl: String,
        isVariantCached: (String) -> Boolean,
    ): String {
        val out = ArrayList<String>()
        var i = 0
        var keptAny = false
        while (i < lines.size) {
            val line = lines[i].trim()
            if (line.startsWith("#EXT-X-STREAM-INF:")) {
                var uriIdx = i + 1
                while (uriIdx < lines.size && (lines[uriIdx].trim().isEmpty() || lines[uriIdx].trim().startsWith("#"))) {
                    uriIdx++
                }
                val rawUri = lines.getOrNull(uriIdx)?.trim().orEmpty()
                val resolved = if (rawUri.isNotEmpty()) resolveUrl(rawUri, baseUrl) else ""
                if (resolved.isNotEmpty() && isVariantCached(resolved)) {
                    out.add(lines[i])
                    out.add(resolved)
                    keptAny = true
                    break
                }
                i = uriIdx + 1
                continue
            }
            if (line.isNotEmpty()) out.add(lines[i])
            i++
        }
        return if (keptAny) out.joinToString("\n") else ""
    }

    @Suppress("CyclomaticComplexMethod")
    private fun trimMediaPrefixPlaylist(
        lines: List<String>,
        baseUrl: String,
        isSegmentCached: (String) -> Boolean,
    ): String {
        val out = ArrayList<String>()
        val pendingSegmentMeta = ArrayList<String>()
        var keptSegments = 0
        var stopped = false
        for (rawLine in lines) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#EXT-X-ENDLIST")) continue
            if (line.startsWith("#EXT-X-MAP:")) {
                val rawUri = mapUriRegex.find(line)?.groupValues?.getOrNull(1)
                if (!rawUri.isNullOrBlank()) {
                    out.add(line.replace(rawUri, resolveUrl(rawUri, baseUrl)))
                } else {
                    out.add(line)
                }
            } else if (line.startsWith("#EXT-X-KEY:")) {
                val rawUri = mapUriRegex.find(line)?.groupValues?.getOrNull(1)
                val resolvedLine = if (!rawUri.isNullOrBlank()) {
                    line.replace(rawUri, resolveUrl(rawUri, baseUrl))
                } else {
                    line
                }
                pendingSegmentMeta.add(resolvedLine)
            } else if (line.startsWith("#EXTINF:") ||
                line.startsWith("#EXT-X-BYTERANGE:") ||
                line.startsWith("#EXT-X-DISCONTINUITY")
            ) {
                pendingSegmentMeta.add(line)
            } else if (line.startsWith("#")) {
                out.add(line)
            } else {
                val resolved = resolveUrl(line, baseUrl)
                if (!isSegmentCached(resolved)) {
                    stopped = true
                    break
                }
                out.addAll(pendingSegmentMeta)
                pendingSegmentMeta.clear()
                out.add(resolved)
                keptSegments++
            }
        }
        if (keptSegments == 0) return ""
        if (stopped || !lines.any { it.trim() == "#EXT-X-ENDLIST" }) {
            out.add("#EXT-X-ENDLIST")
        }
        return out.joinToString("\n")
    }
}
