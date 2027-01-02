package com.rsync.app

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CloudSync
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationDrawerItem
import androidx.compose.material3.NavigationDrawerItemDefaults
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.PermanentDrawerSheet
import androidx.compose.material3.PermanentNavigationDrawer
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.rsync.app.ui.components.AppTextField
import com.rsync.app.ui.components.BrandMark
import com.rsync.app.ui.components.ErrorBanner
import com.rsync.app.ui.components.LoadingScreen
import com.rsync.app.ui.screens.auth.AuthScreen
import com.rsync.app.ui.screens.sessions.SessionsScreen
import com.rsync.app.ui.screens.settings.SettingsScreen
import com.rsync.app.ui.screens.sync.SyncScreen
import com.rsync.app.ui.screens.vaults.VaultsScreen
import com.rsync.app.ui.theme.AppTheme
import com.rsync.app.ui.theme.LocalThemeMode
import com.rsync.app.ui.theme.RsyncTheme
import com.rsync.app.ui.theme.ThemeModeState
import com.rsync.app.ui.theme.platformSupportsDynamicColor
import com.rsync.app.ui.theme.rememberPlatformDynamicColor
import com.rsync.app.ui.theme.rememberPlatformThemeMode
import com.rsync.shared.app.AppPhase
import com.rsync.shared.app.AppState
import com.rsync.shared.app.MainTab
import com.rsync.shared.app.RsyncController
import com.rsync.shared.app.createAppController
import com.rsync.shared.platformName
import kotlinx.coroutines.launch

/** Triggers a short Material 3 Snackbar message from any screen inside [MainShell]. */
val LocalShowSnackbar = staticCompositionLocalOf<(String) -> Unit> { {} }

private data class NavItem(val tab: MainTab, val label: String, val icon: ImageVector)

/** Material 3 width breakpoints: Compact < 600dp, Medium 600..839dp, Expanded >= 840dp. */
private enum class WindowWidthSize { COMPACT, MEDIUM, EXPANDED }

@Composable
fun App(externalController: RsyncController? = null) {
    val controller = externalController ?: remember { createAppController() }
    // Desktop: composition disposal is window close, so tear the
    // controller down fully (engines, bridges, scopes, api, db).
    // Android: the controller is a process singleton shared with the
    // background-sync foreground service — Activity recreation must NOT
    // close it or background sync would die with the UI.
    DisposableEffect(controller) {
        onDispose {
            if (platformName() != "android") controller.close()
        }
    }
    LaunchedEffect(controller) { controller.initialize() }
    val state by controller.state.collectAsState()
    val (themeMode, setThemeMode) = rememberPlatformThemeMode()
    val (dynamicColor, setDynamicColor) = rememberPlatformDynamicColor()

    RsyncTheme(themeMode = themeMode, dynamicColor = dynamicColor) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.background
        ) {
            CompositionLocalProvider(
                LocalLang provides state.language,
                LocalThemeMode provides ThemeModeState(
                    mode = themeMode,
                    onModeChange = setThemeMode,
                    dynamicColor = dynamicColor,
                    onDynamicColorChange = setDynamicColor,
                    supportsDynamicColor = platformSupportsDynamicColor
                )
            ) {
                AnimatedContent(
                    targetState = state.phase,
                    transitionSpec = {
                        fadeIn(tween(AppTheme.motion.normal)) togetherWith
                            fadeOut(tween(AppTheme.motion.fast))
                    },
                    label = "phase"
                ) { phase ->
                    when (phase) {
                        AppPhase.LOADING -> LoadingScreen(
                            message = t("initializing"),
                            modifier = Modifier
                                .fillMaxSize()
                                .windowInsetsPadding(WindowInsets.safeDrawing)
                                .padding(AppTheme.spacing.xl)
                        )
                        AppPhase.AUTH -> Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .windowInsetsPadding(WindowInsets.safeDrawing)
                        ) {
                            AuthScreen(controller, state)
                        }
                        AppPhase.VAULTS, AppPhase.SYNC -> MainShell(controller, state)
                    }
                }
            }
        }
    }
}

/**
 * Adaptive Material 3 navigation shell:
 * - Compact (< 600dp): Scaffold + TopAppBar + bottom NavigationBar
 * - Medium (600..839dp): NavigationRail + Scaffold
 * - Expanded (>= 840dp): PermanentNavigationDrawer + Scaffold
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MainShell(controller: RsyncController, state: AppState) {
    val tab = state.selectedTab
    // Android back: return to Spaces from any other tab; on Spaces the
    // handler is disabled and the system default (exit) applies.
    PlatformBackHandler(enabled = tab != MainTab.SPACES) {
        controller.selectTab(MainTab.SPACES)
    }
    val items = listOf(
        NavItem(MainTab.SYNC, t("nav_sync"), Icons.Rounded.CloudSync),
        NavItem(MainTab.SPACES, t("nav_spaces"), Icons.Rounded.Folder),
        NavItem(MainTab.DEVICES, t("nav_devices"), Icons.Rounded.Devices),
        NavItem(MainTab.SETTINGS, t("nav_settings"), Icons.Rounded.Settings)
    )
    val activeLabel = items.firstOrNull { it.tab == tab }?.label ?: "rsync"
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val errorText = localizedError(state.error)
    val dismissLabel = t("dismiss")
    val syncTriggeredText = t("snackbar_sync_triggered")
    val syncPausedText = t("snackbar_sync_paused")
    val syncResumedText = t("snackbar_sync_resumed")
    val stepUpSuccessText = t("step_up_success")
    var stepUpPassword by remember { mutableStateOf("") }
    val showSnackbar: (String) -> Unit = remember(snackbarHostState, scope) {
        { msg ->
            scope.launch {
                snackbarHostState.currentSnackbarData?.dismiss()
                snackbarHostState.showSnackbar(
                    message = msg,
                    duration = SnackbarDuration.Short
                )
            }
        }
    }

    LaunchedEffect(errorText) {
        if (errorText != null) {
            snackbarHostState.showSnackbar(
                message = errorText,
                actionLabel = dismissLabel,
                duration = SnackbarDuration.Short
            )
        }
    }

    if (state.stepUpRequired) {
        val submitStepUp: () -> Unit = {
            if (!state.busy && stepUpPassword.isNotEmpty()) {
                val pw = stepUpPassword
                stepUpPassword = ""
                scope.launch {
                    if (controller.stepUp(pw)) {
                        showSnackbar(stepUpSuccessText)
                    }
                }
            }
        }
        AlertDialog(
            onDismissRequest = {
                if (!state.busy) {
                    stepUpPassword = ""
                    controller.dismissStepUp()
                }
            },
            title = { Text(t("step_up_title")) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(AppTheme.spacing.sm)) {
                    Text(
                        t("step_up_message"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    AppTextField(
                        value = stepUpPassword,
                        onValueChange = { stepUpPassword = it },
                        label = t("step_up_password_label"),
                        modifier = Modifier.fillMaxWidth(),
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Password,
                            imeAction = ImeAction.Done
                        ),
                        keyboardActions = KeyboardActions(onDone = { submitStepUp() })
                    )
                    if (errorText != null) {
                        Text(
                            errorText,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = submitStepUp,
                    enabled = !state.busy && stepUpPassword.isNotEmpty()
                ) {
                    Text(t("step_up_verify"))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        stepUpPassword = ""
                        controller.dismissStepUp()
                    },
                    enabled = !state.busy
                ) {
                    Text(t("cancel"))
                }
            }
        )
    }

    CompositionLocalProvider(LocalShowSnackbar provides showSnackbar) {
    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .onPreviewKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when (
                    val action = resolveKeyboardShortcut(
                        key = event.key,
                        ctrlOrMeta = event.isCtrlPressed || event.isMetaPressed,
                        shift = event.isShiftPressed,
                        alt = event.isAltPressed
                    )
                ) {
                    is KeyboardShortcutAction.SelectTab -> {
                        controller.selectTab(action.tab)
                        true
                    }
                    KeyboardShortcutAction.SyncNow -> {
                        if (state.openVaults.isNotEmpty() && !state.syncPaused) {
                            controller.syncNow()
                            showSnackbar(syncTriggeredText)
                            true
                        } else {
                            false
                        }
                    }
                    KeyboardShortcutAction.TogglePause -> {
                        if (state.openVaults.isNotEmpty() || state.syncPaused) {
                            val nextPaused = !state.syncPaused
                            controller.setSyncPaused(nextPaused)
                            showSnackbar(if (nextPaused) syncPausedText else syncResumedText)
                            true
                        } else {
                            false
                        }
                    }
                    null -> false
                }
            }
    ) {
        val widthSize = when {
            maxWidth >= 840.dp -> WindowWidthSize.EXPANDED
            maxWidth >= 600.dp -> WindowWidthSize.MEDIUM
            else -> WindowWidthSize.COMPACT
        }
        val contentPadding = if (widthSize == WindowWidthSize.COMPACT) {
            AppTheme.spacing.lg
        } else {
            AppTheme.spacing.xl
        }

        val shellScaffold: @Composable (Boolean) -> Unit = { showBottomBar ->
            Scaffold(
                containerColor = MaterialTheme.colorScheme.background,
                snackbarHost = { SnackbarHost(snackbarHostState) },
                topBar = {
                    Column {
                        TopAppBar(
                            title = {
                                Text(
                                    activeLabel,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            },
                            colors = TopAppBarDefaults.topAppBarColors(
                                containerColor = MaterialTheme.colorScheme.surface,
                                titleContentColor = MaterialTheme.colorScheme.onSurface
                            )
                        )
                        if (state.busy) {
                            LinearProgressIndicator(
                                modifier = Modifier.fillMaxWidth().height(2.dp)
                            )
                        } else {
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        }
                    }
                },
                bottomBar = {
                    if (showBottomBar) {
                        Column {
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                            NavigationBar(
                                containerColor = MaterialTheme.colorScheme.surfaceContainer,
                                tonalElevation = 0.dp
                            ) {
                                items.forEach { item ->
                                    NavigationBarItem(
                                        selected = tab == item.tab,
                                        onClick = { controller.selectTab(item.tab) },
                                        icon = {
                                            Icon(
                                                item.icon,
                                                contentDescription = item.label,
                                                modifier = Modifier.size(22.dp)
                                            )
                                        },
                                        label = {
                                            Text(item.label, style = MaterialTheme.typography.labelSmall)
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
            ) { innerPadding ->
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding)
                        .padding(horizontal = contentPadding, vertical = AppTheme.spacing.md)
                ) {
                    if (state.offline) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(bottom = AppTheme.spacing.md),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                t("offline_banner"),
                                style = MaterialTheme.typography.bodySmall,
                                color = AppTheme.colors.warn,
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(onClick = { scope.launch { controller.initialize() } }) {
                                Text(t("retry"))
                            }
                        }
                    }
                    ErrorBanner(
                        message = errorText,
                        onDismiss = { controller.clearError() },
                        dismissLabel = dismissLabel,
                        modifier = Modifier.padding(bottom = AppTheme.spacing.md)
                    )
                    AnimatedContent(
                        targetState = tab,
                        transitionSpec = {
                            val direction = if (targetState > initialState) 1 else -1
                            (slideInHorizontally(tween(AppTheme.motion.normal)) { width -> direction * width / 14 } +
                                fadeIn(tween(AppTheme.motion.normal))) togetherWith
                                (slideOutHorizontally(tween(AppTheme.motion.fast)) { width -> -direction * width / 14 } +
                                    fadeOut(tween(AppTheme.motion.fast)))
                        },
                        label = "tab"
                    ) { current ->
                        when (current) {
                            MainTab.SYNC -> SyncScreen(controller, state)
                            MainTab.SPACES -> VaultsScreen(controller, state)
                            MainTab.DEVICES -> SessionsScreen(controller, state)
                            MainTab.SETTINGS -> SettingsScreen(controller, state)
                        }
                    }
                }
            }
        }

        when (widthSize) {
            WindowWidthSize.EXPANDED -> {
                PermanentNavigationDrawer(
                    drawerContent = {
                        PermanentDrawerSheet(
                            modifier = Modifier.width(248.dp),
                            drawerContainerColor = MaterialTheme.colorScheme.surfaceContainerLow
                        ) {
                            ExpandedDrawerContent(
                                items = items,
                                selected = tab,
                                onSelect = { controller.selectTab(it) },
                                email = state.email
                            )
                        }
                    }
                ) {
                    shellScaffold(false)
                }
            }
            WindowWidthSize.MEDIUM -> {
                Row(Modifier.fillMaxSize()) {
                    NavigationRail(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                        header = {
                            BrandMark(size = 36.dp, iconSize = 20.dp)
                        }
                    ) {
                        Spacer(Modifier.height(AppTheme.spacing.sm))
                        items.forEach { item ->
                            NavigationRailItem(
                                selected = tab == item.tab,
                                onClick = { controller.selectTab(item.tab) },
                                icon = {
                                    Icon(
                                        item.icon,
                                        contentDescription = item.label,
                                        modifier = Modifier.size(22.dp)
                                    )
                                },
                                label = {
                                    Text(item.label, style = MaterialTheme.typography.labelSmall)
                                }
                            )
                        }
                    }
                    VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    Box(Modifier.weight(1f).fillMaxHeight()) {
                        shellScaffold(false)
                    }
                }
            }
            WindowWidthSize.COMPACT -> {
                shellScaffold(true)
            }
        }
    }
    }
}

@Composable
private fun ExpandedDrawerContent(
    items: List<NavItem>,
    selected: MainTab,
    onSelect: (MainTab) -> Unit,
    email: String
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(vertical = AppTheme.spacing.lg),
        verticalArrangement = Arrangement.spacedBy(AppTheme.spacing.xs)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = AppTheme.spacing.lg),
            verticalAlignment = Alignment.CenterVertically
        ) {
            BrandMark(size = 36.dp, iconSize = 20.dp)
            Spacer(Modifier.width(AppTheme.spacing.md))
            Column {
                Text(
                    "rsync",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    email,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        Spacer(Modifier.height(AppTheme.spacing.md))
        items.forEach { item ->
            NavigationDrawerItem(
                selected = selected == item.tab,
                onClick = { onSelect(item.tab) },
                icon = {
                    Icon(
                        item.icon,
                        contentDescription = item.label,
                        modifier = Modifier.size(20.dp)
                    )
                },
                label = {
                    Text(
                        item.label,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                },
                modifier = Modifier.padding(NavigationDrawerItemDefaults.ItemPadding)
            )
        }
        Spacer(Modifier.weight(1f))
        if (platformName() != "android") {
            Text(
                t("shortcuts_hint"),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = AppTheme.spacing.lg)
            )
            Spacer(Modifier.height(AppTheme.spacing.xs))
        }
        Text(
            t("settings_version"),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = AppTheme.spacing.lg)
        )
    }
}
