package com.anigooli.downloads

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import com.anigooli.core.logging.AppLog
import com.anigooli.streaming.AudioTrack
import com.anigooli.streaming.QualitySelector
import com.anigooli.streaming.StreamSource
import com.anigooli.streaming.StreamingRepository
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

private const val TAG = "EpisodeDownloadWorker"
private const val CHANNEL_ID = "anigooli_downloads"
private const val PROGRESS_MAX = 100
private const val BUFFER_BYTES = 64 * 1024
private const val MUXER_BUFFER_BYTES = 1024 * 1024
private const val PROGRESS_STEP_PCT = 3
private const val HTTP_OK = 200
private const val HTTP_PARTIAL = 206
private const val SEGMENT_PAD_WIDTH = 5
private const val AES_BLOCK_SIZE = 16
private const val AES_HEX_LEN = 32
private const val HEX_RADIX = 16
private const val HALF_BLOCK_INDEX = 8
private const val BYTE_MASK = 0xFFL
private const val BITS_PER_BYTE = 8
private const val META_JSON_NAME = "download_meta.json"
private const val ALT_PROVIDER_LOOKUP_LIMIT = 2
private const val HEADER_REFERER = "Referer"
private const val HEADER_ORIGIN = "Origin"
private const val MIME_VIDEO_PREFIX = "video/"
private const val MIME_AUDIO_PREFIX = "audio/"
private const val AES_METHOD = "AES-128"

/**
 * WorkManager worker following a unified pre-buffer-first download pipeline:
 * 1. Reuses 100% or partially pre-buffered slots without running duplicate downloads.
 * 2. Fails over across exact same-quality backup servers and alternate providers if needed,
 *    never mixing segments from different video encodes.
 * 3. Assembles, decrypts, remuxes (with fixed sample flags & shared-base PTS normalization),
 *    and validates the final offline file before marking COMPLETED.
 */
@HiltWorker
@Suppress("TooManyFunctions", "LargeClass")
class EpisodeDownloadWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted workerParams: WorkerParameters,
    private val downloadDao: DownloadDao,
    private val preBufferManager: PreBufferManager,
    private val streamingRepository: StreamingRepository,
    private val okHttpClient: OkHttpClient,
) : CoroutineWorker(appContext, workerParams) {

    private val json = Json { ignoreUnknownKeys = true }

    @Suppress("LongMethod")
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val episodeId = inputData.getString(KEY_EPISODE_ID) ?: return@withContext Result.failure()
        val entity = downloadDao.getEpisodeById(episodeId) ?: return@withContext Result.failure()

        ensureChannel()
        val notifId = episodeId.hashCode() and Int.MAX_VALUE
        setForeground(createForegroundInfo(notifId, entity.animeTitle, entity.episodeNumber, entity.progressPercent))

        val animeDir = File(File(applicationContext.filesDir, "downloads"), entity.anilistId.toString())
        val epDir = File(animeDir, "ep_${sanitizeFileSegment(entity.episodeNumber)}").apply { mkdirs() }
        val workDir = File(epDir, "work").apply { mkdirs() }

        downloadDao.upsertAnime(
            DownloadedAnimeEntity(
                anilistId = entity.anilistId,
                title = entity.animeTitle,
                coverUrl = null,
                folderPath = animeDir.absolutePath,
                updatedAt = System.currentTimeMillis(),
            )
        )
        downloadDao.updateStatus(episodeId, DownloadStatus.DOWNLOADING.name, null)

        val workMeta = readWorkMetadata(workDir)
        val primarySource = entity.toPrimaryStreamSource()
        val sameQualityBackups = workMeta?.backupSources.orEmpty()
            .filter { it.url != primarySource.url && isSameQuality(primarySource, it) }

        val slotKey = PreBufferPolicy.slotKey(
            entity.anilistId,
            entity.episodeNumber,
            entity.qualityLabel,
            entity.audioTrack,
        )

        AppLog.i(
            TAG,
            "Starting download worker id=$episodeId slot=$slotKey quality=${entity.qualityLabel} " +
                "backups=${sameQualityBackups.size}",
        )

        try {
            val winningSource = ensurePreBufferedForDownload(
                entity = entity,
                slotKey = slotKey,
                primarySource = primarySource,
                sameQualityBackups = sameQualityBackups,
                workMeta = workMeta,
                notifId = notifId,
            )

            if (isStopped) {
                downloadDao.updateStatus(episodeId, DownloadStatus.PAUSED.name, null)
                return@withContext Result.success()
            }

            val preBufferExport = preBufferManager.exportToDownload(slotKey, winningSource.url, workDir)
            if (!preBufferExport.hasReusableData) {
                error("Pre-buffer export produced no playable data")
            }

            val videoFile = if (winningSource.isHls) {
                assembleHlsFromExport(entity, winningSource, epDir, workDir, preBufferExport)
            } else {
                assembleMp4FromExport(entity, winningSource, epDir, workDir, preBufferExport)
            }

            if (isStopped) {
                downloadDao.updateStatus(episodeId, DownloadStatus.PAUSED.name, null)
                return@withContext Result.success()
            }

            val subFile = downloadSubtitleIfPresent(entity, winningSource, epDir)
            val finalSize = videoFile.length()
            if (finalSize <= 0L || !validatePlayableVideoFile(videoFile)) {
                error("Downloaded video failed integrity validation")
            }

            downloadDao.markCompleted(
                id = episodeId,
                finalBytes = finalSize,
                videoFilePath = videoFile.absolutePath,
                subtitleFilePath = subFile?.absolutePath,
            )
            workDir.deleteRecursively()
            AppLog.i(TAG, "Download completed id=$episodeId file=${videoFile.name} size=${finalSize}B")
            Result.success()
        } catch (ce: CancellationException) {
            downloadDao.updateStatus(episodeId, DownloadStatus.PAUSED.name, null)
            throw ce
        } catch (@Suppress("TooGenericExceptionCaught") err: Throwable) {
            if (isStopped) {
                downloadDao.updateStatus(episodeId, DownloadStatus.PAUSED.name, null)
                Result.success()
            } else {
                AppLog.e(TAG, "Download failed for $episodeId: ${err.message}", err)
                downloadDao.updateStatus(episodeId, DownloadStatus.FAILED.name, err.message ?: "Download error")
                Result.failure()
            }
        }
    }

    @Suppress("LongParameterList")
    private suspend fun ensurePreBufferedForDownload(
        entity: DownloadEpisodeEntity,
        slotKey: String,
        primarySource: StreamSource,
        sameQualityBackups: List<StreamSource>,
        workMeta: DownloadWorkMetadata?,
        notifId: Int,
    ): StreamSource {
        var lastLoggedPct = -PROGRESS_STEP_PCT
        suspend fun reportProgress(completed: Int, total: Int, bytes: Long, pct: Int) {
            if (pct == PROGRESS_MAX || pct - lastLoggedPct >= PROGRESS_STEP_PCT) {
                lastLoggedPct = pct
                val estTotal = if (pct > 0) (bytes * PROGRESS_MAX) / pct else bytes
                downloadDao.updateProgress(
                    id = entity.id,
                    status = DownloadStatus.DOWNLOADING.name,
                    bytesDownloaded = bytes,
                    totalBytes = estTotal,
                    completedSegments = completed,
                    totalSegments = total,
                    progressPercent = pct,
                )
                setForeground(createForegroundInfo(notifId, entity.animeTitle, entity.episodeNumber, pct))
            }
        }

        val initialResult = preBufferManager.ensureFullSlotPreBuffered(
            slotKey = slotKey,
            primarySource = primarySource,
            backupSources = sameQualityBackups,
            anilistId = entity.anilistId,
            episode = entity.episodeNumber,
            audioTrack = entity.audioTrack,
            onProgress = ::reportProgress,
            isCancelled = { isStopped },
        )
        initialResult.getOrNull()?.let { return it }

        val providerId = workMeta?.providerId?.takeIf { it.isNotBlank() }
        if (!isStopped && providerId != null) {
            val altSources = streamingRepository.findAlternateSameQualitySources(
                anilistId = entity.anilistId,
                candidateTitles = workMeta.candidateTitles.ifEmpty { listOf(entity.animeTitle) },
                currentProviderId = providerId,
                episode = entity.episodeNumber,
                audioTrack = AudioTrack.safeValueOf(entity.audioTrack),
                targetHeight = primarySource.height,
                targetQualityLabel = primarySource.qualityLabel,
            ).take(ALT_PROVIDER_LOOKUP_LIMIT)

            if (altSources.isNotEmpty()) {
                AppLog.i(TAG, "Retrying download pre-buffer using ${altSources.size} alternate provider source(s)")
                val altRes = preBufferManager.ensureFullSlotPreBuffered(
                    slotKey = slotKey,
                    primarySource = altSources.first(),
                    backupSources = altSources.drop(1),
                    anilistId = entity.anilistId,
                    episode = entity.episodeNumber,
                    audioTrack = entity.audioTrack,
                    onProgress = ::reportProgress,
                    isCancelled = { isStopped },
                )
                altRes.getOrNull()?.let { return it }
            }
        }

        throw initialResult.exceptionOrNull() ?: error("Failed to pre-buffer download from any source")
    }

    @Suppress("LongMethod")
    private fun assembleHlsFromExport(
        entity: DownloadEpisodeEntity,
        source: StreamSource,
        epDir: File,
        workDir: File,
        export: PreBufferExportResult,
    ): File {
        val baseUrl = export.cachedPlaylistBaseUrl ?: source.url
        val playlistText = export.cachedPlaylistText
            ?: fetchText(source.url, source.referer, source.origin)
            ?: error("Cached HLS playlist missing for export")

        var parsed = HlsPlaylistParser.parseMediaPlaylist(playlistText, baseUrl)
        if (parsed.isMasterPlaylist && parsed.segmentUrls.isNotEmpty()) {
            val subUrl = parsed.segmentUrls.first()
            val subText = fetchText(subUrl, source.referer, source.origin)
                ?: error("Unable to resolve HLS variant playlist")
            parsed = HlsPlaylistParser.parseMediaPlaylist(subText, subUrl)
        }
        val segmentCount = parsed.segmentUrls.size
        if (segmentCount == 0) error("HLS playlist contains no segments")

        val keyCache = HashMap<String, ByteArray>(export.cachedKeysByUrl)
        val decryptedSegments = ArrayList<File>(segmentCount + 1)

        export.exportedInitFile?.takeIf { it.exists() && it.length() > 0L }?.let { initFile ->
            val targetInit = File(workDir, "dec_init.bin")
            val initKey = parsed.initSegmentKey?.takeIf {
                it.method.equals(AES_METHOD, ignoreCase = true) && it.keyUrl.isNotBlank()
            }
            if (initKey == null) {
                initFile.copyTo(targetInit, overwrite = true)
            } else {
                val keyBytes = keyCache.getOrPut(initKey.keyUrl) {
                    downloadBytes(initKey.keyUrl, source.referer, source.origin)
                }
                val plain = decryptAes128(initFile.readBytes(), keyBytes, resolveIvBytes(initKey))
                writeBytesAtomically(plain, targetInit)
            }
            decryptedSegments.add(targetInit)
        }

        for (idx in 0 until segmentCount) {
            if (isStopped) return File(epDir, "paused.tmp")
            val segUrl = parsed.segmentUrls[idx]
            val exportedFile = export.exportedSegmentsByIndex[idx] ?: export.exportedSegmentsByUrl[segUrl]
            val segKey = parsed.segmentKeys.getOrNull(idx)
            val targetSeg = File(workDir, "dec_${idx.toString().padStart(SEGMENT_PAD_WIDTH, '0')}.bin")
            prepareCleanSegment(
                segUrl = segUrl,
                exportedFile = exportedFile,
                targetSeg = targetSeg,
                segKey = segKey,
                keyCache = keyCache,
                stripNonTs = export.exportedInitFile == null,
                referer = source.referer,
                origin = source.origin,
            )
            decryptedSegments.add(targetSeg)
        }

        val epSlug = sanitizeFileSegment(entity.episodeNumber)
        if (export.exportedInitFile != null) {
            val fmp4File = File(epDir, "episode_$epSlug.mp4")
            assembleSegments(decryptedSegments, fmp4File)
            val audioFile = assembleSeparateAudioIfNeeded(entity, source, workDir, epDir, export, keyCache)
            if (audioFile != null) {
                val muxedWithAudio = File(epDir, "episode_${epSlug}_muxed.mp4")
                if (tryMuxVideoAndAudio(fmp4File, audioFile, muxedWithAudio) &&
                    validatePlayableVideoFile(muxedWithAudio)
                ) {
                    fmp4File.delete()
                    audioFile.delete()
                    if (!muxedWithAudio.renameTo(fmp4File)) {
                        muxedWithAudio.copyTo(fmp4File, overwrite = true)
                        muxedWithAudio.delete()
                    }
                    return fmp4File
                }
                muxedWithAudio.delete()
                audioFile.delete()
            }
            return fmp4File
        }

        val videoOnlyTs = File(epDir, "episode_$epSlug.ts")
        assembleSegments(decryptedSegments, videoOnlyTs)

        val muxedMp4 = File(epDir, "episode_$epSlug.mp4")
        val audioFile = assembleSeparateAudioIfNeeded(entity, source, workDir, epDir, export, keyCache)
        if (audioFile != null) {
            val muxOk = tryMuxVideoAndAudio(videoOnlyTs, audioFile, muxedMp4) && validatePlayableVideoFile(muxedMp4)
            audioFile.delete()
            if (muxOk) {
                videoOnlyTs.delete()
                return muxedMp4
            }
        } else {
            val remuxOk = tryRemuxSingleToMp4(videoOnlyTs, muxedMp4) && validatePlayableVideoFile(muxedMp4)
            if (remuxOk) {
                videoOnlyTs.delete()
                return muxedMp4
            }
        }
        muxedMp4.delete()
        AppLog.w(TAG, "MP4 remux skipped/failed for ${entity.id}; keeping validated MPEG-TS file")
        return videoOnlyTs
    }

    @Suppress("LongParameterList")
    private fun assembleSeparateAudioIfNeeded(
        entity: DownloadEpisodeEntity,
        source: StreamSource,
        workDir: File,
        epDir: File,
        export: PreBufferExportResult,
        keyCache: MutableMap<String, ByteArray>,
    ): File? = runCatching {
        val audioText = export.cachedAudioPlaylistText
        val audioBase = export.cachedAudioPlaylistBaseUrl
        if (!audioText.isNullOrBlank() && !audioBase.isNullOrBlank() && export.exportedAudioSegmentsByIndex.isNotEmpty()) {
            val parsedAudio = HlsPlaylistParser.parseMediaPlaylist(audioText, audioBase)
            if (parsedAudio.segmentUrls.isNotEmpty()) {
                val files = parsedAudio.segmentUrls.mapIndexed { idx, aUrl ->
                    val dst = File(workDir, "aud_dec_${idx.toString().padStart(SEGMENT_PAD_WIDTH, '0')}.bin")
                    prepareCleanSegment(
                        segUrl = aUrl,
                        exportedFile = export.exportedAudioSegmentsByIndex[idx],
                        targetSeg = dst,
                        segKey = parsedAudio.segmentKeys.getOrNull(idx),
                        keyCache = keyCache,
                        stripNonTs = parsedAudio.initSegmentUrl == null,
                        referer = source.referer,
                        origin = source.origin,
                    )
                    dst
                }
                val audioOut = File(epDir, "audio_track.ts")
                assembleSegments(files, audioOut)
                return audioOut
            }
        }
        val audioUrl = source.audioUrl ?: entity.audioUrl ?: return null
        downloadHlsAudio(audioUrl, workDir, epDir, source.referer, source.origin)
    }.getOrNull()

    private fun assembleMp4FromExport(
        entity: DownloadEpisodeEntity,
        source: StreamSource,
        epDir: File,
        workDir: File,
        export: PreBufferExportResult,
    ): File {
        val partFile = export.exportedMp4PartFile?.takeIf { it.exists() && it.length() > 0L }
            ?: File(workDir, "video.mp4.part").takeIf { it.exists() && it.length() > 0L }
        val finalFile = File(epDir, "episode_${sanitizeFileSegment(entity.episodeNumber)}.mp4")
        if (partFile != null && export.isFullyPreBuffered) {
            if (!partFile.renameTo(finalFile)) {
                partFile.copyTo(finalFile, overwrite = true)
                partFile.delete()
            }
            return finalFile
        }
        // Fallback: finish remaining bytes directly if partial.
        val working = partFile ?: File(workDir, "video.mp4.part")
        var offset = if (working.exists()) working.length() else 0L
        val reqBuilder = Request.Builder().url(source.url).get()
        if (offset > 0L) reqBuilder.header("Range", "bytes=$offset-")
        if (source.referer.isNotBlank()) reqBuilder.header(HEADER_REFERER, source.referer)
        if (source.origin.isNotBlank()) reqBuilder.header(HEADER_ORIGIN, source.origin)
        okHttpClient.newCall(reqBuilder.build()).execute().use { resp ->
            if (resp.code != HTTP_OK && resp.code != HTTP_PARTIAL) error("HTTP ${resp.code} fetching MP4")
            val body = resp.body ?: error("Empty MP4 body")
            if (resp.code == HTTP_OK && offset > 0L) {
                offset = 0L
                working.delete()
            }
            val buf = ByteArray(BUFFER_BYTES)
            FileOutputStream(working, offset > 0L).use { out ->
                body.byteStream().use { input ->
                    while (!isStopped) {
                        val read = input.read(buf)
                        if (read <= 0) break
                        out.write(buf, 0, read)
                    }
                }
            }
        }
        if (!working.renameTo(finalFile)) {
            working.copyTo(finalFile, overwrite = true)
            working.delete()
        }
        return finalFile
    }

    private fun downloadHlsAudio(
        audioPlaylistUrl: String,
        workDir: File,
        epDir: File,
        referer: String,
        origin: String,
    ): File? = runCatching {
        val text = fetchText(audioPlaylistUrl, referer, origin) ?: return null
        var parsed = HlsPlaylistParser.parseMediaPlaylist(text, audioPlaylistUrl)
        if (parsed.isMasterPlaylist && parsed.segmentUrls.isNotEmpty()) {
            val subUrl = parsed.segmentUrls.first()
            val subText = fetchText(subUrl, referer, origin) ?: return null
            parsed = HlsPlaylistParser.parseMediaPlaylist(subText, subUrl)
        }
        if (parsed.segmentUrls.isEmpty()) return null
        val keyCache = HashMap<String, ByteArray>()
        val files = parsed.segmentUrls.mapIndexed { idx, u ->
            File(workDir, "aud_${idx.toString().padStart(SEGMENT_PAD_WIDTH, '0')}.bin").also { dst ->
                prepareCleanSegment(
                    segUrl = u,
                    exportedFile = null,
                    targetSeg = dst,
                    segKey = parsed.segmentKeys.getOrNull(idx),
                    keyCache = keyCache,
                    stripNonTs = parsed.initSegmentUrl == null,
                    referer = referer,
                    origin = origin,
                )
            }
        }
        val audioOut = File(epDir, "audio_track.ts")
        assembleSegments(files, audioOut)
        audioOut
    }.getOrNull()

    @Suppress("LongParameterList")
    private fun prepareCleanSegment(
        segUrl: String,
        exportedFile: File?,
        targetSeg: File,
        segKey: HlsSegmentKey?,
        keyCache: MutableMap<String, ByteArray>,
        stripNonTs: Boolean,
        referer: String,
        origin: String,
    ) {
        if (targetSeg.exists() && targetSeg.length() > 0L) return
        val activeKey = segKey?.takeIf {
            it.method.equals(AES_METHOD, ignoreCase = true) && it.keyUrl.isNotBlank()
        }
        val rawBytes = if (exportedFile != null && exportedFile.exists() && exportedFile.length() > 0L) {
            exportedFile.readBytes()
        } else {
            downloadBytes(segUrl, referer, origin)
        }
        val plainBytes = if (activeKey != null) {
            val keyBytes = keyCache.getOrPut(activeKey.keyUrl) {
                downloadBytes(activeKey.keyUrl, referer, origin)
            }
            decryptAes128(rawBytes, keyBytes, resolveIvBytes(activeKey))
        } else {
            rawBytes
        }
        val cleaned = if (stripNonTs) DownloadRemuxUtils.stripLeadingNonTsGarbage(plainBytes) else plainBytes
        writeBytesAtomically(cleaned, targetSeg)
    }

    private fun resolveIvBytes(segKey: HlsSegmentKey): ByteArray {
        val hex = segKey.ivHex
        if (!hex.isNullOrBlank()) {
            val normalized = hex.padStart(AES_HEX_LEN, '0').takeLast(AES_HEX_LEN)
            return ByteArray(AES_BLOCK_SIZE) { i ->
                val idx = i * 2
                normalized.substring(idx, idx + 2).toInt(HEX_RADIX).toByte()
            }
        }
        val iv = ByteArray(AES_BLOCK_SIZE)
        var seq = segKey.mediaSequence
        for (i in (AES_BLOCK_SIZE - 1) downTo HALF_BLOCK_INDEX) {
            iv[i] = (seq and BYTE_MASK).toByte()
            seq = seq ushr BITS_PER_BYTE
        }
        return iv
    }

    private fun decryptAes128(encrypted: ByteArray, keyBytes: ByteArray, ivBytes: ByteArray): ByteArray {
        require(keyBytes.size == AES_BLOCK_SIZE) { "Invalid AES-128 key length: ${keyBytes.size}" }
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), IvParameterSpec(ivBytes))
        return cipher.doFinal(encrypted)
    }

    private fun tryRemuxSingleToMp4(inputFile: File, outputFile: File): Boolean = runCatching {
        val extractor = MediaExtractor().apply { setDataSource(inputFile.absolutePath) }
        val muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        try {
            val vTrackIdx = findTrackIndex(extractor, MIME_VIDEO_PREFIX) ?: return false
            val aTrackIdx = findTrackIndex(extractor, MIME_AUDIO_PREFIX)
            val muxTrackMap = HashMap<Int, Int>(2)
            extractor.selectTrack(vTrackIdx)
            muxTrackMap[vTrackIdx] = muxer.addTrack(extractor.getTrackFormat(vTrackIdx))
            if (aTrackIdx != null) {
                extractor.selectTrack(aTrackIdx)
                muxTrackMap[aTrackIdx] = muxer.addTrack(extractor.getTrackFormat(aTrackIdx))
            }
            muxer.start()
            copyAllSelectedTracks(extractor, muxer, muxTrackMap)
            muxer.stop()
            true
        } finally {
            runCatching { muxer.release() }
            extractor.release()
        }
    }.onFailure { err ->
        AppLog.w(TAG, "Single-file MP4 remux failed: ${err.message}")
    }.getOrDefault(false)

    private fun tryMuxVideoAndAudio(videoFile: File, audioFile: File, outputFile: File): Boolean = runCatching {
        val videoExtractor = MediaExtractor().apply { setDataSource(videoFile.absolutePath) }
        val audioExtractor = MediaExtractor().apply { setDataSource(audioFile.absolutePath) }
        val muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        try {
            val vTrackIdx = findTrackIndex(videoExtractor, MIME_VIDEO_PREFIX) ?: return false
            val aTrackIdx = findTrackIndex(audioExtractor, MIME_AUDIO_PREFIX) ?: return false
            videoExtractor.selectTrack(vTrackIdx)
            audioExtractor.selectTrack(aTrackIdx)
            val muxVTrack = muxer.addTrack(videoExtractor.getTrackFormat(vTrackIdx))
            val muxATrack = muxer.addTrack(audioExtractor.getTrackFormat(aTrackIdx))
            muxer.start()
            copyInterleavedTracks(videoExtractor, audioExtractor, muxer, muxVTrack, muxATrack)
            muxer.stop()
            true
        } finally {
            runCatching { muxer.release() }
            videoExtractor.release()
            audioExtractor.release()
        }
    }.onFailure { err ->
        AppLog.w(TAG, "Dual-track MP4 mux failed: ${err.message}")
    }.getOrDefault(false)

    private fun validatePlayableVideoFile(file: File): Boolean = runCatching {
        if (!file.exists() || file.length() == 0L) return false
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            val vTrack = findTrackIndex(extractor, MIME_VIDEO_PREFIX) ?: return false
            extractor.selectTrack(vTrack)
            val format = extractor.getTrackFormat(vTrack)
            val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
            val buf = ByteBuffer.allocate(MUXER_BUFFER_BYTES)
            val firstSample = extractor.readSampleData(buf, 0)
            mime.startsWith(MIME_VIDEO_PREFIX) && firstSample > 0
        } finally {
            extractor.release()
        }
    }.getOrDefault(false)

    private fun findTrackIndex(extractor: MediaExtractor, mimePrefix: String): Int? {
        for (i in 0 until extractor.trackCount) {
            val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME).orEmpty()
            if (mime.startsWith(mimePrefix)) return i
        }
        return null
    }

    private fun copyAllSelectedTracks(
        extractor: MediaExtractor,
        muxer: MediaMuxer,
        muxTrackMap: Map<Int, Int>,
    ) {
        val buf = ByteBuffer.allocate(MUXER_BUFFER_BYTES)
        val info = MediaCodec.BufferInfo()
        val normalizer = SharedBasePtsNormalizer()
        while (true) {
            val trackIndex = extractor.sampleTrackIndex
            if (trackIndex < 0) break
            val muxTrack = muxTrackMap[trackIndex]
            if (muxTrack != null) {
                writeOneSample(extractor, muxer, muxTrack, buf, info, normalizer)
            } else {
                extractor.advance()
            }
        }
    }

    private fun copyInterleavedTracks(
        videoExtractor: MediaExtractor,
        audioExtractor: MediaExtractor,
        muxer: MediaMuxer,
        muxVTrack: Int,
        muxATrack: Int,
    ) {
        val buf = ByteBuffer.allocate(MUXER_BUFFER_BYTES)
        val info = MediaCodec.BufferInfo()
        val normalizer = SharedBasePtsNormalizer()
        while (true) {
            val vHas = videoExtractor.sampleTrackIndex >= 0
            val aHas = audioExtractor.sampleTrackIndex >= 0
            if (!vHas && !aHas) break
            val pickVideo = when {
                vHas && aHas ->
                    normalizer.peekAdjustedPts(muxVTrack, videoExtractor.sampleTime) <=
                        normalizer.peekAdjustedPts(muxATrack, audioExtractor.sampleTime)
                vHas -> true
                else -> false
            }
            if (pickVideo) {
                writeOneSample(videoExtractor, muxer, muxVTrack, buf, info, normalizer)
            } else {
                writeOneSample(audioExtractor, muxer, muxATrack, buf, info, normalizer)
            }
        }
    }

    @Suppress("LongParameterList")
    private fun writeOneSample(
        extractor: MediaExtractor,
        muxer: MediaMuxer,
        muxTrackIndex: Int,
        buf: ByteBuffer,
        info: MediaCodec.BufferInfo,
        normalizer: SharedBasePtsNormalizer,
    ) {
        val sampleSize = extractor.readSampleData(buf, 0)
        if (sampleSize < 0) {
            extractor.advance()
            return
        }
        val adjustedPts = normalizer.commitPts(muxTrackIndex, extractor.sampleTime)
        if (adjustedPts != null) {
            info.offset = 0
            info.size = sampleSize
            info.presentationTimeUs = adjustedPts
            info.flags = DownloadRemuxUtils.mapExtractorFlagsToMuxerFlags(extractor.sampleFlags)
            muxer.writeSampleData(muxTrackIndex, buf, info)
        }
        extractor.advance()
    }

    private fun assembleSegments(segFiles: List<File>, outputFile: File) {
        val tmp = File(outputFile.parentFile, "${outputFile.name}.assembling")
        val buf = ByteArray(BUFFER_BYTES)
        FileOutputStream(tmp).use { out ->
            for (seg in segFiles) {
                if (!seg.exists()) continue
                seg.inputStream().use { input ->
                    while (true) {
                        val read = input.read(buf)
                        if (read <= 0) break
                        out.write(buf, 0, read)
                    }
                }
            }
        }
        if (!tmp.renameTo(outputFile)) {
            tmp.copyTo(outputFile, overwrite = true)
            tmp.delete()
        }
    }

    private fun downloadSubtitleIfPresent(
        entity: DownloadEpisodeEntity,
        source: StreamSource,
        epDir: File,
    ): File? {
        val subUrl = (entity.subtitleUrl ?: source.subtitleUrl)?.takeIf { it.isNotBlank() } ?: return null
        val lower = subUrl.substringBefore('?').lowercase()
        val ext = when {
            lower.endsWith(".srt") -> "srt"
            lower.endsWith(".ass") -> "ass"
            lower.endsWith(".ssa") -> "ssa"
            else -> "vtt"
        }
        val subFile = File(epDir, "episode_${sanitizeFileSegment(entity.episodeNumber)}.$ext")
        return runCatching {
            downloadBinary(subUrl, subFile, source.referer, source.origin)
            subFile.takeIf { it.exists() && it.length() > 0L }
        }.getOrNull()
    }

    private fun readWorkMetadata(workDir: File): DownloadWorkMetadata? {
        val file = File(workDir, META_JSON_NAME)
        if (!file.exists() || file.length() == 0L) return null
        return runCatching { json.decodeFromString<DownloadWorkMetadata>(file.readText(Charsets.UTF_8)) }.getOrNull()
    }

    private fun isSameQuality(primary: StreamSource, candidate: StreamSource): Boolean {
        val pH = primary.height.takeIf { it > 0 } ?: QualitySelector.parseHeight(primary.qualityLabel)
        val cH = candidate.height.takeIf { it > 0 } ?: QualitySelector.parseHeight(candidate.qualityLabel)
        if (pH > 0 && cH > 0) return pH == cH
        if (pH > 0 || cH > 0) return false
        return primary.qualityLabel.equals(candidate.qualityLabel, ignoreCase = true)
    }

    private fun DownloadEpisodeEntity.toPrimaryStreamSource(): StreamSource = StreamSource(
        qualityLabel = qualityLabel,
        height = QualitySelector.parseHeight(qualityLabel),
        serverName = "Primary",
        url = streamUrl,
        referer = referer,
        origin = origin,
        isHls = isHls,
        audioUrl = audioUrl,
        subtitleUrl = subtitleUrl,
    )

    private fun fetchText(url: String, referer: String, origin: String): String? {
        val builder = Request.Builder().url(url).get()
        if (referer.isNotBlank()) builder.header(HEADER_REFERER, referer)
        if (origin.isNotBlank()) builder.header(HEADER_ORIGIN, origin)
        return okHttpClient.newCall(builder.build()).execute().use { resp ->
            if (resp.isSuccessful) resp.body?.string() else null
        }
    }

    private fun downloadBytes(url: String, referer: String, origin: String): ByteArray {
        val builder = Request.Builder().url(url).get()
        if (referer.isNotBlank()) builder.header(HEADER_REFERER, referer)
        if (origin.isNotBlank()) builder.header(HEADER_ORIGIN, origin)
        return okHttpClient.newCall(builder.build()).execute().use { resp ->
            if (!resp.isSuccessful) error("HTTP ${resp.code} fetching $url")
            val input = resp.body?.byteStream() ?: error("Empty body for $url")
            val out = ByteArrayOutputStream()
            val buf = ByteArray(BUFFER_BYTES)
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                out.write(buf, 0, read)
            }
            out.toByteArray()
        }
    }

    private fun writeBytesAtomically(bytes: ByteArray, dest: File) {
        val tmp = File(dest.parentFile, "${dest.name}.tmp")
        FileOutputStream(tmp).use { out ->
            out.write(bytes)
        }
        if (!tmp.renameTo(dest)) {
            tmp.copyTo(dest, overwrite = true)
            tmp.delete()
        }
    }

    private fun downloadBinary(url: String, dest: File, referer: String, origin: String) {
        val builder = Request.Builder().url(url).get()
        if (referer.isNotBlank()) builder.header(HEADER_REFERER, referer)
        if (origin.isNotBlank()) builder.header(HEADER_ORIGIN, origin)
        val tmp = File(dest.parentFile, "${dest.name}.tmp")
        okHttpClient.newCall(builder.build()).execute().use { resp ->
            if (!resp.isSuccessful) error("HTTP ${resp.code} fetching $url")
            val input = resp.body?.byteStream() ?: error("Empty body for $url")
            val buf = ByteArray(BUFFER_BYTES)
            FileOutputStream(tmp).use { out ->
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    out.write(buf, 0, read)
                }
            }
        }
        if (!tmp.renameTo(dest)) {
            tmp.copyTo(dest, overwrite = true)
            tmp.delete()
        }
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val mgr = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (mgr.getNotificationChannel(CHANNEL_ID) == null) {
                mgr.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ID,
                        applicationContext.getString(R.string.downloads_channel_name),
                        NotificationManager.IMPORTANCE_LOW,
                    )
                )
            }
        }
    }

    private fun createForegroundInfo(
        notifId: Int,
        animeTitle: String,
        episode: String,
        progress: Int,
    ): ForegroundInfo {
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(animeTitle)
            .setContentText("Downloading Episode $episode ($progress%)")
            .setProgress(PROGRESS_MAX, progress, progress == 0)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(notifId, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(notifId, notification)
        }
    }

    private fun sanitizeFileSegment(raw: String): String {
        return raw.replace(Regex("""[^a-zA-Z0-9._-]"""), "_")
    }

    companion object {
        /** InputData key specifying the [DownloadEpisodeEntity.id] to process. */
        const val KEY_EPISODE_ID = "episode_id"
    }
}
