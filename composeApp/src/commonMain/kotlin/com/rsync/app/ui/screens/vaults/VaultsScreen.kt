package com.rsync.app.ui.screens.vaults

import com.rsync.app.t
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.SwapVert
import androidx.compose.material.icons.rounded.Workspaces
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rsync.app.ui.components.AppCard
import com.rsync.app.ui.components.AppTextField
import com.rsync.app.ui.components.EmptyStateView
import com.rsync.app.ui.components.SectionHeader
import com.rsync.app.ui.components.UsageMeter
import com.rsync.app.ui.components.monoStyle
import com.rsync.app.ui.theme.AppTheme
import com.rsync.shared.app.AppState
import com.rsync.shared.app.RsyncController
import com.rsync.shared.crypto.PassphrasePolicy
import kotlinx.coroutines.launch

/** Spaces dashboard: quota meter, space creation and the per-space cards. */
@Composable
fun VaultsScreen(controller: RsyncController, state: AppState) {
    val scope = rememberCoroutineScope()
    var newName by remember { mutableStateOf("") }
    var newPassphrase by remember { mutableStateOf("") }
    var passphrases by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var spaceQuery by remember { mutableStateOf("") }
    var spaceFilter by remember { mutableStateOf(VaultStatusFilter.ALL) }
    var spaceSort by remember { mutableStateOf(VaultSortOrder.NAME_ASC) }
    var sortMenuExpanded by remember { mutableStateOf(false) }
    val openVaultIds = remember(state.openVaults) { state.openVaults.map { it.id }.toSet() }
    val filteredVaults = remember(state.vaults, openVaultIds, spaceQuery, spaceFilter, spaceSort) {
        filterAndSortVaults(state.vaults, openVaultIds, spaceQuery, spaceFilter, spaceSort)
    }
    val usage = remember(state.vaults) {
        Triple(
            state.vaults.sumOf { it.currentBytes },
            state.vaults.sumOf { it.historyBytes },
            state.vaults.sumOf { it.reclaimingBytes }
        )
    }
    // Silent + debounced in the controller: tab switches must not lock the UI.
    LaunchedEffect(Unit) { controller.refreshVaults(silent = true) }
    // Prune passphrases of deleted vaults; clear everything on dispose so
    // secrets never outlive this screen's composition.
    LaunchedEffect(state.vaults.map { it.id }) {
        val ids = state.vaults.map { it.id }.toSet()
        passphrases = passphrases.filterKeys { it in ids }
    }
    DisposableEffect(Unit) {
        onDispose {
            newPassphrase = ""
            passphrases = emptyMap()
        }
    }

    state.pendingRecoveryKey?.let { pending ->
        RecoveryKeyDialog(pending = pending, onAcknowledge = controller::acknowledgeRecoveryKey)
    }

    // Whole page is one LazyColumn (no nested scrolling): quota, create
    // form, headers and vault cards are items of the same list.
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(AppTheme.spacing.lg)
    ) {
        item(key = "quota") {
            ElevatedCard(
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.medium,
                colors = CardDefaults.elevatedCardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow
                )
            ) {
                Column(Modifier.padding(AppTheme.spacing.lg)) {
                    SectionHeader(title = t("total_capacity"))
                    Spacer(Modifier.height(AppTheme.spacing.md))
                    UsageMeter(
                        usedBytes = state.totalUsedBytes,
                        quotaBytes = state.quotaBytes,
                        currentBytes = usage.first,
                        historyBytes = usage.second,
                        reclaimingBytes = usage.third,
                        labels = Triple(t("current"), t("history"), t("reclaiming"))
                    )
                }
            }
        }
        item(key = "create") {
            AppCard {
                SectionHeader(title = t("create_new"), subtitle = t("envelope_note"))
                Spacer(Modifier.height(AppTheme.spacing.md))
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    if (maxWidth >= 620.dp) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(AppTheme.spacing.md),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            AppTextField(
                                value = newName,
                                onValueChange = { newName = it },
                                label = t("space_name"),
                                modifier = Modifier.weight(1f),
                                leadingIcon = Icons.Rounded.Folder,
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next)
                            )
                            AppTextField(
                                value = newPassphrase,
                                onValueChange = { newPassphrase = it },
                                label = t("e2ee_passphrase"),
                                modifier = Modifier.weight(1f),
                                leadingIcon = Icons.Rounded.Key,
                                visualTransformation = PasswordVisualTransformation(),
                                keyboardOptions = KeyboardOptions(
                                    keyboardType = KeyboardType.Password,
                                    imeAction = ImeAction.Done
                                )
                            )
                            Button(
                                onClick = {
                                    val submittedName = newName
                                    val submittedPassphrase = newPassphrase
                                    newPassphrase = ""
                                    scope.launch {
                                        controller.createVault(submittedName, submittedPassphrase)
                                    }
                                },
                                enabled = !state.busy,
                                shape = MaterialTheme.shapes.small,
                                modifier = Modifier.height(48.dp)
                            ) {
                                Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(AppTheme.spacing.xs))
                                Text(t("create_space"), style = MaterialTheme.typography.labelLarge)
                            }
                        }
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(AppTheme.spacing.md)) {
                            AppTextField(
                                value = newName,
                                onValueChange = { newName = it },
                                label = t("space_name"),
                                modifier = Modifier.fillMaxWidth(),
                                leadingIcon = Icons.Rounded.Folder,
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next)
                            )
                            AppTextField(
                                value = newPassphrase,
                                onValueChange = { newPassphrase = it },
                                label = t("e2ee_passphrase"),
                                modifier = Modifier.fillMaxWidth(),
                                leadingIcon = Icons.Rounded.Key,
                                visualTransformation = PasswordVisualTransformation(),
                                keyboardOptions = KeyboardOptions(
                                    keyboardType = KeyboardType.Password,
                                    imeAction = ImeAction.Done
                                )
                            )
                            Button(
                                onClick = {
                                    val submittedName = newName
                                    val submittedPassphrase = newPassphrase
                                    newPassphrase = ""
                                    scope.launch {
                                        controller.createVault(submittedName, submittedPassphrase)
                                    }
                                },
                                enabled = !state.busy,
                                shape = MaterialTheme.shapes.small,
                                modifier = Modifier.fillMaxWidth().height(48.dp)
                            ) {
                                Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(AppTheme.spacing.xs))
                                Text(t("create_space"), style = MaterialTheme.typography.labelLarge)
                            }
                        }
                    }
                }
                if (newPassphrase.isNotEmpty() &&
                    !PassphrasePolicy.assess(newPassphrase).acceptableForNew
                ) {
                    Spacer(Modifier.height(AppTheme.spacing.sm))
                    Text(
                        t("passphrase_weak_hint"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        }
        item(key = "spaces-header") {
            SectionHeader(
                title = t("my_spaces"),
                action = {
                    FilledTonalButton(
                        onClick = { scope.launch { controller.refreshVaults() } },
                        enabled = !state.busy,
                        shape = MaterialTheme.shapes.small,
                        contentPadding = PaddingValues(horizontal = AppTheme.spacing.md, vertical = AppTheme.spacing.xs)
                    ) {
                        Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(AppTheme.spacing.xs))
                        Text(t("refresh"), style = MaterialTheme.typography.labelMedium)
                    }
                }
            )
        }
        if (state.vaults.size > 1) {
            item(key = "spaces-filter") {
                Column(verticalArrangement = Arrangement.spacedBy(AppTheme.spacing.sm)) {
                    AppTextField(
                        value = spaceQuery,
                        onValueChange = { spaceQuery = it },
                        label = t("spaces_search_hint"),
                        modifier = Modifier.fillMaxWidth(),
                        leadingIcon = Icons.Rounded.Search,
                        trailingIcon = if (spaceQuery.isNotEmpty()) {
                            {
                                IconButton(onClick = { spaceQuery = "" }) {
                                    Icon(
                                        Icons.Rounded.Close,
                                        contentDescription = t("clear_search"),
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        } else {
                            null
                        }
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(AppTheme.spacing.sm),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        val chips = listOf(
                            VaultStatusFilter.ALL to t("filter_all"),
                            VaultStatusFilter.OPEN to t("spaces_filter_open"),
                            VaultStatusFilter.CLOSED to t("spaces_filter_closed")
                        )
                        chips.forEach { (mode, label) ->
                            FilterChip(
                                selected = spaceFilter == mode,
                                onClick = { spaceFilter = mode },
                                label = { Text(label, style = MaterialTheme.typography.labelMedium) }
                            )
                        }
                        Box {
                            val sortOptions = listOf(
                                VaultSortOrder.NAME_ASC to t("sort_name_asc"),
                                VaultSortOrder.USED_DESC to t("spaces_sort_used_desc"),
                                VaultSortOrder.FILES_DESC to t("spaces_sort_files_desc")
                            )
                            val currentSortLabel = sortOptions.first { it.first == spaceSort }.second
                            AssistChip(
                                onClick = { sortMenuExpanded = true },
                                label = { Text(currentSortLabel, style = MaterialTheme.typography.labelMedium) },
                                leadingIcon = {
                                    Icon(
                                        Icons.Rounded.SwapVert,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            )
                            DropdownMenu(
                                expanded = sortMenuExpanded,
                                onDismissRequest = { sortMenuExpanded = false }
                            ) {
                                sortOptions.forEach { (order, label) ->
                                    DropdownMenuItem(
                                        text = { Text(label) },
                                        trailingIcon = if (spaceSort == order) {
                                            {
                                                Icon(
                                                    Icons.Rounded.Check,
                                                    contentDescription = null,
                                                    modifier = Modifier.size(16.dp)
                                                )
                                            }
                                        } else {
                                            null
                                        },
                                        onClick = {
                                            spaceSort = order
                                            sortMenuExpanded = false
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
        if (state.vaults.isEmpty()) {
            item(key = "spaces-empty") {
                AppCard {
                    EmptyStateView(
                        icon = Icons.Rounded.Workspaces,
                        title = t("my_spaces"),
                        message = t("no_spaces")
                    )
                }
            }
        } else if (filteredVaults.isEmpty()) {
            item(key = "spaces-filter-empty") {
                AppCard {
                    EmptyStateView(
                        icon = Icons.Rounded.Search,
                        title = t("no_matching_spaces"),
                        message = spaceQuery.ifBlank { t("no_spaces") },
                        actionLabel = t("reset_filter"),
                        onAction = {
                            spaceQuery = ""
                            spaceFilter = VaultStatusFilter.ALL
                        }
                    )
                }
            }
        }

        items(filteredVaults, key = { it.id }) { vault ->
            VaultCard(
                vault = vault,
                state = state,
                passphrase = passphrases[vault.id] ?: "",
                onPassphraseChange = { value ->
                    passphrases = if (value.isEmpty()) passphrases - vault.id
                    else passphrases + (vault.id to value)
                },
                controller = controller
            )
        }

        if (state.audit.isNotEmpty()) {
            item(key = "audit") {
                AppCard(contentPadding = PaddingValues(AppTheme.spacing.lg)) {
                    SectionHeader(title = t("audit"))
                    Spacer(Modifier.height(AppTheme.spacing.sm))
                    state.audit.take(8).forEach { line ->
                        Text(
                            line,
                            style = monoStyle(11.sp),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}
