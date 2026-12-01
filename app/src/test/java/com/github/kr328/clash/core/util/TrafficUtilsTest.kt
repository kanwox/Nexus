package com.github.kr328.clash.core.util

import org.junit.Assert.assertEquals
import org.junit.Test

class TrafficUtilsTest {

    private fun packHalf(type: Long, data: Long): Long =
        ((type and 0x3L) shl 30) or (data and 0x3FFFFFFFL)

    private fun packTraffic(uploadHalf: Long, downloadHalf: Long): Long =
        (uploadHalf shl 32) or (downloadHalf and 0xFFFFFFFFL)

    @Test
    fun `formatPackedTraffic formats bytes, KB, MB, GB, and rollover boundaries`() {
        assertEquals("0 B", formatPackedTraffic(packHalf(0, 0), isSpeed = false))
        assertEquals("0 KB/s", formatPackedTraffic(packHalf(0, 0), isSpeed = true))
        assertEquals("512 B", formatPackedTraffic(packHalf(0, 512), isSpeed = false))
        assertEquals("512 B/s", formatPackedTraffic(packHalf(0, 512), isSpeed = true))

        // Type 1: KB * 100
        assertEquals("12.5 KB", formatPackedTraffic(packHalf(1, 1250), isSpeed = false))
        assertEquals("12.5 KB/s", formatPackedTraffic(packHalf(1, 1250), isSpeed = true))
        assertEquals("1.5 MB", formatPackedTraffic(packHalf(1, 153_600), isSpeed = false))

        // Type 2: MB * 100
        assertEquals("25.0 MB", formatPackedTraffic(packHalf(2, 2500), isSpeed = false))
        assertEquals("2.00 GB/s", formatPackedTraffic(packHalf(2, 204_800), isSpeed = true))

        // Type 3: GB * 100
        assertEquals("3.25 GB", formatPackedTraffic(packHalf(3, 325), isSpeed = false))
        assertEquals("3.25 GB/s", formatPackedTraffic(packHalf(3, 325), isSpeed = true))
    }

    @Test
    fun `Traffic extension functions unpack upload, download, speeds, raw bytes, and total`() {
        val upHalf = packHalf(1, 100) // 1.0 KB = 1024 B
        val downHalf = packHalf(2, 200) // 2.0 MB = 2 * 1024 * 1024 B
        val packed = packTraffic(upHalf, downHalf)

        assertEquals("1.0 KB", packed.trafficUpload())
        assertEquals("2.0 MB", packed.trafficDownload())
        assertEquals("1.0 KB/s", packed.trafficSpeedUpload())
        assertEquals("2.0 MB/s", packed.trafficSpeedDownload())
        assertEquals(1024L, packed.rawUpload())
        assertEquals(2L * 1024L * 1024L, packed.rawDownload())
        assertEquals("2.0 MB", packed.trafficTotal())
    }

    @Test
    fun `trafficString and formatSpeedString handle negative, zero, and unit thresholds`() {
        assertEquals("0 B", trafficString(-10L))
        assertEquals("0 B", trafficString(0L))
        assertEquals("1023 B", trafficString(1023L))
        assertEquals("1.0 KB", trafficString(1024L))
        assertEquals("1.5 MB", trafficString(1536L * 1024L))
        assertEquals("2.50 GB", trafficString((2.5 * 1024.0 * 1024.0 * 1024.0).toLong()))

        assertEquals("0 KB/s", formatSpeedString(-5L))
        assertEquals("0 KB/s", formatSpeedString(0L))
        assertEquals("500 B/s", formatSpeedString(500L))
        assertEquals("2.0 KB/s", formatSpeedString(2048L))
        assertEquals("10.0 MB/s", formatSpeedString(10L * 1024L * 1024L))
        assertEquals("1.25 GB/s", formatSpeedString((1.25 * 1024.0 * 1024.0 * 1024.0).toLong()))
    }
}
