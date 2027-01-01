package com.rsync.app

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CloudSync
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.rsync.app.ui.AppTheme
import com.rsync.app.ui.BrandMark
import com.rsync.app.ui.ErrorBanner
import com.rsync.app.ui.LoadingScreen
import com.rsync.app.ui.RsyncTheme
import com.rsync.app.ui.hoverBackground
import com.rsync.shared.app.AppPhase
import com.rsync.shared.app.AppState
import com.rsync.shared.app.MainTab
import com.rsync.shared.app.RsyncController
import com.rsync.shared.app.createAppController
import com.rsync.shared.platformName
import kotlinx.coroutines.launch

private data class NavItem(val tab: MainTab, val label: String, val icon: ImageVector)

@Composable
fun App(externalController: RsyncController? = null) {
    val controller = externalController ?: remember { createAppController() }
    // Desktop: composition disposal is window close, so tear the
    // controller down fully (engines, bridges, scopes, api, db);
    // close() is idempotent, so the window-close path may also call it.
    // Android: the controller is a process singleton shared with the
    // background-sync foreground service — Activity recreation must NOT
    // close it or background sync would die with the UI. Process death
    // is its teardown; the next composition reuses it and initialize()
    // is idempotent. No lifecycle-runtime-compose dependency is
    // available, so collectAsState (not collectAsStateWithLifecycle)
    // is used.
    DisposableEffect(controller) {
        onDispose {
            if (platformName() != "android") controller.close()
        }
    }
    LaunchedEffect(controller) { controller.initialize() }
    val state by controller.state.collectAsState()

    RsyncTheme {
        Surface(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing),
            color = AppTheme.colors.background
        ) {
            CompositionLocalProvider(LocalLang provides state.language) {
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
                            modifier = Modifier.fillMaxSize().padding(AppTheme.spacing.xl)
                        )
                        AppPhase.AUTH -> AuthScreen(controller, state)
                        AppPhase.VAULTS, AppPhase.SYNC -> MainShell(controller, state)
                    }
                }
            }
        }
    }
}

/** Navigation shell: left rail on desktop, bottom bar on Android. */
@Composable
private fun MainShell(controller: RsyncController, state: AppState) {
    val isDesktop = platformName() != "android"
    // Navigation's single source of truth is the controller state; the UI
    // never keeps its own tab copy, so phase changes / failed actions
    // cannot desync what is shown from what the controller selected.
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

    val content: @Composable (Modifier) -> Unit = { modifier ->
        Box(modifier) {
            Column(Modifier.fillMaxSize()) {
                if (state.offline) {
                    val scope = rememberCoroutineScope()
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
                            Text(t("retry"), color = AppTheme.colors.accent)
                        }
                    }
                }
                ErrorBanner(
                    message = localizedError(state.error),
                    onDismiss = { controller.clearError() },
                    dismissLabel = t("dismiss"),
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
            if (state.busy) {
                LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth().height(2.dp).align(Alignment.TopCenter),
                    color = AppTheme.colors.accent,
                    trackColor = AppTheme.colors.surfaceSunken
                )
            }
        }
    }

    if (isDesktop) {
        Row(Modifier.fillMaxSize()) {
            DesktopRail(
                items = items,
                selected = tab,
                onSelect = { controller.selectTab(it) },
                email = state.email,
                modifier = Modifier.width(232.dp).fillMaxHeight()
            )
            Box(Modifier.width(1.dp).fillMaxHeight().background(AppTheme.colors.border))
            content(Modifier.weight(1f).fillMaxHeight().padding(AppTheme.spacing.xl))
        }
    } else {
        Column(Modifier.fillMaxSize()) {
            content(Modifier.weight(1f).fillMaxWidth().padding(AppTheme.spacing.lg))
            Box(Modifier.fillMaxWidth().height(1.dp).background(AppTheme.colors.border))
            NavigationBar(
                containerColor = AppTheme.colors.surface,
                tonalElevation = 0.dp
            ) {
                items.forEach { item ->
                    NavigationBarItem(
                        selected = tab == item.tab,
                        onClick = { controller.selectTab(item.tab) },
                        icon = { Icon(item.icon, contentDescription = item.label, modifier = Modifier.size(22.dp)) },
                        label = { Text(item.label, style = MaterialTheme.typography.labelSmall) },
                        colors = NavigationBarItemDefaults.colors(
                            selectedIconColor = AppTheme.colors.accent,
                            selectedTextColor = AppTheme.colors.accent,
                            indicatorColor = AppTheme.colors.accentSoft,
                            unselectedIconColor = AppTheme.colors.textDim,
                            unselectedTextColor = AppTheme.colors.textDim
                        )
                    )
                }
            }
        }
    }
}

@Composable
private fun DesktopRail(
    items: List<NavItem>,
    selected: MainTab,
    onSelect: (MainTab) -> Unit,
    email: String,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .background(AppTheme.colors.surface)
            .padding(AppTheme.spacing.lg),
        verticalArrangement = Arrangement.spacedBy(AppTheme.spacing.xs)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            BrandMark(size = 36.dp, iconSize = 20.dp)
            Spacer(Modifier.width(AppTheme.spacing.md))
            Column {
                Text("rsync", style = MaterialTheme.typography.titleMedium, color = AppTheme.colors.textMain)
                Text(
                    email,
                    style = MaterialTheme.typography.labelSmall,
                    color = AppTheme.colors.textDim,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        Spacer(Modifier.height(AppTheme.spacing.lg))
        Column(Modifier.selectableGroup()) {
            items.forEach { item ->
                RailItem(
                    item = item,
                    selected = selected == item.tab,
                    onClick = { onSelect(item.tab) }
                )
            }
        }
        Spacer(Modifier.weight(1f))
        Text(
            t("settings_version"),
            style = MaterialTheme.typography.labelSmall,
            color = AppTheme.colors.textFaint
        )
    }
}

@Composable
private fun RailItem(item: NavItem, selected: Boolean, onClick: () -> Unit) {
    val shape = MaterialTheme.shapes.small
    val background by animateColorAsState(
        targetValue = if (selected) AppTheme.colors.accentSoft else Color.Transparent,
        animationSpec = tween(AppTheme.motion.normal),
        label = "railBackground"
    )
    val contentColor by animateColorAsState(
        targetValue = if (selected) AppTheme.colors.accent else AppTheme.colors.textDim,
        animationSpec = tween(AppTheme.motion.normal),
        label = "railContent"
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(44.dp)
            .clip(shape)
            .hoverBackground(shape)
            .background(background, shape)
            .selectable(selected = selected, role = Role.Tab, onClick = onClick)
            .semantics { this.selected = selected }
            .padding(horizontal = AppTheme.spacing.md),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            item.icon,
            contentDescription = item.label,
            tint = contentColor,
            modifier = Modifier.size(20.dp)
        )
        Spacer(Modifier.width(AppTheme.spacing.md))
        Text(
            item.label,
            style = MaterialTheme.typography.labelLarge,
            color = if (selected) AppTheme.colors.accent else AppTheme.colors.textMain,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Spacer(Modifier.weight(1f))
        AnimatedVisibility(
            visible = selected,
            enter = fadeIn(tween(AppTheme.motion.fast)),
            exit = fadeOut(tween(AppTheme.motion.fast))
        ) {
            Box(Modifier.size(6.dp).clip(CircleShape).background(AppTheme.colors.accent))
        }
    }
}
