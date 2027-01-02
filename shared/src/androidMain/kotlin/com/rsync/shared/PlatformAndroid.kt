package com.rsync.shared

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.rsync.shared.crypto.Base64Url
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.security.KeyStore
import java.text.Normalizer
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

actual fun normalizeNfc(value: String): String =
    Normalizer.normalize(value, Normalizer.Form.NFC)

actual fun normalizeNfd(value: String): String =
    Normalizer.normalize(value, Normalizer.Form.NFD)

actual fun platformName(): String = "android"

actual fun nowMillis(): Long = System.currentTimeMillis()

actual fun createHttpClient(): HttpClient = HttpClient(OkHttp) {
    followRedirects = false
    engine {
        config {
            followRedirects(false)
            followSslRedirects(false)
        }
    }
    install(ContentNegotiation) {
        json(apiJson)
    }
    install(WebSockets)
    install(HttpTimeout) {
        connectTimeoutMillis = HTTP_CONNECT_TIMEOUT_MS
        socketTimeoutMillis = HTTP_SOCKET_TIMEOUT_MS
        requestTimeoutMillis = HTTP_REQUEST_TIMEOUT_MS
    }
}

object AndroidPlatformContext {
    @Volatile
    var appContext: Context? = null
}

actual fun createSecureStore(): SecureStore = AndroidKeystoreSecureStore()

/**
 * Android Keystore AES-GCM protected SharedPreferences key/value store.
 *
 * Fail-closed contract:
 * - If the application context has not been initialized yet, every operation
 *   throws [SecureStoreException] instead of caching a null prefs handle or
 *   silently falling back to a plaintext in-memory map (which would lose
 *   credentials on restart and could later be mistaken for persisted state).
 *   The prefs handle is resolved per call, so a store created before
 *   initAndroidPlatform() works once the context arrives.
 * - Writes use commit() (synchronous, result checked): these are login
 *   tokens and vault keys, so a process death right after put() must not
 *   lose or half-apply them the way apply() could.
 * - A stored value that cannot be decrypted (malformed, key invalidated,
 *   corrupted) throws [SecureStoreException], distinguishable from an
 *   absent key (null); it is never silently treated as logged-out.
 */
class AndroidKeystoreSecureStore : SecureStore {
    private val mutex = Mutex()

    private fun prefs(): SharedPreferences {
        val context = AndroidPlatformContext.appContext
            ?: throw SecureStoreException(
                "Android application context is not initialized yet; " +
                    "secure store is unavailable"
            )
        return context.getSharedPreferences("rsync_secure", Context.MODE_PRIVATE)
    }

    private fun getOrCreateKey(): SecretKey {
        try {
            val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            val existing = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
            if (existing != null) return existing
            val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            val spec = KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setUserAuthenticationRequired(false)
                .build()
            generator.init(spec)
            return generator.generateKey()
        } catch (e: Exception) {
            throw SecureStoreException("Android Keystore key is unavailable", e)
        }
    }

    private fun aadForKey(key: String): ByteArray =
        (AAD_PREFIX + key).encodeToByteArray()

    private fun encrypt(key: String, plain: ByteArray): String {
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            cipher.updateAAD(aadForKey(key))
            val iv = cipher.iv
            val encrypted = cipher.doFinal(plain)
            return ENTRY_VERSION_V2 + "." + Base64Url.encode(iv) + "." + Base64Url.encode(encrypted)
        } catch (e: SecureStoreException) {
            throw e
        } catch (e: Exception) {
            throw SecureStoreException("Failed to encrypt secure store value", e)
        }
    }

    /**
     * Decrypts a stored entry and returns `(plaintextBytes, needsV2Migration)`.
     * - `v2.<iv>.<ct>` entries MUST pass GCM AAD verification bound to [key]
     *   (prevents cross-key ciphertext substitution; never falls back).
     * - Legacy `<iv>.<ct>` entries decrypt without AAD and are flagged for
     *   in-place re-encryption to `v2.` on read.
     */
    private fun decrypt(key: String, encoded: String): Pair<ByteArray, Boolean> {
        try {
            val parts = encoded.split('.')
            val isV2 = parts.size == 3 && parts[0] == ENTRY_VERSION_V2
            val isLegacy = parts.size == 2
            require(isV2 || isLegacy) { "malformed secure store entry" }
            val iv = Base64Url.decode(if (isV2) parts[1] else parts[0])
            val ct = Base64Url.decode(if (isV2) parts[2] else parts[1])
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
            if (isV2) {
                cipher.updateAAD(aadForKey(key))
            }
            return cipher.doFinal(ct) to isLegacy
        } catch (e: SecureStoreException) {
            throw e
        } catch (e: Exception) {
            // Distinguishable from "absent": callers must not treat this as
            // logged-out / no stored key and overwrite what might recover.
            throw SecureStoreException(
                "Stored secure value for '$key' cannot be decrypted " +
                    "(corrupted or Keystore key invalidated)",
                e
            )
        }
    }

    override suspend fun put(key: String, value: String) = mutex.withLock {
        val plain = value.encodeToByteArray()
        val encrypted = try {
            encrypt(key, plain)
        } finally {
            plain.fill(0)
        }
        val committed = prefs().edit()
            .putString(key, encrypted)
            .commit()
        if (!committed) {
            throw SecureStoreException("Failed to persist secure store value for '$key'")
        }
    }

    override suspend fun get(key: String): String? = mutex.withLock {
        val stored = prefs().getString(key, null) ?: return null
        val (plain, needsMigration) = decrypt(key, stored)
        try {
            if (needsMigration) {
                // Best-effort upgrade of legacy unauthenticated-key entry to v2 AAD.
                runCatching {
                    val upgraded = encrypt(key, plain)
                    prefs().edit().putString(key, upgraded).commit()
                }
            }
            plain.decodeToString()
        } finally {
            plain.fill(0)
        }
    }

    override suspend fun remove(key: String) {
        mutex.withLock {
            val committed = prefs().edit().remove(key).commit()
            if (!committed) {
                throw SecureStoreException("Failed to remove secure store value for '$key'")
            }
        }
    }

    companion object {
        private const val KEY_ALIAS = "rsync_vault_master_key"
        private const val ENTRY_VERSION_V2 = "v2"
        private const val AAD_PREFIX = "rsync.secure.v1:"
    }
}

