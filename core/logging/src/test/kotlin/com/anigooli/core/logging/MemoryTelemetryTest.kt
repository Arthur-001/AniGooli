package com.anigooli.core.logging

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryTelemetryTest {

    @Test
    fun `snapshot calculates heap percentage and formats compact summary`() {
        val mb = 1024L * 1024L
        val snap = MemorySnapshot(
            heapUsedBytes = 128L * mb,
            heapMaxBytes = 512L * mb,
            nativeHeapBytes = 42L * mb,
            sysAvailBytes = 3000L * mb,
            sysTotalBytes = 8000L * mb,
            isLowMemory = false,
            preBufferCacheBytes = 150L * mb,
        )
        assertEquals(25, snap.heapPercent)
        val formatted = snap.formatCompact()
        assertTrue(formatted.contains("heap=128/512MB(25%)"))
        assertTrue(formatted.contains("native=42MB"))
        assertTrue(formatted.contains("sysAvail=3000/8000MB(low=false)"))
        assertTrue(formatted.contains("preBufDisk=150.0MB"))
    }

    @Test
    fun `captureLightweight returns valid non-negative metrics on JVM`() {
        val snap = MemoryTelemetry.captureLightweight(preBufferCacheBytes = 10L * 1024L * 1024L)
        assertTrue(snap.heapMaxBytes > 0L)
        assertTrue(snap.heapPercent in 0..100)
        assertTrue(snap.formatCompact().contains("preBufDisk=10.0MB"))
    }
}
