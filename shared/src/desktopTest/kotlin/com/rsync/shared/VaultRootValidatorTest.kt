package com.rsync.shared

import com.rsync.shared.app.AppErrorException
import com.rsync.shared.app.AppErrorMapper
import com.rsync.shared.app.VaultRootValidator
import com.rsync.shared.network.ApiErrorDetails
import com.rsync.shared.network.ApiException
import com.rsync.shared.protocol.VaultDto
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VaultRootValidatorTest {

    private class InMemorySecureStore(
        private val map: MutableMap<String, String> = mutableMapOf()
    ) : SecureStore {
        override suspend fun put(key: String, value: String) {
            map[key] = value
        }

        override suspend fun get(key: String): String? = map[key]

        override suspend fun remove(key: String) {
            map.remove(key)
        }
    }

    @Test
    fun rejectsBlankRelativeAndRegularFilePaths() = runBlocking {
        val store = InMemorySecureStore()
        val tmpDir = Files.createTempDirectory("rsync-vrv-test").toFile()
        val regularFile = File(tmpDir, "file.txt").apply { writeText("hi") }
        try {
            val e1 = assertFailsWith<AppErrorException> {
                VaultRootValidator.validateVaultRoot("v1", "   ", emptyList(), emptyMap(), store)
            }
            assertEquals("err_folder_empty", e1.key)

            val e2 = assertFailsWith<AppErrorException> {
                VaultRootValidator.validateVaultRoot("v1", "relative/dir", emptyList(), emptyMap(), store)
            }
            assertEquals("err_folder_not_absolute", e2.key)

            val e3 = assertFailsWith<AppErrorException> {
                VaultRootValidator.validateVaultRoot("v1", regularFile.absolutePath, emptyList(), emptyMap(), store)
            }
            assertEquals("err_folder_not_directory", e3.key)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun rejectsHomeAppDataAndSystemRoots() = runBlocking {
        val store = InMemorySecureStore()
        val home = File(System.getProperty("user.home") ?: ".")
        val appData = File(home, ".rsync")

        val homeErr = assertFailsWith<AppErrorException> {
            VaultRootValidator.validateVaultRoot("v1", home.absolutePath, emptyList(), emptyMap(), store)
        }
        assertEquals("err_folder_unsafe", homeErr.key)

        val appDataErr = assertFailsWith<AppErrorException> {
            VaultRootValidator.validateVaultRoot("v1", File(appData, "sub").absolutePath, emptyList(), emptyMap(), store)
        }
        assertEquals("err_folder_unsafe", appDataErr.key)

        if (File("/etc").isDirectory) {
            val etcErr = assertFailsWith<AppErrorException> {
                VaultRootValidator.validateVaultRoot("v1", "/etc/rsync-test", emptyList(), emptyMap(), store)
            }
            assertEquals("err_folder_unsafe", etcErr.key)
        }
    }

    @Test
    fun detectsNestedOverlapAndIgnoresSafTreeUri() = runBlocking {
        val base = Files.createTempDirectory("rsync-vrv-overlap").toFile()
        val v1Dir = File(base, "vault-one").apply { mkdirs() }
        val v1Nested = File(v1Dir, "nested").apply { mkdirs() }
        val v2Dir = File(base, "vault-two").apply { mkdirs() }
        try {
            val vaults = listOf(
                VaultDto(id = "v1", name = "Vault One"),
                VaultDto(id = "v2", name = "Vault Two")
            )
            val store = InMemorySecureStore(
                mutableMapOf("vault_root_v1" to v1Dir.absolutePath)
            )
            val folderPaths = mapOf(
                "v1" to "content://com.android.externalstorage.documents/tree/primary%3ADownload%2Fv1"
            )

            // Nesting v2 inside v1's persisted mirror root must be rejected
            val err = assertFailsWith<AppErrorException> {
                VaultRootValidator.validateVaultRoot("v2", v1Nested.absolutePath, vaults, folderPaths, store)
            }
            assertEquals("err_folder_overlaps_vault", err.key)
            assertEquals("Vault One", err.arg)

            // Disjoint directory for v2 must succeed (SAF URI in folderPaths does not interfere)
            val ok = VaultRootValidator.validateVaultRoot("v2", v2Dir.absolutePath, vaults, folderPaths, store)
            assertEquals(VaultRootValidator.canonicalPath(v2Dir), VaultRootValidator.canonicalPath(ok))

            // Re-opening v1 in place on its own root is allowed
            val selfOk = VaultRootValidator.validateVaultRoot("v1", v1Dir.absolutePath, vaults, folderPaths, store)
            assertEquals(VaultRootValidator.canonicalPath(v1Dir), VaultRootValidator.canonicalPath(selfOk))
        } finally {
            base.deleteRecursively()
        }
    }

    @Test
    fun pathContainmentAndOverlapHelpersRespectBoundaries() {
        val sep = File.separator
        val a = "${sep}data${sep}vault"
        val b = "${sep}data${sep}vault2"
        val child = "${sep}data${sep}vault${sep}sub"
        assertTrue(VaultRootValidator.isSameOrInside(a, a))
        assertTrue(VaultRootValidator.isSameOrInside(child, a))
        assertFalse(VaultRootValidator.isSameOrInside(b, a))
        assertTrue(VaultRootValidator.overlaps(a, child))
        assertTrue(VaultRootValidator.overlaps(child, a))
        assertFalse(VaultRootValidator.overlaps(a, b))
    }

    @Test
    fun appErrorMapperCoversCodesDetailsAndJwtSub() {
        assertEquals("err_quota_exceeded", AppErrorMapper.apiErrorKey(ApiException(413, "other", "msg")))
        assertEquals("err_turnstile_failed", AppErrorMapper.apiErrorKey(ApiException(403, "turnstile_failed", "msg")))
        assertEquals("err_network_timeout", AppErrorMapper.apiErrorKey(ApiException(0, "network_timeout", "msg")))
        assertEquals("err_server", AppErrorMapper.apiErrorKey(ApiException(503, "http_503", "msg")))

        val rl = ApiException(429, "rate_limited", "msg", ApiErrorDetails(retryAfterSeconds = 42))
        assertEquals("42", AppErrorMapper.apiErrorArg(rl))
        val quota = ApiException(413, "quota_exceeded", "msg", ApiErrorDetails(usedBytes = 100, quotaBytes = 200))
        assertEquals("100/200", AppErrorMapper.apiErrorArg(quota))

        val payload = Base64.getUrlEncoder().withoutPadding()
            .encodeToString("""{"sub":"user_abc-123","exp":9999999999}""".encodeToByteArray())
        assertEquals("user_abc-123", AppErrorMapper.jwtSubject("hdr.$payload.sig"))
        assertNull(AppErrorMapper.jwtSubject("not-a-jwt"))
        assertNull(AppErrorMapper.jwtSubject(null))
    }
}
