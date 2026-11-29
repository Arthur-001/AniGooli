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
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.io.PrintWriter
import java.io.StringWriter
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.EnumMap
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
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
    val activeChannels: Int = 0,
) {
    val totalBytes: Long get() = currentBytes + archiveBytes
}

/**
 * Thread-safe, multi-channel rotating file logger for critical application events, API calls,
 * search latency, player/download telemetry, and crashes/ANRs.
 *
 * Each [LogChannel] writes to its own `<channel>.log` (up to [maxFileSizeBytes]) and keeps one
 * rotated backup (`<channel>.log.1`). On export or share, all channels and a `device-info.txt`
 * summary are packaged into a single `.zip` archive.
 */
@Singleton
@Suppress("TooManyFunctions")
class AppLogger internal constructor(
    private val logDir: File,
    private val headerProvider: (() -> String)? = null,
    private val maxFileSizeBytes: Long = MAX_FILE_SIZE_BYTES,
    private val appContext: Context? = null,
) {
    @Inject
    constructor(
        @ApplicationContext context: Context,
    ) : this(
        logDir = File(context.filesDir, LOG_DIR_NAME),
        headerProvider = null,
        maxFileSizeBytes = MAX_FILE_SIZE_BYTES,
        appContext = context.applicationContext,
    )

    private class ChannelState(
        val channel: LogChannel,
        val currentFile: File,
        val archiveFile: File,
        var writer: BufferedWriter? = null,
    )

    private val lock = Any()
    private val channels: EnumMap<LogChannel, ChannelState> = EnumMap(LogChannel::class.java)

    @Volatile
    var isEnabled: Boolean = true

    private val _stats = MutableStateFlow(LogStats())
    val stats: StateFlow<LogStats> = _stats.asStateFlow()

    @Volatile
    private var appVersionName: String = "unknown"

    @Volatile
    private var appVersionCode: Int = 0

    private fun buildHeader(channel: LogChannel? = null): String {
        val base = headerProvider?.invoke() ?: DeviceInfoProvider.buildHeader(appVersionName, appVersionCode)
        return if (channel == null) base else "${base}Channel     : ${channel.id}\n"
    }

    fun initialize(versionName: String, versionCode: Int) {
        appVersionName = versionName
        appVersionCode = versionCode
        AppLog.attach(this)
        synchronized(lock) {
            ensureDirLocked()
            // Clean up legacy single-file logs if present so stats reflect active channels accurately.
            File(logDir, LEGACY_LOG_NAME).takeIf { it.exists() }?.delete()
            File(logDir, LEGACY_ARCHIVE_NAME).takeIf { it.exists() }?.delete()
            refreshStatsLocked()
        }
    }

    fun log(
        level: LogLevel,
        tag: String,
        message: String,
        throwable: Throwable? = null,
        channel: LogChannel = LogChannel.fromTag(tag),
    ) {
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
                val state = ensureChannelLocked(channel)
                val incomingBytes = formatted.toByteArray(Charsets.UTF_8).size.toLong() + 1L
                rotateIfNeededLocked(state, incomingBytes)
                val activeWriter = state.writer ?: return@runCatching
                activeWriter.write(formatted)
                activeWriter.newLine()
                activeWriter.flush()
                refreshStatsLocked()
            }
        }
    }

    fun flushSync() {
        synchronized(lock) {
            runCatching {
                channels.values.forEach { it.writer?.flush() }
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
                channels.values.forEach { state ->
                    runCatching { state.writer?.flush() }
                    runCatching { state.writer?.close() }
                    state.writer = null
                }
                channels.clear()
                LogChannel.entries.forEach { ch ->
                    deleteOrTruncateFile(File(logDir, ch.archiveFileName))
                    deleteOrTruncateFile(File(logDir, ch.fileName))
                }
                logDir.listFiles()?.forEach { file ->
                    if (file.isFile) deleteOrTruncateFile(file)
                }
                refreshStatsLocked()
            }
        }
    }

    private fun deleteOrTruncateFile(file: File) {
        if (!file.exists()) return
        if (!file.delete()) {
            // If file is still open by another handle, truncate it to 0 bytes so no stale data remains.
            runCatching {
                FileOutputStream(file, false).use { it.channel.truncate(0L) }
            }
        }
    }

    /** Exports all non-empty channel logs + device/memory summary into a single `.zip` in cacheDir. */
    fun exportLogsZipToCache(context: Context): Result<File> = runCatching {
        val exportDir = File(context.cacheDir, EXPORT_CACHE_DIR).apply { mkdirs() }
        exportDir.listFiles()?.forEach { it.delete() }
        val exportFile = File(exportDir, buildZipFileName())
        writeLogsZipToFile(exportFile)
        exportFile
    }

    /** Saves all non-empty channel logs + device/memory summary as a `.zip` in `Downloads/AniGooli/`. */
    fun saveLogsZipToDownloads(context: Context): Result<String> = runCatching {
        val fileName = buildZipFileName()
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, fileName)
            put(MediaStore.Downloads.MIME_TYPE, "application/zip")
            put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/AniGooli")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: error("Failed to create MediaStore download entry")
        try {
            resolver.openOutputStream(uri)?.use { out ->
                writeLogsZipToStream(out)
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

    internal fun writeLogsZipToFile(target: File) {
        FileOutputStream(target, false).use { out ->
            writeLogsZipToStream(out)
        }
    }

    private fun writeLogsZipToStream(out: OutputStream) {
        synchronized(lock) {
            runCatching { channels.values.forEach { it.writer?.flush() } }
            ZipOutputStream(out).use { zip ->
                val summary = buildDeviceSummary()
                zip.putNextEntry(ZipEntry("device-info.txt"))
                zip.write(summary.toByteArray(Charsets.UTF_8))
                zip.closeEntry()

                LogChannel.entries.forEach { channel ->
                    val archive = File(logDir, channel.archiveFileName)
                    if (archive.exists() && archive.length() > 0L) {
                        addFileToZip(zip, archive.name, archive)
                    }
                    val current = File(logDir, channel.fileName)
                    if (current.exists() && current.length() > 0L) {
                        addFileToZip(zip, current.name, current)
                    }
                }
                zip.finish()
            }
        }
    }

    private fun addFileToZip(zip: ZipOutputStream, entryName: String, file: File) {
        zip.putNextEntry(ZipEntry(entryName))
        file.inputStream().use { it.copyTo(zip) }
        zip.closeEntry()
    }

    private fun buildDeviceSummary(): String = buildString {
        append(buildHeader())
        val mem = if (appContext != null) {
            MemoryTelemetry.formatMemorySummary(appContext)
        } else {
            MemoryTelemetry.captureLightweight().formatCompact()
        }
        appendLine("Memory      : $mem")
        if (appContext != null) {
            val storage = runCatching { MemoryTelemetry.captureStorage(appContext).formatCompact() }
                .getOrDefault("unavailable")
            appendLine("Storage     : $storage")
        }
    }

    private fun ensureDirLocked() {
        if (!logDir.exists()) {
            logDir.mkdirs()
        }
    }

    private fun ensureChannelLocked(channel: LogChannel): ChannelState {
        ensureDirLocked()
        val existing = channels[channel]
        val currentFile = File(logDir, channel.fileName)
        val archiveFile = File(logDir, channel.archiveFileName)
        val state = existing ?: ChannelState(channel, currentFile, archiveFile).also {
            channels[channel] = it
        }
        val isNewOrEmpty = !state.currentFile.exists() || state.currentFile.length() == 0L
        if (state.writer == null) {
            state.writer = BufferedWriter(
                OutputStreamWriter(FileOutputStream(state.currentFile, true), Charsets.UTF_8)
            )
        }
        if (isNewOrEmpty) {
            state.writer?.apply {
                write(buildHeader(channel))
                flush()
            }
        }
        return state
    }

    private fun rotateIfNeededLocked(state: ChannelState, incomingBytes: Long) {
        val currentSize = if (state.currentFile.exists()) state.currentFile.length() else 0L
        if (currentSize + incomingBytes <= maxFileSizeBytes) return

        state.writer?.close()
        state.writer = null
        if (state.archiveFile.exists()) {
            state.archiveFile.delete()
        }
        if (state.currentFile.exists()) {
            state.currentFile.renameTo(state.archiveFile)
        }
        ensureChannelLocked(state.channel)
    }

    private fun refreshStatsLocked() {
        var currentLen = 0L
        var archiveLen = 0L
        var hasArchive = false
        var active = 0
        LogChannel.entries.forEach { ch ->
            val cur = File(logDir, ch.fileName)
            val arc = File(logDir, ch.archiveFileName)
            val curSize = if (cur.exists()) cur.length() else 0L
            val arcSize = if (arc.exists()) arc.length() else 0L
            if (curSize > 0L || arcSize > 0L) active += 1
            currentLen += curSize
            archiveLen += arcSize
            if (arcSize > 0L) hasArchive = true
        }
        _stats.value = LogStats(
            currentBytes = currentLen,
            archiveBytes = archiveLen,
            hasArchive = hasArchive,
            activeChannels = active,
        )
    }

    private fun buildZipFileName(): String {
        val stamp = ZonedDateTime.now().format(EXPORT_NAME_FORMATTER)
        return "anigooli-logs-$stamp.zip"
    }

    private fun mirrorToLogcat(level: LogLevel, tag: String, msg: String, throwable: Throwable?) {
        emitLogcatSafe(level, tag, msg, throwable)
    }

    private fun stackTraceString(throwable: Throwable): String {
        val sw = StringWriter()
        throwable.printStackTrace(PrintWriter(sw))
        return sw.toString()
    }

    companion object {
        const val MAX_FILE_SIZE_BYTES = 5L * 1024L * 1024L
        private const val LOG_DIR_NAME = "logs"
        private const val EXPORT_CACHE_DIR = "logs_export"
        private const val LEGACY_LOG_NAME = "anigooli.log"
        private const val LEGACY_ARCHIVE_NAME = "anigooli.log.1"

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
        logOrFallback(LogLevel.INFO, tag, message)
    }

    fun i(channel: LogChannel, tag: String, message: String) {
        logOrFallback(LogLevel.INFO, tag, message, channel = channel)
    }

    fun w(tag: String, message: String, throwable: Throwable? = null) {
        logOrFallback(LogLevel.WARN, tag, message, throwable)
    }

    fun w(channel: LogChannel, tag: String, message: String, throwable: Throwable? = null) {
        logOrFallback(LogLevel.WARN, tag, message, throwable, channel)
    }

    fun e(tag: String, message: String, throwable: Throwable? = null) {
        logOrFallback(LogLevel.ERROR, tag, message, throwable)
    }

    fun e(channel: LogChannel, tag: String, message: String, throwable: Throwable? = null) {
        logOrFallback(LogLevel.ERROR, tag, message, throwable, channel)
    }

    fun f(tag: String, message: String, throwable: Throwable? = null) {
        logOrFallback(LogLevel.FATAL, tag, message, throwable, LogChannel.CRASH_ANR)
    }

    fun f(channel: LogChannel, tag: String, message: String, throwable: Throwable? = null) {
        logOrFallback(LogLevel.FATAL, tag, message, throwable, channel)
    }

    private fun logOrFallback(
        level: LogLevel,
        tag: String,
        message: String,
        throwable: Throwable? = null,
        channel: LogChannel = LogChannel.fromTag(tag),
    ) {
        val active = logger
        if (active != null) {
            active.log(level, tag, message, throwable, channel)
        } else {
            emitLogcatSafe(level, tag, message, throwable)
        }
    }

    fun flushSync() {
        logger?.flushSync()
    }

    fun coroutineExceptionHandler(tag: String): CoroutineExceptionHandler =
        CoroutineExceptionHandler { _, throwable ->
            e(LogChannel.CRASH_ANR, tag, "Uncaught coroutine exception: ${throwable.message}", throwable)
        }
}

private fun emitLogcatSafe(level: LogLevel, tag: String, msg: String, throwable: Throwable?) {
    runCatching {
        when (level) {
            LogLevel.INFO -> Log.i(tag, msg)
            LogLevel.WARN -> if (throwable != null) Log.w(tag, msg, throwable) else Log.w(tag, msg)
            LogLevel.ERROR -> if (throwable != null) Log.e(tag, msg, throwable) else Log.e(tag, msg)
            LogLevel.FATAL -> if (throwable != null) Log.wtf(tag, msg, throwable) else Log.wtf(tag, msg)
        }
    }
}
