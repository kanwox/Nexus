package com.github.mihomo.android.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.util.Log
import com.github.mihomo.android.data.ConfigManager
import com.github.mihomo.android.data.SettingsManager
import com.github.mihomo.android.service.MihomoVpnService
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class BootReceiver : BroadcastReceiver() {
    companion object {
        private const val TAG = "BootReceiver"
        private const val BROADCAST_TIMEOUT_MS = 8_000L
    }

    @Suppress("InjectDispatcher")
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) {
            Log.w(TAG, "Ignoring unsupported broadcast action: $action")
            return
        }
        Log.i(TAG, "Received broadcast action: $action")
        val appContext = context.applicationContext
        val pendingResult = goAsync()
        val finished = AtomicBoolean(false)
        fun finishOnce() {
            if (finished.compareAndSet(false, true)) {
                runCatching { pendingResult.finish() }
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        lateinit var watchdog: kotlinx.coroutines.Job
        val workJob = scope.launch(start = CoroutineStart.LAZY) {
            try {
                handleBroadcast(appContext, action, isTimedOut = { finished.get() })
            } catch (ce: CancellationException) {
                Log.w(TAG, "Cancelled broadcast handling due to timeout: $action")
                throw ce
            } catch (t: Throwable) {
                Log.e(TAG, "Error handling broadcast action: $action", t)
            } finally {
                watchdog.cancel()
                finishOnce()
                scope.cancel()
            }
        }
        watchdog = scope.launch {
            delay(BROADCAST_TIMEOUT_MS.milliseconds)
            if (finished.compareAndSet(false, true)) {
                Log.w(TAG, "Timed out handling broadcast action: $action; cancelling worker before closing exemption")
                workJob.cancel()
                runCatching { pendingResult.finish() }
                scope.cancel()
            }
        }
        workJob.start()
    }

    private fun handleBroadcast(
        context: Context,
        action: String,
        isTimedOut: () -> Boolean
    ) {
        if (isTimedOut()) return
        val settingsManager = SettingsManager(context)

        if (action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            // MY_PACKAGE_REPLACED fires on EVERY app update. Restarting the tunnel then
            // would resurrect a tunnel the user had deliberately stopped, so only continue
            // when the persisted intent says the tunnel was running before the update.
            if (!settingsManager.vpnIntentActive) {
                Log.i(TAG, "App updated while the tunnel was stopped; not starting it")
                return
            }
            Log.i(TAG, "App updated while the tunnel was running; restarting it")
            startVpnService(context, isTimedOut)
            return
        }

        if (action == Intent.ACTION_BOOT_COMPLETED) {
            if (settingsManager.bootOnStartup) {
                startVpnService(context, isTimedOut)
            } else {
                MihomoVpnService.clearPersistedIntent(context)
                Log.i(TAG, "Boot on startup is disabled, ignoring")
            }
        }
    }

    private fun startVpnService(context: Context, isTimedOut: () -> Boolean) {
        if (isTimedOut()) {
            Log.w(TAG, "Skipping VPN start because broadcast timeout elapsed")
            return
        }
        if (VpnService.prepare(context) != null) {
            Log.w(TAG, "VPN permission not prepared; clearing persisted intent and skipping boot start")
            MihomoVpnService.clearPersistedIntent(context)
            return
        }
        val profiles = ConfigManager.getProfiles(context)
        if (profiles.isEmpty()) {
            Log.w(TAG, "No profiles available; clearing persisted intent and skipping boot start")
            MihomoVpnService.clearPersistedIntent(context)
            return
        }
        if (isTimedOut()) {
            Log.w(TAG, "Skipping VPN start because broadcast exemption window closed during profile lookup")
            return
        }
        Log.i(TAG, "Boot/update auto-start preconditions met, launching MihomoVpnService")
        MihomoVpnService.start(context)
    }
}
