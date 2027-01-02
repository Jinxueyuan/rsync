package com.rsync.shared.app

import com.rsync.shared.SecureStore
import com.rsync.shared.crypto.Base64Url
import java.security.MessageDigest

/**
 * Manages account-scoped local persistence of unlocked vault keys and
 * unlocked-vault-id lists in [SecureStore], including one-time migration
 * of pre-scoping legacy keys.
 */
internal class VaultKeyStore(
    private val secure: SecureStore
) {
    /**
     * Deterministic SHA-256 scope key for `(origin, email)` so one account
     * never reads back another account's unlocked vault keys.
     */
    fun accountScopeFor(email: String, origin: String): String? {
        val normalized = email.trim().lowercase()
        if (normalized.isEmpty() || origin.isBlank()) return null
        val digest = MessageDigest.getInstance("SHA-256")
            .digest((origin + "\n" + normalized).encodeToByteArray())
        return digest.joinToString("") { "%02x".format(it) }
    }

    suspend fun loadUnlockedVaultIds(scope: String?): Set<String> {
        if (scope == null) return emptySet()
        val raw = secure.get("vault_ids:$scope") ?: return emptySet()
        return raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    }

    suspend fun saveUnlockedVaultIds(scope: String?, ids: Set<String>) {
        if (scope != null) secure.put("vault_ids:$scope", ids.joinToString(","))
    }

    /**
     * Moves pre-account-scoping keys (`vault_ids` / `vault_key_<id>`) under
     * [scope] when the same account restarts after an upgrade.
     */
    suspend fun migrateLegacyVaultKeys(scope: String) {
        if (secure.get("vault_ids:$scope") != null) return
        val legacyRaw = secure.get("vault_ids") ?: return
        val ids = legacyRaw.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        for (id in ids) {
            secure.get("vault_key_$id")?.let { secure.put("vault_key:$scope:$id", it) }
            secure.remove("vault_key_$id")
        }
        secure.put("vault_ids:$scope", ids.joinToString(","))
        secure.remove("vault_ids")
    }

    /** Deletes stored vault keys and unlocked list for [scope] (plus any legacy copies). */
    suspend fun clearStoredVaultKeys(scope: String?, knownVaultIds: Collection<String>) {
        for (id in knownVaultIds.toSet()) {
            if (scope != null) secure.remove("vault_key:$scope:$id")
            secure.remove("vault_key_$id")
        }
        if (scope != null) secure.remove("vault_ids:$scope")
        secure.remove("vault_ids")
    }

    /**
     * Persists [key] for [vaultId] under [scope] and returns the updated
     * unlocked vault id set. Throws `err_not_logged_in` if [scope] is null.
     */
    suspend fun storeVaultKey(scope: String?, vaultId: String, key: ByteArray): Set<String> {
        val activeScope = scope ?: throw AppErrorException("err_not_logged_in")
        secure.put("vault_key:$activeScope:$vaultId", Base64Url.encode(key))
        val updated = loadUnlockedVaultIds(activeScope) + vaultId
        saveUnlockedVaultIds(activeScope, updated)
        return updated
    }

    suspend fun loadVaultKey(scope: String?, vaultId: String): ByteArray? {
        if (scope == null) return null
        val stored = secure.get("vault_key:$scope:$vaultId") ?: return null
        return try {
            Base64Url.decode(stored)
        } catch (_: Exception) {
            null
        }
    }
}
