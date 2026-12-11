package com.anigooli.downloads

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.anigooli.core.logging.AppLog
import com.anigooli.streaming.AudioTrack
import com.anigooli.streaming.StreamSource
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

private const val REPO_TAG = "DownloadRepository"
private const val META_JSON_NAME = "download_meta.json"

/** Extra failover metadata persisted alongside a queued download job. */
@Serializable
data class DownloadWorkMetadata(
    /** Exact same-quality backup sources from the current provider. */
    val backupSources: List<StreamSource> = emptyList(),
    /** Candidate titles used to search alternate providers if all current sources fail. */
    val candidateTitles: List<String> = emptyList(),
    /** Upstream provider ID that originated this download. */
    val providerId: String? = null,
)

/** Repository managing episode downloads, WorkManager scheduling, and local file cleanup. */
@Singleton
class DownloadRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val downloadDao: DownloadDao,
    private val preBufferManager: PreBufferManager,
) {
    private val workManager: WorkManager by lazy { WorkManager.getInstance(context) }
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    /** Streams all parent anime entries with downloaded or queued episodes. */
    fun observeDownloadedAnime(): Flow<List<DownloadedAnimeEntity>> =
        downloadDao.observeDownloadedAnime()

    /** Streams all download episode records. */
    fun observeAllEpisodes(): Flow<List<DownloadEpisodeEntity>> =
        downloadDao.observeAllEpisodes()

    /** Streams download records for a single [anilistId]. */
    fun observeEpisodesForAnime(anilistId: Int): Flow<List<DownloadEpisodeEntity>> =
        downloadDao.observeEpisodesForAnime(anilistId)

    /** Enqueues or starts downloading [episodeNumber] using [source], reusing pre-buffered segments. */
    @Suppress("LongParameterList")
    suspend fun enqueueDownload(
        anilistId: Int,
        animeTitle: String,
        coverUrl: String?,
        episodeNumber: String,
        audioTrack: AudioTrack,
        source: StreamSource,
        includeSubtitle: Boolean = true,
        backupSources: List<StreamSource> = emptyList(),
        candidateTitles: List<String> = emptyList(),
        providerId: String? = null,
    ) = withContext(Dispatchers.IO) {
        val id = episodeDownloadId(anilistId, episodeNumber)
        val animeDir = File(File(context.filesDir, "downloads"), anilistId.toString())
        val safeEp = episodeNumber.replace(Regex("""[^a-zA-Z0-9._-]"""), "_")
        val workDir = File(File(animeDir, "ep_$safeEp"), "work").apply { mkdirs() }
        runCatching {
            val meta = DownloadWorkMetadata(
                backupSources = backupSources,
                candidateTitles = candidateTitles.ifEmpty { listOf(animeTitle) },
                providerId = providerId,
            )
            File(workDir, META_JSON_NAME).writeText(json.encodeToString(meta), Charsets.UTF_8)
        }
        AppLog.i(
            REPO_TAG,
            "Enqueued download id=$id quality=${source.qualityLabel} server=${source.serverName} " +
                "backups=${backupSources.size}",
        )
        downloadDao.upsertAnime(
            DownloadedAnimeEntity(
                anilistId = anilistId,
                title = animeTitle,
                coverUrl = coverUrl,
                folderPath = animeDir.absolutePath,
                updatedAt = System.currentTimeMillis(),
            )
        )
        downloadDao.upsertEpisode(
            DownloadEpisodeEntity(
                id = id,
                anilistId = anilistId,
                animeTitle = animeTitle,
                episodeNumber = episodeNumber,
                qualityLabel = source.qualityLabel,
                audioTrack = audioTrack.name,
                status = DownloadStatus.QUEUED.name,
                bytesDownloaded = 0L,
                totalBytes = 0L,
                completedSegments = 0,
                totalSegments = 0,
                progressPercent = 0,
                videoFilePath = null,
                subtitleFilePath = null,
                streamUrl = source.url,
                referer = source.referer,
                origin = source.origin,
                isHls = source.isHls,
                audioUrl = source.audioUrl,
                subtitleUrl = if (includeSubtitle) source.subtitleUrl else null,
                errorMessage = null,
                createdAt = System.currentTimeMillis(),
            )
        )
        val slotKey = PreBufferPolicy.slotKey(anilistId, episodeNumber, source.qualityLabel, audioTrack.name)
        val allowOffline = preBufferManager.isSlotComplete(slotKey)
        scheduleWorker(id, allowOffline = allowOffline)
    }

    /** Pauses an active download while preserving partial segments/chunks on disk for resume. */
    suspend fun pauseDownload(episodeId: String) = withContext(Dispatchers.IO) {
        AppLog.i(REPO_TAG, "Paused download id=$episodeId")
        workManager.cancelUniqueWork(workName(episodeId))
        downloadDao.updateStatus(episodeId, DownloadStatus.PAUSED.name, null)
    }

    /** Resumes or retries a paused/failed download from its saved checkpoint. */
    suspend fun resumeDownload(episodeId: String) = withContext(Dispatchers.IO) {
        downloadDao.updateStatus(episodeId, DownloadStatus.QUEUED.name, null)
        val ep = downloadDao.getEpisodeById(episodeId)
        val allowOffline = ep != null && preBufferManager.isSlotComplete(
            PreBufferPolicy.slotKey(ep.anilistId, ep.episodeNumber, ep.qualityLabel, ep.audioTrack)
        )
        AppLog.i(REPO_TAG, "Resumed download id=$episodeId allowOffline=$allowOffline")
        scheduleWorker(episodeId, allowOffline = allowOffline)
    }

    /** Deletes a single episode's files from device storage and removes its database entry. */
    suspend fun deleteEpisode(episodeId: String) = withContext(Dispatchers.IO) {
        workManager.cancelUniqueWork(workName(episodeId))
        val ep = downloadDao.getEpisodeById(episodeId) ?: return@withContext
        AppLog.i(REPO_TAG, "Deleting downloaded episode id=$episodeId title=${ep.animeTitle} ep=${ep.episodeNumber}")
        val safeEp = ep.episodeNumber.replace(Regex("""[^a-zA-Z0-9._-]"""), "_")
        val epDir = File(File(File(context.filesDir, "downloads"), ep.anilistId.toString()), "ep_$safeEp")
        epDir.deleteRecursively()
        ep.videoFilePath?.let { File(it).delete() }
        ep.subtitleFilePath?.let { File(it).delete() }
        downloadDao.deleteEpisode(episodeId)

        if (downloadDao.getEpisodesForAnime(ep.anilistId).isEmpty()) {
            File(File(context.filesDir, "downloads"), ep.anilistId.toString()).deleteRecursively()
            downloadDao.deleteAnime(ep.anilistId)
        }
    }

    /** Deletes all downloaded and queued episodes for [anilistId] from device storage. */
    suspend fun deleteAnime(anilistId: Int) = withContext(Dispatchers.IO) {
        val episodes = downloadDao.getEpisodesForAnime(anilistId)
        AppLog.i(REPO_TAG, "Deleting all downloads for anilistId=$anilistId count=${episodes.size}")
        episodes.forEach { workManager.cancelUniqueWork(workName(it.id)) }
        File(File(context.filesDir, "downloads"), anilistId.toString()).deleteRecursively()
        downloadDao.deleteEpisodesForAnime(anilistId)
        downloadDao.deleteAnime(anilistId)
    }

    /** Saves a standalone subtitle file to the device Downloads/AniGooli folder and returns the display path. */
    suspend fun saveSubtitleFile(
        animeTitle: String,
        episodeNumber: String,
        extension: String,
        content: String,
        languageLabel: String? = null,
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val safeTitle = animeTitle.replace(Regex("""[^a-zA-Z0-9._ -]"""), "_").trim().ifBlank { "Anime" }
            val safeEp = episodeNumber.replace(Regex("""[^a-zA-Z0-9._-]"""), "_").ifBlank { "1" }
            val safeLang = languageLabel
                ?.replace(Regex("""[^a-zA-Z0-9._-]"""), "_")
                ?.trim('_')
                ?.takeIf { it.isNotBlank() }
            val cleanExt = extension.trimStart('.').ifBlank { "vtt" }.lowercase()
            val fileName = if (safeLang != null) {
                "${safeTitle}_Ep${safeEp}_${safeLang}.$cleanExt"
            } else {
                "${safeTitle}_Ep${safeEp}.$cleanExt"
            }
            val mimeType = when (cleanExt) {
                "vtt" -> "text/vtt"
                "srt" -> "application/x-subrip"
                else -> "text/plain"
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = context.contentResolver
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                    put(MediaStore.Downloads.MIME_TYPE, mimeType)
                    put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/AniGooli")
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: error("Failed to create MediaStore download entry")
                try {
                    resolver.openOutputStream(uri)?.use { stream ->
                        stream.write(content.toByteArray(Charsets.UTF_8))
                    } ?: error("Failed to open output stream for subtitle")
                    values.clear()
                    values.put(MediaStore.Downloads.IS_PENDING, 0)
                    resolver.update(uri, values, null, null)
                } catch (e: Throwable) {
                    resolver.delete(uri, null, null)
                    throw e
                }
                "Downloads/AniGooli/$fileName"
            } else {
                @Suppress("DEPRECATION")
                val publicDir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                    "AniGooli",
                )
                val targetDir = if (publicDir.exists() || publicDir.mkdirs()) {
                    publicDir
                } else {
                    File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir, "AniGooli")
                        .apply { mkdirs() }
                }
                val outFile = File(targetDir, fileName)
                outFile.writeText(content, Charsets.UTF_8)
                MediaScannerConnection.scanFile(context, arrayOf(outFile.absolutePath), arrayOf(mimeType), null)
                outFile.absolutePath
            }
        }
    }

    /**
     * Copies a completed downloaded episode (and its subtitle file, if present) into the public
     * `Downloads/AniGooli` folder so it is accessible from the device's Files / My Files app.
     */
    suspend fun exportEpisodeToDeviceDownloads(episode: DownloadEpisodeEntity): Result<String> =
        withContext(Dispatchers.IO) {
            runCatching {
                val srcPath = episode.videoFilePath?.takeIf { it.isNotBlank() }
                    ?: error("Downloaded video file path is missing")
                val srcFile = File(srcPath)
                require(srcFile.exists() && srcFile.length() > 0L) {
                    "Downloaded video file does not exist"
                }

                val safeTitle = episode.animeTitle
                    .replace(Regex("""[^a-zA-Z0-9._ -]"""), "_")
                    .trim()
                    .ifBlank { "Anime" }
                val safeEp = episode.episodeNumber
                    .replace(Regex("""[^a-zA-Z0-9._-]"""), "_")
                    .ifBlank { "1" }
                val ext = srcFile.extension.lowercase().ifBlank { "mp4" }
                val videoFileName = "${safeTitle}_Ep${safeEp}.$ext"
                val mimeType = if (ext == "ts") "video/mp2t" else "video/mp4"

                val savedLocation = writeFileToPublicDownloads(
                    srcFile = srcFile,
                    fileName = videoFileName,
                    mimeType = mimeType,
                )

                val subFile = episode.subtitleFilePath
                    ?.takeIf { it.isNotBlank() }
                    ?.let { File(it) }
                    ?.takeIf { it.exists() && it.length() > 0L }
                if (subFile != null) {
                    val subExt = subFile.extension.lowercase().ifBlank { "vtt" }
                    val subMime = when (subExt) {
                        "vtt" -> "text/vtt"
                        "srt" -> "application/x-subrip"
                        else -> "text/plain"
                    }
                    runCatching {
                        writeFileToPublicDownloads(
                            srcFile = subFile,
                            fileName = "${safeTitle}_Ep${safeEp}.$subExt",
                            mimeType = subMime,
                        )
                    }
                }
                savedLocation
            }
        }

    /** Returns a [FileProvider] content URI for sharing a completed downloaded episode directly. */
    fun getShareableVideoUri(episode: DownloadEpisodeEntity): Uri? {
        val path = episode.videoFilePath?.takeIf { it.isNotBlank() } ?: return null
        val file = File(path)
        if (!file.exists() || file.length() == 0L) return null
        return runCatching {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        }.getOrNull()
    }

    private fun writeFileToPublicDownloads(
        srcFile: File,
        fileName: String,
        mimeType: String,
    ): String {
        val bufferSize = 64 * 1024
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, mimeType)
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/AniGooli")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: error("Failed to create MediaStore download entry")
            try {
                resolver.openOutputStream(uri)?.use { out ->
                    srcFile.inputStream().use { input ->
                        input.copyTo(out, bufferSize)
                    }
                } ?: error("Failed to open output stream")
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            } catch (e: Throwable) {
                resolver.delete(uri, null, null)
                throw e
            }
            return "Downloads/AniGooli/$fileName"
        }

        @Suppress("DEPRECATION")
        val publicDir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            "AniGooli",
        )
        val targetDir = if (publicDir.exists() || publicDir.mkdirs()) {
            publicDir
        } else {
            File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir, "AniGooli")
                .apply { mkdirs() }
        }
        val outFile = File(targetDir, fileName)
        srcFile.inputStream().use { input ->
            outFile.outputStream().use { out ->
                input.copyTo(out, bufferSize)
            }
        }
        MediaScannerConnection.scanFile(context, arrayOf(outFile.absolutePath), arrayOf(mimeType), null)
        return outFile.absolutePath
    }

    /** Returns total disk space used by all completed and partial downloads in bytes. */
    suspend fun totalDownloadedBytes(): Long = withContext(Dispatchers.IO) {
        val root = File(context.filesDir, "downloads")
        if (!root.exists()) return@withContext 0L
        root.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    private fun scheduleWorker(episodeId: String, allowOffline: Boolean) {
        val networkType = if (allowOffline) NetworkType.NOT_REQUIRED else NetworkType.CONNECTED
        val request = OneTimeWorkRequestBuilder<EpisodeDownloadWorker>()
            .setInputData(workDataOf(EpisodeDownloadWorker.KEY_EPISODE_ID to episodeId))
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(networkType)
                    .build()
            )
            .build()
        workManager.enqueueUniqueWork(
            workName(episodeId),
            ExistingWorkPolicy.REPLACE,
            request,
        )
    }

    private fun workName(episodeId: String) = "anigooli_dl_$episodeId"

    companion object {
        /** Deterministic database primary key for an episode download. */
        fun episodeDownloadId(anilistId: Int, episodeNumber: String): String =
            "${anilistId}_${episodeNumber.trim()}"
    }
}
