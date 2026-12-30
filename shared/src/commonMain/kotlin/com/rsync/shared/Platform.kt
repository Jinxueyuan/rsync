package com.rsync.shared

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNamingStrategy

expect fun normalizeNfc(value: String): String

expect fun platformName(): String

expect fun nowMillis(): Long

expect fun createHttpClient(): io.ktor.client.HttpClient

expect fun createSecureStore(): SecureStore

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
