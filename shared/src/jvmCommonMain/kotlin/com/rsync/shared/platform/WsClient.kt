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
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random

private const val PROTOCOL_VERSION = "1.0.0"

/**
 * Pure reconnect / re-auth policy, split out so it can be unit-tested
 * without a socket.
 *
 * Policy (P1):
 *  - The only terminal conditions are an explicit user stop, a revoked
 *    session, a deleted vault (`410 vault_deleted` from sync-token),
 *    and a server handing out an insecure WS URL. In particular
 *    server-initiated closes with code 1000/1001 (normal / going away,
 *    e.g. a server restart or deploy) reconnect like any other drop;
 *    they used to stop the client permanently.
 *  - Every reconnect waits at least [MIN_RECONNECT_DELAY_MS] and counts
 *    towards exponential backoff, including a drop right after a
 *    successful hello. The attempt counter is only reset to the minimum
 *    after a connection that stayed healthy for a while, never to zero,
 *    so a flapping server cannot cause a hot reconnect loop.
 *  - Re-authentication is scheduled from the server-provided
 *    `reauthenticateAfterMs` (hello_ack / reauthenticated frames),
 *    falling back to `socketAuthSeconds` from POST /sync-token. The
 *    sync token's `expiresIn` (default 120s) is only the handshake
 *    validity of that one-time token and must NOT shorten the reauth
 *    interval: taking min(expiresIn, socketAuthSeconds) reauthed every
 *    ~108s instead of the protocol's 840s.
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
     * How long to wait before re-authenticating.
     *
     * The authoritative value is the server's `reauthenticateAfterMs`
     * from hello_ack / reauthenticated: the server already subtracted
     * its 60s safety margin (`(socket_auth_seconds - 60) * 1000`,
     * 840_000ms by default), so it is used as-is. When the frame omits
     * it (older server), fall back to `socketAuthSeconds` from
     * POST /sync-token with the same 60s margin. A socket window of
     * 60s or less (the server clamps to 60..86400, where the formula
     * degenerates to 0) reauths halfway through the window instead of
     * immediately. With neither value usable, the historical 840s
     * default applies.
     *
     * The sync token's `expiresIn` is deliberately not an input: it is
     * the handshake validity of a one-time token (default 120s), and a
     * fresh token is fetched at reauth time, so it says nothing about
     * when the socket auth expires.
     */
    fun reauthDelayMs(reauthenticateAfterMs: Long?, socketAuthSeconds: Long): Long {
        if (reauthenticateAfterMs != null && reauthenticateAfterMs > 0) {
            // Floor at 1s so a degenerate server value cannot spin the
            // reauth loop fetching tokens back to back.
            return reauthenticateAfterMs.coerceAtLeast(1_000L)
        }
        // Server clamps socket_auth_seconds to 60..86400; clamp again
        // here so an absurd value cannot overflow or disable reauth.
        val windowSeconds = socketAuthSeconds.coerceIn(0L, 86_400L)
        return when {
            windowSeconds > 60L -> (windowSeconds - 60L) * 1_000L
            windowSeconds > 0L -> windowSeconds * 500L
            else -> DEFAULT_REAUTH_DELAY_MS
        }
    }

    /**
     * Whether a hello_ack cursor should trigger a pull. Any difference
     * from the locally stored cursor matters: ahead means changes were
     * missed while disconnected; behind means the local cursor is past
     * the server's latest (fork / vault rebuilt), which the pull then
     * detects and turns into a full resync.
     */
    fun helloAckNeedsPull(helloCursor: Long?, lastKnownCursor: Long): Boolean =
        helloCursor != null && helloCursor != lastKnownCursor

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
    /** Terminal 410 vault_deleted: no reconnect; engine/controller tear down. */
    private val onVaultDeleted: () -> Unit = {},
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
            var vaultDeleted = false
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
                    // Reauth schedule, (re)armed by hello_ack /
                    // reauthenticated frames carrying the server's
                    // reauthenticateAfterMs. Seeded with the
                    // socketAuthSeconds fallback so reauth still happens
                    // if hello_ack omits the field; a frame arriving
                    // before the job starts simply replaces the seed
                    // (conflated), and one arriving while waiting
                    // restarts the timer from that frame.
                    val socketAuthSeconds = AtomicLong(tokenResponse.socketAuthSeconds)
                    val reauthSchedule = Channel<Long>(Channel.CONFLATED)
                    reauthSchedule.trySend(
                        WsReconnectPolicy.reauthDelayMs(null, tokenResponse.socketAuthSeconds)
                    )
                    val reauthJob = launch {
                        try {
                            var delayMs = reauthSchedule.receive()
                            while (isActive) {
                                val superseding =
                                    withTimeoutOrNull(delayMs) { reauthSchedule.receive() }
                                if (superseding != null) {
                                    delayMs = superseding
                                    continue
                                }
                                // Sync tokens are one-time (jti consumed
                                // at handshake): always fetch a fresh one
                                // for reauthenticate, never reuse the
                                // handshake token.
                                val fresh = api.createSyncToken(vaultId)
                                socketAuthSeconds.set(fresh.socketAuthSeconds)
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
                                // Fallback until the reauthenticated
                                // frame re-arms the schedule with the
                                // server's reauthenticateAfterMs.
                                delayMs = WsReconnectPolicy.reauthDelayMs(
                                    null, fresh.socketAuthSeconds
                                )
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: ApiException) {
                            if (e.isVaultDeleted) {
                                vaultDeleted = true
                            } else if (e.code == "session_revoked" ||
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
                                    reauthSchedule.trySend(
                                        WsReconnectPolicy.reauthDelayMs(
                                            obj["reauthenticateAfterMs"]
                                                ?.jsonPrimitive?.longOrNull,
                                            socketAuthSeconds.get()
                                        )
                                    )
                                    // Changes may have landed while we
                                    // were disconnected (or the local
                                    // cursor is ahead of a rebuilt
                                    // vault): pull instead of waiting
                                    // for the next cursor_advanced /
                                    // periodic fallback.
                                    val cursor =
                                        obj["cursor"]?.jsonPrimitive?.longOrNull
                                    if (WsReconnectPolicy.helloAckNeedsPull(
                                            cursor, lastCursor()
                                        )
                                    ) {
                                        cursorChannel.trySend(cursor!!)
                                    }
                                }
                                "cursor_advanced" -> {
                                    val cursor = obj["cursor"]?.jsonPrimitive?.longOrNull ?: continue
                                    cursorChannel.trySend(cursor)
                                }
                                "reauthenticated" -> {
                                    onStatus("synced")
                                    reauthSchedule.trySend(
                                        WsReconnectPolicy.reauthDelayMs(
                                            obj["reauthenticateAfterMs"]
                                                ?.jsonPrimitive?.longOrNull,
                                            socketAuthSeconds.get()
                                        )
                                    )
                                }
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
                        reauthSchedule.close()
                    }
                    val closeReason = try {
                        session.closeReason.await()
                    } catch (_: Exception) {
                        null
                    }
                    if (!stopped && !sessionRevoked && !vaultDeleted) {
                        if (closeReason?.message?.contains("session_revoked") == true) {
                            sessionRevoked = true
                        } else if (WsReconnectPolicy.isAuthCloseCode(closeReason?.code?.toInt())) {
                            forceRefresh = true
                        }
                        // 1000/1001 and every other code fall through to the
                        // same backoff reconnect below; session_revoked /
                        // vault_deleted (handled above) and an explicit
                        // stop() are terminal. A vault delete closes with
                        // 1000, so the reconnect's sync-token call is what
                        // surfaces vault_deleted and ends the loop.
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: ApiException) {
                when {
                    e.isVaultDeleted -> {
                        // Vault deleted server-side (the delete also
                        // closes live sockets with 1000, so the next
                        // sync-token call lands here): terminal, never
                        // reconnect to a tombstoned vault.
                        vaultDeleted = true
                    }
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
            if (vaultDeleted) {
                onStatus("vault_deleted")
                onVaultDeleted()
                break
            }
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
