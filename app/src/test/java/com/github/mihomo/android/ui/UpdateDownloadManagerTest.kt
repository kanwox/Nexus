package com.github.mihomo.android.ui

import com.github.mihomo.android.data.SsrfBlockedException
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class UpdateDownloadManagerTest {

    @Test
    fun `computeUpdateProgressPercent returns null for unknown length and clamps percentage`() {
        assertNull(computeUpdateProgressPercent(1024L, -1L))
        assertNull(computeUpdateProgressPercent(0L, 0L))
        assertEquals(0, computeUpdateProgressPercent(0L, 1000L))
        assertEquals(50, computeUpdateProgressPercent(500L, 1000L))
        assertEquals(100, computeUpdateProgressPercent(1000L, 1000L))
        assertEquals(100, computeUpdateProgressPercent(1500L, 1000L))
    }

    @Test
    fun `canReuseReadyDownload validates matching asset and existing file`() {
        val tempFile = Files.createTempFile("nexus-update-test", ".apk").toFile()
        try {
            val ready = UpdateDownloadUiState.ReadyToInstall(
                assetName = "Nexus-arm64.apk",
                file = tempFile,
                verified = true
            )
            assertTrue(canReuseReadyDownload(ready, "Nexus-arm64.apk"))
            assertTrue(canReuseReadyDownload(ready, null))
            assertFalse(canReuseReadyDownload(ready, "Nexus-armeabi-v7a.apk"))
            assertFalse(canReuseReadyDownload(UpdateDownloadUiState.Idle, "Nexus-arm64.apk"))
            assertFalse(
                canReuseReadyDownload(
                    UpdateDownloadUiState.Downloading("Nexus-arm64.apk", 35),
                    "Nexus-arm64.apk"
                )
            )
        } finally {
            tempFile.delete()
        }

        val missing = UpdateDownloadUiState.ReadyToInstall(
            assetName = "Nexus-arm64.apk",
            file = File(tempFile.absolutePath),
            verified = true
        )
        assertFalse(canReuseReadyDownload(missing, "Nexus-arm64.apk"))
    }

    @Test
    fun `isExpectedHashMissingWhenRequired fails closed whenever release ships a checksum asset`() {
        assertTrue(isExpectedHashMissingWhenRequired(hasSumsAsset = true, expectedHash = null))
        assertTrue(isExpectedHashMissingWhenRequired(hasSumsAsset = true, expectedHash = "   "))
        assertFalse(
            isExpectedHashMissingWhenRequired(
                hasSumsAsset = true,
                expectedHash = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
            )
        )
        assertFalse(isExpectedHashMissingWhenRequired(hasSumsAsset = false, expectedHash = null))
    }

    @Test
    fun `downloadCandidateClients validates mixedPort bounds`() {
        assertEquals(1, UpdateDownloadManager.downloadCandidateClients(mixedPort = 0, vpnRunning = true).size)
        assertEquals(1, UpdateDownloadManager.downloadCandidateClients(mixedPort = 70000, vpnRunning = true).size)
        assertEquals(1, UpdateDownloadManager.downloadCandidateClients(mixedPort = 7890, vpnRunning = false).size)
        assertEquals(2, UpdateDownloadManager.downloadCandidateClients(mixedPort = 7890, vpnRunning = true).size)
    }

    @Test
    fun `createTrustedReleaseRedirectInterceptor rejects untrusted initial and redirect URLs`() {
        val strictClient = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor(createTrustedReleaseRedirectInterceptor())
            .build()

        assertThrows(SsrfBlockedException::class.java) {
            strictClient.newCall(Request.Builder().url("https://raw.githubusercontent.com/x/y/app.apk").build())
                .execute()
                .close()
        }
        assertThrows(SsrfBlockedException::class.java) {
            strictClient.newCall(Request.Builder().url("http://github.com/kanwox/Nexus/app.apk").build())
                .execute()
                .close()
        }

        // Verify redirect hop validation rejects redirects off trusted hosts
        val redirectReply =
            "HTTP/1.1 302 Found\r\n" +
                "Location: https://evil.example.com/hijack.apk\r\n" +
                "Content-Length: 0\r\n" +
                "Connection: close\r\n\r\n"
        ServerSocket(0, 5, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5_000
            val worker = thread(isDaemon = true) {
                runCatching {
                    server.accept().use { socket ->
                        val reader = socket.getInputStream().bufferedReader()
                        var line = reader.readLine()
                        while (!line.isNullOrEmpty()) {
                            line = reader.readLine()
                        }
                        socket.getOutputStream().write(redirectReply.toByteArray(Charsets.US_ASCII))
                        socket.getOutputStream().flush()
                    }
                }
            }
            try {
                val testRedirectClient = OkHttpClient.Builder()
                    .callTimeout(5, TimeUnit.SECONDS)
                    .followRedirects(false)
                    .followSslRedirects(false)
                    .addInterceptor(
                        createTrustedReleaseRedirectInterceptor { url ->
                            url.startsWith("http://127.0.0.1:${server.localPort}/")
                        }
                    )
                    .build()
                assertThrows(SsrfBlockedException::class.java) {
                    testRedirectClient.newCall(
                        Request.Builder().url("http://127.0.0.1:${server.localPort}/release.apk").build()
                    ).execute().close()
                }
            } finally {
                worker.join(5_000)
            }
        }
    }
}
