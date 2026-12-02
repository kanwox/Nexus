package com.github.mihomo.android

import android.app.Application
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.StrictMode
import android.util.Log
import com.github.kr328.clash.common.Global
import com.github.mihomo.android.core.ClashCore
import com.github.mihomo.android.data.ConfigManager
import com.github.mihomo.android.data.DiagnosticsExporter
import com.github.mihomo.android.data.SubscriptionUpdateWorker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.system.exitProcess

class MihomoApplication : Application() {
    companion object {
        private const val TAG = "MihomoApp"

        lateinit var instance: MihomoApplication
            private set
        const val CRASH_FILE_NAME = "last_crash.txt"

        private val FALLBACK_URL_QUERY_REGEX =
            Regex("""(?i)\b([a-z][a-z0-9+.-]{1,15}://[^\s?]*)\?[^\s"']*""")
        private val FALLBACK_USERINFO_REGEX =
            Regex("""(?i)\b([a-z][a-z0-9+.-]{1,15}://)(?:[^\s/@]+@)+""")

        /**
         * True when this build runs on an emulator.
         *
         * The Go core cannot run under ARM translation (SIGILL inside libclash), so a
         * debuggable build on an emulator must never load the native libraries.
         */
        fun isEmulator(): Boolean =
            Build.MODEL.contains("Emulator", ignoreCase = true) ||
                Build.MODEL.contains("sdk_gphone", ignoreCase = true) ||
                Build.PRODUCT.contains("sdk_gphone", ignoreCase = true) ||
                Build.HARDWARE.contains("ranchu", ignoreCase = true) ||
                Build.HARDWARE.contains("goldfish", ignoreCase = true) ||
                (Build.FINGERPRINT.startsWith("generic") &&
                    Build.SUPPORTED_ABIS.none { it.equals("arm64-v8a", ignoreCase = true) })

        /** True when the current runtime should skip loading the arm64-only native core. */
        fun shouldSkipNativeCore(): Boolean = isDebuggable() && isEmulator()

        /** True when the installed build is marked debuggable. */
        fun isDebuggable(): Boolean {
            if (!::instance.isInitialized) return false
            return (instance.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        }

        /**
         * Redacts URLs, queries, and credentials before persisting a crash report to disk.
         * Fails closed by returning `null` if both primary and fallback redactors throw.
         */
        internal fun redactCrashReportOrNull(raw: String): String? {
            return runCatching {
                DiagnosticsExporter.redact(raw)
            }.recoverCatching {
                raw.replace(FALLBACK_USERINFO_REGEX, "\$1***")
                    .replace(FALLBACK_URL_QUERY_REGEX, "\$1?***")
            }.getOrNull()
        }

        /** Backwards-compatible wrapper that never returns unredacted text. */
        internal fun redactCrashReport(raw: String): String =
            redactCrashReportOrNull(raw) ?: "<crash report omitted: redaction failed>"
    }

    @Suppress("InjectDispatcher")
    private val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        instance = this
        enableDebugStrictModeIfNeeded()
        installCrashLogger()
        Global.init(this)
        Log.i(TAG, "Application initialized with Global context")

        // Sync background subscription auto-update schedule off the main thread to avoid disk I/O
        // during cold startup and only keep periodic work registered when auto-update is enabled.
        syncSubscriptionScheduleAsync()
        migrateLegacyScriptScopesAsync()
        initNativeCoreAsync()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_UI_HIDDEN && ClashCore.isCoreLoaded) {
            applicationScope.launch {
                ClashCore.forceGcSafely()
            }
        }
    }

    private fun enableDebugStrictModeIfNeeded() {
        if ((applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) == 0) return
        StrictMode.setThreadPolicy(
            StrictMode.ThreadPolicy.Builder()
                .detectDiskReads()
                .detectDiskWrites()
                .detectNetwork()
                .penaltyLog()
                .build()
        )
        StrictMode.setVmPolicy(
            StrictMode.VmPolicy.Builder()
                .detectLeakedClosableObjects()
                .detectActivityLeaks()
                .penaltyLog()
                .build()
        )
    }

    private fun syncSubscriptionScheduleAsync() {
        applicationScope.launch {
            runCatching { SubscriptionUpdateWorker.syncSchedule(this@MihomoApplication) }
                .onFailure { Log.w(TAG, "Failed to sync subscription auto-update schedule", it) }
        }
    }

    private fun migrateLegacyScriptScopesAsync() {
        applicationScope.launch {
            runLegacyScriptMigration()
        }
    }

    private fun runLegacyScriptMigration() {
        runCatching {
            ConfigManager.migrateLegacyScriptScopes(this@MihomoApplication)
        }.onFailure { e ->
            Log.w(TAG, "Script scope migration failed", e)
        }
    }

    private fun initNativeCoreAsync() {
        val debuggableBuild = (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        if (debuggableBuild && isEmulator()) {
            Log.w(TAG, "Emulator detected; skipping native core init (debug-only)")
            return
        }
        // Load libclash.so and initialize the native bridge off the main thread so cold
        // startup and BroadcastReceiver wakeups (e.g. BootReceiver) cannot stall the UI/main looper.
        // ClashCore.init is @Synchronized, so any concurrent caller waits safely until ready.
        applicationScope.launch {
            try {
                ClashCore.init(this@MihomoApplication)
            } catch (e: Throwable) {
                Log.e(TAG, "ClashCore initial setup deferred: ${e.message}", e)
            }
        }
    }

    /** Writes the last uncaught exception to last_crash.txt (fail-closed redacted) so crashes can be diagnosed. */
    private fun installCrashLogger() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
                val stackTrace = runCatching { Log.getStackTraceString(throwable) }
                    .getOrElse { "${throwable::class.java.name}: ${throwable.message}" }
                val rawText = "time: $stamp\nthread: ${thread.name}\n\n$stackTrace"
                val safeText = redactCrashReportOrNull(rawText)
                    ?: "time: $stamp\nthread: ${thread.name}\n\n<redaction failed: ${throwable::class.java.name}>"
                runCatching { File(filesDir, CRASH_FILE_NAME).writeText(safeText) }
                if (isDebuggable()) {
                    Log.e(TAG, "Uncaught exception", throwable)
                } else {
                    Log.e(TAG, "Uncaught exception: ${throwable::class.java.name}")
                }
            }
            if (previous != null) {
                previous.uncaughtException(thread, throwable)
            } else {
                Log.e(TAG, "No previous uncaught exception handler; terminating")
                exitProcess(2)
            }
        }
    }
}
