package com.rsync.shared

import com.rsync.shared.network.ApiException
import com.sun.jna.platform.win32.Crypt32Util
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.text.Normalizer

actual fun normalizeNfc(value: String): String =
    Normalizer.normalize(value, Normalizer.Form.NFC)

actual fun platformName(): String = "windows"

actual fun nowMillis(): Long = System.currentTimeMillis()

actual fun createHttpClient(): HttpClient = HttpClient(CIO) {
    install(ContentNegotiation) {
        json(apiJson)
    }
    install(WebSockets)
}

actual fun createSecureStore(): SecureStore = DesktopDpapiSecureStore()

/**
 * Windows DPAPI backed key/value store persisted under ~/.rsync/secure.dat.
 * On non-Windows platforms the file is still persisted (without DPAPI wrapping).
 */
class DesktopDpapiSecureStore : SecureStore {
    private val mutex = Mutex()
    private val file: File = File(
        System.getProperty("user.home") ?: ".",
        ".rsync/secure.dat"
    )

    private fun load(): MutableMap<String, String> {
        val map = mutableMapOf<String, String>()
        if (!file.exists()) return map
        try {
            val raw = file.readBytes()
            val plain = try {
                Crypt32Util.cryptUnprotectData(raw)
            } catch (_: Throwable) {
                raw
            }
            plain.decodeToString().lineSequence().forEach { line ->
                val idx = line.indexOf('=')
                if (idx > 0) {
                    map[Base64UrlCodec.decode(line.substring(0, idx))] =
                        Base64UrlCodec.decode(line.substring(idx + 1))
                }
            }
        } catch (_: Throwable) {
            // Corrupted store behaves like an empty store.
        }
        return map
    }

    private fun save(map: Map<String, String>) {
        file.parentFile?.mkdirs()
        val text = map.entries.joinToString("\n") {
            Base64UrlCodec.encode(it.key) + "=" + Base64UrlCodec.encode(it.value)
        }
        val plain = text.encodeToByteArray()
        val bytes = try {
            Crypt32Util.cryptProtectData(plain)
        } catch (_: Throwable) {
            plain
        }
        file.writeBytes(bytes)
    }

    override suspend fun put(key: String, value: String) = mutex.withLock {
        val map = load()
        map[key] = value
        save(map)
    }

    override suspend fun get(key: String): String? = mutex.withLock {
        load()[key]
    }

    override suspend fun remove(key: String) = mutex.withLock {
        val map = load()
        map.remove(key)
        save(map)
    }
}

internal object Base64UrlCodec {
    fun encode(value: String): String = com.rsync.shared.crypto.Base64Url.encode(value.encodeToByteArray())
    fun decode(value: String): String = com.rsync.shared.crypto.Base64Url.decode(value).decodeToString()
}

