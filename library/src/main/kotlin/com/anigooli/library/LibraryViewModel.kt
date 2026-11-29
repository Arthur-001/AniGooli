package com.anigooli.library

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.anigooli.core.logging.AppLog
import com.anigooli.core.logging.LogChannel
import com.imashnake.animite.api.anilist.sanitize.media.Media
import com.imashnake.animite.api.preferences.DEFAULT_PERSONAL_LIST_COLUMNS
import com.imashnake.animite.api.preferences.PreferencesRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import javax.inject.Inject

private const val STOP_TIMEOUT_MS = 5_000L

/** Sort modes for the offline personal anime list. */
enum class OfflineListSort(val label: String) {
    RECENTLY_UPDATED("Recently Updated"),
    DATE_ADDED_DESC("Date Added (Newest)"),
    DATE_ADDED_ASC("Date Added (Oldest)"),
    TITLE_ASC("Title A–Z"),
    SCORE_DESC("Highest Score"),
    PROGRESS_DESC("Most Watched"),
}

/** Aggregated genre count for library insights visualization. */
data class GenreStat(
    val genre: GenreEntity,
    val count: Int,
    val fraction: Float,
)

/** UI state for the Library screen's offline personal anime list tab. */
data class OfflineListUiState(
    /** Filtered and sorted anime entries. */
    val entries: List<AnimeWithGenres> = emptyList(),
    /** Total number of anime in the offline library before filtering. */
    val totalCount: Int = 0,
    /** Total anime count per watch status across the entire offline library. */
    val statusCounts: Map<OfflineWatchStatus, Int> = emptyMap(),
    /** Total anime count per genre ID across the entire offline library. */
    val genreCounts: Map<String, Int> = emptyMap(),
    /** Genres with at least one anime, sorted descending by count for visualization. */
    val genreStats: List<GenreStat> = emptyList(),
    /** All available genres (custom + default). */
    val allGenres: List<GenreEntity> = emptyList(),
    /** Active grid column count (2, 3, or 4), persisted in DataStore. */
    val columns: Int = DEFAULT_PERSONAL_LIST_COLUMNS,
    /** Active title language preference (defaults to ENGLISH). */
    val titleLanguage: Media.Language = Media.Language.ENGLISH,
    /** Current offline search query. */
    val searchQuery: String = "",
    /** Selected status filters (empty means all statuses). */
    val selectedStatuses: Set<OfflineWatchStatus> = emptySet(),
    /** Selected genre ID filters (empty means all genres). */
    val selectedGenreIds: Set<String> = emptySet(),
    /** Selected sort order. */
    val sort: OfflineListSort = OfflineListSort.RECENTLY_UPDATED,
) {
    /** Total number of active status and genre filters. */
    val activeFilterCount: Int get() = selectedStatuses.size + selectedGenreIds.size

    /** True when either a search query or any status/genre filter is active. */
    val isFiltered: Boolean get() = searchQuery.isNotBlank() || activeFilterCount > 0
}

/** ViewModel backing [LibraryScreen], [GenreManagerScreen], and [ConflictResolutionScreen]. */
@HiltViewModel
@Suppress("TooManyFunctions")
class LibraryViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val repository: LibraryRepository,
    private val preferencesRepository: PreferencesRepository,
) : ViewModel() {

    private val searchQuery = MutableStateFlow("")
    private val selectedStatuses = MutableStateFlow<Set<OfflineWatchStatus>>(emptySet())
    private val selectedGenreIds = MutableStateFlow<Set<String>>(emptySet())
    private val sortMode = MutableStateFlow(OfflineListSort.RECENTLY_UPDATED)

    /** Summary of the most recent import/restore operation, or null when dismissed. */
    val lastRestoreSummary: StateFlow<RestoreSummary?> = repository.lastRestoreSummary

    /** Currently staged backup/import plan awaiting conflict resolution. */
    val stagedRestorePlan: StateFlow<RestorePlan?> = repository.stagedRestorePlan

    /** All genres streamed for [GenreManagerScreen]. */
    val allGenres: StateFlow<List<GenreEntity>> = repository.observeAllGenres()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), emptyList())

    /** Combined reactive UI state for the offline personal anime list. */
    val uiState: StateFlow<OfflineListUiState> = combine(
        repository.observeAllAnime(),
        repository.observeAllGenres(),
        preferencesRepository.personalListColumns.filterNotNull(),
        preferencesRepository.language.filterNotNull().map { Media.Language.safeValueOf(it) },
        combine(searchQuery, selectedStatuses, selectedGenreIds, sortMode) { q, s, g, sort ->
            FilterParams(q, s, g, sort)
        },
    ) { entries, genres, cols, lang, filter ->
        val filtered = entries.filter { item ->
            val titleMatch = if (filter.query.isBlank()) {
                true
            } else {
                val q = filter.query.trim()
                listOfNotNull(
                    item.anime.titleEnglish,
                    item.anime.titleRomaji,
                    item.anime.titleNative,
                    item.anime.notes,
                ).any { it.contains(q, ignoreCase = true) }
            }
            val statusMatch = filter.statuses.isEmpty() ||
                OfflineWatchStatus.safeParse(item.anime.status) in filter.statuses
            val genreMatch = filter.genreIds.isEmpty() ||
                item.genres.any { it.id in filter.genreIds }
            titleMatch && statusMatch && genreMatch
        }
        val statusCounts = entries
            .groupingBy { OfflineWatchStatus.safeParse(it.anime.status) }
            .eachCount()
        val genreCounts = buildMap<String, Int> {
            entries.forEach { item ->
                item.genres.forEach { genre ->
                    put(genre.id, (get(genre.id) ?: 0) + 1)
                }
            }
        }
        val maxGenreCount = genreCounts.values.maxOrNull()?.coerceAtLeast(1) ?: 1
        val genreStats = genres
            .mapNotNull { genre ->
                val count = genreCounts[genre.id] ?: 0
                if (count > 0) {
                    GenreStat(
                        genre = genre,
                        count = count,
                        fraction = count.toFloat() / maxGenreCount.toFloat(),
                    )
                } else {
                    null
                }
            }
            .sortedByDescending { it.count }

        val sorted = when (filter.sort) {
            OfflineListSort.RECENTLY_UPDATED -> filtered.sortedByDescending { it.anime.updatedAt }
            OfflineListSort.DATE_ADDED_DESC -> filtered.sortedByDescending { it.anime.createdAt }
            OfflineListSort.DATE_ADDED_ASC -> filtered.sortedBy { it.anime.createdAt }
            OfflineListSort.TITLE_ASC -> filtered.sortedBy { resolveDisplayTitle(it.anime, lang).lowercase() }
            OfflineListSort.SCORE_DESC -> filtered.sortedByDescending { it.anime.score ?: -1f }
            OfflineListSort.PROGRESS_DESC -> filtered.sortedByDescending { it.anime.episodesWatched }
        }
        OfflineListUiState(
            entries = sorted,
            totalCount = entries.size,
            statusCounts = statusCounts,
            genreCounts = genreCounts,
            genreStats = genreStats,
            allGenres = genres,
            columns = cols.coerceIn(2, 4),
            titleLanguage = lang,
            searchQuery = filter.query,
            selectedStatuses = filter.statuses,
            selectedGenreIds = filter.genreIds,
            sort = filter.sort,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), OfflineListUiState())

    init {
        viewModelScope.launch {
            repository.ensureDefaultGenresSeeded()
        }
    }

    /** Updates search filter query. */
    fun setSearchQuery(query: String) {
        searchQuery.value = query
    }

    /** Toggles a watch status in the multi-select status filter. */
    fun toggleStatusFilter(status: OfflineWatchStatus) {
        val current = selectedStatuses.value
        val next = if (status in current) current - status else current + status
        selectedStatuses.value = next
        AppLog.i(LogChannel.UI, "LibraryViewModel", "Status filter toggled ${status.name} -> $next")
    }

    /** Toggles a genre ID in the multi-select genre filter. */
    fun toggleGenreFilter(genreId: String) {
        val current = selectedGenreIds.value
        val next = if (genreId in current) current - genreId else current + genreId
        selectedGenreIds.value = next
        AppLog.i(LogChannel.UI, "LibraryViewModel", "Genre filter toggled $genreId -> count=${next.size}")
    }

    /** Clears all active status and genre filters. */
    fun clearFilters() {
        AppLog.i(LogChannel.UI, "LibraryViewModel", "Library filters cleared")
        selectedStatuses.value = emptySet()
        selectedGenreIds.value = emptySet()
    }

    /** Updates sort mode. */
    fun setSort(sort: OfflineListSort) {
        AppLog.i(LogChannel.UI, "LibraryViewModel", "Library sort -> ${sort.name}")
        sortMode.value = sort
    }

    /** Persists 2, 3, or 4 column card layout choice in DataStore. */
    fun setColumns(columns: Int) = viewModelScope.launch {
        AppLog.i(LogChannel.UI, "LibraryViewModel", "Library columns -> $columns")
        preferencesRepository.setPersonalListColumns(columns)
    }

    /** Creates or updates a manual or AniList-linked offline anime entry. */
    fun saveAnime(
        localId: String?,
        anilistId: Int?,
        titleEnglish: String?,
        titleRomaji: String?,
        titleNative: String?,
        coverUrl: String?,
        status: OfflineWatchStatus,
        episodesWatched: Int,
        totalEpisodes: Int?,
        score: Float?,
        notes: String,
        genreIds: List<String>,
        onResult: (Result<Unit>) -> Unit = {},
    ) = viewModelScope.launch {
        val result = repository.saveOfflineAnime(
            localId = localId,
            anilistId = anilistId,
            titleEnglish = titleEnglish,
            titleRomaji = titleRomaji,
            titleNative = titleNative,
            coverUrl = coverUrl,
            status = status,
            episodesWatched = episodesWatched,
            totalEpisodes = totalEpisodes,
            score = score,
            notes = notes,
            genreIds = genreIds,
        )
        onResult(result)
    }

    /** Deletes an anime from the offline list. */
    fun deleteAnime(localId: String) = viewModelScope.launch {
        repository.deleteOfflineAnime(localId)
    }

    /** Copies a user-selected cover image URI into persistent internal app storage. */
    suspend fun importLocalCoverImage(uri: Uri): String? = withContext(Dispatchers.IO) {
        runCatching {
            val dir = File(context.filesDir, "custom_covers").apply { mkdirs() }
            val dst = File(dir, "cover_${UUID.randomUUID()}.jpg")
            context.contentResolver.openInputStream(uri)?.use { input ->
                dst.outputStream().use { out -> input.copyTo(out) }
            }
            dst.absolutePath
        }.getOrNull()
    }

    /** Creates a new custom genre. */
    suspend fun createCustomGenre(name: String, colorHex: String): Result<GenreEntity> =
        repository.createCustomGenre(name, colorHex)

    /** Edits an existing custom genre. */
    suspend fun updateCustomGenre(genreId: String, name: String, colorHex: String): Result<Unit> =
        repository.updateCustomGenre(genreId, name, colorHex)

    /** Deletes a custom genre while preserving anime entries. */
    fun deleteCustomGenre(genreId: String) = viewModelScope.launch {
        repository.deleteCustomGenre(genreId)
    }

    /** Counts anime entries tagged with [genreId]. */
    suspend fun countAnimeForGenre(genreId: String): Int = repository.countAnimeUsingGenre(genreId)

    /** Exports full offline backup JSON into [uri] via SAF. */
    suspend fun exportBackupToUri(uri: Uri): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val payload = repository.exportBackupJson(includePreferences = true)
            context.contentResolver.openOutputStream(uri)?.use { out ->
                out.write(payload.toByteArray(Charsets.UTF_8))
            } ?: error("Unable to open output stream")
        }
    }

    /**
     * Parses an import/backup file at [uri], invokes [onConflictsFound] if interactive resolution is needed,
     * or applies non-conflicting entries directly and surfaces [lastRestoreSummary].
     */
    fun importBackupFromUri(uri: Uri, onConflictsFound: () -> Unit) = viewModelScope.launch {
        val rawText = withContext(Dispatchers.IO) {
            runCatching {
                context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
            }.getOrNull()
        }
        if (rawText == null) {
            repository.publishRestoreSummary(
                RestoreSummary(
                    importedCount = 0,
                    updatedCount = 0,
                    skippedCount = 0,
                    genresImportedCount = 0,
                    quarantinedItems = listOf("Unable to read selected file"),
                    isChecksumMismatch = false,
                )
            )
            return@launch
        }
        val plan = repository.stageImportPlan(rawText)
        if (plan.hasConflicts) {
            onConflictsFound()
        } else {
            repository.applyRestorePlan(
                plan = plan,
                acceptedAnimeConflictIds = emptySet(),
                acceptedGenreConflictIds = emptySet(),
                restorePreferences = true,
            )
        }
    }

    /** Applies user conflict choices inside an atomic Room transaction. */
    fun applyConflictResolution(
        acceptedAnimeConflictIds: Set<String>,
        acceptedGenreConflictIds: Set<String>,
        restorePreferences: Boolean,
        onComplete: () -> Unit,
    ) = viewModelScope.launch {
        val plan = repository.stagedRestorePlan.value ?: return@launch
        repository.applyRestorePlan(
            plan = plan,
            acceptedAnimeConflictIds = acceptedAnimeConflictIds,
            acceptedGenreConflictIds = acceptedGenreConflictIds,
            restorePreferences = restorePreferences,
        )
        onComplete()
    }

    /** Cancels pending conflict resolution. */
    fun cancelConflictResolution() {
        repository.clearStagedRestorePlan()
    }

    /** Dismisses the post-restore summary dialog. */
    fun dismissRestoreSummary() {
        repository.dismissRestoreSummary()
    }

    companion object {
        /** Resolves display title for an offline anime according to the user's [language] preference. */
        fun resolveDisplayTitle(anime: OfflineAnimeEntity, language: Media.Language): String {
            return Media.resolveTitle(
                english = anime.titleEnglish,
                nativeTitle = anime.titleNative,
                romaji = anime.titleRomaji,
                userPreferred = anime.titleEnglish ?: anime.titleRomaji ?: anime.titleNative,
                language = language,
            ) ?: "Untitled"
        }
    }
}

private data class FilterParams(
    val query: String,
    val statuses: Set<OfflineWatchStatus>,
    val genreIds: Set<String>,
    val sort: OfflineListSort,
)
