package com.rsync.shared.app

/**
 * Where the client stands on the server's public config
 * (`GET /api/v1/config`) for the address currently in the auth form.
 *
 * - [UNKNOWN]: not fetched yet for this address.
 * - [LOADING]: fetch in flight.
 * - [LOADED]: server answered; [AppState.turnstileSiteKey] is meaningful
 *   (null = deployer did not configure a site key; that alone does not
 *   mean verification is off — see [TURNSTILE_NOT_CONFIGURED_TOKEN]).
 * - [FAILED]: fetch failed (offline, or an older server without the
 *   endpoint). Degrade to the manual-token flow; never guess that
 *   Turnstile is off.
 */
enum class ServerConfigStatus { UNKNOWN, LOADING, LOADED, FAILED }

/**
 * Placeholder sent when the server reports no Turnstile site key.
 *
 * The server rejects an empty `turnstile_token` unconditionally, even in
 * its local-dev bypass mode, so "no widget" cannot mean "send empty".
 * Any non-empty value passes a bypass-mode server, and a production
 * server that has a secret but forgot the site key still rejects this
 * at siteverify — the placeholder grants nothing by itself.
 */
const val TURNSTILE_NOT_CONFIGURED_TOKEN = "turnstile-not-configured"

/**
 * Decides which token a login/register submit carries, or null when the
 * submit must wait for a real token.
 *
 * A token the user actually obtained (embedded widget or manual paste)
 * always wins. Only a server that explicitly reported
 * `turnstile_site_key: null` ([ServerConfigStatus.LOADED] with a null
 * [siteKey]) may proceed on the placeholder; an unfetched or failed
 * config must not silently assume Turnstile is disabled.
 */
fun resolveTurnstileToken(
    enteredToken: String,
    status: ServerConfigStatus,
    siteKey: String?
): String? {
    val entered = enteredToken.trim()
    if (entered.isNotEmpty()) return entered
    return if (status == ServerConfigStatus.LOADED && siteKey.isNullOrBlank()) {
        TURNSTILE_NOT_CONFIGURED_TOKEN
    } else {
        null
    }
}

/**
 * How long a fetched `GET /api/v1/config` may be reused for the same
 * server address. The protocol says not to cache config long-term and
 * to fetch it before login/register (a deployer may rotate the
 * Turnstile site key or toggle email verification); five minutes keeps
 * typing on the auth screen from refetching per keystroke while still
 * picking up deployer changes within one sitting. A login/register
 * failure additionally invalidates the cache immediately (see
 * AppController), and an address change always refetches.
 */
const val SERVER_CONFIG_TTL_MILLIS: Long = 5 * 60_000L

/**
 * True when a config fetched for [fetchedFor] at [fetchedAtMillis] may
 * still serve [target] at [nowMillis]. Pure so the TTL/address rules
 * are unit-testable without the controller or network.
 */
fun isServerConfigFresh(
    fetchedFor: String?,
    fetchedAtMillis: Long,
    target: String,
    nowMillis: Long,
    ttlMillis: Long = SERVER_CONFIG_TTL_MILLIS
): Boolean =
    fetchedFor == target &&
        fetchedAtMillis > 0 &&
        nowMillis >= fetchedAtMillis &&
        nowMillis - fetchedAtMillis < ttlMillis

/**
 * Site keys are public, but they are interpolated into the widget page,
 * so only accept the charset Cloudflare actually issues. Anything else
 * is treated as "no usable key" instead of being embedded.
 */
fun isValidTurnstileSiteKey(siteKey: String?): Boolean =
    !siteKey.isNullOrBlank() &&
        siteKey.length in 10..128 &&
        siteKey.all { it.isLetterOrDigit() || it == '-' || it == '_' }
