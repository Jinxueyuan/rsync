package com.rsync.shared.platform

import com.rsync.shared.network.ApiClient
import com.rsync.shared.network.ApiException
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.header
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import io.ktor.websocket.send
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random

private const val HEARTBEAT_REQUEST = "{\"type\":\"heartbeat\",\"requestId\":\"heartbeat\"}"
private const val PROTOCOL_VERSION = "1.0.0"

/**
 * WebSocket realtime channel implementing the sync.v1 handshake, 30s heartbeat with
 * 10s ack timeout, re-authentication before 840s, and deterministic reconnect policies.
 */
class WsClient(
    private val api: ApiClient,
    private val vaultId: String,
    private val lastCursor: suspend () -> Long,
    private val onCursorAdvanced: suspend (Long) -> Unit,
    private val onSessionRevoked: () -> Unit = {},
    private val onStatus: (String) -> Unit = {}
) {
    private var job: Job? = null
    @Volatile
    private var stopped = false

    fun start(scope: CoroutineScope) {
        if (job?.isActive == true) return
        stopped = false
        job = scope.launch(Dispatchers.IO) { runReconnectLoop() }
    }

    fun stop() {
        stopped = true
        job?.cancel()
        job = null
    }

    private suspend fun runReconnectLoop() {
        var attempt = 0
        while (!stopped) {
            var delayMs = 0L
            var shouldStop = false
            var forceRefresh = false
            var helloReceived = false
            try {
                val tokenResponse = api.createSyncToken(vaultId)
                val wsUrl = tokenResponse.wsUrl
                val token = tokenResponse.syncToken
                onStatus("connecting")
                api.http.webSocket(
                    urlString = wsUrl,
                    request = {
                        header("Sec-WebSocket-Protocol", "sync.v1, sync.auth.$token")
                    }
                ) {
                    val session = this
                    onStatus("connected")
                    val pendingAck = AtomicReference<CompletableDeferred<Unit>?>(null)
                    // hello must be the first business frame.
                    session.send(
                        Frame.Text(
                            "{\"type\":\"hello\",\"requestId\":\"r1\",\"clientVersion\":\"$PROTOCOL_VERSION\",\"lastKnownCursor\":${lastCursor()}}"
                        )
                    )
                    val heartbeatJob = launch {
                        try {
                            while (isActive) {
                                delay(30_000)
                                val ack = CompletableDeferred<Unit>()
                                pendingAck.set(ack)
                                session.send(HEARTBEAT_REQUEST)
                                try {
                                    withTimeout(10_000) { ack.await() }
                                } catch (_: Exception) {
                                    onStatus("heartbeat_timeout")
                                    session.close(CloseReason(CloseReason.Codes.NORMAL, "heartbeat timeout"))
                                    break
                                }
                            }
                        } catch (_: Exception) {
                        }
                    }
                    val reauthJob = launch {
                        try {
                            while (isActive) {
                                delay(840_000)
                                val fresh = api.createSyncToken(vaultId)
                                session.send(
                                    "{\"type\":\"reauthenticate\",\"requestId\":\"r2\",\"token\":\"${fresh.syncToken}\"}"
                                )
                            }
                        } catch (_: Exception) {
                        }
                    }
                    try {
                        for (frame in session.incoming) {
                            if (frame !is Frame.Text) continue
                            val text = frame.readText()
                            val obj = try {
                                kotlinx.serialization.json.Json.parseToJsonElement(text).jsonObject
                            } catch (_: Exception) {
                                continue
                            }
                            when (obj["type"]?.jsonPrimitive?.content) {
                                "heartbeat_ack" -> pendingAck.getAndSet(null)?.complete(Unit)
                                "hello_ack" -> {
                                    helloReceived = true
                                    attempt = 0
                                    onStatus("synced")
                                }
                                "cursor_advanced" -> {
                                    val cursor = obj["cursor"]?.jsonPrimitive?.longOrNull ?: continue
                                    launch { onCursorAdvanced(cursor) }
                                }
                                "reauthenticated" -> onStatus("synced")
                                "session_error" -> {
                                    val code = obj["code"]?.jsonPrimitive?.content ?: "unauthorized"
                                    if (code == "unauthorized") {
                                        forceRefresh = true
                                        session.close(CloseReason(CloseReason.Codes.NORMAL, "unauthorized"))
                                    } else {
                                        onStatus("error:$code")
                                    }
                                }
                            }
                        }
                    } finally {
                        heartbeatJob.cancel()
                        reauthJob.cancel()
                    }
                    val code = try {
                        session.closeReason.await()?.code?.toInt()
                    } catch (_: Exception) {
                        null
                    }
                    if (!stopped) {
                        when (code) {
                            1000, 1001 -> {
                                if (!forceRefresh) shouldStop = true
                            }
                            1012 -> delayMs = 0
                            4401, 4403 -> forceRefresh = true
                            else -> {
                                if (!helloReceived) attempt += 1
                            }
                        }
                    }
                }
            } catch (e: ApiException) {
                if (e.code == "insecure_ws_url") {
                    // Server handed out a non-wss / cross-origin WS URL; retrying
                    // will not fix it, so stop instead of looping forever.
                    onStatus("error:insecure_ws_url")
                    shouldStop = true
                } else if (e.code == "session_revoked" || e.status == 401 && e.code != "unauthorized") {
                    onSessionRevoked()
                    shouldStop = true
                } else if (e.code == "unauthorized") {
                    forceRefresh = true
                } else {
                    attempt += 1
                }
            } catch (_: Exception) {
                if (!helloReceived) attempt += 1
            }
            if (stopped || shouldStop) break
            if (forceRefresh) {
                try {
                    api.forceRefresh()
                    delayMs = 0
                } catch (e: ApiException) {
                    onSessionRevoked()
                    break
                } catch (_: Exception) {
                    attempt += 1
                }
            }
            if (delayMs == 0L && !forceRefresh) {
                // Reconnect with a new sync token immediately (e.g. close code 1012).
            } else if (delayMs > 0) {
                delay(delayMs)
            }
            if (attempt > 0) {
                val index = (attempt - 1).coerceIn(0, 5)
                val base = (1000L shl index).coerceAtMost(30_000L)
                val jitter = 0.8 + Random.nextDouble() * 0.4
                delay((base * jitter).toLong())
            }
        }
        onStatus("stopped")
    }
}
