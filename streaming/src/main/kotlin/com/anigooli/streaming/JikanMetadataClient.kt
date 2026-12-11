package com.anigooli.streaming

import android.content.Context
import com.anigooli.core.logging.AppLog
import com.anigooli.core.logging.LogChannel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private const val JIKAN_BASE_URL = "https://api.jikan.moe/v4"
private const val JIKAN_CACHE_FILE = "jikan_metadata_cache.json"
private const val MAX_JIKAN_CACHE_ENTRIES = 250
private const val JIKAN_TAG = "JikanClient"
private const val NANOS_PER_MS = 1_000_000L

/** Metadata record retrieved from the public Jikan (MyAnimeList) v4 API including 18+/Ecchi/Erotica titles. */
@Serializable
data class JikanAnimeInfo(
    /** MyAnimeList anime ID. */
    val malId: Int,
    /** Primary display title. */
    val title: String,
    /** Optional English title. */
    val titleEnglish: String? = null,
    /** Optional Japanese native title. */
    val titleJapanese: String? = null,
    /** Cover poster image URL. */
    val coverImageUrl: String? = null,
    /** Full synopsis / description text. */
    val synopsis: String? = null,
    /** Genres including Ecchi, Erotica, Hentai, etc. */
    val genres: List<String> = emptyList(),
    /** Total episode count when known. */
    val episodes: Int? = null,
    /** Average score on 0..10 scale. */
    val score: Double? = null,
    /** Release year when available. */
    val year: Int? = null,
    /** Age rating label (e.g. "Rx - Hentai", "R+ - Mild Nudity"). */
    val rating: String? = null,
    /** Anime format/type (e.g. "TV", "OVA"). */
    val type: String? = null,
)

@Serializable
private data class JikanSingleResponse(
    val data: JikanAnimeDto? = null,
)

@Serializable
private data class JikanSearchResponse(
    val data: List<JikanAnimeDto> = emptyList(),
)

@Serializable
private data class JikanEpisodesResponse(
    val data: List<JikanEpisodeDto> = emptyList(),
)

@Serializable
private data class JikanAnimeDto(
    @SerialName("mal_id") val malId: Int = 0,
    val title: String = "",
    @SerialName("title_english") val titleEnglish: String? = null,
    @SerialName("title_japanese") val titleJapanese: String? = null,
    val images: JikanImagesDto? = null,
    val synopsis: String? = null,
    val genres: List<JikanNamedDto> = emptyList(),
    @SerialName("explicit_genres") val explicitGenres: List<JikanNamedDto> = emptyList(),
    val episodes: Int? = null,
    val score: Double? = null,
    val year: Int? = null,
    val rating: String? = null,
    val type: String? = null,
)

@Serializable
private data class JikanImagesDto(
    val jpg: JikanImageUrlsDto? = null,
    val webp: JikanImageUrlsDto? = null,
)

@Serializable
private data class JikanImageUrlsDto(
    @SerialName("large_image_url") val largeImageUrl: String? = null,
    @SerialName("image_url") val imageUrl: String? = null,
)

@Serializable
private data class JikanNamedDto(
    val name: String = "",
)

@Serializable
private data class JikanEpisodeDto(
    @SerialName("mal_id") val malId: Int = 0,
    val title: String? = null,
)

@Serializable
private data class JikanDiskCache(
    val byMalId: Map<Int, JikanAnimeInfo> = emptyMap(),
    val byQuery: Map<String, List<JikanAnimeInfo>> = emptyMap(),
)

/**
 * Client for querying Jikan (MAL) v4 anime metadata and episode names,
 * including Ecchi / Erotica / Hentai entries not always exposed by standard AniList queries.
 */
@Singleton
class JikanMetadataClient @Inject constructor(
    private val okHttpClient: OkHttpClient,
    @ApplicationContext private val context: Context,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val cacheLock = Any()
    private val malIdCache = ConcurrentHashMap<Int, JikanAnimeInfo>()
    private val queryCache = ConcurrentHashMap<String, List<JikanAnimeInfo>>()
    @Volatile
    private var diskCacheLoaded = false

    /** Fetches detailed anime metadata by MyAnimeList ID, using persistent cache unless [forceRefresh] is true. */
    suspend fun fetchByMalId(malId: Int, forceRefresh: Boolean = false): JikanAnimeInfo? =
        withContext(Dispatchers.IO) {
            if (malId <= 0) return@withContext null
            ensureDiskCacheLoaded()
            if (!forceRefresh) {
                malIdCache[malId]?.let { return@withContext it }
            }
            val fetched = runCatching {
                val body = get("$JIKAN_BASE_URL/anime/$malId") ?: return@runCatching null
                json.decodeFromString<JikanSingleResponse>(body).data?.toInfo()
            }.onFailure { if (it is CancellationException) throw it }.getOrNull()
            if (fetched != null) {
                malIdCache[malId] = fetched
                persistDiskCache()
            }
            fetched ?: malIdCache[malId]
        }

    /** Searches Jikan v4 with `sfw=false` so Ecchi/Erotica/Hentai metadata and covers resolve cleanly. */
    suspend fun searchAnime(
        query: String,
        limit: Int = 10,
        forceRefresh: Boolean = false,
    ): List<JikanAnimeInfo> =
        withContext(Dispatchers.IO) {
            val trimmed = query.trim()
            if (trimmed.isEmpty()) return@withContext emptyList()
            val normalizedKey = "${trimmed.lowercase()}|$limit"
            ensureDiskCacheLoaded()
            if (!forceRefresh) {
                queryCache[normalizedKey]?.let { return@withContext it }
            }
            val fetched = runCatching {
                val encoded = URLEncoder.encode(trimmed, "UTF-8")
                val url = "$JIKAN_BASE_URL/anime?q=$encoded&sfw=false&limit=${limit.coerceIn(1, 25)}"
                val body = get(url) ?: return@runCatching emptyList()
                json.decodeFromString<JikanSearchResponse>(body).data.map { it.toInfo() }
            }.onFailure { if (it is CancellationException) throw it }.getOrDefault(emptyList())
            if (fetched.isNotEmpty()) {
                queryCache[normalizedKey] = fetched
                fetched.forEach { info ->
                    if (info.malId > 0) malIdCache[info.malId] = info
                }
                persistDiskCache()
            }
            fetched.ifEmpty { queryCache[normalizedKey].orEmpty() }
        }

    private fun ensureDiskCacheLoaded() {
        if (diskCacheLoaded) return
        synchronized(cacheLock) {
            if (diskCacheLoaded) return
            runCatching {
                val file = File(context.cacheDir, JIKAN_CACHE_FILE)
                if (file.isFile) {
                    val decoded = json.decodeFromString<JikanDiskCache>(file.readText())
                    malIdCache.putAll(decoded.byMalId)
                    queryCache.putAll(decoded.byQuery)
                }
            }
            diskCacheLoaded = true
        }
    }

    private fun persistDiskCache() {
        synchronized(cacheLock) {
            runCatching {
                val trimmedByMal = malIdCache.entries
                    .take(MAX_JIKAN_CACHE_ENTRIES)
                    .associate { it.key to it.value }
                val trimmedByQuery = queryCache.entries
                    .take(MAX_JIKAN_CACHE_ENTRIES)
                    .associate { it.key to it.value }
                val payload = json.encodeToString(
                    JikanDiskCache.serializer(),
                    JikanDiskCache(byMalId = trimmedByMal, byQuery = trimmedByQuery),
                )
                File(context.cacheDir, JIKAN_CACHE_FILE).writeText(payload)
            }
        }
    }

    /** Fetches episode titles for [malId] at [page] (100 episodes per page on Jikan v4). */
    suspend fun fetchEpisodeTitles(malId: Int, page: Int = 1): Map<String, String> =
        withContext(Dispatchers.IO) {
            if (malId <= 0 || page < 1) return@withContext emptyMap()
            runCatching {
                val body = get("$JIKAN_BASE_URL/anime/$malId/episodes?page=$page")
                    ?: return@runCatching emptyMap()
                val items = json.decodeFromString<JikanEpisodesResponse>(body).data
                buildMap {
                    items.forEach { ep ->
                        val title = ep.title?.trim()
                        if (ep.malId > 0 && !title.isNullOrEmpty()) {
                            put(ep.malId.toString(), title)
                        }
                    }
                }
            }.onFailure { if (it is CancellationException) throw it }.getOrDefault(emptyMap())
        }

    private suspend fun get(url: String): String? = suspendCancellableCoroutine { cont ->
        val startNs = System.nanoTime()
        val req = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .header("User-Agent", ExtractorConfig.DEFAULT_USER_AGENT)
            .build()
        val endpoint = req.url.encodedPath
        val call = okHttpClient.newCall(req)
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(
            object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    val ms = (System.nanoTime() - startNs) / NANOS_PER_MS
                    if (!call.isCanceled()) {
                        AppLog.w(LogChannel.API, JIKAN_TAG, "GET $endpoint failed (${ms}ms): ${e.message}", e)
                    }
                    if (cont.isActive) {
                        cont.resumeWithException(e)
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use { resp ->
                        val ms = (System.nanoTime() - startNs) / NANOS_PER_MS
                        try {
                            val result = if (!resp.isSuccessful) {
                                AppLog.w(LogChannel.API, JIKAN_TAG, "GET $endpoint -> HTTP ${resp.code} (${ms}ms)")
                                null
                            } else {
                                AppLog.i(LogChannel.API, JIKAN_TAG, "GET $endpoint -> HTTP ${resp.code} (${ms}ms)")
                                resp.body?.string()
                            }
                            if (cont.isActive) {
                                cont.resume(result)
                            }
                        } catch (e: IOException) {
                            AppLog.w(LogChannel.API, JIKAN_TAG, "GET $endpoint read failed (${ms}ms): ${e.message}", e)
                            if (cont.isActive) {
                                cont.resumeWithException(e)
                            }
                        }
                    }
                }
            }
        )
    }

    private fun JikanAnimeDto.toInfo(): JikanAnimeInfo {
        val cover = images?.webp?.largeImageUrl
            ?: images?.jpg?.largeImageUrl
            ?: images?.webp?.imageUrl
            ?: images?.jpg?.imageUrl
        val combinedGenres = (genres + explicitGenres)
            .map { it.name.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        return JikanAnimeInfo(
            malId = malId,
            title = title.ifBlank { titleEnglish ?: titleJapanese.orEmpty() },
            titleEnglish = titleEnglish,
            titleJapanese = titleJapanese,
            coverImageUrl = cover,
            synopsis = synopsis,
            genres = combinedGenres,
            episodes = episodes,
            score = score,
            year = year,
            rating = rating,
            type = type,
        )
    }
}
