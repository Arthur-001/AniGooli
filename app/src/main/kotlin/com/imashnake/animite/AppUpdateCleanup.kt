package com.imashnake.animite

import java.io.File

/** Result of checking and cleaning transient caches after an app version update. */
data class CleanupResult(
    /** True when the app version changed and transient caches were cleaned. */
    val didRun: Boolean,
    /** Previously recorded `versionCode`, or `-1` if none was recorded yet. */
    val previousVersionCode: Int,
    /** Currently running `versionCode`. */
    val currentVersionCode: Int,
    /** True when the temporary pre-buffer directory was removed. */
    val clearedPreBuffer: Boolean,
    /** True when the temporary logs/export directories were removed. */
    val clearedLogs: Boolean,
)

/**
 * Cleans transient debugging logs and temporary pre-buffer caches automatically whenever
 * the app updates to a new [BuildConfig.VERSION_CODE], without touching permanent user data.
 */
object AppUpdateCleanup {
    /** SharedPreferences file name storing the last launched app version code. */
    const val PREFS_NAME = "anigooli_app_meta"

    /** SharedPreferences key storing the last launched app version code. */
    const val KEY_LAST_VERSION_CODE = "last_app_version_code"

    /**
     * Deletes [preBufferDir], [logsDir], and [logsExportDir] when [previousVersionCode] differs
     * from [currentVersionCode], invoking [onClearActiveLogger] before removing log files.
     */
    @Suppress("LongParameterList")
    fun cleanTransientCachesOnUpdate(
        previousVersionCode: Int,
        currentVersionCode: Int,
        preBufferDir: File,
        logsDir: File,
        logsExportDir: File,
        onClearActiveLogger: () -> Unit = {},
    ): CleanupResult {
        if (previousVersionCode == currentVersionCode) {
            return CleanupResult(
                didRun = false,
                previousVersionCode = previousVersionCode,
                currentVersionCode = currentVersionCode,
                clearedPreBuffer = false,
                clearedLogs = false,
            )
        }
        runCatching { onClearActiveLogger() }
        val clearedPreBuffer = deleteDirIfExists(preBufferDir)
        val clearedLogs = deleteDirIfExists(logsDir) or deleteDirIfExists(logsExportDir)
        return CleanupResult(
            didRun = true,
            previousVersionCode = previousVersionCode,
            currentVersionCode = currentVersionCode,
            clearedPreBuffer = clearedPreBuffer,
            clearedLogs = clearedLogs,
        )
    }

    private fun deleteDirIfExists(dir: File): Boolean {
        if (!dir.exists()) return false
        return runCatching { dir.deleteRecursively() }.getOrDefault(false)
    }
}
