package com.rsync.app

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/**
 * Whether this platform can render the Turnstile widget in-app.
 *
 * Android embeds it in a WebView whose base URL is the server origin, so
 * the widget's hostname matches the site key's allowlist. Desktop has no
 * embeddable WebView in Compose: JavaFX WebView / JCEF would add a large
 * native dependency (and a second browser engine to keep patched) for
 * one login widget, and a localhost callback page cannot work because
 * Turnstile binds tokens to the site key's allowed hostnames — a
 * 127.0.0.1 page would be rejected. Desktop therefore keeps the
 * browser sign-in page + paste flow, and the UI says so.
 */
expect val turnstileWidgetSupported: Boolean

/**
 * Embedded Turnstile widget for [siteKey] served from [baseUrl]'s origin.
 *
 * [onToken] receives the single-use token on success and null when it
 * expires or errors, so the form can disable submit until a fresh token
 * exists. Bumping [resetKey] re-renders the widget for a fresh token
 * (after a submit consumed the previous one). The token is kept only in
 * composition state by the caller — never persisted or logged.
 *
 * On platforms without support this renders nothing; callers check
 * [turnstileWidgetSupported] first and show their fallback instead.
 */
@Composable
expect fun TurnstileWidget(
    siteKey: String,
    baseUrl: String,
    resetKey: Int,
    onToken: (String?) -> Unit,
    modifier: Modifier = Modifier
)
