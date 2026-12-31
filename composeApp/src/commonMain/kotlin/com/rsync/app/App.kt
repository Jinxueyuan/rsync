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
import androidx.compose.foundation.clickable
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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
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
import com.rsync.shared.app.RsyncController
import com.rsync.shared.app.createAppController
import com.rsync.shared.platformName

private data class NavItem(val label: String, val icon: ImageVector)

@Composable
fun App() {
    val controller = remember { createAppController() }
    LaunchedEffect(Unit) { controller.initialize() }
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
    val isDesktop = platformName() == "windows"
    // Default to the Sync tab while a vault is open, otherwise show Spaces.
    var tab by remember(state.phase) { mutableStateOf(if (state.phase == AppPhase.SYNC) 0 else 1) }
    val items = listOf(
        NavItem(t("nav_sync"), Icons.Rounded.CloudSync),
        NavItem(t("nav_spaces"), Icons.Rounded.Folder),
        NavItem(t("nav_devices"), Icons.Rounded.Devices),
        NavItem(t("nav_settings"), Icons.Rounded.Settings)
    )

    val content: @Composable (Modifier) -> Unit = { modifier ->
        Box(modifier) {
            Column(Modifier.fillMaxSize()) {
                ErrorBanner(
                    message = state.error,
                    onDismiss = { controller.clearError() },
                    dismissLabel = t("cancel"),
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
                        0 -> SyncScreen(controller, state, onOpenSpaces = { tab = 1 })
                        1 -> VaultsScreen(controller, state, onOpenSync = { tab = 0 })
                        2 -> SessionsScreen(controller, state)
                        else -> SettingsScreen(controller, state)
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
                onSelect = { tab = it },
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
                items.forEachIndexed { index, item ->
                    NavigationBarItem(
                        selected = tab == index,
                        onClick = { tab = index },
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
    selected: Int,
    onSelect: (Int) -> Unit,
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
        items.forEachIndexed { index, item ->
            RailItem(
                item = item,
                selected = selected == index,
                onClick = { onSelect(index) }
            )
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
            .clickable(onClick = onClick)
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
