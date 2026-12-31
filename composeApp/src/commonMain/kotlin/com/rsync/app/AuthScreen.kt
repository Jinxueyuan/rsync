package com.rsync.app

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Mail
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.rsync.app.ui.AppCard
import com.rsync.app.ui.AppTheme
import com.rsync.app.ui.AppTextField
import com.rsync.app.ui.BrandMark
import com.rsync.app.ui.ErrorBanner
import com.rsync.shared.app.AppState
import com.rsync.shared.app.RsyncController
import com.rsync.shared.network.ServerUrlError
import com.rsync.shared.network.ServerUrlException
import com.rsync.shared.network.validateServerBaseUrl
import kotlinx.coroutines.launch

/**
 * Sign-in / registration screen. Wide windows place a brand panel beside the form; narrow windows
 * stack a compact brand header above it.
 */
@Composable
fun AuthScreen(controller: RsyncController, state: AppState) {
    val scope = rememberCoroutineScope()
    // Keyed on the persisted email so initialize()/logout updates refill
    // the field; typing does not change state.email, so it is not clobbered.
    var email by remember(state.email) { mutableStateOf(state.email) }
    var password by remember { mutableStateOf("") }
    var deviceName by remember { mutableStateOf("rsync " + com.rsync.shared.platformName()) }
    var turnstile by remember { mutableStateOf("") }
    var passwordVisible by remember { mutableStateOf(false) }

    // Sensitive inputs are captured, then cleared immediately on submit
    // (success or failure): the password must not linger in composition
    // state, and a Turnstile token is single-use anyway.
    val onLogin: () -> Unit = {
        val submittedEmail = email
        val submittedPassword = password
        val submittedTurnstile = turnstile
        val submittedDevice = deviceName
        password = ""
        turnstile = ""
        passwordVisible = false
        scope.launch {
            controller.login(submittedEmail, submittedPassword, submittedTurnstile, submittedDevice)
        }
    }
    val onRegister: () -> Unit = {
        val submittedEmail = email
        val submittedPassword = password
        val submittedTurnstile = turnstile
        val submittedDevice = deviceName
        password = ""
        turnstile = ""
        passwordVisible = false
        scope.launch {
            controller.register(submittedEmail, submittedPassword, submittedTurnstile, submittedDevice)
        }
    }
    val onToggleLanguage: () -> Unit = { controller.setLanguage(if (state.language == "zh") "en" else "zh") }
    val onRetry: () -> Unit = { scope.launch { controller.initialize() } }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        if (maxWidth >= 900.dp) {
            Row(Modifier.fillMaxSize()) {
                BrandPanel(
                    modifier = Modifier
                        .width(380.dp)
                        .fillMaxSize()
                        .background(AppTheme.colors.backgroundAlt)
                        .padding(AppTheme.spacing.xxl),
                    language = state.language,
                    onToggleLanguage = onToggleLanguage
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
                        onBaseUrlChange = { controller.setBaseUrl(it) },
                        onLogin = onLogin,
                        onRegister = onRegister,
                        onDismissError = { controller.clearError() }, onRetry = onRetry
                    )
                }
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(AppTheme.colors.background)
                    .verticalScroll(rememberScrollState())
                    .imePadding()
                    .padding(horizontal = AppTheme.spacing.lg, vertical = AppTheme.spacing.xl),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                CompactBrandHeader(language = state.language, onToggleLanguage = onToggleLanguage)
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
                    onBaseUrlChange = { controller.setBaseUrl(it) },
                    onLogin = onLogin,
                    onRegister = onRegister,
                    onDismissError = { controller.clearError() }, onRetry = onRetry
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
    onBaseUrlChange: (String) -> Unit,
    onLogin: () -> Unit,
    onRegister: () -> Unit,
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
    AppCard(
        modifier = Modifier.widthIn(max = 460.dp).fillMaxWidth(),
        contentPadding = PaddingValues(AppTheme.spacing.xl)
    ) {
        Text(
            t("login"),
            style = MaterialTheme.typography.titleLarge,
            color = AppTheme.colors.textMain
        )
        Spacer(Modifier.height(AppTheme.spacing.xs))
        Text(
            t("auth_note"),
            style = MaterialTheme.typography.bodySmall,
            color = AppTheme.colors.textDim
        )
        if (state.offline) {
            Spacer(Modifier.height(AppTheme.spacing.md))
            Text(
                t("offline_banner"),
                style = MaterialTheme.typography.bodySmall,
                color = AppTheme.colors.warn
            )
            TextButton(onClick = onRetry, enabled = !state.busy) {
                Text(t("retry"), color = AppTheme.colors.accent)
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
                        tint = AppTheme.colors.textDim,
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
                color = AppTheme.colors.danger
            )
        } else {
            Text(
                t("server_addr_hint"),
                style = MaterialTheme.typography.bodySmall,
                color = AppTheme.colors.textDim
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
        AppTextField(
            value = turnstile,
            onValueChange = onTurnstileChange,
            label = t("turnstile"),
            modifier = Modifier.fillMaxWidth(),
            enabled = !state.busy,
            leadingIcon = Icons.Rounded.Shield,
            // A bearer-like token: mask it like a password. The app never
            // writes secrets to the clipboard, so there is no clipboard
            // residue to clear after submit.
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { submitLogin() })
        )
        Spacer(Modifier.height(AppTheme.spacing.xs))
        Text(
            t("turnstile_hint"),
            style = MaterialTheme.typography.bodySmall,
            color = AppTheme.colors.textDim
        )
        val uriHandler = LocalUriHandler.current
        var siteKey by remember { mutableStateOf("") }
        TextButton(onClick = {
            runCatching { uriHandler.openUri(state.baseUrl.trimEnd('/') + "/login") }
        }) { Text(t("turnstile_browser")) }
        Text(
            t("turnstile_paste_hint"),
            style = MaterialTheme.typography.bodySmall,
            color = AppTheme.colors.textDim
        )
        Spacer(Modifier.height(AppTheme.spacing.sm))
        AppTextField(
            value = siteKey,
            onValueChange = { siteKey = it },
            label = t("turnstile_site_key"),
            modifier = Modifier.fillMaxWidth(),
            enabled = !state.busy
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
                    modifier = Modifier.fillMaxWidth().height(3.dp),
                    color = AppTheme.colors.accent,
                    trackColor = AppTheme.colors.surfaceSunken
                )
            }
        }
        Spacer(Modifier.height(AppTheme.spacing.lg))
        Row(horizontalArrangement = Arrangement.spacedBy(AppTheme.spacing.md)) {
            Button(
                onClick = submitLogin,
                enabled = !state.busy,
                modifier = Modifier.weight(1f).height(48.dp),
                shape = MaterialTheme.shapes.small,
                colors = ButtonDefaults.buttonColors(
                    containerColor = AppTheme.colors.accent,
                    contentColor = AppTheme.colors.onAccent
                )
            ) {
                Text(t("login"), style = MaterialTheme.typography.labelLarge)
            }
            OutlinedButton(
                onClick = submitRegister,
                enabled = !state.busy,
                modifier = Modifier.weight(1f).height(48.dp),
                shape = MaterialTheme.shapes.small
            ) {
                Text(t("register"), style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

@Composable
private fun CompactBrandHeader(language: String, onToggleLanguage: () -> Unit) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        BrandMark(size = 52.dp, iconSize = 28.dp)
        Spacer(Modifier.height(AppTheme.spacing.md))
        Text("rsync", style = MaterialTheme.typography.displaySmall, color = AppTheme.colors.textMain)
        Spacer(Modifier.height(AppTheme.spacing.xs))
        Text(t("subtitle"), style = MaterialTheme.typography.bodySmall, color = AppTheme.colors.textDim)
        Spacer(Modifier.height(AppTheme.spacing.sm))
        TextButton(onClick = onToggleLanguage) {
            Text(
                if (language == "zh") "English" else "中文",
                style = MaterialTheme.typography.labelMedium,
                color = AppTheme.colors.accent
            )
        }
    }
}

@Composable
private fun BrandPanel(
    modifier: Modifier,
    language: String,
    onToggleLanguage: () -> Unit
) {
    Column(modifier, verticalArrangement = Arrangement.SpaceBetween) {
        Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                BrandMark()
                Spacer(Modifier.width(AppTheme.spacing.md))
                Text("rsync", style = MaterialTheme.typography.headlineMedium, color = AppTheme.colors.textMain)
            }
            Spacer(Modifier.height(AppTheme.spacing.xl))
            Text(t("subtitle"), style = MaterialTheme.typography.titleMedium, color = AppTheme.colors.textMain)
            Spacer(Modifier.height(AppTheme.spacing.xl))
            FeatureRow(Icons.Rounded.Lock, t("vpn_note"))
        }
        Column {
            TextButton(onClick = onToggleLanguage) {
                Text(
                    if (language == "zh") "English" else "中文",
                    style = MaterialTheme.typography.labelMedium,
                    color = AppTheme.colors.accent
                )
            }
        }
    }
}

@Composable
private fun FeatureRow(icon: ImageVector, text: String) {
    Row(verticalAlignment = Alignment.Top) {
        Box(
            modifier = Modifier
                .size(28.dp)
                .clip(MaterialTheme.shapes.small)
                .background(AppTheme.colors.surface)
                .border(1.dp, AppTheme.colors.border, MaterialTheme.shapes.small),
            contentAlignment = Alignment.Center
        ) {
            Icon(icon, contentDescription = null, tint = AppTheme.colors.accent, modifier = Modifier.size(16.dp))
        }
        Spacer(Modifier.width(AppTheme.spacing.md))
        Text(
            text,
            style = MaterialTheme.typography.bodySmall,
            color = AppTheme.colors.textDim,
            modifier = Modifier.weight(1f)
        )
    }
}
