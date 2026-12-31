package com.rsync.shared

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNamingStrategy

expect fun normalizeNfc(value: String): String

expect fun normalizeNfd(value: String): String

expect fun platformName(): String

expect fun nowMillis(): Long

expect fun createHttpClient(): io.ktor.client.HttpClient

/**
 * HTTP timeouts installed by both platform [createHttpClient] actuals.
 * Without them a hung connection stalls sync forever (engine defaults
 * are effectively unbounded for request/socket on some platforms).
 *
 * - connect: 15 s to establish TCP/TLS.
 * - socket: 90 s of inactivity between packets. Must stay well above
 *   the WebSocket heartbeat period (30 s) because the same client
 *   carries the long-lived WS connection; Ktor does not apply the
 *   request timeout to WebSocket upgrades, but socket inactivity
 *   timeouts are engine-level.
 * - request: 180 s end-to-end, sized for a 2 MiB blob upload on a
 *   slow (~100 kbit/s) uplink.
 */
const val HTTP_CONNECT_TIMEOUT_MS = 15_000L
const val HTTP_SOCKET_TIMEOUT_MS = 90_000L
const val HTTP_REQUEST_TIMEOUT_MS = 180_000L

expect fun createSecureStore(): SecureStore

/**
 * Secure-store failure that is distinguishable from "key absent" (which
 * returns null): context not initialized, write not committed, or a stored
 * value that cannot be decrypted. Messages never contain secret values.
 */
class SecureStoreException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** Small key-value store backed by platform secure storage (DPAPI / Android Keystore). */
interface SecureStore {
    suspend fun put(key: String, value: String)
    suspend fun get(key: String): String?
    suspend fun remove(key: String)
}

/** Shared JSON configuration for REST API payloads (snake_case wire format). */
@OptIn(ExperimentalSerializationApi::class)
val apiJson: Json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = false
    namingStrategy = JsonNamingStrategy.SnakeCase
}

/** WebSocket control frames use camelCase as specified by the protocol. */
val wsJson: Json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}
