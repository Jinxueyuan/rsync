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
            when (state.phase) {
                AppPhase.LOADING -> LoadingScreen()
                AppPhase.AUTH -> AuthScreen(controller, state)
                AppPhase.VAULTS, AppPhase.SYNC -> MainShell(controller, state)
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
        Text("正在初始化 rsync…", color = TextDim)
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
        TextButton(onClick = { controller.clearError() }) { Text("关闭") }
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
        Text("零知识端到端加密 · 跨设备实时文件同步", color = TextDim, fontSize = 14.sp)
        Spacer(Modifier.height(28.dp))
        Card(
            modifier = Modifier.widthIn(max = 520.dp).fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = PanelColor),
            shape = RoundedCornerShape(16.dp)
        ) {
            Column(Modifier.padding(24.dp)) {
                Text("服务端地址", color = TextDim, fontSize = 12.sp)
                OutlinedTextField(
                    value = state.baseUrl,
                    onValueChange = { controller.setBaseUrl(it) },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    enabled = !state.busy
                )
                Spacer(Modifier.height(12.dp))
                Text("邮箱", color = TextDim, fontSize = 12.sp)
                OutlinedTextField(
                    value = email,
                    onValueChange = { email = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    enabled = !state.busy
                )
                Spacer(Modifier.height(12.dp))
                Text("登录密码（至少 12 位）", color = TextDim, fontSize = 12.sp)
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
                Text("设备名称", color = TextDim, fontSize = 12.sp)
                OutlinedTextField(
                    value = deviceName,
                    onValueChange = { deviceName = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    enabled = !state.busy
                )
                Spacer(Modifier.height(12.dp))
                Text("Turnstile Token（本地开发可留空）", color = TextDim, fontSize = 12.sp)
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
                    ) { Text("登录") }
                    OutlinedButton(
                        onClick = { scope.launch { controller.register(email, password, turnstile, deviceName) } },
                        enabled = !state.busy,
                        modifier = Modifier.weight(1f)
                    ) { Text("注册") }
                }
                if (state.busy) {
                    Spacer(Modifier.height(12.dp))
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), color = Accent)
                }
                Spacer(Modifier.height(12.dp))
                Text(
                    "账号密码仅用于服务端认证；文件内容、路径与密钥始终在本机加密后上传。",
                    color = TextDim, fontSize = 11.sp
                )
            }
        }
    }
}

@Composable
private fun MainShell(controller: RsyncController, state: AppState) {
    val scope = rememberCoroutineScope()
    val isDesktop = platformName() == "windows"
    var tab by remember { mutableStateOf(0) }
    val tabs = listOf("同步", "Vaults", "设备")
    if (state.phase == AppPhase.VAULTS && tab == 0) {
        // In the vault list phase the first tab shows the vault dashboard.
    }
    val content: @Composable () -> Unit = {
        when (tab) {
            0 -> if (state.phase == AppPhase.SYNC) SyncContent(controller, state) else VaultsContent(controller, state)
            1 -> VaultsContent(controller, state)
            else -> SessionsContent(controller, state)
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
                TextButton(onClick = { scope.launch { controller.logout() } }) { Text("退出登录", color = Danger) }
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
                TextButton(onClick = { scope.launch { controller.logout() } }) { Text("退出", color = Danger) }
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
    var newName by remember { mutableStateOf("个人笔记") }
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
            Card(
                colors = CardDefaults.cardColors(containerColor = Color(0xFF3A3018)),
                shape = RoundedCornerShape(12.dp)
            ) {
                Column(Modifier.padding(16.dp)) {
                    Text("恢复密钥（请离线妥善备份，服务端无法找回）", color = Warn, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(6.dp))
                    Text(recovery, color = TextMain, fontFamily = FontFamily.Monospace, fontSize = 15.sp)
                    Spacer(Modifier.height(8.dp))
                    TextButton(onClick = { controller.dismissRecoveryKey() }) { Text("我已备份") }
                }
            }
        }

        Card(colors = CardDefaults.cardColors(containerColor = PanelColor), shape = RoundedCornerShape(14.dp)) {
            Column(Modifier.padding(18.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("总容量水位", color = TextMain, fontWeight = FontWeight.Bold, fontSize = 16.sp)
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
                    Text("当前 ${formatBytes(state.vaults.sumOf { it.currentBytes })}", color = TextDim, fontSize = 11.sp)
                    Spacer(Modifier.width(14.dp))
                    Text("历史 ${formatBytes(state.vaults.sumOf { it.historyBytes })}", color = TextDim, fontSize = 11.sp)
                    Spacer(Modifier.width(14.dp))
                    Text("回收中 ${formatBytes(state.vaults.sumOf { it.reclaimingBytes })}", color = TextDim, fontSize = 11.sp)
                }
            }
        }

        Card(colors = CardDefaults.cardColors(containerColor = PanelColor), shape = RoundedCornerShape(14.dp)) {
            Column(Modifier.padding(18.dp)) {
                Text("新建加密 Vault", color = TextMain, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                Spacer(Modifier.height(4.dp))
                Text("VaultKey 与密钥信封在本地生成，服务端只保存密文信封。", color = TextDim, fontSize = 12.sp)
                Spacer(Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = newName,
                        onValueChange = { newName = it },
                        label = { Text("Vault 名称") },
                        modifier = Modifier.weight(1f),
                        singleLine = true
                    )
                    OutlinedTextField(
                        value = newPassphrase,
                        onValueChange = { newPassphrase = it },
                        label = { Text("E2EE 主口令") },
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
                    ) { Text("创建 Vault") }
                }
            }
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("我的 Vault", color = TextMain, fontWeight = FontWeight.Bold, fontSize = 16.sp)
            Spacer(Modifier.weight(1f))
            TextButton(onClick = { scope.launch { controller.refreshVaults() } }) { Text("刷新") }
        }

        if (state.vaults.isEmpty()) {
            Text("还没有 Vault，请在 KMP 终端创建首个加密 Vault。", color = TextDim, fontSize = 13.sp)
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
                    Text("操作记录", color = TextDim, fontWeight = FontWeight.Bold, fontSize = 12.sp)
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
    Card(colors = CardDefaults.cardColors(containerColor = PanelColor), shape = RoundedCornerShape(14.dp)) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(vault.name, color = TextMain, fontWeight = FontWeight.Bold, fontSize = 17.sp)
                    Text(
                        "${vault.id} · key v${vault.keyVersion} · ${vault.fileCount} 文件 / ${vault.versionCount} 版本",
                        color = TextDim, fontSize = 11.sp
                    )
                }
                if (vault.id in state.openVaults.map { it.id }) {
                    Text("● 同步中", color = Accent, fontSize = 11.sp)
                }
                if (unlocked) {
                    Text("已保存密钥", color = Accent, fontSize = 11.sp)
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Text("当前 ${formatBytes(vault.currentBytes)}", color = TextDim, fontSize = 12.sp)
                Text("历史 ${formatBytes(vault.historyBytes)}", color = TextDim, fontSize = 12.sp)
                Text("回收中 ${formatBytes(vault.reclaimingBytes)}", color = TextDim, fontSize = 12.sp)
                Text("总计 ${formatBytes(vault.usedBytes)}", color = TextMain, fontSize = 12.sp)
            }
            Text(
                "保留 ${vault.retentionDays} 天 · 最多 ${vault.maxVersions} 个历史版本" +
                    (vault.lastSyncedAt?.let { " · 最近同步 $it" } ?: " · 尚未同步"),
                color = TextDim, fontSize = 11.sp
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (unlocked) {
                    Button(
                        onClick = { scope.launch { controller.openWithStoredKey(vault) } },
                        enabled = !state.busy
                    ) { Text("打开同步") }
                } else {
                    OutlinedTextField(
                        value = passphrase,
                        onValueChange = onPassphraseChange,
                        label = { Text("E2EE 主口令") },
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation()
                    )
                    Button(
                        onClick = {
                            scope.launch {
                                if (vault.id in state.openVaults.map { it.id }) {
                                    controller.setActiveVault(vault.id)
                                } else {
                                    controller.unlockAndOpen(vault, passphrase)
                                }
                            }
                        },
                        enabled = !state.busy
                    ) { Text(if (vault.id in state.openVaults.map { it.id }) "查看同步" else "解锁并打开") }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("策略", color = TextDim, fontSize = 11.sp)
                OutlinedTextField(
                    value = retention,
                    onValueChange = { retention = it.filter { c -> c.isDigit() } },
                    label = { Text("保留天数") },
                    modifier = Modifier.width(110.dp),
                    singleLine = true
                )
                OutlinedTextField(
                    value = maxVersions,
                    onValueChange = { maxVersions = it.filter { c -> c.isDigit() } },
                    label = { Text("最大版本") },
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
                ) { Text("保存策略") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = { scope.launch { controller.purgeHistory(vault, "all_history", dryRun = true) } },
                    enabled = !state.busy
                ) { Text("预估清理历史") }
                OutlinedButton(
                    onClick = { scope.launch { controller.purgeHistory(vault, "all_history", dryRun = false) } },
                    enabled = !state.busy
                ) { Text("清理历史") }
                OutlinedButton(
                    onClick = { scope.launch { controller.purgeHistory(vault, "deleted_only", dryRun = false) } },
                    enabled = !state.busy
                ) { Text("清空回收站") }
                Spacer(Modifier.weight(1f))
                TextButton(
                    onClick = { scope.launch { controller.deleteVault(vault) } },
                    enabled = !state.busy
                ) { Text("删除 Vault", color = Danger) }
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
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (state.openVaults.size > 1) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                state.openVaults.forEach { open ->
                    val selected = open.id == activeId
                    Button(
                        onClick = { controller.setActiveVault(open.id) },
                        enabled = true,
                        colors = if (selected) ButtonDefaults.buttonColors(containerColor = Accent)
                                 else ButtonDefaults.buttonColors(containerColor = PanelColor),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)
                    ) {
                        Text(
                            open.name + if ((state.syncStatuses[open.id] ?: "") != "stopped") " ●" else "",
                            color = if (selected) Color(0xFF08121F) else TextDim,
                            fontSize = 12.sp
                        )
                    }
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(vault?.name ?: "同步", color = TextMain, fontWeight = FontWeight.Bold, fontSize = 20.sp)
                Text("设备 ${state.deviceId} · $activeStatus", color = TextDim, fontSize = 12.sp)
            }
            OutlinedButton(onClick = { activeId?.let { controller.stopVault(it) } }) { Text("停止") }
            Spacer(Modifier.width(8.dp))
            Button(
                onClick = { activeId?.let { id -> scope.launch { controller.retryVault(id) } } },
                enabled = !state.busy && activeId != null
            ) { Text("重新同步") }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = folder,
                onValueChange = { folder = it },
                label = { Text("本地同步根目录") },
                modifier = Modifier.weight(1f),
                singleLine = true
            )
            OutlinedButton(
                onClick = {
                    activeId?.let { id -> scope.launch { controller.changeFolder(id, folder) } }
                },
                enabled = !state.busy && activeId != null
            ) { Text("切换目录") }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Card(
                modifier = Modifier.weight(2f),
                colors = CardDefaults.cardColors(containerColor = PanelColor),
                shape = RoundedCornerShape(14.dp)
            ) {
                Column(Modifier.padding(14.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("已同步文件 (${vaultFiles.count { !it.deleted }})", color = TextMain, fontWeight = FontWeight.Bold)
                        Spacer(Modifier.weight(1f))
                        Text("回收站 (${vaultFiles.count { it.deleted }})", color = TextDim, fontSize = 11.sp)
                    }
                    Spacer(Modifier.height(8.dp))
                    if (vaultFiles.isEmpty()) {
                        Text("目录为空，把文件放入同步目录即可自动加密上传。", color = TextDim, fontSize = 12.sp)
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
                                        Text("已删除", color = Danger, fontSize = 11.sp)
                                    } else {
                                        Text("已加密同步", color = Accent, fontSize = 11.sp)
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
                    Text("实时事件", color = TextMain, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(8.dp))
                    if (state.events.isEmpty()) {
                        Text("等待文件变更…", color = TextDim, fontSize = 12.sp)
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

@Composable
private fun SessionsContent(controller: RsyncController, state: AppState) {
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) { controller.loadSessions() }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("设备会话", color = TextMain, fontWeight = FontWeight.Bold, fontSize = 18.sp)
            Spacer(Modifier.weight(1f))
            TextButton(onClick = { scope.launch { controller.loadSessions() } }) { Text("刷新") }
        }
        Text("当前账号：${state.email}", color = TextDim, fontSize = 12.sp)
        if (state.sessions.isEmpty()) {
            Text("暂无其他活跃会话。", color = TextDim, fontSize = 12.sp)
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
                        Text("当前设备", color = Color(0xFF8AB4F8), fontSize = 11.sp)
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
                ) { Text("吊销会话", color = Danger) }
            }
        }
    }
}
