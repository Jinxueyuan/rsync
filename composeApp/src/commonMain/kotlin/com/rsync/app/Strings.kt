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
        "server_addr_hint" to "远程服务器必须使用 https://；仅本机 127.0.0.1 / localhost / [::1] 可使用 http://",
        "server_url_https_required" to "远程服务器必须使用 https://，http:// 仅限本机地址",
        "server_url_invalid" to "服务端地址不合法，请填写如 https://example.com 的完整地址",
        "email" to "邮箱",
        "password" to "登录密码（至少 12 位）",
        "device_name" to "设备名称",
        "turnstile" to "Turnstile Token",
        "turnstile_hint" to "请填写服务端 Turnstile 验证 Token，留空无法登录或注册。",
        "offline_banner" to "当前离线：无法连接服务器，登录状态已保留。",
        "retry" to "重试连接",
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
        "envelope_note" to "VaultKey 与密钥信封在本地生成，服务端只保存密文信封。创建后会生成恢复密钥，忘记主口令可用它恢复，请离线保存。",
        "passphrase_weak_hint" to "主口令偏弱：建议至少 12 位、不要与账号密码相同，离线猜测会先试常见口令。",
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
        "sync_off" to "已停止",
        "sync_root" to "本地同步根目录",
        "change_dir" to "切换目录",
        "files_n" to "已同步文件 ({0})",
        "trash_n" to "回收站 ({0})",
        "empty_dir" to "目录为空，把文件放入同步目录即可自动加密上传。",
        "waiting_events" to "等待文件变更…",
        "deleted" to "已删除",
        "synced" to "已加密同步",
        "audit" to "操作记录",
        "sessions_title" to "设备会话",
        "current_account" to "当前账号：{0}",
        "no_sessions" to "暂无其他活跃会话。",
        "session_meta" to "{0} · 最近活跃 {1}",
        "revoke" to "吊销会话",
        "current_device" to "当前设备",
        "logout" to "退出登录",
        "retention_line" to "保留 {0} 天 · 最多 {1} 个历史版本",
        "not_synced_yet" to "尚未同步",
        "last_synced" to "最近同步 {0}",
        "vault_meta" to "{0} · key v{1} · {2} 个文件 / {3} 个版本",
        "language" to "界面语言"
        , "lang_zh" to "中文"
        , "lang_en" to "English"
        , "settings_info" to "应用信息"
        , "settings_device" to "设备 ID：{0}"
        , "settings_server" to "服务端：{0}"
        , "settings_version" to "rsync ${AppVersion.NAME} · 零知识端到端加密"
        , "show_password" to "显示密码"
        , "hide_password" to "隐藏密码"
        , "no_active_vault_title" to "还没有打开同步空间"
        , "no_active_vault_desc" to "在「空间」页解锁并打开一个加密空间，这里会显示文件与实时事件。"
        , "open_a_space" to "去打开空间"
        , "files_title" to "已同步文件"
        , "full_resync" to "全量校准"
        , "skipped_changes_banner" to "检测到 {0} 条远端变更被跳过，可能与云端存在差异，建议点击「全量校准」重新对齐。"
        , "events_title" to "实时事件"
        , "policy_section" to "策略与清理"
        , "expand" to "展开"
        , "collapse" to "收起"
        , "purge_deleted_only" to "清空回收站"
        , "confirm" to "确认"
        , "confirm_delete_title" to "删除加密空间"
        , "confirm_delete_message" to "「{0}」及其全部加密版本将被永久删除，此操作无法撤销。"
        , "confirm_purge_title" to "清理历史版本"
        , "confirm_purge_message" to "将永久清理「{0}」的历史版本，仅保留当前版本。"
        , "confirm_revoke_title" to "吊销设备会话"
        , "confirm_revoke_message" to "「{0}」将立即退出登录，需要重新认证才能继续同步。"
        , "confirm_logout_title" to "退出登录"
        , "confirm_logout_message" to "所有正在同步的空间都会停止，本机已保存的 Vault 密钥将被清除，下次打开空间需输入主口令。"
        , "lock_vaults" to "锁定全部空间"
        , "confirm_lock_title" to "锁定全部空间"
        , "confirm_lock_message" to "所有同步将停止，本机已保存的 Vault 密钥将被清除；登录状态保留，重新打开空间需输入主口令。"
        , "time_just_now" to "刚刚"
        , "time_minutes_ago" to "{0} 分钟前"
        , "time_hours_ago" to "{0} 小时前"
        , "time_days_ago" to "{0} 天前"
        , "sync_status_idle" to "等待变更"
        , "vpn_note" to "端到端加密已启用"
        , "status_preparing" to "准备中"
        , "status_connecting" to "连接中"
        , "status_connected" to "已连接"
        , "status_synced" to "实时同步中"
        , "status_started" to "已启动"
        , "status_uploaded" to "已上传 {0}"
        , "status_downloaded" to "已下载 {0}"
        , "status_deleted" to "已删除 {0}"
        , "status_merged" to "已合并 {0}"
        , "status_conflict" to "冲突：{0}"
        , "status_failed" to "失败：{0}"
        , "no_files_title" to "暂无文件"
        , "no_events_title" to "暂无事件"
        , "viewing" to "当前查看"
        , "status_delete_conflict" to "删除冲突：{0}"
        , "status_scan_delete_aborted" to "已暂停删除同步（本地目录异常）"
        , "status_root_missing" to "本地同步目录不存在，同步已暂停"
        , "status_root_unreadable" to "本地同步目录不可读，同步已暂停"
        , "status_renamed" to "已重命名 {0}"
        , "status_already_started" to "已在同步中"
        , "status_saf_synced" to "SAF 目录已同步（{0} 项变更）"
        , "status_saf_conflict" to "SAF 冲突，已保留冲突副本：{0}"
        , "status_saf_permission_lost" to "SAF 目录权限已失效"
        , "status_saf_unavailable" to "SAF 目录不可用"
        , "status_saf_mass_delete_guard" to "SAF 大批删除保护已触发，本轮同步已中止"
        , "status_quota_exceeded" to "存储配额不足，已暂停上传"
        , "status_rate_limited" to "请求过于频繁，稍后自动重试"
        , "status_upload_paused" to "上传已暂停：{0}"
        , "status_delete_paused" to "删除已暂停：{0}"
        , "status_full_resync" to "正在全量重新同步"
        , "status_session_revoked" to "登录会话已被吊销"
        , "status_vault_deleted" to "空间已被删除"
        , "status_symlink_skipped" to "已跳过符号链接：{0}"
        , "status_path_normalized" to "文件名已规范化：{0}"
        , "status_change_skipped" to "已跳过无法应用的变更"
        , "status_missing_blobs_repair" to "正在补传缺失数据块：{0}"
        , "status_path_collision" to "路径冲突：{0}"
        , "status_generic_failed" to "同步失败，稍后自动重试"
        , "dismiss" to "关闭"
        , "err_generic" to "操作失败，请稍后重试"
        , "err_init_failed" to "初始化失败，请重试"
        , "err_offline" to "无法连接服务器，登录状态已保留，可稍后重试"
        , "err_server_changed" to "服务器地址已变更，已清除旧服务器的登录状态，请重新登录"
        , "err_session_expired" to "登录已过期，请重新登录"
        , "err_turnstile_required" to "请填写 Turnstile Token"
        , "err_turnstile_failed" to "人机验证未通过，请重新完成验证后再试（{0}）"
        , "err_controller_closed" to "应用正在关闭，请重新打开"
        , "err_passphrase_too_short" to "主口令至少 8 位"
        , "err_not_logged_in" to "尚未登录，请先登录"
        , "err_need_passphrase" to "需要输入主口令解锁"
        , "err_unlock_failed" to "主口令不正确，或密钥信封已损坏"
        , "err_secure_store" to "本机安全存储不可用或已损坏，凭据未被修改；请检查后重试"
        , "err_name_empty" to "名称不能为空"
        , "err_vault_not_found" to "空间不存在或已被删除，请刷新"
        , "err_vault_not_open" to "该空间未在同步中"
        , "err_folder_empty" to "同步目录不能为空"
        , "err_folder_not_absolute" to "请填写绝对路径：{0}"
        , "err_folder_not_directory" to "该路径不是目录：{0}"
        , "err_folder_unsafe" to "该目录不安全（系统目录、主目录或应用数据目录），不能用作同步根目录：{0}"
        , "err_folder_overlaps_vault" to "该目录与空间「{0}」的同步目录重叠或嵌套，请换一个目录"
        , "err_folder_create_failed" to "无法创建同步目录：{0}"
        , "err_folder_not_writable" to "同步目录不可写：{0}"
        , "err_warn_scan_delete" to "「{0}」已暂停删除同步：本地目录异常（可能未挂载或选错目录），未向云端传播删除"
        , "err_warn_root_missing" to "「{0}」本地同步目录不存在，同步已暂停，请检查目录后重试"
        , "err_warn_root_unreadable" to "「{0}」本地同步目录不可读，同步已暂停，请检查权限后重试"
        , "err_auth_failed" to "登录状态无效或无权限，请重新登录（{0}）"
        , "err_not_found" to "请求的资源不存在（{0}）"
        , "err_conflict" to "操作与服务器当前状态冲突，请刷新后重试（{0}）"
        , "err_rate_limited" to "请求过于频繁，请稍后再试（{0}）"
        , "err_quota_exceeded" to "存储配额不足，已暂停上传，请清理历史版本后重试（{0}）"
        , "err_vault_deleted" to "空间已被删除，已停止同步（{0}）"
        , "err_server" to "服务器暂时不可用，请稍后重试（{0}）"
        , "err_network" to "网络连接失败，请检查网络与服务器地址（{0}）"
        , "err_network_timeout" to "网络连接超时，请检查网络后重试（{0}）"
        , "status_network_timeout" to "网络连接超时，稍后自动重试"
        , "status_network_error" to "网络连接失败，稍后自动重试"
        , "err_bad_request" to "请求不被服务器接受，请检查填写内容（{0}）"
        , "err_api" to "服务器返回错误（{0}）"
        , "recovery_key_title" to "保存恢复密钥"
        , "recovery_key_note" to "这是该空间的恢复密钥。忘记主口令时可用它恢复并重置主口令。请离线保存，任何人拿到它都能解开该空间。"
        , "recovery_not_enrolled" to "警告：服务器未保存恢复信封（服务端版本不支持），此恢复密钥无效。升级服务端后请在空间页补登恢复密钥。"
        , "recovery_saved_confirm" to "我已离线保存恢复密钥"
        , "copy" to "复制"
        , "copied" to "已复制"
        , "recover_with_key" to "用恢复密钥恢复"
        , "recovery_key_input" to "恢复密钥"
        , "new_passphrase" to "新主口令"
        , "old_passphrase" to "当前主口令"
        , "change_passphrase" to "修改主口令"
        , "enroll_recovery" to "补登/更换恢复密钥"
        , "key_section" to "密钥与恢复"
        , "has_recovery" to "已设置恢复密钥"
        , "no_recovery" to "未设置恢复密钥"
        , "require_passphrase_start" to "每次启动需输入主口令"
        , "require_passphrase_start_note" to "开启后不在本机保存 Vault 密钥，每次启动打开空间都要输入主口令；已保存的密钥会被清除。"
        , "turnstile_browser" to "在浏览器打开服务器登录页完成验证"
        , "turnstile_paste_hint" to "桌面端无法内嵌 Turnstile 验证。请在浏览器完成验证后把 Token 粘贴到上方。"
        , "turnstile_loading" to "正在获取服务器验证配置…"
        , "turnstile_widget_hint" to "请完成上方的人机验证后登录或注册。"
        , "turnstile_verified" to "人机验证已完成。"
        , "turnstile_no_site_key" to "服务器未提供 Turnstile site key，无法内嵌人机验证。这不代表验证已关闭：本地旁路部署可直接提交；若生产部署仍强制校验，提交会被拒绝，届时请展开「高级」手动填写 Token。"
        , "turnstile_config_failed" to "未能获取服务器验证配置（离线或旧版服务端），请手动填写 Token。"
        , "turnstile_advanced" to "高级：手动填写 Token"
        , "auth_verification_required" to "注册成功，请查收验证邮件并点击链接，验证后再登录。"
        , "err_email_not_verified" to "邮箱尚未验证，请先点击验证邮件中的链接再登录。"
        , "err_recovery_not_supported" to "服务器不支持恢复信封，请升级服务端"
        , "err_recovery_verify_failed" to "恢复密钥校验失败：密钥不正确或信封已损坏"
        , "err_key_envelope_upgrade_unsupported" to "服务器不支持密钥信封升级，仍使用旧版信封"
        , "err_key_envelope_upgrade_failed" to "密钥信封升级失败，下次解锁会自动重试"
        , "err_recovery_enroll_needs_passphrase" to "该空间仍是旧版信封，补登恢复密钥需先输入主口令解锁升级"
        , "err_no_recovery_envelope" to "该空间未设置恢复密钥，无法用恢复密钥恢复"
        , "err_key_envelope_rollback" to "检测到密钥信封回滚，已拒绝；请确认服务器未被篡改"
        , "err_user_id_missing" to "无法确定账号 ID，请重新登录"
        , "trash_title" to "回收站"
        , "trash_empty_desc" to "回收站为空。已删除文件会保留在这里，可恢复或彻底清空。"
        , "trash_deleted_at" to "删除于 {0} · {1}"
        , "trash_restore" to "恢复"
        , "trash_restore_rename" to "改名恢复"
        , "trash_restore_rename_note" to "填写新的完整路径（含文件夹）后恢复，适用于原路径已被现有文件占用的情况。"
        , "trash_new_path" to "新路径（如 文件夹/文件名.txt）"
        , "trash_path_undecryptable" to "（路径无法解密）"
        , "trash_load_more" to "加载更多"
        , "trash_refresh" to "刷新回收站"
        , "trash_empty_confirm_title" to "清空回收站"
        , "trash_empty_confirm_message" to "「{0}」回收站中的全部文件及其全部历史版本将被永久删除，无法恢复。"
        , "trash_step_up_retry" to "重试清空回收站"
        , "err_step_up_required" to "该敏感操作需要验证账号登录密码（step-up）。验证通过后可直接重试，无需重新登录。"
        , "err_step_up_invalid_password" to "账号登录密码不正确，请重新输入"
        , "err_step_up_password_required" to "请输入账号登录密码"
        , "step_up_title" to "验证账号密码"
        , "step_up_message" to "此敏感操作需要验证当前账号的登录密码（不是空间 E2EE 主口令）。验证通过后约 10 分钟内可直接重试操作。"
        , "step_up_password_label" to "账号登录密码"
        , "step_up_verify" to "验证密码"
        , "step_up_success" to "密码验证已通过，可重新执行刚才的操作"
        , "err_restore_path_conflict" to "目标路径已被现有文件占用，请改名恢复（填写新路径）。"
        , "err_restore_path_invalid" to "新路径不合法：不能包含空段、.. 或冒号，段尾不能是句点或空格。"
        , "err_trash_item_gone" to "该回收站条目已不存在，请刷新回收站。"
        , "err_email_required" to "请先填写邮箱"
        , "auth_resend_verification" to "重发验证邮件"
        , "auth_forgot_password" to "忘记密码"
        , "auth_resend_sent" to "如果该邮箱已注册且尚未验证，验证邮件将发送至该邮箱，请查收（包括垃圾邮件箱）。为保护账号隐私，无论该邮箱是否存在都会显示此提示。"
        , "auth_forgot_sent" to "如果该邮箱已注册，密码重置链接将发送至该邮箱，请查收（包括垃圾邮件箱）。重置的是登录密码，不影响 E2EE 主口令与空间密钥。为保护账号隐私，无论该邮箱是否存在都会显示此提示。"
        , "auth_forgot_turnstile_hint" to "找回密码需要先完成上方人机验证（或手动填写 Token）。"
        , "registration_closed" to "该服务器未开放注册，请直接登录或联系部署者。"
        , "err_registration_closed" to "该服务器未开放注册"
        , "saf_folder_title" to "SAF 同步目录"
        , "saf_folder_none" to "尚未绑定目录，文件只同步到应用私有目录，其他应用看不到。"
        , "saf_folder_note" to "绑定后，所选目录与应用私有镜像目录双向同步，文件在本机存两份。解除绑定不会删除任何一侧的文件。"
        , "saf_pick_folder" to "选择目录"
        , "saf_folder_clear" to "解除绑定"
        , "bg_sync_title" to "后台同步"
        , "bg_sync_enable" to "后台同步"
        , "bg_sync_enable_note" to "开启后以常驻通知的前台服务在后台继续同步已解锁的空间，关掉界面也不停。"
        , "bg_boot_start" to "开机自启"
        , "bg_boot_start_note" to "设备重启后自动恢复后台同步（需先开启后台同步）。"
        , "bg_notification_permission" to "未授予通知权限，后台同步的常驻通知与暂停/立即同步按钮将不可见。"
        , "bg_notification_granted" to "通知权限已授予"
        , "bg_notification_request" to "授予"
        , "bg_battery" to "电池优化"
        , "bg_battery_note" to "未豁免电池优化时，系统或厂商省电策略可能延迟甚至杀掉后台同步。建议设为不限制。"
        , "bg_battery_ok" to "已豁免电池优化"
        , "bg_battery_open" to "去设置"
        , "bg_sync_note" to "说明：锁定全部空间或退出登录会停止后台服务（开关保留）；开启「每次启动需输入主口令」时后台无法自动打开空间。Android 15 起 dataSync 前台服务每 24 小时累计上限 6 小时，到限后系统会停止服务，下次打开应用或窗口重置后恢复。"
        , "sync_now" to "立即同步"
        , "sync_pause" to "暂停同步"
        , "sync_resume" to "继续同步"
        , "sync_paused" to "已暂停"
        , "status_sync_now" to "立即同步中"
        , "err_warn_saf" to "「{0}」SAF 目录同步出现问题，镜像仍在同步，请检查所选目录"
        , "err_warn_saf_permission_lost" to "「{0}」SAF 目录权限已失效，请在同步页重新选择目录"
        , "err_warn_saf_unavailable" to "「{0}」SAF 目录不可达（可能未挂载或已被移除），本轮未同步，未删除任何文件"
        , "err_warn_saf_mass_delete_guard" to "「{0}」SAF 目录文件大量消失，已暂停该目录同步以防误删，请确认目录无误后重试"
        , "err_warn_saf_conflict" to "「{0}」SAF 目录与同步版本冲突，已保留冲突副本，详见实时事件"
        , "theme_mode" to "外观主题"
        , "theme_system" to "跟随系统"
        , "theme_light" to "浅色"
        , "theme_dark" to "深色"
        , "dynamic_color_title" to "跟随壁纸动态取色"
        , "dynamic_color_note" to "开启后采用 Android Material You 壁纸配色；关闭则使用品牌青绿配色。"
        , "files_search_hint" to "按路径搜索文件…"
        , "filter_all" to "全部"
        , "filter_synced" to "已同步"
        , "filter_deleted" to "已删除"
        , "no_matching_files" to "没有符合筛选条件的文件"
        , "clear_search" to "清除搜索"
        , "close" to "关闭"
        , "sort_name_asc" to "按名称"
        , "sort_updated_desc" to "按最近更新"
        , "sort_size_desc" to "按大小"
        , "sort_revision_desc" to "按版本"
        , "files_showing_count" to "显示 {0} / {1} 个文件"
        , "reset_filter" to "重置筛选"
        , "file_details_title" to "文件详情"
        , "file_path_label" to "相对路径"
        , "file_status_label" to "同步状态"
        , "file_size_label" to "文件大小"
        , "file_revision_label" to "当前版本"
        , "file_updated_label" to "更新时间"
        , "file_id_label" to "文件 ID"
        , "copy_path" to "复制路径"
        , "copy_logs" to "复制日志"
        , "spaces_search_hint" to "按名称搜索空间…"
        , "spaces_filter_open" to "同步中"
        , "spaces_filter_closed" to "未打开"
        , "spaces_sort_used_desc" to "按已用空间"
        , "spaces_sort_files_desc" to "按文件数"
        , "no_matching_spaces" to "没有符合筛选条件的空间"
        , "trash_search_hint" to "按路径搜索回收站…"
        , "trash_sort_deleted_desc" to "按删除时间"
        , "trash_showing_count" to "显示 {0} / {1} 个已删文件"
        , "no_matching_trash" to "回收站中没有符合筛选条件的文件"
        , "snackbar_sync_triggered" to "已触发立即同步"
        , "snackbar_sync_paused" to "已暂停同步"
        , "snackbar_sync_resumed" to "已恢复同步"
        , "snackbar_logs_copied" to "已复制实时事件日志"
        , "snackbar_trash_restore_started" to "正在恢复文件…"
        , "shortcuts_hint" to "快捷键：Ctrl+1~4 切换页面 · Ctrl+R 立即同步"

    )

    private val en = mapOf(
        "nav_sync" to "Sync",
        "nav_spaces" to "Spaces",
        "nav_devices" to "Devices",
        "nav_settings" to "Settings",
        "subtitle" to "Zero-knowledge E2EE · realtime cross-device sync",
        "server_addr" to "Server address",
        "server_addr_hint" to "Remote servers must use https://; http:// is only allowed for 127.0.0.1 / localhost / [::1]",
        "server_url_https_required" to "Remote servers must use https://; http:// is only allowed for local addresses",
        "server_url_invalid" to "Invalid server address. Enter a full address such as https://example.com",
        "email" to "Email",
        "password" to "Login password (min 12 chars)",
        "device_name" to "Device name",
        "turnstile" to "Turnstile token",
        "turnstile_hint" to "Enter the server Turnstile verification token; sign-in and registration require it.",
        "offline_banner" to "Offline: cannot reach the server. Your session is kept.",
        "retry" to "Retry",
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
        "envelope_note" to "The vault key and envelope are generated locally; the server only stores ciphertext envelopes. A recovery key is generated on creation; store it offline to recover if you forget the passphrase.",
        "passphrase_weak_hint" to "Weak master passphrase: use at least 12 characters and do not reuse your account password; offline guessing tries common passphrases first.",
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
        "sync_off" to "Stopped",
        "sync_root" to "Local sync root",
        "change_dir" to "Change folder",
        "files_n" to "Synced files ({0})",
        "trash_n" to "Trash ({0})",
        "empty_dir" to "Folder is empty. Drop files in to encrypt and upload automatically.",
        "waiting_events" to "Waiting for changes…",
        "deleted" to "Deleted",
        "synced" to "Encrypted & synced",
        "audit" to "Activity log",
        "sessions_title" to "Device sessions",
        "current_account" to "Current account: {0}",
        "no_sessions" to "No other active sessions.",
        "session_meta" to "{0} · last active {1}",
        "revoke" to "Revoke",
        "current_device" to "Current device",
        "logout" to "Sign out",
        "retention_line" to "Keep {0} days · up to {1} versions",
        "not_synced_yet" to "not synced yet",
        "last_synced" to "last synced {0}",
        "vault_meta" to "{0} · key v{1} · {2} files / {3} versions",
        "language" to "Language"
        , "lang_zh" to "中文"
        , "lang_en" to "English"
        , "settings_info" to "Application info"
        , "settings_device" to "Device ID: {0}"
        , "settings_server" to "Server: {0}"
        , "settings_version" to "rsync ${AppVersion.NAME} · zero-knowledge E2EE"
        , "show_password" to "Show password"
        , "hide_password" to "Hide password"
        , "no_active_vault_title" to "No space is syncing yet"
        , "no_active_vault_desc" to "Unlock and open an encrypted space from the Spaces tab to see files and realtime events here."
        , "open_a_space" to "Open a space"
        , "files_title" to "Synced files"
        , "full_resync" to "Full resync"
        , "skipped_changes_banner" to "{0} remote change(s) were skipped; run Full resync to reconcile with the server snapshot."
        , "events_title" to "Realtime events"
        , "policy_section" to "Policy and cleanup"
        , "expand" to "Expand"
        , "collapse" to "Collapse"
        , "purge_deleted_only" to "Empty trash"
        , "confirm" to "Confirm"
        , "confirm_delete_title" to "Delete encrypted space"
        , "confirm_delete_message" to "\"{0}\" and all of its encrypted versions will be permanently deleted. This cannot be undone."
        , "confirm_purge_title" to "Purge history"
        , "confirm_purge_message" to "History versions of \"{0}\" will be permanently purged, keeping only current versions."
        , "confirm_revoke_title" to "Revoke device session"
        , "confirm_revoke_message" to "\"{0}\" will be signed out immediately and must re-authenticate to keep syncing."
        , "confirm_logout_title" to "Sign out"
        , "confirm_logout_message" to "All syncing spaces will stop and vault keys stored on this device will be deleted; reopening a space will require the master passphrase."
        , "lock_vaults" to "Lock all spaces"
        , "confirm_lock_title" to "Lock all spaces"
        , "confirm_lock_message" to "Sync will stop and vault keys stored on this device will be deleted. You stay signed in; reopening a space requires the master passphrase."
        , "time_just_now" to "just now"
        , "time_minutes_ago" to "{0} min ago"
        , "time_hours_ago" to "{0} h ago"
        , "time_days_ago" to "{0} d ago"
        , "sync_status_idle" to "Waiting for changes"
        , "vpn_note" to "End-to-end encryption is on"
        , "status_preparing" to "Preparing"
        , "status_connecting" to "Connecting"
        , "status_connected" to "Connected"
        , "status_synced" to "Live sync"
        , "status_started" to "Started"
        , "status_uploaded" to "Uploaded {0}"
        , "status_downloaded" to "Downloaded {0}"
        , "status_deleted" to "Deleted {0}"
        , "status_merged" to "Merged {0}"
        , "status_conflict" to "Conflict: {0}"
        , "status_failed" to "Failed: {0}"
        , "no_files_title" to "No files yet"
        , "no_events_title" to "No events yet"
        , "viewing" to "Viewing"
        , "status_delete_conflict" to "Delete conflict: {0}"
        , "status_scan_delete_aborted" to "Delete sync paused (local folder problem)"
        , "status_root_missing" to "Local sync folder missing; sync paused"
        , "status_root_unreadable" to "Local sync folder unreadable; sync paused"
        , "status_renamed" to "Renamed {0}"
        , "status_already_started" to "Already syncing"
        , "status_saf_synced" to "SAF folder synced ({0} changes)"
        , "status_saf_conflict" to "SAF conflict; conflict copy kept: {0}"
        , "status_saf_permission_lost" to "SAF folder permission lost"
        , "status_saf_unavailable" to "SAF folder unavailable"
        , "status_saf_mass_delete_guard" to "SAF mass-delete guard tripped; round aborted"
        , "status_quota_exceeded" to "Storage quota exceeded; uploads paused"
        , "status_rate_limited" to "Rate limited; will retry automatically"
        , "status_upload_paused" to "Upload paused: {0}"
        , "status_delete_paused" to "Delete paused: {0}"
        , "status_full_resync" to "Full resync in progress"
        , "status_session_revoked" to "Session revoked"
        , "status_vault_deleted" to "Space deleted"
        , "status_symlink_skipped" to "Symlink skipped: {0}"
        , "status_path_normalized" to "File name normalized: {0}"
        , "status_change_skipped" to "Skipped a change that could not be applied"
        , "status_missing_blobs_repair" to "Re-uploading missing chunks: {0}"
        , "status_path_collision" to "Path collision: {0}"
        , "status_generic_failed" to "Sync failed; will retry automatically"
        , "dismiss" to "Dismiss"
        , "err_generic" to "Something went wrong. Please try again."
        , "err_init_failed" to "Initialization failed. Please retry."
        , "err_offline" to "Cannot reach the server. Your session is kept; retry later."
        , "err_server_changed" to "Server address changed; the old server's session was cleared. Sign in again."
        , "err_session_expired" to "Session expired. Sign in again."
        , "err_turnstile_required" to "Enter the Turnstile token"
        , "err_turnstile_failed" to "Human verification failed; please complete it again and retry ({0})"
        , "err_controller_closed" to "The app is closing; reopen it"
        , "err_passphrase_too_short" to "Master passphrase must be at least 8 characters"
        , "err_not_logged_in" to "Not signed in yet"
        , "err_need_passphrase" to "Enter the master passphrase to unlock"
        , "err_unlock_failed" to "Incorrect master passphrase, or the key envelope is corrupted"
        , "err_secure_store" to "Local secure storage is unavailable or corrupted; credentials were left unchanged"
        , "err_name_empty" to "Name must not be empty"
        , "err_vault_not_found" to "Space not found or already deleted; refresh"
        , "err_vault_not_open" to "That space is not syncing"
        , "err_folder_empty" to "Sync folder must not be empty"
        , "err_folder_not_absolute" to "Enter an absolute path: {0}"
        , "err_folder_not_directory" to "That path is not a folder: {0}"
        , "err_folder_unsafe" to "Unsafe folder (system, home, or app-data directory); it cannot be a sync root: {0}"
        , "err_folder_overlaps_vault" to "That folder overlaps or nests with space \"{0}\"'s sync folder; choose another"
        , "err_folder_create_failed" to "Cannot create sync folder: {0}"
        , "err_folder_not_writable" to "Sync folder is not writable: {0}"
        , "err_warn_scan_delete" to "\"{0}\" paused delete sync: local folder problem (unmounted or wrong folder); no deletes were propagated"
        , "err_warn_root_missing" to "\"{0}\" local sync folder is missing; sync paused. Check the folder and retry"
        , "err_warn_root_unreadable" to "\"{0}\" local sync folder is unreadable; sync paused. Check permissions and retry"
        , "err_auth_failed" to "Session invalid or not authorized; sign in again ({0})"
        , "err_not_found" to "Requested resource not found ({0})"
        , "err_conflict" to "Conflicts with current server state; refresh and retry ({0})"
        , "err_rate_limited" to "Too many requests; try again later ({0})"
        , "err_quota_exceeded" to "Storage quota exceeded; uploads paused. Clean up history and retry ({0})"
        , "err_vault_deleted" to "This space was deleted; sync stopped ({0})"
        , "err_server" to "Server temporarily unavailable; retry later ({0})"
        , "err_network" to "Network connection failed; check network and server address ({0})"
        , "err_network_timeout" to "Network timed out; check your connection and retry ({0})"
        , "status_network_timeout" to "Network timed out; will retry automatically"
        , "status_network_error" to "Network connection failed; will retry automatically"
        , "err_bad_request" to "Request rejected by the server; check your input ({0})"
        , "err_api" to "Server returned an error ({0})"
        , "recovery_key_title" to "Save your recovery key"
        , "recovery_key_note" to "This is the recovery key for this space. If you forget the master passphrase you can use it to recover and reset it. Store it offline; anyone with it can unlock this space."
        , "recovery_not_enrolled" to "Warning: the server did not store the recovery envelope (unsupported server version), so this key does not work. Enroll a recovery key from the Spaces tab after upgrading the server."
        , "recovery_saved_confirm" to "I have stored the recovery key offline"
        , "copy" to "Copy"
        , "copied" to "Copied"
        , "recover_with_key" to "Recover with recovery key"
        , "recovery_key_input" to "Recovery key"
        , "new_passphrase" to "New master passphrase"
        , "old_passphrase" to "Current master passphrase"
        , "change_passphrase" to "Change master passphrase"
        , "enroll_recovery" to "Enroll/replace recovery key"
        , "key_section" to "Keys & recovery"
        , "has_recovery" to "Recovery key set"
        , "no_recovery" to "No recovery key"
        , "require_passphrase_start" to "Require master passphrase on every launch"
        , "require_passphrase_start_note" to "When on, vault keys are not stored on this device and opening a space after launch requires the master passphrase; stored keys are cleared."
        , "turnstile_browser" to "Open server sign-in page in browser to verify"
        , "turnstile_paste_hint" to "Turnstile cannot be embedded on desktop. Complete verification in the browser and paste the token above."
        , "turnstile_loading" to "Loading server verification config…"
        , "turnstile_widget_hint" to "Complete the verification above to sign in or register."
        , "turnstile_verified" to "Verification complete."
        , "turnstile_no_site_key" to "The server did not provide a Turnstile site key, so verification cannot be embedded. That does not mean verification is off: local bypass deployments accept direct sign-in, but a production deployment that still enforces Turnstile will reject it; expand Advanced to enter a token manually then."
        , "turnstile_config_failed" to "Could not load the server verification config (offline or older server); enter a token manually."
        , "turnstile_advanced" to "Advanced: enter token manually"
        , "auth_verification_required" to "Registered. Check your email and click the verification link, then sign in."
        , "err_email_not_verified" to "Email not verified yet; click the link in the verification email first."
        , "err_recovery_not_supported" to "Server does not support recovery envelopes; please upgrade the server"
        , "err_recovery_verify_failed" to "Recovery key verification failed: wrong key or damaged envelope"
        , "err_key_envelope_upgrade_unsupported" to "Server does not support key-envelope upgrade; still on the old envelope"
        , "err_key_envelope_upgrade_failed" to "Key-envelope upgrade failed; it will retry on next unlock"
        , "err_recovery_enroll_needs_passphrase" to "This space still uses the old envelope; unlock with the master passphrase first to upgrade"
        , "err_no_recovery_envelope" to "No recovery key is set for this space"
        , "err_key_envelope_rollback" to "Key-envelope rollback detected and refused; check the server"
        , "err_user_id_missing" to "Cannot determine account id; please sign in again"
        , "trash_title" to "Trash"
        , "trash_empty_desc" to "Trash is empty. Deleted files are kept here so they can be restored or permanently emptied."
        , "trash_deleted_at" to "Deleted {0} · {1}"
        , "trash_restore" to "Restore"
        , "trash_restore_rename" to "Restore as…"
        , "trash_restore_rename_note" to "Enter a new full path (including folders) to restore under, e.g. when the original path is taken by an existing file."
        , "trash_new_path" to "New path (e.g. folder/name.txt)"
        , "trash_path_undecryptable" to "(path cannot be decrypted)"
        , "trash_load_more" to "Load more"
        , "trash_refresh" to "Refresh trash"
        , "trash_empty_confirm_title" to "Empty trash"
        , "trash_empty_confirm_message" to "All files in the trash of \"{0}\" and all of their history versions will be permanently deleted. This cannot be undone."
        , "trash_step_up_retry" to "Retry emptying trash"
        , "err_step_up_required" to "This sensitive action requires verifying your account login password (step-up). Verify your password to retry without signing out."
        , "err_step_up_invalid_password" to "Incorrect account login password. Please try again."
        , "err_step_up_password_required" to "Enter your account login password"
        , "step_up_title" to "Verify account password"
        , "step_up_message" to "This sensitive action requires verifying your account login password (not your space E2EE passphrase). Verification stays valid for about 10 minutes so you can retry immediately."
        , "step_up_password_label" to "Account login password"
        , "step_up_verify" to "Verify"
        , "step_up_success" to "Password verified. You can retry your action now."
        , "err_restore_path_conflict" to "The target path is taken by an existing file. Restore under a new name instead."
        , "err_restore_path_invalid" to "Invalid new path: no empty segments, .. or colons, and segments must not end with a dot or space."
        , "err_trash_item_gone" to "That trash entry no longer exists; refresh the trash."
        , "err_email_required" to "Enter your email first"
        , "auth_resend_verification" to "Resend verification email"
        , "auth_forgot_password" to "Forgot password"
        , "auth_resend_sent" to "If that email is registered and not yet verified, a verification email will be sent to it; check your inbox and spam folder. To protect account privacy this message is shown whether or not the email exists."
        , "auth_forgot_sent" to "If that email is registered, a password reset link will be sent to it; check your inbox and spam folder. This resets only the login password, not the E2EE master passphrase or space keys. To protect account privacy this message is shown whether or not the email exists."
        , "auth_forgot_turnstile_hint" to "Password recovery requires completing the verification above (or entering a token manually) first."
        , "registration_closed" to "Registration is closed on this server. Sign in, or contact the deployer."
        , "err_registration_closed" to "Registration is closed on this server"
        , "saf_folder_title" to "SAF sync folder"
        , "saf_folder_none" to "No folder bound yet. Files sync only to the app-private directory, invisible to other apps."
        , "saf_folder_note" to "Once bound, the picked folder and the app-private mirror are kept in sync both ways, so files are stored twice on this device. Unbinding deletes nothing on either side."
        , "saf_pick_folder" to "Pick folder"
        , "saf_folder_clear" to "Unbind"
        , "bg_sync_title" to "Background sync"
        , "bg_sync_enable" to "Background sync"
        , "bg_sync_enable_note" to "Keep syncing unlocked spaces in the background via a foreground service with a persistent notification, even with the UI closed."
        , "bg_boot_start" to "Start after boot"
        , "bg_boot_start_note" to "Resume background sync automatically after the device restarts (requires background sync)."
        , "bg_notification_permission" to "Notification permission not granted: the background-sync notification and its pause / sync-now actions will be hidden."
        , "bg_notification_granted" to "Notification permission granted"
        , "bg_notification_request" to "Grant"
        , "bg_battery" to "Battery optimization"
        , "bg_battery_note" to "Without an exemption, the system or OEM power saving may delay or kill background sync. Set this app to unrestricted."
        , "bg_battery_ok" to "Exempt from battery optimization"
        , "bg_battery_open" to "Open settings"
        , "bg_sync_note" to "Notes: locking all spaces or signing out stops the background service (the toggles stay). With \"require master passphrase on every launch\" on, spaces cannot be opened in the background. Since Android 15, dataSync foreground services are capped at 6 hours per 24 hours; at the cap the system stops the service and sync resumes on next app open or after the window resets."
        , "sync_now" to "Sync now"
        , "sync_pause" to "Pause sync"
        , "sync_resume" to "Resume sync"
        , "sync_paused" to "Paused"
        , "status_sync_now" to "Syncing now"
        , "err_warn_saf" to "\"{0}\" SAF folder sync hit a problem; the mirror keeps syncing. Check the picked folder."
        , "err_warn_saf_permission_lost" to "\"{0}\" SAF folder permission was revoked; pick the folder again on the Sync tab."
        , "err_warn_saf_unavailable" to "\"{0}\" SAF folder is unreachable (unmounted or removed); this round was skipped and nothing was deleted."
        , "err_warn_saf_mass_delete_guard" to "\"{0}\" SAF folder lost most of its files; folder sync is paused to prevent accidental deletion. Verify the folder, then retry."
        , "err_warn_saf_conflict" to "\"{0}\" SAF folder conflicted with the synced version; a conflict copy was kept. See realtime events."
        , "theme_mode" to "Appearance"
        , "theme_system" to "System"
        , "theme_light" to "Light"
        , "theme_dark" to "Dark"
        , "dynamic_color_title" to "Dynamic color (Material You)"
        , "dynamic_color_note" to "Adapt colors to your Android wallpaper; turn off to use the brand teal palette."
        , "files_search_hint" to "Search files by path…"
        , "filter_all" to "All"
        , "filter_synced" to "Synced"
        , "filter_deleted" to "Deleted"
        , "no_matching_files" to "No files match the current filter"
        , "clear_search" to "Clear search"
        , "close" to "Close"
        , "sort_name_asc" to "Name"
        , "sort_updated_desc" to "Recently updated"
        , "sort_size_desc" to "Largest first"
        , "sort_revision_desc" to "Highest revision"
        , "files_showing_count" to "Showing {0} of {1} files"
        , "reset_filter" to "Reset filter"
        , "file_details_title" to "File details"
        , "file_path_label" to "Relative path"
        , "file_status_label" to "Sync status"
        , "file_size_label" to "File size"
        , "file_revision_label" to "Revision"
        , "file_updated_label" to "Last updated"
        , "file_id_label" to "File ID"
        , "copy_path" to "Copy path"
        , "copy_logs" to "Copy logs"
        , "spaces_search_hint" to "Search spaces by name…"
        , "spaces_filter_open" to "Syncing"
        , "spaces_filter_closed" to "Closed"
        , "spaces_sort_used_desc" to "Most storage used"
        , "spaces_sort_files_desc" to "Most files"
        , "no_matching_spaces" to "No spaces match the current filter"
        , "trash_search_hint" to "Search trash by path…"
        , "trash_sort_deleted_desc" to "Recently deleted"
        , "trash_showing_count" to "Showing {0} of {1} deleted files"
        , "no_matching_trash" to "No deleted files match the current filter"
        , "snackbar_sync_triggered" to "Sync triggered"
        , "snackbar_sync_paused" to "Sync paused"
        , "snackbar_sync_resumed" to "Sync resumed"
        , "snackbar_logs_copied" to "Realtime logs copied"
        , "snackbar_trash_restore_started" to "Restoring file…"
        , "shortcuts_hint" to "Shortcuts: Ctrl+1–4 switch tabs · Ctrl+R sync now"

    )

    private val all = mapOf("zh" to zh, "en" to en)

    internal fun zhKeys(): Set<String> = zh.keys
    internal fun enKeys(): Set<String> = en.keys

    fun hasKey(key: String): Boolean = zh.containsKey(key) || en.containsKey(key)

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

/**
 * Renders an [com.rsync.shared.app.AppState.error] value: a localization key
 * optionally followed by a unit-separator and one argument. Unknown values
 * (raw exception/server text) are never shown; they fall back to generic.
 */
@Composable
fun localizedError(raw: String?): String? {
    if (raw == null) return null
    val key = raw.substringBefore('\u001F')
    val arg = raw.substringAfter('\u001F', missingDelimiterValue = "")
    return if (L10n.hasKey(key)) {
        if (arg.isEmpty()) t(key) else t(key, arg)
    } else {
        t("err_generic")
    }
}
