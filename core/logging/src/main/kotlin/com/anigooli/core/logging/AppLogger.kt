package com.anigooli.core.logging

import android.content.ContentValues
import android.content.Context
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.io.PrintWriter
import java.io.StringWriter
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

enum class LogLevel(val label: String) {
    INFO("INFO"),
    WARN("WARN"),
    ERROR("ERROR"),
    FATAL("FATAL"),
}

data class LogStats(
    val currentBytes: Long = 0L,
    val archiveBytes: Long = 0L,
    val hasArchive: Boolean = false,
) {
    val totalBytes: Long get() = currentBytes + archiveBytes
}

/**
 * Thread-safe, rotating file logger for critical application events, errors, and crashes.
 * Keeps one active log file (up to 10 MB) and one older rotated backup (`anigooli.log.1`),
 * and merges them into a single file when exporting or sharing.
 */
@Singleton
class AppLogger internal constructor(
    private val logDir: File,
    private val headerProvider: (() -> String)? = null,
    private val maxFileSizeBytes: Long = MAX_FILE_SIZE_BYTES,
) {
    @Inject
    constructor(
        @ApplicationContext context: Context,
    ) : this(
        logDir = File(context.filesDir, LOG_DIR_NAME),
        headerProvider = null,
        maxFileSizeBytes = MAX_FILE_SIZE_BYTES,
    )

    private fun buildHeader(): String =
        headerProvider?.invoke() ?: DeviceInfoProvider.buildHeader(appVersionName, appVersionCode)

    private val lock = Any()
    private val currentFile: File get() = File(logDir, CURRENT_LOG_NAME)
    private val archiveFile: File get() = File(logDir, ARCHIVE_LOG_NAME)

    private var writer: BufferedWriter? = null

    @Volatile
    var isEnabled: Boolean = true

    private val _stats = MutableStateFlow(LogStats())
    val stats: StateFlow<LogStats> = _stats.asStateFlow()

    @Volatile
    private var appVersionName: String = "unknown"

    @Volatile
    private var appVersionCode: Int = 0

    fun initialize(versionName: String, versionCode: Int) {
        appVersionName = versionName
        appVersionCode = versionCode
        AppLog.attach(this)
        synchronized(lock) {
            ensureInitializedLocked()
            refreshStatsLocked()
        }
    }

    fun log(level: LogLevel, tag: String, message: String, throwable: Throwable? = null) {
        if (!isEnabled && level != LogLevel.FATAL) return

        val sanitizedMessage = LogSanitizer.sanitize(message)
        val timestamp = ZonedDateTime.now().format(LINE_TIME_FORMATTER)
        val formatted = buildString {
            append(timestamp)
            append(" [")
            append(level.label)
            append("] [")
            append(tag)
            append("] ")
            append(sanitizedMessage)
            if (throwable != null) {
                append('\n')
                append(LogSanitizer.sanitize(stackTraceString(throwable)).trimEnd())
            }
        }

        mirrorToLogcat(level, tag, sanitizedMessage, throwable)

        synchronized(lock) {
            runCatching {
                ensureInitializedLocked()
                rotateIfNeededLocked(formatted.toByteArray(Charsets.UTF_8).size.toLong() + 1L)
                val activeWriter = writer ?: return@runCatching
                activeWriter.write(formatted)
                activeWriter.newLine()
                if (level == LogLevel.ERROR || level == LogLevel.FATAL) {
                    activeWriter.flush()
                }
                refreshStatsLocked()
            }
        }
    }

    fun flushSync() {
        synchronized(lock) {
            runCatching {
                writer?.flush()
                refreshStatsLocked()
            }
        }
    }

    fun getLogStats(): LogStats {
        synchronized(lock) {
            refreshStatsLocked()
            return _stats.value
        }
    }

    fun clearLogs() {
        synchronized(lock) {
            runCatching {
                writer?.close()
                writer = null
                if (archiveFile.exists()) archiveFile.delete()
                if (currentFile.exists()) currentFile.delete()
                ensureInitializedLocked()
                refreshStatsLocked()
            }
        }
    }

    fun exportMergedLogToCache(context: Context): Result<File> = runCatching {
        val exportDir = File(context.cacheDir, EXPORT_CACHE_DIR).apply { mkdirs() }
        // Clean previous temporary exports so cache does not accumulate.
        exportDir.listFiles()?.forEach { it.delete() }
        val exportFile = File(exportDir, buildExportFileName())
        writeMergedLogsToFile(exportFile)
        exportFile
    }

    fun saveMergedLogToDownloads(context: Context): Result<String> = runCatching {
        val fileName = buildExportFileName()
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, fileName)
            put(MediaStore.Downloads.MIME_TYPE, "text/plain")
            put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/AniGooli")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: error("Failed to create MediaStore download entry")
        try {
            resolver.openOutputStream(uri)?.use { out ->
                writeMergedLogsToStream(out)
            } ?: error("Failed to open output stream for $uri")
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            "${Environment.DIRECTORY_DOWNLOADS}/AniGooli/$fileName"
        } catch (@Suppress("TooGenericExceptionCaught") e: Throwable) {
            resolver.delete(uri, null, null)
            throw e
        }
    }

    internal fun writeMergedLogsToFile(target: File) {
        FileOutputStream(target, false).use { out ->
            writeMergedLogsToStream(out)
        }
    }

    private fun writeMergedLogsToStream(out: java.io.OutputStream) {
        synchronized(lock) {
            runCatching { writer?.flush() }
            if (archiveFile.exists() && archiveFile.length() > 0L) {
                archiveFile.inputStream().use { it.copyTo(out) }
                out.write('\n'.code)
            }
            if (currentFile.exists() && currentFile.length() > 0L) {
                currentFile.inputStream().use { it.copyTo(out) }
            } else {
                out.write(buildHeader().toByteArray(Charsets.UTF_8))
            }
            out.flush()
        }
    }

    private fun ensureInitializedLocked() {
        if (!logDir.exists()) {
            logDir.mkdirs()
        }
        val isNewOrEmpty = !currentFile.exists() || currentFile.length() == 0L
        if (writer == null) {
            writer = BufferedWriter(
                OutputStreamWriter(FileOutputStream(currentFile, true), Charsets.UTF_8)
            )
        }
        if (isNewOrEmpty) {
            writer?.apply {
                write(buildHeader())
                flush()
            }
        }
    }

    private fun rotateIfNeededLocked(incomingBytes: Long) {
        val currentSize = if (currentFile.exists()) currentFile.length() else 0L
        if (currentSize + incomingBytes <= maxFileSizeBytes) return

        writer?.close()
        writer = null
        if (archiveFile.exists()) {
            archiveFile.delete()
        }
        if (currentFile.exists()) {
            currentFile.renameTo(archiveFile)
        }
        ensureInitializedLocked()
    }

    private fun refreshStatsLocked() {
        val currentLen = if (currentFile.exists()) currentFile.length() else 0L
        val archiveLen = if (archiveFile.exists()) archiveFile.length() else 0L
        _stats.value = LogStats(
            currentBytes = currentLen,
            archiveBytes = archiveLen,
            hasArchive = archiveFile.exists() && archiveLen > 0L,
        )
    }

    private fun buildExportFileName(): String {
        val stamp = ZonedDateTime.now().format(EXPORT_NAME_FORMATTER)
        return "anigooli-logs-$stamp.log"
    }

    private fun mirrorToLogcat(level: LogLevel, tag: String, msg: String, throwable: Throwable?) {
        runCatching {
            when (level) {
                LogLevel.INFO -> Log.i(tag, msg)
                LogLevel.WARN -> if (throwable != null) Log.w(tag, msg, throwable) else Log.w(tag, msg)
                LogLevel.ERROR -> if (throwable != null) Log.e(tag, msg, throwable) else Log.e(tag, msg)
                LogLevel.FATAL -> if (throwable != null) Log.wtf(tag, msg, throwable) else Log.wtf(tag, msg)
            }
        }
    }

    private fun stackTraceString(throwable: Throwable): String {
        val sw = StringWriter()
        throwable.printStackTrace(PrintWriter(sw))
        return sw.toString()
    }

    companion object {
        const val MAX_FILE_SIZE_BYTES = 10L * 1024L * 1024L
        private const val LOG_DIR_NAME = "logs"
        private const val EXPORT_CACHE_DIR = "logs_export"
        private const val CURRENT_LOG_NAME = "anigooli.log"
        private const val ARCHIVE_LOG_NAME = "anigooli.log.1"

        private val LINE_TIME_FORMATTER: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS Z", Locale.US)
        private val EXPORT_NAME_FORMATTER: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.US)
    }
}

/**
 * Global static facade for [AppLogger] so non-DI components (network factories, crash handler,
 * top-level helpers) can emit structured logs without needing Hilt injection.
 */
object AppLog {
    @Volatile
    private var logger: AppLogger? = null

    internal fun attach(instance: AppLogger) {
        logger = instance
    }

    fun i(tag: String, message: String) {
        val active = logger
        if (active != null) active.log(LogLevel.INFO, tag, message) else Log.i(tag, message)
    }

    fun w(tag: String, message: String, throwable: Throwable? = null) {
        val active = logger
        if (active != null) {
            active.log(LogLevel.WARN, tag, message, throwable)
        } else if (throwable != null) {
            Log.w(tag, message, throwable)
        } else {
            Log.w(tag, message)
        }
    }

    fun e(tag: String, message: String, throwable: Throwable? = null) {
        val active = logger
        if (active != null) {
            active.log(LogLevel.ERROR, tag, message, throwable)
        } else if (throwable != null) {
            Log.e(tag, message, throwable)
        } else {
            Log.e(tag, message)
        }
    }

    fun f(tag: String, message: String, throwable: Throwable? = null) {
        val active = logger
        if (active != null) {
            active.log(LogLevel.FATAL, tag, message, throwable)
        } else if (throwable != null) {
            Log.wtf(tag, message, throwable)
        } else {
            Log.wtf(tag, message)
        }
    }

    fun flushSync() {
        logger?.flushSync()
    }

    fun coroutineExceptionHandler(tag: String): CoroutineExceptionHandler =
        CoroutineExceptionHandler { _, throwable ->
            e(tag, "Uncaught coroutine exception: ${throwable.message}", throwable)
        }
}
