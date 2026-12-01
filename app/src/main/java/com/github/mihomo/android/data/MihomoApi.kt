package com.github.mihomo.android.data

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Picks and owns the loopback address pair for the core's external-controller. The values
 * are generated once per process and injected into the runtime config header, so every
 * config load (initial or reload) brings the REST API up with the same credentials.
 *
 * Because the Go core binds the port inside `Bridge.nativeLoad` after config synthesis,
 * a narrow TOCTOU window exists between probing a port and Go listening on it. [acquire]
 * therefore avoids false-positive `TIME_WAIT` probes (`reuseAddress = false`), verifies an
 * already-selected port against the running controller on subsequent calls, rotates to a
 * fresh port if another process claimed it, and exposes [reacquire] for bind-failure retry.
 */
object ApiController {
    private const val TAG = "ApiController"
    private const val PORT_RANGE_START = 9090
    private const val PORT_RANGE_END = 9199
    private const val PROBE_TIMEOUT_MS = 300L
    private const val MIN_PORT = 1
    private const val MAX_PORT = 65535

    internal data class ControllerState(val port: Int, val secret: String)

    @Volatile
    private var state: ControllerState? = null

    val port: Int
        get() = state?.port ?: -1

    val secret: String
        get() = state?.secret ?: ""

    val isReady: Boolean
        get() = state != null

    internal fun snapshot(): ControllerState? = state

    @Volatile
    internal var portProbeOverride: ((Int) -> Boolean)? = null

    @Volatile
    internal var ownControllerVerifierOverride: ((Int, String) -> Boolean)? = null

    @Volatile
    internal var ephemeralPortOverride: (() -> Int?)? = null

    private val probeClient: OkHttpClient by lazy {
        NetworkClients.loopbackClient(
            connectTimeoutMs = PROBE_TIMEOUT_MS,
            readTimeoutMs = PROBE_TIMEOUT_MS,
            callTimeoutMs = PROBE_TIMEOUT_MS * 2
        )
    }

    /**
     * Probes a free loopback port once; later calls verify the active port is still either free
     * or served by our own Mihomo controller, rotating automatically if another process stole it.
     */
    @Synchronized
    fun acquire(): Boolean {
        val current = state
        if (current != null) {
            val stillAvailable = isPortFree(current.port) || isOwnControllerListening(current.port, current.secret)
            if (stillAvailable) return true
            Log.w(TAG, "Controller port ${current.port} is occupied by another listener; acquiring a replacement")
            invalidateLocked()
        }
        return acquireFreshPort(excludedPort = -1)
    }

    /** Forces probing a fresh loopback port (e.g., when core startup failed to bind [port]). */
    @Synchronized
    fun reacquire(): Boolean {
        val previousPort = state?.port ?: -1
        invalidateLocked()
        return acquireFreshPort(excludedPort = previousPort)
    }

    /** Sets test controller credentials, or resets all test state/overrides when [testPort] <= 0. */
    @Synchronized
    internal fun configureForTest(testPort: Int = -1, testSecret: String = "") {
        if (testPort <= 0) {
            invalidateLocked()
            portProbeOverride = null
            ownControllerVerifierOverride = null
            ephemeralPortOverride = null
        } else {
            state = if (testSecret.isNotEmpty()) ControllerState(testPort, testSecret) else null
        }
    }

    private fun invalidateLocked() {
        state = null
    }

    private fun acquireFreshPort(excludedPort: Int): Boolean {
        val candidate = findAvailablePort(excludedPort) ?: return false
        state = ControllerState(candidate, UUID.randomUUID().toString().replace("-", ""))
        return true
    }

    private fun findAvailablePort(excludedPort: Int): Int? {
        for (candidate in PORT_RANGE_START..PORT_RANGE_END) {
            if (candidate != excludedPort && isPortFree(candidate)) {
                return candidate
            }
        }
        return probeEphemeralLoopbackPort()
    }

    private fun isPortFree(candidate: Int): Boolean {
        portProbeOverride?.let { return it(candidate) }
        return try {
            ServerSocket().use { socket ->
                socket.reuseAddress = false
                socket.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), candidate), 1)
            }
            true
        } catch (_: IOException) {
            false
        }
    }

    private fun probeEphemeralLoopbackPort(): Int? {
        ephemeralPortOverride?.let { return it() }
        return try {
            ServerSocket().use { socket ->
                socket.reuseAddress = false
                socket.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 1)
                socket.localPort.takeIf { it > 0 }
            }
        } catch (_: IOException) {
            null
        }
    }

    private fun isOwnControllerListening(targetPort: Int, targetSecret: String): Boolean {
        ownControllerVerifierOverride?.let { return it(targetPort, targetSecret) }
        if (targetPort !in MIN_PORT..MAX_PORT || targetSecret.isEmpty()) return false
        val url = HttpUrl.Builder()
            .scheme("http")
            .host("127.0.0.1")
            .port(targetPort)
            .addPathSegment("version")
            .build()
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $targetSecret")
            .build()
        return try {
            probeClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use false
                val text = ConfigManager.readBodyCapped(response, 64L * 1024L, "Empty version response")
                val element = Json.parseToJsonElement(text) as? JsonObject
                element?.containsKey("version") == true
            }
        } catch (_: Exception) {
            false
        }
    }
}

/** Structured access to the core's REST API (external-controller on loopback, Bearer secret). */
@Suppress("TooManyFunctions")
object MihomoApi {
    private const val TAG = "MihomoApi"
    private const val MAX_ERROR_BODY_CHARS = 256
    private const val PROVIDER_READ_TIMEOUT_SECONDS = 30L
    private const val PROVIDER_CALL_TIMEOUT_SECONDS = 35L
    private const val DELAY_READ_TIMEOUT_SECONDS = 12L
    private const val DELAY_CALL_TIMEOUT_SECONDS = 15L
    private const val MIN_PORT = 1
    private const val MAX_PORT = 65535
    private const val MAX_VALID_DELAY_MS = 65534
    private const val MIN_DELAY_TIMEOUT_MS = 500
    private const val MAX_DELAY_TIMEOUT_MS = 30_000
    private const val MEMORY_CACHE_TTL_MS = 5_000L
    private const val MAX_MEMORY_LINE_BYTES = 16 * 1024
    private const val MAX_DNS_QUERY_RESPONSE_BYTES = 256L * 1024L
    internal const val DEFAULT_DELAY_TEST_URL = "https://www.gstatic.com/generate_204"
    internal const val DEFAULT_DELAY_TEST_TIMEOUT_MS = 5_000

    private const val MAX_API_RESPONSE_BYTES = 16L * 1024L * 1024L

    private val json = Json { ignoreUnknownKeys = true }

    @Volatile
    private var cachedMemoryInuse: Long? = null

    @Volatile
    private var cachedMemoryUpdatedAtMs: Long = 0L

    internal val client: OkHttpClient by lazy {
        NetworkClients.loopbackClient(
            connectTimeoutMs = 1_000L,
            readTimeoutMs = 3_000L,
            callTimeoutMs = 5_000L
        )
    }

    /**
     * Dedicated client for provider updates (`PUT /providers/...`) and Geo hot-reload (`POST /configs/geo`),
     * sharing [client]'s dispatcher and connection pool while relaxing read/call timeouts to 30s/35s.
     */
    internal val providerUpdateClient: OkHttpClient by lazy {
        client.newBuilder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(PROVIDER_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .callTimeout(PROVIDER_CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
    }

    /** Dedicated client for single-proxy delay tests (`GET /proxies/{name}/delay`) with a 12s/15s cap. */
    private val delayTestClient: OkHttpClient by lazy {
        client.newBuilder()
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(DELAY_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .callTimeout(DELAY_CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
    }

    /**
     * A SECOND client dedicated to WebSocket connections. The REST client above keeps
     * fast timeouts, while a WebSocket is a long-lived read (`readTimeout(0)` + `pingInterval(20)`).
     */
    private val wsClient: OkHttpClient by lazy { NetworkClients.webSocketClient() }

    private val jsonBody = "application/json; charset=utf-8".toMediaType()

    /**
     * Builds an endpoint URL by adding each REST segment separately via [HttpUrl.Builder.addPathSegment],
     * guaranteeing spaces become `%20` (never `+`) and embedded `/` or `?`/`#` stay inside one segment.
     */
    internal fun buildEndpointUrl(vararg segments: String): HttpUrl {
        val snap = ApiController.snapshot() ?: error("external-controller is not configured")
        return buildEndpointUrlForPort(snap.port, *segments)
    }

    private fun buildEndpointUrlForPort(port: Int, vararg segments: String): HttpUrl {
        val urlBuilder = HttpUrl.Builder()
            .scheme("http")
            .host("127.0.0.1")
            .port(port)
        segments.forEach { urlBuilder.addPathSegment(it) }
        return urlBuilder.build()
    }

    private fun requestBuilder(vararg segments: String): Request.Builder {
        val snap = ApiController.snapshot() ?: error("external-controller is not configured")
        return Request.Builder()
            .url(buildEndpointUrlForPort(snap.port, *segments))
            .header("Authorization", "Bearer ${snap.secret}")
    }

    /**
     * Safe GET: returns null whenever the controller is not configured (VPN never started)
     * or the call fails for any reason.
     */
    private fun getJson(vararg segments: String): JsonObject? {
        if (!ApiController.isReady) return null
        return try {
            client.newCall(requestBuilder(*segments).build()).execute().use { response ->
                if (!response.isSuccessful) return@use null
                val text = ConfigManager.readBodyCapped(response, MAX_API_RESPONSE_BYTES, "Empty API response")
                json.parseToJsonElement(text) as? JsonObject
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            null
        }
    }

    // ---- Parsed models ---------------------------------------------------------------

    data class ApiProxy(
        val name: String,
        val type: String,
        val udp: Boolean,
        val alive: Boolean,
        val now: String,
        /** (timestampMs, delayMs) samples, oldest first; delay 0 means the probe failed. */
        val history: List<Pair<Long, Int>>
    )

    data class ApiConnection(
        val id: String,
        val host: String,
        val destinationIp: String,
        val destinationPort: Int,
        val network: String,
        val sourceIp: String,
        val sourcePort: Int,
        val rule: String,
        val rulePayload: String,
        val chains: List<String>,
        val uploadBytes: Long,
        val downloadBytes: Long,
        val startMs: Long,
        val uid: Int = 0,
        val process: String = "",
        val processPath: String = "",
        val sniffHost: String = ""
    )

    data class ConnectionsSnapshot(
        val connections: List<ApiConnection>,
        val uploadTotal: Long,
        val downloadTotal: Long,
        val memory: Long? = null
    )

    internal sealed class ProxyDelayProbeResult {
        data class Success(val delayMs: Int) : ProxyDelayProbeResult()
        data object Timeout : ProxyDelayProbeResult()
        data object Unavailable : ProxyDelayProbeResult()
    }

    data class ApiProvider(
        val name: String,
        val vehicleType: String,
        val updatedAtMs: Long,
        val itemCount: Int
    )

    // ---- Endpoints -------------------------------------------------------------------

    fun version(): String? {
        val obj = getJson("version") ?: return null
        return obj.str("version")
    }

    /** Full proxy snapshot: groups and proxies keyed by name. */
    fun proxies(): JsonObject? = getJson("proxies")

    fun proxyDetail(name: String): ApiProxy? {
        val obj = getJson("proxies", name) ?: return null
        return parseProxy(obj)
    }

    fun selectProxyResult(group: String, name: String): Result<Unit> {
        val body = buildJsonObject { put("name", name) }.toString().toRequestBody(jsonBody)
        return executeWrite("selectProxy($group)") {
            requestBuilder("proxies", group).put(body).build()
        }
    }

    fun selectProxy(group: String, name: String): Boolean = selectProxyResult(group, name).isSuccess

    fun connections(): ConnectionsSnapshot? {
        val obj = getJson("connections") ?: return null
        return parseConnections(obj)
    }

    /**
     * Opens a WebSocket to `ws://127.0.0.1:<port>/connections`.
     * Returns null when the controller is not configured so callers stay on REST polling.
     */
    fun newConnectionsWebSocket(listener: WebSocketListener): WebSocket? {
        if (!ApiController.isReady) return null
        return try {
            val request = requestBuilder("connections").build()
            wsClient.newWebSocket(request, listener)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            Log.w(TAG, "Failed to open connections WebSocket", e)
            null
        }
    }

    fun closeConnectionResult(id: String): Result<Unit> =
        executeWrite("closeConnection($id)") {
            requestBuilder("connections", id).delete().build()
        }

    fun closeConnection(id: String): Boolean = closeConnectionResult(id).isSuccess

    fun closeAllConnectionsResult(): Result<Unit> =
        executeWrite("closeAllConnections") {
            requestBuilder("connections").delete().build()
        }

    fun closeAllConnections(): Boolean = closeAllConnectionsResult().isSuccess

    fun patchConfigsResult(body: JsonObject): Result<Unit> =
        executeWrite("patchConfigs") {
            requestBuilder("configs").patch(body.toString().toRequestBody(jsonBody)).build()
        }

    fun patchConfigs(body: JsonObject): Boolean = patchConfigsResult(body).isSuccess

    fun patchConfigs(fields: Map<String, Any>): Boolean =
        patchConfigsResult(mapToJsonObject(fields)).isSuccess

    fun patchModeResult(mode: String): Result<Unit> =
        patchConfigsResult(buildJsonObject { put("mode", mode) })

    fun patchMode(mode: String): Boolean = patchModeResult(mode).isSuccess

    /**
     * Returns the core's heap-in-use bytes.
     *
     * Prefers the live `memory` value pushed inside `/connections` snapshots when fresh
     * (within [MEMORY_CACHE_TTL_MS]); otherwise reads the first NDJSON line from the
     * streaming `GET /memory` endpoint and immediately closes/cancels the stream so it
     * never blocks until the HTTP read timeout.
     */
    fun memoryInuse(): Long? {
        if (!ApiController.isReady) return null
        val cached = cachedMemoryInuse
        val ageMs = System.currentTimeMillis() - cachedMemoryUpdatedAtMs
        if (cached != null && ageMs in 0L..MEMORY_CACHE_TTL_MS) {
            return cached
        }
        return fetchFirstMemoryStreamSample()
    }

    internal fun resetMemoryCacheForTest() {
        cachedMemoryInuse = null
        cachedMemoryUpdatedAtMs = 0L
    }

    private fun updateCachedMemoryInuse(bytes: Long) {
        if (bytes >= 0L) {
            cachedMemoryInuse = bytes
            cachedMemoryUpdatedAtMs = System.currentTimeMillis()
        }
    }

    private fun fetchFirstMemoryStreamSample(): Long? {
        val call = try {
            client.newCall(requestBuilder("memory").build())
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            return null
        }
        return try {
            call.execute().use { response ->
                if (!response.isSuccessful) return@use null
                val firstLine = readFirstNonBlankLineCapped(response.body.byteStream(), MAX_MEMORY_LINE_BYTES)
                call.cancel()
                if (firstLine == null) return@use null
                val obj = json.parseToJsonElement(firstLine) as? JsonObject ?: return@use null
                val inuse = obj.long("inuse") ?: return@use null
                updateCachedMemoryInuse(inuse)
                inuse
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            null
        } finally {
            runCatching { call.cancel() }
        }
    }

    fun flushFakeIpCache(): Boolean =
        executeWrite("flushFakeIpCache") {
            requestBuilder("cache", "fakeip", "flush")
                .post(byteArrayOf().toRequestBody(jsonBody))
                .build()
        }.isSuccess

    fun flushDnsCache(): Boolean =
        executeWrite("flushDnsCache") {
            requestBuilder("cache", "dns", "flush")
                .post(byteArrayOf().toRequestBody(jsonBody))
                .build()
        }.isSuccess

    fun queryDns(name: String, type: String = "A"): String? {
        val snap = ApiController.snapshot() ?: return null
        val cleanName = name.trim()
        if (cleanName.isEmpty()) return null
        val cleanType = type.trim().ifBlank { "A" }.uppercase(Locale.ROOT)
        val url = buildEndpointUrlForPort(snap.port, "dns", "query")
            .newBuilder()
            .addQueryParameter("name", cleanName)
            .addQueryParameter("type", cleanType)
            .build()
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${snap.secret}")
            .build()
        return try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                ConfigManager.readBodyCapped(response, MAX_DNS_QUERY_RESPONSE_BYTES, "Empty DNS response")
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            null
        }
    }

    fun testProxyDelay(
        proxyName: String,
        url: String = DEFAULT_DELAY_TEST_URL,
        timeoutMs: Int = DEFAULT_DELAY_TEST_TIMEOUT_MS
    ): Int? = when (val probe = probeProxyDelay(proxyName, url, timeoutMs)) {
        is ProxyDelayProbeResult.Success -> probe.delayMs
        ProxyDelayProbeResult.Timeout,
        ProxyDelayProbeResult.Unavailable -> null
    }

    internal fun probeProxyDelay(
        proxyName: String,
        url: String = DEFAULT_DELAY_TEST_URL,
        timeoutMs: Int = DEFAULT_DELAY_TEST_TIMEOUT_MS
    ): ProxyDelayProbeResult {
        val snap = ApiController.snapshot() ?: return ProxyDelayProbeResult.Unavailable
        val cleanName = proxyName.trim()
        if (cleanName.isEmpty()) return ProxyDelayProbeResult.Unavailable
        val safeTimeout = timeoutMs.coerceIn(MIN_DELAY_TIMEOUT_MS, MAX_DELAY_TIMEOUT_MS)
        val endpointUrl = buildEndpointUrlForPort(snap.port, "proxies", cleanName, "delay")
            .newBuilder()
            .addQueryParameter("url", url.trim().ifBlank { DEFAULT_DELAY_TEST_URL })
            .addQueryParameter("timeout", safeTimeout.toString())
            .build()
        val request = Request.Builder()
            .url(endpointUrl)
            .header("Authorization", "Bearer ${snap.secret}")
            .build()
        return try {
            delayTestClient.newCall(request).execute().use { response ->
                interpretDelayResponse(response.code, response)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            ProxyDelayProbeResult.Unavailable
        }
    }

    private fun interpretDelayResponse(code: Int, response: okhttp3.Response): ProxyDelayProbeResult {
        if (code == 404) return ProxyDelayProbeResult.Unavailable
        if (!response.isSuccessful) return ProxyDelayProbeResult.Timeout
        val text = ConfigManager.readBodyCapped(response, MAX_DNS_QUERY_RESPONSE_BYTES, "Empty delay response")
        val obj = json.parseToJsonElement(text) as? JsonObject ?: return ProxyDelayProbeResult.Timeout
        val delay = obj.long("delay")?.toInt()
        return if (delay != null && delay in 1..MAX_VALID_DELAY_MS) {
            ProxyDelayProbeResult.Success(delay)
        } else {
            ProxyDelayProbeResult.Timeout
        }
    }

    fun reloadGeo(): Boolean =
        executeWrite("reloadGeo", providerUpdateClient) {
            requestBuilder("configs", "geo")
                .post(byteArrayOf().toRequestBody(jsonBody))
                .build()
        }.isSuccess

    fun fetchRulesCount(): Int? {
        val obj = getJson("rules") ?: return null
        return obj.arr("rules")?.size
    }

    fun proxyProviders(): List<ApiProvider> {
        val obj = getJson("providers", "proxies") ?: return emptyList()
        return parseProviders(obj) { provider -> provider.arr("proxies")?.size ?: 0 }
    }

    fun updateProxyProviderResult(name: String): Result<Unit> =
        updateProviderResult("proxies", name)

    fun updateProxyProvider(name: String): Boolean = updateProxyProviderResult(name).isSuccess

    fun ruleProviders(): List<ApiProvider> {
        val obj = getJson("providers", "rules") ?: return emptyList()
        return parseProviders(obj) { provider -> provider.long("ruleCount")?.toInt() ?: 0 }
    }

    fun updateRuleProviderResult(name: String): Result<Unit> =
        updateProviderResult("rules", name)

    fun updateRuleProvider(name: String): Boolean = updateRuleProviderResult(name).isSuccess

    private fun updateProviderResult(kind: String, name: String): Result<Unit> =
        executeWrite("updateProvider($kind/$name)", providerUpdateClient) {
            requestBuilder("providers", kind, name)
                .put(byteArrayOf().toRequestBody(jsonBody))
                .build()
        }

    private fun executeWrite(
        action: String,
        httpClient: OkHttpClient = client,
        buildRequest: () -> Request
    ): Result<Unit> {
        if (!ApiController.isReady) {
            val err = IllegalStateException("external-controller is not configured")
            Log.w(TAG, "$action failed: external-controller is not configured")
            return Result.failure(err)
        }
        return try {
            httpClient.newCall(buildRequest()).execute().use { response ->
                if (response.isSuccessful) {
                    Result.success(Unit)
                } else {
                    val snippet = runCatching { response.body.string().trim().take(MAX_ERROR_BODY_CHARS) }
                        .getOrDefault("")
                    val detail = if (snippet.isNotEmpty()) "HTTP ${response.code}: $snippet" else "HTTP ${response.code}"
                    Log.w(TAG, "$action failed ($detail)")
                    LogRepository.addLog("warning", "API 操作 $action 失败 ($detail)")
                    Result.failure(IOException("$action failed ($detail)"))
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            Log.w(TAG, "$action failed: ${e.message}", e)
            LogRepository.addLog("warning", "API 操作 $action 异常: ${e.message ?: e.javaClass.simpleName}")
            Result.failure(e)
        }
    }

    // ---- Parsing helpers -------------------------------------------------------------

    fun parseProxy(obj: JsonObject): ApiProxy? {
        return try {
            val name = obj.str("name") ?: return null
            val history = obj.arr("history").orEmpty().mapNotNull { entry ->
                parseHistoryEntry(entry)
            }
            ApiProxy(
                name = name,
                type = obj.str("type").orEmpty(),
                udp = obj.bool("udp") ?: false,
                alive = obj.bool("alive") ?: false,
                now = obj.str("now").orEmpty(),
                history = history
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun parseHistoryEntry(entry: JsonElement): Pair<Long, Int>? {
        val entryObj = entry as? JsonObject ?: return null
        val delay = entryObj.long("delay") ?: return null
        val time = entryObj.str("time")?.let(::parseIsoTime) ?: 0L
        return time to delay.toInt()
    }

    fun parseConnections(obj: JsonObject): ConnectionsSnapshot? {
        val list = obj.arr("connections").orEmpty().mapNotNull { element ->
            parseConnectionElement(element)
        }
        val memory = obj.long("memory")
        if (memory != null && memory >= 0L) {
            updateCachedMemoryInuse(memory)
        }
        return ConnectionsSnapshot(
            connections = list,
            uploadTotal = obj.long("uploadTotal") ?: 0L,
            downloadTotal = obj.long("downloadTotal") ?: 0L,
            memory = memory
        )
    }

    private fun parseConnectionElement(element: JsonElement): ApiConnection? {
        val item = element as? JsonObject ?: return null
        val id = item.str("id")?.takeIf { it.isNotBlank() } ?: return null
        val meta = item.obj("metadata")
        val host = meta?.str("host").orEmpty()
        val sniffHost = meta?.str("sniffHost").orEmpty()
        val destIp = meta?.str("destinationIP").orEmpty()
        val displayHost = host.ifBlank { sniffHost }.ifBlank { destIp }
        val chains = item.arr("chains").orEmpty().mapNotNull { it.asNonNullString() }
        val network = (meta?.str("network") ?: "tcp").ifBlank { "tcp" }.uppercase(Locale.ROOT)
        val uid = meta?.long("uid")?.takeIf { it in 1L..Int.MAX_VALUE.toLong() }?.toInt() ?: 0
        return ApiConnection(
            id = id,
            host = displayHost,
            destinationIp = destIp,
            destinationPort = meta?.port("destinationPort") ?: 0,
            network = network,
            sourceIp = meta?.str("sourceIP").orEmpty(),
            sourcePort = meta?.port("sourcePort") ?: 0,
            rule = item.str("rule").orEmpty(),
            rulePayload = item.str("rulePayload").orEmpty(),
            chains = chains,
            uploadBytes = item.long("upload") ?: 0L,
            downloadBytes = item.long("download") ?: 0L,
            startMs = item.str("start")?.let(::parseIsoTime) ?: 0L,
            uid = uid,
            process = meta?.str("process").orEmpty(),
            processPath = meta?.str("processPath").orEmpty(),
            sniffHost = sniffHost
        )
    }

    private fun parseProviders(obj: JsonObject, countOf: (JsonObject) -> Int): List<ApiProvider> {
        val providers = obj.obj("providers") ?: return emptyList()
        return providers.entries.mapNotNull { (_, value) ->
            parseProviderEntry(value, countOf)
        }
    }

    private fun parseProviderEntry(
        value: JsonElement,
        countOf: (JsonObject) -> Int
    ): ApiProvider? {
        val provider = value as? JsonObject ?: return null
        val name = provider.str("name") ?: return null
        // "Compatible" is the synthetic provider the core creates for inline proxies.
        val vehicle = provider.str("vehicleType").orEmpty()
        if (vehicle == "Compatible") return null
        return ApiProvider(
            name = name,
            vehicleType = vehicle,
            updatedAtMs = provider.str("updatedAt")?.let(::parseIsoTime) ?: 0L,
            itemCount = countOf(provider)
        )
    }

    private fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject

    private fun JsonObject.arr(key: String): JsonArray? = this[key] as? JsonArray

    private fun JsonObject.str(key: String): String? = this[key]?.asNonNullString()

    private fun JsonObject.long(key: String): Long? {
        val prim = (this[key] as? JsonPrimitive)?.takeUnless { it is JsonNull } ?: return null
        return prim.longOrNull ?: prim.content.toLongOrNull()
    }

    private fun JsonObject.bool(key: String): Boolean? {
        val prim = (this[key] as? JsonPrimitive)?.takeUnless { it is JsonNull } ?: return null
        return prim.booleanOrNull
    }

    private fun JsonObject.port(key: String): Int {
        val parsed = long(key) ?: return 0
        return if (parsed in MIN_PORT..MAX_PORT) parsed.toInt() else 0
    }

    private fun JsonElement.asNonNullString(): String? {
        val prim = this as? JsonPrimitive ?: return null
        return if (prim is JsonNull) null else prim.content
    }

    /** Parses the core's ISO-8601 timestamps ("2026-10-25T12:34:56.789+08:00") to epoch ms. */
    private fun parseIsoTime(raw: String): Long {
        if (raw.isBlank()) return 0L
        return try {
            java.time.OffsetDateTime.parse(raw).toInstant().toEpochMilli()
        } catch (_: Exception) {
            try {
                java.time.LocalDateTime.parse(raw.substringBefore('.'))
                    .atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
            } catch (_: Exception) {
                0L
            }
        }
    }
}

private fun readFirstNonBlankLineCapped(stream: InputStream, maxBytes: Int): String? {
    val lineBuffer = ByteArrayOutputStream(256)
    var totalRead = 0
    while (totalRead < maxBytes) {
        val next = stream.read()
        if (next < 0) break
        totalRead++
        if (next == '\n'.code) {
            val line = lineBuffer.toByteArray().toString(Charsets.UTF_8).trim()
            if (line.isNotEmpty()) return line
            lineBuffer.reset()
        } else if (next != '\r'.code) {
            lineBuffer.write(next)
        }
    }
    return lineBuffer.toByteArray().toString(Charsets.UTF_8).trim().takeIf { it.isNotEmpty() }
}

private fun mapToJsonObject(fields: Map<String, Any>): JsonObject = buildJsonObject {
    for ((key, value) in fields) {
        put(key, anyValueToJsonElement(value))
    }
}

private fun anyValueToJsonElement(value: Any?): JsonElement = when (value) {
    null -> JsonNull
    is JsonElement -> value
    is Boolean -> JsonPrimitive(value)
    is Number -> JsonPrimitive(value)
    is String -> JsonPrimitive(value)
    is Iterable<*> -> buildJsonArray {
        for (item in value) add(anyValueToJsonElement(item))
    }
    is Map<*, *> -> buildJsonObject {
        for ((k, v) in value) {
            if (k != null) put(k.toString(), anyValueToJsonElement(v))
        }
    }
    else -> JsonPrimitive(value.toString())
}
