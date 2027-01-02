package com.rsync.shared.network

import com.rsync.shared.apiJson
import com.rsync.shared.crypto.KeyEnvelopeDto
import com.rsync.shared.protocol.CreateVaultRequest
import com.rsync.shared.protocol.DashboardResponse
import com.rsync.shared.protocol.KeyEnvelopeResponse
import com.rsync.shared.protocol.PatchVaultRequest
import com.rsync.shared.protocol.SyncTokenResponse
import com.rsync.shared.protocol.UpdateKeyEnvelopeRequest
import com.rsync.shared.protocol.VaultDto
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import kotlinx.serialization.encodeToString

// ---------------------------------------------------------------------------
// Vault, dashboard, key-envelope, and sync-token endpoints.
// ---------------------------------------------------------------------------

internal suspend fun ApiClient.dashboardImpl(): DashboardResponse {
    val resp = authorize(HttpMethod.Get, "/dashboard/vaults")
    return decode(resp)
}

internal suspend fun ApiClient.createVaultImpl(request: CreateVaultRequest): VaultDto {
    // Null retention/maxVersions are omitted from the JSON so the
    // deployer's defaults apply; explicit values must be in the
    // server ranges or the server answers 400.
    request.retentionDays?.let {
        require(it in 1..3650) { "retentionDays must be between 1 and 3650" }
    }
    request.maxVersions?.let {
        require(it in 1..1000) { "maxVersions must be between 1 and 1000" }
    }
    val resp = authorize(
        HttpMethod.Post, "/vaults",
        apiJson.encodeToString(request), ContentType.Application.Json
    )
    return decode(resp)
}

internal suspend fun ApiClient.getKeyEnvelopeImpl(vaultId: String): KeyEnvelopeResponse {
    val resp = authorize(HttpMethod.Get, "/vaults/${idSegment("vaultId", vaultId)}/key-envelope")
    val envelope: KeyEnvelopeResponse = decode(resp)
    // Never hand the caller an envelope the server claims belongs to a
    // different vault than the one requested.
    if (envelope.vaultId != vaultId) {
        throw ApiException(0, "vault_id_mismatch", "服务器返回的密钥信封与请求的空间不匹配")
    }
    return envelope
}

/**
 * CAS key-envelope rotation: PUT /vaults/{id}/key-envelope with
 * `expected_key_version`; [envelope] must carry
 * `keyVersion == expectedKeyVersion + 1`. 409 `conflict` means another
 * device rotated first — refetch and retry. Older servers without the
 * endpoint answer 404/405 (see [isKeyEnvelopeRotationUnsupported]).
 *
 * The response envelope is verified against what was submitted: a
 * server that silently drops the recovery fields (unknown-field
 * tolerance on an old build) must surface as an explicit error, never
 * as a recovery key the user believes works but does not.
 */
internal suspend fun ApiClient.putKeyEnvelopeImpl(
    vaultId: String,
    expectedKeyVersion: Int,
    envelope: KeyEnvelopeDto
): KeyEnvelopeResponse {
    require(envelope.keyVersion == expectedKeyVersion + 1) {
        "key_envelope.key_version must be expected_key_version + 1"
    }
    val resp = authorize(
        HttpMethod.Put, "/vaults/${idSegment("vaultId", vaultId)}/key-envelope",
        apiJson.encodeToString(UpdateKeyEnvelopeRequest(expectedKeyVersion, envelope)),
        ContentType.Application.Json
    )
    val result: KeyEnvelopeResponse = decode(resp)
    if (result.vaultId != vaultId) {
        throw ApiException(0, "vault_id_mismatch", "服务器返回的密钥信封与请求的空间不匹配")
    }
    if (result.keyEnvelope.keyVersion != envelope.keyVersion) {
        throw ApiException(0, "key_version_mismatch", "服务器返回的密钥版本与提交的不匹配")
    }
    if (envelope.hasRecoveryEnvelope &&
        (result.keyEnvelope.recoveryWrappedVaultKey != envelope.recoveryWrappedVaultKey ||
            result.keyEnvelope.recoveryWrapNonce != envelope.recoveryWrapNonce)
    ) {
        throw ApiException(
            0, "recovery_envelope_dropped",
            "服务器未保存恢复密钥信封，恢复密钥未生效"
        )
    }
    return result
}

internal suspend fun ApiClient.patchVaultImpl(vaultId: String, request: PatchVaultRequest): VaultDto {
    val resp = authorize(
        HttpMethod.Patch, "/vaults/${idSegment("vaultId", vaultId)}",
        apiJson.encodeToString(request), ContentType.Application.Json
    )
    val vault: VaultDto = decode(resp)
    if (vault.id != vaultId) {
        throw ApiException(0, "vault_id_mismatch", "服务器返回的空间与请求的不匹配")
    }
    return vault
}

/**
 * `DELETE /vaults/{id}` — step-up gated like `history/purge`: the
 * server requires an access token issued <= 600s ago and answers
 * 403 `step_up_required` otherwise (protocol §3.4). Pre-refreshes
 * when the token age is unknown or near the window (see
 * [ApiClient.refreshForStepUp]); [ApiClient.authorize] refreshes+retries once on a
 * 403 step-up, and a surviving `step_up_required` is thrown as-is
 * for the caller to guide the user through re-login.
 */
internal suspend fun ApiClient.deleteVaultImpl(vaultId: String) {
    // Validate before any refresh side effect.
    val segment = idSegment("vaultId", vaultId)
    refreshForStepUp()
    authorize(HttpMethod.Delete, "/vaults/$segment").discardBody()
}

internal suspend fun ApiClient.createSyncTokenImpl(vaultId: String): SyncTokenResponse {
    val resp = authorize(
        HttpMethod.Post, "/vaults/${idSegment("vaultId", vaultId)}/sync-token", "{}",
        ContentType.Application.Json, idempotentPost = true
    )
    val token: SyncTokenResponse = decode(resp)
    if (token.vaultId != vaultId) {
        throw ApiException(0, "vault_id_mismatch", "服务器返回的同步令牌与请求的空间不匹配")
    }
    // The wsUrl is server-issued but still untrusted input: refuse plain
    // ws to a remote host and any endpoint that is not this server's own
    // WebSocket counterpart before the sync token is handed to WsClient.
    try {
        validateWebSocketUrl(token.wsUrl, expectedBase = serverUrl)
    } catch (e: ServerUrlException) {
        throw ApiException(0, "insecure_ws_url", e.message ?: "WebSocket 地址不安全")
    }
    return token
}
