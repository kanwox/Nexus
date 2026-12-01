package com.github.mihomo.android.data

import okhttp3.Dns
import okhttp3.OkHttpClient
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit

private const val MIN_PROXY_PORT = 1
private const val MAX_PROXY_PORT = 65535

/**
 * Shared OkHttpClient root so all HTTP / proxy / loopback / WebSocket clients share one
 * [okhttp3.Dispatcher] thread pool and [okhttp3.ConnectionPool] instead of spawning
 * independent executors per repository.
 */
internal object NetworkClients {
    val baseClient: OkHttpClient by lazy {
        OkHttpClient.Builder().build()
    }

    fun directClient(
        connectTimeoutSec: Long,
        readTimeoutSec: Long,
        callTimeoutSec: Long,
        allowPrivateSupplier: () -> Boolean,
        requireHttpsOnly: Boolean = false,
        allowedHosts: Set<String>? = null,
    ): OkHttpClient = baseClient.newBuilder()
        .connectTimeout(connectTimeoutSec, TimeUnit.SECONDS)
        .readTimeout(readTimeoutSec, TimeUnit.SECONDS)
        .callTimeout(callTimeoutSec, TimeUnit.SECONDS)
        .withSsrfProtection(
            allowPrivateSupplier = allowPrivateSupplier,
            validateDns = true,
            requireHttpsOnly = requireHttpsOnly,
            allowedHosts = allowedHosts
        )
        .build()

    /**
     * HTTP client routed through the local Mihomo mixed port (`127.0.0.1:[port]`).
     *
     * Because OkHttp resolves the proxy host (`127.0.0.1`) via [OkHttpClient.dns], OkHttp's
     * socket-level DNS hook cannot be pointed at `createSafeDns` directly. Instead, every
     * initial request and redirect hop is pre-validated against [requireSecureRemoteUrl], an
     * optional exact [allowedHosts] allowlist, and (when [allowedHosts] is null) a pre-flight
     * DNS resolution check via [preFlightDnsResolver] to stop DNS rebinding back into LAN/loopback.
     */
    fun localProxyClient(
        port: Int,
        connectTimeoutSec: Long,
        readTimeoutSec: Long,
        callTimeoutSec: Long,
        allowPrivateSupplier: () -> Boolean,
        requireHttpsOnly: Boolean = false,
        allowedHosts: Set<String>? = null,
        preFlightDnsResolver: ((String) -> List<InetAddress>)? = Dns.SYSTEM::lookup,
    ): OkHttpClient {
        require(port in MIN_PROXY_PORT..MAX_PROXY_PORT) { "Invalid local proxy port: $port" }
        return baseClient.newBuilder()
            .connectTimeout(connectTimeoutSec, TimeUnit.SECONDS)
            .readTimeout(readTimeoutSec, TimeUnit.SECONDS)
            .callTimeout(callTimeoutSec, TimeUnit.SECONDS)
            .proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", port)))
            .withSsrfProtection(
                allowPrivateSupplier = allowPrivateSupplier,
                validateDns = false,
                requireHttpsOnly = requireHttpsOnly,
                allowedHosts = allowedHosts,
                preFlightDnsResolver = preFlightDnsResolver
            )
            .build()
    }

    fun loopbackClient(
        connectTimeoutMs: Long,
        readTimeoutMs: Long,
        callTimeoutMs: Long,
    ): OkHttpClient = baseClient.newBuilder()
        .connectTimeout(connectTimeoutMs, TimeUnit.MILLISECONDS)
        .readTimeout(readTimeoutMs, TimeUnit.MILLISECONDS)
        .callTimeout(callTimeoutMs, TimeUnit.MILLISECONDS)
        .build()

    fun webSocketClient(): OkHttpClient = baseClient.newBuilder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()
}
