package com.rsync.shared.platform

import com.rsync.shared.network.ApiClient
import com.rsync.shared.network.ApiException
import com.rsync.shared.nowMillis
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.header
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import io.ktor.websocket.send
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random

private const val PROTOCOL_VERSION = "1.0.0"

/**
 * Pure reconnect / re-auth policy, split out so it can be unit-tested
 * without a socket.
 *
 * Policy (P1):
 *  - The only terminal conditions are an explicit user stop, a revoked
 *    session, and a server handing out an insecure WS URL. In particular
 *    server-initiated closes with code 1000/1001 (normal / going away,
 *    e.g. a server restart or deploy) reconnect like any other drop;
 *    they used to stop the client permanently.
 *  - Every reconnect waits at least [MIN_RECONNECT_DELAY_MS] and counts
 *    towards exponential backoff, including a drop right after a
 *    successful hello. The attempt counter is only reset to the minimum
 *    after a connection that stayed healthy for a while, never to zero,
 *    so a flapping server cannot cause a hot reconnect loop.
 *  - Re-authentication is scheduled from the server-provided
 *    `expiresIn` / `socketAuthSeconds` instead of a hardcoded 840s.
 */
internal object WsReconnectPolicy {
    const val MIN_RECONNECT_DELAY_MS = 1_000L
    const val MAX_RECONNECT_DELAY_MS = 30_000L

    /** A connection healthy at least this long earns a backoff reset (to the minimum). */
    const val HEALTHY_CONNECTION_MS = 120_000L

    /** Fallback when the server reports no usable expiry (matches the old hardcoded value). */
    const val DEFAULT_REAUTH_DELAY_MS = 840_000L

    /**
     * Delay before reconnect attempt [attempt] (1-based). Exponential
     * 1s, 2s, 4s, ... capped at 30s, with ±20% jitter. [jitterFraction]
     * is in [0, 1) and injectable for tests.
     */
    fun backoffDelayMs(attempt: Int, jitterFraction: Double = Random.nextDouble()): Long {
        val index = (attempt - 1).coerceIn(0, 5)
        val base = (MIN_RECONNECT_DELAY_MS shl index).coerceAtMost(MAX_RECONNECT_DELAY_MS)
        val jitter = 0.8 + jitterFraction.coerceIn(0.0, 1.0) * 0.4
        return (base * jitter).toLong().coerceAtLeast(MIN_RECONNECT_DELAY_MS / 2)
    }

    /**
     * Next attempt counter after a connection ends. [healthyMs] is how
     * long the connection lived after hello_ack (0 if hello never
     * completed). A long healthy connection resets to 1 (minimum delay,
     * not zero); anything else increments.
     */
    fun nextAttempt(previousAttempt: Int, healthyMs: Long): Int =
        if (healthyMs >= HEALTHY_CONNECTION_MS) 1 else previousAttempt + 1

    /**
     * How long to wait before re-authenticating, given the sync token's
     * `expiresIn` and the socket auth window `socketAuthSeconds`
     * (both seconds, as returned by POST /sync-token). Re-auth happens
     * ahead of whichever expires first, with a margin of 10% (at least
     * 5s, at most 60s) so clock skew / a slow token request cannot race
     * the expiry. Non-positive values are ignored; if neither is usable
     * the historical 840s default applies.
     */
    fun reauthDelayMs(expiresInSeconds: Long, socketAuthSeconds: Long): Long {
        val windowSeconds = listOf(expiresInSeconds, socketAuthSeconds)
            .filter { it > 0 }
            .minOrNull() ?: return DEFAULT_REAUTH_DELAY_MS
        val marginSeconds = (windowSeconds / 10).coerceIn(5L, 60L)
        val delaySeconds = (windowSeconds - marginSeconds).coerceAtLeast(1L)
        return delaySeconds * 1_000L
    }

    /** Close codes that mean "refresh credentials, then reconnect" rather than plain backoff. */
    fun isAuthCloseCode(code: Int?): Boolean = code == 4401 || code == 4403
}

/**
 * WebSocket realtime channel implementing the sync.v1 handshake, 30s
 * heartbeat with 10s ack timeout, re-authentication ahead of the
 * server-provided token/socket-auth expiry, and the reconnect policy in
 * [WsReconnectPolicy]. `cursor_advanced` notifications are conflated:
 * a burst collapses into at most one in-flight [onCursorAdvanced] call
 * plus one follow-up, instead of queueing a pull per message.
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
            var shouldStop = false
            var forceRefresh = false
            var sessionRevoked = false
            var healthySinceMs = 0L
            try {
                val tokenResponse = api.createSyncToken(vaultId)
                onStatus("connecting")
                api.http.webSocket(
                    urlString = tokenResponse.wsUrl,
                    request = {
                        header("Sec-WebSocket-Protocol", "sync.v1, sync.auth.${tokenResponse.syncToken}")
                    }
                ) {
                    val session = this
                    onStatus("connected")

                    // Conflated cursor notifications: trySend never queues
                    // more than the latest cursor behind the running pull.
                    val cursorChannel = Channel<Long>(Channel.CONFLATED)
                    val cursorJob = launch {
                        for (cursor in cursorChannel) {
                            try {
                                onCursorAdvanced(cursor)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                // The engine reports pull failures itself;
                                // a failed pull must not kill the socket.
                            }
                        }
                    }

                    val pendingAck = AtomicReference<CompletableDeferred<Unit>?>(null)
                    // hello must be the first business frame.
                    session.send(
                        Frame.Text(
                            buildJsonObject {
                                put("type", "hello")
                                put("requestId", "r1")
                                put("clientVersion", PROTOCOL_VERSION)
                                put("lastKnownCursor", lastCursor())
                            }.toString()
                        )
                    )
                    val heartbeatJob = launch {
                        try {
                            while (isActive) {
                                delay(30_000)
                                val ack = CompletableDeferred<Unit>()
                                pendingAck.set(ack)
                                session.send(
                                    buildJsonObject {
                                        put("type", "heartbeat")
                                        put("requestId", "heartbeat")
                                    }.toString()
                                )
                                try {
                                    withTimeout(10_000) { ack.await() }
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (_: Exception) {
                                    // Dead peer: close from this side so the
                                    // incoming loop ends and the reconnect
                                    // policy (with backoff) takes over.
                                    // 1011, not 1000: this is not a clean
                                    // shutdown and must never look like one.
                                    onStatus("heartbeat_timeout")
                                    session.close(
                                        CloseReason(CloseReason.Codes.INTERNAL_ERROR, "heartbeat timeout")
                                    )
                                    break
                                }
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            // Send failed: the socket is unusable. Close it
                            // so the read loop cannot hang forever on a
                            // half-open connection.
                            try {
                                session.close(
                                    CloseReason(CloseReason.Codes.INTERNAL_ERROR, "heartbeat send failed")
                                )
                            } catch (_: Exception) {
                            }
                        }
                    }
                    val reauthJob = launch {
                        var current = tokenResponse
                        try {
                            while (isActive) {
                                delay(
                                    WsReconnectPolicy.reauthDelayMs(
                                        current.expiresIn, current.socketAuthSeconds
                                    )
                                )
                                val fresh = api.createSyncToken(vaultId)
                                // JSON-serialized, never string-interpolated:
                                // a token containing quotes/backslashes must
                                // not be able to break the frame.
                                session.send(
                                    buildJsonObject {
                                        put("type", "reauthenticate")
                                        put("requestId", "r2")
                                        put("token", fresh.syncToken)
                                    }.toString()
                                )
                                current = fresh
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: ApiException) {
                            if (e.code == "session_revoked" ||
                                (e.status == 401 && e.code != "unauthorized")
                            ) {
                                sessionRevoked = true
                            } else if (e.code == "unauthorized") {
                                forceRefresh = true
                            }
                            // Re-auth failed: socket auth will expire, so
                            // drop the connection and let the reconnect
                            // loop re-establish it with fresh credentials
                            // instead of silently dying on this socket.
                            try {
                                session.close(
                                    CloseReason(CloseReason.Codes.INTERNAL_ERROR, "reauth failed")
                                )
                            } catch (_: Exception) {
                            }
                        } catch (_: Exception) {
                            try {
                                session.close(
                                    CloseReason(CloseReason.Codes.INTERNAL_ERROR, "reauth failed")
                                )
                            } catch (_: Exception) {
                            }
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
                                    healthySinceMs = nowMillis()
                                    onStatus("synced")
                                }
                                "cursor_advanced" -> {
                                    val cursor = obj["cursor"]?.jsonPrimitive?.longOrNull ?: continue
                                    cursorChannel.trySend(cursor)
                                }
                                "reauthenticated" -> onStatus("synced")
                                "session_error" -> {
                                    when (val code = obj["code"]?.jsonPrimitive?.content ?: "unauthorized") {
                                        "session_revoked" -> {
                                            sessionRevoked = true
                                            session.close(
                                                CloseReason(CloseReason.Codes.NORMAL, "session_revoked")
                                            )
                                        }
                                        "unauthorized" -> {
                                            forceRefresh = true
                                            session.close(
                                                CloseReason(CloseReason.Codes.NORMAL, "unauthorized")
                                            )
                                        }
                                        else -> onStatus("error:$code")
                                    }
                                }
                            }
                        }
                    } finally {
                        heartbeatJob.cancel()
                        reauthJob.cancel()
                        cursorJob.cancel()
                        cursorChannel.close()
                    }
                    val closeReason = try {
                        session.closeReason.await()
                    } catch (_: Exception) {
                        null
                    }
                    if (!stopped && !sessionRevoked) {
                        if (closeReason?.message?.contains("session_revoked") == true) {
                            sessionRevoked = true
                        } else if (WsReconnectPolicy.isAuthCloseCode(closeReason?.code?.toInt())) {
                            forceRefresh = true
                        }
                        // 1000/1001 and every other code fall through to the
                        // same backoff reconnect below; only session_revoked
                        // (handled above) and an explicit stop() are terminal.
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: ApiException) {
                when {
                    e.code == "insecure_ws_url" -> {
                        // Server handed out a non-wss / cross-origin WS URL;
                        // retrying will not fix it, so stop instead of
                        // looping forever.
                        onStatus("error:insecure_ws_url")
                        shouldStop = true
                    }
                    e.code == "session_revoked" || (e.status == 401 && e.code != "unauthorized") ->
                        sessionRevoked = true
                    e.code == "unauthorized" -> forceRefresh = true
                    else -> Unit // counted as a failed attempt below
                }
            } catch (_: Exception) {
                // Network / handshake failure: counted below.
            }
            if (stopped) break
            if (sessionRevoked) {
                onSessionRevoked()
                break
            }
            if (shouldStop) break

            // Every cycle that did not end in a terminal condition counts
            // towards backoff, including hello-then-drop and auth-refresh
            // cycles, so no path can spin without a minimum interval.
            val healthyMs = if (healthySinceMs > 0) nowMillis() - healthySinceMs else 0L
            attempt = WsReconnectPolicy.nextAttempt(attempt, healthyMs)

            if (forceRefresh) {
                try {
                    api.forceRefresh()
                } catch (e: ApiException) {
                    if (e.code == "session_revoked" || e.status == 401) {
                        onSessionRevoked()
                        break
                    }
                    // Transient refresh failure: fall through to backoff
                    // and retry the whole cycle.
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Fall through to backoff.
                }
            }
            delay(WsReconnectPolicy.backoffDelayMs(attempt))
        }
        onStatus("stopped")
    }
}
