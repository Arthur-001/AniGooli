package com.anigooli.core.logging

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

private const val MONITOR_TAG = "MemoryMonitor"
private const val SAMPLE_INTERVAL_MS = 60_000L
private const val HIGH_HEAP_PERCENT_THRESHOLD = 85

/**
 * Periodically samples Java/native heap, system RAM, and app disk storage allocation.
 * Emits warnings to [LogChannel.CRASH_ANR] when heap usage crosses 85% or the OS reports low memory.
 */
object MemoryMonitor {
    @Volatile
    private var monitorJob: Job? = null

    fun start(context: Context, scope: CoroutineScope) {
        if (monitorJob?.isActive == true) return
        val appContext = context.applicationContext
        monitorJob = scope.launch(Dispatchers.IO) {
            // Initial startup storage breakdown
            logSnapshot(appContext, includeStorage = true)
            while (isActive) {
                delay(SAMPLE_INTERVAL_MS)
                logSnapshot(appContext, includeStorage = true)
            }
        }
    }

    private fun logSnapshot(context: Context, includeStorage: Boolean) {
        val mem = MemoryTelemetry.capture(context)
        val storageText = if (includeStorage) {
            " | " + runCatching { MemoryTelemetry.captureStorage(context).formatCompact() }
                .getOrDefault("disk=unavailable")
        } else {
            ""
        }
        val summary = "${mem.formatCompact()}$storageText"
        if (mem.isLowMemory || mem.heapPercent >= HIGH_HEAP_PERCENT_THRESHOLD) {
            AppLog.w(LogChannel.CRASH_ANR, MONITOR_TAG, "High memory pressure: $summary")
        } else {
            AppLog.i(LogChannel.APP, MONITOR_TAG, "Telemetry: $summary")
        }
    }
}
