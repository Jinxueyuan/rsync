# 实时文件同步系统完整技术方案

> 技术栈：**Rust on Cloudflare Workers（workers-rs）+ SQLite Durable Objects + Cloudflare D1 + Cloudflare R2 + Workers Static Assets + Vite / React + Kotlin Multiplatform / Compose Multiplatform**

---

## 1. 系统定位与核心架构原则

本系统为面向个人与小团队的跨设备实时文件同步平台，覆盖 **Android**、**Windows** 终端与 **Web 容量看板**，满足以下确定性设计目标：

- **全量端到端加密（Zero-Knowledge E2EE）**：所有文件内容、文件路径、扩展元数据与 Vault 密钥均在终端本地完成加密后上传。服务端（Workers、D1、Durable Objects、R2）全程不接触明文内容、明文路径与用户主密钥。
- **秒级实时同步**：终端监测到本地文件变更后立即执行增量分块加密上传，同 Vault 内其他在线终端通过 WebSocket 推送在秒级完成增量拉取与本地解密落盘。
- **完整版本历史、恢复与清理**：支持不可变版本历史追溯、回收站恢复、多粒度历史清理、`dry_run` 空间预估以及后台分批异步物理回收。
- **零口令 Web 容量看板**：浏览器仅承担账号注册、登录、设备会话管理、分 Vault 容量统计展示与批量历史清理，全程不输入、不存储 E2EE 主口令，不在线预览文件明文。
- **Cloudflare 免费额度适配**：通过 WebSocket 休眠（Hibernation）、边缘自动心跳应答、跨版本密文块去重与 D1 汇总表，确保 5 台设备 24 小时在线时的日常资源消耗全部控制在免费配额的 2% 以内。

### 核心架构原则

1. **双密钥严格隔离**：账号登录密码（用于认证服务端 API）与 E2EE 主口令（用于派生 Vault 解密密钥）完全独立，互不派生。
2. **控制面与数据面分离**：文件密文元数据、版本号、单调递增游标与 WebSocket 推送由 SQLite 版 Durable Object（DO）承担；密文分块流式读写直连 `Worker ↔ R2`，不经过 DO 内存，杜绝大文件传输拖高 DO 运行时长（GB-s）。
3. **零唤醒保活**：WebSocket 心跳使用固定字节串，由 Cloudflare 边缘自动回复，不唤醒休眠中的 DO。
4. **看板零扫描**：Web 看板直读 D1 `vaults` 汇总表，禁止遍历 `R2.list()`，禁止在看板查询时唤醒 DO。
5. **Append-Only 版本模型**：所有文件更新、删除与恢复操作均追加新的 `file_versions` 记录并递增 `cursor`，禁止倒退 `revision`，确保多端增量同步状态机严格单调一致。

---

## 2. 总体架构与技术栈

```mermaid
flowchart LR
    KMP["KMP + CMP 终端 (Android / Windows 本地加解密)"] -->|"HTTPS + WSS (全密文)"| GW["Rust Worker 网关 (workers-rs)"]
    WEB["Web 浏览器 (注册 / 登录 / 容量看板)"] -->|"Static Assets (免费无限)"| GW
    GW -->|"认证 / 密钥信封 / 看板汇总"| D1["Cloudflare D1 (全局 SQLite)"]
    GW -->|"WSS / RPC (按 Vault ID 路由)"| DO["Durable Object (SyncCoordinator)"]
    GW -->|"密文块流式读写 (CAS)"| R2["Cloudflare R2 (对象存储)"]
    DO -.->|"alarm() 5s 防抖回写容量"| D1
    DO -.->|"alarm() 批量删除孤儿块"| R2
```

### 确定性技术栈清单

| 模块 | 选定技术栈 | 职责说明 |
| --- | --- | --- |
| **服务端网关与 API** | Rust + `workers-rs`（`worker` crate）+ `serde` | 编译为 `wasm32-unknown-unknown` 部署在 Cloudflare Workers，负责路由、鉴权、D1 查询、R2 流式代理与 DO 调度 |
| **实时同步协调器** | SQLite-backed Durable Objects（`SyncCoordinator`） | 每个 Vault 独占 1 个 DO 实例与独立 SQLite 数据库，负责密文元数据事务、游标递增、WebSocket Hibernation 推送与 GC |
| **全局元数据与看板库** | Cloudflare D1 | 存储用户账号、可吊销设备会话、Vault 密钥信封及各 DO 异步回写的容量统计汇总 |
| **密文块对象存储** | Cloudflare R2 | 按密文块 SHA-256 哈希（`ciphertext_sha256`）存储加密分块，免费额度 10 GB 存储、零出站流量费 |
| **Web 看板前端** | Vite 6 + React 19 + TypeScript + Tailwind CSS | 构建产物输出至 Workers Static Assets 同域托管，静态页面请求免费且不计入每日 Worker 请求配额 |
| **跨平台终端** | Kotlin Multiplatform + Compose Multiplatform（版本以 `gradle/libs.versions.toml` 为准，当前 1.10.3）+ Material 3 | Android 与 Windows（Desktop JVM）共享业务状态机、加密层、网络层与 UI 组件 |
| **终端网络与本地库** | Ktor Client（Android: OkHttp / Windows: CIO）+ `kotlinx.serialization` + Room KMP（无 DI 框架） | 维护 1 条 WebSocket 连接与最多 4 路并发块传输队列，本地 Room KMP 持久化三方同步快照 |
| **终端加密库** | `ionspin/kotlin-multiplatform-libsodium` | 仅提供 `XChaCha20-Poly1305` 与 CSPRNG；`Argon2id`/`BLAKE2b`/`SHA-256`/`HMAC`/`HKDF` 为纯 Kotlin 实现（Argon2id 因 32 字节盐超出 libsodium 高层 API 的 16 字节） |

---

## 3. 端到端加密（E2EE）密码学规范

### 3.1 密钥层级与派生规则

1. **主口令与恢复密钥**：用户在 KMP 终端创建首个 Vault 时设置独立 E2EE 主口令，终端同时生成 256-bit 随机 Recovery Key（以 Base32 分组展示供用户离线备份）。服务端不具备重置或恢复 E2EE 密钥的能力。
2. **MasterKey 派生**：终端使用 **Argon2id** 默认参数（`m_kib = 65536`、`t = 3`、`p = 1`、32 字节 CSPRNG `kdf_salt`）从主口令派生 32 字节 `MasterKey`。
3. **VaultKey 封装**：每个 Vault 在终端本地生成独立的 32 字节 CSPRNG `VaultKey`，使用 `XChaCha20-Poly1305`（24 字节随机 `wrap_nonce`，密钥为 `MasterKey`）封装为 `wrapped_vault_key` 存入 D1；同时用 Recovery Key 封装同一 VaultKey 为 `recovery_wrapped_vault_key`（可选）。`key_version >= 2` 时封装 AAD 绑定 `vault_id || user_id || key_version`（见协议 §1.3），跨 vault/user 调包会被发现；carried wrap 可保留旧版本 AAD（recovery 可为空 AAD），整信封回滚靠客户端本地 pin（见协议 §1.3）。密钥轮换经 `PUT /vaults/:vaultId/key-envelope` 以 CAS 更新信封（`key_version` 为信封修订号、每次 +1，不换 VaultKey）；VaultKey 泄露时换新钥与双钥过渡**尚未实现**。新设备登录后拉取密钥信封并在本地输入主口令解封 `VaultKey`，AEAD Tag 校验失败即判定口令错误或信封被篡改。
4. **子密钥隔离派生（HKDF-SHA256）**：终端从 `VaultKey` 派生三把专用子密钥：
   - **HKDF-Expand-only（已部署线缆格式）**：不做 Extract、无 salt，`PRK := VaultKey`（32 字节 CSPRNG）；输出 32 字节等于 HashLen，每把子密钥一轮 `HMAC-SHA256(PRK, info || 0x01)`。与 recovery KEK 的完整 HKDF 不同。服务端架构文档此处原写完整 Extract+Expand，待服务端同步修正。
   - `ContentKey = HKDF-Expand(PRK, info = "sync.v1.content", len = 32)`：加密文件内容分块。
   - `PathKey = HKDF-Expand(PRK, info = "sync.v1.path", len = 32)`：加密文件路径与文件扩展元数据。
   - `PathMacKey = HKDF-Expand(PRK, info = "sync.v1.path_mac", len = 32)`：计算路径盲索引 `path_hash`。

### 3.2 分块加密、路径规范化与防篡改绑定

- **切块规则**：所有非空文件按固定 **2 MiB（2,097,152 字节）** 定长切块，末块为剩余字节；0 字节空文件不产生 R2 对象，`chunks` 为空数组 `[]`。
- **块加密与 CAS 键**：每个明文块使用 `XChaCha20-Poly1305`（密钥 `ContentKey`，24 字节 CSPRNG Nonce）加密，二进制封装格式固定为：
  `[version(1B) = 0x01 | nonce(24B) | ciphertext | poly1305_tag(16B)]`
  对该完整字节流计算 SHA-256（小写 64 位十六进制）作为 `ciphertext_sha256` 及 R2 存储键 `vaults/{vault_id}/{ciphertext_sha256}`。
- **跨版本去重机制**：随机 Nonce 保证最高语义安全（IND-CPA），隐藏不同文件间的内容相关性；同一文件再次修改时，客户端比对本地块明文哈希，未变动的分块直接复用上一版本的 `ciphertext_sha256`，完整保留跨版本零拷贝去重能力。
- **AAD 关联数据强制绑定**：
  - 内容块 AAD：`UTF8("sync.v1.chunk:") || UTF8(vault_id) || 0x00 || UTF8(file_id) || 0x00 || uint32_be(chunk_index)`
  - 路径密文 AAD：`UTF8("sync.v1.path:") || UTF8(vault_id) || 0x00 || UTF8(file_id)`
  - 元数据密文 AAD：`UTF8("sync.v1.meta:") || UTF8(vault_id) || 0x00 || UTF8(file_id)`
- **路径规范化与盲索引**：明文路径经 UTF-8 NFC 规范化、统一使用 `/` 分隔、去除首尾 `/` 且禁止 `.`、`..` 与空路径段后：
  - `encrypted_path` = `base64url_nopad(0x01 || nonce(24B) || AEAD_Encrypt(PathKey, nonce, path_utf8, path_aad))`
  - `path_hash` = `hex_lower(HMAC-SHA256(PathMacKey, normalized_path_utf8))`
- **加密扩展元数据（`encrypted_meta`）**：必填字段，明文为固定 JSON `{"client_mtime_ms": <int64>, "plain_size_bytes": <int64>, "chunk_plain_hashes": ["<sha256>", ...]}`，使用 `PathKey` 与元数据 AAD 加密为 `base64url_nopad(0x01 || nonce(24B) || AEAD_Encrypt(PathKey, nonce, meta_json_utf8, meta_aad))` 字符串；`chunk_plain_hashes[i]=hex_lower(SHA256(chunk_i 明文))`，与 chunks 等长同序。

---

## 4. 服务端架构（Rust + Cloudflare Workers）

### 4.1 单 Worker 部署配置（`wrangler.jsonc`）

```jsonc
{
  "$schema": "node_modules/wrangler/config-schema.json",
  "name": "rsync-server",
  "main": "build/worker/shim.mjs",
  "compatibility_date": "2026-04-14",
  "build": {
    "command": "cargo install -q worker-build --locked --version 0.10.0 && worker-build --release"
  },
  "assets": {
    "directory": "./public",
    "binding": "ASSETS",
    "not_found_handling": "single-page-application",
    "run_worker_first": ["/api/*"]
  },
  "d1_databases": [
    {
      "binding": "DB",
      "database_name": "sync-db",
      "migrations_dir": "migrations"
    }
  ],
  "r2_buckets": [
    {
      "binding": "BLOBS",
      "bucket_name": "sync-blobs"
    }
  ],
  "durable_objects": {
    "bindings": [
      {
        "name": "SYNC_COORDINATOR",
        "class_name": "SyncCoordinator"
      }
    ]
  },
  "migrations": [
    {
      "tag": "v1",
      "new_sqlite_classes": ["SyncCoordinator"]
    }
  ],
  "vars": {
    "SYNC_TOKEN_TTL_SECONDS": "120",
    "SOCKET_AUTH_SECONDS": "900",
    "DEFAULT_RETENTION_DAYS": "30",
    "DEFAULT_MAX_VERSIONS_PER_FILE": "30"
  }
}
```

### 4.2 D1 全局数据库表结构

```sql
-- 1. 用户表（主键前缀 usr_）
CREATE TABLE users (
  id              TEXT PRIMARY KEY,
  email           TEXT NOT NULL UNIQUE,
  password_hash   TEXT NOT NULL,          -- pbkdf2_sha256$100000$<salt_b64u>$<hash_b64u>
  quota_bytes     INTEGER NOT NULL DEFAULT 10737418240, -- 10 GiB
  created_at      INTEGER NOT NULL,
  updated_at      INTEGER NOT NULL
);

-- 2. 设备会话表（主键前缀 ses_）
CREATE TABLE sessions (
  id                  TEXT PRIMARY KEY,
  user_id             TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  device_id           TEXT NOT NULL,      -- 客户端持久化设备标识，前缀 dev_
  device_name         TEXT NOT NULL,
  platform            TEXT NOT NULL CHECK (platform IN ('android', 'windows', 'web')),
  refresh_token_hash  TEXT NOT NULL UNIQUE, -- SHA-256(refresh_token)
  expires_at          INTEGER NOT NULL,   -- 30 天有效期
  last_active_at      INTEGER NOT NULL,
  revoked_at          INTEGER,
  created_at          INTEGER NOT NULL
);
CREATE INDEX idx_sessions_user ON sessions(user_id);

-- 3. Vault、密钥信封与看板容量汇总表（主键前缀 vlt_）
CREATE TABLE vaults (
  id                  TEXT PRIMARY KEY,
  user_id             TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  name                TEXT NOT NULL,
  kdf_algorithm       TEXT NOT NULL CHECK (kdf_algorithm = 'argon2id'),
  kdf_salt            TEXT NOT NULL,      -- base64url 32B 随机盐
  kdf_params_json     TEXT NOT NULL,      -- {"m_kib":65536,"t":3,"p":1}
  wrapped_vault_key   TEXT NOT NULL,      -- base64url 密文信封
  wrap_nonce          TEXT NOT NULL,      -- base64url 24B Nonce
  key_version         INTEGER NOT NULL DEFAULT 1,
  recovery_wrapped_vault_key TEXT,  -- 可空，与 recovery_wrap_nonce 同有同无
  recovery_wrap_nonce        TEXT,
  used_bytes          INTEGER NOT NULL DEFAULT 0, -- R2 实际密文总占用
  current_bytes       INTEGER NOT NULL DEFAULT 0, -- 当前最新版本唯一块占用
  history_bytes       INTEGER NOT NULL DEFAULT 0, -- 历史版本与回收站额外唯一块占用
  reclaiming_bytes    INTEGER NOT NULL DEFAULT 0, -- 已解引用、等待 alarm() 删除的块大小
  file_count          INTEGER NOT NULL DEFAULT 0,
  version_count       INTEGER NOT NULL DEFAULT 0,
  retention_days      INTEGER NOT NULL DEFAULT 30,
  max_versions        INTEGER NOT NULL DEFAULT 30,
  last_synced_at      INTEGER,
  deleted_at          INTEGER,
  created_at          INTEGER NOT NULL
);
CREATE INDEX idx_vaults_user ON vaults(user_id) WHERE deleted_at IS NULL;
```

### 4.3 SQLite Durable Object（`SyncCoordinator`）表结构

每个 Vault 路由至唯一 DO 实例（`namespace.id_from_name(vault_id)`）：

```sql
-- 1. 文件当前视图（主键前缀 fil_）
CREATE TABLE files (
  file_id             TEXT PRIMARY KEY,
  encrypted_path      TEXT NOT NULL,
  path_hash           TEXT NOT NULL,
  encrypted_meta      TEXT NOT NULL,
  current_version_id  TEXT NOT NULL,
  revision            INTEGER NOT NULL,
  ciphertext_bytes    INTEGER NOT NULL,
  deleted_at          INTEGER,            -- 非空表示已进入回收站
  updated_at          INTEGER NOT NULL
);
CREATE UNIQUE INDEX idx_files_active_path ON files(path_hash) WHERE deleted_at IS NULL;

-- 2. 不可变加密版本历史（主键前缀 ver_）
CREATE TABLE file_versions (
  version_id          TEXT PRIMARY KEY,
  file_id             TEXT NOT NULL,
  revision            INTEGER NOT NULL,
  encrypted_path      TEXT NOT NULL,
  path_hash           TEXT NOT NULL,
  encrypted_meta      TEXT NOT NULL,
  ciphertext_bytes    INTEGER NOT NULL,
  chunks_json         TEXT NOT NULL,      -- ["<ciphertext_sha256>", ...]
  device_id           TEXT NOT NULL,
  is_deleted          INTEGER NOT NULL DEFAULT 0,
  created_at          INTEGER NOT NULL
);
CREATE INDEX idx_versions_file ON file_versions(file_id, revision DESC);
CREATE INDEX idx_versions_created ON file_versions(created_at);

-- 3. R2 密文块引用计数与 GC 状态
CREATE TABLE blobs (
  hash                TEXT PRIMARY KEY,   -- ciphertext_sha256
  size_bytes          INTEGER NOT NULL,
  ref_count           INTEGER NOT NULL,
  orphaned_at         INTEGER,            -- ref_count = 0 时的毫秒时间戳
  created_at          INTEGER NOT NULL
);
CREATE INDEX idx_blobs_orphaned ON blobs(orphaned_at) WHERE ref_count = 0;

-- 4. 增量同步游标日志
CREATE TABLE changelog (
  cursor              INTEGER PRIMARY KEY AUTOINCREMENT,
  file_id             TEXT NOT NULL,
  version_id          TEXT NOT NULL,
  op                  TEXT NOT NULL CHECK (op IN ('upsert', 'delete', 'restore')),
  created_at          INTEGER NOT NULL
);

-- 5. 下载租约表（固定 180 秒 TTL）
CREATE TABLE download_leases (
  hash                TEXT NOT NULL,
  expires_at          INTEGER NOT NULL
);
CREATE INDEX idx_leases_hash ON download_leases(hash);

-- 6. Vault 实时统计与 D1 同步状态（单行表）
CREATE TABLE vault_meta (
  id                  INTEGER PRIMARY KEY CHECK (id = 1),
  used_bytes          INTEGER NOT NULL DEFAULT 0,
  current_bytes       INTEGER NOT NULL DEFAULT 0,
  history_bytes       INTEGER NOT NULL DEFAULT 0,
  reclaiming_bytes    INTEGER NOT NULL DEFAULT 0,
  file_count          INTEGER NOT NULL DEFAULT 0,
  version_count       INTEGER NOT NULL DEFAULT 0,
  stats_dirty         INTEGER NOT NULL DEFAULT 0,
  last_synced_at      INTEGER
);
```

### 4.4 认证安全与 Workers Free 运行时约束落实

- **账号密码哈希**：登录密码通过 `web-sys` 调用 Workers 原生 **Web Crypto API（`PBKDF2-SHA256`，100,000 次迭代，16 字节随机盐）** 计算与校验，将单次认证 CPU 耗时控制在 2 ms 以内，严格规避 Workers Free 10 ms CPU 超时（Error 1102）。
- **双端鉴权令牌**：
  - Access Token：HS256 JWT，有效期 **900 秒**。
  - Refresh Token：32 字节 CSPRNG 随机数，SHA-256 哈希后存 D1，有效期 **30 天**，每次刷新强制轮换并作废旧令牌。
  - Web 端使用 `HttpOnly; Secure; SameSite=Lax` Cookie 传输并校验 `Origin` 头；KMP 终端使用 `Authorization: Bearer <access_token>` 请求头。
- **防刷校验**：注册与登录接口强制校验 **Cloudflare Turnstile** Token。
- **分块传输**：单块上限约 2 MiB。上传时 Worker 全量缓冲单块并校验 `sha256(bytes) == hash` 与格式版本字节后写入 R2（内存占用以单块为界）；下载使用 `ReadableStream` 从 R2 流式转发。

---

## 5. 版本历史、恢复与两阶段异步清理机制

### 5.1 写入合并（Coalescing）与自动保留策略

- **写入合并**：同一 `device_id` 在 **300 秒（5 分钟）** 内连续提交同一 `file_id` 的更新时，DO 直接用新版本覆盖上一条中间版本并释放其独有块引用计数，避免高频保存造成 R2 空间膨胀。
- **自动保留策略**：每个 Vault 默认保留 **30 天** 且单文件最多保留 **30 个历史版本**；超期历史由 DO `alarm()` 自动触发剪枝。

### 5.2 Append-Only 版本恢复与回收站恢复

1. 客户端提交 `POST /api/v1/vaults/:vaultId/files/:fileId/restore`，携带 `target_version_id` 与 `expected_revision`。
2. DO 在单个 SQLite 事务中校验 `expected_revision` 等于当前 `files.revision`，读取目标版本的 `chunks_json`，对涉及的全部块执行 `ref_count = ref_count + 1`（**0 次 R2 读写**）。
3. DO 插入全新的 `file_versions`（`revision = current + 1`），更新 `files.current_version_id` 并清空 `deleted_at`，追加 `changelog` 递增 `cursor`，随后通过 WebSocket 广播 `cursor_advanced`。
4. **回收站路径冲突处理**：若恢复已删除文件时目标 `path_hash` 已被活跃文件占用，服务端返回 `409 path_conflict`。KMP 终端在本地解密原路径、生成新文件名并重新加密，通过 `override_encrypted_path` 与 `override_path_hash` 再次提交恢复。

### 5.3 两阶段异步清理流程

为满足 Workers Free 单请求 10 ms CPU 与 50 次子请求上限，所有历史清理均按两阶段执行：

1. **五种确定性清理模式**：
   - `all_history`：清理全 Vault 除当前版本外的所有历史版本。
   - `older_than_days`：清理早于 `now - days * 86400000` 的非当前历史版本。
   - `keep_latest`：每个文件保留最近 `keep_count` 个历史版本，清理其余旧版本。
   - `deleted_only`：彻底清空回收站中所有软删除文件及其全部历史版本。
   - `file_history`：由 KMP 终端发起，按 `file_id` 与 `version_ids` 清理单个文件的指定历史版本。
2. **安全保护红线**：
   - 除 `deleted_only` 模式外，所有清理 SQL 强制附加条件 `version_id != files.current_version_id`。
   - `blobs.ref_count` 归零后记录 `orphaned_at = now`，必须满足 `now - orphaned_at >= 120000`（**120 秒宽限期**）且 `download_leases` 中无未过期租约，才允许执行 R2 物理删除。
3. **`dry_run: true` 空间预估**：统计待删版本数，以及移除这些版本后 `ref_count` 将归零的唯一密文块总字节数，返回精确可释放空间。
4. **阶段一（HTTP 同步解引用）**：`dry_run: false` 时，DO 在单事务内删除命中 `file_versions`、扣减 `blobs.ref_count`、标记 `orphaned_at`、累加 `reclaiming_bytes`，并立即设置 `ctx.storage.set_alarm(now + 1000)`，返回 `202 Accepted`。
5. **阶段二（DO `alarm()` 分批删 R2）**：每次 `alarm()` 唤醒取出最多 **100 个** 满足宽限期与无租约条件的孤儿块，调用 R2 **批量删除 `bucket.delete(keys)`**（消耗 1 次子请求），成功后删除对应 `blobs` 行并扣减 `used_bytes` 与 `reclaiming_bytes`。若仍有剩余孤儿块，固定在 **2 秒**后续设下一次 `alarm()`；全部清完后触发 D1 统计回写。

---

## 6. Web 看板设计（Workers Static Assets）

Web 端使用 **Vite 6 + React 19 + TypeScript + Tailwind CSS** 构建，产物置于 `public` 由 Workers Static Assets 同域托管，全程零 E2EE 口令接触：

1. **注册与登录页（`/register`、`/login`）**：邮箱 + 登录密码 + Cloudflare Turnstile，通过后种下 `HttpOnly` Cookie。
2. **分 Vault 容量看板页（`/dashboard`）**：
   - **总容量水位条**：汇总全部 Vault 的 `used_bytes` 对比 10 GiB 配额，达到 **80%** 显示黄色预警，达到 **95%** 显示红色告警。
   - **分 Vault 统计卡片**：展示 Vault 名称、三段式占比条（**当前文件占用 `current_bytes`** + **历史版本占用 `history_bytes`** + **回收中 `reclaiming_bytes`**）、文件数、版本数与最后同步时间。
   - **空间治理操作**：修改保留策略（`retention_days` / `max_versions`）、一键清理历史（先调 `dry_run: true` 展示预计释放字节数，确认后发起异步清理并轮询回收状态）、删除 Vault。
   - **新建 Vault 边界**：新建加密 Vault 统一由 KMP 终端在本地生成 `VaultKey` 与密钥信封后创建，Web 看板不创建未加密空空间。
3. **设备会话管理页（`/settings/sessions`）**：展示全部已登录设备（平台、设备名、最近活跃时间），支持一键吊销 Refresh Token。

> **看板零扫描回写机制**：DO 在每次写入、恢复、清理或 GC 完成后设置 `vault_meta.stats_dirty = 1` 并挂起固定 **5 秒** 防抖的 `alarm()`，到期后批量将最新统计 `UPDATE` 到 D1 `vaults` 表；看板请求 `/api/v1/dashboard/vaults` 时仅执行 **1 条 D1 `SELECT`**，0 次唤醒 DO、0 次调用 R2。

---

## 7. 终端架构（KMP + Compose Multiplatform）

> 本节描述客户端实际实现；服务端部署以 rsync-server 仓库 `docs/deployment.md` 为准（Workers Paid 计划推荐、secrets/vars 配置、迁移顺序），本文 §4 的 wrangler 示例为示意，不得照抄建库。免费额度核算（旧 §8）已移除：实际消耗随设备数与服务端 `SOCKET_AUTH_SECONDS` 等配置变化，不作百分比承诺。

### 7.1 共享层模块（`shared/src/`）

- `commonMain`：纯 Kotlin Argon2id/BLAKE2b/SHA-256/HMAC/HKDF、libsodium XChaCha20-Poly1305、REST DTO 与 `ApiClient`、状态契约。Compose Multiplatform 版本以 `gradle/libs.versions.toml` 为准（当前 1.10.3，Kotlin 2.3.21）。
- `jvmCommonMain`：`AppController`、`SyncEngine` 三方状态机、`FolderWatcher`、`WsClient`、Room 数据库。
- `desktopMain` / `androidMain`：Ktor 引擎（CIO / OkHttp）、安全存储（Windows DPAPI 加密文件 `~/.rsync/secure.dat`；Android Keystore AES-GCM + SharedPreferences，未绑定生物识别）、平台入口。Linux/macOS 桌面无安全存储后端，凭据持久化 fail-closed、登录无法完成，仅供开发编译（auth `platform` 字段将所有原生桌面 OS 映射为服务端 `windows` 终端类，`web` 会话被禁止访问数据面）。
- 本地 Room 表：`local_sync_state`、`vault_cursors`（`pending_transfers` 已在 schema v3 迁移中删除）。祖先文本快照以 ContentKey 加密存本地（AAD `sync.v1.base:`，非线缆协议），上限 2 MiB。

### 7.2 同步语义（客户端实现）

- 监听：`FolderWatcher` 递归 WatchService + 400ms 防抖，45 秒低频 reconcile 兜底（OVERFLOW/新目录即时触发）；Android 无 WorkManager/前台服务，进程被杀或 Doze 后同步暂停，回前台靠启动扫描与重连补齐。
- 冲突：严格 UTF-8 且双方 ≤2 MiB、有共同祖先快照、LCS 规模内才三方合并，否则时间戳冲突副本 `<stem>.conflict-<device_id>-<YYYYMMDD-HHmmss><ext>`。删除冲突结果取决于竞态顺序（本地删撞远端改时远端胜；远端删先到时脏文件变冲突副本；本地改先提交则复活），见协议偏差清单待产品统一。
- 目录改名：相对路径+整文件哈希锚定推断，同 fileId upsert 新路径不重传块；单文件改名、移入/移出根目录、空目录、仅大小写改名不映射，退化删+新建。空目录与符号链接不同步；`.sync-tmp/`、`.rsync-state/` 为保留目录。
- 实时通道：WS 心跳 30s/10s 超时；当前客户端 reauth 调度取 `min(expiresIn, socketAuthSeconds)` 约 108 秒一次（与协议 `reauthenticateAfterMs` 约 840 秒不一致，待代码修复，见偏差清单）；close code 与终局处理以协议 §6.4 为准，客户端对 vault_deleted 的终局化待补。
- 回收站/版本恢复：ApiClient 已实现 versions/deleted/restore/purge-status，但尚无 UI 入口，用户只能 purge；文档不得宣称已支持恢复。

### 7.3 仓库结构（双仓库，非 Monorepo）

```text
rsync/          # 本仓库：shared/ + composeApp/ + docs/（含 key-envelope-v2.md）
rsync-server/   # 服务端仓库：src/ + web/ + public/ + migrations/ + docs/deployment.md
```

两仓协议/架构文档同源维护；客户端文档中与已部署线缆格式相关处（HKDF Expand-only、carried wrap）以客户端实现为准，服务端文档待同步处在偏差报告中列明。
