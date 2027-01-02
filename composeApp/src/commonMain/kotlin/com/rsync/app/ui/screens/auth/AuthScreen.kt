package com.rsync.app.ui.screens.auth

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.rsync.app.ui.theme.AppTheme
import com.rsync.app.ui.theme.LocalThemeMode
import com.rsync.shared.app.AppState
import com.rsync.shared.app.RsyncController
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
        val submittedEmail = email.trim()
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
        val submittedEmail = email.trim()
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
        val submittedEmail = email.trim()
        scope.launch { controller.resendVerificationEmail(submittedEmail) }
    }
    val onForgotPassword: () -> Unit = {
        val submittedEmail = email.trim()
        val submittedTurnstile = widgetToken ?: turnstile
        turnstile = ""
        widgetToken = null
        widgetResetKey++
        scope.launch { controller.forgotPassword(submittedEmail, submittedTurnstile) }
    }
    val onToggleLanguage: () -> Unit = {
        controller.setLanguage(if (state.language == "zh") "en" else "zh")
    }
    val onCycleThemeMode: () -> Unit = {
        themeModeState.onModeChange(nextThemeMode(themeModeState.mode))
    }
    val onRetry: () -> Unit = { scope.launch { controller.initialize() } }

    val authCardContent: @Composable () -> Unit = {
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
                    authCardContent()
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
                authCardContent()
            }
        }
    }
}
