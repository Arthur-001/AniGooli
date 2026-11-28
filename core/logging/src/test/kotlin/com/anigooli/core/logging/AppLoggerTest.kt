package com.anigooli.core.logging

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class AppLoggerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun sanitizerRedactsSensitiveCredentials() {
        val raw = "Authorization: Bearer abc.def-123\nCookie: session=secret\nhttps://x.test?access_token=xyz&q=anime"
        val sanitized = LogSanitizer.sanitize(raw)

        assertFalse(sanitized.contains("abc.def-123"))
        assertFalse(sanitized.contains("session=secret"))
        assertFalse(sanitized.contains("access_token=xyz"))
        assertTrue(sanitized.contains("[REDACTED]"))
        assertTrue(sanitized.contains("q=anime"))
    }

    @Test
    fun rotationKeepsOneArchiveAndMergesInOrder() {
        val logDir = tempFolder.newFolder("logs")
        val logger = AppLogger(
            logDir = logDir,
            headerProvider = { "HEADER\n" },
            maxFileSizeBytes = 250L,
        )
        logger.initialize("1.9.0", 34)

        repeat(15) { idx ->
            logger.log(LogLevel.INFO, "Test", "event-$idx-payload-padding-to-trigger-rollover")
        }
        logger.flushSync()

        val current = File(logDir, "anigooli.log")
        val archive = File(logDir, "anigooli.log.1")
        assertTrue(current.exists())
        assertTrue(archive.exists())
        assertEquals(2, logDir.listFiles()?.size)

        val merged = tempFolder.newFile("merged.log")
        logger.writeMergedLogsToFile(merged)
        val mergedText = merged.readText()
        assertTrue(mergedText.contains("event-0-"))
        assertTrue(mergedText.contains("event-14-"))
        assertTrue(mergedText.indexOf("event-0-") < mergedText.indexOf("event-14-"))
    }

    @Test
    fun clearLogsDeletesArchiveAndResetsCurrent() {
        val logDir = tempFolder.newFolder("logs_clear")
        val logger = AppLogger(
            logDir = logDir,
            headerProvider = { "HEADER\n" },
            maxFileSizeBytes = 150L,
        )
        logger.initialize("1.9.0", 34)
        repeat(10) { idx ->
            logger.log(LogLevel.ERROR, "Test", "error-$idx-padding-for-rollover")
        }
        logger.flushSync()
        assertTrue(File(logDir, "anigooli.log.1").exists())

        logger.clearLogs()
        val stats = logger.getLogStats()
        assertFalse(stats.hasArchive)
        assertEquals("HEADER\n", File(logDir, "anigooli.log").readText())
    }
}
