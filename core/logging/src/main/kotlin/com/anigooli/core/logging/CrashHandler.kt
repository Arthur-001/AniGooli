package com.anigooli.core.logging

/**
 * Global uncaught exception handler that records fatal crashes synchronously to disk
 * before delegating to the system default handler.
 */
class CrashHandler(
    private val previousHandler: Thread.UncaughtExceptionHandler?,
) : Thread.UncaughtExceptionHandler {

    override fun uncaughtException(thread: Thread, throwable: Throwable) {
        try {
            val memSummary = runCatching {
                MemoryTelemetry.captureLightweight().formatCompact()
            }.getOrDefault("mem=unavailable")
            AppLog.f(
                tag = TAG,
                message = "Uncaught exception on thread '${thread.name}' [$memSummary]",
                throwable = throwable,
            )
            AppLog.flushSync()
        } catch (@Suppress("TooGenericExceptionCaught") _: Throwable) {
            // Never swallow or crash inside the crash handler itself.
        } finally {
            previousHandler?.uncaughtException(thread, throwable)
        }
    }

    companion object {
        private const val TAG = "CrashHandler"

        fun install() {
            val current = Thread.getDefaultUncaughtExceptionHandler()
            if (current !is CrashHandler) {
                Thread.setDefaultUncaughtExceptionHandler(CrashHandler(current))
            }
        }
    }
}
