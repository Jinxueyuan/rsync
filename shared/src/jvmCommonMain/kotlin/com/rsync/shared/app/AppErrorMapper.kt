package com.rsync.shared.app

import com.rsync.shared.network.ApiException
import java.util.Base64

/**
 * Stateless helpers for mapping API errors to localization keys/arguments
 * and extracting the unverified `sub` claim from a legacy access JWT.
 */
internal object AppErrorMapper {
    private val JWT_SUB_REGEX = Regex("\"sub\"\\s*:\\s*\"([A-Za-z0-9_-]+)\"")

    /** Maps an API failure to a localization key by status/code family. */
    fun apiErrorKey(e: ApiException): String = when {
        e.code == "step_up_required" -> "err_step_up_required"
        e.code == "invalid_password" -> "err_step_up_invalid_password"
        e.code == "vault_deleted" -> "err_vault_deleted"
        e.code == "quota_exceeded" || e.status == 413 -> "err_quota_exceeded"
        e.code == "session_revoked" -> "err_session_expired"
        e.code == "email_not_verified" -> "err_email_not_verified"
        e.code == "registration_closed" -> "err_registration_closed"
        e.code == "path_conflict" -> "err_restore_path_conflict"
        e.code.contains("turnstile", ignoreCase = true) ||
            e.code.contains("captcha", ignoreCase = true) -> "err_turnstile_failed"
        e.status == 401 || e.status == 403 -> "err_auth_failed"
        e.status == 404 -> "err_not_found"
        e.status == 409 -> "err_conflict"
        e.status == 429 -> "err_rate_limited"
        e.status >= 500 -> "err_server"
        e.code == "network_timeout" -> "err_network_timeout"
        e.status == 0 -> "err_network"
        e.status == 400 || e.status == 422 -> "err_bad_request"
        else -> "err_api"
    }

    /** Formats the structured detail argument accompanying [apiErrorKey]. */
    fun apiErrorArg(e: ApiException): String = when {
        e.code == "rate_limited" || e.status == 429 ->
            e.details?.retryAfterSeconds?.toString() ?: e.code
        e.code == "quota_exceeded" ->
            listOfNotNull(e.details?.usedBytes, e.details?.quotaBytes)
                .joinToString("/").ifEmpty { e.code }
        else -> e.code
    }

    /**
     * Extracts the `sub` (user id) claim from an access JWT without
     * verifying the signature. Only a fallback for sessions stored before
     * user_id was persisted; used solely as AAD binding input.
     */
    fun jwtSubject(accessToken: String?): String? {
        val payload = accessToken?.split('.')?.getOrNull(1) ?: return null
        val json = try {
            Base64.getUrlDecoder().decode(payload).decodeToString()
        } catch (_: Exception) {
            return null
        }
        return JWT_SUB_REGEX.find(json)?.groupValues?.getOrNull(1)
    }
}
