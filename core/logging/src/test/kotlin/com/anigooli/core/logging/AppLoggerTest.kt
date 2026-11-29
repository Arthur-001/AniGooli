package com.anigooli.core.logging

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipInputStream

class AppLoggerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun sanitizerRedactsSensitiveCredentials() {
        val raw = "Authorization: Bearer abc.def-123\nCookie: session=secret\n" +
            "https://x.test?access_token=xyz&q=anime\nip=192.168.1.45 local=127.0.0.1 user=test@example.com"
        val sanitized = LogSanitizer.sanitize(raw)

        assertFalse(sanitized.contains("abc.def-123"))
        assertFalse(sanitized.contains("session=secret"))
        assertFalse(sanitized.contains("access_token=xyz"))
        assertFalse(sanitized.contains("192.168.1.45"))
        assertFalse(sanitized.contains("test@example.com"))
        assertTrue(sanitized.contains("[REDACTED]"))
        assertTrue(sanitized.contains("[IP_REDACTED]"))
        assertTrue(sanitized.contains("[EMAIL_REDACTED]"))
        assertTrue(sanitized.contains("127.0.0.1"))
        assertTrue(sanitized.contains("q=anime"))
    }

    @Test
    fun channelRotationAndZipExportIncludeAllLogs() {
        val logDir = tempFolder.newFolder("logs")
        val logger = AppLogger(
            logDir = logDir,
            headerProvider = { "HEADER\n" },
            maxFileSizeBytes = 350L,
        )
        logger.initialize("1.12.0", 50)

        repeat(6) { idx ->
            logger.log(
                level = LogLevel.INFO,
                tag = "AniListApi",
                message = "api-event-$idx-payload-padding-to-trigger-rollover",
                channel = LogChannel.API,
            )
        }
        logger.log(
            level = LogLevel.INFO,
            tag = "ProviderSearch",
            message = "search-event-ok",
            channel = LogChannel.SEARCH,
        )
        logger.flushSync()

        assertTrue(File(logDir, "api.log").exists())
        assertTrue(File(logDir, "api.log.1").exists())
        assertTrue(File(logDir, "search.log").exists())

        val zipFile = tempFolder.newFile("logs.zip")
        logger.writeLogsZipToFile(zipFile)

        val entries = mutableMapOf<String, String>()
        ZipInputStream(zipFile.inputStream()).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                entries[entry.name] = zis.readBytes().toString(Charsets.UTF_8)
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }

        assertTrue(entries.containsKey("device-info.txt"))
        assertTrue(entries.containsKey("api.log"))
        assertTrue(entries.containsKey("api.log.1"))
        assertTrue(entries.containsKey("search.log"))
        assertTrue(entries["api.log.1"].orEmpty().contains("api-event-0-"))
        assertTrue(entries["api.log"].orEmpty().contains("api-event-5-"))
        assertTrue(entries["search.log"].orEmpty().contains("search-event-ok"))
    }

    @Test
    fun clearLogsDeletesAllChannelsAndArchives() {
        val logDir = tempFolder.newFolder("logs_clear")
        val logger = AppLogger(
            logDir = logDir,
            headerProvider = { "HEADER\n" },
            maxFileSizeBytes = 150L,
        )
        logger.initialize("1.12.0", 50)
        repeat(10) { idx ->
            logger.log(LogLevel.ERROR, "PlayerTelemetry", "error-$idx-padding-for-rollover")
        }
        logger.flushSync()
        assertTrue(File(logDir, "player.log.1").exists())

        logger.clearLogs()
        val stats = logger.getLogStats()
        assertFalse(stats.hasArchive)
        assertEquals(0L, stats.totalBytes)
        assertEquals(0, stats.activeChannels)
    }
}
