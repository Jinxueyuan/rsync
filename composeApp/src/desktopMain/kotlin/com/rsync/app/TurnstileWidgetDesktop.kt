package com.rsync.app

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/**
 * Desktop cannot embed Turnstile: Compose Desktop ships no WebView, and
 * JavaFX WebView / JCEF would add a large native browser dependency for
 * a single login widget. A localhost callback page is not a workaround
 * either — Turnstile tokens are bound to the site key's allowed
 * hostnames, so a widget served from 127.0.0.1 is rejected. The auth
 * screen therefore keeps the browser sign-in page + paste flow on
 * desktop and labels it as such.
 */
actual val turnstileWidgetSupported: Boolean = false

@Composable
actual fun TurnstileWidget(
    siteKey: String,
    baseUrl: String,
    resetKey: Int,
    onToken: (String?) -> Unit,
    modifier: Modifier
) {
    // Never rendered: callers gate on turnstileWidgetSupported.
}
