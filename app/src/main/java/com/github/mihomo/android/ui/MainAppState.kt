@file:Suppress("InjectDispatcher")

package com.github.mihomo.android.ui

import android.content.Context
import android.net.Uri
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.core.net.toUri
import com.github.mihomo.android.core.ClashCore
import com.github.mihomo.android.core.model.TunnelMode
import com.github.mihomo.android.data.AppFont
import com.github.mihomo.android.data.InstalledApp
import com.github.mihomo.android.data.SettingsManager
import com.github.mihomo.android.data.ThemeMode
import com.github.mihomo.android.i18n.AppStrings
import com.github.mihomo.android.ui.components.CupertinoToast
import com.github.mihomo.android.ui.screens.ProxiesScrollState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

enum class SubScreen {
    PROFILES,
    PROFILE_OVERRIDE,
    APP_ROUTING,
    LOGS,
    SCRIPTS,
    RULES,
    DNS,
    DNS_SETTINGS,
    REQUESTS,
    NETWORK_SHARE,
    APPEARANCE,
    CORE,
    QR_SCAN,
    VPN_TUNNEL,
    ABOUT
}

/** Persists the sub-screen back stack across configuration changes without throwing on unknown names. */
internal val subScreenStackSaver: Saver<List<SubScreen>, String> = Saver(
    save = { stack -> stack.joinToString(",") { it.name } },
    restore = { raw ->
        if (raw.isBlank()) {
            emptyList()
        } else {
            raw.split(",").mapNotNull { name -> SubScreen.entries.firstOrNull { it.name == name } }
        }
    }
)

/**
 * Serializes core reload / sensitive preference writes behind a [Mutex] and tracks per-key
 * monotonic version numbers so rapid overlapping toggles can never execute out of order or
 * roll back a newer user choice (`UI-19`).
 */
internal class CoreReloadCoordinator(
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate
) {
    private val mutex = Mutex()
    private val versionCounter = AtomicLong(0L)
    private val latestVersionByKey = ConcurrentHashMap<String, Long>()

    fun nextVersion(key: String): Long {
        val version = versionCounter.incrementAndGet()
        latestVersionByKey[key] = version
        return version
    }

    fun isLatest(key: String, version: Long): Boolean = latestVersionByKey[key] == version

    @Suppress("LongParameterList")
    fun enqueue(
        scope: CoroutineScope,
        key: String,
        reloadAction: suspend () -> Boolean,
        onRollback: () -> Unit,
        onSuccess: () -> Unit = {},
        onFailureToast: () -> Unit = {}
    ): Job {
        val version = nextVersion(key)
        return scope.launch(ioDispatcher) {
            val outcome = mutex.withLock {
                if (!isLatest(key, version)) return@withLock null
                try {
                    reloadAction()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    false
                }
            } ?: return@launch

            if (!isLatest(key, version)) return@launch
            if (outcome) {
                withContext(mainDispatcher) {
                    if (isLatest(key, version)) onSuccess()
                }
            } else {
                withContext(mainDispatcher) {
                    if (!isLatest(key, version)) return@withContext
                    onRollback()
                    onFailureToast()
                }
            }
        }
    }

    @Suppress("LongParameterList")
    fun enqueueLanPasswordSave(
        scope: CoroutineScope,
        persistAction: suspend () -> Boolean,
        reloadAction: suspend () -> Boolean,
        rollbackPersistAction: suspend () -> Unit,
        onPersistFailed: () -> Unit,
        onReloadFailed: () -> Unit,
        onSuccess: () -> Unit
    ): Job {
        val key = "allow_lan_password"
        val version = nextVersion(key)
        return scope.launch(ioDispatcher) {
            val result = mutex.withLock {
                if (!isLatest(key, version)) return@withLock null
                val persisted = try {
                    persistAction()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    false
                }
                if (!persisted) return@withLock LanPasswordSaveOutcome.PERSIST_FAILED
                if (!isLatest(key, version)) return@withLock null
                val reloaded = try {
                    reloadAction()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    false
                }
                if (reloaded) {
                    LanPasswordSaveOutcome.SUCCESS
                } else {
                    if (isLatest(key, version)) {
                        runCatching { rollbackPersistAction() }
                    }
                    LanPasswordSaveOutcome.RELOAD_FAILED
                }
            } ?: return@launch

            withContext(mainDispatcher) {
                if (!isLatest(key, version)) return@withContext
                when (result) {
                    LanPasswordSaveOutcome.SUCCESS -> onSuccess()
                    LanPasswordSaveOutcome.PERSIST_FAILED -> onPersistFailed()
                    LanPasswordSaveOutcome.RELOAD_FAILED -> onReloadFailed()
                }
            }
        }
    }

    private enum class LanPasswordSaveOutcome {
        SUCCESS,
        PERSIST_FAILED,
        RELOAD_FAILED
    }
}

@Stable
internal class BackupDialogState(
    showPasswordDialog: Boolean = false,
    showImportPasswordDialog: Boolean = false,
    showPlainConfirmDialog: Boolean = false,
    importFailures: List<String> = emptyList(),
    securityNotices: List<String> = emptyList(),
    pendingExportUri: Uri? = null,
    pendingImportUri: Uri? = null
) {
    var showPasswordDialog by mutableStateOf(showPasswordDialog)
    var showImportPasswordDialog by mutableStateOf(showImportPasswordDialog)
    var showPlainConfirmDialog by mutableStateOf(showPlainConfirmDialog)
    var importFailures by mutableStateOf(importFailures)
    var securityNotices by mutableStateOf(securityNotices)
    var password by mutableStateOf("")
    var pendingExportUri by mutableStateOf(pendingExportUri)
    var pendingImportUri by mutableStateOf(pendingImportUri)

    companion object {
        /**
         * Saves dialog visibility, pending URIs, and user-facing notices across configuration
         * changes (`EXT-10`). Plaintext passwords are intentionally omitted from the saved Bundle.
         */
        val Saver: Saver<BackupDialogState, Any> = listSaver(
            save = { state ->
                listOf(
                    state.showPasswordDialog,
                    state.showImportPasswordDialog,
                    state.showPlainConfirmDialog,
                    ArrayList(state.importFailures),
                    ArrayList(state.securityNotices),
                    state.pendingExportUri?.toString(),
                    state.pendingImportUri?.toString()
                )
            },
            restore = { saved ->
                @Suppress("UNCHECKED_CAST")
                BackupDialogState(
                    showPasswordDialog = saved.getOrNull(0) as? Boolean ?: false,
                    showImportPasswordDialog = saved.getOrNull(1) as? Boolean ?: false,
                    showPlainConfirmDialog = saved.getOrNull(2) as? Boolean ?: false,
                    importFailures = (saved.getOrNull(3) as? List<String>).orEmpty(),
                    securityNotices = (saved.getOrNull(4) as? List<String>).orEmpty(),
                    pendingExportUri = (saved.getOrNull(5) as? String)?.takeIf { it.isNotBlank() }?.toUri(),
                    pendingImportUri = (saved.getOrNull(6) as? String)?.takeIf { it.isNotBlank() }?.toUri()
                )
            }
        )
    }
}

@Suppress("LongParameterList")
@Stable
internal class MainAppState(
    val settingsManager: SettingsManager,
    initialTab: Int,
    initialSubScreenStack: List<SubScreen>,
    initialOverrideProfileId: String?,
    initialQrPrefillUrl: String? = null,
    val backupDialogs: BackupDialogState = BackupDialogState(),
    private val onPersistSubScreenState: (List<SubScreen>, String?) -> Unit,
    private val onPersistTab: (Int) -> Unit,
    private val onPersistQrPrefillUrl: (String?) -> Unit = {},
    private val onThemeModeChanged: (ThemeMode) -> Unit,
    private val onAppFontChanged: (AppFont) -> Unit,
    internal val reloadCoordinator: CoreReloadCoordinator = CoreReloadCoordinator()
) {
    var currentTab by mutableIntStateOf(initialTab)
        private set
    val subScreenStack = mutableStateListOf<SubScreen>().apply { addAll(initialSubScreenStack) }
    val currentSubScreen: SubScreen?
        get() = subScreenStack.lastOrNull()
    val parentSubScreen: SubScreen?
        get() = if (subScreenStack.size >= 2) subScreenStack[subScreenStack.size - 2] else null
    var edgeBackBlockedByChild by mutableStateOf(false)
    var overrideTargetProfileId by mutableStateOf(initialOverrideProfileId)

    var tunnelMode by mutableStateOf(TunnelMode.fromString(settingsManager.tunnelMode))
    var appLanguage by mutableStateOf(settingsManager.appLanguage)
    var visibleShortcuts by mutableStateOf(settingsManager.visibleShortcuts)
    var shortcutOrder by mutableStateOf(settingsManager.shortcutOrder)
    var proxiesViewMode by mutableStateOf(settingsManager.proxiesViewMode)
    var showGroupIcons by mutableStateOf(settingsManager.showGroupIcons)
    var nodeColumns by mutableIntStateOf(settingsManager.nodeColumns)
    var nodeSortMode by mutableStateOf(settingsManager.nodeSortMode)
    var scriptingEnabled by mutableStateOf(settingsManager.scriptingEnabled)
    var rewriteEnabled by mutableStateOf(settingsManager.rewriteEnabled)
    var perAppMode by mutableStateOf(settingsManager.perAppProxyMode)
    var selectedPackages by mutableStateOf(settingsManager.selectedPackages)
    var installedApps by mutableStateOf(listOf<InstalledApp>())
    var isAppsLoading by mutableStateOf(false)
    var tunStack by mutableStateOf(settingsManager.tunStack)
    var bootOnStartup by mutableStateOf(settingsManager.bootOnStartup)
    var allowLan by mutableStateOf(settingsManager.allowLan)
    var ipv6Enabled by mutableStateOf(settingsManager.ipv6Enabled)
    var allowLanPassword by mutableStateOf("")
    var lanPasswordLoaded by mutableStateOf(false)
    var fakeIpEnabled by mutableStateOf(settingsManager.fakeIpEnabled)
    var dnsNameservers by mutableStateOf(settingsManager.dnsNameservers)
    var dnsFallbackServers by mutableStateOf(settingsManager.dnsFallbackServers)
    var blockThirdPartyDns by mutableStateOf(settingsManager.blockThirdPartyDns)
    var appRoutingDirty by mutableStateOf(false)

    @Suppress("DEPRECATION")
    var killSwitchEnabled by mutableStateOf(settingsManager.killSwitchEnabled)
    var allowBypassEnabled by mutableStateOf(settingsManager.allowBypassEnabled)
    var allowPrivateSubs by mutableStateOf(settingsManager.allowPrivateSubscriptionHosts)
    var mixedPort by mutableIntStateOf(settingsManager.mixedPort)
    var tunMtu by mutableIntStateOf(settingsManager.tunMtu)

    private var _qrPrefillUrl by mutableStateOf(initialQrPrefillUrl)
    var qrPrefillUrl: String?
        get() = _qrPrefillUrl
        set(value) {
            _qrPrefillUrl = value
            onPersistQrPrefillUrl(value)
        }

    fun selectTab(tabIndex: Int) {
        if (tabIndex != currentTab) {
            currentTab = tabIndex
            onPersistTab(tabIndex)
        }
    }

    fun openSubScreen(target: SubScreen, parent: SubScreen? = null) {
        edgeBackBlockedByChild = false
        if (parent == null) {
            subScreenStack.clear()
            subScreenStack.add(target)
        } else {
            val parentIdx = subScreenStack.lastIndexOf(parent)
            if (parentIdx >= 0) {
                while (subScreenStack.size > parentIdx + 1) {
                    subScreenStack.removeAt(subScreenStack.lastIndex)
                }
            } else {
                subScreenStack.add(parent)
            }
            if (subScreenStack.lastOrNull() != target) {
                subScreenStack.add(target)
            }
        }
        onPersistSubScreenState(subScreenStack.toList(), overrideTargetProfileId)
    }

    fun openProfileOverride(profileId: String) {
        overrideTargetProfileId = profileId
        openSubScreen(SubScreen.PROFILE_OVERRIDE, parent = SubScreen.PROFILES)
    }

    fun navigateBackSubScreen() {
        edgeBackBlockedByChild = false
        if (subScreenStack.isNotEmpty()) {
            subScreenStack.removeAt(subScreenStack.lastIndex)
        }
        onPersistSubScreenState(subScreenStack.toList(), overrideTargetProfileId)
    }

    suspend fun loadEncryptedPreferences() {
        val lanPwd = withContext(Dispatchers.IO) { settingsManager.allowLanPassword }
        if (!lanPasswordLoaded) {
            allowLanPassword = lanPwd
            lanPasswordLoaded = true
        }
    }

    fun reloadCoreWithRollback(
        scope: CoroutineScope,
        key: String,
        context: Context,
        reloadAction: suspend () -> Boolean = { ClashCore.reloadActiveConfig(context) },
        onRollback: () -> Unit,
        onSuccess: () -> Unit = {}
    ): Job {
        val langSnapshot = appLanguage
        return reloadCoordinator.enqueue(
            scope = scope,
            key = key,
            reloadAction = reloadAction,
            onRollback = onRollback,
            onSuccess = onSuccess,
            onFailureToast = {
                CupertinoToast.show(
                    AppStrings.get("core_reload_failed", langSnapshot),
                    isDestructive = true
                )
            }
        )
    }

    fun saveLanPasswordWithRollback(
        scope: CoroutineScope,
        newPassword: String,
        coreActive: Boolean,
        context: Context
    ): Job {
        val prevPassword = allowLanPassword
        val prevAllowLan = allowLan
        val cleaned = newPassword.trim()
        allowLanPassword = cleaned
        lanPasswordLoaded = true
        val disabledLanForBlank = cleaned.isBlank() && allowLan
        if (disabledLanForBlank) {
            allowLan = false
            settingsManager.allowLan = false
        }
        val langSnapshot = appLanguage
        return reloadCoordinator.enqueueLanPasswordSave(
            scope = scope,
            persistAction = { settingsManager.saveAllowLanPassword(cleaned) },
            reloadAction = {
                if (coreActive) ClashCore.reloadActiveConfig(context) else true
            },
            rollbackPersistAction = {
                settingsManager.saveAllowLanPassword(prevPassword)
                if (disabledLanForBlank) {
                    settingsManager.allowLan = prevAllowLan
                }
            },
            onPersistFailed = {
                allowLanPassword = prevPassword
                if (disabledLanForBlank) {
                    allowLan = prevAllowLan
                    settingsManager.allowLan = prevAllowLan
                }
                CupertinoToast.show(
                    AppStrings.get("lan_password_save_failed", langSnapshot),
                    isDestructive = true
                )
            },
            onReloadFailed = {
                allowLanPassword = prevPassword
                if (disabledLanForBlank) {
                    allowLan = prevAllowLan
                }
                CupertinoToast.show(
                    AppStrings.get("core_reload_failed", langSnapshot),
                    isDestructive = true
                )
            },
            onSuccess = {
                CupertinoToast.show(AppStrings.get("saved_toast", langSnapshot))
            }
        )
    }

    @Suppress("DEPRECATION")
    fun reloadNonSensitiveSettings() {
        tunnelMode = TunnelMode.fromString(settingsManager.tunnelMode)
        appLanguage = settingsManager.appLanguage
        visibleShortcuts = settingsManager.visibleShortcuts
        shortcutOrder = settingsManager.shortcutOrder
        proxiesViewMode = settingsManager.proxiesViewMode
        showGroupIcons = settingsManager.showGroupIcons
        nodeColumns = settingsManager.nodeColumns
        nodeSortMode = settingsManager.nodeSortMode
        scriptingEnabled = settingsManager.scriptingEnabled
        rewriteEnabled = settingsManager.rewriteEnabled
        perAppMode = settingsManager.perAppProxyMode
        selectedPackages = settingsManager.selectedPackages
        tunStack = settingsManager.tunStack
        bootOnStartup = settingsManager.bootOnStartup
        allowLan = settingsManager.allowLan
        ipv6Enabled = settingsManager.ipv6Enabled
        fakeIpEnabled = settingsManager.fakeIpEnabled
        dnsNameservers = settingsManager.dnsNameservers
        dnsFallbackServers = settingsManager.dnsFallbackServers
        blockThirdPartyDns = settingsManager.blockThirdPartyDns
        killSwitchEnabled = settingsManager.killSwitchEnabled
        allowBypassEnabled = settingsManager.allowBypassEnabled
        allowPrivateSubs = settingsManager.allowPrivateSubscriptionHosts
        mixedPort = settingsManager.mixedPort
        tunMtu = settingsManager.tunMtu
        onThemeModeChanged(settingsManager.themeMode)
        onAppFontChanged(settingsManager.appFont)
    }
}

@Composable
internal fun rememberMainAppState(
    settingsManager: SettingsManager,
    onThemeModeChanged: (ThemeMode) -> Unit,
    onAppFontChanged: (AppFont) -> Unit
): MainAppState {
    var savedTab by rememberSaveable { mutableIntStateOf(0) }
    var savedStack by rememberSaveable(stateSaver = subScreenStackSaver) {
        mutableStateOf<List<SubScreen>>(emptyList())
    }
    var savedOverrideId by rememberSaveable { mutableStateOf<String?>(null) }
    var savedQrPrefillUrl by rememberSaveable { mutableStateOf<String?>(null) }
    val savedBackupDialogs = rememberSaveable(saver = BackupDialogState.Saver) {
        BackupDialogState()
    }

    return remember(settingsManager, savedBackupDialogs) {
        MainAppState(
            settingsManager = settingsManager,
            initialTab = savedTab,
            initialSubScreenStack = savedStack,
            initialOverrideProfileId = savedOverrideId,
            initialQrPrefillUrl = savedQrPrefillUrl,
            backupDialogs = savedBackupDialogs,
            onPersistSubScreenState = { stack, overrideId ->
                savedStack = stack
                savedOverrideId = overrideId
            },
            onPersistTab = { tab -> savedTab = tab },
            onPersistQrPrefillUrl = { url -> savedQrPrefillUrl = url },
            onThemeModeChanged = onThemeModeChanged,
            onAppFontChanged = onAppFontChanged
        )
    }
}

internal class MainScrollStates(
    val settingsScrollState: ScrollState,
    val dashboardScrollState: ScrollState,
    val proxiesScrollState: ProxiesScrollState
)

@Composable
internal fun rememberMainScrollStates(): MainScrollStates {
    val settingsScroll = rememberScrollState()
    val dashboardScroll = rememberScrollState()
    val tabsListState = rememberLazyListState()
    val listModeState = rememberLazyListState()
    val groupRowState = rememberLazyListState()
    val expandedGroups = rememberSaveable(
        saver = Saver<SnapshotStateMap<String, Boolean>, HashMap<String, Boolean>>(
            save = { map -> HashMap(map) },
            restore = { saved ->
                mutableStateMapOf<String, Boolean>().apply { putAll(saved) }
            }
        )
    ) { mutableStateMapOf<String, Boolean>() }
    val perGroupTabStates = remember { mutableStateMapOf<String, LazyListState>() }

    return remember {
        MainScrollStates(
            settingsScrollState = settingsScroll,
            dashboardScrollState = dashboardScroll,
            proxiesScrollState = ProxiesScrollState(
                tabsListState = tabsListState,
                listModeState = listModeState,
                groupRowState = groupRowState,
                expandedGroups = expandedGroups,
                perGroupTabStates = perGroupTabStates
            )
        )
    }
}
