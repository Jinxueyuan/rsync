package com.rsync.shared.protocol

import com.rsync.shared.crypto.KeyEnvelopeDto
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

@Serializable
data class AuthRequest(
    val email: String,
    val password: String,
    val turnstileToken: String,
    val deviceId: String,
    val deviceName: String,
    val platform: String
) {
    // Never let credentials reach logs via the generated data-class toString.
    override fun toString(): String =
        "AuthRequest(email=$email, password=***, turnstileToken=***, " +
            "deviceId=$deviceId, deviceName=$deviceName, platform=$platform)"
}

/**
 * Public deployer config from `GET /api/v1/config` (unauthenticated).
 * [turnstileSiteKey] is public by design and null when the deployer has
 * not configured Turnstile (local dev bypass, or a misconfiguration the
 * server will still reject at login time). [emailVerificationEnabled]
 * tells the client registration may return `verification_required`
 * instead of a session. [registrationEnabled] is false when the
 * deployer closed sign-ups (`ALLOW_REGISTRATION=false`); the register
 * endpoint then answers `registration_closed`. Older servers omit the
 * field, so it defaults to true (registration offered, as before).
 */
@Serializable
data class ServerConfigDto(
    val turnstileSiteKey: String? = null,
    val emailVerificationEnabled: Boolean = false,
    val registrationEnabled: Boolean = true
)

/** Body of a registration that must verify its email before any session exists. */
@Serializable
data class RegisterStatusResponse(
    val status: String = ""
)

/**
 * `POST /auth/resend-verification` body. The server always answers
 * `200 {"status":"ok"}` (rate limits aside) whether or not the account
 * exists, so the client must not present the outcome as proof either way.
 */
@Serializable
data class ResendVerificationRequest(
    val email: String
)

/**
 * `POST /auth/forgot-password` body. Like resend-verification the server
 * always answers `200 {"status":"ok"}`; resetting changes only the login
 * password, never the E2EE master passphrase or VaultKey.
 */
@Serializable
data class ForgotPasswordRequest(
    val email: String,
    val turnstileToken: String
) {
    override fun toString(): String =
        "ForgotPasswordRequest(email=$email, turnstileToken=<redacted>)"
}

@Serializable
data class UserDto(
    val id: String,
    val email: String,
    val quotaBytes: Long
)

@Serializable
data class AuthResponse(
    val user: UserDto,
    val sessionId: String,
    val accessToken: String? = null,
    val accessExpiresIn: Long = 900,
    val refreshToken: String? = null
) {
    override fun toString(): String =
        "AuthResponse(user=$user, sessionId=$sessionId, " +
            "accessToken=${if (accessToken == null) "null" else "***"}, " +
            "accessExpiresIn=$accessExpiresIn, " +
            "refreshToken=${if (refreshToken == null) "null" else "***"})"
}

@Serializable
data class RefreshRequest(
    val refreshToken: String? = null
) {
    override fun toString(): String =
        "RefreshRequest(refreshToken=${if (refreshToken == null) "null" else "***"})"
}

@Serializable
data class RefreshResponse(
    val sessionId: String,
    val accessToken: String? = null,
    val accessExpiresIn: Long = 900,
    val refreshToken: String? = null
) {
    override fun toString(): String =
        "RefreshResponse(sessionId=$sessionId, " +
            "accessToken=${if (accessToken == null) "null" else "***"}, " +
            "accessExpiresIn=$accessExpiresIn, " +
            "refreshToken=${if (refreshToken == null) "null" else "***"})"
}

/**
 * `POST /auth/step-up` body. Verifies the current account's login password
 * to mint a fresh access token carrying an active `step_up_at` claim for
 * sensitive operations (`history/purge`, `DELETE /vaults/:id`,
 * `PUT /vaults/:id/key-envelope`).
 */
@Serializable
data class StepUpRequest(
    val password: String
) {
    override fun toString(): String = "StepUpRequest(password=***)"
}

@Serializable
data class StepUpResponse(
    val accessToken: String? = null,
    val accessExpiresIn: Long = 900,
    val stepUpExpiresIn: Long = 600
) {
    override fun toString(): String =
        "StepUpResponse(accessToken=${if (accessToken == null) "null" else "***"}, " +
            "accessExpiresIn=$accessExpiresIn, stepUpExpiresIn=$stepUpExpiresIn)"
}

@Serializable
data class SessionDto(
    val id: String,
    val deviceId: String,
    val deviceName: String,
    val platform: String,
    val lastActiveAt: Long,
    val createdAt: Long,
    val isCurrent: Boolean
)

@Serializable
data class SessionsResponse(val sessions: List<SessionDto>)

@Serializable
data class VaultDto(
    val id: String,
    val name: String,
    val keyVersion: Int = 1,
    val usedBytes: Long = 0,
    val currentBytes: Long = 0,
    val historyBytes: Long = 0,
    val reclaimingBytes: Long = 0,
    val fileCount: Int = 0,
    val versionCount: Int = 0,
    val retentionDays: Int = 30,
    val maxVersions: Int = 30,
    val lastSyncedAt: Long? = null,
    val createdAt: Long = 0
)

@Serializable
data class DashboardResponse(
    val totalUsedBytes: Long = 0,
    val totalCurrentBytes: Long = 0,
    val totalHistoryBytes: Long = 0,
    val totalReclaimingBytes: Long = 0,
    val quotaBytes: Long = 0,
    val vaults: List<VaultDto> = emptyList()
)

/**
 * `POST /vaults` body. [retentionDays]/[maxVersions] are optional on the
 * server (`Option<i64>`): omitting them lets the deployer's
 * `DEFAULT_RETENTION_DAYS` / `DEFAULT_MAX_VERSIONS_PER_FILE` apply, so
 * they default to null here and — with `explicitNulls = false` in
 * [com.rsync.shared.apiJson] — are left out of the JSON entirely instead
 * of pinning every new vault to a client-hardcoded 30/30. Only send a
 * value when the user explicitly chose a policy at creation time
 * (server ranges: retention 1..3650, max versions 1..1000).
 */
@Serializable
data class CreateVaultRequest(
    val name: String,
    val retentionDays: Int? = null,
    val maxVersions: Int? = null,
    val keyEnvelope: KeyEnvelopeDto
)

@Serializable
data class PatchVaultRequest(
    val name: String? = null,
    val retentionDays: Int? = null,
    val maxVersions: Int? = null
)

@Serializable
data class KeyEnvelopeResponse(
    val vaultId: String,
    val keyEnvelope: KeyEnvelopeDto
)

/**
 * PUT /vaults/{id}/key-envelope (CAS rotation). The server requires
 * `keyEnvelope.keyVersion == expectedKeyVersion + 1`, answers 409
 * `conflict` when the stored version has moved on, and refuses to drop an
 * existing recovery envelope unless [allowClearRecovery] is explicitly
 * `true` (default `false`). Step-up gated (`403 step_up_required`).
 */
@Serializable
data class UpdateKeyEnvelopeRequest(
    val expectedKeyVersion: Int,
    val keyEnvelope: KeyEnvelopeDto,
    val allowClearRecovery: Boolean = false
)

@Serializable
data class SyncTokenResponse(
    val vaultId: String,
    val syncToken: String,
    val expiresIn: Long,
    val socketAuthSeconds: Long,
    val wsUrl: String
) {
    override fun toString(): String =
        "SyncTokenResponse(vaultId=$vaultId, syncToken=***, expiresIn=$expiresIn, " +
            "socketAuthSeconds=$socketAuthSeconds, wsUrl=$wsUrl)"
}

@Serializable
data class MissingBlobsRequest(val hashes: List<String>)

@Serializable
data class MissingBlobsResponse(val missing: List<String>)

@Serializable
data class BlobSizeResponse(val hash: String, val sizeBytes: Long)

@Serializable
data class CommitMutation(
    val op: String,
    val fileId: String,
    val baseRevision: Long,
    val encryptedPath: String? = null,
    val pathHash: String? = null,
    val encryptedMeta: String? = null,
    val ciphertextBytes: Long? = null,
    val chunks: List<String>? = null
)

/**
 * `POST /vaults/{id}/commits` body. [idempotencyKey] is the optional
 * client retry key (protocol §4.4: 1..128 chars, scoped by `device_id`,
 * retained 10 minutes): a retry carrying the same key returns the
 * original commit result instead of a spurious `409 stale_revision`.
 * [com.rsync.shared.network.ApiClient.commit] fills in a fresh key when
 * this is null/empty and reuses it across its internal retries, so
 * callers normally leave it unset; a caller that retries a whole
 * `commit()` call itself must supply (and reuse) its own key.
 */
@Serializable
data class CommitRequest(
    val deviceId: String,
    val mutations: List<CommitMutation>,
    val idempotencyKey: String? = null
)

@Serializable
data class CommitResultItem(
    val fileId: String,
    val versionId: String,
    val revision: Long,
    val status: String
)

@Serializable
data class CommitResponse(
    val cursor: Long,
    val results: List<CommitResultItem>
)

@Serializable
data class ChangeItem(
    val cursor: Long,
    val op: String,
    val fileId: String,
    val versionId: String,
    val revision: Long,
    // Snapshot fields are nullable on the wire: when the version a
    // changelog row points at has been purged, the server nulls
    // encrypted_path / path_hash / encrypted_meta / ciphertext_bytes /
    // chunks (chunks is null, not []) and only file_id / op / revision /
    // deleted_at remain for late clients to apply the change by id.
    // Modelling them non-null made one purged row fail decoding of the
    // whole changes page, wedging the pull cursor forever.
    val encryptedPath: String? = null,
    val pathHash: String? = null,
    val encryptedMeta: String? = null,
    val ciphertextBytes: Long? = null,
    val chunks: List<String>? = null,
    val deletedAt: Long? = null,
    val updatedAt: Long = 0
)

@Serializable
data class ChangesResponse(
    val latestCursor: Long = 0,
    val hasMore: Boolean = false,
    val changes: List<ChangeItem> = emptyList()
)

/**
 * One active file in a `GET /vaults/{id}/snapshot` page (protocol
 * §4.6): the file's current version snapshot, same encrypted fields as
 * an upsert [ChangeItem] but non-null — soft-deleted files are excluded
 * and purged history never appears here, so there is no erased-snapshot
 * shape to tolerate. A legitimately empty file has `chunks = []` (and
 * `ciphertextBytes = 0`) with non-empty path/meta.
 */
@Serializable
data class SnapshotFileItem(
    val fileId: String,
    val versionId: String,
    val revision: Long,
    val encryptedPath: String,
    val pathHash: String,
    val encryptedMeta: String,
    val ciphertextBytes: Long,
    val chunks: List<String>,
    val updatedAt: Long = 0
)

/**
 * `GET /vaults/{id}/snapshot` page (protocol §4.6), for first sync on a
 * new device or full resync after `410 cursor_expired`. Page with
 * [nextAfterFileId] as the next `after_file_id` while [hasMore];
 * [snapshotCursor] is the changelog cursor at page time — after the
 * last page, continue from the *first* page's [snapshotCursor] via
 * `/changes` so commits that landed during paging are not missed.
 */
@Serializable
data class SnapshotResponse(
    val snapshotCursor: Long = 0,
    val hasMore: Boolean = false,
    val nextAfterFileId: String? = null,
    val files: List<SnapshotFileItem> = emptyList()
)

@Serializable
data class VersionItem(
    val versionId: String,
    val revision: Long,
    val encryptedPath: String,
    val encryptedMeta: String,
    val ciphertextBytes: Long,
    val deviceId: String,
    val isDeleted: Boolean,
    val isCurrent: Boolean,
    val createdAt: Long
)

@Serializable
data class VersionsResponse(
    val fileId: String,
    val currentVersionId: String,
    val hasMore: Boolean,
    val versions: List<VersionItem>
)

@Serializable
data class DeletedItem(
    val fileId: String,
    val lastContentVersionId: String,
    val currentRevision: Long,
    val encryptedPath: String,
    val encryptedMeta: String,
    val ciphertextBytes: Long,
    val deletedAt: Long
)

@Serializable
data class DeletedResponse(
    val hasMore: Boolean,
    val items: List<DeletedItem>
)

@Serializable
data class RestoreRequest(
    val targetVersionId: String,
    val expectedRevision: Long,
    val overrideEncryptedPath: String? = null,
    val overridePathHash: String? = null,
    val deviceId: String
)

@Serializable
data class RestoreResponse(
    val fileId: String,
    val restoredFromVersionId: String,
    val newVersionId: String,
    val newRevision: Long,
    val cursor: Long
)

@Serializable
data class PurgeRequest(
    val mode: String,
    val days: Int? = null,
    val keepCount: Int? = null,
    val fileId: String? = null,
    val versionIds: List<String>? = null,
    val dryRun: Boolean = true
)

@Serializable
data class PurgeResponse(
    val dryRun: Boolean,
    val deletedVersions: Long,
    val reclaimableBytes: Long,
    val status: String
)

@Serializable
data class PurgeStatusResponse(
    val pendingOrphanBlobs: Long,
    val reclaimingBytes: Long,
    val status: String
)

@Serializable
data class ErrorEnvelope(val error: ErrorBody)

@Serializable
data class ErrorBody(
    val code: String,
    val message: String = "",
    val details: JsonObject? = null
)
