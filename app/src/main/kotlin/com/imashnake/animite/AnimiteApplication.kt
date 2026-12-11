package com.imashnake.animite

import android.app.Application
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import coil3.EventListener
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.disk.DiskCache
import coil3.disk.directory
import coil3.memory.MemoryCache
import coil3.request.CachePolicy
import coil3.request.ErrorResult
import coil3.request.ImageRequest
import coil3.request.NullRequestDataException
import coil3.util.DebugLogger
import com.anigooli.core.logging.AnrWatchdog
import com.anigooli.core.logging.AppLog
import com.anigooli.core.logging.AppLogger
import com.anigooli.core.logging.CrashHandler
import com.anigooli.core.logging.ExitReasonMonitor
import com.anigooli.core.logging.LogChannel
import com.anigooli.core.logging.MemoryMonitor
import com.anigooli.core.logging.MemoryTelemetry
import com.anigooli.notifications.ReleaseScheduler
import com.anigooli.streaming.StreamingRepository
import com.imashnake.animite.api.preferences.PreferencesRepository
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import java.io.File
import javax.inject.Inject
import javax.inject.Provider

private const val TAG = "AnimiteApplication"
private const val IMAGE_MEMORY_CACHE_PERCENT = 0.25
private const val IMAGE_DISK_CACHE_MAX_BYTES = 200L * 1024L * 1024L
private const val MAX_COIL_URL_CHARS = 120

@HiltAndroidApp
class AnimiteApplication : Application(), SingletonImageLoader.Factory, Configuration.Provider {

    @Inject
    lateinit var workerFactory: HiltWorkerFactory

    @Inject
    lateinit var appLogger: AppLogger

    @Inject
    lateinit var preferencesRepositoryProvider: Provider<PreferencesRepository>

    @Inject
    lateinit var streamingRepositoryProvider: Provider<StreamingRepository>

    @Inject
    lateinit var releaseSchedulerProvider: Provider<ReleaseScheduler>

    private val appScope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + AppLog.coroutineExceptionHandler(TAG)
    )

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(workerFactory)
            .build()

    override fun onCreate() {
        super.onCreate()
        val metaPrefs = getSharedPreferences(AppUpdateCleanup.PREFS_NAME, MODE_PRIVATE)
        val prevVersionCode = metaPrefs.getInt(AppUpdateCleanup.KEY_LAST_VERSION_CODE, -1)
        val cleanup = AppUpdateCleanup.cleanTransientCachesOnUpdate(
            previousVersionCode = prevVersionCode,
            currentVersionCode = BuildConfig.VERSION_CODE,
            preBufferDir = File(cacheDir, "prebuffer"),
            logsDir = File(filesDir, "logs"),
            logsExportDir = File(cacheDir, "logs_export"),
            onClearActiveLogger = { appLogger.clearLogs() },
        )
        if (cleanup.didRun) {
            metaPrefs.edit().putInt(AppUpdateCleanup.KEY_LAST_VERSION_CODE, BuildConfig.VERSION_CODE).apply()
        }
        appLogger.initialize(BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE)
        if (cleanup.didRun) {
            AppLog.i(
                TAG,
                "Post-update cleanup finished (v${cleanup.previousVersionCode} -> " +
                    "v${cleanup.currentVersionCode}): cleared logs and pre-buffer cache",
            )
        }
        CrashHandler.install()
        ExitReasonMonitor.reportHistoricalExits(this)
        AnrWatchdog.start()
        MemoryMonitor.start(this, appScope)
        AppLog.i(
            TAG,
            "App started: v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) " +
                MemoryTelemetry.formatMemorySummary(this),
        )

        appScope.launch {
            preferencesRepositoryProvider.get().debuggingLogsEnabled
                .filterNotNull()
                .collect { enabled ->
                    appLogger.isEnabled = enabled
                }
        }
        appScope.launch {
            runCatching { streamingRepositoryProvider.get().refreshExtractor(force = false) }
                .onFailure { AppLog.w(TAG, "Startup extractor refresh failed: ${it.message}", it) }
            runCatching { releaseSchedulerProvider.get().syncSchedule() }
                .onFailure { AppLog.w(TAG, "Startup release schedule sync failed: ${it.message}", it) }
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        AppLog.w(TAG, "onTrimMemory(level=$level) ${MemoryTelemetry.formatMemorySummary(this)}")
    }

    override fun onLowMemory() {
        super.onLowMemory()
        AppLog.w(TAG, "onLowMemory() ${MemoryTelemetry.formatMemorySummary(this)}")
    }

    override fun newImageLoader(context: PlatformContext): ImageLoader {
        return ImageLoader.Builder(this)
            .memoryCachePolicy(CachePolicy.ENABLED)
            .diskCachePolicy(CachePolicy.ENABLED)
            .memoryCache {
                MemoryCache.Builder()
                    .maxSizePercent(this, IMAGE_MEMORY_CACHE_PERCENT)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(cacheDir.resolve("coil_image_cache"))
                    .maxSizeBytes(IMAGE_DISK_CACHE_MAX_BYTES)
                    .build()
            }
            .eventListener(
                object : EventListener() {
                    override fun onError(request: ImageRequest, result: ErrorResult) {
                        if (request.data == null || result.throwable is NullRequestDataException) {
                            return
                        }
                        val host = request.data?.toString()?.substringBefore('?')?.take(MAX_COIL_URL_CHARS) ?: "unknown"
                        AppLog.w(
                            LogChannel.API,
                            "CoilImage",
                            "Image load failed ($host): ${result.throwable.message}",
                            result.throwable,
                        )
                    }
                }
            )
            .logger(DebugLogger())
            .build()
    }
}
