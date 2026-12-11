package com.anigooli.downloads

import com.anigooli.core.logging.AppLog
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

private const val STORE_TAG = "DiskPreBufferStore"
private const val META_FILE_NAME = "meta.json"
private const val PLAYLISTS_DIR_NAME = "playlists"
private const val KEYS_DIR_NAME = "keys"
private const val PRIMARY_PLAYLIST_NAME = "primary.m3u8"
private const val VARIANT_PLAYLIST_NAME = "variant.m3u8"
private const val AUDIO_PLAYLIST_NAME = "audio.m3u8"
private const val INIT_SEGMENT_NAME = "init.bin"
private const val SEGMENT_PAD_WIDTH = 5
private const val IO_BUFFER_BYTES = 32 * 1024
private const val BYTES_PER_MB = 1024L * 1024L
private const val MP4_DEFAULT_BLOCK_BYTES = 2 * 1024 * 1024
private const val PLAYHEAD_KEEP_BEHIND = 2
private const val REBIND_SEGMENT_TOLERANCE = 1
private const val REBIND_DURATION_TOLERANCE_MS = 3_000L

/** Metadata persisted to disk (`meta.json`) for a single pre-buffered episode slot. */
@Serializable
data class PreBufferSlotMeta(
    /** AniList ID associated with this slot (or 0 if parsed externally). */
    val anilistId: Int = 0,
    /** Episode string associated with this slot. */
    val episode: String = "",
    /** Audio track name (`JAPANESE` or `ENGLISH_DUB`). */
    val audioTrack: String = "",
    /** Primary stream URL associated with this slot. */
    val streamUrl: String,
    /** Resolved variant media playlist URL when [isHls] is true and master playlist redirected. */
    val resolvedPlaylistUrl: String = "",
    /** True if the stream is HLS (.m3u8). */
    val isHls: Boolean,
    /** Ordered video segment URLs when HLS. */
    val segmentUrls: List<String> = emptyList(),
    /** Per-segment durations in milliseconds aligned with [segmentUrls]. */
    val segmentDurationsMs: List<Long> = emptyList(),
    /** Cumulative start timestamps in milliseconds aligned with [segmentUrls]. */
    val segmentStartTimesMs: List<Long> = emptyList(),
    /** Optional init segment URL when HLS fMP4. */
    val initSegmentUrl: String? = null,
    /** Set of 0-based segment indices currently verified on disk. */
    val completedSegmentIndices: Set<Int> = emptySet(),
    /** Optional separate audio HLS playlist URL. */
    val audioPlaylistUrl: String? = null,
    /** Ordered separate audio segment URLs when HLS. */
    val audioSegmentUrls: List<String> = emptyList(),
    /** Set of 0-based separate audio segment indices verified on disk. */
    val completedAudioSegmentIndices: Set<Int> = emptySet(),
    /** Distinct encryption key URLs referenced by the HLS playlist. */
    val keyUrls: List<String> = emptyList(),
    /** Block size in bytes used for sparse MP4 caching. */
    val mp4BlockSize: Int = MP4_DEFAULT_BLOCK_BYTES,
    /** Set of 0-based 2 MB MP4 block indices currently verified on disk. */
    val mp4CompletedBlocks: Set<Int> = emptySet(),
    /** Total MP4 Content-Length in bytes if returned by the server. */
    val mp4TotalBytes: Long = 0L,
    /** True when every segment or entire MP4 has been pre-buffered onto disk. */
    val isComplete: Boolean = false,
    /** Optional quality label for cached stream reconstruction. */
    val qualityLabel: String = "",
    /** Vertical pixel resolution (e.g. 1080), or 0 when unknown. */
    val height: Int = 0,
    /** Optional server name for cached stream reconstruction. */
    val serverName: String = "",
    /** Optional HTTP Referer header for stream requests. */
    val referer: String = "",
    /** Optional HTTP Origin header for stream requests. */
    val origin: String = "",
    /** Optional subtitle URL for cached playback reuse. */
    val subtitleUrl: String? = null,
    /** Optional separate audio URL for cached playback reuse. */
    val audioUrl: String? = null,
    /** Sum of `#EXTINF` durations in milliseconds when HLS, or known duration. */
    val totalDurationMs: Long = 0L,
    /** Last LRU access timestamp in epoch milliseconds. */
    val lastAccessedMs: Long = 0L,
) {
    /** Total MP4 bytes currently verified across [mp4CompletedBlocks], bounded by [mp4TotalBytes] when known. */
    fun estimatedMp4BufferedBytes(): Long {
        if (mp4CompletedBlocks.isEmpty()) return 0L
        if (mp4TotalBytes > 0L && isComplete) return mp4TotalBytes
        val raw = mp4CompletedBlocks.size.toLong() * mp4BlockSize.toLong()
        return if (mp4TotalBytes > 0L) minOf(raw, mp4TotalBytes) else raw
    }
}

private class DiskSlotEntry(
    val slotKey: String,
    val dir: File,
    @Volatile var meta: PreBufferSlotMeta,
    @Volatile var urlToSegIndex: Map<String, Int> = emptyMap(),
    @Volatile var canonicalUrlToSegIndex: Map<String, Int> = emptyMap(),
    @Volatile var audioUrlToSegIndex: Map<String, Int> = emptyMap(),
    @Volatile var canonicalAudioUrlToSegIndex: Map<String, Int> = emptyMap(),
    val diskBytes: AtomicLong = AtomicLong(0L),
    val writeLock: Any = Any(),
)

/**
 * Purely disk-backed temporary cache store under `cacheDir/prebuffer` using streaming 32 KB I/O
 * (zero Java heap accumulation), sparse/seek-aware segment storage, URL-token-independent slot reuse,
 * LRU eviction across episodes, and behind-playhead trimming under tight caps.
 */
@Suppress("TooManyFunctions")
class DiskPreBufferStore(private val rootDir: File) {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val slots = ConcurrentHashMap<String, DiskSlotEntry>()

    init {
        loadExistingSlotsFromDisk()
    }

    private fun loadExistingSlotsFromDisk() {
        if (!rootDir.exists()) {
            rootDir.mkdirs()
            return
        }
        val dirs = rootDir.listFiles()?.filter { it.isDirectory }.orEmpty()
        for (dir in dirs) {
            val metaFile = File(dir, META_FILE_NAME)
            if (!metaFile.exists() || metaFile.length() == 0L) {
                runCatching { dir.deleteRecursively() }
                continue
            }
            val parsed = runCatching {
                json.decodeFromString<PreBufferSlotMeta>(metaFile.readText(Charsets.UTF_8))
            }.getOrNull()
            if (parsed == null || parsed.streamUrl.isBlank()) {
                runCatching { dir.deleteRecursively() }
                continue
            }
            val verifiedSegs = parsed.completedSegmentIndices.filterTo(HashSet()) { idx ->
                val f = segmentFile(dir, idx, isAudio = false)
                f.exists() && f.length() > 0L
            }
            val verifiedAudio = parsed.completedAudioSegmentIndices.filterTo(HashSet()) { idx ->
                val f = segmentFile(dir, idx, isAudio = true)
                f.exists() && f.length() > 0L
            }
            val verifiedBlocks = parsed.mp4CompletedBlocks.filterTo(HashSet()) { blk ->
                val f = mp4BlockFile(dir, blk)
                f.exists() && f.length() > 0L
            }
            val cleanedComplete = computeVerifiedComplete(parsed, verifiedSegs, verifiedAudio, verifiedBlocks, dir)
            val cleaned = parsed.copy(
                audioTrack = resolveAudioTrack(dir.name, parsed),
                completedSegmentIndices = verifiedSegs,
                completedAudioSegmentIndices = verifiedAudio,
                mp4CompletedBlocks = verifiedBlocks,
                isComplete = cleanedComplete,
            )
            if (verifiedSegs.isEmpty() && verifiedBlocks.isEmpty()) {
                runCatching { dir.deleteRecursively() }
                continue
            }
            val entry = buildSlotEntry(dir.name, dir, cleaned)
            entry.diskBytes.set(computeDirSizeBytes(dir))
            slots[dir.name] = entry
        }
        if (slots.isNotEmpty()) {
            AppLog.i(
                STORE_TAG,
                "Loaded ${slots.size} cached pre-buffer slot(s) (${totalSizeBytes() / BYTES_PER_MB} MB)",
            )
        }
    }

    private fun computeVerifiedComplete(
        meta: PreBufferSlotMeta,
        verifiedSegs: Set<Int>,
        verifiedAudio: Set<Int>,
        verifiedBlocks: Set<Int>,
        dir: File,
    ): Boolean {
        if (!meta.isComplete || meta.streamUrl.isBlank()) return false
        return if (meta.isHls) {
            val initOk = meta.initSegmentUrl == null || File(dir, INIT_SEGMENT_NAME).let { it.exists() && it.length() > 0L }
            val audioOk = meta.audioSegmentUrls.isEmpty() || verifiedAudio.size >= meta.audioSegmentUrls.size
            meta.segmentUrls.isNotEmpty() && verifiedSegs.size >= meta.segmentUrls.size && initOk && audioOk
        } else {
            if (meta.mp4TotalBytes <= 0L || meta.mp4BlockSize <= 0) return false
            val expectedBlocks = ((meta.mp4TotalBytes + meta.mp4BlockSize - 1L) / meta.mp4BlockSize).toInt()
            expectedBlocks > 0 && verifiedBlocks.size >= expectedBlocks
        }
    }

    private fun getOrCreateEntry(slotKey: String): DiskSlotEntry {
        return slots.getOrPut(slotKey) {
            val dir = File(rootDir, sanitizeSlotName(slotKey)).apply { mkdirs() }
            DiskSlotEntry(
                slotKey = slotKey,
                dir = dir,
                meta = PreBufferSlotMeta(streamUrl = "", isHls = false, lastAccessedMs = System.currentTimeMillis()),
            )
        }
    }

    private fun buildSlotEntry(slotKey: String, dir: File, meta: PreBufferSlotMeta): DiskSlotEntry {
        val entry = DiskSlotEntry(slotKey = slotKey, dir = dir, meta = meta)
        refreshUrlMaps(entry, meta)
        return entry
    }

    private fun refreshUrlMaps(entry: DiskSlotEntry, meta: PreBufferSlotMeta) {
        val urlMap = HashMap<String, Int>(meta.segmentUrls.size)
        val canonicalMap = HashMap<String, Int>(meta.segmentUrls.size)
        meta.segmentUrls.forEachIndexed { idx, url ->
            urlMap[url] = idx
            canonicalMap.putIfAbsent(url.substringBefore('?'), idx)
        }
        val audioMap = HashMap<String, Int>(meta.audioSegmentUrls.size)
        val canonicalAudioMap = HashMap<String, Int>(meta.audioSegmentUrls.size)
        meta.audioSegmentUrls.forEachIndexed { idx, url ->
            audioMap[url] = idx
            canonicalAudioMap.putIfAbsent(url.substringBefore('?'), idx)
        }
        entry.urlToSegIndex = urlMap
        entry.canonicalUrlToSegIndex = canonicalMap
        entry.audioUrlToSegIndex = audioMap
        entry.canonicalAudioUrlToSegIndex = canonicalAudioMap
    }

    /** Removes all slots from disk except [keepSlotKey]. */
    fun evictAllExcept(keepSlotKey: String?) {
        val toRemove = slots.keys.filter { keepSlotKey == null || it != keepSlotKey }
        for (key in toRemove) {
            clearSlot(key)
        }
        if (keepSlotKey == null && rootDir.exists()) {
            rootDir.listFiles()?.forEach { child ->
                runCatching { child.deleteRecursively() }
            }
        }
    }

    /** Clears all cached files inside [slotKey] and removes it from disk. */
    fun clearSlot(slotKey: String) {
        val removed = slots.remove(slotKey)
        if (removed != null) {
            synchronized(removed.writeLock) {
                runCatching { removed.dir.deleteRecursively() }
                removed.diskBytes.set(0L)
            }
        } else {
            val dir = File(rootDir, sanitizeSlotName(slotKey))
            if (dir.exists()) runCatching { dir.deleteRecursively() }
        }
    }

    /** Returns whether [slotKey] currently exists in the cache store. */
    fun containsSlot(slotKey: String): Boolean = slots.containsKey(slotKey)

    /** Updates LRU access timestamp of [slotKey] if present. */
    fun touchSlot(slotKey: String) {
        val entry = slots[slotKey] ?: return
        val now = System.currentTimeMillis()
        synchronized(entry.writeLock) {
            val updated = entry.meta.copy(lastAccessedMs = now)
            entry.meta = updated
            persistMetaLocked(entry.dir, updated)
        }
    }

    /** Returns disk bytes currently occupied by [slotKey]. */
    fun slotSizeBytes(slotKey: String): Long = slots[slotKey]?.diskBytes?.get() ?: 0L

    /** Returns total disk bytes occupied across all pre-buffer slots. */
    fun totalSizeBytes(): Long = slots.values.sumOf { it.diskBytes.get() }

    /**
     * Enforces [capBytes] before storing [incomingBytes] for [activeSlotKey]:
     * 1. Evicts oldest non-active slots by LRU order (`lastAccessedMs`).
     * 2. If still over budget, trims oldest segments/blocks strictly behind [activePlayheadIndex].
     */
    @Suppress("CyclomaticComplexMethod")
    fun ensureBudgetForIncoming(
        activeSlotKey: String,
        incomingBytes: Long,
        capBytes: Long,
        activePlayheadIndex: Int = 0,
    ): Boolean {
        if (capBytes <= 0L) return false
        if (totalSizeBytes() + incomingBytes <= capBytes) return true

        val otherSlots = slots.entries
            .filter { it.key != activeSlotKey }
            .sortedBy { it.value.meta.lastAccessedMs }

        for ((key, _) in otherSlots) {
            if (totalSizeBytes() + incomingBytes <= capBytes) break
            AppLog.i(STORE_TAG, "Evicting LRU pre-buffer slot $key to fit budget")
            clearSlot(key)
        }
        if (totalSizeBytes() + incomingBytes <= capBytes) return true

        val active = slots[activeSlotKey] ?: return false
        synchronized(active.writeLock) {
            val safeKeepFrom = (activePlayheadIndex - PLAYHEAD_KEEP_BEHIND).coerceAtLeast(0)
            val meta = active.meta
            if (meta.isHls) {
                val behind = meta.completedSegmentIndices
                    .filter { it < safeKeepFrom }
                    .sorted()
                val remaining = meta.completedSegmentIndices.toMutableSet()
                for (idx in behind) {
                    if (totalSizeBytes() + incomingBytes <= capBytes) break
                    val f = segmentFile(active.dir, idx, isAudio = false)
                    val len = if (f.exists()) f.length() else 0L
                    if (f.delete()) {
                        active.diskBytes.addAndGet(-len)
                        remaining.remove(idx)
                    }
                }
                if (remaining.size != meta.completedSegmentIndices.size) {
                    val updated = meta.copy(
                        completedSegmentIndices = remaining,
                        isComplete = false,
                    )
                    active.meta = updated
                    persistMetaLocked(active.dir, updated)
                }
            } else {
                val behindBlocks = meta.mp4CompletedBlocks
                    .filter { it in 1 until safeKeepFrom }
                    .sorted()
                val remainingBlocks = meta.mp4CompletedBlocks.toMutableSet()
                for (blk in behindBlocks) {
                    if (totalSizeBytes() + incomingBytes <= capBytes) break
                    val f = mp4BlockFile(active.dir, blk)
                    val len = if (f.exists()) f.length() else 0L
                    if (f.delete()) {
                        active.diskBytes.addAndGet(-len)
                        remainingBlocks.remove(blk)
                    }
                }
                if (remainingBlocks.size != meta.mp4CompletedBlocks.size) {
                    val updated = meta.copy(
                        mp4CompletedBlocks = remainingBlocks,
                        isComplete = false,
                    )
                    active.meta = updated
                    persistMetaLocked(active.dir, updated)
                }
            }
        }
        return totalSizeBytes() + incomingBytes <= capBytes
    }

    /** Persists HLS playlist [bytes] to disk under [slotKey] for [playlistUrl] and optional role alias. */
    fun putPlaylist(
        slotKey: String,
        playlistUrl: String,
        bytes: ByteArray,
        isPrimary: Boolean = false,
        isVariant: Boolean = false,
        isAudio: Boolean = false,
    ) {
        val entry = getOrCreateEntry(slotKey)
        synchronized(entry.writeLock) {
            val dir = File(entry.dir, PLAYLISTS_DIR_NAME).apply { mkdirs() }
            writeAtomicFile(File(dir, "${PreBufferPolicy.urlHash(playlistUrl)}.m3u8"), bytes, entry.diskBytes)
            val canonical = playlistUrl.substringBefore('?')
            if (canonical != playlistUrl && canonical.isNotEmpty()) {
                writeAtomicFile(File(dir, "${PreBufferPolicy.urlHash(canonical)}.m3u8"), bytes, entry.diskBytes)
            }
            if (isPrimary) {
                writeAtomicFile(File(dir, PRIMARY_PLAYLIST_NAME), bytes, entry.diskBytes)
            }
            if (isVariant) {
                writeAtomicFile(File(dir, VARIANT_PLAYLIST_NAME), bytes, entry.diskBytes)
            }
            if (isAudio) {
                writeAtomicFile(File(dir, AUDIO_PLAYLIST_NAME), bytes, entry.diskBytes)
            }
        }
    }

    /** Retrieves cached HLS playlist text bytes for [playlistUrl], matching canonical/alias URLs if needed. */
    fun getPlaylistBytes(slotKey: String, playlistUrl: String): ByteArray? {
        val entry = slots[slotKey] ?: return null
        val dir = File(entry.dir, PLAYLISTS_DIR_NAME)
        if (!dir.exists()) return null
        val exact = File(dir, "${PreBufferPolicy.urlHash(playlistUrl)}.m3u8")
        if (exact.exists() && exact.length() > 0L) return runCatching { exact.readBytes() }.getOrNull()
        val canonical = playlistUrl.substringBefore('?')
        val canonicalFile = File(dir, "${PreBufferPolicy.urlHash(canonical)}.m3u8")
        if (canonicalFile.exists() && canonicalFile.length() > 0L) {
            return runCatching { canonicalFile.readBytes() }.getOrNull()
        }
        val meta = entry.meta
        if (PreBufferPolicy.isSameStream(meta.streamUrl, playlistUrl)) {
            val primary = File(dir, PRIMARY_PLAYLIST_NAME)
            if (primary.exists() && primary.length() > 0L) return runCatching { primary.readBytes() }.getOrNull()
        }
        if (meta.resolvedPlaylistUrl.isNotBlank() && PreBufferPolicy.isSameStream(meta.resolvedPlaylistUrl, playlistUrl)) {
            val variant = File(dir, VARIANT_PLAYLIST_NAME)
            if (variant.exists() && variant.length() > 0L) return runCatching { variant.readBytes() }.getOrNull()
        }
        val audioUrl = meta.audioPlaylistUrl ?: meta.audioUrl
        if (!audioUrl.isNullOrBlank() && PreBufferPolicy.isSameStream(audioUrl, playlistUrl)) {
            val audioPl = File(dir, AUDIO_PLAYLIST_NAME)
            if (audioPl.exists() && audioPl.length() > 0L) return runCatching { audioPl.readBytes() }.getOrNull()
        }
        return null
    }

    /** Persists HLS decryption key bytes on disk for [keyUrl]. */
    fun putKey(slotKey: String, keyUrl: String, bytes: ByteArray) {
        val entry = getOrCreateEntry(slotKey)
        synchronized(entry.writeLock) {
            val dir = File(entry.dir, KEYS_DIR_NAME).apply { mkdirs() }
            writeAtomicFile(File(dir, "${PreBufferPolicy.urlHash(keyUrl)}.key"), bytes, entry.diskBytes)
            val canonical = keyUrl.substringBefore('?')
            if (canonical != keyUrl && canonical.isNotEmpty()) {
                writeAtomicFile(File(dir, "${PreBufferPolicy.urlHash(canonical)}.key"), bytes, entry.diskBytes)
            }
        }
    }

    /** Retrieves cached HLS decryption key bytes for [keyUrl]. */
    fun getKeyBytes(slotKey: String, keyUrl: String): ByteArray? {
        val entry = slots[slotKey] ?: return null
        val dir = File(entry.dir, KEYS_DIR_NAME)
        val exact = File(dir, "${PreBufferPolicy.urlHash(keyUrl)}.key")
        if (exact.exists() && exact.length() > 0L) return runCatching { exact.readBytes() }.getOrNull()
        val canonical = File(dir, "${PreBufferPolicy.urlHash(keyUrl.substringBefore('?'))}.key")
        if (canonical.exists() && canonical.length() > 0L) return runCatching { canonical.readBytes() }.getOrNull()
        return null
    }

    /** Streams an incoming HLS segment [input] straight to disk with 32 KB heap buffer. */
    fun writeSegmentFromStream(
        slotKey: String,
        segmentIndex: Int,
        input: InputStream,
        maxBytes: Long = Long.MAX_VALUE,
        isAudio: Boolean = false,
    ): Long {
        val entry = getOrCreateEntry(slotKey)
        val dst = segmentFile(entry.dir, segmentIndex, isAudio)
        return streamToFileAtomic(entry, dst, input, maxBytes)
    }

    /** Streams an HLS `#EXT-X-MAP` init segment straight to disk. */
    fun writeInitSegmentFromStream(slotKey: String, input: InputStream, maxBytes: Long = Long.MAX_VALUE): Long {
        val entry = getOrCreateEntry(slotKey)
        val dst = File(entry.dir, INIT_SEGMENT_NAME)
        return streamToFileAtomic(entry, dst, input, maxBytes)
    }

    /** Convenience helper for unit tests to store segment [bytes] at [segmentIndex]. */
    fun putSegmentBytes(slotKey: String, segmentIndex: Int, bytes: ByteArray, isAudio: Boolean = false): Long {
        if (bytes.isEmpty()) return -1L
        val entry = getOrCreateEntry(slotKey)
        val dst = segmentFile(entry.dir, segmentIndex, isAudio)
        synchronized(entry.writeLock) {
            writeAtomicFile(dst, bytes, entry.diskBytes)
        }
        return bytes.size.toLong()
    }

    /** Streams a sparse 2 MB MP4 block [input] straight to disk at [blockIndex]. */
    fun writeMp4BlockFromStream(
        slotKey: String,
        blockIndex: Int,
        input: InputStream,
        maxBytes: Long = Long.MAX_VALUE,
    ): Long {
        val entry = getOrCreateEntry(slotKey)
        val dst = mp4BlockFile(entry.dir, blockIndex)
        return streamToFileAtomic(entry, dst, input, maxBytes)
    }

    /** Convenience helper for unit tests to store MP4 block [bytes] at [blockIndex]. */
    fun putMp4BlockBytes(slotKey: String, blockIndex: Int, bytes: ByteArray): Long {
        if (bytes.isEmpty()) return -1L
        val entry = getOrCreateEntry(slotKey)
        val dst = mp4BlockFile(entry.dir, blockIndex)
        synchronized(entry.writeLock) {
            writeAtomicFile(dst, bytes, entry.diskBytes)
        }
        return bytes.size.toLong()
    }

    /** Resolves a cached segment or init file on disk for [url], matching canonical URL if token rotated. */
    fun getSegmentFile(slotKey: String, url: String): File? {
        val entry = slots[slotKey] ?: return null
        val meta = entry.meta
        if (meta.initSegmentUrl != null && PreBufferPolicy.isSameStream(meta.initSegmentUrl, url)) {
            val initFile = File(entry.dir, INIT_SEGMENT_NAME)
            if (initFile.exists() && initFile.length() > 0L) return initFile
        }
        val segIdx = entry.urlToSegIndex[url]
            ?: entry.canonicalUrlToSegIndex[url.substringBefore('?')]
        if (segIdx != null) {
            val segFile = segmentFile(entry.dir, segIdx, isAudio = false)
            if (segFile.exists() && segFile.length() > 0L) return segFile
        }
        val audioIdx = entry.audioUrlToSegIndex[url]
            ?: entry.canonicalAudioUrlToSegIndex[url.substringBefore('?')]
        if (audioIdx != null) {
            val audioFile = segmentFile(entry.dir, audioIdx, isAudio = true)
            if (audioFile.exists() && audioFile.length() > 0L) return audioFile
        }
        return null
    }

    /** Returns the cached segment file by 0-based [index] if present on disk. */
    fun getSegmentFileByIndex(slotKey: String, index: Int, isAudio: Boolean = false): File? {
        val entry = slots[slotKey] ?: return null
        val file = segmentFile(entry.dir, index, isAudio)
        return file.takeIf { it.exists() && it.length() > 0L }
    }

    /** Returns the cached `#EXT-X-MAP` init file if present on disk. */
    fun getInitSegmentFile(slotKey: String): File? {
        val entry = slots[slotKey] ?: return null
        val file = File(entry.dir, INIT_SEGMENT_NAME)
        return file.takeIf { it.exists() && it.length() > 0L }
    }

    /** Returns the cached sparse MP4 block file at [blockIndex] if present on disk. */
    fun getMp4BlockFile(slotKey: String, blockIndex: Int): File? {
        val entry = slots[slotKey] ?: return null
        val file = mp4BlockFile(entry.dir, blockIndex)
        return file.takeIf { it.exists() && it.length() > 0L }
    }

    /**
     * Checks whether cached HLS segment files in [existing] can be safely reused for a refreshed
     * playlist with [newSegmentCount] and [newTotalDurationMs] without duplicating or re-downloading.
     */
    fun canReuseSegmentsForNewPlaylist(
        existing: PreBufferSlotMeta,
        newSegmentCount: Int,
        newTotalDurationMs: Long,
    ): Boolean {
        if (!existing.isHls || existing.completedSegmentIndices.isEmpty() || existing.segmentUrls.isEmpty()) {
            return false
        }
        if (newSegmentCount <= 0) return false
        if (abs(existing.segmentUrls.size - newSegmentCount) > REBIND_SEGMENT_TOLERANCE) {
            return false
        }
        if (existing.totalDurationMs > 0L && newTotalDurationMs > 0L) {
            if (abs(existing.totalDurationMs - newTotalDurationMs) > REBIND_DURATION_TOLERANCE_MS) {
                return false
            }
        }
        return true
    }

    /** Saves updated [meta] to memory index and disk `meta.json`, refreshing URL lookup maps. */
    fun writeMeta(slotKey: String, meta: PreBufferSlotMeta) {
        val entry = getOrCreateEntry(slotKey)
        val stamped = meta.copy(lastAccessedMs = System.currentTimeMillis())
        synchronized(entry.writeLock) {
            entry.meta = stamped
            refreshUrlMaps(entry, stamped)
            persistMetaLocked(entry.dir, stamped)
        }
    }

    /** Reads slot metadata from disk index if valid. */
    fun readMeta(slotKey: String): PreBufferSlotMeta? =
        slots[slotKey]?.meta?.takeIf { it.streamUrl.isNotBlank() }

    /** Returns metadata when [slotKey] has a 100% complete verified cache on disk. */
    fun hasVerifiedCompleteCache(slotKey: String): PreBufferSlotMeta? {
        val entry = slots[slotKey] ?: return null
        val meta = entry.meta
        if (!meta.isComplete || meta.streamUrl.isBlank()) return null
        val verified = if (meta.isHls) {
            val audioOk = meta.audioSegmentUrls.indices.all {
                it in meta.completedAudioSegmentIndices &&
                    getSegmentFileByIndex(slotKey, it, isAudio = true) != null
            }
            meta.segmentUrls.isNotEmpty() &&
                meta.segmentUrls.indices.all {
                    it in meta.completedSegmentIndices &&
                        getSegmentFileByIndex(slotKey, it) != null
                } &&
                audioOk &&
                getPlaylistBytes(slotKey, meta.streamUrl) != null
        } else {
            val expectedBlocks = if (meta.mp4BlockSize > 0) {
                ((meta.mp4TotalBytes + meta.mp4BlockSize - 1L) / meta.mp4BlockSize).toInt()
            } else {
                0
            }
            meta.mp4TotalBytes > 0L &&
                meta.mp4BlockSize > 0 &&
                expectedBlocks > 0 &&
                meta.mp4CompletedBlocks.size >= expectedBlocks &&
                (0 until expectedBlocks).all {
                    it in meta.mp4CompletedBlocks &&
                        getMp4BlockFile(slotKey, it) != null
                }
        }
        return if (verified) meta else null
    }

    /** Returns metadata when [slotKey] has any playable cached media on disk (partial or complete). */
    fun hasReusableCache(slotKey: String): PreBufferSlotMeta? {
        val entry = slots[slotKey] ?: return null
        val meta = entry.meta
        if (meta.streamUrl.isBlank()) return null
        val usable = if (meta.isHls) {
            meta.completedSegmentIndices.any { getSegmentFileByIndex(slotKey, it) != null } &&
                getPlaylistBytes(slotKey, meta.streamUrl) != null
        } else {
            meta.mp4CompletedBlocks.any { getMp4BlockFile(slotKey, it) != null }
        }
        return if (usable) meta else null
    }

    /** Returns true when [slotKey] has cached data covering [positionMs] (ready for instant offline playback). */
    fun hasCacheCoveringPosition(slotKey: String, positionMs: Long): Boolean {
        val entry = slots[slotKey] ?: return false
        val meta = entry.meta
        if (meta.streamUrl.isBlank()) return false
        if (meta.isHls) {
            if (getPlaylistBytes(slotKey, meta.streamUrl) == null || meta.segmentUrls.isEmpty()) return false
            val targetIdx = HlsPlaylistParser.findSegmentIndexForPosition(
                startTimesMs = meta.segmentStartTimesMs,
                durationsMs = meta.segmentDurationsMs,
                positionMs = positionMs,
                totalSegmentCount = meta.segmentUrls.size,
            )
            return targetIdx in meta.completedSegmentIndices &&
                getSegmentFileByIndex(slotKey, targetIdx) != null
        }
        if (meta.mp4CompletedBlocks.isEmpty()) return false
        if (0 !in meta.mp4CompletedBlocks) return false
        if (positionMs <= 0L || meta.totalDurationMs <= 0L || meta.mp4TotalBytes <= 0L) return true
        val frac = (positionMs.toDouble() / meta.totalDurationMs.toDouble()).coerceIn(0.0, 1.0)
        val bytePos = (frac * meta.mp4TotalBytes).toLong()
        val blkIdx = (bytePos / meta.mp4BlockSize.coerceAtLeast(1)).toInt()
        return blkIdx in meta.mp4CompletedBlocks && getMp4BlockFile(slotKey, blkIdx) != null
    }

    /** Finds best cached slot for [anilistId] + [episode], preferring [preferredAudio] and [preferredQuality]. */
    fun findCachedSlot(
        anilistId: Int,
        episode: String,
        preferredAudio: String? = null,
        preferredQuality: String? = null,
        requireAudioMatch: Boolean = preferredAudio != null,
    ): Pair<String, PreBufferSlotMeta>? {
        val safeEp = episode.replace(Regex("""[^a-zA-Z0-9._-]"""), "_")
        val prefix = "${anilistId}_${safeEp}_"
        val candidates = slots.entries
            .filter { (key, entry) ->
                val matchesEpisode = (entry.meta.anilistId == anilistId && entry.meta.episode == episode) ||
                    key.startsWith(prefix)
                if (!matchesEpisode) return@filter false
                if (preferredAudio != null && requireAudioMatch) {
                    resolveAudioTrack(key, entry.meta).equals(preferredAudio, ignoreCase = true)
                } else {
                    true
                }
            }
            .sortedWith(
                compareByDescending<Map.Entry<String, DiskSlotEntry>> {
                    preferredAudio != null &&
                        resolveAudioTrack(it.key, it.value.meta).equals(preferredAudio, ignoreCase = true)
                }.thenByDescending {
                    preferredQuality != null && it.value.meta.qualityLabel.equals(preferredQuality, ignoreCase = true)
                }.thenByDescending {
                    it.value.meta.isComplete
                }.thenByDescending {
                    it.value.meta.lastAccessedMs
                },
            )
        for ((key, _) in candidates) {
            val meta = hasReusableCache(key) ?: continue
            return key to meta
        }
        return null
    }

    private fun resolveAudioTrack(slotKey: String, meta: PreBufferSlotMeta): String {
        if (meta.audioTrack.isNotBlank()) return meta.audioTrack
        return when {
            slotKey.endsWith("ENGLISH_DUB", ignoreCase = true) -> "ENGLISH_DUB"
            slotKey.endsWith("JAPANESE", ignoreCase = true) -> "JAPANESE"
            else -> ""
        }
    }

    /** Returns all reusable cached slot metadata entries belonging to [anilistId]. */
    fun getCachedEpisodesForAnime(anilistId: Int): List<PreBufferSlotMeta> {
        val prefix = "${anilistId}_"
        return slots.entries
            .filter { (key, entry) -> entry.meta.anilistId == anilistId || key.startsWith(prefix) }
            .mapNotNull { (key, _) -> hasReusableCache(key) }
    }

    /**
     * Copies cached HLS playlists, decryption keys, init segment, and video/audio segments
     * (or contiguous MP4 blocks) from [slotKey] into [targetDir] for permanent download assembly.
     */
    @Suppress("NestedBlockDepth")
    fun exportTo(slotKey: String, expectedStreamUrl: String, targetDir: File): PreBufferExportResult {
        val entry = slots[slotKey] ?: return PreBufferExportResult()
        val meta = entry.meta
        val urlMatches = expectedStreamUrl.isBlank() ||
            PreBufferPolicy.isSameStream(meta.streamUrl, expectedStreamUrl) ||
            meta.isComplete
        if (!urlMatches) return PreBufferExportResult()
        if (!targetDir.exists()) targetDir.mkdirs()

        synchronized(entry.writeLock) {
            return if (meta.isHls) {
                val copiedByIndex = HashMap<Int, File>(meta.completedSegmentIndices.size)
                val copiedByUrl = HashMap<String, File>(meta.completedSegmentIndices.size)
                for (idx in meta.completedSegmentIndices) {
                    val src = segmentFile(entry.dir, idx, isAudio = false)
                    if (!src.exists() || src.length() == 0L) continue
                    val dst = File(targetDir, "prebuf_seg_${idx.toString().padStart(SEGMENT_PAD_WIDTH, '0')}.bin")
                    src.copyTo(dst, overwrite = true)
                    copiedByIndex[idx] = dst
                    meta.segmentUrls.getOrNull(idx)?.let { copiedByUrl[it] = dst }
                }
                val copiedAudioByIndex = HashMap<Int, File>(meta.completedAudioSegmentIndices.size)
                for (idx in meta.completedAudioSegmentIndices) {
                    val src = segmentFile(entry.dir, idx, isAudio = true)
                    if (!src.exists() || src.length() == 0L) continue
                    val dst = File(targetDir, "prebuf_aseg_${idx.toString().padStart(SEGMENT_PAD_WIDTH, '0')}.bin")
                    src.copyTo(dst, overwrite = true)
                    copiedAudioByIndex[idx] = dst
                }
                val initFile = File(entry.dir, INIT_SEGMENT_NAME)
                val exportedInit = if (initFile.exists() && initFile.length() > 0L) {
                    File(targetDir, "prebuf_init.bin").also { initFile.copyTo(it, overwrite = true) }
                } else {
                    null
                }
                val exportedKeys = HashMap<String, ByteArray>()
                for (keyUrl in meta.keyUrls) {
                    getKeyBytes(slotKey, keyUrl)?.let { exportedKeys[keyUrl] = it }
                }
                val variantUrl = meta.resolvedPlaylistUrl.ifBlank { meta.streamUrl }
                val variantText = getPlaylistBytes(slotKey, variantUrl)?.toString(Charsets.UTF_8)
                    ?: getPlaylistBytes(slotKey, meta.streamUrl)?.toString(Charsets.UTF_8)
                val audioText = meta.audioPlaylistUrl?.let { getPlaylistBytes(slotKey, it)?.toString(Charsets.UTF_8) }

                PreBufferExportResult(
                    hasReusableData = copiedByIndex.isNotEmpty(),
                    isFullyPreBuffered = meta.isComplete &&
                        meta.segmentUrls.isNotEmpty() &&
                        copiedByIndex.size >= meta.segmentUrls.size,
                    exportedSegmentsByUrl = copiedByUrl,
                    exportedSegmentsByIndex = copiedByIndex,
                    exportedAudioSegmentsByIndex = copiedAudioByIndex,
                    exportedInitFile = exportedInit,
                    cachedPlaylistText = variantText,
                    cachedPlaylistBaseUrl = variantUrl,
                    cachedAudioPlaylistText = audioText,
                    cachedAudioPlaylistBaseUrl = meta.audioPlaylistUrl,
                    cachedKeysByUrl = exportedKeys,
                )
            } else {
                val sortedBlocks = meta.mp4CompletedBlocks.sorted()
                if (sortedBlocks.isEmpty() || 0 !in meta.mp4CompletedBlocks) return PreBufferExportResult()
                var contiguousEnd = -1
                for (blk in sortedBlocks) {
                    if (blk == contiguousEnd + 1) contiguousEnd = blk else break
                }
                if (contiguousEnd < 0) return PreBufferExportResult()
                val dst = File(targetDir, "video.mp4.part")
                val buf = ByteArray(IO_BUFFER_BYTES)
                FileOutputStream(dst, false).use { out ->
                    for (blk in 0..contiguousEnd) {
                        val src = mp4BlockFile(entry.dir, blk)
                        if (!src.exists()) break
                        src.inputStream().use { input ->
                            while (true) {
                                val n = input.read(buf)
                                if (n <= 0) break
                                out.write(buf, 0, n)
                            }
                        }
                    }
                }
                val expectedBlocks = if (meta.mp4TotalBytes > 0L && meta.mp4BlockSize > 0) {
                    ((meta.mp4TotalBytes + meta.mp4BlockSize - 1L) / meta.mp4BlockSize).toInt()
                } else {
                    0
                }
                val fullyCached = meta.isComplete && expectedBlocks > 0 && contiguousEnd + 1 >= expectedBlocks
                PreBufferExportResult(
                    hasReusableData = dst.exists() && dst.length() > 0L,
                    isFullyPreBuffered = fullyCached,
                    exportedMp4PartFile = dst,
                    mp4TotalBytes = meta.mp4TotalBytes,
                )
            }
        }
    }

    private fun streamToFileAtomic(
        entry: DiskSlotEntry,
        dst: File,
        input: InputStream,
        maxBytes: Long,
    ): Long {
        val tmp = File(dst.parentFile, "${dst.name}.tmp")
        var written = 0L
        val buf = ByteArray(IO_BUFFER_BYTES)
        val ok = runCatching {
            FileOutputStream(tmp, false).use { out ->
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    if (written + read > maxBytes) error("Segment exceeds maxBytes=$maxBytes")
                    out.write(buf, 0, read)
                    written += read
                }
            }
            written > 0L
        }.getOrElse {
            tmp.delete()
            return -1L
        }
        if (!ok) {
            tmp.delete()
            return -1L
        }
        synchronized(entry.writeLock) {
            val prevLen = if (dst.exists()) dst.length() else 0L
            if (!tmp.renameTo(dst)) {
                tmp.copyTo(dst, overwrite = true)
                tmp.delete()
            }
            entry.diskBytes.addAndGet(dst.length() - prevLen)
        }
        return written
    }

    private fun writeAtomicFile(dst: File, bytes: ByteArray, sizeCounter: AtomicLong) {
        val tmp = File(dst.parentFile, "${dst.name}.tmp")
        val prevLen = if (dst.exists()) dst.length() else 0L
        FileOutputStream(tmp, false).use { it.write(bytes) }
        if (!tmp.renameTo(dst)) {
            tmp.copyTo(dst, overwrite = true)
            tmp.delete()
        }
        sizeCounter.addAndGet(dst.length() - prevLen)
    }

    private fun persistMetaLocked(dir: File, meta: PreBufferSlotMeta) {
        val metaFile = File(dir, META_FILE_NAME)
        val tmp = File(dir, "$META_FILE_NAME.tmp")
        runCatching {
            tmp.writeText(json.encodeToString(meta), Charsets.UTF_8)
            if (!tmp.renameTo(metaFile)) {
                tmp.copyTo(metaFile, overwrite = true)
                tmp.delete()
            }
        }.onFailure { tmp.delete() }
    }

    private fun segmentFile(dir: File, index: Int, isAudio: Boolean): File {
        val prefix = if (isAudio) "aseg_" else "seg_"
        return File(dir, "$prefix${index.toString().padStart(SEGMENT_PAD_WIDTH, '0')}.bin")
    }

    private fun mp4BlockFile(dir: File, blockIndex: Int): File =
        File(dir, "mp4_blk_${blockIndex.toString().padStart(SEGMENT_PAD_WIDTH, '0')}.bin")

    private fun computeDirSizeBytes(dir: File): Long =
        dir.walkTopDown().filter { it.isFile && !it.name.endsWith(".tmp") }.sumOf { it.length() }

    private fun sanitizeSlotName(raw: String): String =
        raw.replace(Regex("""[^a-zA-Z0-9._-]"""), "_")
}
