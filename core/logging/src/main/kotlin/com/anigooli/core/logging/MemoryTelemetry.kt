package com.anigooli.core.logging

import android.app.ActivityManager
import android.content.Context
import android.os.Debug
import java.io.File
import java.util.Locale

private const val BYTES_PER_MB = 1024L * 1024L
private const val BYTES_PER_MB_DOUBLE = 1024.0 * 1024.0
private const val PERCENT_MAX = 100L

/** Point-in-time snapshot of Java heap, native heap, system RAM, and pre-buffer disk cache usage. */
data class MemorySnapshot(
    /** Used Java heap bytes (`totalMemory - freeMemory`). */
    val heapUsedBytes: Long,
    /** Maximum Java heap bytes allowed for this process (`Runtime.maxMemory()`). */
    val heapMaxBytes: Long,
    /** Native heap bytes currently allocated (`Debug.getNativeHeapAllocatedSize()`). */
    val nativeHeapBytes: Long,
    /** Available device RAM in bytes from [ActivityManager.MemoryInfo], or 0 if unavailable. */
    val sysAvailBytes: Long,
    /** Total device RAM in bytes from [ActivityManager.MemoryInfo], or 0 if unavailable. */
    val sysTotalBytes: Long,
    /** Whether Android reports the system is currently in a low-memory state. */
    val isLowMemory: Boolean,
    /** Current temporary pre-buffer disk cache usage in bytes. */
    val preBufferCacheBytes: Long = 0L,
) {
    /** Used Java heap percentage (`0..100`). */
    val heapPercent: Int
        get() = if (heapMaxBytes > 0L) {
            ((heapUsedBytes * PERCENT_MAX) / heapMaxBytes).toInt().coerceIn(0, PERCENT_MAX.toInt())
        } else {
            0
        }

    /** Formats this snapshot into a single concise log line segment. */
    fun formatCompact(): String {
        val heapUsedMb = heapUsedBytes / BYTES_PER_MB
        val heapMaxMb = heapMaxBytes / BYTES_PER_MB
        val nativeMb = nativeHeapBytes / BYTES_PER_MB
        val preBufMb = String.format(Locale.US, "%.1f", preBufferCacheBytes / BYTES_PER_MB_DOUBLE)
        return buildString {
            append("heap=").append(heapUsedMb).append('/').append(heapMaxMb)
            append("MB(").append(heapPercent).append("%)")
            append(" native=").append(nativeMb).append("MB")
            if (sysTotalBytes > 0L) {
                val availMb = sysAvailBytes / BYTES_PER_MB
                val totalMb = sysTotalBytes / BYTES_PER_MB
                append(" sysAvail=").append(availMb).append('/').append(totalMb)
                append("MB(low=").append(isLowMemory).append(')')
            }
            if (preBufferCacheBytes > 0L) {
                append(" preBufDisk=").append(preBufMb).append("MB")
            }
        }
    }
}

/** Disk storage allocation breakdown for the app's internal and cache directories. */
data class AppStorageSnapshot(
    val filesBytes: Long,
    val cacheBytes: Long,
    val downloadsBytes: Long,
    val preBufferBytes: Long,
    val logsBytes: Long,
) {
    val totalBytes: Long get() = filesBytes + cacheBytes

    fun formatCompact(): String {
        fun mb(bytes: Long): String = String.format(Locale.US, "%.1f", bytes / BYTES_PER_MB_DOUBLE)
        return "diskTotal=${mb(totalBytes)}MB (files=${mb(filesBytes)}MB cache=${mb(cacheBytes)}MB " +
            "downloads=${mb(downloadsBytes)}MB preBuf=${mb(preBufferBytes)}MB logs=${mb(logsBytes)}MB)"
    }
}

/** Captures lightweight process, system memory, and app disk allocation telemetry. */
object MemoryTelemetry {

    /**
     * Captures Java and native heap metrics without requiring a [Context].
     * Safe to call inside uncaught exception handlers and JVM unit tests.
     */
    fun captureLightweight(preBufferCacheBytes: Long = 0L): MemorySnapshot {
        val runtime = Runtime.getRuntime()
        val heapUsed = (runtime.totalMemory() - runtime.freeMemory()).coerceAtLeast(0L)
        val heapMax = runtime.maxMemory().coerceAtLeast(0L)
        val nativeHeap = runCatching { Debug.getNativeHeapAllocatedSize() }.getOrDefault(0L)
        return MemorySnapshot(
            heapUsedBytes = heapUsed,
            heapMaxBytes = heapMax,
            nativeHeapBytes = nativeHeap,
            sysAvailBytes = 0L,
            sysTotalBytes = 0L,
            isLowMemory = false,
            preBufferCacheBytes = preBufferCacheBytes.coerceAtLeast(0L),
        )
    }

    /** Captures Java heap, native heap, and Android system RAM info using [context]. */
    fun capture(context: Context, preBufferCacheBytes: Long = 0L): MemorySnapshot {
        val base = captureLightweight(preBufferCacheBytes)
        val memInfo = ActivityManager.MemoryInfo()
        val ok = runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            if (am != null) {
                am.getMemoryInfo(memInfo)
                true
            } else {
                false
            }
        }.getOrDefault(false)

        return if (ok) {
            base.copy(
                sysAvailBytes = memInfo.availMem.coerceAtLeast(0L),
                sysTotalBytes = memInfo.totalMem.coerceAtLeast(0L),
                isLowMemory = memInfo.lowMemory,
            )
        } else {
            base
        }
    }

    /** Captures app disk storage allocation across internal files, cache, downloads, pre-buffer, and logs. */
    fun captureStorage(context: Context): AppStorageSnapshot {
        val filesBytes = directorySizeBytes(context.filesDir)
        val cacheBytes = directorySizeBytes(context.cacheDir)
        val downloadsBytes = directorySizeBytes(File(context.filesDir, "downloads"))
        val preBufferBytes = directorySizeBytes(File(context.cacheDir, "prebuffer"))
        val logsBytes = directorySizeBytes(File(context.filesDir, "logs"))
        return AppStorageSnapshot(
            filesBytes = filesBytes,
            cacheBytes = cacheBytes,
            downloadsBytes = downloadsBytes,
            preBufferBytes = preBufferBytes,
            logsBytes = logsBytes,
        )
    }

    /** Convenience helper returning a formatted compact memory summary string. */
    fun formatMemorySummary(context: Context, preBufferCacheBytes: Long = 0L): String =
        runCatching { capture(context, preBufferCacheBytes).formatCompact() }
            .getOrElse { captureLightweight(preBufferCacheBytes).formatCompact() }

    private fun directorySizeBytes(root: File): Long {
        if (!root.exists()) return 0L
        return root.walkTopDown()
            .filter { it.isFile }
            .sumOf { it.length() }
    }
}
