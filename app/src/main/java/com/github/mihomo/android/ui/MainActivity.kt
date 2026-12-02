@file:Suppress("InjectDispatcher")

package com.github.mihomo.android.ui

import android.Manifest
import android.app.LocaleManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.LocaleList
import android.os.PowerManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.lifecycle.lifecycleScope
import com.github.mihomo.android.core.ClashCore
import com.github.mihomo.android.data.LogRepository
import com.github.mihomo.android.data.SettingsManager
import com.github.mihomo.android.service.MihomoVpnService
import com.github.mihomo.android.service.VpnState
import com.github.mihomo.android.ui.components.CupertinoToast
import com.github.mihomo.android.i18n.AppStrings
import com.github.mihomo.android.ui.theme.MihomoTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.Locale

private const val KEY_NOTIFICATION_PERMISSION_REQUESTED = "notification_permission_requested"

/**
 * Maps an in-app language code (`"SYSTEM"`, `"zh"`, `"en"`, `"ru"`) to a BCP-47 tag list
 * for Android 13+ per-app [LocaleManager] synchronization. Returns an empty string for `"SYSTEM"`.
 */
internal fun resolvePlatformLocaleTags(languageCode: String): String =
    when (languageCode.trim().lowercase(Locale.ROOT)) {
        "zh" -> "zh"
        "en" -> "en"
        "ru" -> "ru"
        else -> ""
    }

/**
 * Synchronizes the in-app language preference with Android 13+ [LocaleManager] so system
 * notifications, share sheets, and per-app language settings stay aligned. Only writes when
 * the target differs from the current value to avoid redundant activity recreation loops.
 */
internal fun syncAppLocaleWithSystem(context: Context, languageCode: String) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
    val localeManager = context.getSystemService(LocaleManager::class.java) ?: return
    val tags = resolvePlatformLocaleTags(languageCode)
    val target = if (tags.isEmpty()) LocaleList.getEmptyLocaleList() else LocaleList.forLanguageTags(tags)
    if (localeManager.applicationLocales != target) {
        runCatching { localeManager.applicationLocales = target }
    }
}

/**
 * Activity shell: owns permission flows and theme wiring. All UI orchestration
 * (navigation state, tabs, sub-screens, speed-test logic) lives in [MainAppScreen].
 */
class MainActivity : ComponentActivity() {

    private lateinit var settingsManager: SettingsManager

    private val vpnPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            MihomoVpnService.start(this)
        } else {
            CupertinoToast.show(
                AppStrings.get("vpn_permission_required", uiLanguage()),
                isDestructive = true
            )
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        // The toast host collects a MutableStateFlow, so show() only needs the main thread;
        // permission callbacks always land on it. runCatching guards the rare case where the
        // user answers before the first composition exists to collect the flow.
        runCatching {
            CupertinoToast.show(
                AppStrings.get(
                    if (granted) "notification_permission_granted" else "notification_permission_denied",
                    uiLanguage()
                ),
                isDestructive = !granted
            )
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        settingsManager = SettingsManager(this)
        syncAppLocaleWithSystem(this, settingsManager.appLanguage)

        if (savedInstanceState == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val prefs = getSharedPreferences("mihomo_settings", MODE_PRIVATE)
            val alreadyRequested = prefs.getBoolean(KEY_NOTIFICATION_PERMISSION_REQUESTED, false)
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted && !alreadyRequested) {
                prefs.edit { putBoolean(KEY_NOTIFICATION_PERMISSION_REQUESTED, true) }
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        setContent {
            var themeMode by remember { mutableStateOf(settingsManager.themeMode) }
            var appFont by remember { mutableStateOf(settingsManager.appFont) }
            MihomoTheme(
                themeMode = themeMode,
                appFont = appFont
            ) {
                MainAppScreen(
                    settingsManager = settingsManager,
                    onToggleVpn = { handleToggleVpn() },
                    currentThemeMode = themeMode,
                    currentAppFont = appFont,
                    onThemeModeChanged = { newMode ->
                        settingsManager.themeMode = newMode
                        themeMode = newMode
                    },
                    onAppFontChanged = { newFont ->
                        settingsManager.appFont = newFont
                        appFont = newFont
                    }
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        MihomoVpnService.onUiStarted()
        // The screen-state receiver lives in the VPN service; if the service was destroyed
        // while the screen was off, LogRepository (and the native core) could stay gated off.
        // Refresh both from the authoritative PowerManager state off the main thread.
        lifecycleScope.launch(Dispatchers.IO) {
            val interactive = (getSystemService(POWER_SERVICE) as? PowerManager)?.isInteractive ?: true
            LogRepository.isScreenOff = !interactive
            if (interactive) ClashCore.setSuspended(false)
        }
    }

    override fun onStop() {
        MihomoVpnService.onUiStopped()
        super.onStop()
    }

    private fun uiLanguage(): String =
        if (::settingsManager.isInitialized) settingsManager.appLanguage else "SYSTEM"

    private fun handleToggleVpn() {
        val currentStatus = MihomoVpnService.vpnState.value.status
        if (currentStatus == VpnState.Status.RUNNING || currentStatus == VpnState.Status.STARTING) {
            MihomoVpnService.stop(this)
        } else {
            val vpnIntent = VpnService.prepare(this)
            if (vpnIntent != null) {
                vpnPermissionLauncher.launch(vpnIntent)
            } else {
                MihomoVpnService.start(this)
            }
        }
    }
}
