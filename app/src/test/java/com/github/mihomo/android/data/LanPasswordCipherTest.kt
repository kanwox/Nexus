package com.github.mihomo.android.data

import android.content.SharedPreferences
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

class LanPasswordCipherTest {

    @Before
    @After
    fun clearCache() {
        LanPasswordCipher.invalidateCachedKeystoreKey()
    }

    @Test
    fun `encrypt failure invalidates cached keystore key so next call reloads key`() {
        val prefs = DummyPrefs()
        val loads = AtomicInteger(0)
        val brokenKey = object : SecretKey {
            override fun getAlgorithm(): String = "INVALID_ALGO"
            override fun getFormat(): String = "RAW"
            override fun getEncoded(): ByteArray = byteArrayOf(1)
        }
        val validKey = SecretKeySpec(ByteArray(32) { (it + 7).toByte() }, "AES")

        val cipher = LanPasswordCipher.keystoreForTest(
            prefs = prefs,
            keyLoader = { if (loads.getAndIncrement() == 0) brokenKey else validKey },
            generateIvManually = true
        )

        assertThrows(Exception::class.java) {
            cipher.encrypt("my-password")
        }
        assertFalse("cached keystore key must be cleared after encrypt failure", LanPasswordCipher.hasCachedKeystoreKeyForTest())

        val encrypted = cipher.encrypt("my-password")
        assertTrue(encrypted.startsWith("ks1:"))
        assertEquals("my-password", cipher.decrypt(encrypted))
        assertEquals(2, loads.get())
    }

    @Test
    fun `decrypt cipher failure invalidates cached keystore key`() {
        val prefs = DummyPrefs()
        val keyA = SecretKeySpec(ByteArray(32) { 1 }, "AES")
        val keyB = SecretKeySpec(ByteArray(32) { 2 }, "AES")
        val loads = AtomicInteger(0)

        val encryptor = LanPasswordCipher.keystoreForTest(
            prefs = prefs,
            keyLoader = { keyB },
            generateIvManually = true
        )
        val ciphertextFromKeyB = encryptor.encrypt("lan-secret")
        LanPasswordCipher.invalidateCachedKeystoreKey()

        val decryptor = LanPasswordCipher.keystoreForTest(
            prefs = prefs,
            keyLoader = { if (loads.getAndIncrement() == 0) keyA else keyB },
            generateIvManually = true
        )

        // First decrypt uses stale keyA -> AEADBadTagException -> returns null AND invalidates cache!
        assertNull(decryptor.decrypt(ciphertextFromKeyB))
        assertFalse("cached keystore key must be cleared after decrypt failure", LanPasswordCipher.hasCachedKeystoreKeyForTest())

        // Second decrypt reloads fresh keyB and succeeds!
        assertEquals("lan-secret", decryptor.decrypt(ciphertextFromKeyB))
        assertEquals(2, loads.get())
    }

    private class DummyPrefs : SharedPreferences {
        private val map = LinkedHashMap<String, Any?>()
        override fun getAll(): MutableMap<String, *> = LinkedHashMap(map)
        override fun getString(key: String?, defValue: String?): String? = map[key] as? String ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String?, defValue: Int): Int = defValue
        override fun getLong(key: String?, defValue: Long): Long = defValue
        override fun getFloat(key: String?, defValue: Float): Float = defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = defValue
        override fun contains(key: String?): Boolean = map.containsKey(key)
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            override fun putString(key: String, value: String?) = apply { map[key] = value }
            override fun putStringSet(key: String, values: MutableSet<String>?) = this
            override fun putInt(key: String, value: Int) = this
            override fun putLong(key: String, value: Long) = this
            override fun putFloat(key: String, value: Float) = this
            override fun putBoolean(key: String, value: Boolean) = this
            override fun remove(key: String) = apply { map.remove(key) }
            override fun clear() = apply { map.clear() }
            override fun commit(): Boolean = true
            override fun apply() = Unit
        }
        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?
        ) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?
        ) = Unit
    }
}
