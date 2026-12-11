package com.imashnake.animite

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class AppUpdateCleanupTest {

    @Test
    fun `cleans prebuffer and logs on version change without touching permanent downloads`() {
        val root = Files.createTempDirectory("anigooli_update_cleanup").toFile()
        try {
            val preBufferDir = File(root, "cache/prebuffer").apply { mkdirs() }
            val logsDir = File(root, "files/logs").apply { mkdirs() }
            val logsExportDir = File(root, "cache/logs_export").apply { mkdirs() }
            val downloadsDir = File(root, "files/downloads").apply { mkdirs() }

            File(preBufferDir, "slot_1").apply { mkdirs() }.let {
                File(it, "meta.json").writeText("{}")
            }
            File(logsDir, "app.log").writeText("old log")
            File(logsExportDir, "export.zip").writeText("old zip")
            val savedEpisode = File(downloadsDir, "ep1.mp4").apply { writeText("video") }

            var loggerCleared = false
            val result = AppUpdateCleanup.cleanTransientCachesOnUpdate(
                previousVersionCode = 53,
                currentVersionCode = 54,
                preBufferDir = preBufferDir,
                logsDir = logsDir,
                logsExportDir = logsExportDir,
                onClearActiveLogger = { loggerCleared = true },
            )

            assertTrue(result.didRun)
            assertTrue(loggerCleared)
            assertFalse(preBufferDir.exists())
            assertFalse(logsDir.exists())
            assertFalse(logsExportDir.exists())
            assertTrue(savedEpisode.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `skips cleanup when version code has not changed`() {
        val root = Files.createTempDirectory("anigooli_update_noop").toFile()
        try {
            val preBufferDir = File(root, "cache/prebuffer").apply { mkdirs() }
            val logsDir = File(root, "files/logs").apply { mkdirs() }
            val logsExportDir = File(root, "cache/logs_export").apply { mkdirs() }
            val cachedSeg = File(preBufferDir, "seg0.ts").apply { writeText("seg") }
            val activeLog = File(logsDir, "app.log").apply { writeText("log") }

            val result = AppUpdateCleanup.cleanTransientCachesOnUpdate(
                previousVersionCode = 54,
                currentVersionCode = 54,
                preBufferDir = preBufferDir,
                logsDir = logsDir,
                logsExportDir = logsExportDir,
            )

            assertFalse(result.didRun)
            assertTrue(cachedSeg.exists())
            assertTrue(activeLog.exists())
        } finally {
            root.deleteRecursively()
        }
    }
}
