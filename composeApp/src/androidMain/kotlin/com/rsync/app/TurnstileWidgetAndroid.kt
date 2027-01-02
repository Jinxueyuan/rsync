package com.rsync.app

import android.annotation.SuppressLint
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.net.Uri
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import java.io.ByteArrayInputStream
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView

actual val turnstileWidgetSupported: Boolean = true

/**
 * JS bridge exposed to the widget page as `RsyncTurnstile`. Only the
 * token lifecycle crosses it; the page itself is generated locally and
 * the only remote script is Cloudflare's. Keep the class/method names
 * stable for R8 (see proguard-rules.pro).
 */
class TurnstileBridge(private val tokenCallback: (String?) -> Unit) {
    // The callback property must not be named onToken: inside the
    // @JavascriptInterface methods, `onToken(...)` resolves to the
    // member function itself, so the bridge recursed until stack
    // overflow on the WebView JS thread and the token never reached
    // Compose state (widget showed success, submit stayed disabled).
    @JavascriptInterface
    fun onToken(token: String?) {
        tokenCallback(token?.takeIf { it.isNotBlank() })
    }

    @JavascriptInterface
    fun onExpired() {
        tokenCallback(null)
    }

    @JavascriptInterface
    fun onError() {
        tokenCallback(null)
    }
}

/**
 * Hosts the widget page may navigate to / load subresources from the
 * main frame. Everything else is blocked: the WebView exists solely to
 * run Cloudflare's challenge, never arbitrary content.
 */
private fun isAllowedWidgetHost(host: String?): Boolean {
    if (host.isNullOrEmpty()) return false
    val h = host.lowercase()
    return h == "challenges.cloudflare.com" ||
        h.endsWith(".challenges.cloudflare.com") ||
        h == "static.cloudflareinsights.com"
}

private fun isAllowedWidgetUrl(url: Uri): Boolean =
    url.scheme.equals("https", ignoreCase = true) && isAllowedWidgetHost(url.host)

private fun blockedResponse(): WebResourceResponse =
    WebResourceResponse(
        "text/plain",
        "utf-8",
        403,
        "Forbidden",
        emptyMap(),
        ByteArrayInputStream(ByteArray(0))
    )

private fun widgetHtml(siteKey: String): String {
    // siteKey is charset-validated before it reaches here
    // (isValidTurnstileSiteKey: [A-Za-z0-9_-]), so interpolation into
    // the script cannot break out of the string literal.
    return """
        <!DOCTYPE html>
        <html>
        <head>
          <meta name="viewport" content="width=device-width, initial-scale=1">
          <meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'unsafe-inline' https://challenges.cloudflare.com https://*.challenges.cloudflare.com https://static.cloudflareinsights.com; frame-src https://challenges.cloudflare.com https://*.challenges.cloudflare.com; connect-src https://challenges.cloudflare.com https://*.challenges.cloudflare.com https://static.cloudflareinsights.com; style-src 'unsafe-inline'; font-src https://challenges.cloudflare.com https://*.challenges.cloudflare.com data:; img-src https://challenges.cloudflare.com https://*.challenges.cloudflare.com data: blob:;">
          <script src="https://challenges.cloudflare.com/turnstile/v0/api.js?render=explicit" async defer></script>
          <style>
            html, body { margin: 0; padding: 0; background: transparent; }
            #widget { display: flex; justify-content: center; }
          </style>
        </head>
        <body>
          <div id="widget"></div>
          <script>
            function renderWidget() {
              if (!window.turnstile) { setTimeout(renderWidget, 100); return; }
              window.turnstile.render('#widget', {
                sitekey: '$siteKey',
                theme: 'auto',
                size: 'flexible',
                callback: function(token) { RsyncTurnstile.onToken(token); },
                'expired-callback': function() { RsyncTurnstile.onExpired(); },
                'error-callback': function() { RsyncTurnstile.onError(); }
              });
            }
            renderWidget();
          </script>
        </body>
        </html>
    """.trimIndent()
}

// RememberReturnType is a lint false positive here: the remember call
// returns the MutableList<WebView> holder, not Unit.
@SuppressLint("SetJavaScriptEnabled", "RememberReturnType")
@Composable
actual fun TurnstileWidget(
    siteKey: String,
    baseUrl: String,
    resetKey: Int,
    onToken: (String?) -> Unit,
    modifier: Modifier
) {
    val currentOnToken = rememberUpdatedState(onToken)
    // A fresh WebView per (siteKey, origin, reset): tokens are single-use
    // and bound to the hostname, so reusing a view across servers or
    // submits risks handing back a token for the wrong origin.
    val webViews: MutableList<WebView> =
        remember(siteKey, baseUrl, resetKey) { ArrayList<WebView>() }
    DisposableEffect(siteKey, baseUrl, resetKey) {
        onDispose {
            webViews.forEach { view ->
                view.stopLoading()
                view.removeJavascriptInterface("RsyncTurnstile")
                view.webViewClient = WebViewClient()
                view.destroy()
            }
            webViews.clear()
        }
    }
    AndroidView(
        modifier = modifier.fillMaxWidth().height(96.dp),
        factory = { context ->
            WebView(context).apply {
                setBackgroundColor(Color.TRANSPARENT)
                settings.apply {
                    // Turnstile needs JS; everything else stays off.
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    allowFileAccess = false
                    allowContentAccess = false
                    @Suppress("DEPRECATION")
                    allowFileAccessFromFileURLs = false
                    @Suppress("DEPRECATION")
                    allowUniversalAccessFromFileURLs = false
                    mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                    setSupportMultipleWindows(false)
                    javaScriptCanOpenWindowsAutomatically = false
                }
                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(
                        view: WebView?,
                        request: WebResourceRequest?
                    ): Boolean {
                        val url = request?.url ?: return true
                        if (url.scheme.equals("about", ignoreCase = true)) return false
                        // Block any navigation (main frame or iframe) outside
                        // HTTPS Cloudflare Turnstile hosts.
                        return !isAllowedWidgetUrl(url)
                    }

                    override fun shouldInterceptRequest(
                        view: WebView?,
                        request: WebResourceRequest?
                    ): WebResourceResponse? {
                        val url = request?.url ?: return blockedResponse()
                        val scheme = url.scheme?.lowercase()
                        if (scheme == "about" || scheme == "data" || scheme == "blob") {
                            return null
                        }
                        if (isAllowedWidgetUrl(url)) {
                            return null
                        }
                        return blockedResponse()
                    }
                }
                addJavascriptInterface(
                    TurnstileBridge { token ->
                        // Bridge methods run on the WebView JS thread;
                        // deliver to Compose state on the main thread.
                        Handler(Looper.getMainLooper()).post {
                            currentOnToken.value(token)
                        }
                    },
                    "RsyncTurnstile"
                )
                webViews += this
                // Base URL = server origin (already validated https or
                // loopback by the controller), so the widget hostname
                // matches the site key allowlist and siteverify's
                // hostname check passes.
                loadDataWithBaseURL(
                    baseUrl.trimEnd('/') + "/",
                    widgetHtml(siteKey),
                    "text/html",
                    "utf-8",
                    null
                )
            }
        }
    )
}
