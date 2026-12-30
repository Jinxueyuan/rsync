package com.rsync.shared

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.rsync.shared.crypto.Base64Url
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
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

actual fun platformName(): String = "android"

actual fun nowMillis(): Long = System.currentTimeMillis()

actual fun createHttpClient(): HttpClient = HttpClient(OkHttp) {
    install(ContentNegotiation) {
        json(apiJson)
    }
    install(WebSockets)
}

object AndroidPlatformContext {
    @Volatile
    var appContext: Context? = null
}

actual fun createSecureStore(): SecureStore = AndroidKeystoreSecureStore()

/**
 * Android Keystore AES-GCM protected SharedPreferences key/value store.
 */
class AndroidKeystoreSecureStore : SecureStore {
    private val mutex = Mutex()
    private val prefs: SharedPreferences? by lazy {
        AndroidPlatformContext.appContext?.getSharedPreferences("rsync_secure", Context.MODE_PRIVATE)
    }
    private val memoryFallback = mutableMapOf<String, String>()

    private fun getOrCreateKey(): SecretKey {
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
    }

    private fun encrypt(plain: ByteArray): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        val encrypted = cipher.doFinal(plain)
        return Base64Url.encode(iv) + "." + Base64Url.encode(encrypted)
    }

    private fun decrypt(encoded: String): ByteArray? {
        return try {
            val parts = encoded.split('.')
            if (parts.size != 2) return null
            val iv = Base64Url.decode(parts[0])
            val ct = Base64Url.decode(parts[1])
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
            cipher.doFinal(ct)
        } catch (_: Throwable) {
            null
        }
    }

    override suspend fun put(key: String, value: String) = mutex.withLock {
        val p = prefs
        if (p == null) {
            memoryFallback[key] = value
        } else {
            p.edit().putString(key, encrypt(value.encodeToByteArray())).apply()
        }
    }

    override suspend fun get(key: String): String? = mutex.withLock {
        val p = prefs ?: return memoryFallback[key]
        val stored = p.getString(key, null) ?: return null
        decrypt(stored)?.decodeToString()
    }

    override suspend fun remove(key: String) {
        mutex.withLock {
            val p = prefs
            if (p == null) {
                memoryFallback.remove(key)
            } else {
                p.edit().remove(key).apply()
            }
        }
    }

    companion object {
        private const val KEY_ALIAS = "rsync_vault_master_key"
    }
}

