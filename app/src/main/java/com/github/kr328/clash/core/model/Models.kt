package com.github.kr328.clash.core.model

import androidx.compose.runtime.Immutable
import kotlinx.serialization.Serializable

typealias Traffic = Long

@Immutable
@Serializable
data class Proxy(
    val name: String,
    val title: String = name,
    val subtitle: String = "",
    val type: String = "Shadowsocks",
    val delay: Int = -1,
    val isGroup: Boolean = false,
)

@Immutable
@Serializable
data class ProxyGroup(
    val type: String,
    val proxies: List<Proxy> = emptyList(),
    val now: String = "",
    val hidden: Boolean = false,
)

enum class ProxySort {
    Default, Title, Delay
}

@Immutable
@Serializable
data class TunnelState(
    val mode: String = "rule",
)
