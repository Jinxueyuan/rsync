package com.rsync.app

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rsync.shared.app.AppPhase
import com.rsync.shared.app.AppState
import com.rsync.shared.app.RsyncController
import com.rsync.shared.app.createAppController
import com.rsync.shared.platformName
import com.rsync.shared.protocol.SessionDto
import com.rsync.shared.protocol.VaultDto
import kotlinx.coroutines.launch

private val BgColor = Color(0xFF0F1720)
private val PanelColor = Color(0xFF17222E)
private val PanelAlt = Color(0xFF1E2D3D)
private val Accent = Color(0xFF4DD0A8)
private val AccentSoft = Color(0xFF2A6F5C)
private val TextMain = Color(0xFFE8F0F7)
private val TextDim = Color(0xFF9AB0C2)
private val Warn = Color(0xFFF2C94C)
private val Danger = Color(0xFFEB5757)

@Composable
fun App() {
    val controller = remember { createAppController() }
    LaunchedEffect(Unit) { controller.initialize() }
    val state by controller.state.collectAsState()
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = Accent,
            onPrimary = Color.Black,
            secondary = AccentSoft,
            background = BgColor,
            surface = PanelColor,
            onSurface = TextMain,
            error = Danger
        )
    ) {
        Surface(modifier = Modifier.fillMaxSize(), color = BgColor) {
            CompositionLocalProvider(LocalLang provides state.language) {
                when (state.phase) {
                    AppPhase.LOADING -> LoadingScreen()
                    AppPhase.AUTH -> AuthScreen(controller, state)
                    AppPhase.VAULTS, AppPhase.SYNC -> MainShell(controller, state)
                }
            }
        }
    }
}

@Composable
private fun LoadingScreen() {
    Column(
        modifier = Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        CircularProgressIndicator(color = Accent)
        Spacer(Modifier.height(16.dp))
        Text(t("initializing"), color = TextDim)
    }
}

@Composable
private fun ErrorBanner(state: AppState, controller: RsyncController) {
    val error = state.error ?: return
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(Color(0xFF3B1E22), RoundedCornerShape(8.dp))
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(error, color = Color(0xFFFF8A8A), modifier = Modifier.weight(1f), fontSize = 13.sp)
        TextButton(onClick = { controller.clearError() }) { Text(t("cancel")) }
    }
}

@Composable
private fun AuthScreen(controller: RsyncController, state: AppState) {
    val scope = rememberCoroutineScope()
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var deviceName by remember { mutableStateOf("rsync desktop") }
    var turnstile by remember { mutableStateOf("dev-bypass") }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Spacer(Modifier.height(40.dp))
        Text("rsync", fontSize = 42.sp, fontWeight = FontWeight.Bold, color = Accent)
        Text(t("subtitle"), color = TextDim, fontSize = 14.sp)
        Spacer(Modifier.height(10.dp))
        TextButton(
            onClick = { controller.setLanguage(if (state.language == "zh") "en" else "zh") }
        ) { Text(if (state.language == "zh") "EN" else "中文", color = TextDim) }
        Spacer(Modifier.height(28.dp))
        Card(
            modifier = Modifier.widthIn(max = 520.dp).fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = PanelColor),
            shape = RoundedCornerShape(16.dp)
        ) {
            Column(Modifier.padding(24.dp)) {
                Text(t("server_addr"), color = TextDim, fontSize = 12.sp)
                OutlinedTextField(
                    value = state.baseUrl,
                    onValueChange = { controller.setBaseUrl(it) },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    enabled = !state.busy
                )
                Spacer(Modifier.height(12.dp))
                Text(t("email"), color = TextDim, fontSize = 12.sp)
                OutlinedTextField(
                    value = email,
                    onValueChange = { email = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    enabled = !state.busy
                )
                Spacer(Modifier.height(12.dp))
                Text(t("password"), color = TextDim, fontSize = 12.sp)
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    enabled = !state.busy,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password)
                )
                Spacer(Modifier.height(12.dp))
                Text(t("device_name"), color = TextDim, fontSize = 12.sp)
                OutlinedTextField(
                    value = deviceName,
                    onValueChange = { deviceName = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    enabled = !state.busy
                )
                Spacer(Modifier.height(12.dp))
                Text(t("turnstile"), color = TextDim, fontSize = 12.sp)
                OutlinedTextField(
                    value = turnstile,
                    onValueChange = { turnstile = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    enabled = !state.busy
                )
                Spacer(Modifier.height(16.dp))
                state.error?.let { err ->
                    Text(err, color = Color(0xFFFF8A8A), fontSize = 13.sp)
                    Spacer(Modifier.height(8.dp))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button(
                        onClick = { scope.launch { controller.login(email, password, turnstile, deviceName) } },
                        enabled = !state.busy,
                        modifier = Modifier.weight(1f)
                    ) { Text(t("login")) }
                    OutlinedButton(
                        onClick = { scope.launch { controller.register(email, password, turnstile, deviceName) } },
                        enabled = !state.busy,
                        modifier = Modifier.weight(1f)
                    ) { Text(t("register")) }
                }
                if (state.busy) {
                    Spacer(Modifier.height(12.dp))
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), color = Accent)
                }
                Spacer(Modifier.height(12.dp))
                Text(t("auth_note"), color = TextDim, fontSize = 11.sp)
            }
        }
    }
}

@Composable
private fun MainShell(controller: RsyncController, state: AppState) {
    val scope = rememberCoroutineScope()
    val isDesktop = platformName() == "windows"
    // Default to the Sync tab while a vault is open, otherwise show Spaces.
    var tab by remember(state.phase) { mutableStateOf(if (state.phase == AppPhase.SYNC) 0 else 1) }
    val tabs = listOf(t("nav_sync"), t("nav_spaces"), t("nav_devices"), t("nav_settings"))
    val content: @Composable () -> Unit = {
        when (tab) {
            0 -> SyncContent(controller, state)
            1 -> VaultsContent(controller, state)
            2 -> SessionsContent(controller, state)
            else -> SettingsContent(controller, state)
        }
    }
    if (isDesktop) {
        Row(Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier
                    .width(150.dp)
                    .fillMaxHeight()
                    .background(PanelColor)
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text("rsync", color = Accent, fontSize = 24.sp, fontWeight = FontWeight.Bold)
                Text(state.email, color = TextDim, fontSize = 11.sp)
                Spacer(Modifier.height(12.dp))
                tabs.forEachIndexed { index, label ->
                    val selected = tab == index
                    Button(
                        onClick = { tab = index },
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (selected) Accent else PanelAlt,
                            contentColor = if (selected) Color.Black else TextMain
                        )
                    ) { Text(label) }
                }
                Spacer(Modifier.weight(1f))
            }
            Column(Modifier.weight(1f).fillMaxHeight().padding(18.dp)) {
                ErrorBanner(state, controller)
                content()
            }
        }
    } else {
        Column(Modifier.fillMaxSize()) {
            Column(Modifier.weight(1f).fillMaxWidth().padding(14.dp)) {
                ErrorBanner(state, controller)
                content()
            }
            Row(
                modifier = Modifier.fillMaxWidth().background(PanelColor).padding(6.dp),
                horizontalArrangement = Arrangement.SpaceEvenly
            ) {
                tabs.forEachIndexed { index, label ->
                    val selected = tab == index
                    TextButton(onClick = { tab = index }) {
                        Text(label, color = if (selected) Accent else TextDim, fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal)
                    }
                }
            }
        }
    }
}

private fun formatBytes(bytes: Long): String {
    val kb = 1024L
    val mb = kb * 1024
    val gb = mb * 1024
    return when {
        bytes >= gb -> "${bytes / gb}.${(bytes % gb) * 10 / gb} GB"
        bytes >= mb -> "${bytes / mb}.${(bytes % mb) * 10 / mb} MB"
        bytes >= kb -> "${bytes / kb}.${(bytes % kb) * 10 / kb} KB"
        else -> "$bytes B"
    }
}

@Composable
private fun VaultsContent(controller: RsyncController, state: AppState) {
    val scope = rememberCoroutineScope()
    var newName by remember { mutableStateOf("") }
    var newPassphrase by remember { mutableStateOf("") }
    var passphrases by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    LaunchedEffect(Unit) { controller.refreshVaults() }
    val fraction = if (state.quotaBytes > 0) (state.totalUsedBytes.toFloat() / state.quotaBytes.toFloat()).coerceIn(0f, 1f) else 0f
    val usageColor = when {
        fraction >= 0.95f -> Danger
        fraction >= 0.80f -> Warn
        else -> Accent
    }
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        state.recoveryKey?.let { recovery ->
            val clipboard = LocalClipboardManager.current
            var copied by remember { mutableStateOf(false) }
            Card(
                colors = CardDefaults.cardColors(containerColor = Color(0xFF3A3018)),
                shape = RoundedCornerShape(12.dp)
            ) {
                Column(Modifier.padding(16.dp)) {
                    Text(t("recovery_title"), color = Warn, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(6.dp))
                    Text(recovery, color = TextMain, fontFamily = FontFamily.Monospace, fontSize = 15.sp)
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = {
                            clipboard.setText(AnnotatedString(recovery))
                            copied = true
                        }) { Text(if (copied) t("copied") else t("copy"), color = Accent) }
                        TextButton(onClick = { controller.dismissRecoveryKey() }) { Text(t("ive_backed_up")) }
                    }
                }
            }
        }

        Card(colors = CardDefaults.cardColors(containerColor = PanelColor), shape = RoundedCornerShape(14.dp)) {
            Column(Modifier.padding(18.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(t("total_capacity"), color = TextMain, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                    Spacer(Modifier.weight(1f))
                    Text("${formatBytes(state.totalUsedBytes)} / ${formatBytes(state.quotaBytes)}", color = TextDim, fontSize = 12.sp)
                }
                Spacer(Modifier.height(10.dp))
                LinearProgressIndicator(
                    progress = { fraction },
                    modifier = Modifier.fillMaxWidth().height(10.dp),
                    color = usageColor,
                    trackColor = PanelAlt
                )
                Spacer(Modifier.height(8.dp))
                Row {
                    Text(t("current") + " " + formatBytes(state.vaults.sumOf { it.currentBytes }), color = TextDim, fontSize = 11.sp)
                    Spacer(Modifier.width(14.dp))
                    Text(t("history") + " " + formatBytes(state.vaults.sumOf { it.historyBytes }), color = TextDim, fontSize = 11.sp)
                    Spacer(Modifier.width(14.dp))
                    Text(t("reclaiming") + " " + formatBytes(state.vaults.sumOf { it.reclaimingBytes }), color = TextDim, fontSize = 11.sp)
                }
            }
        }

        Card(colors = CardDefaults.cardColors(containerColor = PanelColor), shape = RoundedCornerShape(14.dp)) {
            Column(Modifier.padding(18.dp)) {
                Text(t("create_new"), color = TextMain, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                Spacer(Modifier.height(4.dp))
                Text(t("envelope_note"), color = TextDim, fontSize = 12.sp)
                Spacer(Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = newName,
                        onValueChange = { newName = it },
                        label = { Text(t("space_name")) },
                        modifier = Modifier.weight(1f),
                        singleLine = true
                    )
                    OutlinedTextField(
                        value = newPassphrase,
                        onValueChange = { newPassphrase = it },
                        label = { Text(t("e2ee_passphrase")) },
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation()
                    )
                    Button(
                        onClick = {
                            scope.launch {
                                controller.createVault(newName, newPassphrase)
                                newPassphrase = ""
                            }
                        },
                        enabled = !state.busy
                    ) { Text(t("create_space")) }
                }
            }
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(t("my_spaces"), color = TextMain, fontWeight = FontWeight.Bold, fontSize = 16.sp)
            Spacer(Modifier.weight(1f))
            TextButton(onClick = { scope.launch { controller.refreshVaults() } }) { Text(t("refresh")) }
        }

        if (state.vaults.isEmpty()) {
            Text(t("no_spaces"), color = TextDim, fontSize = 13.sp)
        }
        state.vaults.forEach { vault ->
            VaultCard(
                vault = vault,
                state = state,
                passphrase = passphrases[vault.id] ?: "",
                onPassphraseChange = { passphrases = passphrases + (vault.id to it) },
                controller = controller
            )
        }

        if (state.audit.isNotEmpty()) {
            Card(colors = CardDefaults.cardColors(containerColor = PanelColor), shape = RoundedCornerShape(14.dp)) {
                Column(Modifier.padding(14.dp)) {
                    Text(t("audit"), color = TextDim, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                    Spacer(Modifier.height(6.dp))
                    state.audit.take(8).forEach { line ->
                        Text("• $line", color = TextDim, fontSize = 11.sp)
                    }
                }
            }
        }
    }
}

@Composable
private fun VaultCard(
    vault: VaultDto,
    state: AppState,
    passphrase: String,
    onPassphraseChange: (String) -> Unit,
    controller: RsyncController
) {
    val scope = rememberCoroutineScope()
    var retention by remember(vault.id, vault.retentionDays) { mutableStateOf(vault.retentionDays.toString()) }
    var maxVersions by remember(vault.id, vault.maxVersions) { mutableStateOf(vault.maxVersions.toString()) }
    val unlocked = vault.id in state.unlockedVaultIds
    val syncing = vault.id in state.openVaults.map { it.id }
    var renaming by remember(vault.id) { mutableStateOf(false) }
    var nameDraft by remember(vault.id) { mutableStateOf(vault.name) }
    Card(colors = CardDefaults.cardColors(containerColor = PanelColor), shape = RoundedCornerShape(14.dp)) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (renaming) {
                    OutlinedTextField(
                        value = nameDraft,
                        onValueChange = { nameDraft = it },
                        label = { Text(t("new_name")) },
                        modifier = Modifier.weight(1f),
                        singleLine = true
                    )
                    TextButton(onClick = { renaming = false; nameDraft = vault.name }) { Text(t("cancel")) }
                    Button(
                        onClick = {
                            renaming = false
                            scope.launch { controller.renameVault(vault, nameDraft) }
                        },
                        enabled = !state.busy && nameDraft.isNotBlank()
                    ) { Text(t("save")) }
                } else {
                    Column(Modifier.weight(1f)) {
                        Text(vault.name, color = TextMain, fontWeight = FontWeight.Bold, fontSize = 17.sp)
                        Text(
                            t("vault_meta", vault.id, vault.keyVersion, vault.fileCount, vault.versionCount),
                            color = TextDim, fontSize = 11.sp
                        )
                    }
                    if (syncing) {
                        Text(t("syncing_badge"), color = Accent, fontSize = 11.sp)
                    }
                    if (unlocked) {
                        Text(t("key_saved"), color = Accent, fontSize = 11.sp)
                    }
                    TextButton(onClick = { renaming = true; nameDraft = vault.name }) { Text(t("rename"), fontSize = 11.sp) }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Text(t("current") + " " + formatBytes(vault.currentBytes), color = TextDim, fontSize = 12.sp)
                Text(t("history") + " " + formatBytes(vault.historyBytes), color = TextDim, fontSize = 12.sp)
                Text(t("reclaiming") + " " + formatBytes(vault.reclaimingBytes), color = TextDim, fontSize = 12.sp)
                Text(t("total") + " " + formatBytes(vault.usedBytes), color = TextMain, fontSize = 12.sp)
            }
            Text(
                t("retention_line", vault.retentionDays, vault.maxVersions) + " · " +
                    (vault.lastSyncedAt?.let { t("last_synced", it) } ?: t("not_synced_yet")),
                color = TextDim, fontSize = 11.sp
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (unlocked || syncing) {
                    Button(
                        onClick = {
                            scope.launch {
                                if (syncing) controller.setActiveVault(vault.id)
                                else controller.openWithStoredKey(vault)
                            }
                        },
                        enabled = !state.busy
                    ) { Text(if (syncing) t("view_sync") else t("open_sync")) }
                } else {
                    OutlinedTextField(
                        value = passphrase,
                        onValueChange = onPassphraseChange,
                        label = { Text(t("e2ee_passphrase")) },
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation()
                    )
                    Button(
                        onClick = {
                            scope.launch {
                                if (syncing) controller.setActiveVault(vault.id)
                                else controller.unlockAndOpen(vault, passphrase)
                            }
                        },
                        enabled = !state.busy
                    ) { Text(if (syncing) t("view_sync") else t("unlock_open")) }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(t("policy"), color = TextDim, fontSize = 11.sp)
                OutlinedTextField(
                    value = retention,
                    onValueChange = { retention = it.filter { c -> c.isDigit() } },
                    label = { Text(t("retention_days")) },
                    modifier = Modifier.width(110.dp),
                    singleLine = true
                )
                OutlinedTextField(
                    value = maxVersions,
                    onValueChange = { maxVersions = it.filter { c -> c.isDigit() } },
                    label = { Text(t("max_versions")) },
                    modifier = Modifier.width(110.dp),
                    singleLine = true
                )
                TextButton(
                    onClick = {
                        scope.launch {
                            val r = retention.toIntOrNull() ?: return@launch
                            val m = maxVersions.toIntOrNull() ?: return@launch
                            controller.updatePolicy(vault, r, m)
                        }
                    },
                    enabled = !state.busy
                ) { Text(t("save_policy")) }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = { scope.launch { controller.purgeHistory(vault, "all_history", dryRun = true) } },
                    enabled = !state.busy
                ) { Text(t("estimate_purge")) }
                OutlinedButton(
                    onClick = { scope.launch { controller.purgeHistory(vault, "all_history", dryRun = false) } },
                    enabled = !state.busy
                ) { Text(t("purge_history")) }
                OutlinedButton(
                    onClick = { scope.launch { controller.purgeHistory(vault, "deleted_only", dryRun = false) } },
                    enabled = !state.busy
                ) { Text(t("purge_history")) }
                Spacer(Modifier.weight(1f))
                TextButton(
                    onClick = { scope.launch { controller.deleteVault(vault) } },
                    enabled = !state.busy
                ) { Text(t("delete_space"), color = Danger) }
            }
        }
    }
}

@Composable
private fun SyncContent(controller: RsyncController, state: AppState) {
    val scope = rememberCoroutineScope()
    val activeId = state.activeVaultId ?: state.selectedVault?.id
    val vault = state.selectedVault
    val activeStatus = activeId?.let { state.syncStatuses[it] } ?: state.syncStatus
    val vaultFiles = state.files.filter { it.vaultId == activeId }
    var folder by remember(state.activeVaultId, state.folderPath) { mutableStateOf(state.folderPath) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        // Storage usage meter.
        val fraction = if (state.quotaBytes > 0) (state.totalUsedBytes.toFloat() / state.quotaBytes.toFloat()).coerceIn(0f, 1f) else 0f
        val usageColor = when {
            fraction >= 0.95f -> Danger
            fraction >= 0.80f -> Warn
            else -> Accent
        }
        Card(colors = CardDefaults.cardColors(containerColor = PanelColor), shape = RoundedCornerShape(14.dp)) {
            Column(Modifier.padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(t("total_capacity"), color = TextMain, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                    Spacer(Modifier.weight(1f))
                    Text("${formatBytes(state.totalUsedBytes)} / ${formatBytes(state.quotaBytes)}", color = TextDim, fontSize = 12.sp)
                }
                Spacer(Modifier.height(8.dp))
                LinearProgressIndicator(
                    progress = { fraction },
                    modifier = Modifier.fillMaxWidth().height(8.dp),
                    color = usageColor,
                    trackColor = PanelAlt
                )
                Spacer(Modifier.height(6.dp))
                Row {
                    Text(t("current") + " " + formatBytes(state.vaults.sumOf { it.currentBytes }), color = TextDim, fontSize = 11.sp)
                    Spacer(Modifier.width(12.dp))
                    Text(t("history") + " " + formatBytes(state.vaults.sumOf { it.historyBytes }), color = TextDim, fontSize = 11.sp)
                    Spacer(Modifier.width(12.dp))
                    Text(t("reclaiming") + " " + formatBytes(state.vaults.sumOf { it.reclaimingBytes }), color = TextDim, fontSize = 11.sp)
                }
            }
        }

        // Open spaces with a sync on/off switch.
        Card(colors = CardDefaults.cardColors(containerColor = PanelColor), shape = RoundedCornerShape(14.dp)) {
            Column(Modifier.padding(16.dp)) {
                Text(t("syncing_spaces"), color = TextMain, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                Spacer(Modifier.height(8.dp))
                if (state.openVaults.isEmpty()) {
                    Text(t("no_syncing"), color = TextDim, fontSize = 12.sp)
                }
                state.openVaults.forEach { open ->
                    val status = state.syncStatuses[open.id] ?: ""
                    val stopped = status == "stopped"
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(open.name, color = TextMain, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                            Text(
                                if (stopped) t("sync_off") else status.ifEmpty { t("sync_on") },
                                color = if (stopped) TextDim else Accent,
                                fontSize = 11.sp
                            )
                        }
                        Switch(
                            checked = !stopped,
                            onCheckedChange = { checked ->
                                if (checked) scope.launch { controller.retryVault(open.id) }
                                else controller.stopVault(open.id)
                            },
                            enabled = !state.busy,
                            colors = SwitchDefaults.colors(
                                checkedTrackColor = Accent,
                                uncheckedTrackColor = PanelAlt
                            )
                        )
                    }
                }
            }
        }

        // Active vault detail.
        if (activeId != null && vault != null) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(vault.name, color = TextMain, fontWeight = FontWeight.Bold, fontSize = 20.sp)
                Text(t("device_status", state.deviceId, activeStatus), color = TextDim, fontSize = 12.sp)
            }
            OutlinedButton(onClick = { controller.stopVault(activeId) }) { Text(t("stop")) }
            Spacer(Modifier.width(8.dp))
            Button(
                onClick = { scope.launch { controller.retryVault(activeId) } },
                enabled = !state.busy
            ) { Text(t("resync")) }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = folder,
                onValueChange = { folder = it },
                label = { Text(t("sync_root")) },
                modifier = Modifier.weight(1f),
                singleLine = true
            )
            OutlinedButton(
                onClick = { scope.launch { controller.changeFolder(activeId, folder) } },
                enabled = !state.busy
            ) { Text(t("change_dir")) }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Card(
                modifier = Modifier.weight(2f),
                colors = CardDefaults.cardColors(containerColor = PanelColor),
                shape = RoundedCornerShape(14.dp)
            ) {
                Column(Modifier.padding(14.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(t("files_n", vaultFiles.count { !it.deleted }), color = TextMain, fontWeight = FontWeight.Bold)
                        Spacer(Modifier.weight(1f))
                        Text(t("trash_n", vaultFiles.count { it.deleted }), color = TextDim, fontSize = 11.sp)
                    }
                    Spacer(Modifier.height(8.dp))
                    if (vaultFiles.isEmpty()) {
                        Text(t("empty_dir"), color = TextDim, fontSize = 12.sp)
                    } else {
                        LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp)) {
                            items(vaultFiles, key = { it.fileId }) { entry ->
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            entry.path,
                                            color = if (entry.deleted) TextDim else TextMain,
                                            fontSize = 13.sp
                                        )
                                        Text(
                                            "rev ${entry.revision} · ${formatBytes(entry.sizeBytes)} · ${entry.fileId}",
                                            color = TextDim, fontSize = 10.sp
                                        )
                                    }
                                    if (entry.deleted) {
                                        Text(t("deleted"), color = Danger, fontSize = 11.sp)
                                    } else {
                                        Text(t("synced"), color = Accent, fontSize = 11.sp)
                                    }
                                }
                                Divider(color = PanelAlt)
                            }
                        }
                    }
                }
            }
            Card(
                modifier = Modifier.weight(1f),
                colors = CardDefaults.cardColors(containerColor = PanelColor),
                shape = RoundedCornerShape(14.dp)
            ) {
                Column(Modifier.padding(14.dp)) {
                    Text(t("live_events"), color = TextMain, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(8.dp))
                    if (state.events.isEmpty()) {
                        Text(t("waiting_events"), color = TextDim, fontSize = 12.sp)
                    } else {
                        Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                            state.events.take(30).forEach { event ->
                                Text("• $event", color = TextDim, fontSize = 11.sp, modifier = Modifier.padding(vertical = 2.dp))
                            }
                        }
                    }
                }
            }
        }
        }
    }
}

@Composable
private fun SettingsContent(controller: RsyncController, state: AppState) {
    val scope = rememberCoroutineScope()
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Text(t("settings_title"), color = TextMain, fontWeight = FontWeight.Bold, fontSize = 18.sp)

        Card(colors = CardDefaults.cardColors(containerColor = PanelColor), shape = RoundedCornerShape(14.dp)) {
            Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(t("language"), color = TextMain, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(
                        onClick = { controller.setLanguage("zh") },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (state.language == "zh") Accent else PanelAlt,
                            contentColor = if (state.language == "zh") Color.Black else TextMain
                        )
                    ) { Text(t("lang_zh")) }
                    Button(
                        onClick = { controller.setLanguage("en") },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (state.language == "en") Accent else PanelAlt,
                            contentColor = if (state.language == "en") Color.Black else TextMain
                        )
                    ) { Text(t("lang_en")) }
                }
            }
        }

        Card(colors = CardDefaults.cardColors(containerColor = PanelColor), shape = RoundedCornerShape(14.dp)) {
            Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(t("settings_info"), color = TextMain, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                Text(t("current_account", state.email), color = TextDim, fontSize = 12.sp)
                Text(t("settings_device", state.deviceId), color = TextDim, fontSize = 12.sp)
                Text(t("settings_server", state.baseUrl), color = TextDim, fontSize = 12.sp)
                Text(t("settings_version"), color = TextDim, fontSize = 12.sp)
            }
        }

        TextButton(onClick = { scope.launch { controller.logout() } }) { Text(t("logout"), color = Danger) }
    }
}

@Composable
private fun SessionsContent(controller: RsyncController, state: AppState) {
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) { controller.loadSessions() }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(t("sessions_title"), color = TextMain, fontWeight = FontWeight.Bold, fontSize = 18.sp)
            Spacer(Modifier.weight(1f))
            TextButton(onClick = { scope.launch { controller.loadSessions() } }) { Text(t("refresh")) }
        }
        Text(t("current_account", state.email), color = TextDim, fontSize = 12.sp)
        if (state.sessions.isEmpty()) {
            Text(t("no_sessions"), color = TextDim, fontSize = 12.sp)
        }
        state.sessions.forEach { session -> SessionRow(session, controller, state) }
    }
}

@Composable
private fun SessionRow(session: SessionDto, controller: RsyncController, state: AppState) {
    val scope = rememberCoroutineScope()
    Card(colors = CardDefaults.cardColors(containerColor = PanelColor), shape = RoundedCornerShape(12.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(session.deviceName, color = TextMain, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.width(8.dp))
                    Text(session.platform, color = Accent, fontSize = 11.sp)
                    if (session.isCurrent) {
                        Spacer(Modifier.width(8.dp))
                        Text(t("current_device"), color = Color(0xFF8AB4F8), fontSize = 11.sp)
                    }
                }
                Text(
                    "${session.id} · 最近活跃 ${session.lastActiveAt}",
                    color = TextDim, fontSize = 11.sp
                )
            }
            if (!session.isCurrent) {
                OutlinedButton(
                    onClick = { scope.launch { controller.revokeSession(session.id) } },
                    enabled = !state.busy
                ) { Text(t("revoke"), color = Danger) }
            }
        }
    }
}
