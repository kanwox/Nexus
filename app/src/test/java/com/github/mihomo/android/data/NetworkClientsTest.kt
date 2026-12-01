package com.github.mihomo.android.data

import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.UnknownHostException
import kotlin.concurrent.thread

class NetworkClientsTest {

    @Test
    fun `localProxyClient rejects invalid proxy port`() {
        assertThrows(IllegalArgumentException::class.java) {
            NetworkClients.localProxyClient(
                port = 0,
                connectTimeoutSec = 5,
                readTimeoutSec = 5,
                callTimeoutSec = 5,
                allowPrivateSupplier = { false }
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            NetworkClients.localProxyClient(
                port = 70000,
                connectTimeoutSec = 5,
                readTimeoutSec = 5,
                callTimeoutSec = 5,
                allowPrivateSupplier = { false }
            )
        }
    }

    @Test
    fun `localProxyClient blocks DNS rebinding to loopback or metadata before reaching proxy`() {
        val client = NetworkClients.localProxyClient(
            port = 18080,
            connectTimeoutSec = 2,
            readTimeoutSec = 2,
            callTimeoutSec = 5,
            allowPrivateSupplier = { false },
            preFlightDnsResolver = { listOf(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))) }
        )
        assertThrows(SsrfBlockedDnsException::class.java) {
            client.newCall(Request.Builder().url("https://rebind.example.com/sub").build())
                .execute()
                .close()
        }

        val fakeIpClient = NetworkClients.localProxyClient(
            port = 18080,
            connectTimeoutSec = 2,
            readTimeoutSec = 2,
            callTimeoutSec = 5,
            allowPrivateSupplier = { true },
            preFlightDnsResolver = { listOf(InetAddress.getByAddress(byteArrayOf(198.toByte(), 18, 0, 1))) }
        )
        assertThrows(SsrfBlockedDnsException::class.java) {
            fakeIpClient.newCall(Request.Builder().url("https://fakeip.example.com/sub").build())
                .execute()
                .close()
        }
    }

    @Test
    fun `localProxyClient enforces optional allowedHosts and HTTPS-only constraints`() {
        val client = NetworkClients.localProxyClient(
            port = 18080,
            connectTimeoutSec = 2,
            readTimeoutSec = 2,
            callTimeoutSec = 5,
            allowPrivateSupplier = { false },
            requireHttpsOnly = true,
            allowedHosts = setOf("api.github.com", "github.com")
        )
        assertThrows(SsrfBlockedException::class.java) {
            client.newCall(Request.Builder().url("https://evil.example.com/payload.apk").build())
                .execute()
                .close()
        }
        assertThrows(SsrfBlockedException::class.java) {
            client.newCall(Request.Builder().url("http://github.com/kanwox/Nexus").build())
                .execute()
                .close()
        }
    }

    @Test
    fun `localProxyClient falls through gracefully when local DNS cannot resolve a proxied domain`() {
        val okReply = "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok"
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
                        socket.getOutputStream().write(okReply.toByteArray(Charsets.US_ASCII))
                        socket.getOutputStream().flush()
                    }
                }
            }
            try {
                val client = NetworkClients.localProxyClient(
                    port = server.localPort,
                    connectTimeoutSec = 2,
                    readTimeoutSec = 2,
                    callTimeoutSec = 5,
                    allowPrivateSupplier = { false },
                    preFlightDnsResolver = { throw UnknownHostException("blocked by local resolver") }
                )
                client.newCall(Request.Builder().url("http://blocked-locally.example.com/sub").build())
                    .execute()
                    .use { resp ->
                        assertEquals(200, resp.code)
                        assertEquals("ok", resp.body.string())
                    }
            } finally {
                worker.join(5_000)
            }
        }
    }
}
