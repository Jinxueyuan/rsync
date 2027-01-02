package com.rsync.shared

import com.rsync.shared.app.AppErrorException
import com.rsync.shared.app.VaultKeyStore
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

class VaultKeyStoreTest {

    private class InMemorySecureStore(
        val map: MutableMap<String, String> = mutableMapOf()
    ) : SecureStore {
        override suspend fun put(key: String, value: String) {
            map[key] = value
        }

        override suspend fun get(key: String): String? = map[key]

        override suspend fun remove(key: String) {
            map.remove(key)
        }
    }

    @Test
    fun accountScopeNormalizesEmailAndSeparatesOrigins() {
        val store = VaultKeyStore(InMemorySecureStore())
        assertNull(store.accountScopeFor("   ", "https://a.example"))
        assertNull(store.accountScopeFor("user@example.com", "  "))

        val s1 = store.accountScopeFor("  Alice@Example.COM ", "https://a.example")
        val s2 = store.accountScopeFor("alice@example.com", "https://a.example")
        val s3 = store.accountScopeFor("alice@example.com", "https://b.example")
        assertEquals(s1, s2)
        assertNotEquals(s1, s3)
        assertEquals(64, s1!!.length)
    }

    @Test
    fun storeAndLoadVaultKeyRoundTripAndCorruptFallback() = runBlocking {
        val raw = InMemorySecureStore()
        val store = VaultKeyStore(raw)
        val scope = store.accountScopeFor("alice@example.com", "https://a.example")!!
        val key = ByteArray(32) { (it + 7).toByte() }

        val err = assertFailsWith<AppErrorException> {
            store.storeVaultKey(null, "v1", key)
        }
        assertEquals("err_not_logged_in", err.key)

        val unlocked = store.storeVaultKey(scope, "v1", key)
        assertEquals(setOf("v1"), unlocked)
        assertEquals(setOf("v1"), store.loadUnlockedVaultIds(scope))
        assertContentEquals(key, store.loadVaultKey(scope, "v1"))
        assertNull(store.loadVaultKey(null, "v1"))

        // Corrupted base64url entry degrades cleanly to null instead of throwing.
        raw.put("vault_key:$scope:v-bad", "%%%not-base64%%%")
        assertNull(store.loadVaultKey(scope, "v-bad"))
    }

    @Test
    fun migrateLegacyVaultKeysMovesOnceAndCleansLegacyEntries() = runBlocking {
        val raw = InMemorySecureStore(
            mutableMapOf(
                "vault_ids" to "v1, v2 ,",
                "vault_key_v1" to "key-v1",
                "vault_key_v2" to "key-v2"
            )
        )
        val store = VaultKeyStore(raw)
        val scope = "scope-abc"

        store.migrateLegacyVaultKeys(scope)

        assertEquals(setOf("v1", "v2"), store.loadUnlockedVaultIds(scope))
        assertEquals("key-v1", raw.get("vault_key:$scope:v1"))
        assertEquals("key-v2", raw.get("vault_key:$scope:v2"))
        assertNull(raw.get("vault_ids"))
        assertNull(raw.get("vault_key_v1"))
        assertNull(raw.get("vault_key_v2"))

        // Second migration call when scoped key already exists must not overwrite.
        raw.put("vault_ids", "v3")
        raw.put("vault_key_v3", "key-v3")
        store.migrateLegacyVaultKeys(scope)
        assertEquals(setOf("v1", "v2"), store.loadUnlockedVaultIds(scope))
    }

    @Test
    fun clearStoredVaultKeysRemovesScopedAndLegacyKeys() = runBlocking {
        val raw = InMemorySecureStore(
            mutableMapOf(
                "vault_ids:s1" to "v1,v2",
                "vault_key:s1:v1" to "k1",
                "vault_key:s1:v2" to "k2",
                "vault_ids" to "v1",
                "vault_key_v1" to "legacy-k1",
                "unrelated_key" to "keep"
            )
        )
        val store = VaultKeyStore(raw)

        store.clearStoredVaultKeys("s1", listOf("v1", "v2"))

        assertNull(raw.get("vault_ids:s1"))
        assertNull(raw.get("vault_key:s1:v1"))
        assertNull(raw.get("vault_key:s1:v2"))
        assertNull(raw.get("vault_ids"))
        assertNull(raw.get("vault_key_v1"))
        assertEquals("keep", raw.get("unrelated_key"))
    }
}
