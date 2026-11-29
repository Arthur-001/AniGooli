package com.anigooli.core.logging

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build

private const val EXIT_TAG = "ExitReasonMonitor"
private const val PREFS_NAME = "anigooli_exit_monitor"
private const val KEY_LAST_EXIT_TS = "last_reported_exit_ts"
private const val MAX_EXIT_RECORDS = 5
private const val KB_PER_MB = 1024L

/**
 * Inspects Android's [ActivityManager.getHistoricalProcessExitReasons] on Android 11+ (API 30+)
 * at startup to record previous ANRs, native crashes, uncaught crashes, and OS low-memory kills.
 */
object ExitReasonMonitor {

    fun reportHistoricalExits(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val lastReportedTs = prefs.getLong(KEY_LAST_EXIT_TS, 0L)

            val exits = am.getHistoricalProcessExitReasons(context.packageName, 0, MAX_EXIT_RECORDS)
            val newestFirst = exits.filter { it.timestamp > lastReportedTs }
            if (newestFirst.isEmpty()) return

            newestFirst.asReversed().forEach { info ->
                val reasonLabel = reasonName(info.reason)
                val pssMb = info.pss / KB_PER_MB
                val rssMb = info.rss / KB_PER_MB
                val msg = "Previous process exit: reason=$reasonLabel status=${info.status} " +
                    "pss=${pssMb}MB rss=${rssMb}MB desc=${info.description ?: "none"}"
                if (isAbnormalExit(info.reason)) {
                    AppLog.e(LogChannel.CRASH_ANR, EXIT_TAG, msg)
                } else {
                    AppLog.i(LogChannel.APP, EXIT_TAG, msg)
                }
            }
            val maxTs = newestFirst.maxOf { it.timestamp }
            prefs.edit().putLong(KEY_LAST_EXIT_TS, maxTs).apply()
        }
    }

    private fun isAbnormalExit(reason: Int): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        return when (reason) {
            ApplicationExitInfo.REASON_ANR,
            ApplicationExitInfo.REASON_CRASH,
            ApplicationExitInfo.REASON_CRASH_NATIVE,
            ApplicationExitInfo.REASON_LOW_MEMORY,
            ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE,
            ApplicationExitInfo.REASON_SIGNALED -> true
            else -> false
        }
    }

    private fun reasonName(reason: Int): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return reason.toString()
        return when (reason) {
            ApplicationExitInfo.REASON_ANR -> "ANR"
            ApplicationExitInfo.REASON_CRASH -> "CRASH"
            ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE"
            ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY"
            ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE_USAGE"
            ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED"
            ApplicationExitInfo.REASON_EXIT_SELF -> "EXIT_SELF"
            ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_REQUESTED"
            ApplicationExitInfo.REASON_USER_STOPPED -> "USER_STOPPED"
            ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "PERMISSION_CHANGE"
            ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "INITIALIZATION_FAILURE"
            else -> "REASON_$reason"
        }
    }
}
