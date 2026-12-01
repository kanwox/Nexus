package com.github.mihomo.android.data

import com.github.mihomo.android.core.parseIpv6LiteralBytes
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

object DnsRepository {
    private const val TAG = "DnsRepository"
    private const val MAX_RECORDS = 500
    private const val MAX_DOMAIN_IP_ENTRIES = 2000
    private const val PUBLISH_INTERVAL_MS = 400L
    internal const val EMPTY_ANSWER_LABEL = "NODATA"
    private const val IPV6_FAKE_IP_BYTE0 = 0xFC
    private const val IPV6_FAKE_IP_BYTE2_MASK = 0xC0
    private val nextId = AtomicLong(1)
    private val recordList = ArrayDeque<DnsRecord>(MAX_RECORDS)

    // Bounded insertion-order map: a long VPN session resolves unbounded unique domains, so
    // the oldest entries fall out instead of the map growing forever (records above have a
    // 500 cap; this map used to be the one unbounded structure in the process).
    private val domainToIpMap = object : LinkedHashMap<String, String>(256, 0.75f, false) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>): Boolean {
            return size > MAX_DOMAIN_IP_ENTRIES
        }
    }

    private val _recordsFlow = MutableStateFlow<List<DnsRecord>>(emptyList())
    val recordsFlow: StateFlow<List<DnsRecord>> = _recordsFlow.asStateFlow()

    private val publisher = ThrottledPublisher(PUBLISH_INTERVAL_MS, _recordsFlow.subscriptionCount) {
        val snapshot = synchronized(this) { recordList.toList() }
        _recordsFlow.value = snapshot
    }

    private val whitespaceRegex = Regex("""\s+""")

    // Handles:
    // [DNS] www.google.com --> 142.250.190.46
    // [DNS] www.google.com --> 198.18.0.2
    // [DNS] cache hit www.google.com --> 198.18.0.2, expire at 2026-10-24 15:30:00
    // [DNS] www.google.com --> 142.250.190.46 from 223.5.5.5
    // [DNS] dns.google --> [8.8.8.8 8.8.4.4] from 223.5.5.5
    // [DNS] cloudflare.com --> 104.16.132.229, 15ms
    private val arrowRegex = Regex(
        """\[DNS]\s+(cache\s+hit\s+)?([^\s:]+)(?:\s+([A-Za-z0-9]+))?\s+-->\s+(\[[^]]*]|[0-9a-fA-F.:]+)(.*)$""",
        RegexOption.IGNORE_CASE
    )
    private val serverSuffixRegex = Regex("""from\s+([^\s,]+)""", RegexOption.IGNORE_CASE)
    private val latencySuffixRegex = Regex("""(\d+)\s*ms\b""", RegexOption.IGNORE_CASE)

    private val resolveRegex = Regex(
        """\[DNS]\s+resolve\s+(\S+)\s+([A-Za-z0-9]+)\s+from\s+(\S+)""",
        RegexOption.IGNORE_CASE,
    )

    /**
     * Identifies Mihomo Fake-IP addresses for both IPv4 (`198.18.0.0/15`) and IPv6 (`fc00::/18`).
     * Supports comma- or whitespace-separated multi-answer strings.
     */
    internal fun isFakeIpAddress(rawIp: String): Boolean {
        if (rawIp.isBlank()) return false
        return rawIp.split(',', ' ', '\t').any { token ->
            val candidate = token.trim().trim('[', ']')
            when {
                candidate.isEmpty() -> false
                candidate.startsWith("198.18.") || candidate.startsWith("198.19.") -> true
                candidate.contains(':') -> isIpv6FakeIp(candidate)
                else -> false
            }
        }
    }

    private fun isIpv6FakeIp(candidate: String): Boolean {
        val bytes = parseIpv6LiteralBytes(candidate) ?: return false
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        val b2 = bytes[2].toInt() and 0xFF
        return b0 == IPV6_FAKE_IP_BYTE0 && b1 == 0 && (b2 and IPV6_FAKE_IP_BYTE2_MASK) == 0
    }

    @Synchronized
    fun addRecord(
        domain: String,
        ip: String,
        isFakeIp: Boolean = false,
        latencyMs: Int = 0,
        type: String = "A",
        server: String? = null,
        isCacheHit: Boolean = false
    ) {
        val cleanDomain = domain.trim()
        val trimmedBracket = ip.trim()
        val cleanIp = if (trimmedBracket == "[]") {
            EMPTY_ANSWER_LABEL
        } else {
            trimmedBracket.trim('[', ']').split(whitespaceRegex).filter { it.isNotEmpty() }.joinToString(", ")
        }
        if (cleanDomain.isBlank() || cleanIp.isBlank()) return

        val cleanServer = server?.trim()
            ?.removePrefix("udp://")
            ?.removePrefix("tcp://")
            ?.removeSuffix(":53")

        val effectiveFakeIp = isFakeIp || isFakeIpAddress(cleanIp)
        val isResolving = cleanIp.equals("Resolving...", ignoreCase = true)
        val isEmptyAnswer = cleanIp == EMPTY_ANSWER_LABEL
        val resolvedType = resolveRecordType(type, isResolving || isEmptyAnswer, cleanIp)

        if (!isResolving && !isEmptyAnswer) {
            domainToIpMap[cleanDomain.lowercase(Locale.ROOT)] = cleanIp
        }

        val pendingInput = PendingDnsRecord(
            domain = cleanDomain,
            ip = cleanIp,
            isFakeIp = effectiveFakeIp,
            latencyMs = latencyMs,
            server = cleanServer,
            rawType = type,
            resolvedType = resolvedType,
            isCacheHit = isCacheHit
        )
        if (tryUpdatePendingResolving(pendingInput, isResolving)) {
            return
        }

        // Avoid duplicate identical queries spamming in consecutive 1.5 seconds
        val first = recordList.firstOrNull()
        if (isConsecutiveDuplicate(first, cleanDomain, cleanIp)) return

        val record = DnsRecord(
            id = nextId.getAndIncrement(),
            domain = cleanDomain,
            ip = cleanIp,
            isFakeIp = effectiveFakeIp,
            latencyMs = latencyMs,
            timestamp = System.currentTimeMillis(),
            type = resolvedType,
            server = cleanServer,
            isCacheHit = isCacheHit
        )
        if (recordList.size >= MAX_RECORDS) {
            recordList.removeLast()
        }
        recordList.addFirst(record)
        publisher.request()
    }

    private fun resolveRecordType(type: String, isResolving: Boolean, cleanIp: String): String =
        type.ifBlank {
            if (!isResolving && cleanIp.contains(':') && !cleanIp.contains('.')) "AAAA" else "A"
        }

    private data class PendingDnsRecord(
        val domain: String,
        val ip: String,
        val isFakeIp: Boolean,
        val latencyMs: Int,
        val server: String?,
        val rawType: String,
        val resolvedType: String,
        val isCacheHit: Boolean
    )

    private fun tryUpdatePendingResolving(input: PendingDnsRecord, isResolving: Boolean): Boolean {
        val pendingIndex = recordList.indexOfFirst {
            it.domain.equals(input.domain, ignoreCase = true) && it.isResolving
        }
        if (pendingIndex == -1) return false
        if (!isResolving) {
            val old = recordList[pendingIndex]
            recordList[pendingIndex] = old.copy(
                ip = input.ip,
                isFakeIp = input.isFakeIp,
                latencyMs = input.latencyMs,
                server = input.server ?: old.server,
                type = input.rawType.ifBlank { old.type.ifBlank { input.resolvedType } },
                isCacheHit = input.isCacheHit
            )
            publisher.request()
        }
        return true
    }

    private fun isConsecutiveDuplicate(first: DnsRecord?, cleanDomain: String, cleanIp: String): Boolean {
        if (first == null) return false
        if (!first.domain.equals(cleanDomain, ignoreCase = true) || first.ip != cleanIp) return false
        return System.currentTimeMillis() - first.timestamp < 1500L
    }

    @Synchronized
    fun clear() {
        recordList.clear()
        domainToIpMap.clear()
        publisher.publishNow()
    }

    @Synchronized
    fun findIpForDomain(domain: String): String? {
        val clean = domain.trim().lowercase(Locale.ROOT)
        return domainToIpMap[clean]
    }

    @Synchronized
    fun parseFromLog(message: String) {
        try {
            if (!message.contains("[DNS]", ignoreCase = true)) return

            val arrowMatch = arrowRegex.find(message)
            if (arrowMatch != null) {
                val isCacheHit = arrowMatch.groupValues[1].isNotBlank()
                val domain = arrowMatch.groupValues[2]
                val recordType = arrowMatch.groupValues[3].uppercase(Locale.ROOT)
                val ipRaw = arrowMatch.groupValues[4]
                val tail = arrowMatch.groupValues[5]
                val server = serverSuffixRegex.find(tail)?.groupValues?.get(1)?.takeIf { it.isNotBlank() }
                val latencyMs = latencySuffixRegex.find(tail)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                addRecord(
                    domain = domain,
                    ip = ipRaw,
                    latencyMs = latencyMs,
                    type = recordType,
                    server = server,
                    isCacheHit = isCacheHit
                )
                return
            }

            val resolveMatch = resolveRegex.find(message)
            if (resolveMatch != null) {
                val domain = resolveMatch.groupValues[1]
                val recordType = resolveMatch.groupValues[2]
                val server = resolveMatch.groupValues[3]
                // Recorded as in-progress or pending resolution if not yet resolved
                if (!domainToIpMap.containsKey(domain.lowercase(Locale.ROOT))) {
                    addRecord(domain = domain, ip = "Resolving...", type = recordType, server = server)
                }
            }
        } catch (ignored: Exception) {
            android.util.Log.d(TAG, "parseFromLog failed: ${ignored.message}", ignored)
        }
    }
}
