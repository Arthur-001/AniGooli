package com.imashnake.animite.settings

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.anigooli.core.logging.AppLog
import com.anigooli.core.logging.AppLogger
import com.anigooli.downloads.PreBufferManager
import com.anigooli.notifications.ReleaseScheduler
import com.anigooli.streaming.ExtractorStatus
import com.anigooli.streaming.StreamingRepository
import com.imashnake.animite.api.anilist.AnilistUserRepository
import com.imashnake.animite.api.anilist.sanitize.media.Media
import com.imashnake.animite.api.anilist.type.ScoreFormat
import com.imashnake.animite.api.preferences.AUDIO_TRACK_JAPANESE
import com.imashnake.animite.api.preferences.CARD_SIZE_COMPACT
import com.imashnake.animite.api.preferences.CENSORSHIP_UNCENSORED
import com.imashnake.animite.api.preferences.DEFAULT_PRE_BUFFER_MB
import com.imashnake.animite.api.preferences.DEFAULT_STREAM_QUALITY
import com.imashnake.animite.api.preferences.PLAYER_IN_APP
import com.imashnake.animite.api.preferences.PreferencesRepository
import com.imashnake.animite.core.model.AnimeList
import com.imashnake.animite.core.model.MangaList
import com.imashnake.animite.core.ui.Density
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import javax.inject.Inject

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
@Suppress("TooManyFunctions")
class SettingsViewModel @Inject constructor(
    private val userRepository: AnilistUserRepository,
    private val preferencesRepository: PreferencesRepository,
    private val streamingRepository: StreamingRepository,
    private val preBufferManager: PreBufferManager,
    private val releaseScheduler: ReleaseScheduler,
    private val appUpdateChecker: AppUpdateChecker,
    private val appLogger: AppLogger,
) : ViewModel() {

    val isLoggedIn = preferencesRepository
        .accessToken
        .map { !it.isNullOrEmpty() }

    val theme = preferencesRepository.theme.filterNotNull()
    val useSystemColorScheme = preferencesRepository.useSystemColorScheme.filterNotNull()
    val isAmoled = preferencesRepository.isAmoled.filterNotNull()
    val density = preferencesRepository.density.filterNotNull()
    val isNsfwEnabled = preferencesRepository.isNsfwEnabled.filterNotNull()
    val allowHentai = preferencesRepository.allowHentai.filterNotNull()
    val language = preferencesRepository.language.filterNotNull()
    val listSize = preferencesRepository.listSize.filterNotNull()
    val isDevOptionsEnabled = preferencesRepository.isDevOptionsEnabled.filterNotNull()
    val debuggingLogsEnabled = preferencesRepository.debuggingLogsEnabled.filterNotNull()
    val logStats = appLogger.stats
    val dayHour = preferencesRepository.dayHour
    val animeList = preferencesRepository.animeListsIndices.map { indices ->
        indices?.map {
            // each int from +-1 to +-5 maps to a AnimeList
            when (it.toInt()) {
                1, -1 -> AnimeList.TRENDING_NOW
                2, -2 -> AnimeList.POPULAR_THIS_SEASON
                3, -3 -> AnimeList.UPCOMING_NEXT_SEASON
                4, -4 -> AnimeList.ALL_TIME_POPULAR
                5, -5 -> AnimeList.NEWLY_ADDED
                else -> null
            }
        }.orEmpty().filterNotNull().toImmutableList()
    }
    val animeListsIndices = preferencesRepository.animeListsIndices.filterNotNull()
    val mangaList = preferencesRepository.mangaListsIndices.map { indices ->
        indices?.map {
            // each int from +-1 to +-3 maps to a MangaList
            when (it.toInt()) {
                1, -1 -> MangaList.TRENDING_NOW
                2, -2 -> MangaList.ALL_TIME_POPULAR
                3, -3 -> MangaList.NEWLY_ADDED
                else -> null
            }
        }.orEmpty().filterNotNull().toImmutableList()
    }
    val mangaListsIndices = preferencesRepository.mangaListsIndices.filterNotNull()
    val showUserDescription = preferencesRepository.showUserDescription.filterNotNull()
    val useProfileColor = preferencesRepository.useProfileColor.filterNotNull()
    val useExpressiveProgressIndicator = preferencesRepository.useExpressiveProgressIndicator.filterNotNull()
    val profileColor = preferencesRepository.profileColor.filterNotNull()
    val scoreFormat = preferencesRepository.scoreFormat.filterNotNull()

    val defaultStreamQuality = preferencesRepository.defaultStreamQuality.map { it ?: DEFAULT_STREAM_QUALITY }
    val defaultAudioTrack = preferencesRepository.defaultAudioTrack.map { it ?: AUDIO_TRACK_JAPANESE }
    val defaultSubtitlesEnabled = preferencesRepository.defaultSubtitlesEnabled.map { it ?: true }
    val autoAddWatchedToMyList = preferencesRepository.autoAddWatchedToMyList.map { it ?: true }
    val preferredPlayer = preferencesRepository.preferredPlayer.map { it ?: PLAYER_IN_APP }
    val preBufferMaxMb = preferencesRepository.preBufferMaxMb.map { it ?: DEFAULT_PRE_BUFFER_MB }
    /** Global setting controlling whether online playback pre-buffers upcoming segments (default true). */
    val preBufferEnabled = preferencesRepository.preBufferEnabled.map { it ?: true }
    val extractorAutoUpdateEnabled = preferencesRepository.extractorAutoUpdateEnabled.map { it ?: true }
    val notificationsEnabled = preferencesRepository.notificationsEnabled.map { it ?: true }
    val hasRequestedNotificationPermission =
        preferencesRepository.hasRequestedNotificationPermission.map { it ?: false }
    val notifyEpisodes = preferencesRepository.notifyEpisodes.map { it ?: true }
    val notifySeasonsMovies = preferencesRepository.notifySeasonsMovies.map { it ?: true }
    val notifyOvas = preferencesRepository.notifyOvas.map { it ?: true }
    val notifyMangas = preferencesRepository.notifyMangas.map { it ?: true }
    /** Global card size preference across Anime, Manga, and Explore pages. */
    val mediaCardSize = preferencesRepository.mediaCardSize.map { it ?: CARD_SIZE_COMPACT }
    /** Global default anime version preference (Uncensored vs Censored). */
    val defaultCensorshipVersion =
        preferencesRepository.defaultCensorshipVersion.map { it ?: CENSORSHIP_UNCENSORED }

    private val _extractorStatus = MutableStateFlow<ExtractorStatus?>(null)
    val extractorStatus = _extractorStatus.asStateFlow()

    private val _isUpdatingExtractor = MutableStateFlow(false)
    val isUpdatingExtractor = _isUpdatingExtractor.asStateFlow()

    val preBufferCacheBytes = preBufferManager.cacheSizeBytes

    private val _availableAppUpdate = MutableStateFlow<AppUpdateInfo?>(null)
    val availableAppUpdate = _availableAppUpdate.asStateFlow()

    private val _isCheckingAppUpdate = MutableStateFlow(false)
    val isCheckingAppUpdate = _isCheckingAppUpdate.asStateFlow()

    private val _appUpdateStatusMessage = MutableStateFlow<String?>(null)
    val appUpdateStatusMessage = _appUpdateStatusMessage.asStateFlow()

    init {
        refreshExtractorStatus()
        refreshCacheSize()
    }

    private fun logSetting(name: String, value: Any?) {
        AppLog.i("SettingsViewModel", "Setting changed: $name=$value")
    }

    fun updateProfileColor(profileColor: String) = viewModelScope.launch(Dispatchers.IO) {
        logSetting("profileColor", profileColor)
        userRepository.updateUser(profileColor = profileColor).collect {
            preferencesRepository.setProfileColor(it.getOrNull()?.options?.profileColor)
        }
    }

    fun updateScoreFormat(scoreFormat: ScoreFormat) = viewModelScope.launch(Dispatchers.IO) {
        logSetting("scoreFormat", scoreFormat.name)
        userRepository.updateUser(scoreFormat = scoreFormat).collect {
            preferencesRepository.setScoreFormat(it.getOrNull()?.mediaListOptions?.scoreFormat?.name)
        }
    }

    fun setTheme(theme: Theme) = viewModelScope.launch(Dispatchers.IO) {
        logSetting("theme", theme.name)
        preferencesRepository.setTheme(theme.name)
    }
    fun setUseSystemColorScheme(useSystemColorScheme: Boolean) = viewModelScope.launch(Dispatchers.IO) {
        logSetting("useSystemColorScheme", useSystemColorScheme)
        preferencesRepository.setUseSystemColorScheme(useSystemColorScheme)
    }

    fun setIsAmoled(isAmoled: Boolean) = viewModelScope.launch(Dispatchers.IO) {
        logSetting("isAmoled", isAmoled)
        preferencesRepository.setIsAmoled(isAmoled)
    }

    fun setDensity(density: Density) = viewModelScope.launch(Dispatchers.IO) {
        logSetting("density", density.name)
        preferencesRepository.setDensity(density.name)
    }

    fun setIsNsfwEnabled(isNsfwEnabled: Boolean) = viewModelScope.launch(Dispatchers.IO) {
        logSetting("isNsfwEnabled", isNsfwEnabled)
        preferencesRepository.setIsNsfwEnabled(isNsfwEnabled)
    }

    fun setAllowHentai(allowHentai: Boolean) = viewModelScope.launch(Dispatchers.IO) {
        logSetting("allowHentai", allowHentai)
        preferencesRepository.setAllowHentai(allowHentai)
    }

    fun setLanguage(language: Media.Language) = viewModelScope.launch(Dispatchers.IO) {
        logSetting("language", language.name)
        preferencesRepository.setLanguage(language.name)
    }

    fun setListSize(listSize: Int) = viewModelScope.launch(Dispatchers.IO) {
        logSetting("listSize", listSize)
        preferencesRepository.setListSize(listSize)
    }

    fun setShowUserDescription(showUserDescription: Boolean) = viewModelScope.launch(Dispatchers.IO) {
        logSetting("showUserDescription", showUserDescription)
        preferencesRepository.setShowUserDescription(showUserDescription)
    }

    fun setUseProfileColor(useProfileColor: Boolean) = viewModelScope.launch(Dispatchers.IO) {
        logSetting("useProfileColor", useProfileColor)
        preferencesRepository.setUseProfileColor(useProfileColor)
    }

    fun setUseExpressiveProgressIndicator(useExpressiveProgressIndicator: Boolean) = viewModelScope.launch(Dispatchers.IO) {
        logSetting("useExpressiveProgressIndicator", useExpressiveProgressIndicator)
        preferencesRepository.setUseExpressiveProgressIndicator(useExpressiveProgressIndicator)
    }

    fun setDevOptions(enabled: Boolean) = viewModelScope.launch(Dispatchers.IO) {
        logSetting("devOptionsEnabled", enabled)
        preferencesRepository.setDevOptionsEnabled(enabled)
    }

    fun setDayHour(dayHour: Float?) = viewModelScope.launch(Dispatchers.IO) {
        val clamped = dayHour?.coerceIn(0f, 23f)
        logSetting("dayHour", clamped)
        preferencesRepository.setDayHour(clamped)
    }

    fun setAnimeListsIndices(from: Int, to: Int) = viewModelScope.launch(Dispatchers.IO) {
        logSetting("animeListsReorder", "$from->$to")
        preferencesRepository.setAnimeListsIndices(from, to)
    }

    fun toggleAnimeList(index: Int) = viewModelScope.launch(Dispatchers.IO) {
        logSetting("toggleAnimeList", index)
        preferencesRepository.toggleAnimeList(index)
    }

    fun resetAnimeLists() = viewModelScope.launch(Dispatchers.IO) {
        logSetting("resetAnimeLists", "reset")
        preferencesRepository.resetAnimeLists()
    }

    fun setMangaListsIndices(from: Int, to: Int) = viewModelScope.launch(Dispatchers.IO) {
        logSetting("mangaListsReorder", "$from->$to")
        preferencesRepository.setMangaListsIndices(from, to)
    }

    fun toggleMangaList(index: Int) = viewModelScope.launch(Dispatchers.IO) {
        logSetting("toggleMangaList", index)
        preferencesRepository.toggleMangaList(index)
    }

    fun resetMangaLists() = viewModelScope.launch(Dispatchers.IO) {
        logSetting("resetMangaLists", "reset")
        preferencesRepository.resetMangaLists()
    }

    fun setDefaultStreamQuality(quality: String) = viewModelScope.launch(Dispatchers.IO) {
        logSetting("defaultStreamQuality", quality)
        preferencesRepository.setDefaultStreamQuality(quality)
    }

    fun setDefaultAudioTrack(track: String) = viewModelScope.launch(Dispatchers.IO) {
        logSetting("defaultAudioTrack", track)
        preferencesRepository.setDefaultAudioTrack(track)
    }

    fun setDefaultSubtitlesEnabled(enabled: Boolean) = viewModelScope.launch(Dispatchers.IO) {
        logSetting("defaultSubtitlesEnabled", enabled)
        preferencesRepository.setDefaultSubtitlesEnabled(enabled)
    }

    /** Persists whether anime reaching 65% active watch time are automatically added to My List. */
    fun setAutoAddWatchedToMyList(enabled: Boolean) = viewModelScope.launch(Dispatchers.IO) {
        logSetting("autoAddWatchedToMyList", enabled)
        preferencesRepository.setAutoAddWatchedToMyList(enabled)
    }

    fun setPreferredPlayer(player: String) = viewModelScope.launch(Dispatchers.IO) {
        logSetting("preferredPlayer", player)
        preferencesRepository.setPreferredPlayer(player)
    }

    fun setPreBufferMaxMb(mb: Int) = viewModelScope.launch(Dispatchers.IO) {
        AppLog.i("SettingsViewModel", "Pre-buffer max cap set to ${mb}MB")
        preferencesRepository.setPreBufferMaxMb(mb)
    }

    /** Toggles automatic video pre-buffering; turning OFF stops active prefetching and clears cache. */
    fun setPreBufferEnabled(enabled: Boolean) = viewModelScope.launch(Dispatchers.IO) {
        AppLog.i("SettingsViewModel", "Pre-buffer video toggled: $enabled")
        preferencesRepository.setPreBufferEnabled(enabled)
        if (!enabled) {
            preBufferManager.clearCacheSuspend()
        }
    }

    fun clearPreBufferCache() = viewModelScope.launch(Dispatchers.IO) {
        AppLog.i("SettingsViewModel", "User requested pre-buffer cache clear")
        preBufferManager.clearCacheSuspend()
    }

    fun refreshCacheSize() = viewModelScope.launch(Dispatchers.IO) {
        preBufferManager.refreshCacheSize()
    }

    fun setExtractorAutoUpdateEnabled(enabled: Boolean) = viewModelScope.launch(Dispatchers.IO) {
        logSetting("extractorAutoUpdateEnabled", enabled)
        preferencesRepository.setExtractorAutoUpdateEnabled(enabled)
    }

    fun refreshExtractorStatus() = viewModelScope.launch(Dispatchers.IO) {
        _extractorStatus.value = streamingRepository.getExtractorStatus()
    }

    fun updateExtractorNow() = viewModelScope.launch(Dispatchers.IO) {
        logSetting("updateExtractorNow", "triggered")
        _isUpdatingExtractor.value = true
        runCatching {
            _extractorStatus.value = streamingRepository.refreshExtractor(force = true)
        }.onFailure { err ->
            AppLog.e("SettingsViewModel", "Manual extractor update failed: ${err.message}", err)
        }
        _isUpdatingExtractor.value = false
    }

    fun setNotificationsEnabled(enabled: Boolean) = viewModelScope.launch(Dispatchers.IO) {
        logSetting("notificationsEnabled", enabled)
        preferencesRepository.setNotificationsEnabled(enabled)
        releaseScheduler.syncSchedule()
    }

    fun markNotificationPermissionRequested() = viewModelScope.launch(Dispatchers.IO) {
        preferencesRepository.setHasRequestedNotificationPermission(true)
    }

    fun setNotifyEpisodes(enabled: Boolean) = viewModelScope.launch(Dispatchers.IO) {
        logSetting("notifyEpisodes", enabled)
        preferencesRepository.setNotifyEpisodes(enabled)
    }

    fun setNotifySeasonsMovies(enabled: Boolean) = viewModelScope.launch(Dispatchers.IO) {
        logSetting("notifySeasonsMovies", enabled)
        preferencesRepository.setNotifySeasonsMovies(enabled)
    }

    fun setNotifyOvas(enabled: Boolean) = viewModelScope.launch(Dispatchers.IO) {
        logSetting("notifyOvas", enabled)
        preferencesRepository.setNotifyOvas(enabled)
    }

    fun setNotifyMangas(enabled: Boolean) = viewModelScope.launch(Dispatchers.IO) {
        logSetting("notifyMangas", enabled)
        preferencesRepository.setNotifyMangas(enabled)
    }

    /** Updates the global media card size preference across Anime, Manga, and Explore. */
    fun setMediaCardSize(size: String) = viewModelScope.launch(Dispatchers.IO) {
        logSetting("mediaCardSize", size)
        preferencesRepository.setMediaCardSize(size)
    }

    /** Updates the global default anime censorship version preference. */
    fun setDefaultCensorshipVersion(version: String) = viewModelScope.launch(Dispatchers.IO) {
        logSetting("defaultCensorshipVersion", version)
        preferencesRepository.setDefaultCensorshipVersion(version)
    }

    /** Checks GitHub Releases once per 24 hours when the app opens. */
    fun checkForAppUpdateIfNeeded(currentVersion: String) = viewModelScope.launch(Dispatchers.IO) {
        val result = appUpdateChecker.checkForUpdate(currentVersion, force = false)
        if (result is AppUpdateCheckResult.UpdateAvailable) {
            AppLog.i("SettingsViewModel", "Auto update check found ${result.info.versionTag}")
            _availableAppUpdate.value = result.info
        }
    }

    /** Manually checks GitHub Releases for a newer app version from Settings. */
    fun checkForAppUpdateNow(currentVersion: String) = viewModelScope.launch(Dispatchers.IO) {
        if (_isCheckingAppUpdate.value) return@launch
        logSetting("checkForAppUpdateNow", currentVersion)
        _isCheckingAppUpdate.value = true
        _appUpdateStatusMessage.value = null
        when (val result = appUpdateChecker.checkForUpdate(currentVersion, force = true)) {
            is AppUpdateCheckResult.UpdateAvailable -> {
                AppLog.i("SettingsViewModel", "Manual update check found ${result.info.versionTag}")
                _availableAppUpdate.value = result.info
                _appUpdateStatusMessage.value = "Update available: ${result.info.versionTag}"
            }
            is AppUpdateCheckResult.UpToDate -> {
                AppLog.i("SettingsViewModel", "Manual update check up-to-date (v$currentVersion)")
                _appUpdateStatusMessage.value = "You are on the latest version (v$currentVersion)"
            }
            is AppUpdateCheckResult.Error -> {
                AppLog.w("SettingsViewModel", "Manual update check failed: ${result.message}")
                _appUpdateStatusMessage.value = "Update check failed: ${result.message}"
            }
            AppUpdateCheckResult.Skipped -> Unit
        }
        _isCheckingAppUpdate.value = false
    }

    /** Dismisses the in-app update notification dialog. */
    fun dismissAppUpdateDialog() {
        _availableAppUpdate.value = null
    }

    /** Enables or pauses non-fatal debugging logs. */
    fun setDebuggingLogsEnabled(enabled: Boolean) = viewModelScope.launch(Dispatchers.IO) {
        logSetting("debuggingLogsEnabled", enabled)
        appLogger.isEnabled = enabled
        preferencesRepository.setDebuggingLogsEnabled(enabled)
    }

    /** Refreshes the displayed log file size stats. */
    fun refreshLogStats() = viewModelScope.launch(Dispatchers.IO) {
        appLogger.getLogStats()
    }

    /** Saves a `.zip` archive of all channel logs into `Downloads/AniGooli/`. */
    fun downloadLogs(context: Context, onResult: (Result<String>) -> Unit) =
        viewModelScope.launch(Dispatchers.IO) {
            AppLog.i("SettingsViewModel", "User requested zipped logs download")
            val result = appLogger.saveLogsZipToDownloads(context)
            result.onFailure { AppLog.e("SettingsViewModel", "Failed to download logs zip: ${it.message}", it) }
            kotlinx.coroutines.withContext(Dispatchers.Main) {
                onResult(result)
            }
        }

    /** Exports a `.zip` archive of all channel logs and launches the Android Sharesheet via FileProvider. */
    fun shareLogs(context: Context, onError: (Throwable) -> Unit) =
        viewModelScope.launch(Dispatchers.IO) {
            AppLog.i("SettingsViewModel", "User requested zipped logs share")
            appLogger.exportLogsZipToCache(context)
                .onSuccess { file ->
                    val uri = FileProvider.getUriForFile(
                        context,
                        "${context.packageName}.fileprovider",
                        file,
                    )
                    val shareIntent = Intent(Intent.ACTION_SEND).apply {
                        type = "application/zip"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        putExtra(Intent.EXTRA_SUBJECT, "AniGooli Debugging Logs (.zip)")
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    kotlinx.coroutines.withContext(Dispatchers.Main) {
                        context.startActivity(Intent.createChooser(shareIntent, "Share Debugging Logs"))
                    }
                }
                .onFailure { err ->
                    AppLog.e("SettingsViewModel", "Failed to share logs zip: ${err.message}", err)
                    kotlinx.coroutines.withContext(Dispatchers.Main) {
                        onError(err)
                    }
                }
        }

    /** Permanently deletes all channel log files and rotated archives. */
    fun clearLogs(onDone: () -> Unit) = viewModelScope.launch(Dispatchers.IO) {
        appLogger.clearLogs()
        AppLog.i("SettingsViewModel", "User cleared all debugging logs")
        kotlinx.coroutines.withContext(Dispatchers.Main) {
            onDone()
        }
    }
}
