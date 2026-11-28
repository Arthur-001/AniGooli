package com.anigooli.core.logging

import android.os.Build
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Generates a non-PII device and OS summary header for debugging logs.
 */
object DeviceInfoProvider {
    private val timestampFormatter: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS Z", Locale.US)

    fun buildHeader(versionName: String, versionCode: Int): String {
        val manufacturer = Build.MANUFACTURER.orEmpty().ifBlank { "unknown" }
        val model = Build.MODEL.orEmpty().ifBlank { "unknown" }
        val release = Build.VERSION.RELEASE.orEmpty().ifBlank { "unknown" }
        val sdk = Build.VERSION.SDK_INT
        val abi = Build.SUPPORTED_ABIS.firstOrNull().orEmpty().ifBlank { "unknown" }
        val locale = Locale.getDefault().toLanguageTag()
        val zone = ZoneId.systemDefault().id
        val generated = ZonedDateTime.now().format(timestampFormatter)

        return buildString {
            appendLine("==================================================")
            appendLine("AniGooli Debug Log")
            appendLine("App Version : $versionName ($versionCode)")
            appendLine("Android     : $release (API $sdk)")
            appendLine("Device      : $manufacturer $model ($abi)")
            appendLine("Locale / TZ : $locale | $zone")
            appendLine("Generated   : $generated")
            appendLine("==================================================")
        }
    }
}
