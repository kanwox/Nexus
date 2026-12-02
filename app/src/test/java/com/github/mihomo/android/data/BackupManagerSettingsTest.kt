package com.github.mihomo.android.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests for the backup settings snapshot.
 *
 * [BackupManager.SETTINGS_SNAPSHOT_KEYS] is the single list of backed-up settings; the
 * snapshot writer and the restore reader must agree on it, otherwise a setting is
 * written into the backup but never read back (or the other way round).
 */
class BackupManagerSettingsTest {

    @Test
    fun `the snapshot key list has no duplicates`() {
        val keys = BackupManager.SETTINGS_SNAPSHOT_KEYS
        assertEquals(keys.size, keys.toSet().size)
    }

    @Test
    fun `the snapshot covers the settings that carry user state`() {
        val keys = BackupManager.SETTINGS_SNAPSHOT_KEYS
        // The LAN password and switch must be part of the snapshot: they are the
        // security-relevant pair that the restore has to handle together.
        assertTrue("allowLan" in keys)
        assertTrue("allowLanPassword" in keys)
        assertTrue("appFont" in keys)
        assertTrue("themeMode" in keys)
        assertTrue("blockThirdPartyDns" in keys)
        assertTrue("allowPrivateSubscriptionHosts" in keys)
    }

    @Test
    fun `the snapshot key list matches the keys the restore reads`() {
        // The restore reads exactly these keys (plus the per-group "sel_node_*" picks).
        val restoredByRestore = setOf(
            "tunnelMode", "tunStack", "perAppProxyMode", "selectedPackages", "bootOnStartup",
            "allowLan", "fakeIpEnabled", "ipv6Enabled", "allowLanPassword", "dnsIpv6Enabled",
            "dnsNameservers", "dnsFallbackServers", "mixedPort", "tunMtu",
            "allowBypassEnabled", "allowPrivateSubscriptionHosts", "blockThirdPartyDns",
            "proxiesViewMode", "visibleShortcuts", "shortcutOrder", "scriptingEnabled",
            "showGroupIcons", "nodeColumns", "nodeSortMode", "logLevel", "themeMode",
            "appLanguage", "appFont"
        )
        assertEquals(restoredByRestore, BackupManager.SETTINGS_SNAPSHOT_KEYS.toSet())
        assertFalse("killSwitchEnabled" in BackupManager.SETTINGS_SNAPSHOT_KEYS)
    }

    @Test
    fun `sanitizeRestoredEnumSetting validates and normalizes enum allowlists`() {
        assertEquals("rule", BackupManager.sanitizeRestoredEnumSetting("tunnelMode", "RULE"))
        assertEquals("global", BackupManager.sanitizeRestoredEnumSetting("tunnelMode", "global"))
        assertEquals("direct", BackupManager.sanitizeRestoredEnumSetting("tunnelMode", "Direct"))
        assertNull(BackupManager.sanitizeRestoredEnumSetting("tunnelMode", "evil\nallow-lan: true"))

        assertEquals("mips", BackupManager.sanitizeRestoredEnumSetting("tunStack", "MIPS"))
        assertEquals("gvisor", BackupManager.sanitizeRestoredEnumSetting("tunStack", "gVisor"))
        assertNull(BackupManager.sanitizeRestoredEnumSetting("tunStack", "invalid"))

        assertEquals("warning", BackupManager.sanitizeRestoredEnumSetting("logLevel", "WARNING"))
        assertEquals("silent", BackupManager.sanitizeRestoredEnumSetting("logLevel", "silent"))
        assertNull(BackupManager.sanitizeRestoredEnumSetting("logLevel", "trace"))

        assertEquals("TABS", BackupManager.sanitizeRestoredEnumSetting("proxiesViewMode", "tabs"))
        assertEquals("LIST", BackupManager.sanitizeRestoredEnumSetting("proxiesViewMode", "LIST"))
        assertNull(BackupManager.sanitizeRestoredEnumSetting("proxiesViewMode", "GRID"))

        assertEquals("DELAY", BackupManager.sanitizeRestoredEnumSetting("nodeSortMode", "delay"))
        assertEquals("NAME", BackupManager.sanitizeRestoredEnumSetting("nodeSortMode", "NAME"))
        assertNull(BackupManager.sanitizeRestoredEnumSetting("nodeSortMode", "RANDOM"))

        assertEquals("SYSTEM", BackupManager.sanitizeRestoredEnumSetting("appLanguage", "system"))
        assertEquals("zh", BackupManager.sanitizeRestoredEnumSetting("appLanguage", "ZH"))
        assertEquals("ru", BackupManager.sanitizeRestoredEnumSetting("appLanguage", "ru"))
        assertNull(BackupManager.sanitizeRestoredEnumSetting("appLanguage", "fr"))
    }

    @Test
    fun `decideSecurityFlagRestore blocks silent escalation from untrusted backup`() {
        val blocked = BackupManager.decideSecurityFlagRestore(wantsEnabled = true, currentlyEnabled = false)
        assertFalse(blocked.enabled)
        assertTrue(blocked.blockedEscalation)

        val preserved = BackupManager.decideSecurityFlagRestore(wantsEnabled = true, currentlyEnabled = true)
        assertTrue(preserved.enabled)
        assertFalse(preserved.blockedEscalation)

        val disabled = BackupManager.decideSecurityFlagRestore(wantsEnabled = false, currentlyEnabled = true)
        assertFalse(disabled.enabled)
        assertFalse(disabled.blockedEscalation)
    }
}
