package com.github.mihomo.android.data

import com.github.mihomo.android.core.parseIpv4LiteralBytes
import com.github.mihomo.android.core.parseIpv6LiteralBytes
import java.util.Locale

/**
 * Pure YAML template, DNS override, controller block, and profile override sanitization helpers.
 * Extracted from [ConfigManager] to keep single-file function counts compact and unit testing direct.
 */
internal object ConfigSanitizer {
    private const val UNICODE_LINE_SEP = '\u2028'
    private const val UNICODE_PARA_SEP = '\u2029'
    private const val MIN_LISTEN_PORT = 1
    private const val MAX_LISTEN_PORT = 65535
    private const val DNS_YAML_INDENT = "                - "
    private const val POLICY_KEY_INDENT = "                "
    private const val POLICY_VAL_INDENT = "                  - "

    val DEFAULT_BOOTSTRAP_NAMESERVERS = listOf(
        "223.5.5.5",
        "119.29.29.29"
    )
    val DEFAULT_NAMESERVERS = listOf(
        "https://223.5.5.5/dns-query",
        "https://doh.pub/dns-query"
    )
    val DEFAULT_FALLBACK_SERVERS = listOf(
        "https://1.1.1.1/dns-query",
        "https://8.8.8.8/dns-query"
    )

    private val ENCRYPTED_DNS_PREFIXES = listOf("https://", "tls://", "quic://", "h3://", "dhcp://")
    private val VALID_CONTROLLER_LISTEN_REGEX = Regex("^[A-Za-z0-9.\\-:\\[\\]]+:\\d{1,5}$")
    private val BRACKETED_IPV6_DNS_REGEX = Regex("^\\[[0-9a-fA-F:]+](:\\d{1,5})?(#.+)?$")
    private val YAML_LEADING_SPECIALS = setOf('-', '#', '{', '&', '*', '!', '%', '@', '`', '|', '>', '"', '\'')

    private fun isLineBreakOrControl(ch: Char): Boolean =
        ch.isISOControl() || ch == UNICODE_LINE_SEP || ch == UNICODE_PARA_SEP

    fun stripControlAndLineBreaks(raw: String): String =
        raw.filterNot(::isLineBreakOrControl)

    fun sanitizeSingleLineScalar(raw: String?): String? {
        val candidate = raw?.trim() ?: return null
        val valid = candidate.isNotEmpty() && candidate.none(::isLineBreakOrControl)
        return if (valid) candidate else null
    }

    fun escapeYamlDoubleQuoted(raw: String): String =
        stripControlAndLineBreaks(raw).replace("\\", "\\\\").replace("\"", "\\\"")

    fun isEncryptedDnsServer(entry: String): Boolean {
        val lower = entry.trim().lowercase(Locale.ROOT)
        return lower == "system" || ENCRYPTED_DNS_PREFIXES.any { lower.startsWith(it) }
    }

    /**
     * If [entry] represents a plaintext UDP/TCP IP DNS server (e.g. `223.5.5.5`, `udp://8.8.8.8:53`,
     * `[2400:3200::1]:53`, `1.1.1.1#Proxy`), returns its stripped IP/IP:port string suitable for
     * Mihomo's `default-nameserver`; otherwise returns `null`.
     */
    fun extractPlainIpBootstrapServer(entry: String): String? {
        val withoutTag = entry.trim().substringBefore('#').trim()
        if (withoutTag.isEmpty()) return null
        val lower = withoutTag.lowercase(Locale.ROOT)
        val bare = when {
            lower.startsWith("udp://") -> withoutTag.substring("udp://".length)
            lower.startsWith("tcp://") -> withoutTag.substring("tcp://".length)
            withoutTag.contains("://") -> return null
            else -> withoutTag
        }
        return validatePlainIpHostPort(bare)
    }

    private fun validatePlainIpHostPort(bare: String): String? {
        if (bare.startsWith('[')) {
            val close = bare.indexOf(']')
            if (close <= 1) return null
            val ipv6 = bare.substring(1, close)
            val tail = bare.substring(close + 1)
            val validPort = tail.isEmpty() ||
                (tail.startsWith(':') && tail.substring(1).toIntOrNull() in MIN_LISTEN_PORT..MAX_LISTEN_PORT)
            return if (validPort && parseIpv6LiteralBytes(ipv6) != null) bare else null
        }
        val firstColon = bare.indexOf(':')
        val lastColon = bare.lastIndexOf(':')
        return when {
            firstColon < 0 -> if (parseIpv4LiteralBytes(bare) != null) bare else null
            firstColon == lastColon -> {
                val host = bare.substring(0, firstColon)
                val port = bare.substring(firstColon + 1).toIntOrNull()
                if (port in MIN_LISTEN_PORT..MAX_LISTEN_PORT && parseIpv4LiteralBytes(host) != null) bare else null
            }
            else -> if (parseIpv6LiteralBytes(bare) != null) bare else null
        }
    }

    /**
     * Prevents DNS pollution caused by racing plaintext UDP IPs alongside DoH/DoT resolvers:
     * whenever [servers] contains BOTH encrypted resolvers and plain-IP resolvers, strips the
     * plain-IP entries from the primary list and returns them as bootstrap `default-nameserver`
     * candidates. Pure-plaintext lists are left untouched for users who explicitly want them.
     */
    fun partitionMixedDnsServers(servers: List<String>): Pair<List<String>, List<String>> {
        if (servers.none(::isEncryptedDnsServer)) {
            return servers to emptyList()
        }
        val kept = mutableListOf<String>()
        val demotedBootstrap = mutableListOf<String>()
        for (server in servers) {
            if (isEncryptedDnsServer(server)) {
                kept += server
            } else {
                val bootstrapIp = extractPlainIpBootstrapServer(server)
                if (bootstrapIp != null) {
                    demotedBootstrap += bootstrapIp
                } else {
                    kept += server
                }
            }
        }
        return kept.ifEmpty { servers } to demotedBootstrap.distinct()
    }

    fun sanitizeDnsServerEntry(raw: String): String? {
        if (raw.any(::isLineBreakOrControl)) return null
        val cleaned = raw.trim().trim('"', '\'')
        val isDocMarker = cleaned == "---" || cleaned == "..."
        val invalid = cleaned.isEmpty() || isDocMarker || hasYamlInjectionToken(cleaned)
        return if (invalid) null else cleaned
    }

    fun sanitizeNameserverPolicyKey(raw: String): String? {
        if (raw.any(::isLineBreakOrControl)) return null
        val cleaned = raw.trim().trim('"', '\'')
        val isDocMarker = cleaned == "---" || cleaned == "..."
        val invalid = cleaned.isEmpty() || isDocMarker ||
            cleaned.contains('\n') || cleaned.contains('\r') ||
            cleaned.contains(" #") || cleaned.contains(": ") ||
            cleaned.any { it.isWhitespace() }
        return if (invalid) null else cleaned
    }

    private fun hasYamlInjectionToken(cleaned: String): Boolean {
        val colonOrComment = cleaned.contains(": ") || cleaned.endsWith(":") || cleaned.contains(" #")
        val quotesOrBackslash = cleaned.contains('"') || cleaned.contains('\\') || cleaned.contains('\'')
        val badChars = colonOrComment || quotesOrBackslash
        val spaceBeforeHash = cleaned.substringBefore('#').any { it.isWhitespace() }
        val first = cleaned.first()
        val bracketInvalid = first == '[' && !BRACKETED_IPV6_DNS_REGEX.matches(cleaned)
        val badPrefix = first in YAML_LEADING_SPECIALS || bracketInvalid
        return badChars || badPrefix || spaceBeforeHash
    }

    fun sanitizePrependRules(rules: List<String>): List<String> =
        rules.mapNotNull(::sanitizeSingleLineScalar)

    fun sanitizeHostsEntries(entries: List<String>): List<String> =
        entries.mapNotNull(::sanitizeSingleLineScalar).filter { entry ->
            val domain = entry.substringBefore(':').trim()
            val target = entry.substringAfter(':', "").trim()
            domain.isNotEmpty() && target.isNotEmpty()
        }

    fun sanitizeDnsServerEntries(servers: List<String>): List<String> =
        servers.mapNotNull(::sanitizeDnsServerEntry)

    fun sanitizeDnsServerListSetting(raw: String): String {
        if (raw.isBlank()) return ""
        return raw.replace("\r\n", "\n")
            .split(',', '\n')
            .mapNotNull(::sanitizeDnsServerEntry)
            .joinToString("\n")
    }

    fun formatDnsServersYaml(servers: List<String>, fallback: List<String>): String {
        val valid = sanitizeDnsServerEntries(servers).ifEmpty { fallback }
        return valid.joinToString("\n") { "$DNS_YAML_INDENT\"${escapeYamlDoubleQuoted(it)}\"" }
    }

    fun formatDnsSettingYaml(raw: String, fallback: List<String>): String {
        val items = raw.replace("\r\n", "\n").split(',', '\n')
        return formatDnsServersYaml(items, fallback)
    }

    fun extractDnsServersFromYamlBlock(rawBlock: String, fallback: List<String>): List<String> {
        val normalized = rawBlock.replace("\r\n", "\n")
        val hasUnsafeControl = normalized.any { it != '\n' && it != '\t' && isLineBreakOrControl(it) }
        if (hasUnsafeControl) return fallback
        val extracted = normalized.lineSequence()
            .map { it.trimStart() }
            .filter { it.isNotEmpty() }
            .mapNotNull { line ->
                if (line.startsWith("- ")) sanitizeDnsServerEntry(line.removePrefix("- ")) else null
            }
            .toList()
        return extracted.ifEmpty { fallback }
    }

    fun sanitizeDnsYamlBlock(rawBlock: String, fallback: List<String>): String {
        val extracted = extractDnsServersFromYamlBlock(rawBlock, fallback)
        return formatDnsServersYaml(extracted, fallback)
    }

    fun formatNameserverPolicyYaml(policy: Map<String, List<String>>): String {
        if (policy.isEmpty()) return ""
        val lines = mutableListOf<String>()
        for ((rawKey, rawServers) in policy) {
            val safeKey = sanitizeNameserverPolicyKey(rawKey) ?: continue
            val safeServers = sanitizeDnsServerEntries(rawServers)
            if (safeServers.isEmpty()) continue
            lines += "$POLICY_KEY_INDENT\"${escapeYamlDoubleQuoted(safeKey)}\":"
            for (server in safeServers) {
                lines += "$POLICY_VAL_INDENT\"${escapeYamlDoubleQuoted(server)}\""
            }
        }
        return if (lines.isEmpty()) {
            ""
        } else {
            "              nameserver-policy:\n" + lines.joinToString("\n") + "\n"
        }
    }

    fun sanitizeControllerListen(listenAt: String?): String? {
        val singleLine = sanitizeSingleLineScalar(listenAt) ?: return null
        val port = if (VALID_CONTROLLER_LISTEN_REGEX.matches(singleLine)) {
            singleLine.substringAfterLast(':').toIntOrNull()
        } else {
            null
        }
        return if (port != null && port in MIN_LISTEN_PORT..MAX_LISTEN_PORT) singleLine else null
    }
}
