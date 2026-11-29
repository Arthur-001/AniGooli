package com.anigooli.core.logging

import android.os.Debug
import android.os.Handler
import android.os.Looper
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

private const val WATCHDOG_TAG = "AnrWatchdog"
private const val POLL_INTERVAL_MS = 2_000L
private const val FREEZE_THRESHOLD_MS = 4_000L

/**
 * Lightweight main-thread stall / freeze detector.
 * Posts a heartbeat to the main [Looper] and records main-thread stack traces + memory telemetry
 * to [LogChannel.CRASH_ANR] whenever the UI thread stops responding for more than 4 seconds.
 */
object AnrWatchdog {
    private val started = AtomicBoolean(false)
    private val tick = AtomicLong(0L)
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    fun start() {
        if (!started.compareAndSet(false, true)) return
        val thread = Thread(
            { runLoop() },
            "AniGooli-ANR-Watchdog",
        ).apply {
            isDaemon = true
        }
        thread.start()
    }

    private fun runLoop() {
        var lastHandledTick = tick.get()
        var stallStartMs = 0L
        var reportedCurrentStall = false

        while (true) {
            val expectedTick = lastHandledTick + 1L
            mainHandler.post { tick.set(expectedTick) }
            try {
                Thread.sleep(POLL_INTERVAL_MS)
            } catch (_: InterruptedException) {
                return
            }

            val currentTick = tick.get()
            if (currentTick >= expectedTick) {
                if (reportedCurrentStall && stallStartMs > 0L) {
                    val recoveredAfterMs = System.currentTimeMillis() - stallStartMs
                    AppLog.w(
                        LogChannel.CRASH_ANR,
                        WATCHDOG_TAG,
                        "Main thread recovered after ${recoveredAfterMs}ms freeze",
                    )
                }
                lastHandledTick = currentTick
                stallStartMs = 0L
                reportedCurrentStall = false
                continue
            }

            if (Debug.isDebuggerConnected()) continue

            val now = System.currentTimeMillis()
            if (stallStartMs == 0L) {
                stallStartMs = now
            }
            val stalledMs = now - stallStartMs
            if (stalledMs >= FREEZE_THRESHOLD_MS && !reportedCurrentStall) {
                reportedCurrentStall = true
                val mem = runCatching {
                    MemoryTelemetry.captureLightweight().formatCompact()
                }.getOrDefault("mem=unavailable")
                val trace = Looper.getMainLooper().thread.stackTrace
                    .joinToString("\n    at ") { it.toString() }
                AppLog.e(
                    LogChannel.CRASH_ANR,
                    WATCHDOG_TAG,
                    "UI freeze detected (stalled >=${stalledMs}ms) [$mem]\nMain thread stack:\n    at $trace",
                )
                AppLog.flushSync()
            }
        }
    }
}
