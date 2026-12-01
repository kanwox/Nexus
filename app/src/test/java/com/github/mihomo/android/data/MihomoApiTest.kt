package com.github.mihomo.android.data

import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class MihomoApiTest {

    private val servers = mutableListOf<HttpServer>()

    @Before
    fun setUp() {
        ApiController.configureForTest()
        MihomoApi.resetMemoryCacheForTest()
    }

    @After
    fun tearDown() {
        servers.forEach { runCatching { it.stop(0) } }
        servers.clear()
        ApiController.configureForTest()
        MihomoApi.resetMemoryCacheForTest()
    }

    private data class CapturedRequest(
        val method: String,
        val rawPath: String,
        val auth: String?,
        val body: String
    )

    private fun startServer(
        statusCode: Int,
        responseBody: String = ""
    ): Pair<HttpServer, MutableList<CapturedRequest>> {
        val captured = CopyOnWriteArrayList<CapturedRequest>()
        val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        server.createContext("/") { exchange ->
            val reqBody = exchange.requestBody.readBytes().toString(Charsets.UTF_8)
            captured.add(
                CapturedRequest(
                    method = exchange.requestMethod,
                    rawPath = exchange.requestURI.rawPath,
                    auth = exchange.requestHeaders.getFirst("Authorization"),
                    body = reqBody
                )
            )
            val bytes = responseBody.toByteArray(Charsets.UTF_8)
            if (statusCode == 204) {
                exchange.sendResponseHeaders(204, -1)
            } else {
                exchange.sendResponseHeaders(statusCode, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            exchange.close()
        }
        server.start()
        servers.add(server)
        return server to captured
    }

    // ---- ApiController TOCTOU & rotation tests ---------------------------------------

    @Test
    fun `ApiController skips occupied ports, preserves own controller, and rotates on hijack`() {
        val occupiedPorts = mutableSetOf(9090, 9091)
        var ownControllerAlive = false
        ApiController.portProbeOverride = { port -> port !in occupiedPorts }
        ApiController.ownControllerVerifierOverride = { _, _ -> ownControllerAlive }

        assertTrue(ApiController.acquire())
        assertEquals(9092, ApiController.port)
        val firstSecret = ApiController.secret
        assertTrue(firstSecret.isNotEmpty())

        // Port 9092 is now bound by our own core: subsequent acquire keeps same port & secret.
        occupiedPorts.add(9092)
        ownControllerAlive = true
        assertTrue(ApiController.acquire())
        assertEquals(9092, ApiController.port)
        assertEquals(firstSecret, ApiController.secret)

        // Simulate another process hijacking 9092 while our controller is not responding there.
        ownControllerAlive = false
        assertTrue(ApiController.acquire())
        assertEquals(9093, ApiController.port)
        assertNotEquals(firstSecret, ApiController.secret)
    }

    @Test
    fun `ApiController reacquire excludes previous port and falls back to ephemeral port`() {
        ApiController.portProbeOverride = { port -> port == 9090 || port == 9095 }
        assertTrue(ApiController.acquire())
        assertEquals(9090, ApiController.port)

        assertTrue(ApiController.reacquire())
        assertEquals(9095, ApiController.port)

        // Exhaust entire fixed range and verify ephemeral fallback.
        ApiController.portProbeOverride = { false }
        ApiController.ephemeralPortOverride = { 41234 }
        assertTrue(ApiController.reacquire())
        assertEquals(41234, ApiController.port)

        // If ephemeral probe also returns null, acquire fails cleanly.
        ApiController.ephemeralPortOverride = { null }
        assertFalse(ApiController.reacquire())
        assertFalse(ApiController.isReady)
    }

    // ---- Timeouts & Write operations -------------------------------------------------

    @Test
    fun `providerUpdateClient relaxes read and call timeouts beyond default client`() {
        assertEquals(3_000, MihomoApi.client.readTimeoutMillis)
        assertEquals(5_000, MihomoApi.client.callTimeoutMillis)
        assertEquals(30_000, MihomoApi.providerUpdateClient.readTimeoutMillis)
        assertEquals(35_000, MihomoApi.providerUpdateClient.callTimeoutMillis)
    }

    @Test
    fun `write operations return Result success on HTTP 2xx and preserve paths and auth`() {
        val (server, captured) = startServer(statusCode = 204)
        ApiController.configureForTest(server.address.port, "secret-xyz")

        assertTrue(MihomoApi.selectProxyResult("Auto Group", "HK Node 1").isSuccess)
        assertTrue(MihomoApi.patchConfigsResult(buildJsonObject { put("mode", "rule") }).isSuccess)
        assertTrue(MihomoApi.updateProxyProviderResult("sub/provider").isSuccess)
        assertTrue(MihomoApi.updateRuleProviderResult("ads").isSuccess)
        assertTrue(MihomoApi.closeConnectionResult("conn-42").isSuccess)
        assertTrue(MihomoApi.closeAllConnectionsResult().isSuccess)

        assertEquals(6, captured.size)
        assertEquals("PUT", captured[0].method)
        assertEquals("/proxies/Auto%20Group", captured[0].rawPath)
        assertEquals("Bearer secret-xyz", captured[0].auth)
        assertTrue(captured[0].body.contains("HK Node 1"))

        assertEquals("PATCH", captured[1].method)
        assertEquals("/configs", captured[1].rawPath)

        assertEquals("PUT", captured[2].method)
        assertEquals("/providers/proxies/sub%2Fprovider", captured[2].rawPath)

        assertEquals("PUT", captured[3].method)
        assertEquals("/providers/rules/ads", captured[3].rawPath)

        assertEquals("DELETE", captured[4].method)
        assertEquals("/connections/conn-42", captured[4].rawPath)

        assertEquals("DELETE", captured[5].method)
        assertEquals("/connections", captured[5].rawPath)
    }

    @Test
    fun `write operations surface HTTP errors and missing controller instead of swallowing them`() {
        assertFalse(MihomoApi.patchMode("rule"))
        val notReadyResult = MihomoApi.patchModeResult("rule")
        assertTrue(notReadyResult.isFailure)
        assertTrue(notReadyResult.exceptionOrNull() is IllegalStateException)

        val (server, _) = startServer(statusCode = 502, responseBody = """{"message":"bad gateway"}""")
        ApiController.configureForTest(server.address.port, "secret-xyz")

        val providerFailure = MihomoApi.updateRuleProviderResult("reject")
        assertTrue(providerFailure.isFailure)
        assertTrue(providerFailure.exceptionOrNull()?.message?.contains("502") == true)
        assertFalse(MihomoApi.updateRuleProvider("reject"))
    }

    // ---- Defensive JSON parsing ------------------------------------------------------

    @Test
    fun `parseConnections handles missing fields, JsonNull, and mismatched JSON types`() {
        val raw = """
            {
              "uploadTotal": "1024",
              "downloadTotal": null,
              "connections": [
                null,
                "invalid-string-entry",
                {"id": "", "upload": 10},
                {
                  "id": "c-1",
                  "upload": "250",
                  "download": null,
                  "chains": ["DIRECT", null, 42, {"nested": true}],
                  "metadata": {
                    "host": null,
                    "destinationIP": "1.1.1.1",
                    "destinationPort": "443",
                    "sourceIP": "10.0.0.2",
                    "sourcePort": 999999,
                    "network": ""
                  },
                  "rule": null,
                  "rulePayload": 123,
                  "start": "not-an-iso-timestamp"
                },
                {
                  "id": "c-2",
                  "metadata": ["wrong-type-array"]
                }
              ]
            }
        """.trimIndent()

        val obj = Json.parseToJsonElement(raw) as JsonObject
        val snapshot = requireNotNull(MihomoApi.parseConnections(obj))
        assertEquals(1024L, snapshot.uploadTotal)
        assertEquals(0L, snapshot.downloadTotal)
        assertEquals(2, snapshot.connections.size)

        val first = snapshot.connections[0]
        assertEquals("c-1", first.id)
        assertEquals("1.1.1.1", first.host)
        assertEquals(443, first.destinationPort)
        assertEquals(0, first.sourcePort)
        assertEquals("TCP", first.network)
        assertEquals(250L, first.uploadBytes)
        assertEquals(0L, first.downloadBytes)
        assertEquals(0L, first.startMs)
        assertEquals(listOf("DIRECT", "42"), first.chains)

        val second = snapshot.connections[1]
        assertEquals("c-2", second.id)
        assertEquals("", second.host)
        assertEquals("TCP", second.network)
    }

    @Test
    fun `parseProxy ignores malformed history elements and handles wrong field types`() {
        val raw = """
            {
              "name": "ProxyA",
              "type": null,
              "udp": "not-a-boolean",
              "alive": true,
              "now": "HK-01",
              "history": [
                null,
                "bad",
                {"time": "invalid", "delay": "120"},
                {"time": "2026-10-25T12:34:56+08:00"}
              ]
            }
        """.trimIndent()
        val obj = Json.parseToJsonElement(raw) as JsonObject
        val proxy = requireNotNull(MihomoApi.parseProxy(obj))
        assertEquals("ProxyA", proxy.name)
        assertEquals("", proxy.type)
        assertFalse(proxy.udp)
        assertTrue(proxy.alive)
        assertEquals("HK-01", proxy.now)
        assertEquals(1, proxy.history.size)
        assertEquals(0L to 120, proxy.history[0])

        val noName = Json.parseToJsonElement("""{"type":"Selector"}""") as JsonObject
        assertNull(MihomoApi.parseProxy(noName))
    }

    @Test
    fun `memoryInuse reads first NDJSON line from streaming endpoint without blocking and uses connections cache`() {
        val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        server.createContext("/memory") { exchange ->
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, 0)
            val out = exchange.responseBody
            out.write("{\"inuse\":42949672,\"oslimit\":0}\n".toByteArray(Charsets.UTF_8))
            out.flush()
            // Simulate an endless Mihomo /memory stream that stays open until the client closes it.
            runCatching { Thread.sleep(10_000) }
            runCatching { exchange.close() }
        }
        server.start()
        servers.add(server)
        ApiController.configureForTest(server.address.port, "secret-mem")

        val startMs = System.currentTimeMillis()
        val mem = MihomoApi.memoryInuse()
        val elapsedMs = System.currentTimeMillis() - startMs
        assertEquals(42_949_672L, mem)
        assertTrue("memoryInuse must return immediately after first line (took ${elapsedMs}ms)", elapsedMs < 2_500L)

        // Parsing a /connections snapshot with top-level memory refreshes the live cache.
        val snapObj = Json.parseToJsonElement(
            """{"uploadTotal":0,"downloadTotal":0,"memory":55112233,"connections":[]}"""
        ) as JsonObject
        val snap = requireNotNull(MihomoApi.parseConnections(snapObj))
        assertEquals(55_112_233L, snap.memory)
        assertEquals(55_112_233L, MihomoApi.memoryInuse())
    }

    @Test
    fun `parseConnections extracts uid, process, processPath, and sniffHost`() {
        val raw = """
            {
              "uploadTotal": 10,
              "downloadTotal": 20,
              "connections": [
                {
                  "id": "v6-1",
                  "upload": 10,
                  "download": 20,
                  "chains": ["DIRECT"],
                  "metadata": {
                    "host": "",
                    "sniffHost": "sniffed.example.com",
                    "destinationIP": "2606:4700:4700::1111",
                    "destinationPort": "443",
                    "sourceIP": "fdfe:dcba:9876::1",
                    "sourcePort": "51234",
                    "network": "tcp",
                    "uid": 10234,
                    "process": "Chrome",
                    "processPath": "com.android.chrome"
                  },
                  "rule": "Match"
                }
              ]
            }
        """.trimIndent()
        val snapshot = requireNotNull(MihomoApi.parseConnections(Json.parseToJsonElement(raw) as JsonObject))
        val conn = snapshot.connections.single()
        assertEquals("sniffed.example.com", conn.host)
        assertEquals("sniffed.example.com", conn.sniffHost)
        assertEquals(10234, conn.uid)
        assertEquals("Chrome", conn.process)
        assertEquals("com.android.chrome", conn.processPath)
    }

    @Test
    fun `new REST endpoints dispatch expected methods, paths, and response parsing`() {
        val captured = CopyOnWriteArrayList<CapturedRequest>()
        val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        server.createContext("/") { exchange ->
            val path = exchange.requestURI.rawPath
            val query = exchange.requestURI.rawQuery?.let { "?$it" }.orEmpty()
            val reqBody = exchange.requestBody.readBytes().toString(Charsets.UTF_8)
            captured.add(
                CapturedRequest(
                    method = exchange.requestMethod,
                    rawPath = path + query,
                    auth = exchange.requestHeaders.getFirst("Authorization"),
                    body = reqBody
                )
            )
            val (code, resp) = when {
                path == "/rules" -> 200 to """{"rules":[{"type":"MATCH","payload":"","proxy":"DIRECT"},{"type":"GEOIP","payload":"CN","proxy":"DIRECT"}]}"""
                path == "/dns/query" -> 200 to """{"Status":0,"Answer":[{"data":"1.1.1.1"}]}"""
                path.endsWith("/delay") -> 200 to """{"delay":88}"""
                else -> 204 to ""
            }
            if (code == 204) {
                exchange.sendResponseHeaders(204, -1)
            } else {
                val bytes = resp.toByteArray(Charsets.UTF_8)
                exchange.sendResponseHeaders(code, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            exchange.close()
        }
        server.start()
        servers.add(server)
        ApiController.configureForTest(server.address.port, "tok-1")

        assertTrue(MihomoApi.flushFakeIpCache())
        assertTrue(MihomoApi.flushDnsCache())
        assertTrue(MihomoApi.reloadGeo())
        assertEquals(2, MihomoApi.fetchRulesCount())
        assertTrue(MihomoApi.queryDns("example.com", "AAAA")?.contains("1.1.1.1") == true)
        assertEquals(88, MihomoApi.testProxyDelay("HK 01", "https://www.gstatic.com/generate_204", 3000))
        assertTrue(MihomoApi.patchConfigs(mapOf("mode" to "global", "allow-lan" to false, "mixed-port" to 7891)))

        assertEquals("POST", captured[0].method)
        assertEquals("/cache/fakeip/flush", captured[0].rawPath)
        assertEquals("POST", captured[1].method)
        assertEquals("/cache/dns/flush", captured[1].rawPath)
        assertEquals("POST", captured[2].method)
        assertEquals("/configs/geo", captured[2].rawPath)
        assertEquals("GET", captured[3].method)
        assertEquals("/rules", captured[3].rawPath)
        assertTrue(captured[4].rawPath.startsWith("/dns/query?name=example.com&type=AAAA"))
        assertTrue(captured[5].rawPath.startsWith("/proxies/HK%2001/delay?"))
        assertEquals("PATCH", captured[6].method)
        assertTrue(captured[6].body.contains("\"mode\":\"global\""))
    }
}
