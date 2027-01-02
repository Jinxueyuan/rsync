package com.rsync.app.ui.screens.auth

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Badge
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Mail
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.rsync.app.localizedError
import com.rsync.app.t
import com.rsync.app.ui.components.AppTextField
import com.rsync.app.ui.components.ErrorBanner
import com.rsync.app.ui.theme.AppTheme
import com.rsync.shared.app.AppState
import com.rsync.shared.app.ServerConfigStatus
import com.rsync.shared.network.ServerUrlError
import com.rsync.shared.network.ServerUrlException
import com.rsync.shared.network.validateServerBaseUrl

/**
 * Pure guard for auth submission: blocks while busy, when Turnstile is not ready, or when the
 * server URL is locally invalid (preventing password clearing on a doomed local typo).
 */
internal fun canSubmitAuth(
    busy: Boolean,
    hasUrlError: Boolean,
    turnstileReady: Boolean
): Boolean = !busy && !hasUrlError && turnstileReady

@Composable
internal fun AuthCard(
    state: AppState,
    email: String,
    onEmailChange: (String) -> Unit,
    password: String,
    onPasswordChange: (String) -> Unit,
    passwordVisible: Boolean,
    onTogglePassword: () -> Unit,
    deviceName: String,
    onDeviceNameChange: (String) -> Unit,
    turnstile: String,
    onTurnstileChange: (String) -> Unit,
    widgetToken: String?,
    onWidgetToken: (String?) -> Unit,
    widgetResetKey: Int,
    onBaseUrlChange: (String) -> Unit,
    onLogin: () -> Unit,
    onRegister: () -> Unit,
    onResendVerification: () -> Unit,
    onForgotPassword: () -> Unit,
    onDismissError: () -> Unit,
    onRetry: () -> Unit
) {
    var urlCheckAttempted by remember { mutableStateOf(false) }
    val urlError = remember(state.baseUrl) {
        try {
            validateServerBaseUrl(state.baseUrl)
            null
        } catch (e: ServerUrlException) {
            e
        }
    }
    val readyForTurnstile = turnstileReady(state, widgetToken, turnstile)
    val submitLogin: () -> Unit = {
        urlCheckAttempted = true
        if (canSubmitAuth(state.busy, urlError != null, readyForTurnstile)) {
            onLogin()
        }
    }
    // Only a loaded config that explicitly closed registration disables
    // the entry; unknown/failed/older servers keep offering it (the
    // server still enforces registration_closed at submit time).
    val registrationClosed =
        state.serverConfigStatus == ServerConfigStatus.LOADED && !state.registrationEnabled
    val submitRegister: () -> Unit = {
        urlCheckAttempted = true
        if (!registrationClosed && canSubmitAuth(state.busy, urlError != null, readyForTurnstile)) {
            onRegister()
        }
    }
    ElevatedCard(
        modifier = Modifier.widthIn(max = 460.dp).fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.elevatedCardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow
        )
    ) {
        Column(modifier = Modifier.padding(AppTheme.spacing.xl)) {
            Text(
                t("login"),
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(Modifier.height(AppTheme.spacing.xs))
            Text(
                t("auth_note"),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            state.authNotice?.let { notice ->
                Spacer(Modifier.height(AppTheme.spacing.md))
                Text(
                    t(notice),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }
            if (state.offline) {
                Spacer(Modifier.height(AppTheme.spacing.md))
                Text(
                    t("offline_banner"),
                    style = MaterialTheme.typography.bodySmall,
                    color = AppTheme.colors.warn
                )
                TextButton(onClick = onRetry, enabled = !state.busy) {
                    Text(t("retry"))
                }
            }
            Spacer(Modifier.height(AppTheme.spacing.lg))

            AppTextField(
                value = email,
                onValueChange = onEmailChange,
                label = t("email"),
                modifier = Modifier.fillMaxWidth(),
                enabled = !state.busy,
                leadingIcon = Icons.Rounded.Mail,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, imeAction = ImeAction.Next)
            )
            Spacer(Modifier.height(AppTheme.spacing.md))
            AppTextField(
                value = password,
                onValueChange = onPasswordChange,
                label = t("password"),
                modifier = Modifier.fillMaxWidth(),
                enabled = !state.busy,
                leadingIcon = Icons.Rounded.Lock,
                trailingIcon = {
                    IconButton(onClick = onTogglePassword) {
                        Icon(
                            if (passwordVisible) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                            contentDescription = t(if (passwordVisible) "hide_password" else "show_password"),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                },
                visualTransformation = if (passwordVisible) VisualTransformation.None else PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { submitLogin() })
            )

            Spacer(Modifier.height(AppTheme.spacing.lg))
            AppTextField(
                value = state.baseUrl,
                onValueChange = onBaseUrlChange,
                label = t("server_addr"),
                modifier = Modifier.fillMaxWidth(),
                enabled = !state.busy,
                leadingIcon = Icons.Rounded.Dns,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next)
            )
            Spacer(Modifier.height(AppTheme.spacing.xs))
            if (urlCheckAttempted && urlError != null) {
                Text(
                    t(
                        if (urlError.code == ServerUrlError.HTTPS_REQUIRED) "server_url_https_required"
                        else "server_url_invalid"
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            } else {
                Text(
                    t("server_addr_hint"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(Modifier.height(AppTheme.spacing.md))
            AppTextField(
                value = deviceName,
                onValueChange = onDeviceNameChange,
                label = t("device_name"),
                modifier = Modifier.fillMaxWidth(),
                enabled = !state.busy,
                leadingIcon = Icons.Rounded.Badge,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next)
            )
            Spacer(Modifier.height(AppTheme.spacing.md))
            TurnstileSection(
                state = state,
                manualToken = turnstile,
                onManualTokenChange = onTurnstileChange,
                widgetToken = widgetToken,
                onWidgetToken = onWidgetToken,
                widgetResetKey = widgetResetKey,
                onSubmit = submitLogin
            )
            Spacer(Modifier.height(AppTheme.spacing.lg))
            ErrorBanner(message = localizedError(state.error), onDismiss = onDismissError, dismissLabel = t("dismiss"))
            AnimatedVisibility(
                visible = state.busy,
                enter = fadeIn(tween(AppTheme.motion.fast)),
                exit = fadeOut(tween(AppTheme.motion.fast))
            ) {
                Column {
                    Spacer(Modifier.height(AppTheme.spacing.md))
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth().height(3.dp)
                    )
                }
            }
            Spacer(Modifier.height(AppTheme.spacing.lg))
            Row(horizontalArrangement = Arrangement.spacedBy(AppTheme.spacing.md)) {
                Button(
                    onClick = submitLogin,
                    enabled = !state.busy && readyForTurnstile,
                    modifier = Modifier.weight(1f).height(48.dp),
                    shape = MaterialTheme.shapes.small
                ) {
                    Text(t("login"), style = MaterialTheme.typography.labelLarge)
                }
                FilledTonalButton(
                    onClick = submitRegister,
                    enabled = !state.busy && !registrationClosed && readyForTurnstile,
                    modifier = Modifier.weight(1f).height(48.dp),
                    shape = MaterialTheme.shapes.small
                ) {
                    Text(t("register"), style = MaterialTheme.typography.labelLarge)
                }
            }
            if (registrationClosed) {
                Spacer(Modifier.height(AppTheme.spacing.sm))
                Text(
                    t("registration_closed"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(Modifier.height(AppTheme.spacing.sm))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                TextButton(
                    onClick = onResendVerification,
                    enabled = !state.busy && email.isNotBlank()
                ) {
                    Text(t("auth_resend_verification"), style = MaterialTheme.typography.labelMedium)
                }
                TextButton(
                    onClick = onForgotPassword,
                    enabled = !state.busy && email.isNotBlank() && readyForTurnstile
                ) {
                    Text(t("auth_forgot_password"), style = MaterialTheme.typography.labelMedium)
                }
            }
            if (!readyForTurnstile) {
                Text(
                    t("auth_forgot_turnstile_hint"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}
