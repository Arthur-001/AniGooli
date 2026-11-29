package com.anigooli.core.logging

/**
 * Logical log channels, each persisted to its own rotating file (`<fileName>` + `<fileName>.1`,
 * max 5 MB per file) and packaged together into a single `.zip` archive on export/share.
 */
enum class LogChannel(
    val id: String,
    val fileName: String,
) {
    APP("app", "app.log"),
    UI("ui", "ui.log"),
    API("api", "api.log"),
    SEARCH("search", "search.log"),
    PLAYER("player", "player.log"),
    DOWNLOADS("downloads", "downloads.log"),
    CRASH_ANR("crash_anr", "crash_anr.log");

    val archiveFileName: String get() = "$fileName.1"

    companion object {
        private val UI_PREFIXES = listOf(
            "Navigation",
            "SettingsViewModel",
            "ExploreViewModel",
            "LibraryViewModel",
            "ProfileViewModel",
            "AnimeViewModel",
            "MangaViewModel",
            "MediaPageViewModel",
        )
        private val API_PREFIXES = listOf(
            "AniListApi",
            "MalApi",
            "Jikan",
            "CloudflareHttp",
            "StreamingRepository",
            "Extractor",
            "JsExtractor",
            "AppUpdateChecker",
            "CoilImage",
        )
        private val SEARCH_PREFIXES = listOf("ProviderSearch", "SearchViewModel")
        private val PLAYER_PREFIXES = listOf("Player", "LocalHeaderProxy")
        private val DOWNLOAD_PREFIXES = listOf("PreBuffer", "DiskPreBuffer", "Download", "EpisodeDownload")
        private val CRASH_PREFIXES = listOf("CrashHandler", "AnrWatchdog", "ExitReason", "MemoryMonitor")

        /** Infers the appropriate [LogChannel] from a component [tag]. */
        fun fromTag(tag: String): LogChannel = when {
            CRASH_PREFIXES.any { tag.startsWith(it, ignoreCase = true) } -> CRASH_ANR
            PLAYER_PREFIXES.any { tag.startsWith(it, ignoreCase = true) } -> PLAYER
            DOWNLOAD_PREFIXES.any { tag.startsWith(it, ignoreCase = true) } -> DOWNLOADS
            SEARCH_PREFIXES.any { tag.startsWith(it, ignoreCase = true) } -> SEARCH
            API_PREFIXES.any { tag.startsWith(it, ignoreCase = true) } -> API
            UI_PREFIXES.any { tag.startsWith(it, ignoreCase = true) } -> UI
            else -> APP
        }
    }
}
