package com.rsync.shared.app

/**
 * Where the client stands on the server's public config
 * (`GET /api/v1/config`) for the address currently in the auth form.
 *
 * - [UNKNOWN]: not fetched yet for this address.
 * - [LOADING]: fetch in flight.
 * - [LOADED]: server answered; [AppState.turnstileSiteKey] is meaningful
 *   (null = deployer did not configure Turnstile).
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
 * Site keys are public, but they are interpolated into the widget page,
 * so only accept the charset Cloudflare actually issues. Anything else
 * is treated as "no usable key" instead of being embedded.
 */
fun isValidTurnstileSiteKey(siteKey: String?): Boolean =
    !siteKey.isNullOrBlank() &&
        siteKey.length in 10..128 &&
        siteKey.all { it.isLetterOrDigit() || it == '-' || it == '_' }
