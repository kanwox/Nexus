@file:Suppress("InjectDispatcher")

package com.github.mihomo.android.ui

import android.content.SharedPreferences
import com.github.mihomo.android.data.AppFont
import com.github.mihomo.android.data.SettingsManager
import com.github.mihomo.android.data.ThemeMode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

private class FakeSharedPreferences : SharedPreferences {
    private val store = LinkedHashMap<String, Any?>()

    override fun getAll(): MutableMap<String, *> = HashMap(store)
    override fun getString(key: String?, defValue: String?): String? =
        (store[key] as? String) ?: defValue
    override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? {
        @Suppress("UNCHECKED_CAST")
        val value = store[key] as? Set<String> ?: return defValues
        return LinkedHashSet(value)
    }
    override fun getInt(key: String?, defValue: Int): Int = (store[key] as? Int) ?: defValue
    override fun getLong(key: String?, defValue: Long): Long = (store[key] as? Long) ?: defValue
    override fun getFloat(key: String?, defValue: Float): Float = (store[key] as? Float) ?: defValue
    override fun getBoolean(key: String?, defValue: Boolean): Boolean =
        (store[key] as? Boolean) ?: defValue
    override fun contains(key: String?): Boolean = store.containsKey(key)
    override fun edit(): SharedPreferences.Editor = FakeEditor()
    override fun registerOnSharedPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener?
    ) = Unit
    override fun unregisterOnSharedPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener?
    ) = Unit

    private inner class FakeEditor : SharedPreferences.Editor {
        private val pending = LinkedHashMap<String, Any?>()
        private val removals = HashSet<String>()
        private var clearAll = false

        override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply {
            if (key != null) {
                removals.remove(key)
                pending[key] = value
            }
        }
        override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = apply {
            if (key != null) {
                removals.remove(key)
                pending[key] = values?.let { LinkedHashSet(it) }
            }
        }
        override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply {
            if (key != null) {
                removals.remove(key)
                pending[key] = value
            }
        }
        override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply {
            if (key != null) {
                removals.remove(key)
                pending[key] = value
            }
        }
        override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply {
            if (key != null) {
                removals.remove(key)
                pending[key] = value
            }
        }
        override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply {
            if (key != null) {
                removals.remove(key)
                pending[key] = value
            }
        }
        override fun remove(key: String?): SharedPreferences.Editor = apply {
            if (key != null) {
                pending.remove(key)
                removals.add(key)
            }
        }
        override fun clear(): SharedPreferences.Editor = apply {
            clearAll = true
            pending.clear()
            removals.clear()
        }
        override fun commit(): Boolean {
            apply()
            return true
        }
        override fun apply() {
            if (clearAll) store.clear()
            removals.forEach { store.remove(it) }
            pending.forEach { (k, v) ->
                if (v == null) store.remove(k) else store[k] = v
            }
        }
    }
}

class MainAppStateTest {

    @Test
    fun `MainAppState manages tabs, nested sub-screen stack, and qrPrefillUrl persistence`() {
        val settings = SettingsManager(FakeSharedPreferences())
        var persistedTab = -1
        var persistedStack: List<SubScreen> = emptyList()
        var persistedOverride: String? = null
        var persistedQr: String? = null

        val state = MainAppState(
            settingsManager = settings,
            initialTab = 0,
            initialSubScreenStack = emptyList(),
            initialOverrideProfileId = null,
            initialQrPrefillUrl = "https://initial.example/sub",
            onPersistSubScreenState = { stack, overrideId ->
                persistedStack = stack
                persistedOverride = overrideId
            },
            onPersistTab = { tab -> persistedTab = tab },
            onPersistQrPrefillUrl = { url -> persistedQr = url },
            onThemeModeChanged = { _: ThemeMode -> },
            onAppFontChanged = { _: AppFont -> },
            reloadCoordinator = CoreReloadCoordinator(
                ioDispatcher = Dispatchers.Default,
                mainDispatcher = Dispatchers.Default
            )
        )

        assertEquals("https://initial.example/sub", state.qrPrefillUrl)
        state.qrPrefillUrl = "https://scanned.example/sub"
        assertEquals("https://scanned.example/sub", persistedQr)

        state.selectTab(2)
        assertEquals(2, state.currentTab)
        assertEquals(2, persistedTab)

        state.openSubScreen(SubScreen.PROFILES)
        assertEquals(listOf(SubScreen.PROFILES), state.subScreenStack.toList())
        assertEquals(SubScreen.PROFILES, state.currentSubScreen)
        assertNull(state.parentSubScreen)

        state.openProfileOverride("prof-42")
        assertEquals("prof-42", state.overrideTargetProfileId)
        assertEquals("prof-42", persistedOverride)
        assertEquals(listOf(SubScreen.PROFILES, SubScreen.PROFILE_OVERRIDE), persistedStack)
        assertEquals(SubScreen.PROFILES, state.parentSubScreen)

        state.navigateBackSubScreen()
        assertEquals(listOf(SubScreen.PROFILES), state.subScreenStack.toList())
        state.navigateBackSubScreen()
        assertNull(state.currentSubScreen)
    }

    @Test
    fun `CoreReloadCoordinator serializes reloads and suppresses rollback for superseded failure`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val coordinator = CoreReloadCoordinator(
                ioDispatcher = Dispatchers.Default,
                mainDispatcher = Dispatchers.Default
            )
            val firstStarted = CompletableDeferred<Unit>()
            val releaseFirst = CompletableDeferred<Unit>()
            val activeConcurrent = AtomicInteger(0)
            val maxConcurrent = AtomicInteger(0)
            val events = CopyOnWriteArrayList<String>()

            val firstJob = coordinator.enqueue(
                scope = scope,
                key = "allow_lan",
                reloadAction = {
                    val c = activeConcurrent.incrementAndGet()
                    maxConcurrent.accumulateAndGet(c, ::maxOf)
                    firstStarted.complete(Unit)
                    releaseFirst.await()
                    activeConcurrent.decrementAndGet()
                    false
                },
                onRollback = { events.add("rollback-1") },
                onFailureToast = { events.add("toast-1") }
            )

            firstStarted.await()

            val secondJob = coordinator.enqueue(
                scope = scope,
                key = "allow_lan",
                reloadAction = {
                    val c = activeConcurrent.incrementAndGet()
                    maxConcurrent.accumulateAndGet(c, ::maxOf)
                    events.add("exec-2")
                    activeConcurrent.decrementAndGet()
                    true
                },
                onRollback = { events.add("rollback-2") },
                onSuccess = { events.add("success-2") }
            )

            releaseFirst.complete(Unit)
            firstJob.join()
            secondJob.join()

            assertEquals("Mutex must serialize reloadAction executions", 1, maxConcurrent.get())
            assertFalse("Superseded first failure must not roll back newer state", events.contains("rollback-1"))
            assertFalse("Superseded first failure must not show failure toast", events.contains("toast-1"))
            assertEquals(listOf("exec-2", "success-2"), events.toList())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `CoreReloadCoordinator invokes rollback and failure toast when latest reload fails`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val coordinator = CoreReloadCoordinator(
                ioDispatcher = Dispatchers.Default,
                mainDispatcher = Dispatchers.Default
            )
            var rolledBack = false
            var toasted = false

            coordinator.enqueue(
                scope = scope,
                key = "mixed_port",
                reloadAction = { false },
                onRollback = { rolledBack = true },
                onFailureToast = { toasted = true }
            ).join()

            assertTrue(rolledBack)
            assertTrue(toasted)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `enqueueLanPasswordSave handles persist failure, reload failure rollback, and success`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val coordinator = CoreReloadCoordinator(
                ioDispatcher = Dispatchers.Default,
                mainDispatcher = Dispatchers.Default
            )

            // 1) Persist failure: reload is skipped, onPersistFailed fires immediately.
            var reloadCalled = false
            var persistFailedCalled = false
            var successCalled = false
            coordinator.enqueueLanPasswordSave(
                scope = scope,
                persistAction = { false },
                reloadAction = {
                    reloadCalled = true
                    true
                },
                rollbackPersistAction = {},
                onPersistFailed = { persistFailedCalled = true },
                onReloadFailed = {},
                onSuccess = { successCalled = true }
            ).join()
            assertFalse(reloadCalled)
            assertTrue(persistFailedCalled)
            assertFalse(successCalled)

            // 2) Reload failure: rollbackPersistAction + onReloadFailed fire, not onSuccess.
            var persistRolledBack = false
            var reloadFailedCalled = false
            coordinator.enqueueLanPasswordSave(
                scope = scope,
                persistAction = { true },
                reloadAction = { false },
                rollbackPersistAction = { persistRolledBack = true },
                onPersistFailed = {},
                onReloadFailed = { reloadFailedCalled = true },
                onSuccess = { successCalled = true }
            ).join()
            assertTrue(persistRolledBack)
            assertTrue(reloadFailedCalled)
            assertFalse(successCalled)

            // 3) Success: onSuccess fires.
            coordinator.enqueueLanPasswordSave(
                scope = scope,
                persistAction = { true },
                reloadAction = { true },
                rollbackPersistAction = {},
                onPersistFailed = {},
                onReloadFailed = {},
                onSuccess = { successCalled = true }
            ).join()
            assertTrue(successCalled)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `resolvePlatformLocaleTags maps app language codes cleanly`() {
        assertEquals("", resolvePlatformLocaleTags("SYSTEM"))
        assertEquals("zh", resolvePlatformLocaleTags("zh"))
        assertEquals("en", resolvePlatformLocaleTags("EN"))
        assertEquals("ru", resolvePlatformLocaleTags("ru"))
        assertEquals("", resolvePlatformLocaleTags("unknown"))
    }
}
