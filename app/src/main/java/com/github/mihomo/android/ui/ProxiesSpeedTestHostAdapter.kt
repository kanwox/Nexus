package com.github.mihomo.android.ui

import android.app.Application
import com.github.kr328.clash.core.model.ProxyGroup
import com.github.mihomo.android.data.ParsedProfile

/**
 * Bridges [ProxiesViewModel] and [ProxiesRuntimeCacheStore] to the [SpeedTestHost] interface,
 * keeping [ProxiesViewModel] lean and within Detekt's class-size and method-count budgets.
 */
internal class ProxiesSpeedTestHostAdapter(
    private val appProvider: () -> Application,
    private val cacheStore: ProxiesRuntimeCacheStore,
    private val scopeEpochProvider: () -> Long,
    private val proxyGroupsProvider: () -> List<String>,
    private val parsedProfileProvider: () -> ParsedProfile,
    private val fallbackGroupProvider: (String) -> ProxyGroup?
) : SpeedTestHost {
    override fun appContext(): Application = appProvider()
    override fun currentScopeId(): String = cacheStore.currentScopeId()
    override fun currentScopeEpoch(): Long = scopeEpochProvider()
    override fun proxyGroupsSnapshot(): List<String> = proxyGroupsProvider()
    override fun parsedProfileSnapshot(): ParsedProfile = parsedProfileProvider()
    override fun readLiveGroup(groupName: String): ProxyGroup? = cacheStore.readLiveGroupSnapshot(groupName)
    override fun fallbackGroupData(groupName: String): ProxyGroup? = fallbackGroupProvider(groupName)
    override fun readDelayForScope(scopeId: String, scopeEpoch: Long, key: String): Int? =
        cacheStore.readDelayInScope(scopeId, key, scopeEpoch)
    override fun recordDelayForScope(scopeId: String, scopeEpoch: Long, key: String, delay: Int) =
        cacheStore.recordDelayInScope(scopeId, key, delay, scopeEpoch)
    override fun recordProbeResultForScope(scopeId: String, scopeEpoch: Long, key: String, delay: Int) =
        cacheStore.recordProbeInScope(scopeId, key, delay, scopeEpoch)
    override fun completeProbeForScope(
        scopeId: String,
        scopeEpoch: Long,
        groupName: String,
        nodeName: String,
        delay: Int
    ) = cacheStore.completeProbeInScope(scopeId, groupName, nodeName, delay, scopeEpoch)
    override fun failProbeForScope(
        scopeId: String,
        scopeEpoch: Long,
        groupName: String,
        nodeName: String,
        reason: String?
    ) = cacheStore.failProbeInScope(scopeId, groupName, nodeName, reason, scopeEpoch)
    override fun completeGroupForScope(
        scopeId: String,
        scopeEpoch: Long,
        groupName: String,
        groupDelay: Int,
        nodeNames: List<String>
    ) = cacheStore.completeGroupInScope(scopeId, groupName, groupDelay, nodeNames, scopeEpoch)
    override fun failGroupForScope(scopeId: String, scopeEpoch: Long, groupName: String, reason: String?) =
        cacheStore.failGroupInScope(scopeId, groupName, reason, scopeEpoch)
    override fun finishGroupTestingForScope(
        scopeId: String,
        scopeEpoch: Long,
        groupName: String,
        nodeNames: List<String>
    ) = cacheStore.finishGroupTestingInScope(scopeId, groupName, nodeNames, scopeEpoch)
    override fun isTesting(key: String): Boolean = cacheStore.isTesting(key)
    override fun addTestingForScope(scopeId: String, scopeEpoch: Long, key: String) =
        cacheStore.addTestingKeyInScope(scopeId, key, scopeEpoch)
    override fun addTestingKeysForScope(scopeId: String, scopeEpoch: Long, keys: Collection<String>) =
        cacheStore.addTestingKeysInScope(scopeId, keys, scopeEpoch)
    override fun removeTestingForScope(scopeId: String, scopeEpoch: Long, key: String) =
        cacheStore.removeTestingKeyInScope(scopeId, key, scopeEpoch)
    override fun findGroupContainingNode(nodeName: String): String? =
        cacheStore.resolveGroupForNode(nodeName, parsedProfileProvider().groups)
    override fun updateLiveGroupNow(groupName: String, now: String, expectedScopeEpoch: Long) =
        cacheStore.updateLiveGroupSelectedNode(groupName, now, expectedScopeEpoch)
    override suspend fun publishDelayCacheOnMain() = cacheStore.publishDelayCacheSnapshotOnMain()
}
