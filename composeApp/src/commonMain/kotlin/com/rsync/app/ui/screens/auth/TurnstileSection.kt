package com.rsync.app.ui.screens.auth

import com.rsync.app.TurnstileWidget
import com.rsync.app.t
import com.rsync.app.turnstileWidgetSupported
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import com.rsync.app.ui.components.AppTextField
import com.rsync.app.ui.theme.AppTheme
import com.rsync.shared.app.AppState
import com.rsync.shared.app.ServerConfigStatus

/**
 * Submit may proceed when a token exists, or when the server reported no
 * site key (the controller then sends the bypass placeholder; a server
 * that still enforces Turnstile will reject it and the user can paste a
 * real token via the advanced field).
 */
internal fun turnstileReady(state: AppState, widgetToken: String?, manualToken: String): Boolean =
    !widgetToken.isNullOrBlank() || manualToken.isNotBlank() ||
        (state.serverConfigStatus == ServerConfigStatus.LOADED && state.turnstileSiteKey == null)

/**
 * Verification area driven by the server's public config:
 * site key + embeddable platform -> embedded widget; site key on
 * desktop -> browser page + paste; no site key -> explanatory text plus
 * advanced manual token (null does NOT mean verification is off);
 * config unknown/failed -> manual token (never assume disabled).
 * Manual entry stays available under "advanced" in widget mode.
 */
@Composable
internal fun TurnstileSection(
    state: AppState,
    manualToken: String,
    onManualTokenChange: (String) -> Unit,
    widgetToken: String?,
    onWidgetToken: (String?) -> Unit,
    widgetResetKey: Int,
    onSubmit: () -> Unit
) {
    val uriHandler = LocalUriHandler.current
    var showAdvanced by remember { mutableStateOf(false) }
    val siteKey = state.turnstileSiteKey
    when {
        state.serverConfigStatus == ServerConfigStatus.LOADING ||
            state.serverConfigStatus == ServerConfigStatus.UNKNOWN -> {
            Text(
                t("turnstile_loading"),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        state.serverConfigStatus == ServerConfigStatus.LOADED && siteKey == null -> {
            // No site key only means the deployer did not configure one
            // for embedding; the server may still enforce Turnstile
            // (only a local bypass accepts the placeholder submit).
            // Keep manual token entry reachable for that case.
            Text(
                t("turnstile_no_site_key"),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            TextButton(onClick = { showAdvanced = !showAdvanced }) {
                Text(t("turnstile_advanced"))
            }
            if (showAdvanced) {
                ManualTurnstileField(manualToken, onManualTokenChange, state.busy, onSubmit)
            }
        }
        state.serverConfigStatus == ServerConfigStatus.LOADED &&
            siteKey != null && turnstileWidgetSupported -> {
            TurnstileWidget(
                siteKey = siteKey,
                baseUrl = state.serverConfigBaseUrl.ifBlank { state.baseUrl },
                resetKey = widgetResetKey,
                onToken = onWidgetToken
            )
            Spacer(Modifier.height(AppTheme.spacing.xs))
            Text(
                t(if (widgetToken.isNullOrBlank()) "turnstile_widget_hint" else "turnstile_verified"),
                style = MaterialTheme.typography.bodySmall,
                color = if (widgetToken.isNullOrBlank()) {
                    MaterialTheme.colorScheme.onSurfaceVariant
                } else {
                    MaterialTheme.colorScheme.primary
                }
            )
            TextButton(onClick = { showAdvanced = !showAdvanced }) {
                Text(t("turnstile_advanced"))
            }
            if (showAdvanced) {
                ManualTurnstileField(manualToken, onManualTokenChange, state.busy, onSubmit)
            }
        }
        else -> {
            // Desktop with a site key, or config fetch failed: browser
            // verification + paste is the supported path.
            if (state.serverConfigStatus == ServerConfigStatus.FAILED) {
                Text(
                    t("turnstile_config_failed"),
                    style = MaterialTheme.typography.bodySmall,
                    color = AppTheme.colors.warn
                )
                Spacer(Modifier.height(AppTheme.spacing.sm))
            }
            ManualTurnstileField(manualToken, onManualTokenChange, state.busy, onSubmit)
            Spacer(Modifier.height(AppTheme.spacing.xs))
            Text(
                t("turnstile_hint"),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            TextButton(onClick = {
                runCatching { uriHandler.openUri(state.baseUrl.trimEnd('/') + "/login") }
            }) { Text(t("turnstile_browser")) }
            Text(
                t("turnstile_paste_hint"),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun ManualTurnstileField(
    value: String,
    onValueChange: (String) -> Unit,
    busy: Boolean,
    onSubmit: () -> Unit
) {
    AppTextField(
        value = value,
        onValueChange = onValueChange,
        label = t("turnstile"),
        modifier = Modifier.fillMaxWidth(),
        enabled = !busy,
        leadingIcon = Icons.Rounded.Shield,
        // A bearer-like token: mask it like a password. It is cleared on
        // submit and never persisted or logged.
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { onSubmit() })
    )
}
