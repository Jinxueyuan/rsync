package com.rsync.app.ui.screens.auth

import com.rsync.app.t
import com.rsync.app.localizedError
import com.rsync.app.TurnstileWidget
import com.rsync.app.turnstileWidgetSupported
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Badge
import androidx.compose.material.icons.rounded.BrightnessAuto
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.LightMode
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Mail
import androidx.compose.material.icons.rounded.Shield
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
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.rsync.app.ui.components.AppTextField
import com.rsync.app.ui.components.BrandMark
import com.rsync.app.ui.components.ErrorBanner
import com.rsync.app.ui.theme.AppTheme
import com.rsync.app.ui.theme.LocalThemeMode
import com.rsync.app.ui.theme.ThemeMode
import com.rsync.shared.app.AppState
import com.rsync.shared.app.RsyncController
import com.rsync.shared.app.ServerConfigStatus
import com.rsync.shared.network.ServerUrlError
import com.rsync.shared.network.ServerUrlException
import com.rsync.shared.network.validateServerBaseUrl
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Sign-in / registration screen. Wide windows place a brand panel beside the form; narrow windows
 * stack a compact brand header above it.
 */
@Composable
fun AuthScreen(controller: RsyncController, state: AppState) {
    val scope = rememberCoroutineScope()
    val themeModeState = LocalThemeMode.current
    // Keyed on the persisted email so initialize()/logout updates refill
    // the field; typing does not change state.email, so it is not clobbered.
    var email by remember(state.email) { mutableStateOf(state.email) }
    var password by remember { mutableStateOf("") }
    var deviceName by remember { mutableStateOf("rsync " + com.rsync.shared.platformName()) }
    var turnstile by remember { mutableStateOf("") }
    // Token from the embedded widget (Android); manual paste is the
    // advanced fallback. Either is single-use and cleared on submit.
    var widgetToken by remember { mutableStateOf<String?>(null) }
    var widgetResetKey by remember { mutableStateOf(0) }
    var passwordVisible by remember { mutableStateOf(false) }

    // Fetch the server's public config (Turnstile site key) once the
    // address settles; the controller caches per address and degrades
    // to manual token on failure.
    LaunchedEffect(state.baseUrl) {
        delay(600)
        controller.refreshServerConfig()
    }

    // Sensitive inputs are captured, then cleared immediately on submit
    // (success or failure): the password must not linger in composition
    // state, and a Turnstile token is single-use anyway.
    val onLogin: () -> Unit = {
        val submittedEmail = email
        val submittedPassword = password
        val submittedTurnstile = widgetToken ?: turnstile
        val submittedDevice = deviceName
        password = ""
        turnstile = ""
        widgetToken = null
        widgetResetKey++
        passwordVisible = false
        scope.launch {
            controller.login(submittedEmail, submittedPassword, submittedTurnstile, submittedDevice)
        }
    }
    val onRegister: () -> Unit = {
        val submittedEmail = email
        val submittedPassword = password
        val submittedTurnstile = widgetToken ?: turnstile
        val submittedDevice = deviceName
        password = ""
        turnstile = ""
        widgetToken = null
        widgetResetKey++
        passwordVisible = false
        scope.launch {
            controller.register(submittedEmail, submittedPassword, submittedTurnstile, submittedDevice)
        }
    }
    // Email recovery entries. Both endpoints answer generic success
    // (no account-existence leak); the controller words the notice
    // conditionally. Forgot-password is Turnstile-gated like login, so
    // it consumes the widget/manual token exactly like a submit.
    val onResendVerification: () -> Unit = {
        val submittedEmail = email
        scope.launch { controller.resendVerificationEmail(submittedEmail) }
    }
    val onForgotPassword: () -> Unit = {
        val submittedEmail = email
        val submittedTurnstile = widgetToken ?: turnstile
        turnstile = ""
        widgetToken = null
        widgetResetKey++
        scope.launch { controller.forgotPassword(submittedEmail, submittedTurnstile) }
    }
    val onToggleLanguage: () -> Unit = { controller.setLanguage(if (state.language == "zh") "en" else "zh") }
    val onCycleThemeMode: () -> Unit = {
        val next = when (themeModeState.mode) {
            ThemeMode.SYSTEM -> ThemeMode.LIGHT
            ThemeMode.LIGHT -> ThemeMode.DARK
            ThemeMode.DARK -> ThemeMode.SYSTEM
        }
        themeModeState.onModeChange(next)
    }
    val onRetry: () -> Unit = { scope.launch { controller.initialize() } }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        if (maxWidth >= 900.dp) {
            Row(Modifier.fillMaxSize()) {
                BrandPanel(
                    modifier = Modifier
                        .width(380.dp)
                        .fillMaxSize()
                        .background(MaterialTheme.colorScheme.surfaceContainer)
                        .padding(AppTheme.spacing.xxl),
                    language = state.language,
                    themeMode = themeModeState.mode,
                    onToggleLanguage = onToggleLanguage,
                    onCycleThemeMode = onCycleThemeMode
                )
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(AppTheme.spacing.xl),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    AuthCard(
                        state = state,
                        email = email,
                        onEmailChange = { email = it },
                        password = password,
                        onPasswordChange = { password = it },
                        passwordVisible = passwordVisible,
                        onTogglePassword = { passwordVisible = !passwordVisible },
                        deviceName = deviceName,
                        onDeviceNameChange = { deviceName = it },
                        turnstile = turnstile,
                        onTurnstileChange = { turnstile = it },
                        widgetToken = widgetToken,
                        onWidgetToken = { widgetToken = it },
                        widgetResetKey = widgetResetKey,
                        onBaseUrlChange = { controller.setBaseUrl(it) },
                        onLogin = onLogin,
                        onRegister = onRegister,
                        onResendVerification = onResendVerification,
                        onForgotPassword = onForgotPassword,
                        onDismissError = { controller.clearError() },
                        onRetry = onRetry
                    )
                }
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.background)
                    .verticalScroll(rememberScrollState())
                    .imePadding()
                    .padding(horizontal = AppTheme.spacing.lg, vertical = AppTheme.spacing.xl),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                CompactBrandHeader(
                    language = state.language,
                    themeMode = themeModeState.mode,
                    onToggleLanguage = onToggleLanguage,
                    onCycleThemeMode = onCycleThemeMode
                )
                Spacer(Modifier.height(AppTheme.spacing.lg))
                AuthCard(
                    state = state,
                    email = email,
                    onEmailChange = { email = it },
                    password = password,
                    onPasswordChange = { password = it },
                    passwordVisible = passwordVisible,
                    onTogglePassword = { passwordVisible = !passwordVisible },
                    deviceName = deviceName,
                    onDeviceNameChange = { deviceName = it },
                    turnstile = turnstile,
                    onTurnstileChange = { turnstile = it },
                    widgetToken = widgetToken,
                    onWidgetToken = { widgetToken = it },
                    widgetResetKey = widgetResetKey,
                    onBaseUrlChange = { controller.setBaseUrl(it) },
                    onLogin = onLogin,
                    onRegister = onRegister,
                    onResendVerification = onResendVerification,
                    onForgotPassword = onForgotPassword,
                    onDismissError = { controller.clearError() },
                    onRetry = onRetry
                )
            }
        }
    }
}

@Composable
private fun AuthCard(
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
    val submitLogin: () -> Unit = {
        urlCheckAttempted = true
        onLogin()
    }
    val submitRegister: () -> Unit = {
        urlCheckAttempted = true
        onRegister()
    }
    // Only a loaded config that explicitly closed registration disables
    // the entry; unknown/failed/older servers keep offering it (the
    // server still enforces registration_closed at submit time).
    val registrationClosed =
        state.serverConfigStatus == ServerConfigStatus.LOADED && !state.registrationEnabled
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
                    enabled = !state.busy && turnstileReady(state, widgetToken, turnstile),
                    modifier = Modifier.weight(1f).height(48.dp),
                    shape = MaterialTheme.shapes.small
                ) {
                    Text(t("login"), style = MaterialTheme.typography.labelLarge)
                }
                FilledTonalButton(
                    onClick = submitRegister,
                    enabled = !state.busy && !registrationClosed &&
                        turnstileReady(state, widgetToken, turnstile),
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
                    enabled = !state.busy && email.isNotBlank() &&
                        turnstileReady(state, widgetToken, turnstile)
                ) {
                    Text(t("auth_forgot_password"), style = MaterialTheme.typography.labelMedium)
                }
            }
            if (!turnstileReady(state, widgetToken, turnstile)) {
                Text(
                    t("auth_forgot_turnstile_hint"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

/**
 * Submit may proceed when a token exists, or when the server reported no
 * site key (the controller then sends the bypass placeholder; a server
 * that still enforces Turnstile will reject it and the user can paste a
 * real token via the advanced field).
 */
private fun turnstileReady(state: AppState, widgetToken: String?, manualToken: String): Boolean =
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
private fun TurnstileSection(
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

@Composable
private fun ThemeModeChipButton(mode: ThemeMode, onClick: () -> Unit) {
    val (icon, labelKey) = when (mode) {
        ThemeMode.SYSTEM -> Icons.Rounded.BrightnessAuto to "theme_system"
        ThemeMode.LIGHT -> Icons.Rounded.LightMode to "theme_light"
        ThemeMode.DARK -> Icons.Rounded.DarkMode to "theme_dark"
    }
    TextButton(onClick = onClick) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(AppTheme.spacing.xs))
        Text(t(labelKey), style = MaterialTheme.typography.labelMedium)
    }
}

@Composable
private fun CompactBrandHeader(
    language: String,
    themeMode: ThemeMode,
    onToggleLanguage: () -> Unit,
    onCycleThemeMode: () -> Unit
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        BrandMark(size = 52.dp, iconSize = 28.dp)
        Spacer(Modifier.height(AppTheme.spacing.md))
        Text("rsync", style = MaterialTheme.typography.displaySmall, color = MaterialTheme.colorScheme.onSurface)
        Spacer(Modifier.height(AppTheme.spacing.xs))
        Text(t("subtitle"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(AppTheme.spacing.sm))
        Row(
            horizontalArrangement = Arrangement.spacedBy(AppTheme.spacing.xs),
            verticalAlignment = Alignment.CenterVertically
        ) {
            TextButton(onClick = onToggleLanguage) {
                Text(
                    if (language == "zh") "English" else "中文",
                    style = MaterialTheme.typography.labelMedium
                )
            }
            ThemeModeChipButton(mode = themeMode, onClick = onCycleThemeMode)
        }
    }
}

@Composable
private fun BrandPanel(
    modifier: Modifier,
    language: String,
    themeMode: ThemeMode,
    onToggleLanguage: () -> Unit,
    onCycleThemeMode: () -> Unit
) {
    Column(modifier, verticalArrangement = Arrangement.SpaceBetween) {
        Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                BrandMark()
                Spacer(Modifier.width(AppTheme.spacing.md))
                Text("rsync", style = MaterialTheme.typography.headlineMedium, color = MaterialTheme.colorScheme.onSurface)
            }
            Spacer(Modifier.height(AppTheme.spacing.xl))
            Text(t("subtitle"), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
            Spacer(Modifier.height(AppTheme.spacing.xl))
            FeatureRow(Icons.Rounded.Lock, t("vpn_note"))
        }
        Row(
            horizontalArrangement = Arrangement.spacedBy(AppTheme.spacing.xs),
            verticalAlignment = Alignment.CenterVertically
        ) {
            TextButton(onClick = onToggleLanguage) {
                Text(
                    if (language == "zh") "English" else "中文",
                    style = MaterialTheme.typography.labelMedium
                )
            }
            ThemeModeChipButton(mode = themeMode, onClick = onCycleThemeMode)
        }
    }
}

@Composable
private fun FeatureRow(icon: ImageVector, text: String) {
    Row(verticalAlignment = Alignment.Top) {
        Surface(
            modifier = Modifier.size(28.dp),
            shape = MaterialTheme.shapes.small,
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    icon,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(16.dp)
                )
            }
        }
        Spacer(Modifier.width(AppTheme.spacing.md))
        Text(
            text,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f)
        )
    }
}
