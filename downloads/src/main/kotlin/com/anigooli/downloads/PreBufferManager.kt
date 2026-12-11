package com.anigooli.downloads

import android.app.ActivityManager
import android.content.Context
import android.net.Uri
import android.os.StatFs
import androidx.media3.common.C
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.FileDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.okhttp.OkHttpDataSource
import com.anigooli.core.logging.AppLog
import com.anigooli.core.logging.MemoryTelemetry
import com.anigooli.streaming.StreamSource
import com.imashnake.animite.api.preferences.PreferencesRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "PreBufferManager"
private const val PREBUFFER_DIR_NAME = "prebuffer"
private const val BYTES_PER_MB = 1024L * 1024L
private const val DEFAULT_SAFETY_RESERVE_MB = 500L
private const val MIN_RAM_BUFFER_MB = 16
private const val MAX_RAM_BUFFER_MB = 48
private const val RAM_FRACTION_DIVISOR = 8
private const val MP4_BLOCK_BYTES = 2 * 1024 * 1024
private const val MAX_SINGLE_AUDIO_BYTES = 64L * 1024L * 1024L
private const val EST_HLS_SEGMENT_BYTES = 2L * 1024L * 1024L
private const val DIGEST_PREFIX_HEX = 24
private const val DEFAULT_CAP_MB = 1024
private const val HTTP_OK = 200
private const val HTTP_PARTIAL = 206
private const val MAX_RETRY_ATTEMPTS = 3
private const val RETRY_DELAY_MS = 1_500L
private const val MAX_CONSECUTIVE_FAILURES = 2
private const val PERCENT_MAX = 100
private const val SEEK_REPRIORITIZE_BEHIND = 1
private const val SEEK_REPRIORITIZE_AHEAD = 3
private const val SEGMENT_IO_CHUNK = 32 * 1024
private const val FALLBACK_DISK_MULTIPLIER = 2L
private const val HEADER_REFERER = "Referer"
private const val HEADER_ORIGIN = "Origin"

/** Pure policy helpers for pre-buffer sizing, RAM buffer bounds, and deterministic slot keying. */
object PreBufferPolicy {

    /** User-configurable temporary pre-buffer sizes in megabytes (500 MB up to 4 GB max). */
    val supportedOptionsMb: List<Int> = listOf(500, 1024, 1536, 2048, 3072, 4096)

    /** Formats a megabyte option into a readable UI label. */
    fun formatMbLabel(mb: Int): String = when {
        mb < DEFAULT_CAP_MB -> "$mb MB"
        mb % DEFAULT_CAP_MB == 0 -> "${mb / DEFAULT_CAP_MB} GB"
        else -> "${mb / DEFAULT_CAP_MB.toFloat()} GB"
    }

    /** Clamps the user's configured pre-buffer cap against available space leaving a safety reserve. */
    fun computeEffectiveCapBytes(
        configuredMb: Int,
        availableBytes: Long,
        safetyReserveBytes: Long = DEFAULT_SAFETY_RESERVE_MB * BYTES_PER_MB,
    ): Long {
        val clampedMb = configuredMb.coerceIn(supportedOptionsMb.first(), supportedOptionsMb.last())
        val requestedBytes = clampedMb.toLong() * BYTES_PER_MB
        val usable = (availableBytes - safetyReserveBytes).coerceAtLeast(0L)
        return minOf(requestedBytes, usable)
    }

    /** Computes conservative ExoPlayer internal heap buffer size (`16..48 MB`) from device memory class. */
    fun computeSafeRamBufferMb(memoryClassMb: Int): Int {
        return (memoryClassMb / RAM_FRACTION_DIVISOR).coerceIn(MIN_RAM_BUFFER_MB, MAX_RAM_BUFFER_MB)
    }

    /** Builds a deterministic key for a single episode + quality + audio stream slot. */
    fun slotKey(
        anilistId: Int,
        episode: String,
        qualityLabel: String,
        audioTrack: String,
    ): String {
        val raw = "${anilistId}_${episode}_${qualityLabel}_${audioTrack}"
        return raw.replace(Regex("""[^a-zA-Z0-9._-]"""), "_")
    }

    /** Computes a short SHA-256 hash key for a URL or playlist filename. */
    fun urlHash(url: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(url.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }.take(DIGEST_PREFIX_HEX)
    }

    /** Matches stream URLs ignoring rotating query tokens/timestamps. */
    fun isSameStream(firstUrl: String, secondUrl: String): Boolean {
        if (firstUrl == secondUrl) return true
        val a = firstUrl.substringBefore('?')
        val b = secondUrl.substringBefore('?')
        return a.isNotEmpty() && a == b
    }
}

/** Live pre-buffer progress and seek-bar range coverage exposed to the video player UI. */
data class PreBufferState(
    /** Key of the active pre-buffered episode slot, or null when idle. */
    val activeSlotKey: String? = null,
    /** Total bytes held on temporary cache disk for the active pre-buffer slot so far. */
    val bufferedBytes: Long = 0L,
    /** Effective max pre-buffer cap in bytes for the active episode. */
    val capBytes: Long = 0L,
    /** Estimated total video bytes if known, else 0. */
    val estimatedTotalBytes: Long = 0L,
    /** Total media playlist duration in ms when declared by `#EXTINF`, else 0. */
    val totalDurationMs: Long = 0L,
    /** Fraction from `0f..1f` of overall pre-buffer completion. */
    val progressFraction: Float = 0f,
    /** True when the entire video has been pre-buffered and verified on disk. */
    val isComplete: Boolean = false,
    /** Normalized `[0f..1f]` timeline ranges cached for rendering on the player seek bar. */
    val bufferedRanges: List<BufferedRange> = emptyList(),
    /** Display name of the streaming server currently feeding the pre-buffer. */
    val activeSourceServer: String = "",
    /** Whether pre-buffering is currently enabled globally. */
    val isEnabled: Boolean = true,
)

/** Notification emitted when background pre-buffering fails over to a healthy same-quality backup source. */
data class PreBufferFailoverEvent(
    /** Active slot key experiencing failover. */
    val slotKey: String,
    /** Healthy same-quality backup source taking over. */
    val newSource: StreamSource,
    /** Human-readable failover reason. */
    val reason: String,
)

/** Cached episode launch descriptor returned when an episode is already pre-buffered for instant playback. */
data class CachedEpisodeLaunch(
    /** Slot key on temporary cache disk. */
    val slotKey: String,
    /** Reconstructed [StreamSource] pointing to the cached stream. */
    val source: StreamSource,
    /** True when 100% of the episode is verified on disk. */
    val isComplete: Boolean,
    /** Underlying slot metadata. */
    val meta: PreBufferSlotMeta,
) {
    /** Returns true when cached data covers [positionMs] (ready for zero-network playback). */
    fun coversPosition(positionMs: Long): Boolean {
        if (isComplete) return true
        if (!meta.isHls) {
            if (0 !in meta.mp4CompletedBlocks) return false
            if (positionMs <= 0L || meta.totalDurationMs <= 0L || meta.mp4TotalBytes <= 0L) return true
            val frac = (positionMs.toDouble() / meta.totalDurationMs.toDouble()).coerceIn(0.0, 1.0)
            val bytePos = (frac * meta.mp4TotalBytes).toLong()
            val blk = (bytePos / meta.mp4BlockSize.coerceAtLeast(1)).toInt()
            return blk in meta.mp4CompletedBlocks
        }
        if (meta.segmentUrls.isEmpty()) return false
        val targetIdx = HlsPlaylistParser.findSegmentIndexForPosition(
            startTimesMs = meta.segmentStartTimesMs,
            durationsMs = meta.segmentDurationsMs,
            positionMs = positionMs,
            totalSegmentCount = meta.segmentUrls.size,
        )
        return targetIdx in meta.completedSegmentIndices
    }
}

/** Lightweight summary of a cached episode for offline fallback listing on the Anime page. */
data class CachedEpisodeSummary(
    /** Episode identifier string. */
    val episode: String,
    /** Audio track name (`JAPANESE` or `ENGLISH_DUB`). */
    val audioTrack: String,
    /** Cached quality label (e.g. `1080p`). */
    val qualityLabel: String,
    /** True when 100% pre-buffered. */
    val isComplete: Boolean,
)

/** Result returned when exporting pre-buffered segments/bytes to a permanent download directory. */
data class PreBufferExportResult(
    /** True if any reusable pre-buffered data existed for the requested slot. */
    val hasReusableData: Boolean = false,
    /** True when 100% of the video was already pre-buffered. */
    val isFullyPreBuffered: Boolean = false,
    /** Map from remote segment URL -> copied local segment file inside download working dir. */
    val exportedSegmentsByUrl: Map<String, File> = emptyMap(),
    /** Map from 0-based segment index -> copied local segment file inside download working dir. */
    val exportedSegmentsByIndex: Map<Int, File> = emptyMap(),
    /** Map from 0-based separate audio segment index -> copied local audio file. */
    val exportedAudioSegmentsByIndex: Map<Int, File> = emptyMap(),
    /** Exported HLS `#EXT-X-MAP` init segment file if present. */
    val exportedInitFile: File? = null,
    /** Cached media playlist text if present. */
    val cachedPlaylistText: String? = null,
    /** Base URL corresponding to [cachedPlaylistText]. */
    val cachedPlaylistBaseUrl: String? = null,
    /** Cached separate audio media playlist text if present. */
    val cachedAudioPlaylistText: String? = null,
    /** Base URL corresponding to [cachedAudioPlaylistText]. */
    val cachedAudioPlaylistBaseUrl: String? = null,
    /** Cached AES-128 key payloads keyed by key URL. */
    val cachedKeysByUrl: Map<String, ByteArray> = emptyMap(),
    /** Copied MP4 prefix file inside download working dir if direct MP4 pre-buffer existed. */
    val exportedMp4PartFile: File? = null,
    /** Total MP4 length hint if known. */
    val mp4TotalBytes: Long = 0L,
)

/**
 * Singleton manager providing zero-heap disk-backed temporary pre-buffering (`500 MB` .. `4 GB`),
 * seek-aware forward prefetching, multi-source same-quality failover, LRU + behind-playhead trimming,
 * instant Media3 [DataSource] serving, and unified download handoff.
 */
@Singleton
@Suppress("TooManyFunctions", "LargeClass")
class PreBufferManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val okHttpClient: OkHttpClient,
    private val preferencesRepository: PreferencesRepository,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val slotMutex = Mutex()
    private val preBufferRoot = File(context.cacheDir, PREBUFFER_DIR_NAME)
    private val store = DiskPreBufferStore(preBufferRoot)

    private val _state = MutableStateFlow(PreBufferState())
    /** Observable pre-buffer progress and seek-bar ranges for the active video. */
    val state: StateFlow<PreBufferState> = _state.asStateFlow()

    private val _cacheSizeBytes = MutableStateFlow(store.totalSizeBytes())
    /** Observable total bytes currently occupied by the temporary pre-buffer cache. */
    val cacheSizeBytes: StateFlow<Long> = _cacheSizeBytes.asStateFlow()

    private val _failoverSuggestion = MutableSharedFlow<PreBufferFailoverEvent>(extraBufferCapacity = 4)
    /** Emits when pre-buffering transparently switches to a healthy same-quality backup source. */
    val failoverSuggestion: SharedFlow<PreBufferFailoverEvent> = _failoverSuggestion.asSharedFlow()

    private var activeJob: Job? = null
    private var activeJobSlotKey: String? = null
    private var activeJobStreamUrl: String? = null
    private var activeJobSource: StreamSource? = null
    private var activeJobBackups: List<StreamSource> = emptyList()

    @Volatile
    private var activeSlotKey: String? = null

    @Volatile
    private var playheadPositionMs: Long = 0L

    @Volatile
    private var currentFetchSegmentIdx: Int = -1

    @Volatile
    private var currentPlaylistDurationMs: Long = 0L

    @Volatile
    private var currentSegmentStartTimes: List<Long> = emptyList()

    @Volatile
    private var currentSegmentDurations: List<Long> = emptyList()

    private val seekRevision = AtomicLong(0L)

    /** Returns conservative ExoPlayer internal heap ring-buffer size (`16..48 MB`). */
    fun recommendedRamBufferMb(): Int {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val memoryClass = am?.memoryClass ?: MIN_RAM_BUFFER_MB
        return PreBufferPolicy.computeSafeRamBufferMb(memoryClass)
    }

    /** Returns current temporary pre-buffer disk cache usage in bytes. */
    fun getCacheSizeBytes(): Long = store.totalSizeBytes().also { _cacheSizeBytes.value = it }

    /** Refreshes [cacheSizeBytes] from the disk store. */
    fun refreshCacheSize() {
        _cacheSizeBytes.value = store.totalSizeBytes()
    }

    /** Returns true when [slotKey] currently has playable pre-buffered segments/blocks on disk. */
    fun hasCachedDataForSlot(slotKey: String?): Boolean {
        if (slotKey.isNullOrBlank()) return false
        return store.hasReusableCache(slotKey) != null
    }

    /** Returns true when [slotKey] is 100% pre-buffered and verified on disk. */
    fun isSlotComplete(slotKey: String?): Boolean {
        if (slotKey.isNullOrBlank()) return false
        return store.hasVerifiedCompleteCache(slotKey) != null
    }

    /** Returns a cached [StreamSource] for [anilistId] + [episode] matching [preferredAudioName] if reusable cache exists on disk. */
    fun findCachedSourceForEpisode(
        anilistId: Int,
        episode: String,
        preferredAudioName: String? = null,
    ): StreamSource? {
        val (_, meta) = store.findCachedSlot(
            anilistId = anilistId,
            episode = episode,
            preferredAudio = preferredAudioName,
            requireAudioMatch = preferredAudioName != null,
        ) ?: return null
        return buildSourceFromMeta(meta, fallback = null)
    }

    /**
     * Finds the best cached slot for launching [anilistId] + [episode] immediately without network calls,
     * strictly matching [preferredAudioName] when provided and preferring [preferredQuality].
     */
    fun findCachedSlotForLaunch(
        anilistId: Int,
        episode: String,
        preferredQuality: String? = null,
        preferredAudioName: String? = null,
    ): CachedEpisodeLaunch? {
        val (key, meta) = store.findCachedSlot(
            anilistId = anilistId,
            episode = episode,
            preferredAudio = preferredAudioName,
            preferredQuality = preferredQuality,
            requireAudioMatch = preferredAudioName != null,
        ) ?: return null
        return CachedEpisodeLaunch(
            slotKey = key,
            source = buildSourceFromMeta(meta, fallback = null),
            isComplete = store.hasVerifiedCompleteCache(key) != null,
            meta = meta,
        )
    }

    /** Lists all episodes for [anilistId] currently playable from the temporary pre-buffer cache. */
    fun getCachedEpisodesForAnime(anilistId: Int): List<CachedEpisodeSummary> {
        return store.getCachedEpisodesForAnime(anilistId)
            .filter { it.episode.isNotBlank() }
            .map { meta ->
                CachedEpisodeSummary(
                    episode = meta.episode,
                    audioTrack = meta.audioTrack,
                    qualityLabel = meta.qualityLabel,
                    isComplete = meta.isComplete,
                )
            }
    }

    /**
     * If [slotKey] already has a verified 100% or reusable partial cache for the same stream
     * (or matching [slotKey]), returns a [StreamSource] keeping the cached URL or fresh URL cleanly.
     */
    fun resolveReusableSource(slotKey: String, freshSource: StreamSource): StreamSource {
        store.hasVerifiedCompleteCache(slotKey)?.let { meta ->
            store.touchSlot(slotKey)
            AppLog.i(TAG, "Reusing complete cached slot $slotKey (zero network needed)")
            return buildSourceFromMeta(meta, fallback = freshSource)
        }
        store.hasReusableCache(slotKey)?.let { meta ->
            if (PreBufferPolicy.isSameStream(meta.streamUrl, freshSource.url)) {
                store.touchSlot(slotKey)
                AppLog.i(TAG, "Reusing partial cached slot $slotKey")
                return buildSourceFromMeta(meta, fallback = freshSource)
            }
        }
        return freshSource
    }

    private fun buildSourceFromMeta(meta: PreBufferSlotMeta, fallback: StreamSource?): StreamSource {
        return StreamSource(
            qualityLabel = meta.qualityLabel.ifBlank { fallback?.qualityLabel ?: "Cached" },
            height = if (meta.height > 0) meta.height else (fallback?.height ?: 0),
            serverName = meta.serverName.ifBlank { fallback?.serverName ?: "Pre-buffered" },
            url = meta.streamUrl,
            referer = meta.referer.ifBlank { fallback?.referer.orEmpty() },
            origin = meta.origin.ifBlank { fallback?.origin.orEmpty() },
            isHls = meta.isHls,
            subtitleUrl = fallback?.subtitleUrl ?: meta.subtitleUrl,
            audioUrl = fallback?.audioUrl ?: meta.audioUrl,
        )
    }

    /** Cancels active pre-buffering and immediately deletes all temporary pre-buffer files. */
    fun clearCache() {
        scope.launch { clearCacheSuspend() }
    }

    /** Suspends until active pre-buffering stops and all temporary pre-buffer files are deleted. */
    suspend fun clearCacheSuspend() {
        slotMutex.withLock {
            activeJob?.cancelAndJoin()
            activeJob = null
            activeJobSlotKey = null
            activeJobStreamUrl = null
            activeJobSource = null
            activeJobBackups = emptyList()
            activeSlotKey = null
            store.evictAllExcept(null)
            _cacheSizeBytes.value = 0L
            val enabled = preferencesRepository.preBufferEnabled.firstOrNull() != false
            _state.value = PreBufferState(isEnabled = enabled)
            AppLog.i(TAG, "Pre-buffer disk cache cleared")
        }
    }

    /** Stops any active background pre-buffering without discarding cached slots (used for local offline playback). */
    fun stopActivePreBuffer() {
        activeSlotKey = null
        scope.launch {
            slotMutex.withLock {
                activeJob?.cancelAndJoin()
                activeJob = null
                activeJobSlotKey = null
                activeJobStreamUrl = null
                activeJobSource = null
                activeJobBackups = emptyList()
                _state.value = PreBufferState()
            }
        }
    }

    /**
     * Notifies the pre-buffer engine of the user's current or seeked playback timestamp.
     * Immediately reprioritizes segment fetching forward from [positionMs] when jumping out of range,
     * and restarts prefetching if seeking backward into an uncached prefix.
     */
    fun updatePlaybackPosition(slotKey: String, positionMs: Long) {
        if (slotKey != activeSlotKey) return
        val clampedMs = positionMs.coerceAtLeast(0L)
        playheadPositionMs = clampedMs

        val startTimes = currentSegmentStartTimes
        val durations = currentSegmentDurations
        val targetIdx = HlsPlaylistParser.findSegmentIndexForPosition(
            startTimesMs = startTimes,
            durationsMs = durations,
            positionMs = clampedMs,
            totalSegmentCount = startTimes.size,
        )
        val cursor = currentFetchSegmentIdx
        val jumpedOutsideWindow = startTimes.isNotEmpty() &&
            cursor >= 0 &&
            (targetIdx < cursor - SEEK_REPRIORITIZE_BEHIND || targetIdx > cursor + SEEK_REPRIORITIZE_AHEAD)

        if (jumpedOutsideWindow || (startTimes.isEmpty() && activeJob?.isActive == true)) {
            seekRevision.incrementAndGet()
            AppLog.i(TAG, "Seek reprioritized pre-buffer $slotKey -> ${clampedMs}ms (seg=$targetIdx)")
        }

        val currentSource = activeJobSource
        val isMissingAtPos = !store.hasCacheCoveringPosition(slotKey, clampedMs)
        if (isMissingAtPos && currentSource != null && activeJob?.isActive != true) {
            startPreBuffer(
                slotKey = slotKey,
                source = currentSource,
                startPositionMs = clampedMs,
                backupSources = activeJobBackups,
            )
        }
    }

    /**
     * Starts seek-aware temporary disk pre-buffering of [source] under [slotKey] starting from
     * [startPositionMs] forward to the end of the episode. Does not backfill `0:00..startPositionMs`.
     */
    @Suppress("LongMethod")
    fun startPreBuffer(
        slotKey: String,
        source: StreamSource,
        startPositionMs: Long = 0L,
        backupSources: List<StreamSource> = emptyList(),
        anilistId: Int = 0,
        episode: String = "",
        audioTrack: String = "",
    ) {
        activeSlotKey = slotKey
        playheadPositionMs = startPositionMs.coerceAtLeast(0L)
        scope.launch {
            slotMutex.withLock {
                val enabled = preferencesRepository.preBufferEnabled.firstOrNull() != false
                if (!enabled) {
                    activeJob?.cancelAndJoin()
                    activeJob = null
                    activeJobSlotKey = null
                    activeJobStreamUrl = null
                    activeJobSource = null
                    _state.value = PreBufferState(activeSlotKey = slotKey, isEnabled = false)
                    return@withLock
                }

                if (activeJobSlotKey == slotKey &&
                    activeJobStreamUrl == source.url &&
                    activeJob?.isActive == true
                ) {
                    store.touchSlot(slotKey)
                    updatePlaybackPosition(slotKey, startPositionMs)
                    return@withLock
                }
                activeJob?.cancelAndJoin()
                store.touchSlot(slotKey)
                activeSlotKey = slotKey
                activeJobSlotKey = slotKey
                activeJobStreamUrl = source.url
                activeJobSource = source
                activeJobBackups = backupSources

                val capBytes = computeEffectiveDiskCapBytes(ignoreUserCap = false)
                val existingMeta = store.readMeta(slotKey)
                val verifiedComplete = store.hasVerifiedCompleteCache(slotKey) != null
                publishMetaState(slotKey, existingMeta, capBytes, verifiedComplete)

                if (verifiedComplete) {
                    activeJob = null
                    return@withLock
                }

                val parsedSlotInfo = parseSlotIds(slotKey, anilistId, episode, audioTrack)
                activeJob = scope.launch {
                    runPreBufferWithFailover(
                        slotKey = slotKey,
                        primarySource = source,
                        backupSources = backupSources,
                        capBytes = capBytes,
                        anilistId = parsedSlotInfo.first,
                        episode = parsedSlotInfo.second,
                        audioTrack = parsedSlotInfo.third,
                    )
                }
            }
        }
    }

    /**
     * Unified pre-buffer-first download completion used by [EpisodeDownloadWorker].
     * Reuses any already-cached segments in [slotKey] (skipping network completely if already 100%),
     * downloads remaining segments from [primarySource], or cleanly switches to an exact same-quality
     * backup source if the primary fails without ever mixing two different video encodes.
     */
    @Suppress("LongMethod", "CyclomaticComplexMethod")
    suspend fun ensureFullSlotPreBuffered(
        slotKey: String,
        primarySource: StreamSource,
        backupSources: List<StreamSource> = emptyList(),
        anilistId: Int = 0,
        episode: String = "",
        audioTrack: String = "",
        onProgress: suspend (completed: Int, total: Int, bytes: Long, percent: Int) -> Unit,
        isCancelled: () -> Boolean,
    ): Result<StreamSource> {
        slotMutex.withLock {
            if (activeJobSlotKey == slotKey) {
                activeJob?.cancelAndJoin()
                activeJob = null
                activeJobSlotKey = null
                activeJobStreamUrl = null
            }
        }

        store.hasVerifiedCompleteCache(slotKey)?.let { meta ->
            val count = if (meta.isHls) meta.segmentUrls.size else meta.mp4CompletedBlocks.size
            val bytes = store.slotSizeBytes(slotKey)
            onProgress(count, count, bytes, PERCENT_MAX)
            AppLog.i(TAG, "Download reusing 100% pre-buffered slot $slotKey ($bytes bytes)")
            return Result.success(buildSourceFromMeta(meta, fallback = primarySource))
        }

        val downloadCap = computeEffectiveDiskCapBytes(ignoreUserCap = true)
        if (downloadCap <= 0L) {
            return Result.failure(IOException("Insufficient device storage space for download"))
        }
        val parsedIds = parseSlotIds(slotKey, anilistId, episode, audioTrack)
        val candidates = (listOf(primarySource) + backupSources).distinctBy { it.url }

        var lastError: Throwable = IOException("Unable to pre-buffer download from any source")
        for ((idx, candidate) in candidates.withIndex()) {
            if (isCancelled()) return Result.failure(CancellationException("Download cancelled"))
            if (idx > 0) {
                AppLog.w(
                    TAG,
                    "Download switching to clean same-quality backup source: ${candidate.serverName} (${candidate.qualityLabel})",
                )
                val existing = store.readMeta(slotKey)
                if (existing != null && !PreBufferPolicy.isSameStream(existing.streamUrl, candidate.url)) {
                    // Never mix segments from two different encodes into one downloaded file.
                    store.clearSlot(slotKey)
                }
            }
            val result = runCatching {
                if (candidate.isHls) {
                    completeAllHlsSegments(
                        slotKey = slotKey,
                        source = candidate,
                        capBytes = downloadCap,
                        anilistId = parsedIds.first,
                        episode = parsedIds.second,
                        audioTrack = parsedIds.third,
                        onProgress = onProgress,
                        isCancelled = isCancelled,
                    )
                } else {
                    completeAllMp4Blocks(
                        slotKey = slotKey,
                        source = candidate,
                        capBytes = downloadCap,
                        anilistId = parsedIds.first,
                        episode = parsedIds.second,
                        audioTrack = parsedIds.third,
                        onProgress = onProgress,
                        isCancelled = isCancelled,
                    )
                }
            }
            result.onSuccess {
                _cacheSizeBytes.value = store.totalSizeBytes()
                return Result.success(candidate)
            }.onFailure { err ->
                if (err is CancellationException) throw err
                lastError = err
                AppLog.w(TAG, "Download pre-buffer attempt failed on ${candidate.serverName}: ${err.message}")
            }
        }
        return Result.failure(lastError)
    }

    private suspend fun runPreBufferWithFailover(
        slotKey: String,
        primarySource: StreamSource,
        backupSources: List<StreamSource>,
        capBytes: Long,
        anilistId: Int,
        episode: String,
        audioTrack: String,
    ) {
        val candidates = (listOf(primarySource) + backupSources).distinctBy { it.url }
        for ((index, candidate) in candidates.withIndex()) {
            if (!currentCoroutineContext().isActive) break
            if (preferencesRepository.preBufferEnabled.firstOrNull() == false) {
                _state.value = PreBufferState(activeSlotKey = slotKey, isEnabled = false)
                break
            }
            val onBackupActivated: (() -> Unit)? = if (index > 0) {
                {
                    AppLog.w(
                        TAG,
                        "Pre-buffer failover for $slotKey -> ${candidate.serverName} (${candidate.qualityLabel}) " +
                            MemoryTelemetry.formatMemorySummary(context, store.totalSizeBytes()),
                    )
                    activeJobSource = candidate
                    activeJobStreamUrl = candidate.url
                    _failoverSuggestion.tryEmit(
                        PreBufferFailoverEvent(
                            slotKey = slotKey,
                            newSource = candidate,
                            reason = "Primary pre-buffer source stalled or failed",
                        ),
                    )
                }
            } else {
                null
            }

            val outcome = runCatching {
                if (candidate.isHls) {
                    prefetchHlsForward(
                        slotKey = slotKey,
                        source = candidate,
                        capBytes = capBytes,
                        anilistId = anilistId,
                        episode = episode,
                        audioTrack = audioTrack,
                        onBackupActivated = onBackupActivated,
                    )
                } else {
                    prefetchMp4Forward(
                        slotKey = slotKey,
                        source = candidate,
                        capBytes = capBytes,
                        anilistId = anilistId,
                        episode = episode,
                        audioTrack = audioTrack,
                        onBackupActivated = onBackupActivated,
                    )
                }
            }
            if (outcome.isSuccess) {
                val finishedCleanly = outcome.getOrDefault(false)
                if (finishedCleanly || !currentCoroutineContext().isActive) break
            } else {
                val err = outcome.exceptionOrNull()
                if (err is CancellationException) throw err
                AppLog.w(TAG, "Pre-buffer candidate ${candidate.serverName} ended for $slotKey: ${err?.message}")
            }
        }
    }

    @Suppress("LongMethod", "CyclomaticComplexMethod", "LongParameterList")
    private suspend fun prefetchHlsForward(
        slotKey: String,
        source: StreamSource,
        capBytes: Long,
        anilistId: Int,
        episode: String,
        audioTrack: String,
        onBackupActivated: (() -> Unit)? = null,
    ): Boolean {
        if (capBytes <= 0L) return false
        val prepared = prepareHlsSlot(
            slotKey = slotKey,
            source = source,
            capBytes = capBytes,
            anilistId = anilistId,
            episode = episode,
            audioTrack = audioTrack,
            onBackupActivated = onBackupActivated,
        ) ?: return false
        var meta = prepared.meta
        currentPlaylistDurationMs = meta.totalDurationMs
        currentSegmentStartTimes = meta.segmentStartTimesMs
        currentSegmentDurations = meta.segmentDurationsMs

        val totalCount = meta.segmentUrls.size
        val completed = meta.completedSegmentIndices.toMutableSet()
        emitHlsState(slotKey, capBytes, meta)
        if (completed.size >= totalCount) return true

        val audioSegs = meta.audioSegmentUrls
        val completedAudio = meta.completedAudioSegmentIndices.toMutableSet()
        var cursor = HlsPlaylistParser.findSegmentIndexForPosition(
            startTimesMs = meta.segmentStartTimesMs,
            durationsMs = meta.segmentDurationsMs,
            positionMs = playheadPositionMs,
            totalSegmentCount = totalCount,
        )
        var observedRev = seekRevision.get()
        var consecutiveFailures = 0

        AppLog.i(
            TAG,
            "HLS forward pre-buffer start slot=$slotKey from seg=$cursor/$totalCount at ${playheadPositionMs}ms " +
                "(cached=${completed.size}, cap=${capBytes / BYTES_PER_MB}MB)",
        )

        while (currentCoroutineContext().isActive && cursor < totalCount) {
            if (preferencesRepository.preBufferEnabled.firstOrNull() == false) {
                _state.value = PreBufferState(activeSlotKey = slotKey, isEnabled = false)
                return true
            }
            val latestRev = seekRevision.get()
            if (latestRev != observedRev) {
                observedRev = latestRev
                cursor = HlsPlaylistParser.findSegmentIndexForPosition(
                    startTimesMs = meta.segmentStartTimesMs,
                    durationsMs = meta.segmentDurationsMs,
                    positionMs = playheadPositionMs,
                    totalSegmentCount = totalCount,
                )
            }
            currentFetchSegmentIdx = cursor

            if (cursor !in completed || store.getSegmentFileByIndex(slotKey, cursor) == null) {
                val playheadIdx = HlsPlaylistParser.findSegmentIndexForPosition(
                    startTimesMs = meta.segmentStartTimesMs,
                    durationsMs = meta.segmentDurationsMs,
                    positionMs = playheadPositionMs,
                    totalSegmentCount = totalCount,
                )
                if (!store.ensureBudgetForIncoming(slotKey, EST_HLS_SEGMENT_BYTES, capBytes, playheadIdx)) {
                    AppLog.w(TAG, "Pre-buffer cap reached for $slotKey at seg=$cursor")
                    return true
                }
                val segUrl = meta.segmentUrls[cursor]
                val written = downloadSegmentToDiskWithRetry(
                    slotKey = slotKey,
                    segmentIndex = cursor,
                    url = segUrl,
                    referer = source.referer,
                    origin = source.origin,
                    isAudio = false,
                )
                if (written <= 0L) {
                    consecutiveFailures++
                    if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
                        return false
                    }
                    cursor++
                    continue
                }
                consecutiveFailures = 0
                completed.add(cursor)
            }

            if (audioSegs.isNotEmpty()) {
                val startAudioIdx = ((cursor.toLong() * audioSegs.size) / totalCount)
                    .toInt()
                    .coerceIn(0, audioSegs.lastIndex)
                val endAudioIdx = if (cursor == totalCount - 1) {
                    audioSegs.lastIndex
                } else {
                    (((cursor + 1).toLong() * audioSegs.size) / totalCount - 1L)
                        .toInt()
                        .coerceIn(startAudioIdx, audioSegs.lastIndex)
                }
                for (audioIdx in startAudioIdx..endAudioIdx) {
                    if (audioIdx !in completedAudio || store.getSegmentFileByIndex(slotKey, audioIdx, isAudio = true) == null) {
                        val aWritten = downloadSegmentToDiskWithRetry(
                            slotKey = slotKey,
                            segmentIndex = audioIdx,
                            url = audioSegs[audioIdx],
                            referer = source.referer,
                            origin = source.origin,
                            isAudio = true,
                        )
                        if (aWritten > 0L) completedAudio.add(audioIdx)
                    }
                }
            }

            val audioDone = audioSegs.isEmpty() || completedAudio.size >= audioSegs.size
            val isAllDone = completed.size >= totalCount && audioDone
            meta = meta.copy(
                completedSegmentIndices = completed.toSet(),
                completedAudioSegmentIndices = completedAudio.toSet(),
                isComplete = isAllDone,
            )
            store.writeMeta(slotKey, meta)
            emitHlsState(slotKey, capBytes, meta)
            cursor++
        }

        // Handle backward seek triggered right as forward cursor hit the end.
        if (currentCoroutineContext().isActive && seekRevision.get() != observedRev) {
            return prefetchHlsForward(slotKey, source, capBytes, anilistId, episode, audioTrack)
        }
        return true
    }

    @Suppress("LongMethod", "LongParameterList")
    private suspend fun completeAllHlsSegments(
        slotKey: String,
        source: StreamSource,
        capBytes: Long,
        anilistId: Int,
        episode: String,
        audioTrack: String,
        onProgress: suspend (completed: Int, total: Int, bytes: Long, percent: Int) -> Unit,
        isCancelled: () -> Boolean,
    ) {
        val prepared = prepareHlsSlot(slotKey, source, capBytes, anilistId, episode, audioTrack)
            ?: error("Unable to fetch HLS playlist for download")
        var meta = prepared.meta
        val totalCount = meta.segmentUrls.size
        val completed = meta.completedSegmentIndices.toMutableSet()
        val audioSegs = meta.audioSegmentUrls
        val completedAudio = meta.completedAudioSegmentIndices.toMutableSet()

        for (idx in 0 until totalCount) {
            if (isCancelled() || !currentCoroutineContext().isActive) {
                throw CancellationException("Download cancelled")
            }
            if (idx !in completed || store.getSegmentFileByIndex(slotKey, idx) == null) {
                if (!store.ensureBudgetForIncoming(slotKey, EST_HLS_SEGMENT_BYTES, capBytes, 0)) {
                    error("Insufficient disk space during download pre-buffer")
                }
                val written = downloadSegmentToDiskWithRetry(
                    slotKey = slotKey,
                    segmentIndex = idx,
                    url = meta.segmentUrls[idx],
                    referer = source.referer,
                    origin = source.origin,
                    isAudio = false,
                )
                if (written <= 0L) error("Failed downloading segment $idx/${totalCount}")
                completed.add(idx)
            }
            if (audioSegs.isNotEmpty()) {
                val startAudioIdx = ((idx.toLong() * audioSegs.size) / totalCount)
                    .toInt()
                    .coerceIn(0, audioSegs.lastIndex)
                val endAudioIdx = if (idx == totalCount - 1) {
                    audioSegs.lastIndex
                } else {
                    (((idx + 1).toLong() * audioSegs.size) / totalCount - 1L)
                        .toInt()
                        .coerceIn(startAudioIdx, audioSegs.lastIndex)
                }
                for (audioIdx in startAudioIdx..endAudioIdx) {
                    if (audioIdx !in completedAudio || store.getSegmentFileByIndex(slotKey, audioIdx, isAudio = true) == null) {
                        val aWritten = downloadSegmentToDiskWithRetry(
                            slotKey = slotKey,
                            segmentIndex = audioIdx,
                            url = audioSegs[audioIdx],
                            referer = source.referer,
                            origin = source.origin,
                            isAudio = true,
                        )
                        if (aWritten > 0L) completedAudio.add(audioIdx)
                    }
                }
            }
            val audioDone = audioSegs.isEmpty() || completedAudio.size >= audioSegs.size
            val done = completed.size >= totalCount && audioDone
            meta = meta.copy(
                completedSegmentIndices = completed.toSet(),
                completedAudioSegmentIndices = completedAudio.toSet(),
                isComplete = done,
            )
            store.writeMeta(slotKey, meta)
            emitHlsState(slotKey, capBytes, meta)
            val pct = ((completed.size * PERCENT_MAX) / totalCount.coerceAtLeast(1)).coerceIn(0, PERCENT_MAX)
            onProgress(completed.size, totalCount, store.slotSizeBytes(slotKey), pct)
        }
    }

    private data class PreparedHls(val meta: PreBufferSlotMeta)

    @Suppress("LongParameterList", "LongMethod")
    private suspend fun prepareHlsSlot(
        slotKey: String,
        source: StreamSource,
        capBytes: Long,
        anilistId: Int,
        episode: String,
        audioTrack: String,
        onBackupActivated: (() -> Unit)? = null,
    ): PreparedHls? {
        val existing = store.readMeta(slotKey)
        val allowCachedPlaylist = onBackupActivated == null ||
            (existing != null && PreBufferPolicy.isSameStream(existing.streamUrl, source.url))
        val playlistText = fetchString(source.url, source.referer, source.origin)
            ?: (if (allowCachedPlaylist) store.getPlaylistBytes(slotKey, source.url)?.toString(Charsets.UTF_8) else null)
            ?: return null

        var parsed = HlsPlaylistParser.parseMediaPlaylist(playlistText, source.url)
        var resolvedPlaylistUrl = source.url
        var subPlaylistText: String? = null
        if (parsed.isMasterPlaylist && parsed.segmentUrls.isNotEmpty()) {
            resolvedPlaylistUrl = parsed.segmentUrls.first()
            subPlaylistText = fetchString(resolvedPlaylistUrl, source.referer, source.origin)
                ?: (
                    if (allowCachedPlaylist) {
                        store.getPlaylistBytes(slotKey, resolvedPlaylistUrl)?.toString(Charsets.UTF_8)
                    } else {
                        null
                    }
                )
                ?: return null
            parsed = HlsPlaylistParser.parseMediaPlaylist(subPlaylistText, resolvedPlaylistUrl)
        }
        val segmentUrls = parsed.segmentUrls
        if (segmentUrls.isEmpty()) return null

        onBackupActivated?.invoke()
        val canReuseExisting = existing != null && (
            PreBufferPolicy.isSameStream(existing.streamUrl, source.url) ||
                store.canReuseSegmentsForNewPlaylist(existing, segmentUrls.size, parsed.totalDurationMs)
            )
        if (existing != null && !canReuseExisting) {
            store.clearSlot(slotKey)
        }

        store.putPlaylist(
            slotKey = slotKey,
            playlistUrl = source.url,
            bytes = playlistText.toByteArray(Charsets.UTF_8),
            isPrimary = true,
            isVariant = subPlaylistText == null,
        )
        if (subPlaylistText != null && resolvedPlaylistUrl != source.url) {
            store.putPlaylist(
                slotKey = slotKey,
                playlistUrl = resolvedPlaylistUrl,
                bytes = subPlaylistText.toByteArray(Charsets.UTF_8),
                isVariant = true,
            )
        }
        parsed.initSegmentUrl?.let { initUrl ->
            if (store.getInitSegmentFile(slotKey) == null) {
                downloadInitToDiskWithRetry(slotKey, initUrl, source.referer, source.origin)
            }
        }
        cacheHlsKeys(slotKey, parsed.keyUrls, source)
        val (audioPlaylistUrl, audioSegments) = prepareAudioTrackForHls(slotKey, source)

        val validCompleted = if (canReuseExisting && existing != null) {
            existing.completedSegmentIndices.filterTo(HashSet()) { idx ->
                idx in segmentUrls.indices && store.getSegmentFileByIndex(slotKey, idx) != null
            }
        } else {
            HashSet()
        }
        val validAudio = if (canReuseExisting && existing != null && audioSegments.isNotEmpty()) {
            existing.completedAudioSegmentIndices.filterTo(HashSet()) { idx ->
                idx in audioSegments.indices && store.getSegmentFileByIndex(slotKey, idx, isAudio = true) != null
            }
        } else {
            HashSet()
        }

        if (canReuseExisting && existing != null && existing.streamUrl != source.url) {
            AppLog.i(
                TAG,
                "Rebound ${validCompleted.size}/${segmentUrls.size} existing cached segments for $slotKey without duplicating",
            )
        }

        val initReady = parsed.initSegmentUrl == null || store.getInitSegmentFile(slotKey) != null
        val audioReady = audioSegments.isEmpty() || validAudio.size >= audioSegments.size
        val isDone = initReady && validCompleted.size >= segmentUrls.size && audioReady
        val meta = PreBufferSlotMeta(
            anilistId = anilistId.takeIf { it != 0 } ?: existing?.anilistId ?: 0,
            episode = episode.ifBlank { existing?.episode.orEmpty() },
            audioTrack = audioTrack.ifBlank { existing?.audioTrack.orEmpty() },
            streamUrl = source.url,
            resolvedPlaylistUrl = resolvedPlaylistUrl,
            isHls = true,
            segmentUrls = segmentUrls,
            segmentDurationsMs = parsed.segmentDurationsMs,
            segmentStartTimesMs = parsed.segmentStartTimesMs,
            initSegmentUrl = parsed.initSegmentUrl,
            completedSegmentIndices = validCompleted,
            audioPlaylistUrl = audioPlaylistUrl,
            audioSegmentUrls = audioSegments,
            completedAudioSegmentIndices = validAudio,
            keyUrls = parsed.keyUrls,
            isComplete = isDone,
            qualityLabel = source.qualityLabel,
            height = source.height,
            serverName = source.serverName,
            referer = source.referer,
            origin = source.origin,
            subtitleUrl = source.subtitleUrl,
            audioUrl = source.audioUrl,
            totalDurationMs = parsed.totalDurationMs,
        )
        store.writeMeta(slotKey, meta)
        return PreparedHls(meta)
    }

    private suspend fun cacheHlsKeys(slotKey: String, keyUrls: List<String>, source: StreamSource) {
        for (keyUrl in keyUrls) {
            if (store.getKeyBytes(slotKey, keyUrl) != null) continue
            val keyBytes = downloadBytesWithRetry(keyUrl, source.referer, source.origin)
            if (keyBytes != null && keyBytes.isNotEmpty()) {
                store.putKey(slotKey, keyUrl, keyBytes)
            }
        }
    }

    private suspend fun prepareAudioTrackForHls(
        slotKey: String,
        source: StreamSource,
    ): Pair<String?, List<String>> {
        val audioUrl = source.audioUrl?.takeIf { it.isNotBlank() } ?: return (null to emptyList())
        if (audioUrl.substringBefore('?').endsWith(".m3u8", true) || source.isHls) {
            val text = fetchString(audioUrl, source.referer, source.origin)
                ?.also {
                    store.putPlaylist(slotKey, audioUrl, it.toByteArray(Charsets.UTF_8), isAudio = true)
                }
                ?: store.getPlaylistBytes(slotKey, audioUrl)?.toString(Charsets.UTF_8)
                ?: return (audioUrl to emptyList())
            var parsedAudio = HlsPlaylistParser.parseMediaPlaylist(text, audioUrl)
            var resolvedUrl = audioUrl
            if (parsedAudio.isMasterPlaylist && parsedAudio.segmentUrls.isNotEmpty()) {
                resolvedUrl = parsedAudio.segmentUrls.first()
                val subText = fetchString(resolvedUrl, source.referer, source.origin)
                    ?.also {
                        store.putPlaylist(slotKey, resolvedUrl, it.toByteArray(Charsets.UTF_8), isAudio = true)
                    }
                    ?: store.getPlaylistBytes(slotKey, resolvedUrl)?.toString(Charsets.UTF_8)
                    ?: return (resolvedUrl to emptyList())
                parsedAudio = HlsPlaylistParser.parseMediaPlaylist(subText, resolvedUrl)
            }
            cacheHlsKeys(slotKey, parsedAudio.keyUrls, source)
            return resolvedUrl to parsedAudio.segmentUrls
        }
        return (audioUrl to emptyList())
    }

    @Suppress("LongMethod", "CyclomaticComplexMethod", "LongParameterList")
    private suspend fun prefetchMp4Forward(
        slotKey: String,
        source: StreamSource,
        capBytes: Long,
        anilistId: Int,
        episode: String,
        audioTrack: String,
        onBackupActivated: (() -> Unit)? = null,
    ): Boolean {
        if (capBytes <= 0L) return false
        val existing = store.readMeta(slotKey)
        val sameStream = existing != null && PreBufferPolicy.isSameStream(existing.streamUrl, source.url)
        val probedTotal = existing?.takeIf { sameStream }?.mp4TotalBytes?.takeIf { it > 0L }
            ?: probeMp4TotalLength(source)
        if (probedTotal <= 0L) return false
        onBackupActivated?.invoke()
        if (existing != null && !sameStream) {
            store.clearSlot(slotKey)
        }

        val totalBlocks = ((probedTotal + MP4_BLOCK_BYTES - 1L) / MP4_BLOCK_BYTES).toInt().coerceAtLeast(1)
        val completed = if (sameStream && existing != null) {
            existing.mp4CompletedBlocks.filterTo(HashSet()) { store.getMp4BlockFile(slotKey, it) != null }
        } else {
            HashSet()
        }

        var meta = PreBufferSlotMeta(
            anilistId = anilistId.takeIf { it != 0 } ?: existing?.anilistId ?: 0,
            episode = episode.ifBlank { existing?.episode.orEmpty() },
            audioTrack = audioTrack.ifBlank { existing?.audioTrack.orEmpty() },
            streamUrl = source.url,
            isHls = false,
            mp4BlockSize = MP4_BLOCK_BYTES,
            mp4CompletedBlocks = completed.toSet(),
            mp4TotalBytes = probedTotal,
            isComplete = completed.size >= totalBlocks,
            qualityLabel = source.qualityLabel,
            height = source.height,
            serverName = source.serverName,
            referer = source.referer,
            origin = source.origin,
            subtitleUrl = source.subtitleUrl,
            audioUrl = source.audioUrl,
            totalDurationMs = currentPlaylistDurationMs,
        )
        store.writeMeta(slotKey, meta)
        emitMp4State(slotKey, capBytes, meta, totalBlocks)
        if (meta.isComplete) return true

        // Always cache block 0 (header/moov) and last block (in case moov is at EOF) first.
        val priorityHeaders = listOf(0, totalBlocks - 1).distinct()
        for (hdrBlk in priorityHeaders) {
            if (!currentCoroutineContext().isActive) return true
            if (hdrBlk !in completed || store.getMp4BlockFile(slotKey, hdrBlk) == null) {
                if (!store.ensureBudgetForIncoming(slotKey, MP4_BLOCK_BYTES.toLong(), capBytes, hdrBlk)) {
                    return true
                }
                val bytesWritten = downloadMp4BlockWithRetry(slotKey, hdrBlk, probedTotal, source)
                if (bytesWritten <= 0L) return false
                completed.add(hdrBlk)
                meta = meta.copy(
                    mp4CompletedBlocks = completed.toSet(),
                    isComplete = completed.size >= totalBlocks,
                )
                store.writeMeta(slotKey, meta)
                emitMp4State(slotKey, capBytes, meta, totalBlocks)
            }
        }

        var cursor = resolveMp4StartBlock(totalBlocks, meta.totalDurationMs)
        var observedRev = seekRevision.get()
        var consecutiveFailures = 0

        while (currentCoroutineContext().isActive && cursor < totalBlocks) {
            val latestRev = seekRevision.get()
            if (latestRev != observedRev) {
                observedRev = latestRev
                cursor = resolveMp4StartBlock(totalBlocks, meta.totalDurationMs)
            }
            if (cursor !in completed || store.getMp4BlockFile(slotKey, cursor) == null) {
                val playheadBlk = resolveMp4StartBlock(totalBlocks, meta.totalDurationMs)
                if (!store.ensureBudgetForIncoming(slotKey, MP4_BLOCK_BYTES.toLong(), capBytes, playheadBlk)) {
                    return true
                }
                val written = downloadMp4BlockWithRetry(slotKey, cursor, probedTotal, source)
                if (written <= 0L) {
                    consecutiveFailures++
                    if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) return false
                    cursor++
                    continue
                }
                consecutiveFailures = 0
                completed.add(cursor)
                meta = meta.copy(
                    mp4CompletedBlocks = completed.toSet(),
                    isComplete = completed.size >= totalBlocks,
                )
                store.writeMeta(slotKey, meta)
                emitMp4State(slotKey, capBytes, meta, totalBlocks)
            }
            cursor++
        }
        return true
    }

    @Suppress("LongParameterList")
    private suspend fun completeAllMp4Blocks(
        slotKey: String,
        source: StreamSource,
        capBytes: Long,
        anilistId: Int,
        episode: String,
        audioTrack: String,
        onProgress: suspend (completed: Int, total: Int, bytes: Long, percent: Int) -> Unit,
        isCancelled: () -> Boolean,
    ) {
        val existing = store.readMeta(slotKey)
        val sameStream = existing != null && PreBufferPolicy.isSameStream(existing.streamUrl, source.url)
        val totalLen = existing?.takeIf { sameStream }?.mp4TotalBytes?.takeIf { it > 0L }
            ?: probeMp4TotalLength(source)
        if (totalLen <= 0L) error("Unable to determine MP4 content length")

        val totalBlocks = ((totalLen + MP4_BLOCK_BYTES - 1L) / MP4_BLOCK_BYTES).toInt().coerceAtLeast(1)
        val completed = if (sameStream && existing != null) {
            existing.mp4CompletedBlocks.filterTo(HashSet()) { store.getMp4BlockFile(slotKey, it) != null }
        } else {
            HashSet()
        }
        var meta = PreBufferSlotMeta(
            anilistId = anilistId.takeIf { it != 0 } ?: existing?.anilistId ?: 0,
            episode = episode.ifBlank { existing?.episode.orEmpty() },
            audioTrack = audioTrack.ifBlank { existing?.audioTrack.orEmpty() },
            streamUrl = source.url,
            isHls = false,
            mp4BlockSize = MP4_BLOCK_BYTES,
            mp4CompletedBlocks = completed.toSet(),
            mp4TotalBytes = totalLen,
            isComplete = completed.size >= totalBlocks,
            qualityLabel = source.qualityLabel,
            height = source.height,
            serverName = source.serverName,
            referer = source.referer,
            origin = source.origin,
            subtitleUrl = source.subtitleUrl,
            audioUrl = source.audioUrl,
        )
        store.writeMeta(slotKey, meta)

        for (blk in 0 until totalBlocks) {
            if (isCancelled() || !currentCoroutineContext().isActive) {
                throw CancellationException("Download cancelled")
            }
            if (blk !in completed || store.getMp4BlockFile(slotKey, blk) == null) {
                if (!store.ensureBudgetForIncoming(slotKey, MP4_BLOCK_BYTES.toLong(), capBytes, 0)) {
                    error("Insufficient disk space during MP4 download")
                }
                val written = downloadMp4BlockWithRetry(slotKey, blk, totalLen, source)
                if (written <= 0L) error("Failed downloading MP4 block $blk/$totalBlocks")
                completed.add(blk)
                meta = meta.copy(
                    mp4CompletedBlocks = completed.toSet(),
                    isComplete = completed.size >= totalBlocks,
                )
                store.writeMeta(slotKey, meta)
                emitMp4State(slotKey, capBytes, meta, totalBlocks)
            }
            val pct = ((completed.size * PERCENT_MAX) / totalBlocks).coerceIn(0, PERCENT_MAX)
            onProgress(completed.size, totalBlocks, store.slotSizeBytes(slotKey), pct)
        }
    }

    private fun resolveMp4StartBlock(totalBlocks: Int, knownDurationMs: Long): Int {
        if (totalBlocks <= 1 || playheadPositionMs <= 0L || knownDurationMs <= 0L) return 0
        val frac = (playheadPositionMs.toDouble() / knownDurationMs.toDouble()).coerceIn(0.0, 1.0)
        return (frac * totalBlocks).toInt().coerceIn(0, totalBlocks - 1)
    }

    private suspend fun probeMp4TotalLength(source: StreamSource): Long {
        val reqBuilder = Request.Builder()
            .url(source.url)
            .header("Range", "bytes=0-0")
        if (source.referer.isNotBlank()) reqBuilder.header(HEADER_REFERER, source.referer)
        if (source.origin.isNotBlank()) reqBuilder.header(HEADER_ORIGIN, source.origin)
        val resp = executeWithRetry(reqBuilder.build()) ?: return 0L
        return resp.use { r ->
            parseTotalSizeFromHeaders(r.header("Content-Range"), r.body?.contentLength() ?: 0L)
        }
    }

    private suspend fun downloadMp4BlockWithRetry(
        slotKey: String,
        blockIndex: Int,
        totalLength: Long,
        source: StreamSource,
    ): Long {
        val startByte = blockIndex.toLong() * MP4_BLOCK_BYTES.toLong()
        val endByte = minOf(startByte + MP4_BLOCK_BYTES.toLong() - 1L, totalLength - 1L)
        if (endByte < startByte) return 0L

        repeat(MAX_RETRY_ATTEMPTS) { attempt ->
            val reqBuilder = Request.Builder()
                .url(source.url)
                .header("Range", "bytes=$startByte-$endByte")
            if (source.referer.isNotBlank()) reqBuilder.header(HEADER_REFERER, source.referer)
            if (source.origin.isNotBlank()) reqBuilder.header(HEADER_ORIGIN, source.origin)
            val written = runCatching {
                okHttpClient.newCall(reqBuilder.build()).execute().use { resp ->
                    if (resp.code != HTTP_PARTIAL && resp.code != HTTP_OK) return@use -1L
                    val body = resp.body ?: return@use -1L
                    store.writeMp4BlockFromStream(
                        slotKey = slotKey,
                        blockIndex = blockIndex,
                        input = body.byteStream(),
                        maxBytes = MP4_BLOCK_BYTES.toLong() + SEGMENT_IO_CHUNK,
                    )
                }
            }.getOrDefault(-1L)
            if (written > 0L) return written
            if (attempt < MAX_RETRY_ATTEMPTS - 1) delay(RETRY_DELAY_MS)
        }
        return -1L
    }

    private fun publishMetaState(
        slotKey: String,
        meta: PreBufferSlotMeta?,
        capBytes: Long,
        verifiedComplete: Boolean,
    ) {
        if (meta == null) {
            _state.value = PreBufferState(
                activeSlotKey = slotKey,
                bufferedBytes = store.slotSizeBytes(slotKey),
                capBytes = capBytes,
                isComplete = verifiedComplete,
                isEnabled = true,
            )
            return
        }
        if (meta.isHls) {
            emitHlsState(slotKey, capBytes, meta)
        } else {
            val totalBlocks = if (meta.mp4TotalBytes > 0L && meta.mp4BlockSize > 0) {
                ((meta.mp4TotalBytes + meta.mp4BlockSize - 1L) / meta.mp4BlockSize).toInt().coerceAtLeast(1)
            } else {
                0
            }
            emitMp4State(slotKey, capBytes, meta, totalBlocks)
        }
    }

    private fun emitHlsState(slotKey: String, capBytes: Long, meta: PreBufferSlotMeta) {
        val total = meta.segmentUrls.size
        val completedCount = meta.completedSegmentIndices.size
        val fraction = if (total > 0) (completedCount.toFloat() / total).coerceIn(0f, 1f) else 0f
        val ranges = HlsPlaylistParser.computeBufferedRanges(
            completedIndices = meta.completedSegmentIndices,
            startTimesMs = meta.segmentStartTimesMs,
            durationsMs = meta.segmentDurationsMs,
            totalDurationMs = meta.totalDurationMs,
            totalSegments = total,
        )
        val diskBytes = store.slotSizeBytes(slotKey)
        _cacheSizeBytes.value = store.totalSizeBytes()
        _state.value = PreBufferState(
            activeSlotKey = slotKey,
            bufferedBytes = diskBytes,
            capBytes = capBytes,
            estimatedTotalBytes = 0L,
            totalDurationMs = meta.totalDurationMs,
            progressFraction = if (meta.isComplete) 1f else fraction,
            isComplete = meta.isComplete,
            bufferedRanges = ranges,
            activeSourceServer = meta.serverName,
            isEnabled = true,
        )
    }

    private fun emitMp4State(
        slotKey: String,
        capBytes: Long,
        meta: PreBufferSlotMeta,
        totalBlocks: Int,
    ) {
        val buffered = meta.estimatedMp4BufferedBytes()
        val frac = if (meta.mp4TotalBytes > 0L) {
            (buffered.toFloat() / meta.mp4TotalBytes.toFloat()).coerceIn(0f, 1f)
        } else {
            0f
        }
        val ranges = if (totalBlocks > 0) {
            HlsPlaylistParser.computeBufferedRanges(
                completedIndices = meta.mp4CompletedBlocks,
                startTimesMs = emptyList(),
                durationsMs = emptyList(),
                totalDurationMs = 0L,
                totalSegments = totalBlocks,
            )
        } else {
            emptyList()
        }
        _cacheSizeBytes.value = store.totalSizeBytes()
        _state.value = PreBufferState(
            activeSlotKey = slotKey,
            bufferedBytes = store.slotSizeBytes(slotKey),
            capBytes = capBytes,
            estimatedTotalBytes = meta.mp4TotalBytes,
            totalDurationMs = meta.totalDurationMs,
            progressFraction = if (meta.isComplete) 1f else frac,
            isComplete = meta.isComplete,
            bufferedRanges = ranges,
            activeSourceServer = meta.serverName,
            isEnabled = true,
        )
    }

    private suspend fun computeEffectiveDiskCapBytes(ignoreUserCap: Boolean): Long {
        if (!preBufferRoot.exists()) preBufferRoot.mkdirs()
        val availableDisk = runCatching {
            StatFs(preBufferRoot.absolutePath).availableBytes
        }.getOrDefault(DEFAULT_CAP_MB.toLong() * BYTES_PER_MB * FALLBACK_DISK_MULTIPLIER)
        val reserve = DEFAULT_SAFETY_RESERVE_MB * BYTES_PER_MB
        if (ignoreUserCap) {
            return (availableDisk - reserve).coerceAtLeast(0L)
        }
        val configuredMb = preferencesRepository.preBufferMaxMb.firstOrNull() ?: DEFAULT_CAP_MB
        return PreBufferPolicy.computeEffectiveCapBytes(configuredMb, availableDisk, reserve)
    }

    /** Copies cached segments/MP4 data for [slotKey] into [targetDir] for permanent download assembly. */
    suspend fun exportToDownload(
        slotKey: String,
        streamUrl: String,
        targetDir: File,
    ): PreBufferExportResult = slotMutex.withLock {
        store.exportTo(slotKey, streamUrl, targetDir)
    }

    /**
     * Creates a Media3 [DataSource.Factory] that serves pre-buffered HLS playlists, decryption keys,
     * segments, and sparse MP4 blocks directly from temporary cache disk, falling back to [OkHttpDataSource].
     */
    fun createDataSourceFactory(
        userAgent: String,
        referer: String,
        origin: String,
        slotKeyOverride: String? = null,
        offlineCachedOnlyProvider: () -> Boolean = { false },
    ): DataSource.Factory {
        val defaultProps = buildMap {
            if (referer.isNotBlank()) put(HEADER_REFERER, referer)
            if (origin.isNotBlank()) put(HEADER_ORIGIN, origin)
        }
        val okHttpFactory = OkHttpDataSource.Factory(okHttpClient)
            .setUserAgent(userAgent)
            .setDefaultRequestProperties(defaultProps)

        return DataSource.Factory {
            PreBufferDiskDataSource(
                networkDelegate = okHttpFactory.createDataSource(),
                store = store,
                activeSlotProvider = { slotKeyOverride ?: activeSlotKey },
                offlineCachedOnlyProvider = offlineCachedOnlyProvider,
                playheadMsProvider = { playheadPositionMs },
            )
        }
    }

    private fun parseSlotIds(
        slotKey: String,
        explicitAnilistId: Int,
        explicitEpisode: String,
        explicitAudio: String,
    ): Triple<Int, String, String> {
        val parts = slotKey.split('_')
        val parsedId = if (explicitAnilistId != 0) explicitAnilistId else (parts.getOrNull(0)?.toIntOrNull() ?: 0)
        val parsedEp = explicitEpisode.ifBlank { parts.getOrNull(1).orEmpty() }
        val parsedAudio = explicitAudio.ifBlank {
            when {
                slotKey.endsWith("ENGLISH_DUB") -> "ENGLISH_DUB"
                slotKey.endsWith("JAPANESE") -> "JAPANESE"
                else -> parts.lastOrNull().orEmpty()
            }
        }
        return Triple(parsedId, parsedEp, parsedAudio)
    }

    private fun parseTotalSizeFromHeaders(contentRange: String?, contentLength: Long): Long {
        if (!contentRange.isNullOrBlank() && contentRange.contains("/")) {
            val total = contentRange.substringAfter("/").trim().toLongOrNull()
            if (total != null && total > 0L) return total
        }
        return if (contentLength > 0L) contentLength else 0L
    }

    private suspend fun executeWithRetry(request: Request): Response? {
        repeat(MAX_RETRY_ATTEMPTS) { attempt ->
            val resp = runCatching { okHttpClient.newCall(request).execute() }.getOrNull()
            if (resp != null && (resp.isSuccessful || resp.code == HTTP_PARTIAL)) {
                return resp
            }
            resp?.close()
            if (attempt < MAX_RETRY_ATTEMPTS - 1) delay(RETRY_DELAY_MS)
        }
        return null
    }

    private suspend fun downloadSegmentToDiskWithRetry(
        slotKey: String,
        segmentIndex: Int,
        url: String,
        referer: String,
        origin: String,
        isAudio: Boolean,
    ): Long {
        repeat(MAX_RETRY_ATTEMPTS) { attempt ->
            val written = runCatching {
                val builder = Request.Builder().url(url).get()
                if (referer.isNotBlank()) builder.header(HEADER_REFERER, referer)
                if (origin.isNotBlank()) builder.header(HEADER_ORIGIN, origin)
                okHttpClient.newCall(builder.build()).execute().use { resp ->
                    if (!resp.isSuccessful) return@use -1L
                    val body = resp.body ?: return@use -1L
                    store.writeSegmentFromStream(
                        slotKey = slotKey,
                        segmentIndex = segmentIndex,
                        input = body.byteStream(),
                        maxBytes = if (isAudio) MAX_SINGLE_AUDIO_BYTES else Long.MAX_VALUE,
                        isAudio = isAudio,
                    )
                }
            }.getOrDefault(-1L)
            if (written > 0L) return written
            if (attempt < MAX_RETRY_ATTEMPTS - 1) delay(RETRY_DELAY_MS)
        }
        return -1L
    }

    private suspend fun downloadInitToDiskWithRetry(
        slotKey: String,
        url: String,
        referer: String,
        origin: String,
    ): Long {
        repeat(MAX_RETRY_ATTEMPTS) { attempt ->
            val written = runCatching {
                val builder = Request.Builder().url(url).get()
                if (referer.isNotBlank()) builder.header(HEADER_REFERER, referer)
                if (origin.isNotBlank()) builder.header(HEADER_ORIGIN, origin)
                okHttpClient.newCall(builder.build()).execute().use { resp ->
                    if (!resp.isSuccessful) return@use -1L
                    val body = resp.body ?: return@use -1L
                    store.writeInitSegmentFromStream(slotKey, body.byteStream())
                }
            }.getOrDefault(-1L)
            if (written > 0L) return written
            if (attempt < MAX_RETRY_ATTEMPTS - 1) delay(RETRY_DELAY_MS)
        }
        return -1L
    }

    private suspend fun downloadBytesWithRetry(
        url: String,
        referer: String,
        origin: String,
    ): ByteArray? {
        repeat(MAX_RETRY_ATTEMPTS) { attempt ->
            val bytes = runCatching {
                val builder = Request.Builder().url(url).get()
                if (referer.isNotBlank()) builder.header(HEADER_REFERER, referer)
                if (origin.isNotBlank()) builder.header(HEADER_ORIGIN, origin)
                okHttpClient.newCall(builder.build()).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val body = resp.body ?: return@use null
                    val out = ByteArrayOutputStream(SEGMENT_IO_CHUNK)
                    val buf = ByteArray(SEGMENT_IO_CHUNK)
                    val input = body.byteStream()
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                    }
                    out.toByteArray()
                }
            }.getOrNull()
            if (bytes != null && bytes.isNotEmpty()) return bytes
            if (attempt < MAX_RETRY_ATTEMPTS - 1) delay(RETRY_DELAY_MS)
        }
        return null
    }

    private fun fetchString(url: String, referer: String, origin: String): String? = runCatching {
        val builder = Request.Builder().url(url).get()
        if (referer.isNotBlank()) builder.header(HEADER_REFERER, referer)
        if (origin.isNotBlank()) builder.header(HEADER_ORIGIN, origin)
        okHttpClient.newCall(builder.build()).execute().use { resp ->
            if (resp.isSuccessful) resp.body?.string() else null
        }
    }.getOrNull()
}

private class PreBufferDiskDataSource(
    private val networkDelegate: DataSource,
    private val store: DiskPreBufferStore,
    private val activeSlotProvider: () -> String?,
    private val offlineCachedOnlyProvider: () -> Boolean,
    private val playheadMsProvider: () -> Long,
) : DataSource {

    private var memoryDelegate: DataSource? = null
    private var fileDelegate: FileDataSource? = null
    private var partialMp4: PartialMp4DiskReader? = null
    private var activeDelegate: DataSource? = null
    private val transferListeners = mutableListOf<TransferListener>()

    override fun addTransferListener(transferListener: TransferListener) {
        transferListeners.add(transferListener)
        networkDelegate.addTransferListener(transferListener)
    }

    @Suppress("CyclomaticComplexMethod")
    override fun open(dataSpec: DataSpec): Long {
        val url = dataSpec.uri.toString()
        val slotKey = activeSlotProvider()
        if (slotKey != null) {
            store.getPlaylistBytes(slotKey, url)?.takeIf { dataSpec.position < it.size }?.let { rawBytes ->
                val servedBytes = if (offlineCachedOnlyProvider()) {
                    val trimmed = runCatching {
                        val text = rawBytes.toString(Charsets.UTF_8)
                        val meta = store.readMeta(slotKey)
                        val anchorIdx = if (meta != null && meta.segmentUrls.isNotEmpty()) {
                            HlsPlaylistParser.findSegmentIndexForPosition(
                                startTimesMs = meta.segmentStartTimesMs,
                                durationsMs = meta.segmentDurationsMs,
                                positionMs = playheadMsProvider(),
                                totalSegmentCount = meta.segmentUrls.size,
                            )
                        } else {
                            0
                        }
                        HlsPlaylistParser.trimToCachedPlaylistFrom(
                            playlistText = text,
                            baseUrl = url,
                            anchorSegmentIndex = anchorIdx,
                            isVariantCached = { store.getPlaylistBytes(slotKey, it) != null },
                            isSegmentCached = { store.getSegmentFile(slotKey, it) != null },
                        )
                    }.getOrNull()
                    if (!trimmed.isNullOrBlank()) trimmed.toByteArray(Charsets.UTF_8) else rawBytes
                } else {
                    rawBytes
                }
                val mem = ByteArrayDataSource(servedBytes).also { ds ->
                    transferListeners.forEach(ds::addTransferListener)
                }
                memoryDelegate = mem
                activeDelegate = mem
                return mem.open(dataSpec)
            }

            store.getKeyBytes(slotKey, url)?.takeIf { dataSpec.position < it.size }?.let { keyBytes ->
                val mem = ByteArrayDataSource(keyBytes).also { ds ->
                    transferListeners.forEach(ds::addTransferListener)
                }
                memoryDelegate = mem
                activeDelegate = mem
                return mem.open(dataSpec)
            }

            store.getSegmentFile(slotKey, url)?.let { segFile ->
                if (dataSpec.position < segFile.length()) {
                    val fds = FileDataSource().also { ds ->
                        transferListeners.forEach(ds::addTransferListener)
                    }
                    val localSpec = dataSpec.buildUpon().setUri(Uri.fromFile(segFile)).build()
                    fileDelegate = fds
                    activeDelegate = fds
                    return fds.open(localSpec)
                }
            }

            val meta = store.readMeta(slotKey)
            if (meta != null &&
                !meta.isHls &&
                PreBufferPolicy.isSameStream(meta.streamUrl, url) &&
                meta.mp4CompletedBlocks.isNotEmpty()
            ) {
                val reader = PartialMp4DiskReader(
                    slotKey = slotKey,
                    store = store,
                    meta = meta,
                    originalSpec = dataSpec,
                    networkDelegate = networkDelegate,
                    offlineCachedOnlyProvider = offlineCachedOnlyProvider,
                )
                partialMp4 = reader
                activeDelegate = null
                return reader.open()
            }
        }
        activeDelegate = networkDelegate
        return networkDelegate.open(dataSpec)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        partialMp4?.let { return it.read(buffer, offset, length) }
        return activeDelegate?.read(buffer, offset, length) ?: C.RESULT_END_OF_INPUT
    }

    override fun getUri(): Uri? = partialMp4?.uri ?: activeDelegate?.uri

    override fun close() {
        runCatching { partialMp4?.close() }
        runCatching { memoryDelegate?.close() }
        runCatching { fileDelegate?.close() }
        runCatching {
            if (activeDelegate === networkDelegate) networkDelegate.close()
        }
        partialMp4 = null
        memoryDelegate = null
        fileDelegate = null
        activeDelegate = null
    }
}

private class PartialMp4DiskReader(
    private val slotKey: String,
    private val store: DiskPreBufferStore,
    private val meta: PreBufferSlotMeta,
    private val originalSpec: DataSpec,
    private val networkDelegate: DataSource,
    private val offlineCachedOnlyProvider: () -> Boolean,
) {
    private var currentPos: Long = originalSpec.position
    private var remainingSpecBytes: Long = originalSpec.length
    private var openBlockIdx: Int = -1
    private var openRaf: RandomAccessFile? = null
    private var networkOpened: Boolean = false
    private var networkExhausted: Boolean = false

    val uri: Uri get() = originalSpec.uri

    fun open(): Long {
        val total = meta.mp4TotalBytes
        return when {
            originalSpec.length != C.LENGTH_UNSET.toLong() -> originalSpec.length
            total > 0L -> (total - currentPos).coerceAtLeast(0L)
            else -> C.LENGTH_UNSET.toLong()
        }
    }

    @Suppress("CyclomaticComplexMethod")
    fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remainingSpecBytes == 0L) return C.RESULT_END_OF_INPUT
        val total = meta.mp4TotalBytes
        if (total > 0L && currentPos >= total) return C.RESULT_END_OF_INPUT

        val maxRead = if (remainingSpecBytes != C.LENGTH_UNSET.toLong()) {
            minOf(length.toLong(), remainingSpecBytes).toInt()
        } else {
            length
        }

        val blockSize = meta.mp4BlockSize.coerceAtLeast(1)
        val blkIdx = (currentPos / blockSize).toInt()
        val inBlkOffset = currentPos % blockSize
        val blockFile = store.getMp4BlockFile(slotKey, blkIdx)
        if (blockFile != null && inBlkOffset < blockFile.length()) {
            closeNetworkIfOpen()
            val raf = ensureBlockRaf(blkIdx, blockFile)
            if (raf != null) {
                raf.seek(inBlkOffset)
                val availInBlock = (blockFile.length() - inBlkOffset).coerceAtMost(maxRead.toLong()).toInt()
                val n = raf.read(buffer, offset, availInBlock)
                if (n > 0) {
                    currentPos += n
                    if (remainingSpecBytes != C.LENGTH_UNSET.toLong()) remainingSpecBytes -= n
                    return n
                }
            }
        }

        closeBlockRaf()
        if (meta.isComplete || networkExhausted || offlineCachedOnlyProvider()) {
            return C.RESULT_END_OF_INPUT
        }

        if (!networkOpened) {
            val opened = runCatching {
                val netSpec = originalSpec.buildUpon()
                    .setPosition(currentPos)
                    .setLength(remainingSpecBytes)
                    .build()
                networkDelegate.open(netSpec)
                true
            }.getOrDefault(false)
            if (!opened) {
                networkExhausted = true
                return C.RESULT_END_OF_INPUT
            }
            networkOpened = true
        }

        return try {
            val n = networkDelegate.read(buffer, offset, maxRead)
            if (n > 0) {
                currentPos += n
                if (remainingSpecBytes != C.LENGTH_UNSET.toLong()) remainingSpecBytes -= n
            }
            n
        } catch (_: IOException) {
            networkExhausted = true
            C.RESULT_END_OF_INPUT
        }
    }

    private fun ensureBlockRaf(blkIdx: Int, file: File): RandomAccessFile? {
        if (openBlockIdx == blkIdx && openRaf != null) return openRaf
        closeBlockRaf()
        return runCatching {
            RandomAccessFile(file, "r").also {
                openRaf = it
                openBlockIdx = blkIdx
            }
        }.getOrNull()
    }

    private fun closeBlockRaf() {
        runCatching { openRaf?.close() }
        openRaf = null
        openBlockIdx = -1
    }

    private fun closeNetworkIfOpen() {
        if (networkOpened) {
            runCatching { networkDelegate.close() }
            networkOpened = false
        }
    }

    fun close() {
        closeBlockRaf()
        closeNetworkIfOpen()
    }
}
