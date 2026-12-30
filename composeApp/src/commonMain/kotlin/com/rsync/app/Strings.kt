package com.rsync.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf

/**
 * Minimal i18n dictionary. Templates use {0},{1},... placeholders formatted by [tr].
 * The active language is provided via [LocalLang] at the app root so text updates
 * trigger recomposition when the user switches language.
 */
object L10n {
    val languages = listOf("zh", "en")

    private val zh = mapOf(
        "nav_sync" to "同步",
        "nav_spaces" to "空间",
        "nav_devices" to "设备",
        "nav_settings" to "设置",
        "subtitle" to "零知识端到端加密 · 跨设备实时文件同步",
        "server_addr" to "服务端地址",
        "email" to "邮箱",
        "password" to "登录密码（至少 12 位）",
        "device_name" to "设备名称",
        "turnstile" to "Turnstile Token（本地开发可留空）",
        "login" to "登录",
        "register" to "注册",
        "auth_note" to "账号密码仅用于服务端认证；文件内容、路径与密钥始终在本机加密后上传。",
        "initializing" to "正在初始化 rsync…",
        "total_capacity" to "总容量水位",
        "current" to "当前",
        "history" to "历史",
        "reclaiming" to "回收中",
        "total" to "总计",
        "my_spaces" to "我的空间",
        "create_new" to "新建加密空间",
        "envelope_note" to "VaultKey 与密钥信封在本地生成，服务端只保存密文信封。",
        "space_name" to "空间名称",
        "e2ee_passphrase" to "E2EE 主口令",
        "create_space" to "创建空间",
        "refresh" to "刷新",
        "no_spaces" to "还没有空间，请在任意终端创建首个加密空间。",
        "key_saved" to "已保存密钥",
        "open_sync" to "打开同步",
        "view_sync" to "查看同步",
        "unlock_open" to "解锁并打开",
        "syncing_badge" to "● 同步中",
        "policy" to "策略",
        "retention_days" to "保留天数",
        "max_versions" to "最大版本",
        "save_policy" to "保存策略",
        "estimate_purge" to "预估清理历史",
        "purge_history" to "清理历史",
        "delete_space" to "删除空间",
        "rename" to "重命名",
        "new_name" to "新名称",
        "save" to "保存",
        "cancel" to "取消",
        "syncing_spaces" to "正在同步的空间",
        "no_syncing" to "没有正在同步的空间。在「空间」页打开一个。",
        "sync_on" to "同步中",
        "sync_off" to "已停止",
        "stop" to "停止",
        "resync" to "重新同步",
        "sync_root" to "本地同步根目录",
        "change_dir" to "切换目录",
        "files_n" to "已同步文件 ({0})",
        "trash_n" to "回收站 ({0})",
        "empty_dir" to "目录为空，把文件放入同步目录即可自动加密上传。",
        "live_events" to "实时事件",
        "waiting_events" to "等待文件变更…",
        "deleted" to "已删除",
        "synced" to "已加密同步",
        "audit" to "操作记录",
        "recovery_title" to "恢复密钥（请离线妥善备份，服务端无法找回）",
        "copy" to "复制",
        "copied" to "已复制",
        "ive_backed_up" to "我已备份",
        "sessions_title" to "设备会话",
        "current_account" to "当前账号：{0}",
        "no_sessions" to "暂无其他活跃会话。",
        "session_meta" to "{0} · 最近活跃 {1}",
        "revoke" to "吊销会话",
        "current_device" to "当前设备",
        "logout" to "退出登录",
        "logout_short" to "退出",
        "retention_line" to "保留 {0} 天 · 最多 {1} 个历史版本",
        "not_synced_yet" to "尚未同步",
        "last_synced" to "最近同步 {0}",
        "vault_meta" to "{0} · key v{1} · {2} 个文件 / {3} 个版本",
        "device_status" to "设备 {0} · {1}",
        "language" to "界面语言"
        , "lang_zh" to "中文"
        , "lang_en" to "English"
        , "settings_title" to "设置"
        , "settings_info" to "应用信息"
        , "settings_device" to "设备 ID：{0}"
        , "settings_server" to "服务端：{0}"
        , "settings_version" to "rsync 1.0.0 · 零知识端到端加密"
    )

    private val en = mapOf(
        "nav_sync" to "Sync",
        "nav_spaces" to "Spaces",
        "nav_devices" to "Devices",
        "nav_settings" to "Settings",
        "subtitle" to "Zero-knowledge E2EE · realtime cross-device sync",
        "server_addr" to "Server address",
        "email" to "Email",
        "password" to "Login password (min 12 chars)",
        "device_name" to "Device name",
        "turnstile" to "Turnstile token (leave as dev-bypass locally)",
        "login" to "Sign in",
        "register" to "Register",
        "auth_note" to "Credentials are only used for server authentication; file contents, paths and keys are always encrypted locally before upload.",
        "initializing" to "Initializing rsync…",
        "total_capacity" to "Storage usage",
        "current" to "Current",
        "history" to "History",
        "reclaiming" to "Recycling",
        "total" to "Total",
        "my_spaces" to "My spaces",
        "create_new" to "New encrypted space",
        "envelope_note" to "The vault key and envelope are generated locally; the server only stores ciphertext envelopes.",
        "space_name" to "Space name",
        "e2ee_passphrase" to "E2EE master passphrase",
        "create_space" to "Create space",
        "refresh" to "Refresh",
        "no_spaces" to "No spaces yet. Create your first encrypted space from any client.",
        "key_saved" to "Key stored",
        "open_sync" to "Open sync",
        "view_sync" to "View sync",
        "unlock_open" to "Unlock and open",
        "syncing_badge" to "● Syncing",
        "policy" to "Policy",
        "retention_days" to "Retention days",
        "max_versions" to "Max versions",
        "save_policy" to "Save policy",
        "estimate_purge" to "Estimate purge",
        "purge_history" to "Purge history",
        "delete_space" to "Delete space",
        "rename" to "Rename",
        "new_name" to "New name",
        "save" to "Save",
        "cancel" to "Cancel",
        "syncing_spaces" to "Syncing spaces",
        "no_syncing" to "No spaces syncing. Open one from the Spaces tab.",
        "sync_on" to "Syncing",
        "sync_off" to "Stopped",
        "stop" to "Stop",
        "resync" to "Resync",
        "sync_root" to "Local sync root",
        "change_dir" to "Change folder",
        "files_n" to "Synced files ({0})",
        "trash_n" to "Trash ({0})",
        "empty_dir" to "Folder is empty. Drop files in to encrypt and upload automatically.",
        "live_events" to "Realtime events",
        "waiting_events" to "Waiting for changes…",
        "deleted" to "Deleted",
        "synced" to "Encrypted & synced",
        "audit" to "Activity log",
        "recovery_title" to "Recovery key (store offline; the server cannot recover it)",
        "copy" to "Copy",
        "copied" to "Copied",
        "ive_backed_up" to "I've saved it",
        "sessions_title" to "Device sessions",
        "current_account" to "Current account: {0}",
        "no_sessions" to "No other active sessions.",
        "session_meta" to "{0} · last active {1}",
        "revoke" to "Revoke",
        "current_device" to "Current device",
        "logout" to "Sign out",
        "logout_short" to "Exit",
        "retention_line" to "Keep {0} days · up to {1} versions",
        "not_synced_yet" to "not synced yet",
        "last_synced" to "last synced {0}",
        "vault_meta" to "{0} · key v{1} · {2} files / {3} versions",
        "device_status" to "Device {0} · {1}",
        "language" to "Language"
        , "lang_zh" to "中文"
        , "lang_en" to "English"
        , "settings_title" to "Settings"
        , "settings_info" to "Application info"
        , "settings_device" to "Device ID: {0}"
        , "settings_server" to "Server: {0}"
        , "settings_version" to "rsync 1.0.0 · zero-knowledge E2EE"
    )

    private val all = mapOf("zh" to zh, "en" to en)

    fun tr(lang: String, key: String, vararg args: Any?): String {
        val tpl = all[lang]?.get(key) ?: zh[key] ?: key
        if (args.isEmpty()) return tpl
        var out = tpl
        args.forEachIndexed { i, a -> out = out.replace("{$i}", a?.toString() ?: "") }
        return out
    }
}

val LocalLang = staticCompositionLocalOf { "zh" }

@Composable
fun t(key: String, vararg args: Any?): String = L10n.tr(LocalLang.current, key, *args)
